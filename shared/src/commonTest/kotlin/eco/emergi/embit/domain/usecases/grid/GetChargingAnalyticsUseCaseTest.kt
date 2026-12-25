package eco.emergi.embit.domain.usecases.grid

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit tests for [formatDecimal], the multiplatform-compatible alternative to String.format()
 * used throughout [GetChargingAnalyticsUseCase]'s recommendation text.
 */
class GetChargingAnalyticsUseCaseTest {

    @Test
    fun formatDecimalRoundsCentsInsteadOfTruncating() {
        assertEquals("1.15", formatDecimal(1.15, 2))
        assertEquals("0.29", formatDecimal(0.29, 2))
        assertEquals("1.14", formatDecimal(1.14, 2))
    }

    @Test
    fun formatDecimalHandlesNegativeValues() {
        assertEquals("-1.15", formatDecimal(-1.15, 2))
    }

    @Test
    fun formatDecimalSupportsThreeDecimalPlaces() {
        assertEquals("1.235", formatDecimal(1.2346, 3))
    }

    @Test
    fun formatDecimalSupportsZeroDecimalPlaces() {
        assertEquals("12", formatDecimal(12.4, 0))
    }
}
