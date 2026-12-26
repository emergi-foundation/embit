package eco.emergi.embit.domain.usecases.sync

import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.repositories.ISyncSettingsRepository
import kotlinx.coroutines.flow.Flow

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

    /**
     * Observe sync settings - unlike [invoke], a collector also sees the result of the baseline
     * fetch that follows an empty cache, and any later change, without polling.
     */
    fun observe(): Flow<SyncSettings> = syncSettingsRepository.observeSyncSettings()
}
