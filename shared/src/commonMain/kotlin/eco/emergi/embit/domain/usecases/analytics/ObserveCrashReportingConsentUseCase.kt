package eco.emergi.embit.domain.usecases.analytics

import eco.emergi.embit.domain.repositories.IAnalyticsConsentRepository
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whether crash reporting consent is currently granted. Re-subscribes to
 * [IAnalyticsConsentRepository.getAnalyticsConsent] every time [ObserveAuthStateUseCase] emits a new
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
 * rather than left to cancel this flow's collector: it is logged, mapped to denied, and the
 * subscription itself is retried with backoff ([retryWhen], not catch-and-complete) so a single
 * continuous collector keeps observing consent after a transient error even when the auth state
 * never changes, instead of relying on the next auth state change to resubscribe.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveCrashReportingConsentUseCase(
    private val observeAuthStateUseCase: ObserveAuthStateUseCase,
    private val analyticsRepository: IAnalyticsConsentRepository
) {
    operator fun invoke(): Flow<Boolean> =
        observeAuthStateUseCase()
            .distinctUntilChanged()
            .flatMapLatest {
                analyticsRepository.getAnalyticsConsent()
                    .map { it.crashlyticsEnabled }
                    .catch { error ->
                        println("ObserveCrashReportingConsentUseCase: consent source failed, treating as denied: ${error.message}")
                        emit(false)
                        throw error
                    }
                    .retryWhen { _, attempt ->
                        delay((RETRY_BASE_DELAY_MS * (attempt + 1)).milliseconds)
                        true
                    }
            }

    private companion object {
        const val RETRY_BASE_DELAY_MS = 500L
    }
}
