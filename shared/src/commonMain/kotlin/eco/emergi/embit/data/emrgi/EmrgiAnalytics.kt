package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.repositories.IAnalyticsRepository
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable

@Serializable
data class EmrgiAnalyticsEvent(
    val name: String,
    val ts: Long,
    val props: Map<String, String> = emptyMap()
)

@Serializable
private data class EventsRequest(val events: List<EmrgiAnalyticsEvent>)

/** Only used to confirm a 200; its fields are never read, so any real `/api/v1/events` shape decodes fine. */
@Serializable
private data class EventsAck(val accepted: Int? = null)

/**
 * In-memory analytics queue for `POST /api/v1/events` (card EMBIT-B8), sent in batches of at
 * most [MAX_BATCH_SIZE]. [track] always queues, even while [flush] would currently drop
 * everything (no consent yet, or no emrgi bearer) - a later consent grant or sign-in must not
 * have silently lost events recorded in the meantime. [flush] is the only place that checks
 * consent and the stored bearer, and it re-checks both at send time rather than at [track]
 * time, so an event queued while allowed is dropped - not sent - if consent is revoked or the
 * bearer is cleared before the next flush. Call [flush] on app background, sign-out and a
 * periodic tick so partial (sub-[MAX_BATCH_SIZE]) batches still make it out.
 */
class EmrgiAnalytics(
    private val apiClient: EmrgiApiClient,
    private val analyticsRepository: IAnalyticsRepository,
    private val tokenStore: TokenStore,
    private val clock: Clock = Clock.System
) {
    private val mutex = Mutex()
    private val queue = mutableListOf<EmrgiAnalyticsEvent>()

    suspend fun track(name: String, props: Map<String, String> = emptyMap()) {
        mutex.withLock {
            queue.add(EmrgiAnalyticsEvent(name = name, ts = clock.now().toEpochMilliseconds(), props = props))
        }
    }

    suspend fun flush() {
        val pending = mutex.withLock {
            if (queue.isEmpty()) return
            queue.toList().also { queue.clear() }
        }

        // Local-only mode: no emrgi bearer, so this (and anything else recorded before the
        // user signs in) is dropped, never sent.
        if (tokenStore.getToken() == null) return
        if (!analyticsRepository.getAnalyticsConsent().first().analyticsEnabled) return

        pending.chunked(MAX_BATCH_SIZE).forEach { batch ->
            apiClient.post<EventsAck>("/api/v1/events", body = EventsRequest(batch))
        }
    }

    companion object {
        const val MAX_BATCH_SIZE = 50

        // Event names from the plan (card EMBIT-B8's analytics.EVENT_NAMES allow-list).
        const val APP_OPEN = "embit_app_open"
        const val LOGIN_REQUESTED = "embit_login_requested"
        const val LOGIN_COMPLETED = "embit_login_completed"
        const val SYNC_COMPLETED = "embit_sync_completed"
        const val VPP_EVENT_SHOWN = "embit_vpp_event_shown"
        const val VPP_EVENT_PARTICIPATED = "embit_vpp_event_participated"
    }
}
