package eco.emergi.embit.domain.api.providers

import eco.emergi.embit.domain.models.*
import eco.emergi.embit.domain.repositories.IGridDataProvider
import eco.emergi.embit.platform.GridProviderConfig
import kotlinx.datetime.Clock
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.random.Random

/**
 * WattTime API provider for real-time grid emissions data
 *
 * WattTime provides marginal operating emissions rate (MOER) data
 * which shows the real-time carbon intensity of electricity grids.
 *
 * API: https://www.watttime.org/api-documentation/
 *
 * TODO: Implement actual API integration when ready
 * - Register for API key at https://www.watttime.org/
 * - Add authentication (username/password -> access token)
 * - Implement actual HTTP requests
 * - Handle rate limiting and caching
 *
 * [useMockData] must only ever be true in a debug build with no [apiKey] configured (see
 * [fromConfig]) - a release build must never present sample data as a real reading. With no
 * [apiKey] and [useMockData] false, [fetchGridStatus] reports the grid as unavailable rather
 * than inventing a number.
 */
class WattTimeProvider(
    private val apiKey: String? = null,
    private val useMockData: Boolean = false
) : IGridDataProvider {

    override val providerName: String = "WattTime"

    companion object {
        private const val BASE_URL = "https://api2.watttime.org/v2"

        const val GRID_STATUS_UNAVAILABLE_MESSAGE = "Grid status not available"

        // WattTime uses "balancing authority" regions
        // Examples: CAISO_NORTH (Northern California), PJM (Mid-Atlantic), ERCOT (Texas)
        private val SUPPORTED_REGIONS = setOf(
            "CAISO_NORTH", "CAISO_ZP26", "PJM", "ERCOT", "NYISO",
            "ISONE", "MISO", "SPP", "BPAT", "PACE"
        )

        /**
         * Build a provider from the app's grid config. Sample data is only ever generated when
         * no API key is configured AND the build is debug; a release build (or any build with no
         * key) falls through to [fetchGridStatus] reporting the grid as unavailable.
         */
        fun fromConfig(config: GridProviderConfig): WattTimeProvider {
            val apiKey = config.wattTimeApiKey?.takeIf { it.isNotBlank() }
            return WattTimeProvider(
                apiKey = apiKey,
                useMockData = config.isDebugBuild && apiKey == null
            )
        }
    }

    override suspend fun fetchGridStatus(location: String): Result<GridStatus> {
        return when {
            useMockData ->
                // Placeholder: debug-only sample data, labeled as such via GridStatus.isSample.
                Result.success(generatePlaceholderGridStatus(location, isSample = true))
            apiKey == null ->
                // No working provider configured - never fabricate a number.
                Result.failure(Exception(GRID_STATUS_UNAVAILABLE_MESSAGE))
            else -> {
                // TODO: Implement real API call
                // 1. Get access token: POST /login
                // 2. Get region from location: GET /ba-from-loc?latitude={lat}&longitude={lon}
                // 3. Get real-time data: GET /index?ba={region}
                Result.failure(Exception("WattTime API integration not yet implemented"))
            }
        }
    }

    override suspend fun supportsLocation(location: String): Boolean {
        // TODO: When implementing real API, use /ba-from-loc endpoint to check
        return location in SUPPORTED_REGIONS || location.contains(",") // lat,lon format
    }

    override fun getLocationFormatHint(): String {
        return "Use balancing authority abbreviation (e.g., 'CAISO_NORTH') or latitude,longitude (e.g., '37.7749,-122.4194')"
    }

    /**
     * Placeholder implementation generating realistic grid data
     * Based on typical grid behavior patterns
     */
    private fun generatePlaceholderGridStatus(location: String, isSample: Boolean): GridStatus {
        val now = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        val hour = now.hour
        val isWeekend = now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY

        // Simulate renewable percentage based on time and region
        val renewablePercentage = when {
            location.contains("CAISO") -> {
                // California has high solar during day
                when (hour) {
                    in 10..16 -> 70.0 + (Random.nextDouble() * 15)  // Peak solar
                    in 7..9, in 17..19 -> 45.0 + (Random.nextDouble() * 20)
                    else -> 20.0 + (Random.nextDouble() * 15)
                }
            }
            location.contains("ERCOT") -> {
                // Texas has mix of wind and solar
                when (hour) {
                    in 10..16 -> 55.0 + (Random.nextDouble() * 20)  // Solar peak
                    in 0..5 -> 50.0 + (Random.nextDouble() * 15)    // Wind overnight
                    else -> 35.0 + (Random.nextDouble() * 15)
                }
            }
            location.contains("PJM") -> {
                // Mid-Atlantic: moderate renewables
                when (hour) {
                    in 11..15 -> 35.0 + (Random.nextDouble() * 15)
                    else -> 20.0 + (Random.nextDouble() * 10)
                }
            }
            else -> {
                // Default pattern
                when (hour) {
                    in 10..16 -> 45.0 + (Random.nextDouble() * 20)
                    else -> 25.0 + (Random.nextDouble() * 15)
                }
            }
        }

        // Calculate carbon intensity (grams CO2 per kWh)
        // Lower renewable % = higher carbon intensity
        val carbonIntensity = CarbonIntensity(
            gramsPerKwh = 450.0 - (renewablePercentage * 3.5),
            level = when (renewablePercentage) {
                in 70.0..100.0 -> CarbonLevel.VERY_LOW
                in 50.0..70.0 -> CarbonLevel.LOW
                in 30.0..50.0 -> CarbonLevel.MODERATE
                in 15.0..30.0 -> CarbonLevel.HIGH
                else -> CarbonLevel.VERY_HIGH
            },
            renewablePercentage = renewablePercentage
        )

        // Grid stress varies by time and weekend
        val gridStress = when {
            isWeekend -> GridStressLevel.LOW
            hour in 17..21 -> GridStressLevel.HIGH  // Evening peak
            hour in 11..15 -> GridStressLevel.MODERATE  // Daytime
            else -> GridStressLevel.NORMAL
        }

        // Pricing follows grid stress and renewable availability
        val (pricingTier, pricePerKwh) = when {
            gridStress == GridStressLevel.HIGH && renewablePercentage < 40 ->
                PricingTier.ON_PEAK to (15.0 + Random.nextDouble() * 5)
            hour in 10..16 && renewablePercentage > 60 ->
                PricingTier.OFF_PEAK to (8.0 + Random.nextDouble() * 2)
            else ->
                PricingTier.MID_PEAK to (11.0 + Random.nextDouble() * 3)
        }

        return GridStatus(
            timestamp = Clock.System.now().toEpochMilliseconds(),
            stressLevel = gridStress,
            carbonIntensity = carbonIntensity,
            pricing = GridPricing(
                pricingTier = pricingTier,
                pricePerKwh = pricePerKwh
            ),
            location = location,
            gridOperator = extractGridOperator(location),
            isSample = isSample
        )
    }

    private fun extractGridOperator(location: String): String {
        return when {
            location.contains("CAISO") -> "California ISO"
            location.contains("ERCOT") -> "ERCOT (Texas)"
            location.contains("PJM") -> "PJM Interconnection"
            location.contains("NYISO") -> "New York ISO"
            location.contains("ISONE") -> "ISO New England"
            location.contains("MISO") -> "Midcontinent ISO"
            else -> "Local Grid Operator"
        }
    }
}

/**
 * Instructions for implementing real WattTime API integration:
 *
 * 1. Authentication:
 *    POST https://api2.watttime.org/v2/login
 *    Headers: Authorization: Basic {base64(username:password)}
 *    Response: { "token": "..." }
 *
 * 2. Get Balancing Authority from Location:
 *    GET https://api2.watttime.org/v2/ba-from-loc?latitude={lat}&longitude={lon}
 *    Headers: Authorization: Bearer {token}
 *    Response: { "abbrev": "CAISO_NORTH", "name": "California ISO - North" }
 *
 * 3. Get Real-time Grid Index:
 *    GET https://api2.watttime.org/v2/index?ba={balancing_authority}
 *    Headers: Authorization: Bearer {token}
 *    Response: {
 *      "ba": "CAISO_NORTH",
 *      "freq": "300",
 *      "percent": "53",  // Percentile ranking (0-100, higher = cleaner)
 *      "moer": "850.743"  // Marginal operating emissions rate (lbs CO2/MWh)
 *    }
 *
 * 4. Convert MOER to renewable percentage:
 *    - MOER ranges typically: 500-2000 lbs CO2/MWh
 *    - Lower MOER = more renewables
 *    - Use percent field directly or calculate from MOER baseline
 *
 * 5. Add caching:
 *    - WattTime updates every 5 minutes
 *    - Cache responses to avoid rate limits
 *    - Token expires after 30 minutes - implement refresh
 */
