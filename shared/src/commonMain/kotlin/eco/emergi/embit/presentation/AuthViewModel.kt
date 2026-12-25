package eco.emergi.embit.presentation

import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.domain.usecases.auth.*
import eco.emergi.embit.platform.DeviceIdentity
import eco.emergi.embit.platform.SignedOutSignal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/**
 * ViewModel for authentication screens.
 *
 * Firebase authenticates (phone or Google); a successful Firebase sign-in is exchanged for
 * an emrgi bearer session via [sessionRepository]. [authState] reflects that emrgi-authoritative
 * outcome: [AuthState.SignedIn], [AuthState.NotAMember] (local-only, with a join link) or
 * [AuthState.Unauthenticated] (signed out / never signed in / local-only by choice).
 */
class AuthViewModel(
    private val observeAuthStateUseCase: ObserveAuthStateUseCase,
    private val startPhoneVerificationUseCase: StartPhoneVerificationUseCase,
    private val confirmCodeUseCase: ConfirmCodeUseCase,
    private val signOutUseCase: SignOutUseCase,
    private val getCurrentUserUseCase: GetCurrentUserUseCase,
    private val signInWithGoogleUseCase: SignInWithGoogleUseCase,
    private val isNewUserUseCase: IsNewUserUseCase,
    private val authRepository: IAuthRepository,
    private val sessionRepository: EmrgiSessionRepository,
    private val deviceIdentity: DeviceIdentity,
    private val signedOutSignal: SignedOutSignal,
    private val userPreferencesRepository: IUserPreferencesRepository,
    private val viewModelScope: CoroutineScope
) {
    private val _uiState = MutableStateFlow<AuthUiState>(AuthUiState.Initial)
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    // Starts at Loading, not Unauthenticated: a freshly constructed ViewModel must not look
    // "signed out" merely because restoreSession() (launched below) hasn't resolved yet.
    private val _authState = MutableStateFlow<AuthState>(AuthState.Loading)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _currentUser = MutableStateFlow<User?>(null)
    val currentUser: StateFlow<User?> = _currentUser.asStateFlow()

    private val _isNewUser = MutableStateFlow(false)
    val isNewUser: StateFlow<Boolean> = _isNewUser.asStateFlow()

    // Guards completeFirebaseSignIn() against exchanging twice for the same Firebase user:
    // confirmCode()/signInWithGoogle() call it directly on their own success, and phone
    // auto-verification (onVerificationCompleted, with no confirmCode() call at all) can only
    // be observed via observeFirebaseAuthState() below — both paths funnel through the same
    // guard rather than duplicating "did we already exchange" bookkeeping.
    private var exchangedForUid: String? = null

    init {
        observeFirebaseAuthState()
        observeSignedOut()
        restoreSession()
    }

    /**
     * Validates any bearer already in [eco.emergi.embit.platform.TokenStore] against the
     * backend (`GET /api/v1/me` via [EmrgiSessionRepository.restoreSession]) instead of
     * trusting it blindly, and moves [authState] to the outcome. No stored bearer resolves to
     * [AuthState.Unauthenticated] without any network call.
     */
    private fun restoreSession() {
        viewModelScope.launch {
            sessionRepository.restoreSession()?.let { restored ->
                _authState.value = restored
            }
        }
    }

    /**
     * Keeps [currentUser] in sync with Firebase-level auth state, and triggers the emrgi
     * exchange for an Authenticated user who got there without [confirmCode] or
     * [signInWithGoogle] ever being called — namely phone auto-verification
     * (`onVerificationCompleted`, which signs in directly via Firebase with no SMS code to
     * confirm). [completeFirebaseSignIn]'s `exchangedForUid` guard makes this safe to call
     * unconditionally here even when the explicit flows already triggered it themselves.
     */
    private fun observeFirebaseAuthState() {
        viewModelScope.launch {
            observeAuthStateUseCase().collect { state ->
                if (state is AuthState.Authenticated) {
                    _currentUser.value = state.user
                    completeFirebaseSignIn(state.user)
                }
            }
        }
    }

    /**
     * Reacts to a 401 on any later emrgi call ([SignedOutSignal], fired by [EmrgiApiClient]):
     * drop back to signed-out state.
     */
    private fun observeSignedOut() {
        viewModelScope.launch {
            signedOutSignal.events.collect {
                exchangedForUid = null
                _authState.value = AuthState.Unauthenticated
                _currentUser.value = null
            }
        }
    }

    /**
     * Start Firebase phone-number verification: sends an SMS code to [phoneE164].
     */
    fun startPhoneVerification(phoneE164: String) {
        viewModelScope.launch {
            _uiState.value = AuthUiState.Loading

            startPhoneVerificationUseCase(phoneE164)
                .onSuccess {
                    _uiState.value = AuthUiState.Success("Verification code sent")
                }
                .onFailure { error ->
                    _uiState.value = AuthUiState.Error(error.message ?: "Failed to send verification code")
                }
        }
    }

    /**
     * Confirm the SMS code and, on success, exchange the Firebase ID token for an emrgi session.
     */
    fun confirmCode(code: String) {
        viewModelScope.launch {
            _uiState.value = AuthUiState.Loading

            when (val result = confirmCodeUseCase(code)) {
                is AuthResult.Success -> completeFirebaseSignIn(result.user)
                is AuthResult.Failure -> _uiState.value = AuthUiState.Error(result.message)
            }
        }
    }

    /**
     * Sign in with a Google ID token and, on success, exchange it for an emrgi session.
     */
    fun signInWithGoogle(idToken: String) {
        viewModelScope.launch {
            _uiState.value = AuthUiState.Loading

            when (val result = signInWithGoogleUseCase(idToken)) {
                is AuthResult.Success -> completeFirebaseSignIn(result.user)
                is AuthResult.Failure -> _uiState.value = AuthUiState.Error(result.message)
            }
        }
    }

    /**
     * Firebase authenticated [user]; exchange its ID token for an emrgi bearer session
     * (`POST /auth/firebase/exchange`) and move [authState] to the outcome.
     */
    private suspend fun completeFirebaseSignIn(user: User) {
        if (exchangedForUid == user.uid) return
        exchangedForUid = user.uid

        _currentUser.value = user

        val idToken = authRepository.getIdToken()
        if (idToken == null) {
            _uiState.value = AuthUiState.Error("Could not obtain an identity token")
            return
        }

        when (val state = sessionRepository.exchange(idToken, deviceIdentity.getOrCreateDeviceId())) {
            AuthState.SignedIn -> {
                // isNewUser is set before authState/uiState flip to their "signed in" value:
                // a collector reacting to either of those (e.g. LoginScreen's
                // LaunchedEffect(authState) reading isNewUser to decide where to navigate) must
                // never observe a stale/default isNewUser for a split second.
                _isNewUser.value = isNewUserUseCase()
                initializeDefaultPreferences()
                _authState.value = state
                _uiState.value = AuthUiState.Success("Signed in successfully")
            }
            is AuthState.NotAMember -> {
                _authState.value = state
                _uiState.value = AuthUiState.Success("Signed in; not yet an emrgi member")
            }
            is AuthState.Error -> {
                _authState.value = state
                _uiState.value = AuthUiState.Error(state.message)
            }
            else -> {
                _authState.value = AuthState.Unauthenticated
                _uiState.value = AuthUiState.Error("Sign-in failed")
            }
        }
    }

    /**
     * The user chose to use the app without a Firebase/emrgi account: signs out of Firebase
     * ([IAuthRepository.continueLocalOnly]) and clears any stored emrgi bearer
     * ([EmrgiSessionRepository.clearSession]) so a prior sign-in doesn't leave a stale session
     * (and, for anyone observing Firebase auth state, a stale "authenticated" signal) behind.
     * Neither step makes an HTTP request.
     */
    fun continueLocalOnly() {
        authRepository.continueLocalOnly()
        viewModelScope.launch { sessionRepository.clearSession() }
        exchangedForUid = null
        _authState.value = AuthState.Unauthenticated
        _currentUser.value = null
    }

    /**
     * Sign out the current user: Firebase sign-out plus clearing the emrgi bearer (and its
     * cached Ktor Auth token) so the very next request carries no Authorization header.
     */
    fun signOut() {
        viewModelScope.launch {
            _uiState.value = AuthUiState.Loading

            signOutUseCase()
                .onSuccess {
                    sessionRepository.clearSession()
                    exchangedForUid = null
                    _authState.value = AuthState.Unauthenticated
                    _currentUser.value = null
                    _uiState.value = AuthUiState.Success("Signed out successfully")
                }
                .onFailure { error ->
                    _uiState.value = AuthUiState.Error(
                        error.message ?: "Failed to sign out"
                    )
                }
        }
    }

    /**
     * Clear the new user flag after preferences setup is complete
     */
    fun clearNewUserFlag() {
        _isNewUser.value = false
    }

    /**
     * Get current authenticated user
     */
    fun getCurrentUser() {
        viewModelScope.launch {
            val user = getCurrentUserUseCase()
            _currentUser.value = user
        }
    }

    /**
     * Clear UI state (after showing a message)
     */
    fun clearUiState() {
        _uiState.value = AuthUiState.Initial
    }

    /**
     * Initialize default preferences for new users
     */
    private fun initializeDefaultPreferences() {
        viewModelScope.launch {
            try {
                // getUserPreferences() will automatically create defaults if none exist
                userPreferencesRepository.getUserPreferences()
            } catch (e: Exception) {
                // Silently fail - don't block sign-in flow
            }
        }
    }

    /**
     * Clean up when ViewModel is no longer needed
     */
    fun onCleared() {
        // No cleanup needed for auth
    }
}

/**
 * UI state for authentication screens
 */
sealed class AuthUiState {
    data object Initial : AuthUiState()
    data object Loading : AuthUiState()
    data class Success(val message: String) : AuthUiState()
    data class Error(val message: String) : AuthUiState()
}
