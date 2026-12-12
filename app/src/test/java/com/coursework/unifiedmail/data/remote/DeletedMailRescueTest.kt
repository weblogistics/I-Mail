package com.coursework.unifiedmail.data.remote

import com.coursework.unifiedmail.data.local.MailSecurity
import com.coursework.unifiedmail.testutil.InMemoryImapServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The real ImapClientImpl against an actual (in-memory) IMAP server — see [InMemoryImapServer]. */
class DeletedMailRescueTest {
    private val client = ImapClientImpl()
    private var server = InMemoryImapServer()
    private val rescue = TrashRescue("Trash", otherTrashFolders = listOf("Deleted Items"), otherFolders = listOf("Projects"))

    @After fun tearDown() = server.close()

    private fun config() = ImapConfig("127.0.0.1", server.port, MailSecurity.NONE, "me", "pw")

    private fun withoutUidPlus() {
        server.close()
        server = InMemoryImapServer(uidPlus = false)
    }

    private fun setUpFolders() = listOf("INBOX", "Trash", "Deleted Items", "Projects").forEach { server.createMailbox(it) }

    private fun moveDeleted() = runBlocking { client.moveDeletedToTrash(config(), "INBOX", rescue) }

    private fun fetch(sinceUid: Long = 0, known: Set<Long> = emptySet()) =
        runBlocking { client.fetchFolderMessages(config(), "INBOX", sinceUid, 0, known) }.getOrThrow()

    @Test
    fun `a marked message moves to Trash, unmarked, and nothing else is touched`() {
        setUpFolders()
        server.add("INBOX", "<keep@x>")
        server.add("INBOX", "<gone@x>", "\\Deleted", "\\Seen")

        assertEquals(1, moveDeleted().getOrThrow())

        assertEquals(listOf("<keep@x>"), server.ids("INBOX"))
        assertEquals(listOf("<gone@x>"), server.ids("Trash"))
        assertEquals(setOf("\\Seen"), server.flags("Trash", "<gone@x>"))
    }

    @Test
    fun `the same works on a server without UIDPLUS`() {
        withoutUidPlus()
        `a marked message moves to Trash, unmarked, and nothing else is touched`()
    }

    @Test
    fun `a copy already in either trash folder isn't duplicated, even once emptied`() {
        setUpFolders()
        server.add("Trash", "<a@x>")
        server.add("Deleted Items", "<b@x>")
        server.add("Trash", "<c@x>", "\\Deleted")
        listOf("<a@x>", "<b@x>", "<c@x>").forEach { server.add("INBOX", it, "\\Deleted") }

        moveDeleted().getOrThrow()

        assertEquals(emptyList<String>(), server.ids("INBOX"))
        assertEquals(listOf("<a@x>", "<c@x>"), server.ids("Trash"))
        assertTrue("\\Deleted" in server.flags("Trash", "<c@x>"))
    }

    @Test
    fun `a message filed in another folder isn't put in Trash, unless that copy is deleted too`() {
        setUpFolders()
        server.add("Projects", "<filed@x>")
        server.add("Projects", "<both@x>", "\\Deleted")
        listOf("<filed@x>", "<both@x>").forEach { server.add("INBOX", it, "\\Deleted") }

        moveDeleted().getOrThrow()

        assertEquals(emptyList<String>(), server.ids("INBOX"))
        assertEquals(listOf("<both@x>"), server.ids("Trash"))
    }

    @Test
    fun `a large backlog is handled, duplicates and messages without an id included`() {
        setUpFolders()
        val ids = (1..60).map { "<$it@x>" }
        ids.forEach { server.add("INBOX", it, "\\Deleted") }
        server.add("INBOX", null, "\\Deleted")
        server.add("INBOX", "<keep@x>")
        ids.take(10).forEach { server.add("Trash", it) }
        ids.drop(10).take(10).forEach { server.add("Projects", it) }

        assertEquals(61, moveDeleted().getOrThrow())

        assertEquals(listOf("<keep@x>"), server.ids("INBOX"))
        assertEquals((ids.take(10) + ids.drop(20) + null).toSet(), server.ids("Trash").toSet())
        assertEquals(51, server.ids("Trash").size)
    }

    @Test
    fun `nothing is removed when the copy to Trash fails, and the mark is put back`() {
        setUpFolders()
        server.add("INBOX", "<gone@x>", "\\Deleted")
        server.rejectCopy = true

        assertTrue(moveDeleted().isFailure)

        assertEquals(listOf("<gone@x>"), server.ids("INBOX"))
        assertTrue("\\Deleted" in server.flags("INBOX", "<gone@x>"))
    }

    @Test
    fun `a missing Trash folder removes nothing`() {
        server.add("INBOX", "<gone@x>", "\\Deleted")
        assertTrue(moveDeleted().isFailure)
        assertEquals(listOf("<gone@x>"), server.ids("INBOX"))
    }

    @Test
    fun `moving one message rescues marked ones instead of purging them`() {
        for (uidPlus in listOf(true, false)) {
            server.close()
            server = InMemoryImapServer(uidPlus)
            setUpFolders()
            val uid = server.add("INBOX", "<mine@x>")
            server.add("INBOX", "<outlook@x>", "\\Deleted")
            server.add("INBOX", "<keep@x>")

            runBlocking { client.moveMessage(config(), "INBOX", uid, "Projects", rescue) }.getOrThrow()

            assertEquals(listOf("<keep@x>"), server.ids("INBOX"))
            assertEquals(listOf("<mine@x>"), server.ids("Projects"))
            assertEquals(listOf("<outlook@x>"), server.ids("Trash"))
            assertEquals(emptySet<String>(), server.flags("Projects", "<mine@x>"))
        }
    }

    @Test
    fun `moving a message still works, and purges nothing else, when the rescue can't`() {
        setUpFolders()
        val uid = server.add("INBOX", "<mine@x>")
        server.add("INBOX", "<outlook@x>", "\\Deleted")
        val broken = TrashRescue("No such folder")

        runBlocking { client.moveMessage(config(), "INBOX", uid, "Projects", broken) }.getOrThrow()

        assertEquals(listOf("<outlook@x>"), server.ids("INBOX"))
        assertEquals(listOf("<mine@x>"), server.ids("Projects"))
    }

    @Test
    fun `a sync leaves out marked messages and reports everyone's current flags`() {
        val read = server.add("INBOX", "<read@x>", "\\Seen", "\\Flagged")
        val gone = server.add("INBOX", "<gone@x>", "\\Deleted")
        val fresh = server.add("INBOX", "<new@x>")

        val first = fetch()
        assertEquals(listOf(read, fresh), first.messages.map { it.uid })
        assertEquals(listOf(read, fresh), first.presentUids)
        assertEquals(listOf(gone), first.deletedUids)
        assertEquals(ImapMessageFlags(isRead = true, isFlagged = true, isAnswered = false), first.serverFlags[read])
        assertEquals(ImapMessageFlags(isRead = false, isFlagged = false, isAnswered = false), first.serverFlags[fresh])

        // A later delta sync: neither the new-mail fetch nor the gap fill may bring it back.
        val delta = fetch(sinceUid = read, known = setOf(read))
        assertEquals(listOf(fresh), delta.messages.map { it.uid })
        assertEquals(emptyList<Long>(), fetch(sinceUid = fresh, known = setOf(read, fresh)).messages.map { it.uid })
        assertFalse(server.commands.any { "EXPUNGE" in it || "STORE" in it })
    }

    @Test
    fun `older mail skips marked messages`() {
        val ok = server.add("INBOX", "<ok@x>")
        server.add("INBOX", "<gone@x>", "\\Deleted")
        val newest = server.add("INBOX", "<new@x>")

        val older = runBlocking { client.fetchOlderMessages(config(), "INBOX", newest, 10) }.getOrThrow()

        assertEquals(listOf(ok), older.map { it.uid })
    }
}
