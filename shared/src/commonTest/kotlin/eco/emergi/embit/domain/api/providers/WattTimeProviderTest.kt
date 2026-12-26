package eco.emergi.embit.domain.api.providers

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [WattTimeProvider]'s no-provider-key behavior: release builds (no sample data
 * allowed) must never surface placeholder numbers as if they were live, while debug builds may
 * fall back to sample data as long as it is labeled as such.
 */
class WattTimeProviderTest {

    @Test
    fun releaseBuildWithNoApiKeyReportsNotAvailableInsteadOfANumber() = runTest {
        val provider = WattTimeProvider(apiKey = null, allowSampleData = false)

        val result = provider.fetchGridStatus("CAISO_NORTH")

        assertTrue(result.isFailure, "release build with no key should not return grid data")
        val message = result.exceptionOrNull()?.message ?: ""
        assertTrue(
            message.contains("not available", ignoreCase = true),
            "expected a plain 'not available' message, got: $message"
        )
    }

    @Test
    fun debugBuildWithNoApiKeySampleDataIsLabeledAsSample() = runTest {
        val provider = WattTimeProvider(apiKey = null, allowSampleData = true)

        val result = provider.fetchGridStatus("CAISO_NORTH")

        assertTrue(result.isSuccess)
        val gridStatus = result.getOrThrow()
        assertTrue(gridStatus.isSampleData, "sample data must carry the sample label")
    }

    @Test
    fun defaultConstructorDoesNotAllowSampleDataByItself() = runTest {
        // Guards against ever reintroducing a hardcoded `useMockData = true`/`allowSampleData =
        // true` default: callers (GridDataRepository) must explicitly opt in via GridConfig.
        val provider = WattTimeProvider(apiKey = null)

        val result = provider.fetchGridStatus("CAISO_NORTH")

        assertFalse(result.isSuccess)
        assertEquals("Grid status not available", result.exceptionOrNull()?.message)
    }
}
