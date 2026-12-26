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
 * readings request (EMBIT-A2). A bearer merely being present in [TokenStore] (e.g. loaded
 * from disk at process start) is not by itself enough to start the first automatic sync of
 * the process either: it is first validated against `GET /api/v1/me`
 * ([EmrgiSessionRepository.restoreSession]), so a revoked/expired bearer is rejected by the
 * backend before anything is uploaded under it (EMBIT-A18). Once a bearer is present *and*
 * verified, the periodic [DataSyncWorker] is scheduled from the member's own sync settings
 * and one bidirectional sync runs immediately (EMBIT-A4). Clearing the bearer (sign-out / 401)
 * re-arms both for the next sign-in.
 *
 * Also owns the application-scoped reaction to a backend 401: [signedOutSignal] is collected
 * here, never by a ViewModel, so Firebase is signed out of even when no UI is attached to
 * observe the signal (EMBIT-A18).
 */
class AppStateManager(
    private val context: Context,
    private val tokenStore: TokenStore,
    private val sessionRepository: EmrgiSessionRepository,
    private val bidirectionalSyncUseCase: BidirectionalSyncUseCase,
    private val getSyncSettingsUseCase: GetSyncSettingsUseCase,
    private val appSettingsRepository: IAppSettingsRepository,
    private val authRepository: IAuthRepository,
    private val signedOutSignal: SignedOutSignal,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scheduleDataSync: (Context, SyncSettings) -> Unit =
        { ctx, settings -> DataSyncScheduler.schedulePeriodicSync(ctx, settings) }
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
     * Reacts to a backend 401 ([SignedOutSignal], fired by `EmrgiApiClient`) by signing out of
     * Firebase, independently of whether any ViewModel is alive to observe it. Lives here, an
     * application-scoped component, rather than in a ViewModel: `EmrgiApiClient` already clears
     * the emrgi bearer itself on 401, but without this, a 401 received while no auth screen is
     * open would leave Firebase (and anything else observing it) reporting a stale signed-in
     * user indefinitely.
     */
    private fun observeSignedOut() {
        scope.launch {
            signedOutSignal.events.collect {
                Log.d(TAG, "Backend rejected the bearer (401); signing out of Firebase")
                authRepository.signOut()
            }
        }
    }

    private suspend fun onEmrgiSignedIn() {
        if (hasInitializedSync) return
        Log.d(TAG, "emrgi bearer present; validating it before the first sync")
        if (sessionRepository.restoreSession() != AuthState.SignedIn) {
            // Not a verified session: a 401 clears the bearer itself, which makes
            // TokenStore.tokenFlow emit null and cancels this collectLatest branch via
            // onEmrgiSignedOut(); any other failure (network, 5xx) just skips sync for this
            // bearer-presence event rather than risk an upload under a bearer that was never
            // actually confirmed - a later tokenFlow change (re-sign-in, app restart) retries.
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
