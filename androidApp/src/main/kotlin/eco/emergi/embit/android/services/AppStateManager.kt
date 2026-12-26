package eco.emergi.embit.android.services

import android.content.Context
import android.util.Log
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Manages app-level state transitions driven by the emrgi session.
 *
 * Automatic sync is keyed on the emrgi bearer in [TokenStore] (i.e. a successful
 * `/auth/firebase/exchange`), never on Firebase authentication alone: a Firebase user
 * whose exchange was rejected (403, not a member) or never ran must not trigger a
 * readings request (EMBIT-A2). Once a bearer is present, the periodic [DataSyncWorker]
 * is scheduled from the member's own sync settings and one bidirectional sync runs
 * immediately (EMBIT-A4). Clearing the bearer (sign-out / 401) re-arms both for the
 * next sign-in.
 *
 * The very first time a bearer appears in a process's lifetime, it may be one simply
 * loaded from disk (not one this process just minted via exchange), so it is validated
 * against `GET /api/v1/me` ([EmrgiSessionRepository.restoreSession]) before the first
 * automatic sync is allowed to run: a revoked/expired bearer must never upload readings
 * before the backend has had a chance to reject it (EMBIT-A18). Later sign-ins within the
 * same process skip this re-validation - they come from a just-succeeded exchange, which
 * is validation enough.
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
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scheduleDataSync: (Context, SyncSettings) -> Unit =
        { ctx, settings -> DataSyncScheduler.schedulePeriodicSync(ctx, settings) }
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val TAG = "AppStateManager"

    private var hasInitializedSync = false
    private var hasValidatedBearerThisProcess = false

    /**
     * Start observing the emrgi session. Call once from Application.onCreate().
     */
    fun initialize() {
        Log.d(TAG, "Initializing app state manager")
        observeSignedOut()
        scope.launch {
            tokenStore.tokenFlow
                .map { it != null }
                .distinctUntilChanged()
                .collectLatest { signedIn ->
                    if (signedIn) {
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
        if (!hasValidatedBearerThisProcess) {
            if (sessionRepository.restoreSession() != AuthState.SignedIn) {
                // A 401 already cleared the bearer (tokenFlow will emit null next); any other
                // failure (network/5xx) is transient - keep the bearer, but don't start sync
                // against a bearer that was never actually confirmed.
                Log.w(TAG, "could not validate the stored bearer before the first sync; deferring")
                return
            }
            hasValidatedBearerThisProcess = true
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
