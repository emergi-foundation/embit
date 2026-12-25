package eco.emergi.embit.data.emrgi.dto

import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProductType
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.UserPreferences
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire format for the `preferences` section of `GET/PUT /api/v1/me/app-settings` (EMBIT-B6).
 * Excludes [UserPreferences.userId] and [UserPreferences.updatedAt]: the backend scopes the
 * document by the authenticated member and stamps it with [AppSettingsDocument.updatedAt], and
 * its pydantic schema is `extra="forbid"` so an extra field would turn into a 422.
 */
@Serializable
data class AppPreferencesDto(
    val location: String = "CAISO_NORTH",
    val energyProductType: EnergyProductType = EnergyProductType.STANDARD_GRID,
    val notificationsEnabled: Boolean = true,
    val optimalChargingEnabled: Boolean = true,
    val theme: String = "system",
    val highContrastMode: Boolean = false
) {
    fun toUserPreferences(userId: String, vppParticipationEnabled: Boolean, updatedAt: Long): UserPreferences =
        UserPreferences(
            userId = userId,
            location = location,
            energyProductType = energyProductType,
            notificationsEnabled = notificationsEnabled,
            optimalChargingEnabled = optimalChargingEnabled,
            vppParticipationEnabled = vppParticipationEnabled,
            theme = theme,
            highContrastMode = highContrastMode,
            updatedAt = updatedAt
        )

    companion object {
        fun from(preferences: UserPreferences): AppPreferencesDto = AppPreferencesDto(
            location = preferences.location,
            energyProductType = preferences.energyProductType,
            notificationsEnabled = preferences.notificationsEnabled,
            optimalChargingEnabled = preferences.optimalChargingEnabled,
            theme = preferences.theme,
            highContrastMode = preferences.highContrastMode
        )
    }
}

/**
 * Wire format for `GET/PUT /api/v1/me/app-settings` (EMBIT-B6): `{sync, preferences, vpp,
 * analytics_consent, updated_at}`. [updatedAt] is the server's optimistic-concurrency stamp: a
 * PUT echoes back the last-seen value and a stale one is rejected with 409.
 */
@Serializable
data class AppSettingsDocument(
    val sync: SyncSettings = SyncSettings(),
    val preferences: AppPreferencesDto = AppPreferencesDto(),
    val vpp: ParticipationSettings = ParticipationSettings(),
    @SerialName("analytics_consent") val analyticsConsent: AnalyticsConsent = AnalyticsConsent(),
    @SerialName("updated_at") val updatedAt: Long = 0L
)
