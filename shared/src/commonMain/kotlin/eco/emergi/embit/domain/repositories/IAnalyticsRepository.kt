package eco.emergi.embit.domain.repositories

/**
 * Repository interface for analytics data operations.
 *
 * Manages aggregated analytics data in Firestore. Consent moved to
 * [IAnalyticsConsentRepository] (`/api/v1/me/app-settings`, card EMBIT-A5).
 */
interface IAnalyticsRepository {
    /**
     * Save daily battery health metrics to Firestore.
     *
     * @param date Date in "yyyy-MM-dd" format
     * @param metrics Map of metric name to value
     * @return Result indicating success or failure
     */
    suspend fun saveDailyHealthMetrics(
        date: String,
        metrics: Map<String, Any>
    ): Result<Unit>

    /**
     * Save device profile information to Firestore.
     *
     * @param deviceId Unique device identifier
     * @param profile Map of profile data
     * @return Result indicating success or failure
     */
    suspend fun saveDeviceProfile(
        deviceId: String,
        profile: Map<String, Any>
    ): Result<Unit>

    /**
     * Contribute to global anonymous statistics (if user has consented).
     *
     * @param date Date in "yyyy-MM-dd" format
     * @param stats Map of anonymous statistics
     * @return Result indicating success or failure
     */
    suspend fun contributeToGlobalStats(
        date: String,
        stats: Map<String, Any>
    ): Result<Unit>
}
