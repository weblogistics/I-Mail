package com.coursework.unifiedmail.data.remote

import com.coursework.unifiedmail.data.local.MailSecurity
import com.coursework.unifiedmail.testutil.InMemoryImapServer
import com.coursework.unifiedmail.testutil.InMemoryImapServer.MailPart
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** What a forward relies on: the real ImapClientImpl downloading attachments from an (in-memory) IMAP server. */
class AttachmentDownloadTest {
    private val client = ImapClientImpl()
    private val server = InMemoryImapServer()

    // Bigger than one fetch chunk, so it takes several round trips to put back together.
    private val photo = Random(1).nextBytes(700_000)
    private val pdf = Random(2).nextBytes(5_000)
    private val logo = Random(3).nextBytes(500)

    @After fun tearDown() = server.close()

    private fun config() = ImapConfig("127.0.0.1", server.port, MailSecurity.NONE, "me", "pw")

    private fun addMail() = server.addMultipart(
        "INBOX",
        MailPart("text/html", "<p>Hi</p><img src=\"cid:logo\">".toByteArray()),
        MailPart("image/png", logo, "logo.png", contentId = "<logo>"),
        MailPart("image/jpeg", photo, "beach.jpg", contentId = "<f_1>"),
        MailPart("application/pdf", pdf, "notes.pdf"),
    )

    @Test
    fun `every attachment is downloaded intact, without the logo shown in the body`() = runBlocking {
        val uid = addMail()

        val all = client.fetchAllAttachments(config(), "INBOX", uid).getOrThrow()

        assertEquals(listOf("notes.pdf" to "application/pdf", "beach.jpg" to "image/jpeg"), all.map { it.fileName to it.mimeType })
        assertArrayEquals(pdf, all[0].bytes)
        assertArrayEquals(photo, all[1].bytes)
    }

    @Test
    fun `the attachments listed by a sync are the ones downloaded at the same index`() = runBlocking {
        val uid = addMail()

        val listed = client.fetchFolderMessages(config(), "INBOX", 0, 0, emptySet()).getOrThrow().messages.single().attachments

        assertEquals(listOf("notes.pdf", "beach.jpg"), listed.map { it.fileName })
        listed.forEachIndexed { index, info ->
            assertEquals(info.fileName, client.fetchAttachment(config(), "INBOX", uid, index).getOrThrow().fileName)
        }
    }

    @Test
    fun `a message that's gone is a failure, not an email without attachments`() = runBlocking {
        server.createMailbox("INBOX")

        assertTrue(client.fetchAllAttachments(config(), "INBOX", 99).isFailure)
    }
}
