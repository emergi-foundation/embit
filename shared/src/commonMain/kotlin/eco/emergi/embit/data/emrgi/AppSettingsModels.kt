package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProductType
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.UserPreferences
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire shape of the `preferences` key inside [AppSettingsWire]. The server has no use for the
 * client-local [UserPreferences.userId] or per-field [UserPreferences.updatedAt] - both are
 * superseded by the document-level [AppSettingsWire.updatedAt] - so neither is sent or read here.
 */
@Serializable
internal data class UserPreferencesWire(
    val location: String = "CAISO_NORTH",
    @SerialName("energy_product_type") val energyProductType: EnergyProductType = EnergyProductType.STANDARD_GRID,
    @SerialName("notifications_enabled") val notificationsEnabled: Boolean = true,
    @SerialName("optimal_charging_enabled") val optimalChargingEnabled: Boolean = true,
    @SerialName("vpp_participation_enabled") val vppParticipationEnabled: Boolean = true,
    val theme: String = "system",
    @SerialName("high_contrast_mode") val highContrastMode: Boolean = false
)

internal fun UserPreferencesWire.toDomain(userId: String, updatedAt: Long): UserPreferences = UserPreferences(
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

internal fun UserPreferences.toWire(): UserPreferencesWire = UserPreferencesWire(
    location = location,
    energyProductType = energyProductType,
    notificationsEnabled = notificationsEnabled,
    optimalChargingEnabled = optimalChargingEnabled,
    vppParticipationEnabled = vppParticipationEnabled,
    theme = theme,
    highContrastMode = highContrastMode
)

/**
 * `GET`/`PUT /api/v1/me/app-settings` wire document (card EMBIT-A5): one [updatedAt] covers all
 * four keys, used as the optimistic-concurrency token documented on [EmrgiAppSettingsRepository].
 */
@Serializable
internal data class AppSettingsWire(
    val sync: SyncSettings = SyncSettings(),
    val preferences: UserPreferencesWire = UserPreferencesWire(),
    val vpp: ParticipationSettings = ParticipationSettings(),
    @SerialName("analytics_consent") val analyticsConsent: AnalyticsConsent = AnalyticsConsent(),
    @SerialName("updated_at") val updatedAt: Long = 0
)

/** One top-level key of [AppSettingsWire]. */
internal enum class SettingsKey { SYNC, PREFERENCES, VPP, ANALYTICS_CONSENT }

/**
 * Locally-changed keys not yet confirmed persisted to the server. Deliberately its own type
 * (rather than reusing [AppSettingsWire] with "changed" flags) so a local-only or offline edit
 * can never be mistaken for - or promoted into - a last-seen server document.
 */
@Serializable
internal data class DirtyEdits(
    val keys: Set<SettingsKey> = emptySet(),
    val sync: SyncSettings? = null,
    val preferences: UserPreferencesWire? = null,
    val vpp: ParticipationSettings? = null,
    val analyticsConsent: AnalyticsConsent? = null
) {
    /** Records [doc]'s current value for [key] as the locally-dirty value for that key. */
    fun with(key: SettingsKey, doc: AppSettingsWire): DirtyEdits = when (key) {
        SettingsKey.SYNC -> copy(keys = keys + key, sync = doc.sync)
        SettingsKey.PREFERENCES -> copy(keys = keys + key, preferences = doc.preferences)
        SettingsKey.VPP -> copy(keys = keys + key, vpp = doc.vpp)
        SettingsKey.ANALYTICS_CONSENT -> copy(keys = keys + key, analyticsConsent = doc.analyticsConsent)
    }
}

/** Applies [dirty]'s overrides onto [server]; server wins for any key not present in [dirty]. */
internal fun mergeServerWithDirty(server: AppSettingsWire, dirty: DirtyEdits): AppSettingsWire = server.copy(
    sync = dirty.sync ?: server.sync,
    preferences = dirty.preferences ?: server.preferences,
    vpp = dirty.vpp ?: server.vpp,
    analyticsConsent = dirty.analyticsConsent ?: server.analyticsConsent
)
