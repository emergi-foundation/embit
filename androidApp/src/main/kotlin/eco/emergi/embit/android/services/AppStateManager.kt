package eco.emergi.embit.android.services

import android.content.Context
import android.util.Log
import eco.emergi.embit.data.emrgi.BearerValidationGate
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.ICrashReporter
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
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
 * ([validationRetryDelaysMs], bounded by [maxValidationAttempts]) and wakes up early on
 * [networkAvailability] regaining a connection, so a cold start that happens to be offline
 * still syncs once connectivity (and the backend) come back (EMBIT-A18 round 4 item 1). That
 * early wakeup subscribes to [networkAvailability] exactly once for the whole retry lifetime,
 * not freshly per attempt, and discards whatever (if anything) is already waiting the moment it
 * subscribes: a source that fires synchronously at subscription time - e.g. Android's
 * `ConnectivityManager` delivering `onAvailable` right at `registerNetworkCallback` when a
 * network is already up - is not a genuine lost-then-regained transition and must not shortcut
 * the backoff (EMBIT-A18 round 5 item 1).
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
    crashReporter: ICrashReporter? = null,
    private val networkAvailability: NetworkAvailability = AndroidNetworkAvailability(context, crashReporter),
    private val validationRetryDelaysMs: List<Long> = listOf(30_000L, 120_000L, 600_000L),
    private val maxValidationAttempts: Int = 50
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + dispatcher)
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
            // Either a 401 already cleared the bearer (tokenFlow will emit null next, handled
            // by onEmrgiSignedOut) or maxValidationAttempts was exhausted on transient failures
            // alone; either way, this sign-in must not start automatic sync.
            Log.w(TAG, "the stored bearer could not be validated; not starting automatic sync")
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
     * cleared and handled elsewhere) or once [maxValidationAttempts] is exhausted (EMBIT-A18
     * round 5 item 1 - this loop must be bounded, not an uncapped `while(true)`; a bearer that
     * is later rotated or re-validated gets a fresh attempt budget via a new `onEmrgiSignedIn`
     * call). Each retry re-reads the bearer from [sessionRepository] itself, so a bearer
     * rotation mid-retry is naturally picked up without restarting this loop.
     *
     * [networkAvailability] is subscribed to exactly once, before the loop starts, rather than
     * freshly per attempt: whatever (if anything) is already pending the moment that
     * subscription starts is drained and discarded immediately, since it can only be a
     * subscription-time artifact (see the class KDoc) rather than a transition that happened
     * *during* a wait - only events received after that point can shortcut a backoff delay.
     *
     * That subscription is started with [CoroutineStart.UNDISPATCHED] rather than the default
     * [CoroutineStart.DEFAULT] (EMBIT-A22): `launch` only guarantees the new coroutine has
     * started running, not that it has actually reached `collect`'s internal subscription step,
     * by the time it returns control to this function - on a multi-threaded dispatcher the two
     * can be reordered, so a plain `yield()` here was not a reliable way to wait for that
     * subscription to exist before draining it below. `UNDISPATCHED` runs the new coroutine
     * synchronously, on this same thread, up to its first suspension point, which for
     * `collect`'s subscribe-then-await-next-value loop is always *after* it has subscribed -
     * so by the time `launch` returns, the subscription above is guaranteed to exist.
     */
    private suspend fun validateBearerWithRetry(): Boolean = coroutineScope {
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        val wakeupCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            networkAvailability.events.collect { wakeups.trySend(Unit) }
        }
        wakeups.tryReceive()

        try {
            var attempt = 0
            while (attempt < maxValidationAttempts) {
                when (sessionRepository.restoreSession()) {
                    AuthState.SignedIn -> {
                        bearerValidationGate.markValidated()
                        return@coroutineScope true
                    }
                    AuthState.Unauthenticated -> return@coroutineScope false
                    else -> {
                        val delayMs = validationRetryDelaysMs.getOrElse(attempt) { validationRetryDelaysMs.last() }
                        Log.w(TAG, "could not validate the stored bearer (attempt ${attempt + 1}); retrying in ${delayMs}ms")
                        withTimeoutOrNull(delayMs) { wakeups.receive() }
                        attempt += 1
                    }
                }
            }
            Log.w(TAG, "giving up validating the stored bearer after $maxValidationAttempts attempts")
            false
        } finally {
            wakeupCollector.cancel()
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

    /**
     * Cancels every coroutine started by [initialize] (the token/signed-out observers and any
     * in-flight [validateBearerWithRetry] retry loop) without waiting for them to actually stop.
     * The running app never calls this itself - it lives for the process - but a test that
     * builds more than one [AppStateManager] must, since [scope] otherwise keeps running past
     * the end of that test method. Safe to call on a manager built on a virtual-time
     * [kotlinx.coroutines.test.StandardTestDispatcher] bound to a since-finished
     * [kotlinx.coroutines.test.runTest]'s own `testScheduler`, where nothing will ever drive
     * that scheduler again regardless - see [shutdownAndJoin] for the real-dispatcher case,
     * where joining the cancellation (rather than merely requesting it) matters.
     */
    fun shutdown() {
        job.cancel()
    }

    /**
     * Like [shutdown], but suspends until the cancellation has actually completed. Only call
     * this for a manager built on a real dispatcher (e.g. the default [Dispatchers.IO]): on
     * one of those, a coroutine resumes its cancellation promptly, so joining is fast and
     * closes the race a plain [shutdown] leaves open - the delay between requesting the
     * cancellation and it actually taking effect, during which this manager's background work
     * can still observe a mock a next test's `@Before` is mid-reconfiguring, or `clearAllMocks()`
     * is mid-clearing (EMBIT-A18 round 6 item 1). Must NOT be called for a manager built on a
     * virtual-time dispatcher bound to a since-finished `runTest`'s own scheduler: nothing will
     * ever drive that scheduler again, so the cancellation's resumption can never actually run
     * and this would suspend forever.
     */
    suspend fun shutdownAndJoin() {
        job.cancelAndJoin()
    }
}
