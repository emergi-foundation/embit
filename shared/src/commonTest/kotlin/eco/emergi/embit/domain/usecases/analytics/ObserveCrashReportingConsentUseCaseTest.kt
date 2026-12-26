package eco.emergi.embit.domain.usecases.analytics

import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.repositories.FakeAnalyticsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.usecases.auth.ObserveAuthStateUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Minimal [IAuthRepository] test double: only [observeAuthState] matters for this use case. */
private class FakeAuthRepository(initialState: AuthState = AuthState.Unauthenticated) : IAuthRepository {
    private val authStateFlow = MutableStateFlow(initialState)

    fun emit(state: AuthState) {
        authStateFlow.value = state
    }

    override fun observeAuthState(): Flow<AuthState> = authStateFlow
    override suspend fun startPhoneVerification(phoneE164: String): Result<Unit> = Result.success(Unit)
    override suspend fun confirmCode(code: String): AuthResult = AuthResult.Success(User("uid", "test@example.com"))
    override suspend fun signInWithGoogle(idToken: String): AuthResult = AuthResult.Success(User("uid", "test@example.com"))
    override suspend fun getIdToken(forceRefresh: Boolean): String? = null
    override suspend fun signOut(): Result<Unit> = Result.success(Unit)
    override fun continueLocalOnly() = Unit
    override suspend fun getCurrentUser(): User? = null
    override suspend fun isSignedIn(): Boolean = false
}

/**
 * [ObserveCrashReportingConsentUseCase] must never treat "no consent decision yet" as a grant,
 * and must keep observing consent across auth changes rather than only whatever was true at
 * subscribe time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveCrashReportingConsentUseCaseTest {

    @Test
    fun `a signed-out start with no stored consent never grants crash reporting`() = runTest(UnconfinedTestDispatcher()) {
        val authRepository = FakeAuthRepository(initialState = AuthState.Unauthenticated)
        val analyticsRepository = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.default())
        val useCase = ObserveCrashReportingConsentUseCase(ObserveAuthStateUseCase(authRepository), analyticsRepository)

        assertEquals(false, useCase().first())
    }

    @Test
    fun `an explicit grant is observed`() = runTest(UnconfinedTestDispatcher()) {
        val authRepository = FakeAuthRepository(initialState = AuthState.SignedIn)
        val analyticsRepository = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
        val useCase = ObserveCrashReportingConsentUseCase(ObserveAuthStateUseCase(authRepository), analyticsRepository)

        assertEquals(true, useCase().first())
    }

    @Test
    fun `a revoked consent is observed as denied again`() = runTest(UnconfinedTestDispatcher()) {
        val authRepository = FakeAuthRepository(initialState = AuthState.SignedIn)
        val analyticsRepository = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
        val useCase = ObserveCrashReportingConsentUseCase(ObserveAuthStateUseCase(authRepository), analyticsRepository)

        assertEquals(true, useCase().first())

        analyticsRepository.setConsent(AnalyticsConsent.minimalConsent())
        assertEquals(false, useCase().first())
    }

    @Test
    fun `signing in after the app has already started re-subscribes to consent`() = runTest(UnconfinedTestDispatcher()) {
        val authRepository = FakeAuthRepository(initialState = AuthState.Unauthenticated)
        val analyticsRepository = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.default())
        val useCase = ObserveCrashReportingConsentUseCase(ObserveAuthStateUseCase(authRepository), analyticsRepository)

        assertEquals(false, useCase().first(), "signed out, no stored consent: denied")

        authRepository.emit(AuthState.SignedIn)
        analyticsRepository.setConsent(AnalyticsConsent.fullConsent())
        assertEquals(true, useCase().first(), "sign-in picked up the consent granted afterward")
    }

    @Test
    fun `a listener error is denied not thrown, a later grant is still observed`() =
        runTest(UnconfinedTestDispatcher()) {
            val authRepository = FakeAuthRepository(initialState = AuthState.SignedIn)
            val analyticsRepository = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
            analyticsRepository.failNextGetAnalyticsConsentWith(RuntimeException("listener error"))
            val useCase = ObserveCrashReportingConsentUseCase(ObserveAuthStateUseCase(authRepository), analyticsRepository)

            assertEquals(false, useCase().first(), "a listener error must be denied, not thrown")

            // A distinct auth state change forces flatMapLatest to resubscribe to the consent
            // source; this time it succeeds and the grant is observed normally.
            authRepository.emit(AuthState.Unauthenticated)
            authRepository.emit(AuthState.SignedIn)
            analyticsRepository.setConsent(AnalyticsConsent.fullConsent())
            assertEquals(true, useCase().first(), "consent is still observed after the earlier error")
        }

    @Test
    fun `a continuous collector retries with backoff, no auth change`() = runTest(UnconfinedTestDispatcher()) {
        val authRepository = FakeAuthRepository(initialState = AuthState.SignedIn)
        val analyticsRepository = FakeAnalyticsRepository(initialConsent = AnalyticsConsent.fullConsent())
        analyticsRepository.failNextGetAnalyticsConsentWith(RuntimeException("listener error"))
        val useCase = ObserveCrashReportingConsentUseCase(ObserveAuthStateUseCase(authRepository), analyticsRepository)
        val results = mutableListOf<Boolean>()

        val job = launch { useCase().collect { results.add(it) } }
        advanceUntilIdle()
        job.cancel()

        assertEquals(
            listOf(false, true),
            results,
            "the error must be denied immediately, then the retry re-subscribes and observes the grant " +
                "already on the consent source - with no auth state change in between"
        )
    }
}
