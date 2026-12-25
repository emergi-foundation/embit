package eco.emergi.embit.data.local

/**
 * Key/value bookkeeping for sync state (`device_id`, `last_upload_at`, `restore_cursor`),
 * backed by the `SyncState` SQLDelight table. Declared as an interface (rather than a direct
 * [EmbitDatabase] dependency) so [eco.emergi.embit.data.emrgi.EmrgiSyncRepository] can be tested
 * in commonTest with an in-memory fake instead of a platform SQLite driver.
 */
interface SyncStateStore {
    suspend fun get(key: String): String?
    suspend fun set(key: String, value: String)
    suspend fun clear(key: String)
}

/** [SyncStateStore] backed by the real `SyncState` table. */
class SqlDelightSyncStateStore(private val database: EmbitDatabase) : SyncStateStore {
    private val queries = database.syncStateQueries

    override suspend fun get(key: String): String? = queries.getSyncState(key).executeAsOneOrNull()?.value_

    override suspend fun set(key: String, value: String) {
        queries.setSyncState(key, value)
    }

    override suspend fun clear(key: String) {
        queries.setSyncState(key, null)
    }
}
