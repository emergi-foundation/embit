package eco.emergi.embit.data.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Verifies [SqlDelightSyncStateStore] against a real (in-memory) SQLite-backed [EmbitDatabase]. */
class SqlDelightSyncStateStoreTest {

    private fun newStore(): SyncStateStore {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        EmbitDatabase.Schema.create(driver).value
        return SqlDelightSyncStateStore(EmbitDatabase(driver))
    }

    @Test
    fun `get returns null for a key that was never set`() = runTest {
        assertNull(newStore().get("device_id"))
    }

    @Test
    fun `set then get round-trips the value`() = runTest {
        val store = newStore()

        store.set("device_id", "11111111-1111-1111-1111-111111111111")

        assertEquals("11111111-1111-1111-1111-111111111111", store.get("device_id"))
    }

    @Test
    fun `set overwrites a previously stored value for the same key`() = runTest {
        val store = newStore()

        store.set("restore_cursor", "cursor-a")
        store.set("restore_cursor", "cursor-b")

        assertEquals("cursor-b", store.get("restore_cursor"))
    }

    @Test
    fun `clear removes the stored value`() = runTest {
        val store = newStore()
        store.set("device_id", "11111111-1111-1111-1111-111111111111")

        store.clear("device_id")

        assertNull(store.get("device_id"))
    }
}
