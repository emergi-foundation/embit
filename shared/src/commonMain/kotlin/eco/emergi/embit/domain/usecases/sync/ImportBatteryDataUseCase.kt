package eco.emergi.embit.domain.usecases.sync

import eco.emergi.embit.domain.models.BatteryReading
import eco.emergi.embit.domain.models.BatteryState
import eco.emergi.embit.domain.models.ChargingType
import eco.emergi.embit.domain.models.SyncableBatteryReading
import eco.emergi.embit.domain.repositories.IBatteryRepository
import eco.emergi.embit.domain.repositories.ISyncRepository
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

/**
 * Use case for importing battery data from Firestore to local database.
 * Downloads readings from the cloud and merges them with local data.
 */
class ImportBatteryDataUseCase(
    private val syncRepository: ISyncRepository,
    private val batteryRepository: IBatteryRepository
) {
    /**
     * Import battery readings from cloud for a specific time range
     *
     * @param startTimestamp Start of time range (milliseconds)
     * @param endTimestamp End of time range (milliseconds)
     * @param limit Maximum number of readings to fetch
     * @param conflictStrategy Strategy for handling conflicts (KEEP_NEWER, KEEP_LOCAL, KEEP_REMOTE)
     * @return Result with count of imported readings
     */
    suspend operator fun invoke(
        startTimestamp: Long = 0,
        endTimestamp: Long = Clock.System.now().toEpochMilliseconds(),
        limit: Int = 1000,
        conflictStrategy: ConflictStrategy = ConflictStrategy.KEEP_NEWER
    ): ImportResult {
        if (!syncRepository.isReadyToSync()) {
            return ImportResult.Failure("User not authenticated")
        }

        return try {
            val localReadingsResult = batteryRepository.getReadingsInRange(
                start = Instant.fromEpochMilliseconds(startTimestamp),
                end = Instant.fromEpochMilliseconds(endTimestamp)
            )
            val knownByTimestamp = (localReadingsResult.getOrNull() ?: emptyList())
                .associateBy { it.timestamp.toEpochMilliseconds() }
                .toMutableMap()

            val tally = ImportTally()
            var importError: String? = null

            // The restore cursor (persisted by syncRepository) only advances once a page's
            // readings are imported here, so a failing insert stops paging with the cursor left
            // at the last fully-imported page - the next run re-fetches from there.
            val fetchResult = syncRepository.fetchBatteryReadings(startTimestamp, endTimestamp, limit) { page ->
                importPage(page, knownByTimestamp, conflictStrategy, tally)
                    .onFailure { importError = "Failed to insert imported readings: ${it.message}" }
            }

            if (fetchResult.isFailure) {
                return ImportResult.Failure(importError ?: "Failed to fetch remote readings: ${fetchResult.exceptionOrNull()?.message}")
            }

            ImportResult.Success(imported = tally.imported, skipped = tally.skipped, conflicts = tally.conflicts)
        } catch (e: Exception) {
            ImportResult.Failure("Import failed: ${e.message}")
        }
    }

    /** Resolves conflicts for one restore page against [knownByTimestamp], then inserts the survivors. */
    private suspend fun importPage(
        page: List<SyncableBatteryReading>,
        knownByTimestamp: MutableMap<Long, BatteryReading>,
        conflictStrategy: ConflictStrategy,
        tally: ImportTally
    ): Result<Unit> {
        val toImport = mutableListOf<BatteryReading>()
        page.forEach { remoteReading ->
            val localReading = knownByTimestamp[remoteReading.timestamp]
            when {
                localReading == null -> toImport.add(remoteReading.toBatteryReading())
                shouldImportOverConflict(remoteReading, localReading, conflictStrategy) -> {
                    tally.conflicts++
                    toImport.add(remoteReading.toBatteryReading())
                }
                else -> {
                    tally.conflicts++
                    tally.skipped++
                }
            }
        }
        if (toImport.isEmpty()) return Result.success(Unit)

        val insertResult = batteryRepository.insertReadings(toImport)
        if (insertResult.isFailure) return Result.failure(insertResult.exceptionOrNull() ?: Exception("Insert failed"))

        toImport.forEach { knownByTimestamp[it.timestamp.toEpochMilliseconds()] = it }
        tally.imported += toImport.size
        return Result.success(Unit)
    }

    private fun shouldImportOverConflict(
        remoteReading: SyncableBatteryReading,
        localReading: BatteryReading,
        conflictStrategy: ConflictStrategy
    ): Boolean = when (conflictStrategy) {
        // Compare sync timestamps if available (remote has syncedAt); local readings don't have
        // syncedAt, so default to their own timestamp.
        ConflictStrategy.KEEP_NEWER -> (remoteReading.syncedAt ?: 0) > localReading.timestamp.toEpochMilliseconds()
        ConflictStrategy.KEEP_LOCAL -> false
        ConflictStrategy.KEEP_REMOTE -> true
    }

    private class ImportTally {
        var imported = 0
        var skipped = 0
        var conflicts = 0
    }

    /**
     * Strategy for resolving conflicts when same reading exists locally and remotely
     */
    enum class ConflictStrategy {
        /** Keep the reading with the newer sync timestamp */
        KEEP_NEWER,
        /** Always keep the local reading */
        KEEP_LOCAL,
        /** Always keep the remote reading */
        KEEP_REMOTE
    }

    /**
     * Result of import operation
     */
    sealed class ImportResult {
        data class Success(
            val imported: Int,
            val skipped: Int,
            val conflicts: Int
        ) : ImportResult()

        data class Failure(val error: String) : ImportResult()
    }
}

/**
 * Extension function to convert SyncableBatteryReading to BatteryReading
 */
private fun SyncableBatteryReading.toBatteryReading(): BatteryReading {
    return BatteryReading(
        id = this.id,
        timestamp = Instant.fromEpochMilliseconds(this.timestamp),
        voltageMillivolts = this.voltageMillivolts,
        amperageMicroamps = this.amperageMicroamps,
        temperatureCelsius = this.temperatureCelsius,
        batteryPercentage = this.batteryPercentage,
        batteryState = parseBatteryState(this.batteryStateType, this.chargingType),
        clientUuid = this.clientUuid
    )
}

/**
 * Parse battery state from string type
 */
private fun parseBatteryState(stateType: String, chargingType: String?): BatteryState {
    return when (stateType.lowercase()) {
        "charging" -> BatteryState.Charging(
            chargingType?.let { runCatching { ChargingType.valueOf(it) }.getOrNull() } ?: ChargingType.UNKNOWN
        )
        "discharging" -> BatteryState.Discharging
        "full" -> BatteryState.Full
        "not_charging", "notcharging" -> BatteryState.NotCharging
        else -> BatteryState.Unknown
    }
}
