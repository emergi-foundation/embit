package eco.emergi.embit.data.emrgi

import eco.emergi.embit.data.local.FakeSyncStateStore
import eco.emergi.embit.domain.models.BatteryState
import eco.emergi.embit.domain.models.ChargingType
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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
        syncStateStore: FakeSyncStateStore = FakeSyncStateStore(mapOf("device_id" to DEVICE_ID))
    ) = EmrgiSyncRepository(
        apiClient = EmrgiApiClient(
            engine = engine,
            apiConfig = ApiConfig(baseUrl = "https://example.test"),
            tokenStore = FakeTokenStore(initialToken = "token"),
            signedOutSignal = DefaultSignedOutSignal()
        ),
        batteryRepository = batteryRepository,
        syncStateStore = syncStateStore,
        tokenStore = FakeTokenStore(initialToken = "token")
    )

    private fun uploadRequestBody(request: HttpRequestData): ReadingsUploadRequest =
        wireJson.decodeFromString(
            ReadingsUploadRequest.serializer(),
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
        assertEquals("cursor-a", syncStateStore.get("restore_cursor"))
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
