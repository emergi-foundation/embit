package eco.emergi.embit.data.emrgi

import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Event names `analytics.EVENT_NAMES` accepts for embit (EMBIT-B8). */
object EmrgiAnalyticsEvents {
    const val APP_OPEN = "embit_app_open"
    const val LOGIN_REQUESTED = "embit_login_requested"
    const val LOGIN_COMPLETED = "embit_login_completed"
    const val SYNC_COMPLETED = "embit_sync_completed"
    const val VPP_EVENT_SHOWN = "embit_vpp_event_shown"
    const val VPP_EVENT_PARTICIPATED = "embit_vpp_event_participated"
}

@Serializable
private data class AnalyticsEvent(val name: String, val ts: Long, val props: Map<String, String> = emptyMap())

@Serializable
private data class EventsRequest(val events: List<AnalyticsEvent>)

/**
 * Batches analytics events in memory and flushes them to `POST /api/v1/events` (EMBIT-B8) in
 * chunks of at most [BATCH_SIZE]. An event is dropped (never queued, never sent) unless consent
 * has been granted via [setConsentGranted] AND the device holds an emrgi bearer token — a
 * signed-out/local-only device makes zero analytics requests.
 */
class EmrgiAnalytics(
    private val apiClient: EmrgiApiClient,
    private val tokenStore: TokenStore,
    private val clock: Clock = Clock.System
) {
    private val mutex = Mutex()
    private val queue = mutableListOf<AnalyticsEvent>()
    @Volatile private var consentGranted: Boolean = false

    fun setConsentGranted(granted: Boolean) {
        consentGranted = granted
    }

    suspend fun track(name: String, props: Map<String, String> = emptyMap()) {
        if (!consentGranted || tokenStore.getToken() == null) return
        val event = AnalyticsEvent(name = name, ts = clock.now().toEpochMilliseconds(), props = props)
        val fullBatch = mutex.withLock {
            queue.add(event)
            if (queue.size >= BATCH_SIZE) queue.toList().also { queue.clear() } else null
        }
        fullBatch?.let { send(it) }
    }

    /** Sends any partial batch still queued, e.g. on app background/sync completion. */
    suspend fun flush() {
        val batch = mutex.withLock {
            queue.toList().also { queue.clear() }.ifEmpty { null }
        }
        batch?.let { send(it) }
    }

    /**
     * Ktor's `post(path, body: Any?)` erases [EventsRequest]'s static type before it reaches
     * ContentNegotiation, so the body is pre-serialized to a JSON string here (Ktor sends a
     * `String` body as-is, with the `Content-Type: application/json` header [EmrgiApiClient]
     * already sets) rather than relying on reflection to find a serializer for it.
     */
    private suspend fun send(events: List<AnalyticsEvent>) {
        val body = Json.encodeToString(EventsRequest.serializer(), EventsRequest(events))
        apiClient.post<JsonElement>("/api/v1/events", body = body)
    }

    companion object {
        const val BATCH_SIZE = 50
    }
}
