package eco.emergi.embit.domain.usecases.sync

import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.ISyncSettingsRepository

/**
 * Use case for saving sync settings to the `/api/v1/me/app-settings` document.
 */
class SaveSyncSettingsUseCase(
    private val syncSettingsRepository: ISyncSettingsRepository
) {
    /**
     * Save sync settings
     *
     * @param settings Sync settings to save
     * @return Result indicating success or failure
     */
    suspend operator fun invoke(settings: SyncSettings): Result<Unit> {
        return syncSettingsRepository.saveSyncSettings(settings)
    }
}
