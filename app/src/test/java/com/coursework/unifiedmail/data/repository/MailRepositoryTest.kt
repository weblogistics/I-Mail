package com.coursework.unifiedmail.data.repository

import com.coursework.unifiedmail.data.files.PickedAttachment
import com.coursework.unifiedmail.data.local.AccountEntity
import com.coursework.unifiedmail.data.local.AttachmentEntity
import com.coursework.unifiedmail.data.local.FolderEntity
import com.coursework.unifiedmail.data.local.MailSecurity
import com.coursework.unifiedmail.data.local.MessageEntity
import com.coursework.unifiedmail.data.local.OutboxStatus
import com.coursework.unifiedmail.data.remote.DownloadedAttachment
import com.coursework.unifiedmail.data.remote.ImapAttachmentInfo
import com.coursework.unifiedmail.data.remote.ImapFetchResult
import com.coursework.unifiedmail.data.remote.ImapFolderInfo
import com.coursework.unifiedmail.data.remote.ImapMessageFlags
import com.coursework.unifiedmail.data.remote.ImapMessageInfo
import com.coursework.unifiedmail.data.remote.TrashRescue
import com.coursework.unifiedmail.testutil.FakeAccountRepository
import com.coursework.unifiedmail.testutil.FakeAppSettingsProvider
import com.coursework.unifiedmail.testutil.FakeAttachmentCache
import com.coursework.unifiedmail.testutil.FakeAttachmentDao
import com.coursework.unifiedmail.testutil.FakeDraftDao
import com.coursework.unifiedmail.testutil.FakeFolderDao
import com.coursework.unifiedmail.testutil.FakeImapClient
import com.coursework.unifiedmail.testutil.FakeMessageDao
import com.coursework.unifiedmail.testutil.FakeOutboxAttachmentDao
import com.coursework.unifiedmail.testutil.FakeOutboxDao
import com.coursework.unifiedmail.testutil.FakeSmtpSender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MailRepositoryTest {

    private lateinit var accountRepository: FakeAccountRepository
    private lateinit var imapClient: FakeImapClient
    private lateinit var smtpSender: FakeSmtpSender
    private lateinit var folderDao: FakeFolderDao
    private lateinit var messageDao: FakeMessageDao
    private lateinit var outboxDao: FakeOutboxDao
    private lateinit var attachmentDao: FakeAttachmentDao
    private lateinit var attachmentCache: FakeAttachmentCache
    private lateinit var outboxAttachmentDao: FakeOutboxAttachmentDao
    private lateinit var draftDao: FakeDraftDao
    private lateinit var settingsProvider: FakeAppSettingsProvider
    private lateinit var repositoryDispatcher: TestDispatcher
    private lateinit var repository: MailRepository

    private val accountId = "acct-1"

    @Before
    fun setUp() {
        accountRepository = FakeAccountRepository()
        imapClient = FakeImapClient()
        smtpSender = FakeSmtpSender()
        folderDao = FakeFolderDao()
        messageDao = FakeMessageDao()
        outboxDao = FakeOutboxDao()
        attachmentDao = FakeAttachmentDao()
        attachmentCache = FakeAttachmentCache()
        outboxAttachmentDao = FakeOutboxAttachmentDao()
        draftDao = FakeDraftDao()
        settingsProvider = FakeAppSettingsProvider()
        // Unconfined: the fakes never suspend for real, so background work launched via
        // repositoryScope.launch (e.g. setMessageRead's server push) runs eagerly/synchronously
        // within the launch call itself, making it deterministic to assert on directly. Kept as
        // its own field (not inlined) so a test can launch its own coroutine (e.g. collecting
        // backgroundSyncErrors) on this exact same dispatcher instance, guaranteeing it's
        // scheduled consistently with repositoryScope's — a different TestDispatcher instance,
        // even another UnconfinedTestDispatcher(), isn't guaranteed to interleave the same way.
        repositoryDispatcher = UnconfinedTestDispatcher()
        repository = MailRepository(
            accountRepository, imapClient, smtpSender, folderDao, messageDao, outboxDao, attachmentDao, attachmentCache, outboxAttachmentDao, draftDao,
            CoroutineScope(repositoryDispatcher), settingsProvider,
        )

        accountRepository.accounts[accountId] = AccountEntity(
            id = accountId,
            displayName = "Test Account",
            emailAddress = "me@example.com",
            username = "me",
            imapHost = "imap.example.com",
            imapPort = 993,
            imapSecurity = MailSecurity.SSL_TLS,
            smtpHost = "smtp.example.com",
            smtpPort = 587,
            smtpSecurity = MailSecurity.STARTTLS,
            createdAtEpochMillis = 0L,
        )
        accountRepository.passwords[accountId] = "hunter2"
    }

    private fun fakeMessage(uid: Long, subject: String = "Hello") = ImapMessageInfo(
        uid = uid,
        messageIdHeader = "<$uid@x>",
        inReplyToHeader = null,
        referencesHeader = null,
        subject = subject,
        fromAddress = "sender@example.com",
        fromPersonal = "Sender",
        toAddresses = "me@example.com",
        ccAddresses = null,
        sentDateEpochMillis = uid,
        receivedDateEpochMillis = uid,
        isRead = false,
        isFlagged = false,
        hasAttachments = false,
        bodyPreview = "preview",
        bodyText = "body",
        bodyHtml = null,
    )

    private fun fakeMessageEntity(uid: Long, folderKey: String = MailRepository.INBOX_FOLDER_KEY) = MessageEntity(
        id = "$accountId|$folderKey|$uid",
        accountId = accountId,
        folderName = folderKey,
        uid = uid,
        messageIdHeader = "<$uid@x>",
        conversationId = "mid:<$uid@x>",
        subject = "Hello",
        fromAddress = "sender@example.com",
        fromPersonal = "Sender",
        toAddresses = "me@example.com",
        ccAddresses = null,
        sentDateEpochMillis = uid,
        receivedDateEpochMillis = uid,
        isRead = false,
        isFlagged = false,
        hasAttachments = false,
        bodyPreview = "preview",
        bodyText = "body",
        bodyHtml = null,
    )

    @Test
    fun `getRowMessages expands a thread row to every message in that conversation and folder`() = runTest {
        val thread = "mid:<1@x>"
        messageDao.messages.add(fakeMessageEntity(1).copy(conversationId = thread))
        messageDao.messages.add(fakeMessageEntity(2).copy(conversationId = thread))
        messageDao.messages.add(fakeMessageEntity(3)) // different conversation
        messageDao.messages.add(fakeMessageEntity(4, folderKey = "Sent").copy(conversationId = thread)) // other folder
        val row = repository.observeFolder(accountId, MailRepository.INBOX_FOLDER_KEY, threaded = true).first()
            .first { it.latestMessage.conversationId == thread }

        assertEquals(listOf(1L, 2L), repository.getRowMessages(row).map { it.uid })
        assertEquals(2, row.unreadCount)
    }

    @Test
    fun `getRowMessages returns just the row's message when it isn't a thread`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        val row = repository.observeFolder(accountId, MailRepository.INBOX_FOLDER_KEY, threaded = true).first().single()

        assertEquals(listOf(1L), repository.getRowMessages(row).map { it.uid })
    }

    @Test
    fun `syncAccount success caches messages and advances the sync watermark`() = runTest {
        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(fakeMessage(1), fakeMessage(2)), newLastSyncedUid = 2))

        val outcome = repository.syncAccount(accountId)

        assertEquals(SyncOutcome.Success(2), outcome)
        assertEquals(2, messageDao.messages.size)
        assertEquals(2L, folderDao.folders["$accountId|INBOX"]?.lastSyncedUid)
    }

    @Test
    fun `syncAccount fails cleanly when the account does not exist`() = runTest {
        val outcome = repository.syncAccount("missing-account")
        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `syncAccount fails cleanly when the password is missing`() = runTest {
        accountRepository.passwords.remove(accountId)
        val outcome = repository.syncAccount(accountId)
        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `syncAccount surfaces a folder listing failure`() = runTest {
        imapClient.foldersResult = Result.failure(RuntimeException("boom"))
        val outcome = repository.syncAccount(accountId)
        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `syncAccount fails when the server has no INBOX folder`() = runTest {
        imapClient.foldersResult = Result.success(listOf(ImapFolderInfo("Archive", "Archive")))
        val outcome = repository.syncAccount(accountId)
        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `second sync requests only messages after the previously recorded uid`() = runTest {
        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(fakeMessage(1)), newLastSyncedUid = 1))
        repository.syncAccount(accountId)
        assertEquals(0L, imapClient.lastSinceUidRequested) // first sync: nothing recorded yet

        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(fakeMessage(2)), newLastSyncedUid = 2))
        repository.syncAccount(accountId)
        assertEquals(1L, imapClient.lastSinceUidRequested) // second sync: picks up from where it left off
    }

    @Test
    fun `a delta sync passes every already-cached uid so the server can report ones added out of order`() = runTest {
        // Real-world report: a message added to the mailbox out of normal delivery order (a
        // migration, a filesystem-level copy onto the server) can get a UID that isn't actually
        // higher than what's already synced — invisible to a plain "UID > sinceUid" request
        // forever. ImapClientImpl.fetchFolderMessages needs the locally-known UIDs to notice a
        // server-side UID that's neither one of those nor one it's about to fetch via the delta
        // range; this just confirms the repository actually gathers and passes them.
        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(fakeMessage(1)), newLastSyncedUid = 1))
        repository.syncAccount(accountId)
        assertEquals(emptySet<Long>(), imapClient.lastKnownUidsRequested) // first sync: nothing to know yet

        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(fakeMessage(2)), newLastSyncedUid = 2))
        repository.syncAccount(accountId)
        assertEquals(setOf(1L), imapClient.lastKnownUidsRequested) // second sync: already has uid 1 cached
    }

    @Test
    fun `a sync's newMessages excludes any out-of-order-uid backfill, so a dismissed notification is never re-shown`() = runTest {
        // Real-world report: SyncWorker/MailIdleService used to notify about every message a sync
        // returned, including one the out-of-order-UID gap-fill backfilled (see
        // ImapClientImpl.fetchFolderMessages's gapInfos) — an older message the user may have
        // already seen and dismissed a notification for on another client days ago. That message
        // reappearing in SyncOutcome.Success.newMessages would re-show a notification the user
        // already dismissed; ImapFetchResult.newlyArrivedUids is what keeps the two apart.
        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(fakeMessage(1)), newLastSyncedUid = 1))
        repository.syncAccount(accountId)

        imapClient.messagesResult = Result.success(
            ImapFetchResult(
                messages = listOf(fakeMessage(2), fakeMessage(3)),
                newLastSyncedUid = 3,
                // Only uid 3 actually just arrived; uid 2 stands in for a backfilled gap message.
                newlyArrivedUids = setOf(3L),
            ),
        )
        val outcome = repository.syncAccount(accountId)

        assertTrue(outcome is SyncOutcome.Success)
        assertEquals(listOf(3L), (outcome as SyncOutcome.Success).newMessages.map { it.uid })
    }

    @Test
    fun `searchServerUnified upserts matches without touching the sync watermark`() = runTest {
        folderDao.folders["$accountId|INBOX"] = FolderEntity(
            id = "$accountId|INBOX",
            accountId = accountId,
            fullName = "INBOX",
            displayName = "INBOX",
            lastSyncedUid = 5L,
        )
        imapClient.searchResult = Result.success(listOf(fakeMessage(99, subject = "Found it")))

        val outcome = repository.searchServerUnified("found")

        assertEquals(SyncOutcome.Success(1), outcome)
        assertEquals("Found it", messageDao.messages.single { it.uid == 99L }.subject)
        assertEquals("INBOX" to "found", imapClient.lastSearchRequested)
        assertEquals(5L, folderDao.folders["$accountId|INBOX"]?.lastSyncedUid) // unchanged — not a real sync
    }

    @Test
    fun `searchServerUnified surfaces a search failure`() = runTest {
        folderDao.folders["$accountId|INBOX"] = FolderEntity(
            id = "$accountId|INBOX",
            accountId = accountId,
            fullName = "INBOX",
            displayName = "INBOX",
        )
        imapClient.searchResult = Result.failure(RuntimeException("boom"))

        val outcome = repository.searchServerUnified("found")

        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `syncFolder persists attachment metadata for messages that have any`() = runTest {
        val messageWithAttachment = fakeMessage(1).copy(
            attachments = listOf(
                ImapAttachmentInfo("photo.jpg", "image/jpeg", 1234L),
                ImapAttachmentInfo("notes.pdf", "application/pdf", 5678L),
            ),
        )
        imapClient.messagesResult = Result.success(ImapFetchResult(listOf(messageWithAttachment), newLastSyncedUid = 1))

        repository.syncAccount(accountId)

        val stored = repository.getAttachments(accountId, MailRepository.INBOX_FOLDER_KEY, 1)
        assertEquals(2, stored.size)
        assertEquals("photo.jpg", stored[0].fileName)
        assertEquals(0, stored[0].indexInMessage)
        assertEquals("notes.pdf", stored[1].fileName)
        assertEquals(1, stored[1].indexInMessage)
    }

    @Test
    fun `downloadAttachment delegates to ImapClient with the right folder and uid`() = runTest {
        folderDao.folders["$accountId|INBOX"] = FolderEntity(
            id = "$accountId|INBOX",
            accountId = accountId,
            fullName = "INBOX",
            displayName = "INBOX",
        )
        imapClient.fetchAttachmentResult = Result.success(DownloadedAttachment("photo.jpg", "image/jpeg", byteArrayOf(1, 2, 3)))

        val result = repository.downloadAttachment(accountId, MailRepository.INBOX_FOLDER_KEY, uid = 1, attachmentIndex = 0)

        assertTrue(result.isSuccess)
        assertEquals("photo.jpg", result.getOrNull()?.fileName)
        assertEquals(1L to 0, imapClient.lastFetchAttachmentRequested)
    }

    @Test
    fun `setMessageRead updates the local row and pushes the Seen flag to the server`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        folderDao.folders["$accountId|INBOX"] = FolderEntity(
            id = "$accountId|INBOX",
            accountId = accountId,
            fullName = "INBOX",
            displayName = "INBOX",
        )

        repository.setMessageRead(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isRead = true)

        assertTrue(messageDao.messages.first { it.uid == 1L }.isRead)
        assertEquals(Triple("INBOX", 1L, true), imapClient.lastSeenFlagRequested)
    }

    @Test
    fun `a newer setMessageRead intent wins on the server even if the older push's network call is still in flight`() = runTest {
        // Reproduces the reported bug: opening a message marks it read (push A, isRead=true);
        // swiping that same still-visible row to mark it unread moments later used to fire an
        // independent, unordered push B (isRead=false) racing it — whichever happened to land on
        // the server last won, regardless of which reflected the user's actual latest intent.
        messageDao.messages.add(fakeMessageEntity(1))
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")
        val pushAStarted = CompletableDeferred<Unit>()
        val releasePushA = CompletableDeferred<Unit>()
        imapClient.setSeenFlagHook = {
            if (!pushAStarted.isCompleted) {
                pushAStarted.complete(Unit)
                releasePushA.await()
            }
        }

        // Push A starts and immediately blocks inside the hook above, mid-network-call.
        repository.setMessageRead(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isRead = true)
        pushAStarted.await()
        // Push B's background launch is serialized behind A's still-held per-message mutex —
        // it queues rather than racing A's in-flight call.
        repository.setMessageRead(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isRead = false)

        // Let A's "slow" network call finally complete — it now finds itself superseded and
        // skips re-asserting isRead=true, then B runs and pushes the real latest intent.
        releasePushA.complete(Unit)

        assertFalse(messageDao.messages.first { it.uid == 1L }.isRead)
        assertEquals(Triple("INBOX", 1L, false), imapClient.lastSeenFlagRequested)
    }

    @Test
    fun `setMessageRead surfaces a server push failure via backgroundSyncErrors instead of staying silent`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")
        imapClient.setSeenFlagResult = Result.failure(IOException("offline"))
        var captured: String? = null
        // Launched on repositoryDispatcher itself (see its field doc) so this collector is
        // actively subscribed before setMessageRead's own background push emits — a race against
        // a hot, non-replaying SharedFlow otherwise, since a late subscriber misses it entirely.
        val job = launch(repositoryDispatcher) { repository.backgroundSyncErrors.collect { captured = it } }

        repository.setMessageRead(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isRead = true)

        // The local change still applies even though the server push failed — see the method's
        // own comment: the two are allowed to drift, just not silently.
        assertTrue(messageDao.messages.first { it.uid == 1L }.isRead)
        assertTrue(captured.orEmpty().contains("read status"))
        job.cancel()
    }

    @Test
    fun `setMessageFlagged updates the local row and pushes the Flagged flag to the server`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        folderDao.folders["$accountId|INBOX"] = FolderEntity(
            id = "$accountId|INBOX",
            accountId = accountId,
            fullName = "INBOX",
            displayName = "INBOX",
        )

        repository.setMessageFlagged(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isFlagged = true)

        assertTrue(messageDao.messages.first { it.uid == 1L }.isFlagged)
        assertEquals(Triple("INBOX", 1L, true), imapClient.lastFlaggedFlagRequested)
    }

    @Test
    fun `syncFolder prunes local messages no longer present on the server`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        messageDao.messages.add(fakeMessageEntity(2))
        attachmentDao.attachments.add(
            AttachmentEntity(id = "$accountId|INBOX|1|0", messageId = "$accountId|INBOX|1", indexInMessage = 0, fileName = "photo.jpg", mimeType = null, sizeBytes = null),
        )
        imapClient.messagesResult = Result.success(
            ImapFetchResult(messages = emptyList(), newLastSyncedUid = 2, presentUids = listOf(2L)),
        )

        repository.syncAccount(accountId)

        assertEquals(listOf(2L), messageDao.messages.map { it.uid })
        // Message 1 was deleted/moved elsewhere (another client) — its attachment row and cached
        // file shouldn't outlive it, same as any other deletion path.
        assertTrue(attachmentDao.attachments.isEmpty())
        assertEquals(listOf("$accountId|INBOX|1|0"), attachmentCache.deletedAttachmentIds)
    }

    @Test
    fun `queued message is sent and marked SENT on success`() = runTest {
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("dest@example.com"), subject = "Hi", body = "Body"),
        )

        val allSucceeded = repository.flushOutbox()

        assertTrue(allSucceeded)
        assertEquals(OutboxStatus.SENT, outboxDao.items[id]?.status)
    }

    @Test
    fun `bodyHtml flows through from ComposeDraft to the outgoing message`() = runTest {
        repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("dest@example.com"), subject = "Hi", body = "Plain", bodyHtml = "<b>Plain</b>"),
        )

        repository.flushOutbox()

        assertEquals("<b>Plain</b>", smtpSender.sentMessages.single().bodyHtml)
    }

    @Test
    fun `queued message is marked FAILED with a reason when sending fails`() = runTest {
        smtpSender.result = Result.failure(RuntimeException("connection refused"))
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("dest@example.com"), subject = "Hi", body = "Body"),
        )

        val allSucceeded = repository.flushOutbox()

        assertFalse(allSucceeded)
        assertEquals(OutboxStatus.FAILED, outboxDao.items[id]?.status)
        assertEquals("connection refused", outboxDao.items[id]?.errorMessage)
    }

    @Test
    fun `a failed send does not block other queued messages from being attempted`() = runTest {
        val failingId = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        val succeedingId = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("b@example.com"), subject = "B", body = "Body"),
        )
        smtpSender.enqueueResult(Result.failure(RuntimeException("temporary failure")))
        smtpSender.enqueueResult(Result.success(Unit))

        val allSucceeded = repository.flushOutbox()

        assertFalse(allSucceeded)
        assertEquals(OutboxStatus.FAILED, outboxDao.items[failingId]?.status)
        assertEquals(OutboxStatus.SENT, outboxDao.items[succeedingId]?.status)
    }

    @Test
    fun `observeFailedOutbox only exposes FAILED items, not PENDING or SENT`() = runTest {
        smtpSender.result = Result.failure(RuntimeException("rejected"))
        val failedId = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        repository.flushOutbox()
        // Queued after the only flushOutbox() call above, so it's never actually attempted —
        // flushOutbox() would otherwise send every unsent item in one pass, including this one.
        repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("b@example.com"), subject = "Still pending", body = "Body"),
        )

        val failed = repository.observeFailedOutbox().first()

        assertEquals(listOf(failedId), failed.map { it.id })
    }

    @Test
    fun `retryOutboxItem resends and clears the error once it succeeds`() = runTest {
        smtpSender.result = Result.failure(RuntimeException("temporary failure"))
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        repository.flushOutbox()
        assertEquals(OutboxStatus.FAILED, outboxDao.items[id]?.status)

        smtpSender.result = Result.success(Unit)
        val outcome = repository.retryOutboxItem(id)

        assertTrue(outcome is SendOutcome.Success)
        assertEquals(OutboxStatus.SENT, outboxDao.items[id]?.status)
        assertEquals(null, outboxDao.items[id]?.errorMessage)
    }

    @Test
    fun `retryOutboxItem records the new failure reason when it fails again`() = runTest {
        smtpSender.result = Result.failure(RuntimeException("first failure"))
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        repository.flushOutbox()

        smtpSender.result = Result.failure(RuntimeException("second failure"))
        val outcome = repository.retryOutboxItem(id)

        assertTrue(outcome is SendOutcome.Failure)
        assertEquals("second failure", (outcome as SendOutcome.Failure).reason)
        assertEquals("second failure", outboxDao.items[id]?.errorMessage)
    }

    @Test
    fun `discardOutboxItem removes the row, its attachment rows, and the attachment file itself`() = runTest {
        smtpSender.result = Result.failure(RuntimeException("rejected"))
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        // A real file — sendOutboxItem reads actual bytes off disk for each attachment, so a
        // nonexistent path would fail with an unrelated FileNotFoundException instead of the
        // scripted SMTP rejection this test is actually about.
        val attachmentFile = java.io.File.createTempFile("photo", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        repository.attachFilesToOutbox(
            id,
            listOf(PickedAttachment(fileName = "photo.jpg", mimeType = "image/jpeg", sizeBytes = 3, localFilePath = attachmentFile.absolutePath)),
        )
        repository.flushOutbox()

        repository.discardOutboxItem(id)

        assertEquals(null, outboxDao.items[id])
        assertTrue(outboxAttachmentDao.getForOutbox(id).isEmpty())
        assertFalse(attachmentFile.exists())
    }

    @Test
    fun `flushOutbox fails gracefully instead of crashing when an attachment file is missing`() = runTest {
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        // Simulates discardOutboxItem (or any other I/O hiccup) having removed the file out from
        // under a send attempt — reading it used to be an uncaught FileNotFoundException escaping
        // flushOutbox entirely, rather than a graceful SendOutcome.Failure like every other
        // failure in this function.
        repository.attachFilesToOutbox(
            id,
            listOf(PickedAttachment(fileName = "gone.jpg", mimeType = "image/jpeg", sizeBytes = 3, localFilePath = "/does/not/exist/gone.jpg")),
        )

        val allSucceeded = repository.flushOutbox()

        assertFalse(allSucceeded)
        assertEquals(OutboxStatus.FAILED, outboxDao.items[id]?.status)
        assertTrue(outboxDao.items[id]?.errorMessage?.isNotBlank() == true)
    }

    @Test
    fun `retrying an already-discarded outbox item fails cleanly instead of resurrecting it`() = runTest {
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        repository.discardOutboxItem(id)

        val outcome = repository.retryOutboxItem(id)

        assertTrue(outcome is SendOutcome.Failure)
        assertEquals(null, outboxDao.items[id])
    }

    @Test
    fun `emptyTrash expunges the resolved Trash folder on the server and clears the local cache`() = runTest {
        accountRepository.accounts[accountId] = accountRepository.accounts.getValue(accountId).copy(trashFolderFullName = "Trash")
        imapClient.foldersResult = Result.success(listOf(ImapFolderInfo("INBOX", "INBOX"), ImapFolderInfo("Trash", "Trash")))
        folderDao.folders["$accountId|Trash"] = FolderEntity(id = "$accountId|Trash", accountId = accountId, fullName = "Trash", displayName = "Trash")
        messageDao.messages.add(fakeMessageEntity(1, folderKey = "Trash"))
        attachmentDao.attachments.add(
            AttachmentEntity(id = "$accountId|Trash|1|0", messageId = "$accountId|Trash|1", indexInMessage = 0, fileName = "photo.jpg", mimeType = null, sizeBytes = null),
        )

        val outcome = repository.emptyTrash(accountId)

        assertEquals(SyncOutcome.Success(0), outcome)
        assertEquals("Trash", imapClient.lastEmptyFolderRequested)
        assertTrue(messageDao.messages.none { it.folderName == "Trash" })
        // A permanently deleted message's attachment row and cached file shouldn't outlive it —
        // emptyTrash previously only pruned the message row, leaving both orphaned.
        assertTrue(attachmentDao.attachments.isEmpty())
        assertEquals(listOf("$accountId|Trash|1|0"), attachmentCache.deletedAttachmentIds)
    }

    @Test
    fun `emptyTrash fails cleanly when no Trash folder is configured or found`() = runTest {
        val outcome = repository.emptyTrash(accountId)
        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `markAnswered updates the local row and pushes the Answered flag to the server`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")

        repository.markAnswered(accountId, MailRepository.INBOX_FOLDER_KEY, 1)

        assertTrue(messageDao.messages.first { it.uid == 1L }.isAnswered)
        assertEquals("INBOX" to 1L, imapClient.lastAnsweredFlagRequested)
    }

    @Test
    fun `searchServerFolder upserts matches for the given account and folder`() = runTest {
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")
        imapClient.searchResult = Result.success(listOf(fakeMessage(7, subject = "Quarterly report")))

        val outcome = repository.searchServerFolder(accountId, MailRepository.INBOX_FOLDER_KEY, "quarterly")

        assertEquals(SyncOutcome.Success(1), outcome)
        assertEquals("Quarterly report", messageDao.messages.single { it.uid == 7L }.subject)
    }

    @Test
    fun `findSpamFolderKey prefers the configured folder over the name heuristic`() = runTest {
        accountRepository.accounts[accountId] = accountRepository.accounts.getValue(accountId).copy(spamFolderFullName = "Bulk Mail")
        folderDao.folders["$accountId|Junk"] = FolderEntity(id = "$accountId|Junk", accountId = accountId, fullName = "Junk", displayName = "Junk")

        assertEquals("Bulk Mail", repository.findSpamFolderKey(accountId))
    }

    @Test
    fun `findSpamFolderKey falls back to a name heuristic when nothing is configured`() = runTest {
        folderDao.folders["$accountId|Junk"] = FolderEntity(id = "$accountId|Junk", accountId = accountId, fullName = "Junk", displayName = "Junk")
        assertEquals("Junk", repository.findSpamFolderKey(accountId))
    }

    @Test
    fun `findSentFolderKey prefers the configured folder over the name heuristic`() = runTest {
        accountRepository.accounts[accountId] = accountRepository.accounts.getValue(accountId).copy(sentFolderFullName = "Sent Items")
        folderDao.folders["$accountId|Sent"] = FolderEntity(id = "$accountId|Sent", accountId = accountId, fullName = "Sent", displayName = "Sent")

        assertEquals("Sent Items", repository.findSentFolderKey(accountId))
    }

    @Test
    fun `findSentFolderKey falls back to a name heuristic when nothing is configured`() = runTest {
        folderDao.folders["$accountId|Sent"] = FolderEntity(id = "$accountId|Sent", accountId = accountId, fullName = "Sent", displayName = "Sent")
        assertEquals("Sent", repository.findSentFolderKey(accountId))
    }

    @Test
    fun `a draft keeps its attachments, and what it still has to fetch, until it's discarded`() = runTest {
        val file = java.io.File.createTempFile("photo", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val photo = PickedAttachment("photo.jpg", "image/jpeg", 3, file.absolutePath)
        val source = AttachmentSource("Work|2026/Jobs", uid = 7)
        val content = DraftContent(
            accountId = accountId, to = "", cc = "", bcc = "", subject = "Fwd: Hi", bodyHtml = "",
            attachments = listOf(photo), pendingAttachments = source,
        )

        // Saved repeatedly while typing — the attachment list is replaced each time, not added to.
        repeat(2) { repository.saveDraft("draft-1", content) }

        assertEquals(listOf(photo), repository.getDraftAttachments("draft-1"))
        assertEquals(source, AttachmentSource.decode(repository.getDraft("draft-1")!!.pendingAttachments!!))
        assertEquals(source.copy(index = 2), AttachmentSource.decode(source.copy(index = 2).encode()))

        repository.discardDraft("draft-1")
        assertEquals(null, repository.getDraft("draft-1"))
        assertFalse(file.exists())
    }

    @Test
    fun `sending a draft keeps its attachments for the outbox, minus any removed before sending`() = runTest {
        val files = List(2) { java.io.File.createTempFile("photo$it", ".jpg").apply { writeBytes(byteArrayOf(it.toByte())) } }
        val picked = files.map { PickedAttachment(it.name, "image/jpeg", 1, it.absolutePath) }
        repository.saveDraft("draft-1", DraftContent(accountId, "a@example.com", "", "", "Hi", "", attachments = picked))
        files[0].delete()

        repository.attachFilesToOutbox("draft-1", picked.drop(1))
        repository.queueMessageForSending(accountId, ComposeDraft(to = listOf("a@example.com"), subject = "Hi", body = ""), id = "draft-1")
        repository.deleteDraft("draft-1")

        assertTrue(repository.flushOutbox())
        assertEquals(listOf(files[1].name), smtpSender.sentMessages.single().attachments.map { it.fileName })
    }

    @Test
    fun `saveDraft then getDraft round-trips its content, and deleteDraft removes it`() = runTest {
        val content = DraftContent(accountId = accountId, to = "a@example.com", cc = "", bcc = "", subject = "Hi", bodyHtml = "<b>Hello</b>")

        repository.saveDraft("draft-1", content)
        val loaded = repository.getDraft("draft-1")

        assertEquals("a@example.com", loaded?.to)
        assertEquals("<b>Hello</b>", loaded?.bodyHtml)

        repository.deleteDraft("draft-1")
        assertEquals(null, repository.getDraft("draft-1"))
    }

    @Test
    fun `loadOlderMessages pages backward from the lowest cached uid without touching the sync watermark`() = runTest {
        folderDao.folders["$accountId|INBOX"] =
            FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX", lastSyncedUid = 50L)
        messageDao.messages.add(fakeMessageEntity(10))
        imapClient.olderMessagesResult = Result.success(listOf(fakeMessage(5), fakeMessage(6)))

        val outcome = repository.loadOlderMessages(accountId, MailRepository.INBOX_FOLDER_KEY)

        assertEquals(SyncOutcome.Success(2), outcome)
        assertEquals(10L to 50, imapClient.lastFetchOlderRequested)
        assertEquals(3, messageDao.messages.size)
        assertEquals(50L, folderDao.folders["$accountId|INBOX"]?.lastSyncedUid)
    }

    @Test
    fun `loadOlderMessages fails cleanly when the folder has never been synced`() = runTest {
        val outcome = repository.loadOlderMessages(accountId, MailRepository.INBOX_FOLDER_KEY)
        assertTrue(outcome is SyncOutcome.Failure)
    }

    @Test
    fun `undoMove finds the message in its new folder by Message-ID and moves it back`() = runTest {
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")
        folderDao.folders["$accountId|Trash"] = FolderEntity(id = "$accountId|Trash", accountId = accountId, fullName = "Trash", displayName = "Trash")
        imapClient.findMessageByMessageIdResult = Result.success(fakeMessage(99))

        val outcome = repository.undoMove(accountId, originalFolderKey = MailRepository.INBOX_FOLDER_KEY, currentFolderKey = "Trash", messageIdHeader = "<99@x>")

        assertEquals(UndoMoveOutcome.Success, outcome)
        assertEquals("Trash" to "<99@x>", imapClient.lastFindMessageByMessageIdRequested)
        assertEquals(Triple("Trash", 99L, "INBOX"), imapClient.lastMoveRequested)
    }

    @Test
    fun `undoMove fails cleanly when the message has no Message-ID`() = runTest {
        val outcome = repository.undoMove(accountId, MailRepository.INBOX_FOLDER_KEY, "Trash", messageIdHeader = null)
        assertTrue(outcome is UndoMoveOutcome.Failure)
    }

    @Test
    fun `undoMove fails cleanly when the message is genuinely not found (e-g- moved again)`() = runTest {
        folderDao.folders["$accountId|Trash"] = FolderEntity(id = "$accountId|Trash", accountId = accountId, fullName = "Trash", displayName = "Trash")
        imapClient.findMessageByMessageIdResult = Result.success(null)

        val outcome = repository.undoMove(accountId, MailRepository.INBOX_FOLDER_KEY, "Trash", messageIdHeader = "<99@x>")

        assertTrue(outcome is UndoMoveOutcome.Failure)
    }

    @Test
    fun `markAllReadInFolder marks every unread message in that folder read`() = runTest {
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")
        messageDao.messages.add(fakeMessageEntity(1))
        messageDao.messages.add(fakeMessageEntity(2))

        repository.markAllReadInFolder(accountId, MailRepository.INBOX_FOLDER_KEY)

        assertTrue(messageDao.messages.all { it.isRead })
    }

    @Test
    fun `resetSyncProgress zeroes every cached folder's watermark for the account`() = runTest {
        folderDao.folders["$accountId|INBOX"] =
            FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX", lastSyncedUid = 42L)
        folderDao.folders["$accountId|Archive"] =
            FolderEntity(id = "$accountId|Archive", accountId = accountId, fullName = "Archive", displayName = "Archive", lastSyncedUid = 7L)

        repository.resetSyncProgress(accountId)

        assertEquals(0L, folderDao.folders["$accountId|INBOX"]?.lastSyncedUid)
        assertEquals(0L, folderDao.folders["$accountId|Archive"]?.lastSyncedUid)
    }

    @Test
    fun `removeMessageLocally also deletes its attachment row and cached file`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        attachmentDao.attachments.add(
            AttachmentEntity(id = "$accountId|INBOX|1|0", messageId = "$accountId|INBOX|1", indexInMessage = 0, fileName = "photo.jpg", mimeType = null, sizeBytes = null),
        )

        repository.removeMessageLocally(accountId, MailRepository.INBOX_FOLDER_KEY, uid = 1)

        assertTrue(messageDao.messages.isEmpty())
        assertTrue(attachmentDao.attachments.isEmpty())
        assertEquals(listOf("$accountId|INBOX|1|0"), attachmentCache.deletedAttachmentIds)
    }

    @Test
    fun `deleteAccountAndCache removes the account's cached messages, folders and attachments`() = runTest {
        messageDao.messages.add(fakeMessageEntity(1))
        folderDao.folders["$accountId|INBOX"] = FolderEntity(id = "$accountId|INBOX", accountId = accountId, fullName = "INBOX", displayName = "INBOX")
        attachmentDao.attachments.add(
            AttachmentEntity(id = "$accountId|INBOX|1|0", messageId = "$accountId|INBOX|1", indexInMessage = 0, fileName = "photo.jpg", mimeType = null, sizeBytes = null),
        )

        repository.deleteAccountAndCache(accountRepository.accounts.getValue(accountId))

        assertTrue(messageDao.messages.isEmpty())
        assertTrue(folderDao.folders.isEmpty())
        assertTrue(attachmentDao.attachments.isEmpty())
        assertTrue(accountRepository.accounts.isEmpty())
        assertEquals(listOf(accountId), attachmentCache.deletedAccountIds)
    }

    @Test
    fun `an attached file is sent and its local copy cleaned up on success`() = runTest {
        val id = repository.queueMessageForSending(accountId, ComposeDraft(to = listOf("dest@example.com"), subject = "Hi", body = "Body"))
        val tempFile = java.io.File.createTempFile("attach", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        repository.attachFilesToOutbox(id, listOf(PickedAttachment("photo.jpg", "image/jpeg", tempFile.length(), tempFile.absolutePath)))

        val allSucceeded = repository.flushOutbox()

        assertTrue(allSucceeded)
        assertEquals("photo.jpg", smtpSender.sentMessages.single().attachments.single().fileName)
        assertTrue(outboxAttachmentDao.attachments.isEmpty())
        assertFalse(tempFile.exists())
    }

    @Test
    fun `a failed outbox item is retried on the next flush`() = runTest {
        val id = repository.queueMessageForSending(
            accountId,
            ComposeDraft(to = listOf("a@example.com"), subject = "A", body = "Body"),
        )
        smtpSender.enqueueResult(Result.failure(RuntimeException("temporary failure")))
        repository.flushOutbox()
        assertEquals(OutboxStatus.FAILED, outboxDao.items[id]?.status)

        smtpSender.enqueueResult(Result.success(Unit))
        val allSucceeded = repository.flushOutbox()

        assertTrue(allSucceeded)
        assertEquals(OutboxStatus.SENT, outboxDao.items[id]?.status)
    }

    // --- Saving a copy of sent mail to the Sent folder ---

    private fun seedFolder(fullName: String) {
        folderDao.folders["$accountId|$fullName"] = FolderEntity(
            id = "$accountId|$fullName",
            accountId = accountId,
            fullName = fullName,
            displayName = fullName.substringAfterLast('/'),
        )
    }

    private suspend fun queueOne(subject: String = "Hi") = repository.queueMessageForSending(
        accountId,
        ComposeDraft(to = listOf("dest@example.com"), subject = subject, body = "Body"),
    )

    @Test
    fun `a sent message is appended to the auto-detected Sent folder`() = runTest {
        seedFolder("INBOX")
        seedFolder("Sent Items")
        val id = queueOne()

        val warnings = mutableListOf<String>()
        val allSucceeded = repository.flushOutbox { _, warning -> warnings += warning }

        assertTrue(allSucceeded)
        assertEquals(OutboxStatus.SENT, outboxDao.items[id]?.status)
        val (folder, bytes) = imapClient.appendedMessages.single()
        assertEquals("Sent Items", folder)
        assertEquals("raw-sent-message", String(bytes))
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `the account's explicit Sent folder wins over auto-detect`() = runTest {
        seedFolder("Sent")
        seedFolder("Archive/Outgoing")
        accountRepository.accounts[accountId] = accountRepository.accounts[accountId]!!.copy(sentFolderFullName = "Archive/Outgoing")
        queueOne()

        repository.flushOutbox()

        assertEquals("Archive/Outgoing", imapClient.appendedMessages.single().first)
    }

    @Test
    fun `no copy is appended for a provider that files sent mail itself`() = runTest {
        seedFolder("[Gmail]/Sent Mail")
        accountRepository.accounts[accountId] = accountRepository.accounts[accountId]!!.copy(smtpHost = "smtp.gmail.com")
        queueOne()

        repository.flushOutbox()

        assertEquals(0, imapClient.appendedMessages.size)
    }

    @Test
    fun `an explicit per-account choice overrides the provider default either way`() = runTest {
        seedFolder("Sent")
        accountRepository.accounts[accountId] = accountRepository.accounts[accountId]!!.copy(saveSentCopy = false)
        queueOne("A")
        repository.flushOutbox()
        assertEquals(0, imapClient.appendedMessages.size)

        accountRepository.accounts[accountId] = accountRepository.accounts[accountId]!!.copy(smtpHost = "smtp.office365.com", saveSentCopy = true)
        queueOne("B")
        repository.flushOutbox()
        assertEquals(1, imapClient.appendedMessages.size)
    }

    @Test
    fun `a failed append still counts as sent, and reports a warning`() = runTest {
        seedFolder("Sent")
        imapClient.appendResult = Result.failure(IOException("connection reset"))
        val id = queueOne("Quarterly report")

        val warnings = mutableListOf<Pair<String, String>>()
        val allSucceeded = repository.flushOutbox { item, warning -> warnings += item.subject to warning }

        assertTrue(allSucceeded)
        assertEquals(OutboxStatus.SENT, outboxDao.items[id]?.status)
        assertEquals("Quarterly report", warnings.single().first)
        assertTrue(warnings.single().second.startsWith("Sent, but couldn't save a copy to the Sent folder"))
        assertEquals(0, repository.observeFailedOutbox().first().size)
    }

    @Test
    fun `no Sent folder at all is a warning, not a failure`() = runTest {
        seedFolder("INBOX")
        val id = queueOne()

        val outcome = repository.retryOutboxItem(id)

        assertTrue(outcome is SendOutcome.Success)
        assertTrue((outcome as SendOutcome.Success).sentCopyWarning!!.contains("no Sent folder was found"))
        assertEquals(0, imapClient.appendedMessages.size)
    }

    @Test
    fun `a failed send never appends anything to Sent`() = runTest {
        seedFolder("Sent")
        smtpSender.result = Result.failure(RuntimeException("rejected"))
        queueOne()

        repository.flushOutbox()

        assertEquals(0, imapClient.appendedMessages.size)
    }

    private fun addFolders(vararg names: String) {
        imapClient.foldersResult = Result.success(names.map { ImapFolderInfo(it, it) })
        for (name in names) folderDao.folders["$accountId|$name"] = FolderEntity(id = "$accountId|$name", accountId = accountId, fullName = name, displayName = name)
    }

    private fun serverFlags(read: Boolean = false, flagged: Boolean = false) =
        ImapFetchResult(emptyList(), 1, presentUids = listOf(1L), serverFlags = mapOf(1L to ImapMessageFlags(read, flagged, false)))

    @Test
    fun `messages marked deleted elsewhere vanish locally and are moved to Trash`() = runTest {
        addFolders("INBOX", "Trash", "Deleted Items", "Projects", "Sent", "[Gmail]/All Mail")
        messageDao.messages.add(fakeMessageEntity(1))
        messageDao.messages.add(fakeMessageEntity(2))
        imapClient.messagesResult = Result.success(ImapFetchResult(emptyList(), 2, presentUids = listOf(2L), deletedUids = listOf(1L)))

        repository.syncAccount(accountId)

        assertEquals(listOf(2L), messageDao.messages.map { it.uid })
        assertEquals(listOf("INBOX" to TrashRescue("Trash", listOf("Deleted Items"), listOf("Projects"))), imapClient.moveDeletedRequests)
    }

    @Test
    fun `messages marked deleted in a trash or drafts folder are only hidden`() = runTest {
        addFolders("INBOX", "Trash", "Deleted Items", "Drafts")
        imapClient.messagesResult = Result.success(ImapFetchResult(emptyList(), 2, presentUids = emptyList(), deletedUids = listOf(1L)))

        for (folder in listOf("Trash", "Deleted Items", "Drafts")) {
            messageDao.messages.add(fakeMessageEntity(1, folderKey = folder))
            repository.syncFolder(accountId, folder)
            assertTrue(messageDao.messages.isEmpty())
        }
        assertTrue(imapClient.moveDeletedRequests.isEmpty())
    }

    @Test
    fun `a failed move to Trash doesn't fail the sync`() = runTest {
        addFolders("INBOX", "Trash")
        imapClient.messagesResult = Result.success(ImapFetchResult(emptyList(), 2, presentUids = emptyList(), deletedUids = listOf(1L)))
        imapClient.moveDeletedResult = Result.failure(IOException("full"))
        assertTrue(repository.syncAccount(accountId) is SyncOutcome.Success)
    }

    @Test
    fun `read and flagged changes made elsewhere reach cached messages, both ways`() = runTest {
        addFolders("INBOX")
        messageDao.messages.add(fakeMessageEntity(1))

        imapClient.messagesResult = Result.success(serverFlags(read = true, flagged = true))
        repository.syncAccount(accountId)
        assertTrue(messageDao.messages.single().isRead && messageDao.messages.single().isFlagged)

        imapClient.messagesResult = Result.success(serverFlags())
        repository.syncAccount(accountId)
        assertFalse(messageDao.messages.single().isRead || messageDao.messages.single().isFlagged)
    }

    @Test
    fun `a change made while a sync is reading flags isn't undone by it`() = runTest {
        addFolders("INBOX")
        messageDao.messages.add(fakeMessageEntity(1))
        imapClient.messagesResult = Result.success(serverFlags(read = false))
        imapClient.fetchHook = { repository.setMessageRead(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isRead = true) }

        repository.syncAccount(accountId)
        assertTrue(messageDao.messages.single().isRead)

        // The next sync reads flags after that push landed, so now the server's word counts.
        imapClient.fetchHook = null
        repository.syncAccount(accountId)
        assertFalse(messageDao.messages.single().isRead)
    }

    @Test
    fun `a change made offline survives a sync and is pushed again`() = runTest {
        addFolders("INBOX")
        messageDao.messages.add(fakeMessageEntity(1))
        imapClient.setSeenFlagResult = Result.failure(IOException("offline"))
        repository.setMessageRead(accountId, MailRepository.INBOX_FOLDER_KEY, 1, isRead = true)
        imapClient.setSeenFlagResult = Result.success(Unit)
        imapClient.lastSeenFlagRequested = null
        imapClient.messagesResult = Result.success(serverFlags(read = false))

        repository.syncAccount(accountId)

        assertTrue(messageDao.messages.single().isRead)
        assertEquals(Triple("INBOX", 1L, true), imapClient.lastSeenFlagRequested)
    }

    @Test
    fun `moving a message passes on where to rescue marked ones to`() = runTest {
        addFolders("INBOX", "Trash", "Projects")
        messageDao.messages.add(fakeMessageEntity(1))
        repository.moveMessage(accountId, MailRepository.INBOX_FOLDER_KEY, 1, "Projects")
        assertEquals(TrashRescue("Trash", emptyList(), listOf("Projects")), imapClient.lastMoveRescue)
    }
}
