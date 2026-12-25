package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.AnalyticsConsent

/**
 * The analytics-consent slice of `GET/PUT /api/v1/me/app-settings` (EMBIT-B6). Distinct from
 * [IAnalyticsRepository], which owns aggregated health-metric/device-profile uploads and is
 * unrelated to this settings document.
 */
interface IAnalyticsConsentRepository {
    suspend fun getAnalyticsConsent(): Result<AnalyticsConsent>
    suspend fun saveAnalyticsConsent(consent: AnalyticsConsent): Result<Unit>
}
