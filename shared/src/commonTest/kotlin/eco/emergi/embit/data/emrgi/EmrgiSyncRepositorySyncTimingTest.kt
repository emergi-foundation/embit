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
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

private const val TIMING_DEVICE_ID = "22222222-2222-2222-2222-222222222222"

/**
 * This is the "time to sync 1,000 readings" input to `config/speed.yaml`'s
 * `sync_1000_readings_seconds` target: a 1.5x-of-measured ceiling is only meaningful if this
 * scenario (1,000 made-up readings, a `MockEngine` fake server, two 500-item upload batches)
 * stays stable. Keep the reading count and `MAX_BATCH_ITEMS`-driven batch split in sync with any
 * future target update.
 */
class EmrgiSyncRepositorySyncTimingTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))
    private val wireJson = Json { ignoreUnknownKeys = true }

    private fun madeUpReadings(count: Int): List<SyncableBatteryReading> =
        (1..count).map { index ->
            SyncableBatteryReading.fromBatteryReading(
                reading = TestDataFactory.createBatteryReading(
                    id = index.toLong(),
                    batteryState = BatteryState.Charging(ChargingType.AC)
                ),
                userId = "made-up-user-$index",
                deviceId = TIMING_DEVICE_ID
            )
        }

    @Test
    fun `1,000 made-up readings sync to a fake server in two batches`() = runTest(UnconfinedTestDispatcher()) {
        val batchSizes = mutableListOf<Int>()
        val engine = MockEngine { _ ->
            batchSizes.add(1)
            respond(
                content = wireJson.encodeToString(
                    ReadingsUploadResponse.serializer(),
                    ReadingsUploadResponse(accepted = 1, duplicates = 0)
                ),
                status = HttpStatusCode.OK,
                headers = jsonHeaders
            )
        }
        val batteryRepository = FakeBatteryRepository()
        val repository = EmrgiSyncRepository(
            apiClient = EmrgiApiClient(
                engine = engine,
                apiConfig = ApiConfig(baseUrl = "https://example.test"),
                tokenStore = FakeTokenStore(initialToken = "token"),
                signedOutSignal = DefaultSignedOutSignal()
            ),
            batteryRepository = batteryRepository,
            syncStateStore = FakeSyncStateStore(mapOf("device_id" to TIMING_DEVICE_ID)),
            tokenStore = FakeTokenStore(initialToken = "token")
        )
        val readings = madeUpReadings(1_000)

        var result: SyncResult? = null
        val elapsed = measureTime { result = repository.syncBatteryReadings(readings) }

        assertEquals(2, batchSizes.size, "1,000 readings at 500/batch is two upload requests")
        assertTrue(result is SyncResult.Success)
        assertEquals(1_000, (result as SyncResult.Success).syncedCount)
        // Printed, not asserted: a MockEngine round trip has no network latency, so the absolute
        // number is a CPU/serialization measurement of this machine on this day, not a portable
        // bound. config/speed.yaml's target is 1.5x whatever this prints when the target was set.
        println("1,000-reading sync against a fake server took $elapsed")
    }
}
