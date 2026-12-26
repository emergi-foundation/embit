package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.SyncSettings
import kotlinx.coroutines.flow.Flow

/** Repository for the `sync` key of the `/api/v1/me/app-settings` document. */
interface ISyncSettingsRepository : IAppSettingsRepository {
    /**
     * Get sync settings.
     *
     * @return Result containing sync settings or error
     */
    suspend fun getSyncSettings(): Result<SyncSettings>

    /**
     * Observe sync settings - unlike [getSyncSettings], a collector also sees the result of the
     * baseline fetch that follows an empty cache, and any later change, without polling.
     */
    fun observeSyncSettings(): Flow<SyncSettings>

    /**
     * Save sync settings.
     *
     * @param settings Sync settings to save
     * @return Result indicating success or failure
     */
    suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit>
}
