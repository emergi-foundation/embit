package eco.emergi.embit.data.firebase

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.EventListener
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import eco.emergi.embit.domain.models.AnalyticsConsent
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * "No stored consent decision" must always be observed as denied - never silently treated as a
 * grant - whether that absence is a Firestore document that was never created (`exists=false`)
 * or one that exists but is missing a specific field. Only an explicit `true` on a field grants
 * it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseAnalyticsRepositoryTest {

    private val userId = "user-1"

    private fun repository(documentRef: DocumentReference): FirebaseAnalyticsRepository {
        val consentCollection = mockk<CollectionReference>()
        every { consentCollection.document(any()) } returns documentRef

        val userDocument = mockk<DocumentReference>()
        every { userDocument.collection(any()) } returns consentCollection

        val usersCollection = mockk<CollectionReference>()
        every { usersCollection.document(userId) } returns userDocument

        val firestore = mockk<FirebaseFirestore>()
        every { firestore.collection("users") } returns usersCollection

        val firebaseUser = mockk<FirebaseUser>()
        every { firebaseUser.uid } returns userId
        val auth = mockk<FirebaseAuth>()
        every { auth.currentUser } returns firebaseUser

        return FirebaseAnalyticsRepository(firestore, auth)
    }

    /** Stubs [DocumentReference.addSnapshotListener] to synchronously deliver [snapshot] once collected. */
    private fun documentReferenceEmitting(snapshot: DocumentSnapshot?): DocumentReference {
        val documentRef = mockk<DocumentReference>()
        val listenerSlot = slot<EventListener<DocumentSnapshot>>()
        every { documentRef.addSnapshotListener(capture(listenerSlot)) } answers {
            listenerSlot.captured.onEvent(snapshot, null)
            mockk<ListenerRegistration>(relaxed = true)
        }
        return documentRef
    }

    @Test
    fun `a document that does not exist yields denied consent for analytics and crash reporting`() =
        runTest(UnconfinedTestDispatcher()) {
            val snapshot = mockk<DocumentSnapshot>()
            every { snapshot.exists() } returns false
            val repo = repository(documentReferenceEmitting(snapshot))

            val consent = repo.getAnalyticsConsent().first()

            assertEquals(false, consent.analyticsEnabled)
            assertEquals(false, consent.crashlyticsEnabled)
        }

    @Test
    fun `a document missing the consent fields yields denied consent, not granted`() =
        runTest(UnconfinedTestDispatcher()) {
            val snapshot = mockk<DocumentSnapshot>()
            every { snapshot.exists() } returns true
            every { snapshot.getBoolean(any()) } returns null
            every { snapshot.getLong(any()) } returns null
            every { snapshot.getString(any()) } returns null
            val repo = repository(documentReferenceEmitting(snapshot))

            val consent = repo.getAnalyticsConsent().first()

            assertEquals(false, consent.analyticsEnabled)
            assertEquals(false, consent.crashlyticsEnabled)
        }

    @Test
    fun `an explicit grant document is observed as granted`() = runTest(UnconfinedTestDispatcher()) {
        val snapshot = mockk<DocumentSnapshot>()
        every { snapshot.exists() } returns true
        every { snapshot.getBoolean("analyticsEnabled") } returns true
        every { snapshot.getBoolean("crashlyticsEnabled") } returns true
        every { snapshot.getBoolean("anonymousDataSharingEnabled") } returns false
        every { snapshot.getBoolean("personalizedRecommendationsEnabled") } returns true
        every { snapshot.getLong(any()) } returns null
        every { snapshot.getString(any()) } returns null
        val repo = repository(documentReferenceEmitting(snapshot))

        val consent = repo.getAnalyticsConsent().first()

        assertEquals(true, consent.analyticsEnabled)
        assertEquals(true, consent.crashlyticsEnabled)
    }

    @Test
    fun `no signed-in user never touches Firestore and yields denied consent`() =
        runTest(UnconfinedTestDispatcher()) {
            val firestore = mockk<FirebaseFirestore>()
            val auth = mockk<FirebaseAuth>()
            every { auth.currentUser } returns null
            val repo = FirebaseAnalyticsRepository(firestore, auth)

            val consent = repo.getAnalyticsConsent().first()

            // Not a full equality check against a fresh AnalyticsConsent.default(): its
            // consentTimestamp is Clock.System.now() at construction time, so two independently
            // built defaults are almost never equal.
            assertEquals(false, consent.analyticsEnabled)
            assertEquals(false, consent.crashlyticsEnabled)
        }
}
