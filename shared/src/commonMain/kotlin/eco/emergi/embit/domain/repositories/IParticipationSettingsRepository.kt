package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.ParticipationSettings

/**
 * The VPP-participation slice of `GET/PUT /api/v1/me/app-settings` (EMBIT-B6). Distinct from
 * [IVppRepository], which owns demand-response events/performance and is unrelated to this
 * settings document.
 */
interface IParticipationSettingsRepository {
    suspend fun getParticipationSettings(): Result<ParticipationSettings>
    suspend fun saveParticipationSettings(settings: ParticipationSettings): Result<Unit>
}
