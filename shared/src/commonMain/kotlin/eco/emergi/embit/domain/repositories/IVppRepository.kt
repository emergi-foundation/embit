package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.DemandResponseEvent
import eco.emergi.embit.domain.models.EventPerformance
import kotlinx.coroutines.flow.Flow

/**
 * Repository for Virtual Power Plant / Demand Response operations. Participation settings moved
 * to [IParticipationSettingsRepository] (`/api/v1/me/app-settings`, card EMBIT-A5).
 */
interface IVppRepository {
    /**
     * Observe active demand response events
     */
    fun observeActiveEvents(): Flow<List<DemandResponseEvent>>

    /**
     * Get all past events
     */
    suspend fun getPastEvents(limit: Int = 20): List<DemandResponseEvent>

    /**
     * Get performance history
     */
    suspend fun getPerformanceHistory(limit: Int = 20): List<EventPerformance>

    /**
     * Save event performance
     */
    suspend fun saveEventPerformance(performance: EventPerformance)

    /**
     * Get total statistics
     */
    suspend fun getTotalStats(): VppStats
}

/**
 * Overall VPP participation statistics
 */
data class VppStats(
    val totalEvents: Int,
    val completedEvents: Int,
    val totalEnergyReducedWh: Double,
    val totalCO2SavedGrams: Double,
    val averageReductionWatts: Double
)
