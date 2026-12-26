package eco.emergi.embit.domain.usecases.auth

import eco.emergi.embit.domain.repositories.IAuthRepository

/**
 * Use case for starting Firebase phone-number verification.
 *
 * Validates the phone number format and delegates to the authentication repository.
 */
class StartPhoneVerificationUseCase(
    private val authRepository: IAuthRepository
) {
    /**
     * Send an SMS verification code to [phoneE164]
     *
     * @param phoneE164 Phone number in E.164 format (e.g. "+15551234567")
     * @return Result indicating the code was sent, or why it was not
     */
    suspend operator fun invoke(phoneE164: String): Result<Unit> {
        if (phoneE164.isBlank() || !phoneE164.startsWith("+")) {
            return Result.failure(
                IllegalArgumentException("Phone number must be in E.164 format, e.g. +15551234567")
            )
        }

        return authRepository.startPhoneVerification(phoneE164)
    }
}
