package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.AnalyticsConsent
import kotlinx.coroutines.flow.Flow

/** Repository for the `analytics_consent` key of the `/api/v1/me/app-settings` document. */
interface IAnalyticsConsentRepository : IAppSettingsRepository {
    /**
     * Observe the user's analytics consent preferences.
     *
     * @return Flow of AnalyticsConsent
     */
    fun getAnalyticsConsent(): Flow<AnalyticsConsent>

    /**
     * Update the user's analytics consent preferences.
     *
     * @param consent Updated consent preferences
     * @return Result indicating success or failure
     */
    suspend fun updateAnalyticsConsent(consent: AnalyticsConsent): Result<Unit>
}
