package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.SyncStateStore
import eco.emergi.embit.domain.models.DeviceInfo
import eco.emergi.embit.domain.models.SyncResult
import eco.emergi.embit.domain.models.SyncSettings
import eco.emergi.embit.domain.models.SyncStatus
import eco.emergi.embit.domain.models.SyncableBatteryReading
import eco.emergi.embit.domain.repositories.IBatteryRepository
import eco.emergi.embit.domain.repositories.ISyncRepository
import eco.emergi.embit.platform.TokenStore
import io.ktor.http.encodeURLQueryComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * [ISyncRepository] implementation over the emrgi backend, replacing the previous Firestore
 * sync. Registers the device via `POST /api/v1/devices`, uploads unsynced readings via
 * `POST /api/v1/devices/{id}/readings` in batches of at most [MAX_BATCH_ITEMS] items and
 * [maxBatchBytes] bytes serialized (splitting further on a 413 as a fallback), and restores
 * historical readings via `GET /api/v1/devices/{id}/readings?since=&limit=`, paging until the
 * backend reports no further `next_since`. A 429 persists a not-before timestamp in
 * [syncStateStore] so later runs skip the request entirely until that window passes. Both the
 * readings endpoints are gated behind the `embit_sync_v1` feature flag: a 404 there means the
 * flag is off, not a missing resource.
 *
 * Sync settings and the device list are not yet backed by a backend endpoint (that lands with
 * the `/me/app-settings` card); they are persisted locally via [syncStateStore] in the
 * meantime so [eco.emergi.embit.domain.usecases.sync.GetSyncSettingsUseCase] and friends keep
 * working end to end.
 */
class EmrgiSyncRepository(
    private val apiClient: EmrgiApiClient,
    private val batteryRepository: IBatteryRepository,
    private val syncStateStore: SyncStateStore,
    private val tokenStore: TokenStore,
    private val clock: Clock = Clock.System,
    private val maxBatchBytes: Int = MAX_BATCH_BYTES
) : ISyncRepository {

    private val json = Json { ignoreUnknownKeys = true }
    private val syncStatusFlow = MutableStateFlow(SyncStatus())

    override suspend fun registerDevice(deviceInfo: DeviceInfo): Result<Unit> {
        val request = DeviceRegistrationRequest(
            deviceKey = deviceInfo.deviceId,
            platform = "android",
            manufacturer = deviceInfo.manufacturer,
            model = deviceInfo.deviceModel,
            osVersion = deviceInfo.osVersion,
            appVersion = deviceInfo.appVersion
        )
        return when (val result = apiClient.post<DeviceRegistrationResponse, DeviceRegistrationRequest>(DEVICES_PATH, request)) {
            is EmrgiResult.Success -> {
                syncStateStore.set(KEY_DEVICE_ID, result.data.id)
                Result.success(Unit)
            }
            is EmrgiResult.Failure -> Result.failure(Exception(describe(result.error)))
        }
    }

    override suspend fun getUserDevices(): Result<List<DeviceInfo>> =
        when (val result = apiClient.get<List<DeviceRegistrationResponse>>(DEVICES_PATH)) {
            is EmrgiResult.Success -> Result.success(
                result.data.map {
                    DeviceInfo(
                        deviceId = it.id,
                        deviceName = "",
                        deviceModel = "",
                        osVersion = "",
                        appVersion = "",
                        lastActiveTimestamp = 0
                    )
                }
            )
            is EmrgiResult.Failure -> Result.failure(Exception(describe(result.error)))
        }

    override suspend fun syncBatteryReadings(readings: List<SyncableBatteryReading>): SyncResult {
        if (readings.isEmpty()) return SyncResult.Success(0, nowMillis())
        val deviceId = syncStateStore.get(KEY_DEVICE_ID)
            ?: return SyncResult.Failure("Device not registered")

        rateLimitedUntil()?.let { until ->
            if (nowMillis() < until) return SyncResult.Failure("Rate limited until $until")
        }

        syncStatusFlow.update { it.copy(syncInProgress = true) }

        var totalSynced = 0
        var stopReason: String? = null
        val queue = ArrayDeque(chunkForUpload(readings))

        while (queue.isNotEmpty()) {
            val batch = queue.removeFirst()
            when (val outcome = uploadBatch(deviceId, batch)) {
                is BatchOutcome.Uploaded -> totalSynced += outcome.syncedCount
                is BatchOutcome.SplitRequired -> {
                    val mid = batch.size / 2
                    queue.addFirst(batch.subList(mid, batch.size))
                    queue.addFirst(batch.subList(0, mid))
                }
                is BatchOutcome.RateLimited -> {
                    stopReason = "Rate limited, retry after ${outcome.retryAfterSeconds}s"
                }
                BatchOutcome.FeatureOff -> stopReason = "embit_sync_v1 is off"
                is BatchOutcome.Error -> stopReason = outcome.message
            }
            if (stopReason != null) break
        }

        val timestamp = nowMillis()
        val reason = stopReason
        syncStatusFlow.update {
            it.copy(
                syncInProgress = false,
                lastSyncTimestamp = if (totalSynced > 0) timestamp else it.lastSyncTimestamp,
                lastSyncError = reason
            )
        }

        return when {
            reason == null -> SyncResult.Success(totalSynced, timestamp)
            totalSynced > 0 -> SyncResult.PartialSuccess(totalSynced, readings.size - totalSynced, reason)
            else -> SyncResult.Failure(reason)
        }
    }

    /** Uploads one batch, marks the client-accepted-or-duplicate readings synced, and reports the outcome. */
    private suspend fun uploadBatch(deviceId: String, batch: List<SyncableBatteryReading>): BatchOutcome {
        val request = ReadingsUploadRequest(batch.map { it.toWireModel() })
        val path = "$DEVICES_PATH/$deviceId/readings"
        return when (val result = apiClient.post<ReadingsUploadResponse, ReadingsUploadRequest>(path, request, flagGated = true)) {
            is EmrgiResult.Success -> {
                val rejected = result.data.rejected.map { it.clientUuid }.toSet()
                val syncedUuids = batch.map { it.clientUuid }.filterNot { it in rejected }
                if (syncedUuids.isNotEmpty()) {
                    batteryRepository.markReadingsAsSynced(syncedUuids, nowMillis())
                }
                BatchOutcome.Uploaded(syncedUuids.size)
            }
            is EmrgiResult.Failure -> when (val error = result.error) {
                EmrgiApiError.PayloadTooLarge ->
                    if (batch.size > 1) BatchOutcome.SplitRequired
                    else BatchOutcome.Error("A single reading was rejected as too large")
                is EmrgiApiError.RateLimited -> {
                    val retryAfterSeconds = error.retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS
                    syncStateStore.set(KEY_RATE_LIMITED_UNTIL, (nowMillis() + retryAfterSeconds * 1000L).toString())
                    BatchOutcome.RateLimited(retryAfterSeconds)
                }
                EmrgiApiError.FeatureOff -> BatchOutcome.FeatureOff
                else -> BatchOutcome.Error(describe(error))
            }
        }
    }

    private suspend fun rateLimitedUntil(): Long? = syncStateStore.get(KEY_RATE_LIMITED_UNTIL)?.toLongOrNull()

    /**
     * Splits [readings] into upload batches honoring both client-side caps - at most
     * [MAX_BATCH_ITEMS] items and at most [maxBatchBytes] bytes once serialized as the wire
     * request - before a single request is sent. The server's own 413 remains a fallback for
     * any batch that still comes in over its limit (e.g. a looser client-side byte estimate).
     */
    private fun chunkForUpload(readings: List<SyncableBatteryReading>): List<List<SyncableBatteryReading>> {
        val batches = mutableListOf<List<SyncableBatteryReading>>()
        var current = mutableListOf<SyncableBatteryReading>()
        for (reading in readings) {
            val candidate = current + reading
            val fitsCurrent = candidate.size <= MAX_BATCH_ITEMS && serializedByteSize(candidate) <= maxBatchBytes
            when {
                fitsCurrent -> current = candidate.toMutableList()
                current.isEmpty() -> {
                    // A single reading already exceeds the byte cap; send it alone (the 413 fallback covers the rest).
                    batches.add(listOf(reading))
                }
                else -> {
                    batches.add(current)
                    current = mutableListOf(reading)
                }
            }
        }
        if (current.isNotEmpty()) batches.add(current)
        return batches
    }

    private fun serializedByteSize(batch: List<SyncableBatteryReading>): Int =
        json.encodeToString(ReadingsUploadRequest.serializer(), ReadingsUploadRequest(batch.map { it.toWireModel() }))
            .encodeToByteArray().size

    @Suppress("UNUSED_PARAMETER")
    override suspend fun fetchBatteryReadings(
        startTimestamp: Long,
        // The backend restore endpoint is cursor-based (`since`/`next_since`), not a time range,
        // so endTimestamp has no equivalent here; startTimestamp only seeds the very first page.
        endTimestamp: Long,
        limit: Int,
        onPageFetched: suspend (List<SyncableBatteryReading>) -> Result<Unit>
    ): Result<List<SyncableBatteryReading>> {
        val deviceId = syncStateStore.get(KEY_DEVICE_ID)
            ?: return Result.failure(Exception("Device not registered"))

        var since = syncStateStore.get(KEY_RESTORE_CURSOR)
            ?: Instant.fromEpochMilliseconds(startTimestamp).toString()
        val imported = mutableListOf<SyncableBatteryReading>()

        while (imported.size < limit) {
            val query = "since=${since.encodeURLQueryComponent()}&limit=$limit"
            val path = "$DEVICES_PATH/$deviceId/readings?$query"
            when (val result = apiClient.get<RestorePageResponse>(path, flagGated = true)) {
                is EmrgiResult.Success -> {
                    val page = result.data.items.map { it.toDomainModel(deviceId) }
                    // The restore cursor only advances once this page is fully imported, so a
                    // failing import (or a failing fetch below) leaves it at the last page that
                    // succeeded; the next restore run re-fetches from there.
                    val importOutcome = onPageFetched(page)
                    if (importOutcome.isFailure) {
                        return Result.failure(importOutcome.exceptionOrNull() ?: Exception("Import failed"))
                    }
                    imported += page
                    val nextSince = result.data.nextSince
                    syncStateStore.set(KEY_RESTORE_CURSOR, nextSince ?: since)
                    if (nextSince == null) break
                    since = nextSince
                }
                is EmrgiResult.Failure -> return Result.failure(Exception(describe(result.error)))
            }
        }

        return Result.success(imported)
    }

    override suspend fun deleteAllSyncedData(): Result<Unit> =
        when (val result = apiClient.delete<JsonElement>(ME_EMBIT_DATA_PATH)) {
            is EmrgiResult.Success -> {
                syncStateStore.clear(KEY_DEVICE_ID)
                syncStateStore.clear(KEY_RESTORE_CURSOR)
                Result.success(Unit)
            }
            is EmrgiResult.Failure -> Result.failure(Exception(describe(result.error)))
        }

    override suspend fun saveSyncSettings(settings: SyncSettings): Result<Unit> {
        syncStateStore.set(KEY_SYNC_SETTINGS, json.encodeToString(settings))
        return Result.success(Unit)
    }

    override suspend fun getSyncSettings(): Result<SyncSettings> {
        val stored = syncStateStore.get(KEY_SYNC_SETTINGS)
            ?: return Result.success(SyncSettings())
        return runCatching { json.decodeFromString(SyncSettings.serializer(), stored) }
            .recoverCatching { SyncSettings() }
    }

    override suspend fun getPendingSyncCount(): Int =
        batteryRepository.getUnsyncedReadingsCount().getOrNull()?.toInt() ?: 0

    override suspend fun markReadingsAsSynced(clientUuids: List<String>, syncTimestamp: Long): Result<Unit> =
        batteryRepository.markReadingsAsSynced(clientUuids, syncTimestamp)

    override suspend fun isReadyToSync(): Boolean = tokenStore.getToken() != null

    override fun observeSyncStatus(): Flow<SyncStatus> = syncStatusFlow.asStateFlow()

    override suspend fun getSyncStatus(): SyncStatus = syncStatusFlow.value

    private fun nowMillis(): Long = clock.now().toEpochMilliseconds()

    private fun describe(error: EmrgiApiError): String = when (error) {
        EmrgiApiError.Unauthorized -> "Not authenticated"
        is EmrgiApiError.RateLimited -> "Rate limited"
        EmrgiApiError.FeatureOff -> "embit_sync_v1 is off"
        EmrgiApiError.NotFound -> "Not found"
        EmrgiApiError.PayloadTooLarge -> "Payload too large"
        is EmrgiApiError.Conflict -> "Conflict: ${error.body}"
        is EmrgiApiError.Server -> "Server error ${error.statusCode}"
        is EmrgiApiError.Network -> "Network error: ${error.cause.message}"
    }

    private fun SyncableBatteryReading.toWireModel() = ReadingWireModel(
        clientUuid = clientUuid,
        recordedAt = Instant.fromEpochMilliseconds(timestamp).toString(),
        voltageMv = voltageMillivolts,
        currentUa = amperageMicroamps,
        temperatureC = temperatureCelsius,
        levelPct = batteryPercentage,
        state = batteryStateType,
        chargingType = chargingType
    )

    private fun ReadingWireModel.toDomainModel(deviceId: String) = SyncableBatteryReading(
        id = 0,
        clientUuid = clientUuid,
        userId = "",
        timestamp = Instant.parse(recordedAt).toEpochMilliseconds(),
        voltageMillivolts = voltageMv,
        amperageMicroamps = currentUa,
        temperatureCelsius = temperatureC,
        batteryPercentage = levelPct,
        batteryStateType = state,
        chargingType = chargingType,
        deviceId = deviceId,
        syncedAt = null
    )

    private sealed class BatchOutcome {
        data class Uploaded(val syncedCount: Int) : BatchOutcome()
        data object SplitRequired : BatchOutcome()
        data class RateLimited(val retryAfterSeconds: Int) : BatchOutcome()
        data object FeatureOff : BatchOutcome()
        data class Error(val message: String) : BatchOutcome()
    }

    companion object {
        private const val DEVICES_PATH = "/api/v1/devices"
        private const val ME_EMBIT_DATA_PATH = "/api/v1/me/embit-data"
        private const val MAX_BATCH_ITEMS = 500
        private const val MAX_BATCH_BYTES = 256 * 1024
        private const val DEFAULT_RETRY_AFTER_SECONDS = 10
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_RESTORE_CURSOR = "restore_cursor"
        private const val KEY_SYNC_SETTINGS = "sync_settings"
        private const val KEY_RATE_LIMITED_UNTIL = "rate_limited_until"
    }
}
