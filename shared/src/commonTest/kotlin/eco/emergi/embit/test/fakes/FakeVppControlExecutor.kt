package eco.emergi.embit.test.fakes

import eco.emergi.embit.domain.models.DemandResponseEvent
import eco.emergi.embit.domain.models.EventPerformance
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.PowerMeasurement
import eco.emergi.embit.domain.vpp.VppControlExecutor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Fake implementation of VppControlExecutor for testing.
 *
 * Records every call it receives (optionally into a [callLog] shared with another
 * fake so cross-collaborator call order can be asserted) and lets a test configure
 * the result or exception each method should produce.
 */
class FakeVppControlExecutor(
    private val callLog: MutableList<String> = mutableListOf()
) : VppControlExecutor {
    var executeDemandResponseResult: EventPerformance? = null
    var executeDemandResponseError: Throwable? = null
    var restoreNormalOperationError: Throwable? = null

    val executeDemandResponseCalls = mutableListOf<Pair<DemandResponseEvent, ParticipationSettings>>()
    var restoreNormalOperationCallCount = 0
        private set

    override suspend fun executeDemandResponse(
        event: DemandResponseEvent,
        settings: ParticipationSettings
    ): EventPerformance {
        executeDemandResponseCalls.add(event to settings)
        callLog.add("executeDemandResponse")
        executeDemandResponseError?.let { throw it }
        return executeDemandResponseResult
            ?: error("FakeVppControlExecutor.executeDemandResponseResult was not configured")
    }

    override suspend fun restoreNormalOperation() {
        restoreNormalOperationCallCount++
        callLog.add("restoreNormalOperation")
        restoreNormalOperationError?.let { throw it }
    }

    override suspend fun getCurrentPowerMeasurement(): PowerMeasurement {
        error("FakeVppControlExecutor.getCurrentPowerMeasurement is not used by these tests")
    }

    override fun observePowerConsumption(): Flow<PowerMeasurement> = emptyFlow()
}
