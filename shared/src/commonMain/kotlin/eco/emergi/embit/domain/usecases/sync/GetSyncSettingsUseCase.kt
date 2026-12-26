package eco.emergi.embit.domain.usecases.sync

import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.ISyncSettingsRepository

/**
 * Use case for getting sync settings from the `/api/v1/me/app-settings` document.
 */
class GetSyncSettingsUseCase(
    private val syncSettingsRepository: ISyncSettingsRepository
) {
    /**
     * Get sync settings
     *
     * @return Result containing sync settings or error
     */
    suspend operator fun invoke(): Result<SyncSettings> {
        return syncSettingsRepository.getSyncSettings()
    }
}
