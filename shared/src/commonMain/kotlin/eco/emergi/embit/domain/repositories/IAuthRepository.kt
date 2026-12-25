package eco.emergi.embit.domain.repositories

import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import kotlinx.coroutines.flow.Flow

/**
 * Repository interface for Firebase-backed identity: phone and Google sign-in, plus
 * local-only mode for non-members. Session authorization (the emrgi bearer, minted by
 * exchanging a Firebase ID token) is a separate concern handled by `EmrgiSessionRepository`.
 */
interface IAuthRepository {
    /**
     * Observe the current Firebase authentication state as a Flow.
     * Emits updates when the user signs in or out.
     */
    fun observeAuthState(): Flow<AuthState>

    /**
     * Start Firebase phone-number verification: sends an SMS code to [phoneE164].
     * @param phoneE164 Phone number in E.164 format (e.g. "+15551234567")
     * @return Result indicating the code was sent, or why it was not
     */
    suspend fun startPhoneVerification(phoneE164: String): Result<Unit>

    /**
     * Confirm the SMS code sent by [startPhoneVerification] and complete phone sign-in.
     * @param code The verification code the user received by SMS
     * @return AuthResult indicating success or failure
     */
    suspend fun confirmCode(code: String): AuthResult

    /**
     * Sign in with Google authentication.
     * @param idToken Google ID token from the authentication flow
     * @return AuthResult indicating success or failure
     */
    suspend fun signInWithGoogle(idToken: String): AuthResult

    /**
     * Get a fresh Firebase ID token for the current user, to exchange for an emrgi session.
     * @param forceRefresh Force a refresh rather than using a locally cached token
     * @return The ID token, or null if no user is signed in
     */
    suspend fun getIdToken(forceRefresh: Boolean = false): String?

    /**
     * Sign out the current user.
     * @return Result indicating success or failure
     */
    suspend fun signOut(): Result<Unit>

    /**
     * Mark that the user chose to use the app without a Firebase/emrgi account. Never makes
     * a network call: every on-device feature keeps working for non-members.
     */
    fun continueLocalOnly()

    /**
     * Get the current authenticated user.
     * @return Current user if authenticated, null otherwise
     */
    suspend fun getCurrentUser(): User?

    /**
     * Check if a user is currently signed in.
     * @return true if authenticated, false otherwise
     */
    suspend fun isSignedIn(): Boolean
}
