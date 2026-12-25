package eco.emergi.embit.presentation

import eco.emergi.embit.data.emrgi.EmrgiApiClient
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.*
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
import kotlin.test.*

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

    private fun sessionRepository(engine: HttpClientEngine): EmrgiSessionRepository {
        val apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = tokenStore,
            signedOutSignal = signedOutSignal
        )
        return EmrgiSessionRepository(apiClient, tokenStore)
    }

    /** An engine that always exchanges successfully; used by tests not exercising the exchange outcome itself. */
    private fun signedInEngine(): HttpClientEngine = MockEngine {
        respond(content = """{"token":"session-abc"}""", status = HttpStatusCode.OK, headers = jsonHeaders)
    }

    private fun createViewModel(engine: HttpClientEngine = signedInEngine()): AuthViewModel {
        return AuthViewModel(
            observeAuthStateUseCase = observeAuthStateUseCase,
            startPhoneVerificationUseCase = startPhoneVerificationUseCase,
            confirmCodeUseCase = confirmCodeUseCase,
            signOutUseCase = signOutUseCase,
            getCurrentUserUseCase = getCurrentUserUseCase,
            signInWithGoogleUseCase = signInWithGoogleUseCase,
            isNewUserUseCase = isNewUserUseCase,
            authRepository = fakeAuthRepository,
            sessionRepository = sessionRepository(engine),
            deviceIdentity = deviceIdentity,
            signedOutSignal = signedOutSignal,
            userPreferencesRepository = fakeUserPreferencesRepository,
            viewModelScope = viewModelScope
        )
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
    fun signinwithgoogleThenExchange200SetsIsNewUserFlag() = runTest {
        val testUser = createTestUser(email = "google@example.com", displayName = "Google User")
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setGoogleSignInResult(AuthResult.Success(testUser))
        fakeUserPreferencesRepository.setIsNewUser(true)

        viewModel.signInWithGoogle("fake-google-id-token")
        viewModel.authState.first { it != AuthState.Unauthenticated }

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
        viewModel.authState.first { it != AuthState.Unauthenticated }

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
    fun aLaterSignedOutSignalMovesBackToUnauthenticated() = runTest {
        val testUser = createTestUser()
        val viewModel = createViewModel(signedInEngine())
        testDispatcher.scheduler.advanceUntilIdle()

        fakeAuthRepository.setConfirmCodeResult(AuthResult.Success(testUser))
        viewModel.confirmCode("123456")
        viewModel.authState.first { it != AuthState.Unauthenticated }
        assertEquals(AuthState.SignedIn, viewModel.authState.value)

        signedOutSignal.emit()
        viewModel.authState.first { it == AuthState.Unauthenticated }

        assertEquals(AuthState.Unauthenticated, viewModel.authState.value)
        assertNull(viewModel.currentUser.value)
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
        viewModel.authState.first { it != AuthState.Unauthenticated }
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

        override suspend fun signOut(): Result<Unit> = signOutResult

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
