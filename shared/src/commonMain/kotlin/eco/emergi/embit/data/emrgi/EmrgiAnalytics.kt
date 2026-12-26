package eco.emergi.embit.data.emrgi

import eco.emergi.embit.domain.repositories.IAnalyticsConsentRepository
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.CancellationException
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
 * periodic tick so partial (sub-[MAX_BATCH_SIZE]) batches still make it out. Consent and the
 * bearer are re-checked before every batch (not just once for the whole flush) - including a
 * second bearer check right after the suspending consent lookup, in case sign-out raced that
 * lookup - and a batch that comes back [EmrgiApiError.Unauthorized] stops the flush instead of
 * sending the remaining batches on what is now a signed-out session; either way the events in
 * any batch that never went out are dropped, not requeued.
 */
class EmrgiAnalytics(
    private val apiClient: EmrgiApiClient,
    private val analyticsRepository: IAnalyticsConsentRepository,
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

        for (batch in pending.chunked(MAX_BATCH_SIZE)) {
            // Local-only mode: no emrgi bearer, so this (and anything else recorded before
            // the user signs in) is dropped, never sent.
            if (tokenStore.getToken() == null) return
            if (!consentGranted()) return
            // consentGranted() suspends (e.g. a Firestore read); re-check the bearer after it
            // returns in case sign-out raced the lookup and cleared it while we were waiting.
            if (tokenStore.getToken() == null) return

            val result = apiClient.post<EventsAck, EventsRequest>("/api/v1/events", body = EventsRequest(batch))
            if (result is EmrgiResult.Failure && result.error == EmrgiApiError.Unauthorized) return
        }
    }

    /**
     * A failure reading the consent source (e.g. a Firestore listener error) is treated the
     * same as an explicit denial - dropping the batch - rather than letting [flush] throw and
     * abort whatever called it (e.g. [eco.emergi.embit.presentation.AuthViewModel.signOut],
     * which must still clear the bearer and sign out even if this lookup fails).
     */
    private suspend fun consentGranted(): Boolean = try {
        analyticsRepository.getAnalyticsConsent().first().analyticsEnabled
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("EmrgiAnalytics: consent lookup failed, treating as denied: ${e.message}")
        false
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
