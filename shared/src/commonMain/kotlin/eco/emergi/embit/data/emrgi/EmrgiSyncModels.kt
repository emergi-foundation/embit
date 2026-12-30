package eco.emergi.embit.data.emrgi

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * `POST /api/v1/devices` request body. [fcmToken] carries a push token that arrived (via
 * [eco.emergi.embit.domain.repositories.ISyncRepository.updateFcmToken]) before the device had
 * a backend id, so it rides along with the very first registration instead of being dropped.
 */
@Serializable
internal data class DeviceRegistrationRequest(
    @SerialName("device_key") val deviceKey: String,
    val platform: String,
    val manufacturer: String,
    val model: String,
    @SerialName("os_version") val osVersion: String,
    @SerialName("app_version") val appVersion: String,
    @SerialName("fcm_token") val fcmToken: String? = null
)

/** `POST /api/v1/devices` response body. `id` is the backend's `member_device.id` (a uuid). */
@Serializable
internal data class DeviceRegistrationResponse(val id: String)

/** `PATCH /api/v1/devices/{id}` request body: update the device's FCM push token. */
@Serializable
internal data class DevicePatchRequest(
    @SerialName("fcm_token") val fcmToken: String
)

/** One item of a `POST /api/v1/devices/{id}/readings` request body, or of a restore page. */
@Serializable
internal data class ReadingWireModel(
    @SerialName("client_uuid") val clientUuid: String,
    @SerialName("recorded_at") val recordedAt: String,
    @SerialName("voltage_mv") val voltageMv: Int,
    @SerialName("current_ua") val currentUa: Long,
    @SerialName("temperature_c") val temperatureC: Float? = null,
    @SerialName("level_pct") val levelPct: Int,
    val state: String,
    @SerialName("charging_type") val chargingType: String? = null
)

/** `POST /api/v1/devices/{id}/readings` request body. */
@Serializable
internal data class ReadingsUploadRequest(val items: List<ReadingWireModel>)

/** One entry of a [ReadingsUploadResponse.rejected] list: a validation failure for one item. */
@Serializable
internal data class RejectedItem(
    @SerialName("client_uuid") val clientUuid: String,
    val reason: String = ""
)

/**
 * `POST /api/v1/devices/{id}/readings` response body. `accepted`/`duplicates` are counts;
 * `rejected` lists the items that failed validation (so everything else in the uploaded batch -
 * accepted and duplicates alike - is safe to mark synced locally). Unknown fields are ignored
 * (see [EmrgiApiClient]'s `Json { ignoreUnknownKeys = true }`).
 */
@Serializable
internal data class ReadingsUploadResponse(
    val accepted: Int,
    val duplicates: Int,
    val rejected: List<RejectedItem> = emptyList()
)

/** `GET /api/v1/devices/{id}/readings?since=&limit=` response body. */
@Serializable
internal data class RestorePageResponse(
    val items: List<ReadingWireModel> = emptyList(),
    @SerialName("next_since") val nextSince: String? = null
)
