package eco.emergi.embit.test.fakes

import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.repositories.IParticipationSettingsRepository

/**
 * Fake implementation of IParticipationSettingsRepository for testing.
 *
 * Records every call it receives (optionally into a [callLog] shared with another
 * fake so cross-collaborator call order can be asserted) and lets a test configure
 * the result or exception each method should produce.
 */
class FakeParticipationSettingsRepository(
    private val callLog: MutableList<String> = mutableListOf()
) : IParticipationSettingsRepository {
    var participationSettings: ParticipationSettings? = null
    var shouldFail = false

    var getParticipationSettingsCallCount = 0
        private set

    override suspend fun getParticipationSettings(): ParticipationSettings {
        getParticipationSettingsCallCount++
        callLog.add("getParticipationSettings")
        if (shouldFail) throw Exception("Failed to load settings")
        return participationSettings
            ?: error("FakeParticipationSettingsRepository.participationSettings was not configured")
    }

    override suspend fun updateParticipationSettings(settings: ParticipationSettings) {
        if (shouldFail) throw Exception("Failed to update settings")
        participationSettings = settings
    }

    override suspend fun retryPendingWrites(): Result<Unit> = Result.success(Unit)
}
