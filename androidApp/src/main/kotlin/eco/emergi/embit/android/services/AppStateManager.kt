package eco.emergi.embit.android.services

import android.content.Context
import android.util.Log
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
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
 * Manages app-wide state initialization and automatic background tasks.
 *
 * Responsibilities:
 * - Automatic data sync for emrgi members on app launch
 * - Background data synchronization
 *
 * WARNING: This class depends on Koin dependencies (TokenStore, BidirectionalSyncUseCase),
 * which Hilt's graph cannot resolve. It is intentionally NOT @Inject-constructed: Hilt would either
 * fail to resolve the Koin-only parameter types, or - if those were separately bound - collide with
 * the manual [eco.emergi.embit.android.di.AppModule.provideAppStateManager] binding as a duplicate
 * binding for this type. Construct it directly after Koin's startKoin() instead (see
 * EmbitApplication.onCreate()).
 *
 * Gated on [TokenStore.tokenFlow] - i.e. on a successful `/auth/firebase/exchange` - rather than
 * on Firebase auth state: a Firebase-authenticated user who isn't (yet, or ever) an emrgi member
 * stores no bearer, so automatic sync (which uploads/downloads readings over HTTP) correctly never
 * runs for them while the app stays local-only.
 *
 * [dispatcher] defaults to [Dispatchers.IO] in production; tests pass a [kotlinx.coroutines.test.TestDispatcher]
 * so the background sync launched from [initialize] can be driven deterministically with advanceUntilIdle()
 * instead of racing a real dispatcher against a wall-clock delay.
 */
class AppStateManager(
    private val context: Context,
    private val tokenStore: TokenStore,
    private val bidirectionalSyncUseCase: BidirectionalSyncUseCase,
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val TAG = "AppStateManager"

    private var hasInitializedSync = false

    /**
     * Initialize app state management.
     * Call this from Application.onCreate()
     */
    fun initialize() {
        Log.d(TAG, "Initializing app state manager")

        // Monitor the emrgi bearer and trigger automatic sync once one is present.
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
     * Called when an emrgi bearer is present (either on app launch or right after a
     * successful exchange). Triggers automatic data synchronization.
     */
    private suspend fun onEmrgiSignedIn() {
        Log.d(TAG, "emrgi bearer present")

        // Only run initial sync once per app session
        if (!hasInitializedSync) {
            hasInitializedSync = true
            triggerAutomaticSync()
        }
    }

    /**
     * Called when there is no emrgi bearer (signed out, local-only, or not-a-member).
     * Resets initialization state.
     */
    private fun onEmrgiSignedOut() {
        Log.d(TAG, "emrgi bearer absent")
        hasInitializedSync = false
    }

    /**
     * Triggers automatic bidirectional sync in the background.
     * Downloads latest data from the backend and uploads any local changes.
     */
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
     * Manually trigger a sync (can be called from UI).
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
