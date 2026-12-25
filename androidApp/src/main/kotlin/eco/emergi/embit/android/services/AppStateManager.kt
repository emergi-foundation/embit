package eco.emergi.embit.android.services

import android.content.Context
import android.util.Log
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import eco.emergi.embit.domain.usecases.sync.BidirectionalSyncUseCase
import eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase
import eco.emergi.embit.domain.usecases.sync.ImportBatteryDataUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Manages app-wide state initialization and automatic background tasks.
 *
 * Responsibilities:
 * - Automatic data sync for authenticated users on app launch
 * - Persistent authentication state monitoring
 * - Background data synchronization
 * - Location-based grid configuration updates
 *
 * WARNING: This class depends on Koin use cases (ObserveAuthStateUseCase, BidirectionalSyncUseCase,
 * GetSyncSettingsUseCase),
 * which Hilt's graph cannot resolve. It is intentionally NOT @Inject-constructed: Hilt would either
 * fail to resolve the Koin-only parameter types, or - if those were separately bound - collide with
 * the manual [eco.emergi.embit.android.di.AppModule.provideAppStateManager] binding as a duplicate
 * binding for this type. Construct it directly after Koin's startKoin() instead (see
 * EmbitApplication.onCreate()).
 *
 * [dispatcher] defaults to [Dispatchers.IO] in production; tests pass a [kotlinx.coroutines.test.TestDispatcher]
 * so the background sync launched from [initialize] can be driven deterministically with advanceUntilIdle()
 * instead of racing a real dispatcher against a wall-clock delay.
 *
 * [scheduleDataSync] defaults to [DataSyncScheduler.schedulePeriodicSync], enqueuing the periodic
 * [DataSyncWorker] - with constraints drawn from the member's own [SyncSettings] (fetched via
 * [getSyncSettingsUseCase]) - as soon as the user signs in, not only from the Settings auto-sync
 * toggle. It is a seam (rather than a direct call) so tests can verify the enqueue without
 * driving real WorkManager.
 */
class AppStateManager(
    private val context: Context,
    private val observeAuthStateUseCase: ObserveAuthStateUseCase,
    private val bidirectionalSyncUseCase: BidirectionalSyncUseCase,
    private val getSyncSettingsUseCase: GetSyncSettingsUseCase,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scheduleDataSync: (Context, SyncSettings) -> Unit =
        { ctx, settings -> DataSyncScheduler.schedulePeriodicSync(ctx, settings) }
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

        // Monitor authentication state and trigger automatic sync
        scope.launch {
            observeAuthStateUseCase().collectLatest { authState ->
                when (authState) {
                    is AuthState.Authenticated -> {
                        onUserAuthenticated(authState.user.uid)
                    }
                    is AuthState.Unauthenticated -> {
                        onUserUnauthenticated()
                    }
                    else -> {
                        // Loading state - do nothing
                    }
                }
            }
        }
    }

    /**
     * Called when user is authenticated (either on app launch or after sign-in).
     * Triggers automatic data synchronization.
     */
    private suspend fun onUserAuthenticated(userId: String) {
        Log.d(TAG, "User authenticated: $userId")

        // Only run initial sync once per app session
        if (!hasInitializedSync) {
            hasInitializedSync = true
            val settings = getSyncSettingsUseCase().getOrDefault(SyncSettings())
            scheduleDataSync(context, settings)
            triggerAutomaticSync()
        }
    }

    /**
     * Called when user signs out.
     * Resets initialization state.
     */
    private fun onUserUnauthenticated() {
        Log.d(TAG, "User unauthenticated")
        hasInitializedSync = false
    }

    /**
     * Triggers automatic bidirectional sync in the background.
     * Downloads latest data from Firestore and uploads any local changes.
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
