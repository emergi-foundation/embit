package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.SyncStateStore
import eco.emergi.embit.domain.models.DeviceInfo
import eco.emergi.embit.domain.models.SyncResult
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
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
 * flag is off, not a missing resource. [updateFcmToken] always caches the token in
 * [syncStateStore] first, then PATCHes `/api/v1/devices/{id} {fcm_token}` if a device id is
 * already known, clearing the cache only once the backend confirms it; a missing device id, a
 * rate limit, or a failed PATCH all leave it cached for the next attempt. [fcmTokenMutex] guards
 * every read/write of that cached token (across both [updateFcmToken] and [registerDevice]) so a
 * token that arrives while [registerDevice]'s POST is in flight is never overwritten by, or
 * clobbers, the token that request actually sent - [registerDevice] re-checks the cache after
 * the POST completes and delivers it immediately by PATCH if it differs from what was sent.
 *
 * The device list is not yet backed by a backend endpoint; sync settings moved to
 * [EmrgiAppSettingsRepository] (`/api/v1/me/app-settings`, card EMBIT-A5).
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
    private val fcmTokenMutex = Mutex()

    override suspend fun registerDevice(deviceInfo: DeviceInfo): Result<Unit> {
        if (isRateLimited()) return Result.failure(Exception("Rate limited"))
        val pendingFcmToken = fcmTokenMutex.withLock { syncStateStore.get(KEY_PENDING_FCM_TOKEN) }
        val request = DeviceRegistrationRequest(
            deviceKey = deviceInfo.deviceId,
            platform = "android",
            manufacturer = deviceInfo.manufacturer,
            model = deviceInfo.deviceModel,
            osVersion = deviceInfo.osVersion,
            appVersion = deviceInfo.appVersion,
            fcmToken = pendingFcmToken
        )
        return when (val result = apiClient.post<DeviceRegistrationResponse, DeviceRegistrationRequest>(DEVICES_PATH, request)) {
            is EmrgiResult.Success -> {
                val deviceId = result.data.id
                syncStateStore.set(KEY_DEVICE_ID, deviceId)
                fcmTokenMutex.withLock {
                    // Re-read rather than trusting the pre-POST snapshot: a newer token may have
                    // been cached by a concurrent updateFcmToken while the POST was in flight, in
                    // which case it was never part of this registration payload and must still be
                    // delivered, not dropped.
                    val currentPending = syncStateStore.get(KEY_PENDING_FCM_TOKEN)
                    when {
                        currentPending == null -> Unit
                        currentPending == pendingFcmToken -> syncStateStore.clear(KEY_PENDING_FCM_TOKEN)
                        else -> deliverPendingToken(deviceId, currentPending)
                    }
                }
                Result.success(Unit)
            }
            is EmrgiResult.Failure -> {
                if (result.error is EmrgiApiError.RateLimited) persistRateLimitWindow(result.error.retryAfterSeconds)
                Result.failure(Exception(describe(result.error)))
            }
        }
    }

    /**
     * Caches [token] in [syncStateStore] first, then delivers it immediately if the device
     * already has an id. The cache is only cleared once the backend confirms the PATCH, so a
     * missing device id, a persisted rate-limit window, or a failed PATCH all leave it cached for
     * the next attempt (another token update, or the delivery [registerDevice] retries once the
     * device id becomes known) instead of being silently lost - Firebase need not re-emit a token
     * that was never actually delivered.
     */
    override suspend fun updateFcmToken(token: String): Result<Unit> = fcmTokenMutex.withLock {
        syncStateStore.set(KEY_PENDING_FCM_TOKEN, token)
        val deviceId = syncStateStore.get(KEY_DEVICE_ID) ?: return@withLock Result.success(Unit)
        deliverPendingToken(deviceId, token)
    }

    /**
     * PATCHes [token] to [deviceId] and clears the cached pending token only on success. Must be
     * called with [fcmTokenMutex] held.
     */
    private suspend fun deliverPendingToken(deviceId: String, token: String): Result<Unit> {
        if (isRateLimited()) return Result.failure(Exception("Rate limited"))
        val path = "$DEVICES_PATH/$deviceId"
        return when (val result = apiClient.patch<JsonElement, DevicePatchRequest>(path, DevicePatchRequest(token))) {
            is EmrgiResult.Success -> {
                syncStateStore.clear(KEY_PENDING_FCM_TOKEN)
                Result.success(Unit)
            }
            is EmrgiResult.Failure -> {
                if (result.error is EmrgiApiError.RateLimited) persistRateLimitWindow(result.error.retryAfterSeconds)
                Result.failure(Exception(describe(result.error)))
            }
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

        if (isRateLimited()) return SyncResult.Failure("Rate limited until ${rateLimitedUntil()}")

        syncStatusFlow.update { it.copy(syncInProgress = true) }

        val plan = chunkForUpload(readings)
        var totalSynced = 0
        var totalFailed = plan.dropped.size
        var ackFailed = 0
        var ackFailureReason: String? = null
        val failureReasons = plan.dropped.map { it.reason }.toMutableList()
        var stopReason: String? = null
        val queue = ArrayDeque(plan.batches)

        while (queue.isNotEmpty()) {
            val batch = queue.removeFirst()
            when (val outcome = uploadBatch(deviceId, batch)) {
                is BatchOutcome.Uploaded -> {
                    totalSynced += outcome.syncedCount
                    totalFailed += outcome.rejected.size
                    outcome.rejected.forEach { failureReasons.add("${it.clientUuid}: ${it.reason}") }
                }
                is BatchOutcome.AckFailed -> {
                    // The server accepted/deduped these, but the local write failed: they are
                    // not counted as synced and stay unsynced, so the next run re-sends them
                    // (the server dedupes by client_uuid).
                    totalFailed += outcome.rejected.size
                    outcome.rejected.forEach { failureReasons.add("${it.clientUuid}: ${it.reason}") }
                    ackFailed += outcome.acceptedCount
                    ackFailureReason = outcome.reason
                    stopReason = "Local ack of ${outcome.acceptedCount} reading(s) failed: ${outcome.reason}"
                }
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
                lastSyncError = reason ?: failureReasons.firstOrNull()
            )
        }

        return when {
            ackFailed > 0 -> SyncResult.PartialSuccess(
                syncedCount = totalSynced,
                failedCount = readings.size - totalSynced,
                error = reason ?: ackFailureReason.orEmpty(),
                ackFailed = ackFailed,
                ackFailureReason = ackFailureReason
            )
            reason != null && totalSynced > 0 -> SyncResult.PartialSuccess(totalSynced, readings.size - totalSynced, reason)
            reason != null -> SyncResult.Failure(reason)
            totalFailed > 0 -> SyncResult.PartialSuccess(totalSynced, totalFailed, failureReasons.joinToString("; "))
            else -> SyncResult.Success(totalSynced, timestamp)
        }
    }

    /** Uploads one batch, marks the client-accepted-or-duplicate readings synced, and reports the outcome. */
    private suspend fun uploadBatch(deviceId: String, batch: List<SyncableBatteryReading>): BatchOutcome {
        val request = ReadingsUploadRequest(batch.map { it.toWireModel() })
        val path = "$DEVICES_PATH/$deviceId/readings"
        return when (val result = apiClient.post<ReadingsUploadResponse, ReadingsUploadRequest>(path, request, flagGated = true)) {
            is EmrgiResult.Success -> {
                val rejected = result.data.rejected
                val rejectedUuids = rejected.map { it.clientUuid }.toSet()
                val syncedUuids = batch.map { it.clientUuid }.filterNot { it in rejectedUuids }
                if (syncedUuids.isEmpty()) {
                    BatchOutcome.Uploaded(0, rejected)
                } else {
                    val ackResult = batteryRepository.markReadingsAsSynced(syncedUuids, nowMillis())
                    if (ackResult.isFailure) {
                        val message = ackResult.exceptionOrNull()?.message ?: "local markReadingsAsSynced failed"
                        BatchOutcome.AckFailed(syncedUuids.size, rejected, message)
                    } else {
                        BatchOutcome.Uploaded(syncedUuids.size, rejected)
                    }
                }
            }
            is EmrgiResult.Failure -> when (val error = result.error) {
                EmrgiApiError.PayloadTooLarge ->
                    if (batch.size > 1) BatchOutcome.SplitRequired
                    else BatchOutcome.Error("A single reading was rejected as too large")
                is EmrgiApiError.RateLimited -> {
                    val retryAfterSeconds = error.retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS
                    persistRateLimitWindow(retryAfterSeconds)
                    BatchOutcome.RateLimited(retryAfterSeconds)
                }
                EmrgiApiError.FeatureOff -> BatchOutcome.FeatureOff
                else -> BatchOutcome.Error(describe(error))
            }
        }
    }

    private suspend fun rateLimitedUntil(): Long? = syncStateStore.get(KEY_RATE_LIMITED_UNTIL)?.toLongOrNull()

    /** True while a previously persisted 429 not-before window has not yet elapsed. */
    private suspend fun isRateLimited(): Boolean = rateLimitedUntil()?.let { nowMillis() < it } ?: false

    /** Persists a not-before timestamp so every request path skips its next call until it elapses. */
    private suspend fun persistRateLimitWindow(retryAfterSeconds: Int?) {
        val seconds = retryAfterSeconds ?: DEFAULT_RETRY_AFTER_SECONDS
        syncStateStore.set(KEY_RATE_LIMITED_UNTIL, (nowMillis() + seconds * 1000L).toString())
    }

    /**
     * Splits [readings] into upload batches honoring both client-side caps - at most
     * [MAX_BATCH_ITEMS] items and at most [maxBatchBytes] bytes once serialized as the wire
     * request - before a single request is sent. The server's own 413 remains a fallback for
     * any batch that still comes in over its limit (e.g. a looser client-side byte estimate). A
     * reading whose own serialized size alone exceeds [maxBatchBytes] can never fit in any batch,
     * even alone, so it is dropped (not sent) and reported in [ChunkPlan.dropped] instead.
     */
    private fun chunkForUpload(readings: List<SyncableBatteryReading>): ChunkPlan {
        val batches = mutableListOf<List<SyncableBatteryReading>>()
        val dropped = mutableListOf<DroppedReading>()
        var current = mutableListOf<SyncableBatteryReading>()
        for (reading in readings) {
            if (serializedByteSize(listOf(reading)) > maxBatchBytes) {
                dropped.add(
                    DroppedReading(
                        reading.clientUuid,
                        "reading ${reading.clientUuid} exceeds the $maxBatchBytes byte client-side cap alone and was dropped"
                    )
                )
                continue
            }
            val candidate = current + reading
            if (candidate.size <= MAX_BATCH_ITEMS && serializedByteSize(candidate) <= maxBatchBytes) {
                current = candidate.toMutableList()
            } else {
                batches.add(current)
                current = mutableListOf(reading)
            }
        }
        if (current.isNotEmpty()) batches.add(current)
        dropped.forEach { println("EmrgiSyncRepository: ${it.reason}") }
        return ChunkPlan(batches, dropped)
    }

    private data class ChunkPlan(val batches: List<List<SyncableBatteryReading>>, val dropped: List<DroppedReading>)
    private data class DroppedReading(val clientUuid: String, val reason: String)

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
        if (isRateLimited()) return Result.failure(Exception("Rate limited"))

        var since = syncStateStore.get(KEY_RESTORE_CURSOR)
            ?: Instant.fromEpochMilliseconds(startTimestamp).toString()
        val imported = mutableListOf<SyncableBatteryReading>()

        while (imported.size < limit) {
            // Request only the room left in this run's cap, not the full per-run limit again, so
            // a backend whose own page size matches the requested limit can never cause a run to
            // import more than limit readings in total.
            val pageLimit = limit - imported.size
            val query = "since=${since.encodeURLQueryComponent()}&limit=$pageLimit"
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
                    if (nextSince == null) {
                        // No more data behind the cursor: clear it so the next restore (e.g.
                        // after deleteAllSyncedData) starts over from startTimestamp again.
                        syncStateStore.clear(KEY_RESTORE_CURSOR)
                        break
                    }
                    syncStateStore.set(KEY_RESTORE_CURSOR, nextSince)
                    since = nextSince
                }
                is EmrgiResult.Failure -> {
                    if (result.error is EmrgiApiError.RateLimited) persistRateLimitWindow(result.error.retryAfterSeconds)
                    return Result.failure(Exception(describe(result.error)))
                }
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
        is EmrgiApiError.Forbidden -> "Forbidden: ${error.body}"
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
        data class Uploaded(val syncedCount: Int, val rejected: List<RejectedItem> = emptyList()) : BatchOutcome()
        data class AckFailed(val acceptedCount: Int, val rejected: List<RejectedItem>, val reason: String) : BatchOutcome()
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
        private const val KEY_RATE_LIMITED_UNTIL = "rate_limited_until"
        private const val KEY_PENDING_FCM_TOKEN = "pending_fcm_token"
    }
}
