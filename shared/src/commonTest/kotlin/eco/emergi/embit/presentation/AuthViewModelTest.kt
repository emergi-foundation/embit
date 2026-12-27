package eco.emergi.embit.presentation

import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.data.emrgi.EmrgiApiClient
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.*
import eco.emergi.embit.domain.repositories.FakeAnalyticsRepository
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.domain.usecases.auth.*
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.DeviceIdentity
import eco.emergi.embit.platform.FakeTokenStore
import eco.emergi.embit.platform.SignedOutSignal
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlin.test.*

/** Stand-in for whatever `GET /api/v1/me` actually returns; only used to confirm a 200/401. */
@Serializable
private data class MeProbe(val ok: Boolean = true)

/**
 * Tests for AuthViewModel.
 *
 * Tests the Firebase (phone/Google) + emrgi-exchange authentication flow: phone verification,
 * Google sign-in, the emrgi session exchange outcomes (SignedIn / NotAMember / Error), local-only
 * mode, sign-out, and the signed-out signal fired by a later 401.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest {

    // Unconfined, not Standard: EmrgiSessionRepository.exchange() goes through a real
    // MockEngine HTTP round trip, which (per EmrgiApiClientTest) hops onto a real background
    // dispatcher rather than being virtual-time-controlled, so a StandardTestDispatcher's
    // advanceUntilIdle() cannot reliably drain it.
    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var viewModelScope: CoroutineScope
    private lateinit var fakeAuthRepository: FakeAuthRepository
    private lateinit var fakeUserPreferencesRepository: FakeUserPreferencesRepository
    private lateinit var tokenStore: FakeTokenStore
    private lateinit var signedOutSignal: SignedOutSignal
    private lateinit var deviceIdentity: DeviceIdentity

    // Real use cases with fake repositories
    private lateinit var observeAuthStateUseCase: ObserveAuthStateUseCase
    private lateinit var startPhoneVerificationUseCase: StartPhoneVerificationUseCase
    private lateinit var confirmCodeUseCase: ConfirmCodeUseCase
    private lateinit var signOutUseCase: SignOutUseCase
    private lateinit var getCurrentUserUseCase: GetCurrentUserUseCase
    private lateinit var signInWithGoogleUseCase: SignInWithGoogleUseCase
    private lateinit var isNewUserUseCase: IsNewUserUseCase

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    @BeforeTest
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        viewModelScope = CoroutineScope(testDispatcher)
        fakeAuthRepository = FakeAuthRepository()
        fakeUserPreferencesRepository = FakeUserPreferencesRepository()
        tokenStore = FakeTokenStore()
        signedOutSignal = DefaultSignedOutSignal()
        deviceIdentity = FakeDeviceIdentity()

        observeAuthStateUseCase = ObserveAuthStateUseCase(fakeAuthRepository)
        startPhoneVerificationUseCase = StartPhoneVerificationUseCase(fakeAuthRepository)
        confirmCodeUseCase = ConfirmCodeUseCase(fakeAuthRepository)
        signOutUseCase = SignOutUseCase(fakeAuthRepository)
        getCurrentUserUseCase = GetCurrentUserUseCase(fakeAuthRepository)
        signInWithGoogleUseCase = SignInWithGoogleUseCase(fakeAuthRepository)
        isNewUserUseCase = IsNewUserUseCase(fakeUserPreferencesRepository)
    }

    @AfterTest
    fun tearDown() {
        viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    /** An engine that always exchanges successfully; used by tests not exercising the exchange outcome itself. */
    private fun signedInEngine(): HttpClientEngine = MockEngine {
        respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
    }

    private fun createViewModel(engine: HttpClientEngine = signedInEngine()): AuthViewModel =
        createViewModelWithClient(engine).first

    /** Like [createViewModel], but also hands back the [EmrgiApiClient] so a test can make a follow-up request itself. */
    private fun createViewModelWithClient(
        engine: HttpClientEngine,
        analyticsRepository: FakeAnalyticsRepository = FakeAnalyticsRepository()
    ): Pair<AuthViewModel, EmrgiApiClient> {
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = signedOutSignal
        )
        val viewModel = AuthViewModel(
            observeAuthStateUseCase = observeAuthStateUseCase,
            startPhoneVerificationUseCase = startPhoneVerificationUseCase,
            confirmCodeUseCase = confirmCodeUseCase,
            signOutUseCase = signOutUseCase,
            getCurrentUserUseCase = getCurrentUserUseCase,
            signInWithGoogleUseCase = signInWithGoogleUseCase,
            isNewUserUseCase = isNewUserUseCase,
            authRepository = fakeAuthRepository,
            sessionRepository = EmrgiSessionRepository(apiClient, tokenStore),
            deviceIdentity = deviceIdentity,
            userPreferencesRepository = fakeUserPreferencesRepository,
            emrgiAnalytics = EmrgiAnalytics(
                apiClient = apiClient,
                analyticsRepository = analyticsRepository,
                tokenStore = tokenStore
            ),
            viewModelScope = viewModelScope
        )
        return viewModel to apiClient
    }

    @Test
    fun initialStateIsInitial() = runTest {
        val viewModel = createViewModel()

        assertTrue(viewModel.uiState.value is AuthUiState.Initial)
        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
    }

    @Test
    fun startPhoneVerificationSendsCodeAndShowsSuccessState() = runTest {
        val viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setStartPhoneVerificationResult(Result.success(Unit))

        viewModel.startPhoneVerification("+15551234567")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Success)
        assertEquals("Verification code sent", (state as AuthUiState.Success).message)
    }

    @Test
    fun startPhoneVerificationFailureShowsErrorState() = runTest {
        val viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setStartPhoneVerificationResult(Result.failure(Exception("SMS quota exceeded")))

        viewModel.startPhoneVerification("+15551234567")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Error)
        assertEquals("SMS quota exceeded", (state as AuthUiState.Error).message)
    }

    @Test
    fun confirmCodeThenExchange200MovesToSignedIn() = runTest {
        val testUser = createTestUser()
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Success(testUser))

        viewModel.confirmCode("123456")
        viewModel.uiState.first { it is AuthUiState.Success || it is AuthUiState.Error }

        assertEquals(AuthState.SignedIn, viewModel.authState.value)
        assertEquals(testUser, viewModel.currentUser.value)
        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Success)
    }

    @Test
    fun confirmCodeWithWrongCodeShowsErrorStateAndNeverExchanges() = runTest {
        val failingEngine = MockEngine { fail("exchange must not be called when confirmCode fails") }
        val viewModel = createViewModel(failingEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Failure("Invalid verification code"))

        viewModel.confirmCode("000000")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Error)
        assertEquals("Invalid verification code", (state as AuthUiState.Error).message)
        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
    }

    @Test
    fun phoneAutoVerificationWithoutConfirmCodeRunsTheExchangeAndSignsIn() = runTest {
        // Firebase's onVerificationCompleted signs the user in directly (no SMS code, so
        // confirmCode() is never called); the only signal the ViewModel gets is Firebase's own
        // auth state turning Authenticated. Modeled here by driving the fake's state directly.
        val testUser = createTestUser()
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        viewModel.authState.first { it == AuthState.SignedIn }

        assertEquals(AuthState.SignedIn, viewModel.authState.value)
        assertEquals(testUser, viewModel.currentUser.value)
    }

    @Test
    fun confirmCodeFollowedByAFirebaseAuthStateEchoDoesNotExchangeTwice() = runTest {
        // In production, Firebase's own authStateListener also reports Authenticated for the
        // same sign-in confirmCode() just completed; that echo (modeled here via emitAuthState)
        // must not trigger a second exchange.
        val testUser = createTestUser()
        var exchangeCount = 0
        val engine = MockEngine {
            exchangeCount += 1
            respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val viewModel = createViewModel(engine)
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Success(testUser))
        viewModel.confirmCode("123456")
        viewModel.authState.first { it == AuthState.SignedIn }

        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, exchangeCount)
    }

    @Test
    fun aValidatedStoredBearerPreventsReExchangingTheStillPersistedFirebaseUser() = runTest {
        // A valid stored bearer plus a persisted Firebase user (as if a previous session
        // already exchanged it): restoreSession() validates the bearer first, and the
        // persisted Firebase user below must never be re-exchanged once that is settled.
        val testUser = createTestUser()
        // Set on the existing fake *before* the ViewModel is constructed, so its Firebase
        // auth state is already "Authenticated" by the time observeFirebaseAuthState() starts
        // collecting - modeling a Firebase sign-in persisted from a previous app launch.
        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        fakeAuthRepository.setCurrentUser(testUser)
        tokenStore.saveToken("valid-bearer")
        var exchangeCalled = false
        val meEngine = MockEngine { request ->
            if (request.url.encodedPath == "/auth/firebase/exchange") {
                exchangeCalled = true
            }
            respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }

        val viewModel = createViewModel(meEngine)
        viewModel.authState.first { it == AuthState.SignedIn }
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(exchangeCalled, "a validated stored bearer must never fall through to re-exchanging the persisted Firebase user")
        assertEquals("valid-bearer", tokenStore.getToken())
    }

    @Test
    fun authMethodUsedIsSetToPhoneAssoonAsVerificationStartsSoAutoVerifyIsAttributedCorrectly() = runTest {
        val testUser = createTestUser()
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(viewModel.authMethodUsed.value)

        fakeAuthRepository.setStartPhoneVerificationResult(Result.success(Unit))
        viewModel.startPhoneVerification("+15551234567")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("phone", viewModel.authMethodUsed.value)

        // Phone auto-verification: Firebase signs in directly, no confirmCode() call at all.
        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        viewModel.authState.first { it == AuthState.SignedIn }

        assertEquals("phone", viewModel.authMethodUsed.value)
    }

    @Test
    fun transientExchangeFailureClearsTheGuardSoARetryForTheSameUidExchangesAgain() = runTest {
        val testUser = createTestUser()
        var exchangeAttempts = 0
        val engine = MockEngine {
            exchangeAttempts += 1
            if (exchangeAttempts == 1) {
                respond(content = "", status = HttpStatusCode.InternalServerError)
            } else {
                respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
        }
        val viewModel = createViewModel(engine)
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Success(testUser))
        viewModel.confirmCode("123456")
        viewModel.authState.first { it is AuthState.Error }

        // Retry for the same Firebase user (e.g. the user tapping sign-in again): must perform
        // the exchange again rather than being silently skipped by the exchangedForUid guard.
        viewModel.confirmCode("123456")
        viewModel.authState.first { it == AuthState.SignedIn }

        assertEquals(2, exchangeAttempts)
    }

    @Test
    fun signinwithgoogleThenExchange200SetsIsNewUserFlag() = runTest {
        val testUser = createTestUser(email = "google@example.com", displayName = "Google User")
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setGoogleSignInResult(AuthResult.Success(testUser))
        fakeUserPreferencesRepository.setIsNewUser(true)

        viewModel.signInWithGoogle("fake-google-id-token")
        viewModel.authState.first { it == AuthState.SignedIn }

        assertEquals(AuthState.SignedIn, viewModel.authState.value)
        assertTrue(viewModel.isNewUser.value)
        assertTrue(fakeUserPreferencesRepository.wasGetPreferencesCalled)
    }

    @Test
    fun signinwithgoogleThenExchange403MovesToNotAMember() = runTest {
        val testUser = createTestUser(email = "google@example.com")
        val forbiddenEngine = MockEngine {
            respond(
                content = """{"detail":"not a member","join_url":"https://www.emrgi.coop/join"}""",
                status = HttpStatusCode.Forbidden,
                headers = jsonHeaders
            )
        }
        val viewModel = createViewModel(forbiddenEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setGoogleSignInResult(AuthResult.Success(testUser))

        viewModel.signInWithGoogle("fake-google-id-token")
        viewModel.authState.first { it is AuthState.NotAMember }

        val state = viewModel.authState.value
        assertTrue(state is AuthState.NotAMember)
        assertEquals("https://www.emrgi.coop/join", (state as AuthState.NotAMember).joinUrl)
        assertNull(tokenStore.getToken())
    }

    @Test
    fun signinwithgoogleFirebaseFailureShowsErrorAndNeverExchanges() = runTest {
        val failingEngine = MockEngine { fail("exchange must not be called when Google sign-in fails") }
        val viewModel = createViewModel(failingEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setGoogleSignInResult(AuthResult.Failure("Google sign in failed"))

        viewModel.signInWithGoogle("bad-token")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Error)
        assertEquals("Google sign in failed", (state as AuthUiState.Error).message)
    }

    @Test
    fun continueLocalOnlyMakesNoHttpRequestAndStaysUnauthenticated() = runTest {
        val failingEngine = MockEngine { fail("local-only mode must never make an HTTP request") }
        val viewModel = createViewModel(failingEngine)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.continueLocalOnly()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
        assertNull(viewModel.currentUser.value)
        assertTrue(fakeAuthRepository.continueLocalOnlyCalled)
    }

    @Test
    fun firebaseGoingUnauthenticatedMovesBackToUnauthenticated() = runTest {
        // AuthViewModel no longer collects SignedOutSignal itself (EMBIT-A18): that signal's
        // one app-scoped handler lives in AppStateManager, which reacts to a backend 401 by
        // calling IAuthRepository.signOut() - this models the resulting Firebase auth state
        // change, which is what this ViewModel actually observes.
        val testUser = createTestUser()
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Success(testUser))
        viewModel.confirmCode("123456")
        viewModel.authState.first { it == AuthState.SignedIn }
        assertEquals(AuthState.SignedIn, viewModel.authState.value)

        fakeAuthRepository.emitAuthState(AuthState.Unauthenticated)
        viewModel.authState.first { it == AuthState.Unauthenticated }

        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
        assertNull(viewModel.currentUser.value)
    }

    @Test
    fun aFreshViewModelWithNoStoredBearerIsUnauthenticatedWithoutAnyHttpCall() = runTest {
        val failingEngine = MockEngine { fail("no HTTP request should be made when there is no stored bearer") }

        val viewModel = createViewModel(failingEngine)

        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
    }

    @Test
    fun aFreshViewModelWithAStoredBearerStaysLoadingThenSignsInOnceGetMeSucceeds() = runTest {
        tokenStore.saveToken("stored-bearer")
        var requestedPath: String? = null
        val meEngine = MockEngine { request ->
            requestedPath = request.url.encodedPath
            respond(content = """{"ok":true}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }

        val viewModel = createViewModel(meEngine)

        // Whatever authState reads before this resolves (Loading, by construction — see
        // AuthViewModel's _authState initializer), it must never have been Unauthenticated,
        // i.e. the ViewModel must never have looked "signed out" merely because it was new.
        assertNotEquals(AuthState.Unauthenticated, viewModel.authState.value)

        viewModel.authState.first { it == AuthState.SignedIn }

        assertEquals("/api/v1/me", requestedPath)
        assertEquals("stored-bearer", tokenStore.getToken())
    }

    @Test
    fun aFreshViewModelWithAStaleStoredBearerIsSignedOutAndTheTokenIsCleared() = runTest {
        tokenStore.saveToken("stale-bearer")
        val meEngine = MockEngine { respond(content = "", status = HttpStatusCode.Unauthorized) }

        val viewModel = createViewModel(meEngine)

        viewModel.authState.first { it == AuthState.Unauthenticated }

        assertNull(tokenStore.getToken())
    }

    @Test
    fun aFreshViewModelWithAStoredBearerAndA503OnGetMeKeepsTheBearerAndNeverReExchanges() = runTest {
        // A network error or 5xx from GET /api/v1/me must not be treated like a 401: the
        // bearer stays in TokenStore and the still-persisted Firebase user below must never
        // be re-exchanged - only AuthState surfaces as "signed in, but unverified" (EMBIT-A18).
        val testUser = createTestUser()
        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        fakeAuthRepository.setCurrentUser(testUser)
        tokenStore.saveToken("stored-bearer")
        var exchangeCalled = false
        val meEngine = MockEngine { request ->
            if (request.url.encodedPath == "/auth/firebase/exchange") exchangeCalled = true
            respond(content = "", status = HttpStatusCode.ServiceUnavailable)
        }

        val viewModel = createViewModel(meEngine)
        viewModel.authState.first { it == AuthState.SignedInUnverified }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(AuthState.SignedInUnverified, viewModel.authState.value)
        assertEquals("stored-bearer", tokenStore.getToken())
        assertFalse(
            exchangeCalled,
            "a transient /me failure must never fall through to re-exchanging the persisted Firebase user"
        )
    }

    @Test
    fun restoreSession401WithStillActiveFirebaseUserDoesNotTriggerANewExchange() = runTest {
        // A 401 on restoreSession() clears the bearer and (asynchronously, via AppStateManager's
        // app-scoped handler) signs Firebase out too, but Firebase may still report this uid as
        // Authenticated for a moment after the 401. That must not mint a fresh bearer out from
        // under the sign-out in flight (EMBIT-A18 round 4 item 3).
        val testUser = createTestUser()
        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        fakeAuthRepository.setCurrentUser(testUser)
        tokenStore.saveToken("stale-bearer")
        var exchangeCalled = false
        val meEngine = MockEngine { request ->
            if (request.url.encodedPath == "/auth/firebase/exchange") exchangeCalled = true
            respond(content = "", status = HttpStatusCode.Unauthorized)
        }

        val viewModel = createViewModel(meEngine)
        viewModel.authState.first { it == AuthState.Unauthenticated }
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(exchangeCalled, "a 401 restore must not let a still-active Firebase user trigger a fresh exchange")
        assertNull(tokenStore.getToken())
    }

    @Test
    fun aPersistedFirebaseUserWithNoStoredBearerIsExchangedExactlyOnce() = runTest {
        // restoreSessionOutcome() returns NoBearer here (empty TokenStore), as opposed to
        // Rejected (a 401): exchangedForUid must stay unset in that case, or the Authenticated
        // emission just below would wrongly be treated as already exchanged and skip the
        // member's very first exchange entirely (EMBIT-A18 round 5 item 2).
        val testUser = createTestUser()
        fakeAuthRepository.emitAuthState(AuthState.Authenticated(testUser))
        fakeAuthRepository.setCurrentUser(testUser)
        var exchangeCount = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/auth/firebase/exchange") exchangeCount += 1
            respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }

        val viewModel = createViewModel(engine)
        viewModel.authState.first { it == AuthState.SignedIn }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, exchangeCount, "a persisted Firebase user with no stored bearer must be exchanged exactly once")
        assertEquals("session-abc", tokenStore.getToken())
    }

    @Test
    fun aStoredValidBearerKeepsSignedInStateWhenFirebaseReportsNoUser() = runTest {
        // The very first Unauthenticated emission from Firebase's own auth state (modeled here
        // by moving the fake straight to Unauthenticated before construction, so it is the
        // first value observeFirebaseAuthState() collects) must not overwrite a bearer session
        // restoreSession() just confirmed (EMBIT-A18 round 4 item 4).
        tokenStore.saveToken("valid-bearer")
        val meEngine = MockEngine { respond(content = """{"id":"member-1"}""", status = HttpStatusCode.OK, headers = jsonHeaders) }
        fakeAuthRepository.emitAuthState(AuthState.Unauthenticated)

        val viewModel = createViewModel(meEngine)
        viewModel.authState.first { it == AuthState.SignedIn }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            AuthState.SignedIn,
            viewModel.authState.value,
            "the initial Firebase Unauthenticated emission must not overwrite a valid restored emrgi session"
        )
        assertEquals("valid-bearer", tokenStore.getToken())
    }

    @Test
    fun signoutClearsTheStoredBearerAndTheNextRequestCarriesNoAuthorizationHeader() = runTest {
        var capturedAuthHeader: String? = "unset"
        val engine = MockEngine { request ->
            capturedAuthHeader = request.headers[HttpHeaders.Authorization]
            respond(content = """{"ok":true}""", status = HttpStatusCode.OK, headers = jsonHeaders)
        }
        val (viewModel, apiClient) = createViewModelWithClient(engine)
        testDispatcher.scheduler.advanceUntilIdle()
        // Saved after construction so it doesn't trigger init's restoreSession() racing with
        // the signOut() below; this test is only about signOut() clearing the bearer.
        tokenStore.saveToken("session-token")
        fakeAuthRepository.setSignOutResult(Result.success(Unit))

        viewModel.signOut()
        viewModel.uiState.first { it is AuthUiState.Success || it is AuthUiState.Error }

        assertNull(tokenStore.getToken())

        apiClient.get<MeProbe>("/api/v1/me")

        assertNull(capturedAuthHeader, "the request right after signOut() must carry no Authorization header")
    }

    @Test
    fun continueLocalOnlyClearsTheStoredBearer() = runTest {
        val failingEngine = MockEngine { fail("local-only mode must never make an HTTP request") }
        val viewModel = createViewModel(failingEngine)
        testDispatcher.scheduler.advanceUntilIdle()
        // Saved after construction so it doesn't trigger init's restoreSession() against the
        // failing engine; this test is only about continueLocalOnly() itself making no request.
        tokenStore.saveToken("session-token")

        viewModel.continueLocalOnly()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(fakeAuthRepository.continueLocalOnlyCalled)
        assertNull(tokenStore.getToken())
        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
    }

    @Test
    fun signoutSucceedsAndShowsSuccessState() = runTest {
        val viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setSignOutResult(Result.success(Unit))

        viewModel.signOut()
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Success)
        assertEquals("Signed out successfully", (state as AuthUiState.Success).message)
        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
    }

    @Test
    fun signoutStillSignsOutWhenTheAnalyticsConsentLookupFails() = runTest {
        val analyticsRepository = FakeAnalyticsRepository()
        analyticsRepository.failNextGetAnalyticsConsentWith(RuntimeException("consent source unavailable"))
        val engine = MockEngine { respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders) }
        val (viewModel, _) = createViewModelWithClient(engine, analyticsRepository)
        testDispatcher.scheduler.advanceUntilIdle()
        tokenStore.saveToken("session-token")
        fakeAuthRepository.setSignOutResult(Result.success(Unit))

        // emrgiAnalytics.flush() runs before signOutUseCase() inside signOut(); a thrown
        // consent lookup there must not prevent the rest of sign-out from running.
        viewModel.signOut()
        viewModel.uiState.first { it is AuthUiState.Success || it is AuthUiState.Error }

        assertTrue(fakeAuthRepository.signOutCalled)
        assertNull(tokenStore.getToken())
        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Success, "expected sign-out to still succeed despite the consent lookup failure")
    }

    @Test
    fun signoutFailureShowsErrorState() = runTest {
        val viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setSignOutResult(Result.failure(Exception("Network error")))

        viewModel.signOut()
        testDispatcher.scheduler.advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state is AuthUiState.Error)
        assertEquals("Network error", (state as AuthUiState.Error).message)
    }

    @Test
    fun getcurrentuserUpdatesCurrentUserState() = runTest {
        val viewModel = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val testUser = createTestUser()
        fakeAuthRepository.setCurrentUser(testUser)

        viewModel.getCurrentUser()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(testUser, viewModel.currentUser.value)
    }

    @Test
    fun clearnewuserflagResetsFlag() = runTest {
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setGoogleSignInResult(AuthResult.Success(createTestUser()))
        fakeUserPreferencesRepository.setIsNewUser(true)
        viewModel.signInWithGoogle("token")
        viewModel.authState.first { it == AuthState.SignedIn }
        assertTrue(viewModel.isNewUser.value)

        viewModel.clearNewUserFlag()

        assertFalse(viewModel.isNewUser.value)
    }

    @Test
    fun clearuistateResetsToInitial() = runTest {
        val viewModel = createViewModel()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Success(createTestUser()))
        viewModel.confirmCode("123456")
        viewModel.uiState.first { it is AuthUiState.Success || it is AuthUiState.Error }
        assertTrue(viewModel.uiState.value is AuthUiState.Success)

        viewModel.clearUiState()

        assertTrue(viewModel.uiState.value is AuthUiState.Initial)
    }

    // Helper to create test user
    private fun createTestUser(
        uid: String = "test-uid-123",
        email: String = "test@example.com",
        displayName: String = "Test User"
    ): User {
        return User(
            uid = uid,
            email = email,
            displayName = displayName,
            photoUrl = null,
            isAnonymous = false,
            createdAt = Clock.System.now().toEpochMilliseconds(),
            lastSignInAt = Clock.System.now().toEpochMilliseconds()
        )
    }

    private class FakeDeviceIdentity(private val id: String = "device-key-123") : DeviceIdentity {
        override fun getOrCreateDeviceId(): String = id
    }

    // Fake implementations
    private class FakeAuthRepository : IAuthRepository {
        private val authStateFlow = MutableStateFlow<AuthState>(AuthState.Loading)
        private var currentUser: User? = null
        private var startPhoneVerificationResult: Result<Unit> = Result.success(Unit)
        private var confirmCodeResult: AuthResult = AuthResult.Success(User("uid", "test@example.com"))
        private var googleSignInResult: AuthResult = AuthResult.Success(User("uid", "google@example.com"))
        private var signOutResult: Result<Unit> = Result.success(Unit)
        var continueLocalOnlyCalled = false
            private set
        var signOutCalled = false
            private set

        fun setCurrentUser(user: User?) {
            currentUser = user
        }

        fun emitAuthState(state: AuthState) {
            authStateFlow.value = state
        }

        fun setStartPhoneVerificationResult(result: Result<Unit>) {
            startPhoneVerificationResult = result
        }

        fun setConfirmCodeResult(result: AuthResult) {
            confirmCodeResult = result
        }

        fun setGoogleSignInResult(result: AuthResult) {
            googleSignInResult = result
        }

        fun setSignOutResult(result: Result<Unit>) {
            signOutResult = result
        }

        override fun observeAuthState(): Flow<AuthState> = authStateFlow

        override suspend fun startPhoneVerification(phoneE164: String): Result<Unit> = startPhoneVerificationResult

        override suspend fun confirmCode(code: String): AuthResult {
            (confirmCodeResult as? AuthResult.Success)?.let { currentUser = it.user }
            return confirmCodeResult
        }

        override suspend fun signInWithGoogle(idToken: String): AuthResult {
            (googleSignInResult as? AuthResult.Success)?.let { currentUser = it.user }
            return googleSignInResult
        }

        override suspend fun getIdToken(forceRefresh: Boolean): String? = "fake-firebase-id-token"

        override suspend fun signOut(): Result<Unit> {
            signOutCalled = true
            // Mirrors FirebaseAuthRepository, where firebaseAuth.signOut() always runs and
            // its AuthStateListener always reports Unauthenticated afterwards, regardless of
            // the Result this method itself returns.
            currentUser = null
            authStateFlow.value = AuthState.Unauthenticated
            return signOutResult
        }

        override fun continueLocalOnly() {
            continueLocalOnlyCalled = true
        }

        override suspend fun getCurrentUser(): User? = currentUser

        override suspend fun isSignedIn(): Boolean = currentUser != null
    }

    private class FakeUserPreferencesRepository : IUserPreferencesRepository {
        var wasGetPreferencesCalled = false

        // IsNewUserUseCase derives "new user" from how recently preferences were updated,
        // so the fake must drive that signal through updatedAt rather than a separate flag.
        private var preferencesUpdatedAt: Long = Clock.System.now().toEpochMilliseconds()

        private fun currentPreferences() = UserPreferences(
            userId = "test-uid",
            location = "CAISO_NORTH",
            updatedAt = preferencesUpdatedAt
        )

        fun setIsNewUser(isNew: Boolean) {
            preferencesUpdatedAt = if (isNew) {
                Clock.System.now().toEpochMilliseconds()
            } else {
                Clock.System.now().toEpochMilliseconds() - 120_000L
            }
        }

        override suspend fun getUserPreferences(): Result<UserPreferences> {
            wasGetPreferencesCalled = true
            return Result.success(currentPreferences())
        }

        override fun observeUserPreferences(): Flow<UserPreferences> = flowOf(currentPreferences())

        override suspend fun saveUserPreferences(preferences: UserPreferences): Result<Unit> = Result.success(Unit)

        override suspend fun updateLocation(location: String): Result<Unit> = Result.success(Unit)

        override suspend fun updateEnergyProduct(energyProduct: EnergyProduct): Result<Unit> = Result.success(Unit)

        override suspend fun updateNotificationsEnabled(enabled: Boolean): Result<Unit> = Result.success(Unit)

        override suspend fun updateOptimalChargingEnabled(enabled: Boolean): Result<Unit> = Result.success(Unit)

        override suspend fun updateTheme(theme: String): Result<Unit> = Result.success(Unit)

        override suspend fun updateHighContrastMode(enabled: Boolean): Result<Unit> = Result.success(Unit)
    }
}
