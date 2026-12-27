package eco.emergi.embit.android.services

import android.content.Context
import android.util.Log
import eco.emergi.embit.data.emrgi.BearerValidationGate
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages app-level state transitions driven by the emrgi session.
 *
 * Automatic sync is keyed on the emrgi bearer in [TokenStore] (i.e. a successful
 * `/auth/firebase/exchange`), never on Firebase authentication alone: a Firebase user
 * whose exchange was rejected (403, not a member) or never ran must not trigger a
 * readings request (EMBIT-A2). Once a bearer is present, the periodic [DataSyncWorker]
 * is scheduled from the member's own sync settings and one bidirectional sync runs
 * immediately (EMBIT-A4). Clearing the bearer (sign-out / 401) re-arms both for the
 * next sign-in. The `tokenFlow` pipeline keys on the raw (nullable) bearer value, not a
 * collapsed "is it non-null" boolean, so a bearer rotation is never silently absorbed into
 * "no change" (EMBIT-A18 round 4 item 1).
 *
 * The very first time a bearer appears in a process's lifetime, it may be one simply
 * loaded from disk (not one this process just minted via exchange), so it is validated
 * against `GET /api/v1/me` ([EmrgiSessionRepository.restoreSession]) before the first
 * automatic sync is allowed to run: a revoked/expired bearer must never upload readings
 * before the backend has had a chance to reject it (EMBIT-A18). That outcome is recorded in
 * [bearerValidationGate], a process-lifetime flag shared with [DataSyncWorker] so the
 * periodic worker never runs ahead of this check either. Later sign-ins within the same
 * process skip this re-validation - they come from a just-succeeded exchange, which is
 * validation enough.
 *
 * A transient failure validating the bearer (offline, 5xx, network error) does not give up
 * for the rest of the process: [validateBearerWithRetry] retries with capped backoff
 * ([validationRetryDelaysMs]) and wakes up early on [networkAvailability] regaining a
 * connection, so a cold start that happens to be offline still syncs once connectivity (and
 * the backend) come back (EMBIT-A18 round 4 item 1).
 *
 * Also owns the one application-scoped reaction to [SignedOutSignal] (a backend 401 on
 * *any* emrgi call, from this class's own validation above or anywhere else, e.g. a
 * background sync running with no UI/ViewModel alive): signs out of Firebase via
 * [authRepository] so no stale Firebase user is left around to be silently re-exchanged.
 * This must not depend on any ViewModel being alive to observe the signal (EMBIT-A18).
 */
class AppStateManager(
    private val context: Context,
    private val tokenStore: TokenStore,
    private val bidirectionalSyncUseCase: BidirectionalSyncUseCase,
    private val getSyncSettingsUseCase: GetSyncSettingsUseCase,
    private val appSettingsRepository: IAppSettingsRepository,
    private val sessionRepository: EmrgiSessionRepository,
    private val authRepository: IAuthRepository,
    private val signedOutSignal: SignedOutSignal,
    private val bearerValidationGate: BearerValidationGate,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scheduleDataSync: (Context, SyncSettings) -> Unit =
        { ctx, settings -> DataSyncScheduler.schedulePeriodicSync(ctx, settings) },
    private val networkAvailability: NetworkAvailability = AndroidNetworkAvailability(context),
    private val validationRetryDelaysMs: List<Long> = listOf(30_000L, 120_000L, 600_000L)
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val TAG = "AppStateManager"

    private var hasInitializedSync = false

    /**
     * Start observing the emrgi session. Call once from Application.onCreate().
     */
    fun initialize() {
        Log.d(TAG, "Initializing app state manager")
        observeSignedOut()
        scope.launch {
            // tokenFlow is a StateFlow: it already only emits on an actual (equality-based)
            // value change, so no extra distinctUntilChanged() is needed here - and, unlike
            // the previous `.map { it != null }` pipeline, nothing collapses distinct bearer
            // values into a single Boolean (EMBIT-A18 round 4 item 1).
            tokenStore.tokenFlow
                .collectLatest { token ->
                    if (token != null) {
                        onEmrgiSignedIn()
                    } else {
                        onEmrgiSignedOut()
                    }
                }
        }
    }

    /**
     * The one application-scoped collector of [signedOutSignal]: a backend 401 on any emrgi
     * call signs out of Firebase, regardless of whether any ViewModel is alive to react to it
     * itself (EMBIT-A18). [TokenStore] is already cleared by `EmrgiApiClient` before this
     * fires; this only handles the Firebase side.
     */
    private fun observeSignedOut() {
        scope.launch {
            signedOutSignal.events.collect {
                Log.d(TAG, "signed-out signal received; signing out of Firebase")
                authRepository.signOut()
            }
        }
    }

    private suspend fun onEmrgiSignedIn() {
        Log.d(TAG, "emrgi bearer present")
        if (hasInitializedSync) return
        if (!bearerValidationGate.validated.value && !validateBearerWithRetry()) {
            // A 401 already cleared the bearer (tokenFlow will emit null next, handled by
            // onEmrgiSignedOut); validateBearerWithRetry() only returns false in that case.
            Log.w(TAG, "the stored bearer was rejected (401); deferring to the sign-out it triggered")
            return
        }
        hasInitializedSync = true
        // Flush any settings write made offline or in local-only mode before this sign-in,
        // so the first automatic sync below operates on the member's merged settings.
        appSettingsRepository.retryPendingWrites()
        val initialSettings = getSyncSettingsUseCase().getOrDefault(SyncSettings())
        scheduleDataSync(context, initialSettings)
        triggerAutomaticSync()
        observeSyncSettingsChanges(initialSettings)
    }

    /**
     * Validates the current bearer against `GET /api/v1/me`, retrying with capped backoff on a
     * transient failure (network error / 5xx) instead of giving up for the rest of the process
     * (EMBIT-A18 round 4 item 1). Returns `true` once validated (and marks
     * [bearerValidationGate]), `false` on a 401 (the bearer was rejected outright - already
     * cleared and handled elsewhere). Each retry re-reads the bearer from [sessionRepository]
     * itself, so a bearer rotation mid-retry is naturally picked up without restarting this loop.
     */
    private suspend fun validateBearerWithRetry(): Boolean {
        var attempt = 0
        while (true) {
            when (sessionRepository.restoreSession()) {
                AuthState.SignedIn -> {
                    bearerValidationGate.markValidated()
                    return true
                }
                AuthState.Unauthenticated -> return false
                else -> {
                    val delayMs = validationRetryDelaysMs.getOrElse(attempt) { validationRetryDelaysMs.last() }
                    Log.w(TAG, "could not validate the stored bearer (attempt ${attempt + 1}); retrying in ${delayMs}ms")
                    withTimeoutOrNull(delayMs) { networkAvailability.events.first() }
                    attempt += 1
                }
            }
        }
    }

    /**
     * Re-schedules [DataSyncWorker] whenever the member's sync settings document changes after
     * the initial [scheduleDataSync] call above - e.g. the baseline fetch behind the one-shot
     * [getSyncSettingsUseCase] call resolving, with the real document, after it already returned
     * defaults from an empty cache (card EMBIT-A5, round 10 item 3). Runs for as long as this
     * sign-in session lasts: [initialize]'s `collectLatest` cancels it the moment the bearer is
     * cleared, since it is invoked directly from [onEmrgiSignedIn] rather than in a detached job.
     */
    private suspend fun observeSyncSettingsChanges(initialSettings: SyncSettings) {
        var lastScheduled = initialSettings
        getSyncSettingsUseCase.observe().collect { settings ->
            if (settings != lastScheduled) {
                lastScheduled = settings
                scheduleDataSync(context, settings)
            }
        }
    }

    private fun onEmrgiSignedOut() {
        Log.d(TAG, "emrgi bearer absent")
        hasInitializedSync = false
    }

    private suspend fun triggerAutomaticSync() {
        Log.d(TAG, "Starting automatic sync...")
        try {
            when (val result = bidirectionalSyncUseCase(
                maxUploadBatchSize = 100,
                maxDownloadLimit = 1000,
                conflictStrategy = ImportBatteryDataUseCase.ConflictStrategy.KEEP_NEWER,
                syncDirection = BidirectionalSyncUseCase.SyncDirection.BOTH
            )) {
                is BidirectionalSyncUseCase.BidirectionalSyncResult.Success -> {
                    Log.d(TAG, "Automatic sync completed: " +
                            "uploaded ${result.uploadedCount}, " +
                            "imported ${result.importedCount}, " +
                            "conflicts ${result.conflictsResolved}")
                }
                is BidirectionalSyncUseCase.BidirectionalSyncResult.Failure -> {
                    Log.e(TAG, "Automatic sync failed: ${result.error}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during automatic sync", e)
        }
    }

    /**
     * Manually trigger a bidirectional sync (e.g. from Settings).
     */
    suspend fun manualSync(): BidirectionalSyncUseCase.BidirectionalSyncResult {
        Log.d(TAG, "Manual sync requested")
        return bidirectionalSyncUseCase(
            maxUploadBatchSize = 100,
            maxDownloadLimit = 1000,
            conflictStrategy = ImportBatteryDataUseCase.ConflictStrategy.KEEP_NEWER,
            syncDirection = BidirectionalSyncUseCase.SyncDirection.BOTH
        )
    }
}
