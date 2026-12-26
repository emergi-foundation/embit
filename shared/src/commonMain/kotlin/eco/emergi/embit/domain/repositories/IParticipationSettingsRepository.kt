package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.ParticipationSettings
import kotlinx.coroutines.flow.Flow

/** Repository for the `vpp` (participation settings) key of the `/api/v1/me/app-settings` document. */
interface IParticipationSettingsRepository : IAppSettingsRepository {
    /** Get the user's VPP participation settings. */
    suspend fun getParticipationSettings(): ParticipationSettings

    /**
     * Observe the user's VPP participation settings - unlike [getParticipationSettings], a
     * collector also sees the result of the baseline fetch that follows an empty cache, and any
     * later change, without polling.
     */
    fun observeParticipationSettings(): Flow<ParticipationSettings>

    /** Update the user's VPP participation settings. */
    suspend fun updateParticipationSettings(settings: ParticipationSettings)
}
