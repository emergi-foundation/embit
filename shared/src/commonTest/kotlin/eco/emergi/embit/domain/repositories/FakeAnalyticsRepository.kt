package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.AnalyticsConsent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** In-memory [IAnalyticsConsentRepository] test double; avoids any network dependency in commonTest. */
class FakeAnalyticsRepository(
    initialConsent: AnalyticsConsent = AnalyticsConsent.default()
) : IAnalyticsConsentRepository {
    private val consentFlow = MutableStateFlow(initialConsent)
    private var pendingError: Throwable? = null

    fun setConsent(consent: AnalyticsConsent) {
        consentFlow.value = consent
    }

    /** The next [getAnalyticsConsent] collection throws [error] instead of emitting, simulating a listener error. */
    fun failNextGetAnalyticsConsentWith(error: Throwable) {
        pendingError = error
    }

    override fun getAnalyticsConsent(): Flow<AnalyticsConsent> = flow {
        pendingError?.let {
            pendingError = null
            throw it
        }
        emitAll(consentFlow)
    }

    override suspend fun updateAnalyticsConsent(consent: AnalyticsConsent): Result<Unit> {
        consentFlow.value = consent
        return Result.success(Unit)
    }

    override suspend fun retryPendingWrites(): Result<Unit> = Result.success(Unit)
}
