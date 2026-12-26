package eco.emergi.embit.test.fakes

import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.repositories.IParticipationSettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Fake implementation of IParticipationSettingsRepository for testing.
 *
 * Records every call it receives (optionally into a [callLog] shared with another
 * fake so cross-collaborator call order can be asserted) and lets a test configure
 * the result or exception each method should produce. [participationSettings] and
 * [observeParticipationSettings] share one backing flow, so setting the former before
 * [observeParticipationSettings] is collected seeds that collector's first emission, and setting
 * it again (or calling [emitParticipationSettings] directly) pushes a further emission to any
 * already-active collector - letting a test simulate a delayed fetch landing after defaults.
 */
class FakeParticipationSettingsRepository(
    private val callLog: MutableList<String> = mutableListOf()
) : IParticipationSettingsRepository {
    private val settingsFlow = MutableStateFlow(ParticipationSettings())
    var shouldFail = false

    var participationSettings: ParticipationSettings?
        get() = settingsFlow.value
        set(value) {
            if (value != null) settingsFlow.value = value
        }

    var getParticipationSettingsCallCount = 0
        private set

    override suspend fun getParticipationSettings(): ParticipationSettings {
        getParticipationSettingsCallCount++
        callLog.add("getParticipationSettings")
        if (shouldFail) throw Exception("Failed to load settings")
        return settingsFlow.value
    }

    override fun observeParticipationSettings(): Flow<ParticipationSettings> = flow {
        if (shouldFail) throw Exception("Failed to load settings")
        emitAll(settingsFlow)
    }

    override suspend fun updateParticipationSettings(settings: ParticipationSettings) {
        if (shouldFail) throw Exception("Failed to update settings")
        settingsFlow.value = settings
    }

    override suspend fun retryPendingWrites(): Result<Unit> = Result.success(Unit)

    /** Pushes a further emission on [observeParticipationSettings] to any already-active collector. */
    fun emitParticipationSettings(settings: ParticipationSettings) {
        settingsFlow.value = settings
    }
}
