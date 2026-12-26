package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.ParticipationSettings

/** Repository for the `vpp` (participation settings) key of the `/api/v1/me/app-settings` document. */
interface IParticipationSettingsRepository : IAppSettingsRepository {
    /** Get the user's VPP participation settings. */
    suspend fun getParticipationSettings(): ParticipationSettings

    /** Update the user's VPP participation settings. */
    suspend fun updateParticipationSettings(settings: ParticipationSettings)
}
