package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.SyncSettings

/**
 * The sync-settings slice of `GET/PUT /api/v1/me/app-settings` (EMBIT-B6). Distinct from
 * [ISyncRepository], which owns battery-reading upload/download and is unrelated to this
 * settings document.
 */
interface ISyncSettingsRepository {
    suspend fun getSyncSettings(): Result<SyncSettings>
    suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit>
}
