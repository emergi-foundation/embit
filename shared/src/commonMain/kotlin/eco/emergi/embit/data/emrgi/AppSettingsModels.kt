package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.models.AnalyticsConsent
import eco.emergi.embit.domain.models.EnergyProductType
import eco.emergi.embit.domain.models.EventPriority
import eco.emergi.embit.domain.models.ParticipationSettings
import eco.emergi.embit.domain.models.SyncInterval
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
 * Per-field overrides for the `sync` key: only fields that differ from the baseline they were
 * edited against are non-null, so a field untouched by this device is never clobbered by a
 * stale snapshot of the rest of the section (see [EmrgiAppSettingsRepository]).
 */
@Serializable
internal data class SyncPatch(
    val autoSyncEnabled: Boolean? = null,
    val syncOnWifiOnly: Boolean? = null,
    val syncInterval: SyncInterval? = null,
    val maxBatchSize: Int? = null
) {
    fun isEmpty(): Boolean = autoSyncEnabled == null && syncOnWifiOnly == null &&
        syncInterval == null && maxBatchSize == null
}

internal fun SyncSettings.diff(baseline: SyncSettings): SyncPatch = SyncPatch(
    autoSyncEnabled = autoSyncEnabled.takeIf { it != baseline.autoSyncEnabled },
    syncOnWifiOnly = syncOnWifiOnly.takeIf { it != baseline.syncOnWifiOnly },
    syncInterval = syncInterval.takeIf { it != baseline.syncInterval },
    maxBatchSize = maxBatchSize.takeIf { it != baseline.maxBatchSize }
)

internal fun SyncSettings.applyPatch(patch: SyncPatch?): SyncSettings {
    if (patch == null) return this
    return copy(
        autoSyncEnabled = patch.autoSyncEnabled ?: autoSyncEnabled,
        syncOnWifiOnly = patch.syncOnWifiOnly ?: syncOnWifiOnly,
        syncInterval = patch.syncInterval ?: syncInterval,
        maxBatchSize = patch.maxBatchSize ?: maxBatchSize
    )
}

/** [newer]'s fields win; a field [newer] leaves untouched keeps [older]'s value. */
internal fun mergePatch(older: SyncPatch?, newer: SyncPatch): SyncPatch =
    if (older == null) newer else SyncPatch(
        autoSyncEnabled = newer.autoSyncEnabled ?: older.autoSyncEnabled,
        syncOnWifiOnly = newer.syncOnWifiOnly ?: older.syncOnWifiOnly,
        syncInterval = newer.syncInterval ?: older.syncInterval,
        maxBatchSize = newer.maxBatchSize ?: older.maxBatchSize
    )

/** Per-field overrides for the `preferences` key; see [SyncPatch]. */
@Serializable
internal data class PreferencesPatch(
    val location: String? = null,
    val energyProductType: EnergyProductType? = null,
    val notificationsEnabled: Boolean? = null,
    val optimalChargingEnabled: Boolean? = null,
    val vppParticipationEnabled: Boolean? = null,
    val theme: String? = null,
    val highContrastMode: Boolean? = null
)

internal fun UserPreferencesWire.diff(baseline: UserPreferencesWire): PreferencesPatch = PreferencesPatch(
    location = location.takeIf { it != baseline.location },
    energyProductType = energyProductType.takeIf { it != baseline.energyProductType },
    notificationsEnabled = notificationsEnabled.takeIf { it != baseline.notificationsEnabled },
    optimalChargingEnabled = optimalChargingEnabled.takeIf { it != baseline.optimalChargingEnabled },
    vppParticipationEnabled = vppParticipationEnabled.takeIf { it != baseline.vppParticipationEnabled },
    theme = theme.takeIf { it != baseline.theme },
    highContrastMode = highContrastMode.takeIf { it != baseline.highContrastMode }
)

internal fun UserPreferencesWire.applyPatch(patch: PreferencesPatch?): UserPreferencesWire {
    if (patch == null) return this
    return copy(
        location = patch.location ?: location,
        energyProductType = patch.energyProductType ?: energyProductType,
        notificationsEnabled = patch.notificationsEnabled ?: notificationsEnabled,
        optimalChargingEnabled = patch.optimalChargingEnabled ?: optimalChargingEnabled,
        vppParticipationEnabled = patch.vppParticipationEnabled ?: vppParticipationEnabled,
        theme = patch.theme ?: theme,
        highContrastMode = patch.highContrastMode ?: highContrastMode
    )
}

internal fun mergePatch(older: PreferencesPatch?, newer: PreferencesPatch): PreferencesPatch =
    if (older == null) newer else PreferencesPatch(
        location = newer.location ?: older.location,
        energyProductType = newer.energyProductType ?: older.energyProductType,
        notificationsEnabled = newer.notificationsEnabled ?: older.notificationsEnabled,
        optimalChargingEnabled = newer.optimalChargingEnabled ?: older.optimalChargingEnabled,
        vppParticipationEnabled = newer.vppParticipationEnabled ?: older.vppParticipationEnabled,
        theme = newer.theme ?: older.theme,
        highContrastMode = newer.highContrastMode ?: older.highContrastMode
    )

/** Per-field overrides for the `vpp` key; see [SyncPatch]. */
@Serializable
internal data class VppPatch(
    val enabled: Boolean? = null,
    val minimumPriority: EventPriority? = null,
    val allowBatterySaver: Boolean? = null,
    val allowBackgroundSync: Boolean? = null,
    val allowNetworkControl: Boolean? = null,
    val maxDurationMinutes: Int? = null
)

internal fun ParticipationSettings.diff(baseline: ParticipationSettings): VppPatch = VppPatch(
    enabled = enabled.takeIf { it != baseline.enabled },
    minimumPriority = minimumPriority.takeIf { it != baseline.minimumPriority },
    allowBatterySaver = allowBatterySaver.takeIf { it != baseline.allowBatterySaver },
    allowBackgroundSync = allowBackgroundSync.takeIf { it != baseline.allowBackgroundSync },
    allowNetworkControl = allowNetworkControl.takeIf { it != baseline.allowNetworkControl },
    maxDurationMinutes = maxDurationMinutes.takeIf { it != baseline.maxDurationMinutes }
)

internal fun ParticipationSettings.applyPatch(patch: VppPatch?): ParticipationSettings {
    if (patch == null) return this
    return copy(
        enabled = patch.enabled ?: enabled,
        minimumPriority = patch.minimumPriority ?: minimumPriority,
        allowBatterySaver = patch.allowBatterySaver ?: allowBatterySaver,
        allowBackgroundSync = patch.allowBackgroundSync ?: allowBackgroundSync,
        allowNetworkControl = patch.allowNetworkControl ?: allowNetworkControl,
        maxDurationMinutes = patch.maxDurationMinutes ?: maxDurationMinutes
    )
}

internal fun mergePatch(older: VppPatch?, newer: VppPatch): VppPatch =
    if (older == null) newer else VppPatch(
        enabled = newer.enabled ?: older.enabled,
        minimumPriority = newer.minimumPriority ?: older.minimumPriority,
        allowBatterySaver = newer.allowBatterySaver ?: older.allowBatterySaver,
        allowBackgroundSync = newer.allowBackgroundSync ?: older.allowBackgroundSync,
        allowNetworkControl = newer.allowNetworkControl ?: older.allowNetworkControl,
        maxDurationMinutes = newer.maxDurationMinutes ?: older.maxDurationMinutes
    )

/** Per-field overrides for the `analytics_consent` key; see [SyncPatch]. */
@Serializable
internal data class AnalyticsConsentPatch(
    val analyticsEnabled: Boolean? = null,
    val crashlyticsEnabled: Boolean? = null,
    val anonymousDataSharingEnabled: Boolean? = null,
    val personalizedRecommendationsEnabled: Boolean? = null,
    val consentTimestamp: Long? = null,
    val consentVersion: String? = null
)

internal fun AnalyticsConsent.diff(baseline: AnalyticsConsent): AnalyticsConsentPatch = AnalyticsConsentPatch(
    analyticsEnabled = analyticsEnabled.takeIf { it != baseline.analyticsEnabled },
    crashlyticsEnabled = crashlyticsEnabled.takeIf { it != baseline.crashlyticsEnabled },
    anonymousDataSharingEnabled = anonymousDataSharingEnabled.takeIf { it != baseline.anonymousDataSharingEnabled },
    personalizedRecommendationsEnabled =
        personalizedRecommendationsEnabled.takeIf { it != baseline.personalizedRecommendationsEnabled },
    consentTimestamp = consentTimestamp.takeIf { it != baseline.consentTimestamp },
    consentVersion = consentVersion.takeIf { it != baseline.consentVersion }
)

internal fun AnalyticsConsent.applyPatch(patch: AnalyticsConsentPatch?): AnalyticsConsent {
    if (patch == null) return this
    return copy(
        analyticsEnabled = patch.analyticsEnabled ?: analyticsEnabled,
        crashlyticsEnabled = patch.crashlyticsEnabled ?: crashlyticsEnabled,
        anonymousDataSharingEnabled = patch.anonymousDataSharingEnabled ?: anonymousDataSharingEnabled,
        personalizedRecommendationsEnabled =
            patch.personalizedRecommendationsEnabled ?: personalizedRecommendationsEnabled,
        consentTimestamp = patch.consentTimestamp ?: consentTimestamp,
        consentVersion = patch.consentVersion ?: consentVersion
    )
}

internal fun mergePatch(older: AnalyticsConsentPatch?, newer: AnalyticsConsentPatch): AnalyticsConsentPatch =
    if (older == null) newer else AnalyticsConsentPatch(
        analyticsEnabled = newer.analyticsEnabled ?: older.analyticsEnabled,
        crashlyticsEnabled = newer.crashlyticsEnabled ?: older.crashlyticsEnabled,
        anonymousDataSharingEnabled = newer.anonymousDataSharingEnabled ?: older.anonymousDataSharingEnabled,
        personalizedRecommendationsEnabled =
            newer.personalizedRecommendationsEnabled ?: older.personalizedRecommendationsEnabled,
        consentTimestamp = newer.consentTimestamp ?: older.consentTimestamp,
        consentVersion = newer.consentVersion ?: older.consentVersion
    )

/**
 * Locally-changed fields not yet confirmed persisted to the server, tracked per field (not as
 * whole section snapshots) so that merging a dirty edit onto a server document - whether a fresh
 * baseline fetch or a refetch after a 409 - only overrides the fields this device actually
 * changed and never clobbers a field another device changed in the same section (card EMBIT-A5).
 * Deliberately its own type (rather than reusing [AppSettingsWire]) so a local-only or offline
 * edit can never be mistaken for - or promoted into - a last-seen server document.
 */
@Serializable
internal data class DirtyEdits(
    val keys: Set<SettingsKey> = emptySet(),
    val sync: SyncPatch? = null,
    val preferences: PreferencesPatch? = null,
    val vpp: VppPatch? = null,
    val analyticsConsent: AnalyticsConsentPatch? = null
) {
    /**
     * Records the full per-field delta between [baseline] - the true last-seen server document,
     * never a dirty-merged snapshot - and [mutated] for [key]. [mutated] already carries forward
     * every previously-dirty field in this section (it was built by mutating the dirty-merged
     * current view, not [baseline] itself), so diffing it straight against [baseline] both
     * captures any field this edit newly changed *and* reconstructs "no longer different" for a
     * field an earlier edit changed but this one reverted back to [baseline]'s own value - unlike
     * merging the new diff over the previous patch, whose nulls can never clear a field the
     * previous patch had already set, so a reverted field would otherwise keep resurrecting the
     * stale override value (card EMBIT-A5, round 10 item 1).
     */
    fun with(key: SettingsKey, baseline: AppSettingsWire, mutated: AppSettingsWire): DirtyEdits = when (key) {
        SettingsKey.SYNC -> copy(keys = keys + key, sync = mutated.sync.diff(baseline.sync))
        SettingsKey.PREFERENCES -> copy(keys = keys + key, preferences = mutated.preferences.diff(baseline.preferences))
        SettingsKey.VPP -> copy(keys = keys + key, vpp = mutated.vpp.diff(baseline.vpp))
        SettingsKey.ANALYTICS_CONSENT ->
            copy(keys = keys + key, analyticsConsent = mutated.analyticsConsent.diff(baseline.analyticsConsent))
    }
}

/** Applies [dirty]'s per-field overrides onto [server]; server wins for any untouched field. */
internal fun mergeServerWithDirty(server: AppSettingsWire, dirty: DirtyEdits): AppSettingsWire = server.copy(
    sync = server.sync.applyPatch(dirty.sync),
    preferences = server.preferences.applyPatch(dirty.preferences),
    vpp = server.vpp.applyPatch(dirty.vpp),
    analyticsConsent = server.analyticsConsent.applyPatch(dirty.analyticsConsent)
)

/**
 * Folds [newer]'s per-field overrides on top of [base]'s - [newer]'s fields win wherever it
 * touches one. Used to adopt a local-only edit still sitting in the local-only cache bucket
 * (e.g. the process died before an earlier sign-in could migrate it in-memory) into whichever
 * member bucket is now active, without dropping that member's own already-dirty fields.
 */
internal fun mergeDirty(base: DirtyEdits, newer: DirtyEdits): DirtyEdits = DirtyEdits(
    keys = base.keys + newer.keys,
    sync = newer.sync?.let { mergePatch(base.sync, it) } ?: base.sync,
    preferences = newer.preferences?.let { mergePatch(base.preferences, it) } ?: base.preferences,
    vpp = newer.vpp?.let { mergePatch(base.vpp, it) } ?: base.vpp,
    analyticsConsent = newer.analyticsConsent?.let { mergePatch(base.analyticsConsent, it) } ?: base.analyticsConsent
)
