package eco.emergi.embit.test.fakes

import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.repositories.IAuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Minimal fake implementation of [IAuthRepository] for testing. Only [getCurrentUser] and
 * [observeAuthState] are exercised by current call sites; the rest fail loudly if a test
 * exercises them without configuring the expectation, since this fake has no real backing
 * provider to delegate to.
 */
class FakeAuthRepository(currentUser: User? = null) : IAuthRepository {
    var currentUser: User? = currentUser
    private val authStateFlow = MutableStateFlow<AuthState>(
        currentUser?.let { AuthState.Authenticated(it) } ?: AuthState.Unauthenticated
    )

    override fun observeAuthState(): StateFlow<AuthState> = authStateFlow

    override suspend fun getCurrentUser(): User? = currentUser

    override suspend fun signInWithEmail(email: String, password: String): AuthResult =
        error("FakeAuthRepository.signInWithEmail was not configured")

    override suspend fun signUpWithEmail(email: String, password: String, displayName: String?): AuthResult =
        error("FakeAuthRepository.signUpWithEmail was not configured")

    override suspend fun signInWithGoogle(idToken: String): AuthResult =
        error("FakeAuthRepository.signInWithGoogle was not configured")

    override suspend fun signInAnonymously(): AuthResult =
        error("FakeAuthRepository.signInAnonymously was not configured")

    override suspend fun signOut(): Result<Unit> = Result.success(Unit)

    override suspend fun deleteAccount(): Result<Unit> = Result.success(Unit)

    override suspend fun sendPasswordResetEmail(email: String): Result<Unit> = Result.success(Unit)

    override suspend fun updateDisplayName(displayName: String): Result<Unit> = Result.success(Unit)

    override suspend fun updateEmail(newEmail: String): Result<Unit> = Result.success(Unit)

    override suspend fun updatePassword(newPassword: String): Result<Unit> = Result.success(Unit)

    override suspend fun isSignedIn(): Boolean = currentUser != null

    override suspend fun reloadUser(): Result<User?> = Result.success(currentUser)
}
