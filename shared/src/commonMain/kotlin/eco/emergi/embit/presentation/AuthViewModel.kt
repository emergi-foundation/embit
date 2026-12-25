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

    private val _authState = MutableStateFlow<AuthState>(AuthState.Unauthenticated)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _currentUser = MutableStateFlow<User?>(null)
    val currentUser: StateFlow<User?> = _currentUser.asStateFlow()

    private val _isNewUser = MutableStateFlow(false)
    val isNewUser: StateFlow<Boolean> = _isNewUser.asStateFlow()

    init {
        observeFirebaseAuthState()
        observeSignedOut()
    }

    /**
     * Keeps [currentUser] in sync with Firebase-level auth state (e.g. phone auto-verification,
     * which signs in without going through [confirmCode], or an already-signed-in Firebase
     * session on app relaunch). Does not re-trigger the emrgi exchange on its own.
     */
    private fun observeFirebaseAuthState() {
        viewModelScope.launch {
            observeAuthStateUseCase().collect { state ->
                if (state is AuthState.Authenticated) {
                    _currentUser.value = state.user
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
        _currentUser.value = user

        val idToken = authRepository.getIdToken()
        if (idToken == null) {
            _uiState.value = AuthUiState.Error("Could not obtain an identity token")
            return
        }

        when (val state = sessionRepository.exchange(idToken, deviceIdentity.getOrCreateDeviceId())) {
            AuthState.SignedIn -> {
                _authState.value = state
                _uiState.value = AuthUiState.Success("Signed in successfully")
                _isNewUser.value = isNewUserUseCase()
                initializeDefaultPreferences()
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
     * The user chose to use the app without a Firebase/emrgi account. Never touches the
     * network: [IAuthRepository.continueLocalOnly] is a local-only state transition.
     */
    fun continueLocalOnly() {
        authRepository.continueLocalOnly()
        _authState.value = AuthState.Unauthenticated
        _currentUser.value = null
    }

    /**
     * Sign out the current user
     */
    fun signOut() {
        viewModelScope.launch {
            _uiState.value = AuthUiState.Loading

            signOutUseCase()
                .onSuccess {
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
