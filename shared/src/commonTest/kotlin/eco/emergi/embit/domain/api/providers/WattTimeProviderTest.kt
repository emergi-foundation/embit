package eco.emergi.embit.domain.api.providers

import eco.emergi.embit.platform.GridProviderConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * embit's grid status must never show sample data as if it were real: a release build with no
 * working provider hides/labels the grid as unavailable, and sample data is only ever generated
 * (and labeled as such) in debug builds.
 */
class WattTimeProviderTest {

    @Test
    fun `release build with no provider key reports grid status unavailable, not a number`() = runTest {
        val provider = WattTimeProvider.fromConfig(
            GridProviderConfig(wattTimeApiKey = null, isDebugBuild = false)
        )

        val result = provider.fetchGridStatus("CAISO_NORTH")

        assertTrue(result.isFailure, "release build with no key must not return a GridStatus")
        assertTrue(
            result.exceptionOrNull()?.message?.contains("not available", ignoreCase = true) == true,
            "failure must say plainly that grid status isn't available"
        )
    }

    @Test
    fun `release build with blank provider key also reports grid status unavailable`() = runTest {
        val provider = WattTimeProvider.fromConfig(
            GridProviderConfig(wattTimeApiKey = "", isDebugBuild = false)
        )

        val result = provider.fetchGridStatus("CAISO_NORTH")

        assertTrue(result.isFailure)
    }

    @Test
    fun `debug build with no provider key falls back to labeled sample data`() = runTest {
        val provider = WattTimeProvider.fromConfig(
            GridProviderConfig(wattTimeApiKey = null, isDebugBuild = true)
        )

        val result = provider.fetchGridStatus("CAISO_NORTH")

        val gridStatus = result.getOrThrow()
        assertTrue(gridStatus.isSample, "debug sample data must carry the sample label")
    }

    @Test
    fun `provider key configured skips sample data regardless of build type`() = runTest {
        val debugWithKey = WattTimeProvider.fromConfig(
            GridProviderConfig(wattTimeApiKey = "a-real-key", isDebugBuild = true)
        )

        val result = debugWithKey.fetchGridStatus("CAISO_NORTH")

        assertFalse(
            result.getOrNull()?.isSample ?: false,
            "a configured provider key must never produce sample data"
        )
    }
}
