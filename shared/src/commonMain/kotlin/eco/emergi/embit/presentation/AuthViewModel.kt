package eco.emergi.embit.presentation

import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import eco.emergi.embit.domain.usecases.auth.*
import eco.emergi.embit.platform.DeviceIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/**
 * ViewModel for authentication screens.
 *
 * Firebase authenticates (phone or Google); a successful Firebase sign-in is exchanged for
 * an emrgi bearer session via [sessionRepository]. [authState] reflects that emrgi-authoritative
 * outcome: [AuthState.SignedIn], [AuthState.SignedInUnverified] (stored bearer kept but not
 * yet re-confirmed), [AuthState.NotAMember] (local-only, with a join link) or
 * [AuthState.Unauthenticated] (signed out / never signed in / local-only by choice).
 *
 * A backend 401 (`SignedOutSignal`, fired by [eco.emergi.embit.data.emrgi.EmrgiApiClient]) is
 * *not* collected here: that signal's one app-scoped handler lives in `AppStateManager`
 * (androidApp), so Firebase sign-out on a 401 never depends on a ViewModel being alive
 * (EMBIT-A18). This ViewModel instead reacts to Firebase's own auth state turning
 * [AuthState.Unauthenticated] in [observeFirebaseAuthState], which is what that handler's
 * `IAuthRepository.signOut()` call ultimately produces.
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
    private val userPreferencesRepository: IUserPreferencesRepository,
    private val emrgiAnalytics: EmrgiAnalytics,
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

    // Set as soon as the corresponding flow *starts* (not once it succeeds), so a phone
    // auto-verification (onVerificationCompleted, which never calls confirmCode()) is still
    // attributed to "phone" rather than left unknown.
    private val _authMethodUsed = MutableStateFlow<String?>(null)
    val authMethodUsed: StateFlow<String?> = _authMethodUsed.asStateFlow()

    // Guards completeFirebaseSignIn() against exchanging twice for the same Firebase user:
    // confirmCode()/signInWithGoogle() call it directly on their own success, and phone
    // auto-verification (onVerificationCompleted, with no confirmCode() call at all) can only
    // be observed via observeFirebaseAuthState() below — both paths funnel through the same
    // guard rather than duplicating "did we already exchange" bookkeeping.
    private var exchangedForUid: String? = null

    // Round 4 item 4: the first emission from observeFirebaseAuthState() may be a default
    // Unauthenticated (Firebase's own cached user hasn't loaded yet) rather than an actual
    // sign-out; that must not stomp a bearer session restoreSessionThenObserveFirebase() just
    // confirmed or provisionally kept. Only the *first* such emission is suppressed - any later
    // one (a real sign-out, including the one AppStateManager triggers on a 401) still applies.
    private var hasObservedFirebaseAuthState = false

    init {
        viewModelScope.launch { restoreSessionThenObserveFirebase() }
    }

    /**
     * Validates any bearer already in [eco.emergi.embit.platform.TokenStore] against the
     * backend (`GET /api/v1/me` via [EmrgiSessionRepository.restoreSessionOutcome]) instead of
     * trusting it blindly, and moves [authState] to the outcome, before starting to observe
     * Firebase auth state. A [EmrgiSessionRepository.RestoreOutcome.TransientFailure] (network
     * error or 5xx) leaves the bearer in place, surfaced here as [AuthState.SignedInUnverified]
     * rather than falling through to re-exchange the persisted Firebase user below (EMBIT-A18).
     *
     * [exchangedForUid] is set from the current Firebase user for every outcome *except*
     * [EmrgiSessionRepository.RestoreOutcome.NoBearer]: a
     * [EmrgiSessionRepository.RestoreOutcome.Rejected] (401) clears the bearer and triggers
     * `AppStateManager`'s `IAuthRepository.signOut()` asynchronously, so Firebase may still
     * report this uid as Authenticated for a moment after that rejection, and that window must
     * not mint a fresh bearer out from under the sign-out in flight (round 4 item 3) - same for
     * [EmrgiSessionRepository.RestoreOutcome.Validated]/
     * [EmrgiSessionRepository.RestoreOutcome.TransientFailure], which already settled (or
     * provisionally kept) a session for this uid. A Firebase user with *no* bearer to restore in
     * the first place, though, genuinely needs its very first exchange to run below, so this
     * guard must stay unset there (EMBIT-A18 round 5 item 2).
     */
    private suspend fun restoreSessionThenObserveFirebase() {
        val outcome = sessionRepository.restoreSessionOutcome()
        _authState.value = when (outcome) {
            EmrgiSessionRepository.RestoreOutcome.Validated -> AuthState.SignedIn
            EmrgiSessionRepository.RestoreOutcome.TransientFailure -> AuthState.SignedInUnverified
            EmrgiSessionRepository.RestoreOutcome.Rejected,
            EmrgiSessionRepository.RestoreOutcome.NoBearer -> AuthState.Unauthenticated
        }
        if (outcome != EmrgiSessionRepository.RestoreOutcome.NoBearer) {
            authRepository.getCurrentUser()?.let { exchangedForUid = it.uid }
        }
        observeFirebaseAuthState()
    }

    /**
     * Keeps [currentUser] in sync with Firebase-level auth state, triggers the emrgi exchange
     * for an Authenticated user who got there without [confirmCode] or [signInWithGoogle] ever
     * being called — namely phone auto-verification (`onVerificationCompleted`, which signs in
     * directly via Firebase with no SMS code to confirm) — and drops back to signed-out state
     * whenever Firebase itself turns Unauthenticated, e.g. because `AppStateManager`'s
     * app-scoped handler called [IAuthRepository.signOut] in reaction to a backend 401
     * (EMBIT-A18), not just this ViewModel's own [signOut]. [completeFirebaseSignIn]'s
     * `exchangedForUid` guard makes the Authenticated branch safe to call unconditionally here
     * even when an explicit flow already triggered it itself.
     *
     * The very first Unauthenticated emission is treated specially (EMBIT-A18 round 4 item 4):
     * if [restoreSessionThenObserveFirebase] already settled [authState] on a validated or
     * provisionally-kept bearer session (SignedIn / SignedInUnverified), that first emission is
     * just Firebase's own cached user not having loaded yet, not a real sign-out, and must not
     * stomp the restored session. Any later Unauthenticated emission - including the one
     * `AppStateManager`'s 401 handler ultimately produces - still signs this ViewModel out.
     */
    private fun observeFirebaseAuthState() {
        viewModelScope.launch {
            observeAuthStateUseCase().collect { state ->
                // "First emission" is the first value this flow produces at all (e.g. a fake
                // test repository's initial AuthState.Loading counts too), not merely the first
                // Authenticated/Unauthenticated one - otherwise a real sign-out arriving after
                // only a Loading emission would be wrongly treated as the suppressible first one.
                val isFirstEmission = !hasObservedFirebaseAuthState
                hasObservedFirebaseAuthState = true
                when (state) {
                    is AuthState.Authenticated -> {
                        _currentUser.value = state.user
                        completeFirebaseSignIn(state.user)
                    }
                    AuthState.Unauthenticated -> {
                        val suppressInitialEmission = isFirstEmission &&
                            (_authState.value == AuthState.SignedIn || _authState.value == AuthState.SignedInUnverified)
                        if (!suppressInitialEmission) {
                            exchangedForUid = null
                            _authMethodUsed.value = null
                            _authState.value = AuthState.Unauthenticated
                            _currentUser.value = null
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    /**
     * Start Firebase phone-number verification: sends an SMS code to [phoneE164].
     */
    fun startPhoneVerification(phoneE164: String) {
        _authMethodUsed.value = "phone"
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
        _authMethodUsed.value = "google"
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
     * (`POST /auth/firebase/exchange`) and move [authState] to the outcome. [exchangedForUid]
     * is recorded only once that exchange reaches an authoritative outcome (SignedIn or
     * NotAMember), not merely on attempting it: a transient failure (5xx/network, mapped to
     * [AuthState.Error]) leaves it unset, so a retry for the same uid (e.g. the user tapping
     * sign-in again) performs the exchange again instead of being silently skipped.
     */
    private suspend fun completeFirebaseSignIn(user: User) {
        if (exchangedForUid == user.uid) return

        _currentUser.value = user
        emrgiAnalytics.track(EmrgiAnalytics.LOGIN_REQUESTED)

        val idToken = authRepository.getIdToken()
        if (idToken == null) {
            _uiState.value = AuthUiState.Error("Could not obtain an identity token")
            return
        }

        when (val state = sessionRepository.exchange(idToken, deviceIdentity.getOrCreateDeviceId())) {
            AuthState.SignedIn -> {
                exchangedForUid = user.uid
                emrgiAnalytics.track(EmrgiAnalytics.LOGIN_COMPLETED)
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
                exchangedForUid = user.uid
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
        _authMethodUsed.value = null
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

            // Flush while the bearer/consent are still valid, before clearing the session
            // below - a partial queued batch must go out on sign-out, not be dropped by it.
            emrgiAnalytics.flush()

            signOutUseCase()
                .onSuccess {
                    sessionRepository.clearSession()
                    exchangedForUid = null
                    _authMethodUsed.value = null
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
