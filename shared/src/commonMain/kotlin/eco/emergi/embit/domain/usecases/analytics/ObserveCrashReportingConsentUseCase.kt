package eco.emergi.embit.domain.usecases.analytics

import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.repositories.IAnalyticsRepository
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * Whether crash reporting consent is currently granted. Re-subscribes to
 * [IAnalyticsRepository.getAnalyticsConsent] every time [ObserveAuthStateUseCase] emits a new
 * [eco.emergi.embit.domain.models.AuthState] - sign-in, sign-out, or anything else - instead of
 * collecting the consent flow once at app start. A consent source keyed on the current user
 * (e.g. a Firestore document) may only emit for whichever user was signed in when it was first
 * subscribed; re-subscribing on every auth change means a sign-in that happens after the app
 * has already started is observed too, rather than being stuck on the pre-sign-in value.
 * [eco.emergi.embit.domain.models.AnalyticsConsent.default] denies crash reporting, so "no
 * consent decision yet" (signed out, or signed in with nothing stored) is never treated as a
 * grant.
 *
 * A listener error from the consent source (e.g. a Firestore snapshot listener) is caught here
 * rather than left to cancel this flow's collector: it is logged and mapped to denied, and
 * observation resumes on the next auth state change instead of a single transient error
 * silently ending crash-reporting consent for the rest of the app's lifetime.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveCrashReportingConsentUseCase(
    private val observeAuthStateUseCase: ObserveAuthStateUseCase,
    private val analyticsRepository: IAnalyticsRepository
) {
    operator fun invoke(): Flow<Boolean> =
        observeAuthStateUseCase()
            .distinctUntilChanged()
            .flatMapLatest {
                analyticsRepository.getAnalyticsConsent()
                    .catch { error ->
                        println("ObserveCrashReportingConsentUseCase: consent source failed, treating as denied: ${error.message}")
                        emit(AnalyticsConsent.default())
                    }
            }
            .map { it.crashlyticsEnabled }
}
