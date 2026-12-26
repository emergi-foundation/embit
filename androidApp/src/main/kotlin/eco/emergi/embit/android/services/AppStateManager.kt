package eco.emergi.embit.android.services

import android.content.Context
import android.util.Log
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.IAppSettingsRepository
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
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
 */
class AppStateManager(
    private val context: Context,
    private val tokenStore: TokenStore,
    private val bidirectionalSyncUseCase: BidirectionalSyncUseCase,
    private val getSyncSettingsUseCase: GetSyncSettingsUseCase,
    private val appSettingsRepository: IAppSettingsRepository,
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

    private suspend fun onEmrgiSignedIn() {
        Log.d(TAG, "emrgi bearer present")
        if (!hasInitializedSync) {
            hasInitializedSync = true
            // Flush any settings write made offline or in local-only mode before this sign-in,
            // so the first automatic sync below operates on the member's merged settings.
            appSettingsRepository.retryPendingWrites()
            val initialSettings = getSyncSettingsUseCase().getOrDefault(SyncSettings())
            scheduleDataSync(context, initialSettings)
            triggerAutomaticSync()
            observeSyncSettingsChanges(initialSettings)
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
