package dk.rpix.noter.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Skift af samling fra listen (SPEC afsnit 5, "Skift samling"): én samling i lageret ad gangen. */
class CollectionSwitchTest {
    private val noter = FakeDavServer("/anna/noter/")
    private val arbejde = FakeDavServer("/anna/arbejde/")
    private val store = MemoryNoteStore()

    private fun sync(server: FakeDavServer) = Syncer(store, server.client()).sync()
    private fun titles() = store.visible().map { it.title }.sorted()

    /** Noter i en samling, som en anden enhed har lagt der. */
    private fun seed(server: FakeDavServer, vararg titles: String) {
        val other = MemoryNoteStore()
        for (t in titles) other.add(t)
        Syncer(other, server.client()).sync()
    }

    @Test fun switchShowsOnlyTheNewCollection() {
        seed(noter, "Indkøb")
        seed(arbejde, "Møde", "Budget")
        sync(noter)
        assertEquals(listOf("Indkøb"), titles())

        assertTrue(CollectionSwitch.leave(store, noter.client()))
        assertTrue("lageret er tomt efter skiftet", store.visible().isEmpty())
        assertNull("sync-token er glemt", store.getMeta(Syncer.SYNC_TOKEN))

        sync(arbejde)
        assertEquals(listOf("Budget", "Møde"), titles())
        assertTrue(store.pending().isEmpty())
    }

    @Test fun unsentChangesGoToTheOldCollectionFirst() {
        seed(noter, "Indkøb")
        sync(noter)
        val new = store.add("Skrevet i toget")
        val edited = store.visible().first { it.title == "Indkøb" }
        store.edit(edited.uid, body = "Mælk")
        val gone = store.add("Slettes")
        store.markPushed(gone.uid, "/anna/noter/x.ics", "\"x\"") // findes ikke på serveren: DELETE giver 404

        assertTrue(CollectionSwitch.leave(store, noter.client()))

        assertNotNull("den nye note ligger i den gamle samling", noter.rawOf("/anna/noter/${new.uid}.ics"))
        assertTrue(noter.rawOf(edited.href!!)!!.contains("DESCRIPTION:Mælk"))
        sync(arbejde)
        assertTrue("intet følger med til den nye samling", store.visible().isEmpty())
    }

    @Test fun offlineKeepsEverythingAndDoesNotSwitch() {
        seed(noter, "Indkøb")
        sync(noter)
        val token = store.getMeta(Syncer.SYNC_TOKEN)
        store.add("Skrevet i toget")
        try {
            CollectionSwitch.leave(store, noter.client(offline = true))
            fail("forventede NetworkError")
        } catch (_: NetworkError) {
        }
        assertEquals(listOf("Indkøb", "Skrevet i toget"), titles())
        assertEquals(1, store.pending().size)
        assertEquals(token, store.getMeta(Syncer.SYNC_TOKEN))
    }

    @Test fun wrongPasswordDoesNotSwitch() {
        seed(noter, "Indkøb")
        sync(noter)
        try {
            CollectionSwitch.leave(store, noter.client(password = "forkert"))
            fail("forventede AuthError")
        } catch (_: AuthError) {
        }
        assertEquals(listOf("Indkøb"), titles())
    }

    @Test fun changeMadeDuringTheSyncStopsTheSwitch() {
        seed(noter, "Indkøb")
        sync(noter)
        // En note gemmes, lige efter sync er færdig (fx editorens sidste autosave)
        val leaveWithEdit = CollectionSwitch.leave(store, noter.client(), afterSync = { store.add("Lige nu") })
        assertFalse("en ny ændring stopper skiftet", leaveWithEdit)
        assertEquals(listOf("Indkøb", "Lige nu"), titles())
        assertNotNull(store.getMeta(Syncer.SYNC_TOKEN))
    }

    @Test fun conflictCopyIsSentBeforeTheSwitch() {
        seed(noter, "Indkøb")
        sync(noter)
        val n = store.visible().single()
        // En anden enhed ændrer noten, mens vi også ændrer den
        val other = MemoryNoteStore()
        Syncer(other, noter.client()).sync()
        other.edit(other.visible().single().uid, body = "Fra telefonen")
        Syncer(other, noter.client()).sync()
        store.edit(n.uid, body = "Fra tabletten")

        assertTrue(CollectionSwitch.leave(store, noter.client(), conflictLabel = "(conflict)"))

        Syncer(other, noter.client()).sync()
        assertEquals(listOf("Indkøb", "Indkøb (conflict)"), other.visible().map { it.title }.sorted())
    }

    @Test fun resetKeepsNothingFromTheOldCollection() {
        seed(noter, "a")
        sync(noter)
        store.insert("href:/anna/noter/e.ics", "/anna/noter/e.ics", "\"1\"", "", null, ignored = true)
        store.resetForNewCollection()
        assertTrue(store.withHref().isEmpty())
        assertTrue(store.pending().isEmpty())
        assertNull(store.getMeta(Syncer.SYNC_TOKEN))
    }

    // -- vælgeren på listen --------------------------------------------------

    private val noterInfo = CollectionInfo("/anna/noter/", "Noter", listOf("VJOURNAL"))
    private val arbejdeInfo = CollectionInfo("/anna/arbejde/", "Arbejde", listOf("VJOURNAL"))

    @Test fun pathOfUrlIsDecodedWithSlash() {
        assertEquals("/anna/noter/", CollectionSwitch.pathOf("https://dav.example/anna/noter"))
        assertEquals("/anna/m\u00f8der/", CollectionSwitch.pathOf("https://dav.example/anna/m%C3%B8der/"))
        assertNull(CollectionSwitch.pathOf("ikke en adresse"))
    }

    @Test fun menuMarksTheCurrentCollection() {
        val m = CollectionSwitch.menu(listOf(arbejdeInfo, noterInfo), "https://dav.example/anna/noter/")
        assertEquals(listOf(arbejdeInfo, noterInfo), m.items)
        assertEquals(noterInfo, m.current)
        assertEquals("Noter", m.title)
    }

    @Test fun currentCollectionMissingFromTheListIsShownFirst() {
        // Fx før første søgning, eller en samling, discover ikke finder (Nextcloud-delt, gammel adresse)
        val m = CollectionSwitch.menu(listOf(arbejdeInfo), "https://dav.example/anna/gamle%20noter/")
        assertEquals(listOf("/anna/gamle noter/", "/anna/arbejde/"), m.items.map { it.path })
        assertEquals("gamle noter", m.title)
        assertEquals(m.items.first(), m.current)
    }

    @Test fun noAddressGivesNoCurrent() {
        val m = CollectionSwitch.menu(listOf(arbejdeInfo), "")
        assertNull(m.current)
        assertNull(m.title)
        assertEquals(listOf(arbejdeInfo), m.items)
    }
}
