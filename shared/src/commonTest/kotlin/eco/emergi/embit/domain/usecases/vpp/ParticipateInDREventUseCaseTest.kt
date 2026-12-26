package eco.emergi.embit.domain.usecases.vpp

import eco.emergi.embit.domain.models.DemandResponseEvent
import eco.emergi.embit.domain.models.EventPerformance
import eco.emergi.embit.domain.models.EventPriority
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.test.fakes.FakeParticipationSettingsRepository
import eco.emergi.embit.test.fakes.FakeVppControlExecutor
import eco.emergi.embit.test.fakes.FakeVppRepository
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ParticipateInDREventUseCaseTest {

    private val callLog = mutableListOf<String>()
    private val fakeVppExecutor = FakeVppControlExecutor(callLog)
    private val fakeRepository = FakeVppRepository(callLog)
    private val fakeParticipationSettingsRepository = FakeParticipationSettingsRepository(callLog)
    private val useCase = ParticipateInDREventUseCase(fakeVppExecutor, fakeRepository, fakeParticipationSettingsRepository)

    // Test data
    private val testSettings = ParticipationSettings(
        enabled = true,
        minimumPriority = EventPriority.MEDIUM,
        allowBatterySaver = true,
        allowBackgroundSync = true,
        allowNetworkControl = true,
        maxDurationMinutes = 120
    )

    private val currentTime = Clock.System.now().toEpochMilliseconds()

    private val testEvent = DemandResponseEvent(
        eventId = "event-123",
        startTime = currentTime,
        endTime = currentTime + 60_000, // 1 minute from now
        targetReductionWatts = 50.0,
        priority = EventPriority.HIGH,
        message = "Test event",
        location = "California"
    )

    private val testPerformance = EventPerformance(
        eventId = "event-123",
        userId = "user-123",
        deviceId = "device-123",
        startTime = currentTime,
        endTime = currentTime + 60_000,
        baselinePowerWatts = 100.0,
        actualPowerWatts = 50.0,
        reductionWatts = 50.0,
        reductionPercentage = 50.0,
        actionsApplied = listOf("Battery Saver Mode"),
        completed = true
    )

    @Test
    fun shouldSuccessfullyParticipateInDREventAndReturnPerformance() = runTest {
        // Given
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = testPerformance

        // When
        val result = useCase(testEvent)

        // Then
        assertTrue(result.isSuccess)
        assertEquals(testPerformance, result.getOrNull())

        // Verify sequence of calls across both collaborators
        assertEquals(
            listOf("getParticipationSettings", "executeDemandResponse", "saveEventPerformance", "restoreNormalOperation"),
            callLog
        )
    }

    @Test
    fun shouldHandleExceptionDuringDREventExecution() = runTest {
        // Given
        val exception = Exception("Execution failed")
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseError = exception

        // When
        val result = useCase(testEvent)

        // Then
        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())

        // Verify executor was called but save was not
        assertEquals(1, fakeParticipationSettingsRepository.getParticipationSettingsCallCount)
        assertEquals(1, fakeVppExecutor.executeDemandResponseCalls.size)
        assertEquals(0, fakeRepository.saveEventPerformanceCalls.size)
        assertEquals(0, fakeVppExecutor.restoreNormalOperationCallCount)
    }

    @Test
    fun shouldHandleExceptionDuringSavePerformance() = runTest {
        // Given
        val exception = Exception("Save failed")
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = testPerformance
        fakeRepository.saveEventPerformanceError = exception

        // When
        val result = useCase(testEvent)

        // Then
        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())

        // Verify restore was not called
        assertEquals(1, fakeParticipationSettingsRepository.getParticipationSettingsCallCount)
        assertEquals(1, fakeVppExecutor.executeDemandResponseCalls.size)
        assertEquals(1, fakeRepository.saveEventPerformanceCalls.size)
        assertEquals(0, fakeVppExecutor.restoreNormalOperationCallCount)
    }

    @Test
    fun shouldNotWaitOrRestoreWhenEventHasAlreadyEnded() = runTest {
        // Given: Event that already ended
        val pastEvent = testEvent.copy(
            startTime = currentTime - 120_000, // 2 minutes ago
            endTime = currentTime - 60_000      // 1 minute ago
        )

        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = testPerformance

        // When
        val result = useCase(pastEvent)

        // Then
        assertTrue(result.isSuccess)

        // Verify restore was not called (event already ended)
        assertEquals(0, fakeVppExecutor.restoreNormalOperationCallCount)
    }

    @Test
    fun shouldHandleExceptionDuringRestoreOperation() = runTest {
        // Given
        val exception = Exception("Restore failed")
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = testPerformance
        fakeVppExecutor.restoreNormalOperationError = exception

        // When
        val result = useCase(testEvent)

        // Then
        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())
    }

    @Test
    fun shouldReturnIncompletePerformanceIfExecutorReturnsIncompleteEvent() = runTest {
        // Given
        val incompletePerformance = testPerformance.copy(completed = false)
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = incompletePerformance

        // When
        val result = useCase(testEvent)

        // Then
        assertTrue(result.isSuccess)
        val performance = result.getOrNull()
        assertFalse(performance?.completed ?: true)
    }

    @Test
    fun shouldHandleLowPriorityEventWithAppropriateSettings() = runTest {
        // Given
        val lowPriorityEvent = testEvent.copy(priority = EventPriority.LOW)
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = testPerformance

        // When
        val result = useCase(lowPriorityEvent)

        // Then
        assertTrue(result.isSuccess)
        assertEquals(1, fakeVppExecutor.executeDemandResponseCalls.size)
        assertEquals(lowPriorityEvent to testSettings, fakeVppExecutor.executeDemandResponseCalls.first())
    }

    @Test
    fun shouldHandleCriticalPriorityEvent() = runTest {
        // Given
        val criticalEvent = testEvent.copy(priority = EventPriority.CRITICAL)
        fakeParticipationSettingsRepository.participationSettings = testSettings
        fakeVppExecutor.executeDemandResponseResult = testPerformance.copy(reductionWatts = 75.0)

        // When
        val result = useCase(criticalEvent)

        // Then
        assertTrue(result.isSuccess)
        assertEquals(1, fakeVppExecutor.executeDemandResponseCalls.size)
        assertEquals(criticalEvent to testSettings, fakeVppExecutor.executeDemandResponseCalls.first())
    }
}
