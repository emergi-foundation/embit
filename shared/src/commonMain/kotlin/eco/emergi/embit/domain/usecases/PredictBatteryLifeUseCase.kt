package eco.emergi.embit.domain.usecases

import eco.emergi.embit.domain.models.BatteryReading
import eco.emergi.embit.domain.models.BatteryState
import eco.emergi.embit.domain.models.ChargingType
import eco.emergi.embit.domain.repositories.IBatteryRepository
import kotlinx.datetime.Clock
import kotlin.time.Duration.Companion.hours

/**
 * Use case for predicting remaining battery life based on current usage patterns.
 */
class PredictBatteryLifeUseCase(
    private val repository: IBatteryRepository
) {
    /**
     * Predict remaining battery life based on recent usage
     * @param currentReading Current battery reading
     * @return Predicted time remaining in hours
     */
    suspend operator fun invoke(currentReading: BatteryReading?): Result<BatteryLifePrediction> {
        if (currentReading == null) {
            return Result.failure(Exception("No current battery reading available"))
        }

        val now = Clock.System.now()
        val windowStart = now - SAMPLING_WINDOW
        val recentReadings = repository.getReadingsInRange(windowStart, now, limit = 100)
            .getOrNull() ?: emptyList()
        val readingsSinceLastTransition = readingsInCurrentState(recentReadings, currentReading)

        val prediction = if (currentReading.isCharging) {
            buildChargingPrediction(currentReading, readingsSinceLastTransition)
        } else {
            buildDischargingPrediction(currentReading, readingsSinceLastTransition)
        }

        return Result.success(prediction)
    }

    /**
     * Keep only the readings taken after the most recent charging/discharging transition, so a
     * stale trend from before the cable was plugged in (or pulled out) can't pollute the rate
     * computed for the state the device is actually in right now.
     */
    private fun readingsInCurrentState(
        readings: List<BatteryReading>,
        current: BatteryReading
    ): List<BatteryReading> {
        val sorted = readings.sortedBy { it.timestamp }
        val lastTransition = sorted.lastOrNull { it.isCharging != current.isCharging }
            ?: return sorted
        return sorted.filter { it.timestamp > lastTransition.timestamp }
    }

    private fun buildChargingPrediction(
        current: BatteryReading,
        readings: List<BatteryReading>
    ): BatteryLifePrediction {
        val observedRate = rateOfChangePerHour(readings)
        val rate = observedRate?.takeIf { it > 0.0 } ?: fallbackChargingRate(current)
        val remainingPercentage = 100 - current.batteryPercentage
        val hoursRemaining = (remainingPercentage / rate).coerceIn(0.1, 24.0)

        return BatteryLifePrediction(
            isCharging = true,
            hoursRemaining = hoursRemaining,
            percentagePerHour = rate,
            confidenceLevel = confidenceForSampleSize(readings.size),
            basedOnMinutes = elapsedMinutes(readings)
        )
    }

    private fun buildDischargingPrediction(
        current: BatteryReading,
        readings: List<BatteryReading>
    ): BatteryLifePrediction {
        val observedRate = rateOfChangePerHour(readings)
        val dischargeRate = observedRate?.let { -it }

        val (hoursRemaining, percentagePerHour) = when {
            dischargeRate == null ->
                estimateSimpleDischargeTime(current) to FALLBACK_DISCHARGE_RATE
            dischargeRate <= MINIMAL_DRAIN_THRESHOLD ->
                VERY_LONG_HOURS to 0.0
            else ->
                (current.batteryPercentage / dischargeRate).coerceIn(0.0, 48.0) to -dischargeRate
        }

        return BatteryLifePrediction(
            isCharging = false,
            hoursRemaining = hoursRemaining,
            percentagePerHour = percentagePerHour,
            confidenceLevel = confidenceForSampleSize(readings.size),
            basedOnMinutes = elapsedMinutes(readings)
        )
    }

    /**
     * Average %/hour change across the sampling window (positive = gaining charge).
     * Null when there are too few readings, or too little elapsed time, to trust it.
     */
    private fun rateOfChangePerHour(readings: List<BatteryReading>): Double? {
        if (readings.size < 2) return null

        val sorted = readings.sortedBy { it.timestamp }
        val first = sorted.first()
        val last = sorted.last()
        val elapsedHours = (last.timestamp - first.timestamp).inWholeSeconds / 3600.0
        if (elapsedHours <= 0.0) return null

        return (last.batteryPercentage - first.batteryPercentage) / elapsedHours
    }

    /** Time span, in minutes, covered by the sampling window used for the prediction. */
    private fun elapsedMinutes(readings: List<BatteryReading>): Int {
        if (readings.size < 2) return 0
        val sorted = readings.sortedBy { it.timestamp }
        return (sorted.last().timestamp - sorted.first().timestamp).inWholeMinutes.toInt()
    }

    private fun confidenceForSampleSize(sampleSize: Int): ConfidenceLevel = when {
        sampleSize >= HIGH_CONFIDENCE_SAMPLE_SIZE -> ConfidenceLevel.HIGH
        sampleSize >= MEDIUM_CONFIDENCE_SAMPLE_SIZE -> ConfidenceLevel.MEDIUM
        else -> ConfidenceLevel.LOW
    }

    /** Charging-type-based estimate used only when there isn't enough history to measure a real rate. */
    private fun fallbackChargingRate(reading: BatteryReading): Double {
        val state = reading.batteryState
        return if (state is BatteryState.Charging) {
            when (state.chargingType) {
                ChargingType.AC -> 45.0 // Fast charging
                ChargingType.USB -> 25.0 // Slow charging
                ChargingType.WIRELESS -> 30.0 // Medium
                else -> 35.0 // Unknown, assume medium
            }
        } else {
            35.0
        }
    }

    private fun estimateSimpleDischargeTime(reading: BatteryReading): Double {
        // Simple estimate based on current power draw
        val power = reading.powerMilliwatts

        // Typical battery: 3000-4000 mAh at 3.7V = ~11-15 Wh
        val typicalCapacityWh = 13.0
        val remainingCapacityWh = typicalCapacityWh * (reading.batteryPercentage / 100.0)

        return if (power > 100) {
            (remainingCapacityWh / (power / 1000.0)).coerceIn(0.5, 24.0)
        } else {
            8.0 // Default ~8 hours
        }
    }

    companion object {
        // Wide enough that a reading sampled "an hour ago" by a caller never lands right on the
        // window edge, where it could be pushed out by the small amount of real time that elapses
        // between when the data was read and when this use case takes its own Clock.System.now().
        private val SAMPLING_WINDOW = 3.hours
        private const val MINIMAL_DRAIN_THRESHOLD = 0.01
        private const val VERY_LONG_HOURS = 999.0
        private const val FALLBACK_DISCHARGE_RATE = -15.0
        private const val MEDIUM_CONFIDENCE_SAMPLE_SIZE = 3
        private const val HIGH_CONFIDENCE_SAMPLE_SIZE = 10
    }
}

/**
 * Battery life prediction result
 */
data class BatteryLifePrediction(
    val isCharging: Boolean,
    val hoursRemaining: Double,
    val percentagePerHour: Double,
    val confidenceLevel: ConfidenceLevel,
    val basedOnMinutes: Int
) {
    /**
     * Get formatted time remaining as "Xh Ym"
     */
    val formattedTime: String
        get() {
            val hours = hoursRemaining.toInt()
            val minutes = ((hoursRemaining - hours) * 60).toInt()
            return if (hours > 0) {
                "${hours}h ${minutes}m"
            } else {
                "${minutes}m"
            }
        }

    /**
     * Get prediction quality message
     */
    val qualityMessage: String
        get() = when (confidenceLevel) {
            ConfidenceLevel.HIGH -> "Based on recent usage patterns"
            ConfidenceLevel.MEDIUM -> "Estimate based on limited data"
            ConfidenceLevel.LOW -> "Rough estimate - gathering more data"
        }
}

/**
 * Confidence level for predictions
 */
enum class ConfidenceLevel {
    LOW,    // fewer than 3 readings in the sampling window
    MEDIUM, // 3-9 readings in the sampling window
    HIGH    // 10+ readings in the sampling window
}
