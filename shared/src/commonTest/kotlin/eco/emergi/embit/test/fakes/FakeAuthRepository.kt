package eco.emergi.embit.test.fakes

import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.repositories.IAuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Minimal fake implementation of [IAuthRepository] for testing. Only [getCurrentUser] and
 * [observeAuthState] are exercised by current call sites; the rest fail loudly (or no-op, for
 * [continueLocalOnly]) if a test exercises them without configuring the expectation, since this
 * fake has no real backing provider to delegate to.
 */
class FakeAuthRepository(currentUser: User? = null) : IAuthRepository {
    var currentUser: User? = currentUser
    private val authStateFlow = MutableStateFlow<AuthState>(
        currentUser?.let { AuthState.Authenticated(it) } ?: AuthState.Unauthenticated
    )

    override fun observeAuthState(): StateFlow<AuthState> = authStateFlow

    override suspend fun getCurrentUser(): User? = currentUser

    override suspend fun startPhoneVerification(phoneE164: String): Result<Unit> =
        error("FakeAuthRepository.startPhoneVerification was not configured")

    override suspend fun confirmCode(code: String): AuthResult =
        error("FakeAuthRepository.confirmCode was not configured")

    override suspend fun signInWithGoogle(idToken: String): AuthResult =
        error("FakeAuthRepository.signInWithGoogle was not configured")

    override suspend fun getIdToken(forceRefresh: Boolean): String? =
        error("FakeAuthRepository.getIdToken was not configured")

    override suspend fun signOut(): Result<Unit> = Result.success(Unit)

    override fun continueLocalOnly() {
        // No-op: nothing for current call sites to assert on.
    }

    override suspend fun isSignedIn(): Boolean = currentUser != null
}
