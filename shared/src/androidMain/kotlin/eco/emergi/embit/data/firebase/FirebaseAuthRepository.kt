package eco.emergi.embit.data.firebase

import android.app.Activity
import com.google.firebase.FirebaseException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.models.User
import eco.emergi.embit.domain.repositories.IAuthRepository
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Firebase implementation of the authentication repository.
 *
 * Handles phone and Google sign-in via Firebase Auth. Session authorization (the emrgi
 * bearer) is a separate concern, handled by `EmrgiSessionRepository`. [attachActivity] must
 * be called with the current host `Activity` before [startPhoneVerification], since Firebase's
 * phone-auth reCAPTCHA fallback requires one; the shared `IAuthRepository` interface stays
 * platform-agnostic by taking it out-of-band instead of as a method parameter.
 */
class FirebaseAuthRepository(
    private val firebaseAuth: FirebaseAuth = FirebaseAuth.getInstance()
) : IAuthRepository {

    @Volatile
    private var activity: Activity? = null

    @Volatile
    private var pendingVerificationId: String? = null

    fun attachActivity(activity: Activity) {
        this.activity = activity
    }

    override fun observeAuthState(): Flow<AuthState> = callbackFlow {
        val authStateListener = FirebaseAuth.AuthStateListener { auth ->
            val firebaseUser = auth.currentUser
            val authState = if (firebaseUser != null) {
                AuthState.Authenticated(firebaseUser.toUser())
            } else {
                AuthState.Unauthenticated
            }
            trySend(authState)
        }

        firebaseAuth.addAuthStateListener(authStateListener)

        // Send initial state
        val currentUser = firebaseAuth.currentUser
        trySend(
            if (currentUser != null) {
                AuthState.Authenticated(currentUser.toUser())
            } else {
                AuthState.Unauthenticated
            }
        )

        awaitClose { firebaseAuth.removeAuthStateListener(authStateListener) }
    }

    override suspend fun startPhoneVerification(phoneE164: String): Result<Unit> {
        val hostActivity = activity
            ?: return Result.failure(IllegalStateException("No host activity attached; call attachActivity() first"))

        return suspendCancellableCoroutine { continuation ->
            val callbacks = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
                override fun onVerificationCompleted(credential: PhoneAuthCredential) {
                    // Auto-retrieval: sign in immediately without waiting for confirmCode();
                    // observeAuthState() reflects the result once the sign-in task completes.
                    firebaseAuth.signInWithCredential(credential)
                    if (continuation.isActive) continuation.resume(Result.success(Unit))
                }

                override fun onVerificationFailed(e: FirebaseException) {
                    if (continuation.isActive) continuation.resume(Result.failure(e))
                }

                override fun onCodeSent(verificationId: String, token: PhoneAuthProvider.ForceResendingToken) {
                    pendingVerificationId = verificationId
                    if (continuation.isActive) continuation.resume(Result.success(Unit))
                }
            }

            val options = PhoneAuthOptions.newBuilder(firebaseAuth)
                .setPhoneNumber(phoneE164)
                .setTimeout(60L, TimeUnit.SECONDS)
                .setActivity(hostActivity)
                .setCallbacks(callbacks)
                .build()

            PhoneAuthProvider.verifyPhoneNumber(options)
        }
    }

    override suspend fun confirmCode(code: String): AuthResult {
        val verificationId = pendingVerificationId
            ?: return AuthResult.Failure("No verification in progress")

        return try {
            val credential = PhoneAuthProvider.getCredential(verificationId, code)
            val result = firebaseAuth.signInWithCredential(credential).await()
            val user = result.user?.toUser()
            if (user != null) {
                pendingVerificationId = null
                AuthResult.Success(user)
            } else {
                AuthResult.Failure("Sign in failed: User data not available")
            }
        } catch (e: FirebaseAuthException) {
            AuthResult.Failure(
                message = getErrorMessage(e.errorCode),
                code = e.errorCode
            )
        } catch (e: Exception) {
            AuthResult.Failure("Code confirmation failed: ${e.message ?: "Unknown error"}")
        }
    }

    override suspend fun signInWithGoogle(idToken: String): AuthResult {
        return try {
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            val result = firebaseAuth.signInWithCredential(credential).await()
            val user = result.user?.toUser()
            if (user != null) {
                AuthResult.Success(user)
            } else {
                AuthResult.Failure("Google sign in failed: User data not available")
            }
        } catch (e: FirebaseAuthException) {
            AuthResult.Failure(
                message = getErrorMessage(e.errorCode),
                code = e.errorCode
            )
        } catch (e: Exception) {
            AuthResult.Failure("Google sign in failed: ${e.message ?: "Unknown error"}")
        }
    }

    override suspend fun getIdToken(forceRefresh: Boolean): String? {
        return try {
            firebaseAuth.currentUser?.getIdToken(forceRefresh)?.await()?.token
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun signOut(): Result<Unit> {
        return try {
            pendingVerificationId = null
            firebaseAuth.signOut()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun continueLocalOnly() {
        // Must actually sign out of Firebase: a prior phone/Google sign-in (e.g. the user
        // chose local-only after landing on AuthState.NotAMember) would otherwise leave
        // Firebase reporting AuthState.Authenticated, which would make AppStateManager treat
        // the user as signed in and trigger sync even in local-only mode.
        pendingVerificationId = null
        firebaseAuth.signOut()
    }

    override suspend fun getCurrentUser(): User? {
        return firebaseAuth.currentUser?.toUser()
    }

    override suspend fun isSignedIn(): Boolean {
        return firebaseAuth.currentUser != null
    }

    /**
     * Extension function to convert Firebase User to domain User model
     */
    private fun com.google.firebase.auth.FirebaseUser.toUser(): User {
        return User(
            uid = uid,
            email = email,
            displayName = displayName,
            photoUrl = photoUrl?.toString(),
            isAnonymous = isAnonymous,
            createdAt = metadata?.creationTimestamp ?: 0L,
            lastSignInAt = metadata?.lastSignInTimestamp ?: 0L
        )
    }

    /**
     * Get user-friendly error messages from Firebase error codes
     */
    private fun getErrorMessage(errorCode: String): String {
        return when (errorCode) {
            "ERROR_INVALID_PHONE_NUMBER" -> "The phone number is invalid."
            "ERROR_INVALID_VERIFICATION_CODE" -> "The verification code is incorrect."
            "ERROR_SESSION_EXPIRED" -> "The verification code expired. Please request a new one."
            "ERROR_TOO_MANY_REQUESTS" -> "Too many attempts. Please try again later."
            "ERROR_OPERATION_NOT_ALLOWED" -> "This sign in method is not allowed."
            "ERROR_CREDENTIAL_ALREADY_IN_USE" -> "This credential is already associated with a different account."
            "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL" -> "An account already exists with the same identity but a different sign-in method."
            else -> "Authentication failed. Please try again."
        }
    }
}
