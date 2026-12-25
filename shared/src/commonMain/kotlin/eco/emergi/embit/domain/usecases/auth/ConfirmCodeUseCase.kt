package eco.emergi.embit.domain.usecases.auth

import eco.emergi.embit.domain.models.AuthResult
import eco.emergi.embit.domain.repositories.IAuthRepository

/**
 * Use case for confirming the SMS code sent during phone-number verification.
 *
 * Validates input and delegates to the authentication repository.
 */
class ConfirmCodeUseCase(
    private val authRepository: IAuthRepository
) {
    /**
     * Confirm the verification code and complete phone sign-in
     *
     * @param code The verification code the user received by SMS
     * @return AuthResult indicating success or failure
     */
    suspend operator fun invoke(code: String): AuthResult {
        if (code.isBlank()) {
            return AuthResult.Failure("Verification code cannot be empty")
        }

        return authRepository.confirmCode(code.trim())
    }
}
