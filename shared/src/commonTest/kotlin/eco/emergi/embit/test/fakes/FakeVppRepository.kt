package eco.emergi.embit.test.fakes

import eco.emergi.embit.domain.models.DemandResponseEvent
import eco.emergi.embit.domain.models.EventPerformance
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.repositories.IVppRepository
import eco.emergi.embit.domain.repositories.VppStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Fake implementation of IVppRepository for testing.
 *
 * Records every call it receives (optionally into a [callLog] shared with another
 * fake so cross-collaborator call order can be asserted) and lets a test configure
 * the result or exception each method should produce.
 */
class FakeVppRepository(
    private val callLog: MutableList<String> = mutableListOf()
) : IVppRepository {
    var participationSettings: ParticipationSettings? = null
    var saveEventPerformanceError: Throwable? = null

    private val activeEventsFlow = MutableStateFlow<List<DemandResponseEvent>>(emptyList())

    var getParticipationSettingsCallCount = 0
        private set
    val saveEventPerformanceCalls = mutableListOf<EventPerformance>()

    override suspend fun getParticipationSettings(): ParticipationSettings {
        getParticipationSettingsCallCount++
        callLog.add("getParticipationSettings")
        return participationSettings
            ?: error("FakeVppRepository.participationSettings was not configured")
    }

    override suspend fun updateParticipationSettings(settings: ParticipationSettings) {
        participationSettings = settings
    }

    override fun observeActiveEvents(): StateFlow<List<DemandResponseEvent>> = activeEventsFlow

    override suspend fun getPastEvents(limit: Int): List<DemandResponseEvent> = emptyList()

    override suspend fun getPerformanceHistory(limit: Int): List<EventPerformance> = emptyList()

    override suspend fun saveEventPerformance(performance: EventPerformance) {
        saveEventPerformanceCalls.add(performance)
        callLog.add("saveEventPerformance")
        saveEventPerformanceError?.let { throw it }
    }

    override suspend fun getTotalStats(): VppStats = VppStats(
        totalEvents = 0,
        completedEvents = 0,
        totalEnergyReducedWh = 0.0,
        totalCO2SavedGrams = 0.0,
        averageReductionWatts = 0.0
    )
}
