package eco.emergi.embit.domain.usecases.sync

import eco.emergi.embit.data.emrgi.EmrgiApiClient
import eco.emergi.embit.data.emrgi.EmrgiSyncRepository
import eco.emergi.embit.data.emrgi.ReadingWireModel
import eco.emergi.embit.data.emrgi.RestorePageResponse
import eco.emergi.embit.data.local.FakeSyncStateStore
import eco.emergi.embit.domain.models.BatteryReading
import eco.emergi.embit.domain.repositories.IBatteryRepository
import eco.emergi.embit.platform.ApiConfig
import eco.emergi.embit.platform.DefaultSignedOutSignal
import eco.emergi.embit.platform.FakeTokenStore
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

private const val DEVICE_ID = "22222222-2222-2222-2222-222222222222"

/** Delegates every call to [delegate] except the Nth [insertReadings], which fails. */
private class FailingInsertBatteryRepository(
    private val delegate: IBatteryRepository,
    private val failOnInsertCall: Int
) : IBatteryRepository by delegate {
    private var insertCalls = 0

    override suspend fun insertReadings(readings: List<BatteryReading>): Result<Unit> {
        insertCalls++
        return if (insertCalls == failOnInsertCall) {
            Result.failure(Exception("disk full"))
        } else {
            delegate.insertReadings(readings)
        }
    }
}

class ImportBatteryDataUseCaseTest {

    private val wireJson = Json { ignoreUnknownKeys = true }
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, listOf(ContentType.Application.Json.toString()))

    // Each reading needs a distinct recordedAt: ImportBatteryDataUseCase dedupes remote against
    // local readings by timestamp, so identical timestamps across pages would collide as
    // spurious conflicts and never reach insertReadings at all.
    private fun sampleWireReading(clientUuid: String, recordedAt: String) = ReadingWireModel(
        clientUuid = clientUuid,
        recordedAt = recordedAt,
        voltageMv = 4000,
        currentUa = -500_000,
        temperatureC = 25.0f,
        levelPct = 80,
        state = "discharging",
        chargingType = null
    )

    // Kept short: a long backtick test name plus a named lambda val can overflow the
    // encrypted-filename limit of some home-dir filesystems (e.g. eCryptfs) for the generated
    // nested-lambda .class file.
    @Test
    fun `a failing insert stops the cursor at the last good page`() = runTest(UnconfinedTestDispatcher()) {
        val engine = MockEngine { request ->
            val since = request.url.parameters["since"]
            val page = when (since) {
                "1970-01-01T00:00:00Z" -> RestorePageResponse(
                    items = listOf(sampleWireReading("a", "2026-01-01T00:00:00Z")),
                    nextSince = "cursor-a"
                )
                "cursor-a" -> RestorePageResponse(
                    items = listOf(sampleWireReading("b", "2026-01-01T00:01:00Z")),
                    nextSince = "cursor-b"
                )
                "cursor-b" -> RestorePageResponse(
                    items = listOf(sampleWireReading("c", "2026-01-01T00:02:00Z")),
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
        val fakeBatteryRepository = FakeBatteryRepository()
        // The 2nd insertReadings call corresponds to page "b" - fail exactly that one.
        val failingBatteryRepository = FailingInsertBatteryRepository(fakeBatteryRepository, failOnInsertCall = 2)
        val syncRepository = EmrgiSyncRepository(
            apiClient = EmrgiApiClient(
                engine = engine,
                apiConfig = ApiConfig(baseUrl = "https://example.test"),
                tokenStore = FakeTokenStore(initialToken = "token"),
                signedOutSignal = DefaultSignedOutSignal()
            ),
            batteryRepository = failingBatteryRepository,
            syncStateStore = syncStateStore,
            tokenStore = FakeTokenStore(initialToken = "token")
        )
        val useCase = ImportBatteryDataUseCase(syncRepository = syncRepository, batteryRepository = failingBatteryRepository)

        val result = useCase(startTimestamp = 0, endTimestamp = 0, limit = 1000)

        assertTrue(result is ImportBatteryDataUseCase.ImportResult.Failure)
        assertEquals(1, fakeBatteryRepository.getAll().size, "only page \"a\" should have been inserted")
        assertEquals("cursor-a", syncStateStore.get("restore_cursor"))

        // A later run (insert no longer fails) re-fetches from the persisted cursor and finishes the job.
        val recovered = useCase(startTimestamp = 0, endTimestamp = 0, limit = 1000)

        assertTrue(recovered is ImportBatteryDataUseCase.ImportResult.Success)
        assertEquals(2, (recovered as ImportBatteryDataUseCase.ImportResult.Success).imported)
        assertEquals(3, fakeBatteryRepository.getAll().size)
        // The backlog is now exhausted (next_since null on page "c"): the cursor is cleared
        // rather than left at "cursor-b", so a later restore starts over from startTimestamp.
        assertEquals(null, syncStateStore.get("restore_cursor"))
    }
}
