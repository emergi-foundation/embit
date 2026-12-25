package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.AnalyticsConsent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** In-memory [IAnalyticsRepository] test double; avoids any Firestore dependency in commonTest. */
class FakeAnalyticsRepository(
    initialConsent: AnalyticsConsent = AnalyticsConsent.default()
) : IAnalyticsRepository {
    private val consentFlow = MutableStateFlow(initialConsent)

    fun setConsent(consent: AnalyticsConsent) {
        consentFlow.value = consent
    }

    override fun getAnalyticsConsent(): Flow<AnalyticsConsent> = consentFlow

    override suspend fun updateAnalyticsConsent(consent: AnalyticsConsent): Result<Unit> {
        consentFlow.value = consent
        return Result.success(Unit)
    }

    override suspend fun saveDailyHealthMetrics(date: String, metrics: Map<String, Any>): Result<Unit> =
        Result.success(Unit)

    override suspend fun saveDeviceProfile(deviceId: String, profile: Map<String, Any>): Result<Unit> =
        Result.success(Unit)

    override suspend fun contributeToGlobalStats(date: String, stats: Map<String, Any>): Result<Unit> =
        Result.success(Unit)
}
