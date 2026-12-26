package eco.emergi.embit.data.local

/** In-memory [SyncStateStore] test double; avoids any platform SQLite driver in commonTest. */
class FakeSyncStateStore(initial: Map<String, String> = emptyMap()) : SyncStateStore {
    private val values = initial.toMutableMap()

    override suspend fun get(key: String): String? = values[key]

    override suspend fun set(key: String, value: String) {
        values[key] = value
    }

    override suspend fun clear(key: String) {
        values.remove(key)
    }
}
