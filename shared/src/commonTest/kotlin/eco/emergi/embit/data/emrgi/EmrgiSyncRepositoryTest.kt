package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.FakeSyncStateStore
import eco.emergi.embit.domain.models.BatteryState
import eco.emergi.embit.domain.models.ChargingType
import eco.emergi.embit.domain.models.DeviceInfo
import eco.emergi.embit.domain.models.SyncResult
import eco.emergi.embit.domain.models.SyncableBatteryReading
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
import eco.emergi.embit.test.TestDataFactory
import eco.emergi.embit.test.fakes.FakeBatteryRepository
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val DEVICE_ID = "11111111-1111-1111-1111-111111111111"

class EmrgiSyncRepositoryTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))
    private val wireJson = Json { ignoreUnknownKeys = true }

    private fun buildRepository(
        engine: HttpClientEngine,
        batteryRepository: FakeBatteryRepository = FakeBatteryRepository(),
        syncStateStore: FakeSyncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID)),
        maxBatchBytes: Int = 256 * 1024
    ) = EmrgiSyncRepository(
        apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = FakeTokenStore(initialToken = "token"),
            signedOutSignal = DefaultSignedOutSignal()
        ),
        batteryRepository = batteryRepository,
        syncStateStore = syncStateStore,
        tokenStore = FakeTokenStore(initialToken = "token"),
        maxBatchBytes = maxBatchBytes
    )

    private fun uploadRequestBody(request: HttpRequestData): ReadingsUploadRequest =
        wireJson.decodeFromString(
            ReadingsUploadRequest.serializer(),
            (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        )

    private fun devicePatchRequestBody(request: HttpRequestData): DevicePatchRequest =
        wireJson.decodeFromString(
            DevicePatchRequest.serializer(),
            (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        )

    private fun deviceRegistrationRequestBody(request: HttpRequestData): DeviceRegistrationRequest =
        wireJson.decodeFromString(
            DeviceRegistrationRequest.serializer(),
            (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        )

    private fun readings(count: Int, chargingType: ChargingType? = ChargingType.AC): List<SyncableBatteryReading> =
        (1..count).map { index ->
            val state = if (chargingType != null) BatteryState.Charging(chargingType) else BatteryState.Discharging
            SyncableBatteryReading.fromBatteryReading(
                reading = TestDataFactory.createBatteryReading(id = index.toLong(), batteryState = state),
                userId = "user-$index",
                deviceId = DEVICE_ID
            )
        }

    @Test
    fun `a 600-reading backlog uploads in two requests of at most 500 and marks accepted plus duplicates synced`() =
        runTest(UnconfinedTestDispatcher()) {
            val batchSizes = mutableListOf<Int>()
            val engine = MockEngine { request ->
                val body = uploadRequestBody(request)
                batchSizes.add(body.items.size)
                respond(
                    content = wireJson.encodeToString(
                        ReadingsUploadResponse.serializer(),
                        ReadingsUploadResponse(accepted = body.items.size, duplicates = 0)
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val batteryRepository = FakeBatteryRepository()
            val repository = buildRepository(engine, batteryRepository)

            val result = repository.syncBatteryReadings(readings(600))

            assertEquals(listOf(500, 100), batchSizes)
            assertEquals(2, batteryRepository.markedSyncedCalls.size)
            assertEquals(600, batteryRepository.markedSyncedCalls.flatten().toSet().size)
            assertTrue(result is SyncResult.Success)
            assertEquals(600, (result as SyncResult.Success).syncedCount)
        }

    @Test
    fun `413 splits the batch and retries the halves`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine { request ->
            requestCount += 1
            val body = uploadRequestBody(request)
            if (body.items.size > 2) {
                respond(content = "", status = HttpStatusCode.PayloadTooLarge)
            } else {
                respond(
                    content = wireJson.encodeToString(
                        ReadingsUploadResponse.serializer(),
                        ReadingsUploadResponse(accepted = body.items.size, duplicates = 0)
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
        }
        val batteryRepository = FakeBatteryRepository()
        val repository = buildRepository(engine, batteryRepository)

        val result = repository.syncBatteryReadings(readings(4))

        assertEquals(3, requestCount, "1 oversized request + 2 half-sized retries")
        assertEquals(4, batteryRepository.markedSyncedCalls.flatten().toSet().size)
        assertTrue(result is SyncResult.Success)
        assertEquals(4, (result as SyncResult.Success).syncedCount)
    }

    @Test
    fun `429 stops the run without sending the second batch`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            respond(
                content = "",
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(HttpHeaders.RetryAfter, listOf("5"))
            )
        }
        val batteryRepository = FakeBatteryRepository()
        val repository = buildRepository(engine, batteryRepository)

        val result = repository.syncBatteryReadings(readings(600))

        assertEquals(1, requestCount)
        assertTrue(batteryRepository.markedSyncedCalls.isEmpty())
        assertTrue(result is SyncResult.Failure)
    }

    @Test
    fun `404 is a no-op - nothing is marked synced`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine {
            requestCount += 1
            respond(content = "", status = HttpStatusCode.NotFound)
        }
        val batteryRepository = FakeBatteryRepository()
        val repository = buildRepository(engine, batteryRepository)

        val result = repository.syncBatteryReadings(readings(10))

        assertEquals(1, requestCount)
        assertTrue(batteryRepository.markedSyncedCalls.isEmpty())
        assertTrue(result is SyncResult.Failure)
    }

    @Test
    fun `restore pages until next_since is null and persists the cursor`() = runTest(UnconfinedTestDispatcher()) {
        var requestCount = 0
        val engine = MockEngine { request ->
            requestCount += 1
            val since = request.url.parameters["since"]
            val page = when (since) {
                "1970-01-01T00:00:00Z" -> RestorePageResponse(
                    items = listOf(sampleWireReading("a")),
                    nextSince = "cursor-a"
                )
                "cursor-a" -> RestorePageResponse(
                    items = listOf(sampleWireReading("b")),
                    nextSince = null
                )
                else -> error("unexpected since=$since")
            }
            respond(
                content = wireJson.encodeToString(RestorePageResponse.serializer(), page),
                status = HttpStatusCode.OK,
                headers = jsonHeaders
            )
        }
        val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
        val repository = buildRepository(engine, syncStateStore = syncStateStore)

        val result = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000)

        assertEquals(2, requestCount)
        assertEquals(listOf("a", "b"), result.getOrNull()?.map { it.clientUuid })
        // The backlog is exhausted (next_since == null on the last page): the cursor is cleared,
        // not left at the last page, so a later restore starts over from startTimestamp.
        assertEquals(null, syncStateStore.get("restore_cursor"))
    }

    @Test
    fun `upload payload has client_uuid and charging_type, never userId or an email`() =
        runTest(UnconfinedTestDispatcher()) {
            var capturedBody = ""
            val engine = MockEngine { request ->
                capturedBody = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                respond(
                    content = wireJson.encodeToString(
                        ReadingsUploadResponse.serializer(),
                        ReadingsUploadResponse(accepted = 1, duplicates = 0)
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val repository = buildRepository(engine)
            val reading = SyncableBatteryReading.fromBatteryReading(
                reading = TestDataFactory.createBatteryReading(batteryState = BatteryState.Charging(ChargingType.AC)),
                userId = "person@example.com",
                deviceId = DEVICE_ID
            )

            repository.syncBatteryReadings(listOf(reading))

            assertTrue(capturedBody.contains("\"client_uuid\""))
            assertTrue(capturedBody.contains("\"charging_type\""))
            assertFalse(capturedBody.contains("userId"))
            assertFalse(capturedBody.contains("person@example.com"))
        }

    @Test
    fun `upload batches respect the client-side byte cap before any request is sent`() =
        runTest(UnconfinedTestDispatcher()) {
            val batchSizes = mutableListOf<Int>()
            val engine = MockEngine { request ->
                val body = uploadRequestBody(request)
                batchSizes.add(body.items.size)
                respond(
                    content = wireJson.encodeToString(
                        ReadingsUploadResponse.serializer(),
                        ReadingsUploadResponse(accepted = body.items.size, duplicates = 0)
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            // A tiny byte cap forces a split well below the 500-item cap, with no 413 involved.
            val repository = buildRepository(engine, maxBatchBytes = 300)

            val result = repository.syncBatteryReadings(readings(10))

            assertTrue(batchSizes.size > 1, "expected more than one request, got $batchSizes")
            assertTrue(batchSizes.all { it < 10 })
            assertTrue(result is SyncResult.Success)
            assertEquals(10, (result as SyncResult.Success).syncedCount)
        }

    @Test
    fun `429 persists a not-before timestamp that blocks the next run`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                respond(
                    content = "",
                    status = HttpStatusCode.TooManyRequests,
                    headers = headersOf(HttpHeaders.RetryAfter, listOf("5"))
                )
            }
            val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            repository.syncBatteryReadings(readings(1))
            assertEquals(1, requestCount)
            assertTrue(syncStateStore.get("rate_limited_until")?.toLongOrNull() != null)

            // Still well inside the 5 s Retry-After window: no further request is made.
            val secondResult = repository.syncBatteryReadings(readings(1))

            assertEquals(1, requestCount)
            assertTrue(secondResult is SyncResult.Failure)
        }

    // Test name and local names are kept short: a long backtick test name combined with a named
    // val holding a lambda can overflow the encrypted-filename limit of some home-dir filesystems
    // (e.g. eCryptfs) for the generated nested-lambda .class file.
    @Test
    fun `a failing import stops restore at the last good page`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { request ->
            val since = request.url.parameters["since"]
            val page = when (since) {
                "1970-01-01T00:00:00Z" -> RestorePageResponse(items = listOf(sampleWireReading("a")), nextSince = "cursor-a")
                "cursor-a" -> RestorePageResponse(items = listOf(sampleWireReading("b")), nextSince = "cursor-b")
                "cursor-b" -> RestorePageResponse(items = listOf(sampleWireReading("c")), nextSince = null)
                else -> error("unexpected since=$since")
            }
            respond(
                content = wireJson.encodeToString(RestorePageResponse.serializer(), page),
                status = HttpStatusCode.OK,
                headers = jsonHeaders
            )
        }
        val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
        val repository = buildRepository(engine, syncStateStore = syncStateStore)
        val pages = mutableListOf<List<String>>()

        // The second page ("cursor-a" -> "b") fails to import; the run must stop there.
        val run1 = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000) { page ->
            pages.add(page.map { it.clientUuid })
            if (page.any { it.clientUuid == "b" }) {
                Result.failure(Exception("local insert failed"))
            } else {
                Result.success(Unit)
            }
        }

        assertTrue(run1.isFailure)
        assertEquals(listOf(listOf("a"), listOf("b")), pages)
        // The cursor is still at the end of the first (successfully imported) page, not "cursor-b".
        assertEquals("cursor-a", syncStateStore.get("restore_cursor"))

        // A later run with a working importer re-fetches from the persisted cursor and completes.
        pages.clear()
        val run2 = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000) { page ->
            pages.add(page.map { it.clientUuid })
            Result.success(Unit)
        }

        assertEquals(listOf(listOf("b"), listOf("c")), pages)
        assertEquals(listOf("b", "c"), run2.getOrNull()?.map { it.clientUuid })
        // The backlog is now exhausted: the cursor is cleared rather than left at "cursor-b".
        assertEquals(null, syncStateStore.get("restore_cursor"))
    }

    @Test
    fun `ReadingsUploadResponse matches the B5 shape and ignores unknown fields`() {
        val json = """
            {
                "accepted": 2,
                "duplicates": 1,
                "rejected": [
                    {"client_uuid": "bad-1", "reason": "recorded_at out of range"},
                    {"client_uuid": "bad-2", "reason": "invalid voltage"}
                ],
                "server_time": "2026-01-01T00:00:00Z"
            }
        """.trimIndent()

        val response = wireJson.decodeFromString(ReadingsUploadResponse.serializer(), json)

        assertEquals(2, response.accepted)
        assertEquals(1, response.duplicates)
        assertEquals(
            listOf("bad-1" to "recorded_at out of range", "bad-2" to "invalid voltage"),
            response.rejected.map { it.clientUuid to it.reason }
        )
    }

    @Test
    fun `rejected items are excluded and reported in the result`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { request ->
                val body = uploadRequestBody(request)
                respond(
                    content = wireJson.encodeToString(
                        ReadingsUploadResponse.serializer(),
                        ReadingsUploadResponse(
                            accepted = body.items.size - 1,
                            duplicates = 0,
                            rejected = listOf(RejectedItem(clientUuid = body.items.first().clientUuid, reason = "invalid"))
                        )
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val batteryRepository = FakeBatteryRepository()
            val repository = buildRepository(engine, batteryRepository)
            val batch = readings(3)

            val result = repository.syncBatteryReadings(batch)

            assertEquals(setOf(batch[1].clientUuid, batch[2].clientUuid), batteryRepository.markedSyncedCalls.flatten().toSet())
            assertTrue(result is SyncResult.PartialSuccess)
            val partial = result as SyncResult.PartialSuccess
            assertEquals(2, partial.syncedCount)
            assertEquals(1, partial.failedCount)
            assertTrue(partial.error.contains(batch[0].clientUuid))
            assertTrue(partial.error.contains("invalid"))
        }

    @Test
    fun `a local ack failure after a successful upload is reported as a partial failure, not Success`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { request ->
                val body = uploadRequestBody(request)
                respond(
                    content = wireJson.encodeToString(
                        ReadingsUploadResponse.serializer(),
                        ReadingsUploadResponse(accepted = body.items.size, duplicates = 0)
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val batteryRepository = FakeBatteryRepository().apply { shouldFailMarkSynced = true }
            val repository = buildRepository(engine, batteryRepository)

            val result = repository.syncBatteryReadings(readings(3))

            assertEquals(1, batteryRepository.markedSyncedCalls.size, "the ack was attempted")
            assertTrue(result !is SyncResult.Success, "server accepted the batch but the local ack failed")
            assertTrue(result is SyncResult.PartialSuccess)
            val partial = result as SyncResult.PartialSuccess
            assertEquals(0, partial.syncedCount, "accepted-but-unacked readings are not counted as synced")
            assertEquals(3, partial.ackFailed)
            assertTrue(partial.ackFailureReason?.contains("markReadingsAsSynced failed") == true)
        }

    @Test
    fun `an oversized single reading is dropped, not sent`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                respond(content = "", status = HttpStatusCode.InternalServerError)
            }
            val batteryRepository = FakeBatteryRepository()
            // Even a single reading's own serialized JSON is well over 50 bytes.
            val repository = buildRepository(engine, batteryRepository, maxBatchBytes = 50)

            val result = repository.syncBatteryReadings(readings(1))

            assertEquals(0, requestCount, "the oversized reading must never be sent")
            assertTrue(batteryRepository.markedSyncedCalls.isEmpty())
            assertTrue(result is SyncResult.PartialSuccess)
            val partial = result as SyncResult.PartialSuccess
            assertEquals(0, partial.syncedCount)
            assertEquals(1, partial.failedCount)
        }

    @Test
    fun `registerDevice honors a persisted rate-limit window`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                respond(
                    content = "",
                    status = HttpStatusCode.TooManyRequests,
                    headers = headersOf(HttpHeaders.RetryAfter, listOf("5"))
                )
            }
            val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
            val repository = buildRepository(engine, syncStateStore = syncStateStore)
            val deviceInfo = DeviceInfo(
                deviceId = DEVICE_ID,
                deviceName = "Pixel",
                deviceModel = "Pixel 8",
                osVersion = "14",
                appVersion = "2.2.3",
                lastActiveTimestamp = 0,
                manufacturer = "Google"
            )

            val firstResult = repository.registerDevice(deviceInfo)

            assertEquals(1, requestCount)
            assertTrue(firstResult.isFailure)
            assertTrue(syncStateStore.get("rate_limited_until")?.toLongOrNull() != null)

            val secondResult = repository.registerDevice(deviceInfo)

            assertEquals(1, requestCount, "still inside the persisted window: no second request")
            assertTrue(secondResult.isFailure)
        }

    @Test
    fun `restore honors a persisted rate-limit window`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                respond(
                    content = "",
                    status = HttpStatusCode.TooManyRequests,
                    headers = headersOf(HttpHeaders.RetryAfter, listOf("5"))
                )
            }
            val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            val firstResult = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000)

            assertEquals(1, requestCount)
            assertTrue(firstResult.isFailure)
            assertTrue(syncStateStore.get("rate_limited_until")?.toLongOrNull() != null)

            val secondResult = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000)

            assertEquals(1, requestCount, "still inside the persisted window: no second request")
            assertTrue(secondResult.isFailure)
        }

    @Test
    fun `three consecutive runs over a 2500-reading backlog cap each at limit and clear the cursor`() =
        runTest(UnconfinedTestDispatcher()) {
            val totalBacklog = 2500
            val engine = MockEngine { request ->
                val since = request.url.parameters["since"]!!
                val pageLimit = request.url.parameters["limit"]!!.toInt()
                val startIndex = if (since == "1970-01-01T00:00:00Z") 0 else since.removePrefix("cursor-").toInt()
                val endIndex = minOf(startIndex + pageLimit, totalBacklog)
                val items = (startIndex until endIndex).map { sampleWireReading("r${it + 1}") }
                val nextSince = if (endIndex < totalBacklog) "cursor-$endIndex" else null
                respond(
                    content = wireJson.encodeToString(
                        RestorePageResponse.serializer(),
                        RestorePageResponse(items = items, nextSince = nextSince)
                    ),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            val run1 = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000)
            val run2 = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000)
            val run3 = repository.fetchBatteryReadings(startTimestamp = 0, endTimestamp = 0, limit = 1000)

            assertEquals(1000, run1.getOrNull()?.size)
            assertEquals(1000, run2.getOrNull()?.size)
            assertEquals(500, run3.getOrNull()?.size)
            assertEquals(
                (1..totalBacklog).map { "r$it" },
                (run1.getOrNull().orEmpty() + run2.getOrNull().orEmpty() + run3.getOrNull().orEmpty())
                    .map { it.clientUuid }
            )
            // The backlog is now fully restored: the cursor is cleared (next_since null).
            assertEquals(null, syncStateStore.get("restore_cursor"))
        }

    @Test
    fun `updateFcmToken PATCHes devices slash id with fcm_token when the device is registered`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            var capturedMethod: HttpMethod? = null
            var capturedPath: String? = null
            var capturedBody: DevicePatchRequest? = null
            val engine = MockEngine { request ->
                requestCount += 1
                capturedMethod = request.method
                capturedPath = request.url.encodedPath
                capturedBody = devicePatchRequestBody(request)
                respond(
                    content = wireJson.encodeToString(DeviceRegistrationResponse.serializer(), DeviceRegistrationResponse(id = DEVICE_ID)),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            val result = repository.updateFcmToken("new-fcm-token")

            assertEquals(1, requestCount, "exactly one PATCH request")
            assertEquals(HttpMethod.Patch, capturedMethod)
            assertEquals("/api/v1/devices/$DEVICE_ID", capturedPath)
            assertEquals("new-fcm-token", capturedBody?.fcmToken)
            assertTrue(result.isSuccess)
        }

    @Test
    fun `updateFcmToken without a device id caches the token and sends it with registerDevice`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            var capturedBody: DeviceRegistrationRequest? = null
            val engine = MockEngine { request ->
                requestCount += 1
                capturedBody = deviceRegistrationRequestBody(request)
                respond(
                    content = wireJson.encodeToString(DeviceRegistrationResponse.serializer(), DeviceRegistrationResponse(id = DEVICE_ID)),
                    status = HttpStatusCode.OK,
                    headers = jsonHeaders
                )
            }
            val syncStateStore = FakeSyncStateStore()
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            val cacheResult = repository.updateFcmToken("pending-token")

            assertEquals(0, requestCount, "no PATCH is sent without a registered device")
            assertTrue(cacheResult.isSuccess)
            assertEquals("pending-token", syncStateStore.get("pending_fcm_token"))

            val deviceInfo = DeviceInfo(
                deviceId = "local-device-key",
                deviceName = "Pixel",
                deviceModel = "Pixel 8",
                osVersion = "14",
                appVersion = "2.2.3",
                lastActiveTimestamp = 0,
                manufacturer = "Google"
            )
            val registerResult = repository.registerDevice(deviceInfo)

            assertEquals(1, requestCount)
            assertEquals("pending-token", capturedBody?.fcmToken)
            assertTrue(registerResult.isSuccess)
            // The cached token has now been delivered to the backend and is cleared locally.
            assertEquals(null, syncStateStore.get("pending_fcm_token"))
        }

    @Test
    fun `updateFcmToken during a persisted rate-limit window caches the token instead of dropping it`() =
        runTest(UnconfinedTestDispatcher()) {
            var requestCount = 0
            val engine = MockEngine {
                requestCount += 1
                respond(content = "", status = HttpStatusCode.OK, headers = jsonHeaders)
            }
            val futureRateLimit = (Clock.System.now().toEpochMilliseconds() + 60_000).toString()
            val syncStateStore = FakeSyncStateStore(
                mapOf("device_id" to DEVICE_ID, "rate_limited_until" to futureRateLimit)
            )
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            val result = repository.updateFcmToken("rate-limited-token")

            assertEquals(0, requestCount, "still inside the persisted window: no PATCH is sent")
            assertTrue(result.isFailure)
            // The token must stay cached so a later call (once the window clears) can still
            // deliver it - it is not lost just because this attempt was skipped.
            assertEquals("rate-limited-token", syncStateStore.get("pending_fcm_token"))
        }

    @Test
    fun `a failed PATCH keeps the fcm token cached for a later retry`() =
        runTest(UnconfinedTestDispatcher()) {
            val engine = MockEngine { respond(content = "", status = HttpStatusCode.InternalServerError) }
            val syncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
            val repository = buildRepository(engine, syncStateStore = syncStateStore)

            val result = repository.updateFcmToken("retry-me")

            assertTrue(result.isFailure)
            assertEquals("retry-me", syncStateStore.get("pending_fcm_token"))
        }

    @Test
    fun `a token arriving while registerDevice is in flight is delivered once registration completes`() =
        runTest(UnconfinedTestDispatcher()) {
            val registrationGate = CompletableDeferred<Unit>()
            var registrationFcmToken: String? = null
            val patchTokens = mutableListOf<String>()
            val engine = MockEngine { request ->
                when (request.method) {
                    HttpMethod.Post -> {
                        registrationFcmToken = deviceRegistrationRequestBody(request).fcmToken
                        // Suspends here until the test lets registration proceed, simulating a
                        // token update that arrives mid-flight.
                        registrationGate.await()
                        respond(
                            content = wireJson.encodeToString(
                                DeviceRegistrationResponse.serializer(),
                                DeviceRegistrationResponse(id = DEVICE_ID)
                            ),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders
                        )
                    }
                    HttpMethod.Patch -> {
                        patchTokens.add(devicePatchRequestBody(request).fcmToken)
                        respond(
                            content = wireJson.encodeToString(
                                DeviceRegistrationResponse.serializer(),
                                DeviceRegistrationResponse(id = DEVICE_ID)
                            ),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders
                        )
                    }
                    else -> error("unexpected ${request.method}")
                }
            }
            val syncStateStore = FakeSyncStateStore()
            val repository = buildRepository(engine, syncStateStore = syncStateStore)
            val deviceInfo = DeviceInfo(
                deviceId = "local-device-key",
                deviceName = "Pixel",
                deviceModel = "Pixel 8",
                osVersion = "14",
                appVersion = "2.2.3",
                lastActiveTimestamp = 0,
                manufacturer = "Google"
            )

            assertTrue(repository.updateFcmToken("token-A").isSuccess)

            val registerJob = launch { repository.registerDevice(deviceInfo) }
            // registerDevice has read "token-A" and is now suspended inside the POST: a token
            // update arriving in this window must not be overwritten or dropped.
            assertTrue(repository.updateFcmToken("token-B").isSuccess)
            assertEquals("token-B", syncStateStore.get("pending_fcm_token"))

            registrationGate.complete(Unit)
            registerJob.join()

            assertEquals("token-A", registrationFcmToken, "registration sent the token cached when it started")
            assertEquals(listOf("token-B"), patchTokens, "the newer token is PATCHed once the device id is known")
            assertEquals(null, syncStateStore.get("pending_fcm_token"))
        }

    private fun sampleWireReading(clientUuid: String) = ReadingWireModel(
        clientUuid = clientUuid,
        recordedAt = "2026-01-01T00:00:00Z",
        voltageMv = 4000,
        currentUa = -500_000,
        temperatureC = 25.0f,
        levelPct = 80,
        state = "discharging",
        chargingType = null
    )
}
