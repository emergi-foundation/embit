package eco.emergi.embit.data.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies the v1 -> v2 SQLDelight migration (1.sqm): every pre-existing BatteryReading row
 * gets backfilled with a non-null, unique clientUuid, and the SyncState table is created.
 */
class BatteryReadingMigrationTest {

    // Mirrors the v1 BatteryReading.sq schema (before clientUuid/SyncState were added).
    private val v1Schema = """
        CREATE TABLE IF NOT EXISTS BatteryReading (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            timestamp INTEGER NOT NULL,
            voltageMillivolts INTEGER NOT NULL,
            amperageMicroamps INTEGER NOT NULL,
            temperatureCelsius REAL,
            batteryPercentage INTEGER NOT NULL,
            batteryState TEXT NOT NULL,
            chargingType TEXT,
            syncedAt INTEGER
        )
    """.trimIndent()

    private fun v1Driver(rowCount: Int): JdbcSqliteDriver {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, v1Schema, 0)
        repeat(rowCount) { index ->
            driver.execute(
                null,
                """
                INSERT INTO BatteryReading
                    (timestamp, voltageMillivolts, amperageMicroamps, batteryPercentage, batteryState)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                5
            ) {
                bindLong(0, 1_000L + index)
                bindLong(1, 3_800L)
                bindLong(2, -500_000L)
                bindLong(3, 80L + index)
                bindString(4, "Discharging")
            }
        }
        return driver
    }

    @Test
    fun `migration backfills a non-null unique clientUuid on every existing row and creates SyncState`() {
        val driver = v1Driver(rowCount = 5)

        EmbitDatabase.Schema.migrate(driver, oldVersion = 1, newVersion = 2).value

        val database = EmbitDatabase(driver)
        val readings = database.batteryReadingQueries.getAllReadingsInRange(0L, Long.MAX_VALUE).executeAsList()

        assertEquals(5, readings.size)
        readings.forEach { reading -> assertNotNull(reading.clientUuid, "clientUuid must be backfilled") }

        val distinctUuids = readings.mapNotNull { it.clientUuid }.toSet()
        assertEquals(readings.size, distinctUuids.size, "every backfilled clientUuid must be unique")

        // SyncState must exist and be queryable (empty is fine, it's new).
        assertTrue(database.syncStateQueries.getAllSyncState().executeAsList().isEmpty())
    }
}
