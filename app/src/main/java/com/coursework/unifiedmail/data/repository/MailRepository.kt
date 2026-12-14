package com.coursework.unifiedmail.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import com.coursework.unifiedmail.data.files.AttachmentCache
import com.coursework.unifiedmail.data.files.PickedAttachment
import com.coursework.unifiedmail.data.local.AccountEntity
import com.coursework.unifiedmail.data.local.AttachmentDao
import com.coursework.unifiedmail.data.local.AttachmentEntity
import com.coursework.unifiedmail.data.local.ConversationSummary
import com.coursework.unifiedmail.data.local.DraftDao
import com.coursework.unifiedmail.data.local.DraftEntity
import com.coursework.unifiedmail.data.local.FolderDao
import com.coursework.unifiedmail.data.local.FolderEntity
import com.coursework.unifiedmail.data.local.MessageDao
import com.coursework.unifiedmail.data.local.MessageEntity
import com.coursework.unifiedmail.data.local.OutboxAttachmentDao
import com.coursework.unifiedmail.data.local.OutboxAttachmentEntity
import com.coursework.unifiedmail.data.local.OutboxDao
import com.coursework.unifiedmail.data.local.OutboxEntity
import com.coursework.unifiedmail.data.local.OutboxStatus
import com.coursework.unifiedmail.data.remote.DownloadedAttachment
import com.coursework.unifiedmail.data.remote.ImapClient
import com.coursework.unifiedmail.data.remote.ImapConfig
import com.coursework.unifiedmail.data.remote.ImapMessageFlags
import com.coursework.unifiedmail.data.remote.ImapMessageInfo
import com.coursework.unifiedmail.data.remote.OutgoingAttachment
import com.coursework.unifiedmail.data.remote.OutgoingMessage
import com.coursework.unifiedmail.data.remote.SmtpConfig
import com.coursework.unifiedmail.data.remote.SmtpSender
import com.coursework.unifiedmail.data.remote.TrashRescue
import com.coursework.unifiedmail.data.remote.describeMailError
import com.coursework.unifiedmail.data.remote.shouldSaveSentCopy
import com.coursework.unifiedmail.data.settings.AppSettingsProvider
import com.coursework.unifiedmail.domain.folders.FolderTree
import com.coursework.unifiedmail.domain.folders.SpecialFolderKind
import com.coursework.unifiedmail.domain.threading.ConversationThreading
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import javax.mail.internet.AddressException
import javax.mail.internet.InternetAddress

sealed class SyncOutcome {
    data class Success(
        val newMessageCount: Int,
        // The messages [syncFolder] actually just fetched for the first time — as opposed to
        // every message [newMessageCount] counts, which also includes any out-of-order-UID
        // backfill (see ImapFetchResult.newlyArrivedUids). Only syncFolder ever populates this;
        // every other SyncOutcome.Success (search, "load older", empty trash, ...) isn't a "new
        // mail arrived" event in the first place, so it stays empty for them.
        val newMessages: List<MessageEntity> = emptyList(),
    ) : SyncOutcome()
    data class Failure(val reason: String) : SyncOutcome()
}

sealed class SendOutcome {
    /**
     * The message went out. [sentCopyWarning] is set when it was sent fine but filing a copy in
     * the Sent folder failed (see MailRepository.saveSentCopy) — worth telling the user, but not
     * a send failure: retrying would send it to everyone a second time.
     */
    data class Success(val sentCopyWarning: String? = null) : SendOutcome()
    data class Failure(val reason: String) : SendOutcome()
}

sealed class MoveOutcome {
    /** [destinationFolderKey] lets a caller offer Undo without re-deriving which folder (e.g. Trash/Archive) the move actually used. */
    data class Success(val destinationFolderKey: String) : MoveOutcome()
    data class Failure(val reason: String) : MoveOutcome()
}

sealed class UndoMoveOutcome {
    data object Success : UndoMoveOutcome()
    data class Failure(val reason: String) : UndoMoveOutcome()
}

data class DraftContent(
    val accountId: String,
    val to: String,
    val cc: String,
    val bcc: String,
    val subject: String,
    val bodyHtml: String,
    val quotedHtml: String? = null,
    val quotedText: String? = null,
    val inReplyToMessageIdHeader: String? = null,
    val referencesHeader: String? = null,
    val attachments: List<PickedAttachment> = emptyList(),
    val pendingAttachments: AttachmentSource? = null,
)

/**
 * Attachments of an existing email that a new one should carry: all of them for a forward, or just
 * the one at [index] when a single attachment is shared.
 */
data class AttachmentSource(val folderKey: String, val uid: Long, val index: Int? = null) {
    fun encode(): String = "$uid|${index ?: ""}|$folderKey"

    companion object {
        // folderKey goes last because it's the only piece that could itself contain the separator.
        fun decode(value: String): AttachmentSource? {
            val (uid, index, folderKey) = value.split("|", limit = 3).takeIf { it.size == 3 } ?: return null
            return AttachmentSource(folderKey, uid.toLongOrNull() ?: return null, index.toIntOrNull())
        }
    }
}

/** One suggestion in the compose screen's address autocomplete — see MailRepository.getAutocompleteContacts. */
data class EmailContact(val displayName: String?, val address: String) {
    /** What gets inserted into a To/Cc/Bcc field and shown in the suggestion row. */
    val formatted: String get() = if (!displayName.isNullOrBlank()) "$displayName <$address>" else address
}

data class ComposeDraft(
    val to: List<String>,
    val cc: List<String> = emptyList(),
    val bcc: List<String> = emptyList(),
    val subject: String,
    val body: String,
    val bodyHtml: String? = null,
    val inReplyToMessageIdHeader: String? = null,
    val referencesHeader: String? = null,
)

/**
 * Folder list is cached in full for every account; message sync is per-folder, driven by
 * whichever folder a screen is actually showing (INBOX is just the default/most common case,
 * not a hardcoded assumption). Also owns outgoing mail and move/trash operations — anything that
 * needs an account's password lives here so there's one place that knows how to load it.
 */
@Singleton
class MailRepository @Inject constructor(
    private val accountRepository: AccountRepository,
    private val imapClient: ImapClient,
    private val smtpSender: SmtpSender,
    private val folderDao: FolderDao,
    private val messageDao: MessageDao,
    private val outboxDao: OutboxDao,
    private val attachmentDao: AttachmentDao,
    private val attachmentCache: AttachmentCache,
    private val outboxAttachmentDao: OutboxAttachmentDao,
    private val draftDao: DraftDao,
    // Injected (see RepositoryModule.provideApplicationScope) rather than created here so tests
    // can supply a deterministic dispatcher instead of a real background thread pool.
    private val repositoryScope: CoroutineScope,
    private val settingsProvider: AppSettingsProvider,
) {
    // Serializes syncFolder per (accountId, folderKey): SyncWorker's periodic backstop and
    // MailIdleService's IDLE-triggered sync can both target the same folder concurrently, and
    // without this a race on the stale lastSyncedUid can double-fetch and double-notify for the
    // same "new" mail. Keyed by folder id rather than a single global lock so unrelated
    // accounts/folders still sync in parallel.
    private val folderSyncMutexes = ConcurrentHashMap<String, Mutex>()

    private fun mutexFor(folderId: String): Mutex = folderSyncMutexes.computeIfAbsent(folderId) { Mutex() }

    // Serializes sendOutboxItem/discardOutboxItem per outbox item id: a periodic/worker-triggered
    // flushOutbox() and the user tapping Discard on that same failed item from DraftListScreen can
    // otherwise both act on it at once — the attachment-bytes read in sendOutboxItem has no other
    // guard, so a Discard landing mid-read throws FileNotFoundException on a file that's just been
    // deleted out from under it. Evicted once the item is actually gone (sent or discarded) so
    // this doesn't grow unbounded the same way folderSyncMutexes once did.
    private val outboxItemMutexes = ConcurrentHashMap<String, Mutex>()

    private fun outboxMutexFor(outboxId: String): Mutex = outboxItemMutexes.computeIfAbsent(outboxId) { Mutex() }

    // Serializes setMessageRead/setMessageFlagged's background Seen/Flagged pushes per (message,
    // kind) — without this, opening a message (which marks it read) racing a swipe-to-unread on
    // that same still-visible row moments later fired two independent, unordered network pushes
    // for the same flag, with no guarantee the one reflecting the user's actual latest intent was
    // the one that landed on the server last. A later sync's upsertAll then trusted whatever the
    // server ended up with, silently reverting the "wrong" local change with no indication
    // anything went wrong — reported as "swipe-to-unread doesn't work, but only for the message
    // that's currently open." Keyed by kind too (a message's Seen and Flagged pushes are
    // independent and shouldn't block each other).
    private val messageFlagPushMutexes = ConcurrentHashMap<String, Mutex>()

    /** A read/flagged change made here that the server hasn't confirmed yet. Compared by identity: each change is its own instance, even back to the same value. */
    private class LocalFlagChange(val value: Boolean, val push: suspend () -> Unit) {
        @Volatile var failed = false
    }

    // The latest unconfirmed change per mutex key. Two jobs: a queued push that finds itself
    // superseded skips its now-pointless round trip, and a sync never overwrites the local value
    // with the server's older one (see [localFlagSince]). A failed push stays here, so it's
    // protected and retried (see [retryFailedFlagPushes]) for as long as the process lives.
    private val unconfirmedFlagChanges = ConcurrentHashMap<String, LocalFlagChange>()

    // Pushes the server has accepted, each with its place in [flagPushCounter]. A sync that read
    // the server's flags *before* such a push landed is holding a stale value for that one.
    private val confirmedFlagChanges = ConcurrentHashMap<String, Pair<Long, Boolean>>()
    private val flagPushCounter = AtomicLong()

    /** The value a sync must keep for [key] rather than the server's, or null if the server's is current. [sinceCounter] is [flagPushCounter] from before the sync's fetch. */
    private fun localFlagSince(key: String, sinceCounter: Long): Boolean? =
        unconfirmedFlagChanges[key]?.value
            ?: confirmedFlagChanges[key]?.takeIf { (counter, _) -> counter > sinceCounter }?.second

    /**
     * Pushes [change], serialized against any other in-flight push sharing [key] — see
     * [messageFlagPushMutexes]'s doc for why. Local state is already authoritative by the time
     * this is called, so a failure (reported via [onFailure]) doesn't block or undo anything.
     */
    private suspend fun pushFlagSerialized(key: String, change: LocalFlagChange, onFailure: (Throwable) -> Unit) {
        messageFlagPushMutexes.computeIfAbsent(key) { Mutex() }.withLock {
            if (unconfirmedFlagChanges[key] !== change) return@withLock
            runCatching { change.push() }
                .onSuccess {
                    // Recorded before it stops being "unconfirmed", so there's no gap between
                    // the two in which a sync would see neither.
                    confirmedFlagChanges[key] = flagPushCounter.incrementAndGet() to change.value
                    unconfirmedFlagChanges.remove(key, change)
                }
                .onFailure {
                    change.failed = true
                    onFailure(it)
                }
            // Safe to evict only if nothing newer queued up while the push above was running.
            val current = unconfirmedFlagChanges[key]
            if (current == null || current === change) messageFlagPushMutexes.remove(key)
        }
    }

    /** Re-sends changes whose push failed (typically made offline), one at a time, once a sync has shown the server is reachable. */
    private fun retryFailedFlagPushes(accountId: String, folderKey: String, presentUids: Set<Long>) {
        val prefixes = listOf("seen:", "flagged:").map { "$it${folderId(accountId, folderKey)}|" }
        val failed = unconfirmedFlagChanges.filter { (key, change) -> change.failed && prefixes.any { key.startsWith(it) } }
        if (failed.isEmpty()) return
        repositoryScope.launch {
            for ((key, change) in failed) {
                // Gone from the server since — there's nothing left to push it to.
                if (key.substringAfterLast('|').toLongOrNull() !in presentUids) {
                    unconfirmedFlagChanges.remove(key, change)
                } else {
                    pushFlagSerialized(key, change, onFailure = {})
                }
            }
        }
    }

    // setMessageRead/setMessageFlagged push to the server in the background (see their own
    // comments) so a toggle never stalls on a network round trip — but that means a failure there
    // used to just vanish with the user none the wiser that the server never found out. Buffer of
    // 1, drop-oldest: this is a "something went wrong, here's why" notice shown once via whichever
    // screen's snackbar is listening (see InboxViewModel/UnifiedInboxViewModel), not a queue
    // anything needs to drain — a second failure superseding an unread first one is fine.
    private val _backgroundSyncErrors = MutableSharedFlow<String>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val backgroundSyncErrors: SharedFlow<String> = _backgroundSyncErrors.asSharedFlow()

    fun observeInbox(accountId: String, threaded: Boolean): Flow<List<ConversationSummary>> =
        observeFolder(accountId, INBOX_FOLDER_KEY, threaded)

    fun observeFolder(accountId: String, folderKey: String, threaded: Boolean): Flow<List<ConversationSummary>> =
        messageDao.observeConversations(accountId, folderKey, threaded)

    fun observeConversationMessages(accountId: String, folderKey: String, conversationId: String): Flow<List<MessageEntity>> =
        messageDao.observeConversationMessages(accountId, folderKey, conversationId)

    /**
     * Every message an inbox row stands for: the whole conversation (within that folder) for a
     * threaded row, otherwise just the one message.
     */
    suspend fun getRowMessages(summary: ConversationSummary): List<MessageEntity> {
        val latest = summary.latestMessage
        if (!summary.isThread) return listOf(latest)
        return messageDao.getConversationMessages(latest.accountId, latest.folderName, latest.conversationId)
            .ifEmpty { listOf(latest) }
    }

    /** INBOX conversations across every active account, newest first — the app's home view. */
    fun observeUnifiedInbox(threaded: Boolean): Flow<List<ConversationSummary>> =
        messageDao.observeUnifiedConversations(INBOX_FOLDER_KEY, threaded)

    /** Unread inbox count per account id — drives the drawer's account and Combined view badges. */
    fun observeUnreadCountsByAccount(): Flow<Map<String, Int>> =
        messageDao.observeUnreadCountsByAccount(INBOX_FOLDER_KEY)
            .map { counts -> counts.associate { it.accountId to it.unreadCount } }

    fun searchUnifiedInbox(
        query: String,
        hasAttachmentOnly: Boolean = false,
        unreadOnly: Boolean = false,
        flaggedOnly: Boolean = false,
        fromQuery: String = "",
        threaded: Boolean = true,
    ): Flow<List<ConversationSummary>> =
        messageDao.searchUnified(INBOX_FOLDER_KEY, query, hasAttachmentOnly, unreadOnly, flaggedOnly, fromQuery, threaded)

    /** Local search scoped to one account/folder — used by the per-account Inbox screen's search field. */
    fun searchFolder(
        accountId: String,
        folderKey: String,
        query: String,
        hasAttachmentOnly: Boolean = false,
        unreadOnly: Boolean = false,
        flaggedOnly: Boolean = false,
        threaded: Boolean = true,
    ): Flow<List<ConversationSummary>> =
        messageDao.searchInFolder(accountId, folderKey, query, hasAttachmentOnly, unreadOnly, flaggedOnly, threaded)

    /**
     * Explicit, user-initiated fallback for when [searchFolder]'s local results don't cover it —
     * server-side search of one account/folder (same underlying IMAP search as
     * [searchServerUnified], just not fanned out across every account). Matches get upserted so
     * [searchFolder]'s own reactive query picks them up automatically.
     */
    suspend fun searchServerFolder(accountId: String, folderKey: String, query: String): SyncOutcome {
        val account = accountRepository.getAccount(accountId) ?: return SyncOutcome.Failure("Account not found")
        val password = accountRepository.getPassword(accountId) ?: return SyncOutcome.Failure("Missing saved credentials")
        val folder = folderDao.getForAccount(accountId).firstOrNull { localFolderKey(it.fullName) == folderKey }
            ?: return SyncOutcome.Failure("Folder not found")

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        val matches = imapClient.searchFolder(imapConfig, folder.fullName, query)
            .getOrElse { return SyncOutcome.Failure(describeMailError(it, imapConfig.host)) }
        if (matches.isNotEmpty()) {
            persistMessages(accountId, folderKey, matches)
        }
        return SyncOutcome.Success(matches.size)
    }

    /**
     * Explicit, user-initiated fallback for when [searchUnifiedInbox]'s local results come up
     * empty — searches every active account's INBOX on the server (same scope local search
     * already uses) and upserts any matches into the local cache. Deliberately doesn't touch
     * `lastSyncedUid`: a match can be older than the folder's normal sync window, and this isn't
     * a real sync pass. Once upserted, [searchUnifiedInbox]'s own reactive query picks the new
     * rows up automatically — nothing else needs to know search results came from the server.
     */
    suspend fun searchServerUnified(query: String): SyncOutcome = coroutineScope {
        val accounts = accountRepository.getAllAccountsOnce().filter { it.isActive }
        val results = accounts
            .map { account -> async { account to searchAccountInbox(account.id, query) } }
            .awaitAll()

        val failures = results.mapNotNull { (account, result) ->
            result.exceptionOrNull()?.let { "${account.displayName}: ${describeMailError(it, account.imapHost)}" }
        }
        if (failures.isNotEmpty()) {
            return@coroutineScope SyncOutcome.Failure(failures.joinToString("\n"))
        }

        val matches = results.sumOf { (_, result) -> result.getOrThrow() }
        SyncOutcome.Success(matches)
    }

    /** Returns the number of matches upserted, or a failure — see [searchServerUnified]. */
    private suspend fun searchAccountInbox(accountId: String, query: String): Result<Int> {
        val account = accountRepository.getAccount(accountId) ?: return Result.success(0)
        val password = accountRepository.getPassword(accountId) ?: return Result.success(0)
        val folder = folderDao.getForAccount(accountId)
            .firstOrNull { localFolderKey(it.fullName) == INBOX_FOLDER_KEY } ?: return Result.success(0)

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        return imapClient.searchFolder(imapConfig, folder.fullName, query).map { matches ->
            if (matches.isNotEmpty()) {
                messageDao.upsertAll(matches.map { it.toEntity(accountId, INBOX_FOLDER_KEY) })
            }
            matches.size
        }
    }

    suspend fun getInboxMessage(accountId: String, uid: Long): MessageEntity? =
        getMessage(accountId, INBOX_FOLDER_KEY, uid)

    /**
     * Falls back to the plain-text body if the row is too large for SQLite's ~2 MB cursor window
     * to read whole — possible for messages synced before ImapClient bounded inlined images.
     */
    suspend fun getMessage(accountId: String, folderKey: String, uid: Long): MessageEntity? =
        try {
            messageDao.getByUid(accountId, folderKey, uid)
        } catch (e: SQLiteBlobTooBigException) {
            messageDao.getByUidWithoutHtml(accountId, folderKey, uid)
        }

    suspend fun setMessageRead(accountId: String, folderKey: String, uid: Long, isRead: Boolean) {
        val id = messageId(accountId, folderKey, uid)
        val change = LocalFlagChange(isRead) { pushSeenFlag(accountId, folderKey, uid, isRead) }
        // Registered before the row changes, so a sync running right now can't undo it.
        unconfirmedFlagChanges["seen:$id"] = change
        messageDao.markRead(id, isRead)
        // Local state is authoritative for the UI immediately; the server push happens in the
        // background so a toggle-read tap or opening a message doesn't stall on a network round
        // trip. Best-effort: a failure here (offline, server rejects the flag change, ...) is
        // retried by later syncs, and doesn't undo the local change or block anything — but it
        // is surfaced via backgroundSyncErrors (see its doc) so the user at least knows the
        // server never found out, rather than the two silently drifting apart with no indication.
        // Serialized per message (see pushFlagSerialized/messageFlagPushMutexes) against a
        // competing push for the same Seen flag.
        repositoryScope.launch {
            pushFlagSerialized("seen:$id", change) {
                _backgroundSyncErrors.tryEmit("Couldn't update read status on the server — ${describeMailError(it)}")
            }
        }
    }

    /** Marks a message as replied-to, locally and (best-effort) on the server — called after a reply successfully sends. */
    suspend fun markAnswered(accountId: String, folderKey: String, uid: Long) {
        messageDao.markAnswered(messageId(accountId, folderKey, uid), true)
        repositoryScope.launch {
            runCatching {
                val (imapConfig, folder) = resolveImapContext(accountId, folderKey) ?: return@runCatching
                // getOrThrow(): setAnsweredFlag reports failure via its Result, not by throwing —
                // without unwrapping it here, a server-side rejection would otherwise just vanish
                // (the Result discarded), and the surrounding runCatching would never see it fail.
                imapClient.setAnsweredFlag(imapConfig, folder.fullName, uid).getOrThrow()
            }
        }
    }

    private suspend fun pushSeenFlag(accountId: String, folderKey: String, uid: Long, isRead: Boolean) {
        val (imapConfig, folder) = resolveImapContext(accountId, folderKey) ?: return
        // getOrThrow(): see markAnswered's identical comment above — setMessageRead's runCatching
        // (and backgroundSyncErrors) can only see a failure here if it's actually thrown.
        imapClient.setSeenFlag(imapConfig, folder.fullName, uid, isRead).getOrThrow()
    }

    /** Marks every currently-unread message in this folder read — e.g. the notification's "Mark all read" action. */
    suspend fun markAllReadInFolder(accountId: String, folderKey: String) {
        for (message in messageDao.getUnread(accountId, folderKey)) {
            setMessageRead(accountId, folderKey, message.uid, true)
        }
    }

    suspend fun setMessageFlagged(accountId: String, folderKey: String, uid: Long, isFlagged: Boolean) {
        val id = messageId(accountId, folderKey, uid)
        val change = LocalFlagChange(isFlagged) { pushFlaggedFlag(accountId, folderKey, uid, isFlagged) }
        unconfirmedFlagChanges["flagged:$id"] = change
        messageDao.markFlagged(id, isFlagged)
        // Same best-effort background push as setMessageRead — see its comment — serialized
        // against a competing push for the same Flagged flag.
        repositoryScope.launch {
            pushFlagSerialized("flagged:$id", change) {
                _backgroundSyncErrors.tryEmit("Couldn't flag/unflag on the server — ${describeMailError(it)}")
            }
        }
    }

    private suspend fun pushFlaggedFlag(accountId: String, folderKey: String, uid: Long, isFlagged: Boolean) {
        val (imapConfig, folder) = resolveImapContext(accountId, folderKey) ?: return
        // getOrThrow(): see pushSeenFlag's identical comment.
        imapClient.setFlaggedFlag(imapConfig, folder.fullName, uid, isFlagged).getOrThrow()
    }

    private suspend fun resolveImapContext(accountId: String, folderKey: String): Pair<ImapConfig, FolderEntity>? {
        val account = accountRepository.getAccount(accountId) ?: return null
        val password = accountRepository.getPassword(accountId) ?: return null
        val folder = folderDao.getForAccount(accountId).firstOrNull { localFolderKey(it.fullName) == folderKey } ?: return null
        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )
        return imapConfig to folder
    }

    /** Removes a message from the local cache only — does not touch the server. */
    suspend fun removeMessageLocally(accountId: String, folderKey: String, uid: Long) {
        val id = messageId(accountId, folderKey, uid)
        deleteAttachmentsAndCache(id)
        messageDao.deleteById(id)
    }

    /**
     * Deletes [messageId]'s attachment rows and their cached files — call before removing the
     * message row itself (see [removeMessageLocally]/[syncFolder]/[emptyTrash]), so a stale copy
     * never lingers on disk (or an orphaned row in the attachments table) once the message it
     * belonged to is gone for good. A no-op, not an error, if the message never had attachments.
     */
    private suspend fun deleteAttachmentsAndCache(messageId: String) {
        attachmentDao.getForMessage(messageId).forEach { attachmentCache.deleteCached(it.id) }
        attachmentDao.deleteForMessage(messageId)
    }

    /** Folders cached for this account (from the most recent sync) — for folder browsing/move-to pickers. */
    suspend fun getFolders(accountId: String): List<FolderEntity> = folderDao.getForAccount(accountId)

    suspend fun getAttachments(accountId: String, folderKey: String, uid: Long): List<AttachmentEntity> =
        attachmentDao.getForMessage(messageId(accountId, folderKey, uid))

    /**
     * Resets every cached folder's sync watermark for this account so the next sync of each one
     * re-fetches everything within the sync window, instead of only messages newer than what's
     * already cached. Normal sync is a pure UID-delta ([syncFolder] only ever asks for
     * UID > lastSyncedUid), so a message already cached before some new piece of per-message data
     * was added to the schema (e.g. attachment metadata) would otherwise never pick it up.
     */
    suspend fun resetSyncProgress(accountId: String) {
        folderDao.resetLastSyncedUid(accountId)
    }

    /** Deletes the account plus every row cached locally for it — a real account removal, not just credentials. */
    suspend fun deleteAccountAndCache(account: AccountEntity) {
        accountRepository.deleteAccount(account)
        messageDao.deleteForAccount(account.id)
        folderDao.deleteForAccount(account.id)
        attachmentDao.deleteForAccount(account.id)
        attachmentCache.deleteCachedForAccount(account.id)
        // folderSyncMutexes is keyed by folderId(accountId, folderKey) — "$accountId|..." — and
        // otherwise never shrinks, so a long-lived process with many account add/remove cycles
        // would slowly accumulate dead Mutex objects for folders that no longer exist.
        folderSyncMutexes.keys.removeAll { it.startsWith("${account.id}|") }
    }

    suspend fun downloadAttachment(accountId: String, folderKey: String, uid: Long, attachmentIndex: Int): Result<DownloadedAttachment> {
        val (imapConfig, folder) = resolveImapContext(accountId, folderKey)
            ?: return Result.failure(IllegalStateException("Account or folder not found"))
        return imapClient.fetchAttachment(imapConfig, folder.fullName, uid, attachmentIndex)
    }

    /** See [ImapClient.fetchAllAttachments]. */
    suspend fun downloadAllAttachments(accountId: String, folderKey: String, uid: Long): Result<List<DownloadedAttachment>> {
        val (imapConfig, folder) = resolveImapContext(accountId, folderKey)
            ?: return Result.failure(IllegalStateException("Account or folder not found"))
        return imapClient.fetchAllAttachments(imapConfig, folder.fullName, uid)
    }

    suspend fun syncAccount(accountId: String): SyncOutcome = syncFolder(accountId, INBOX_FOLDER_KEY)

    /**
     * Syncs one folder by its local key (see [localFolderKey]) — always refreshes the account's
     * cached folder list first, since that's cheap and keeps folder browsing/move-to pickers
     * current.
     */
    suspend fun syncFolder(accountId: String, folderKey: String): SyncOutcome {
        val account = accountRepository.getAccount(accountId)
            ?: return SyncOutcome.Failure("Account not found")
        val password = accountRepository.getPassword(accountId)
            ?: return SyncOutcome.Failure("Missing saved credentials")

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        val folders = imapClient.fetchFolders(imapConfig).getOrElse {
            return SyncOutcome.Failure(describeMailError(it, imapConfig.host))
        }
        folderDao.insertAllIfAbsent(
            folders.map { folder ->
                FolderEntity(
                    id = folderId(accountId, localFolderKey(folder.fullName)),
                    accountId = accountId,
                    fullName = folder.fullName,
                    displayName = folder.displayName,
                    parentFullName = parentFullName(folder.fullName, folder.separator),
                )
            },
        )

        val targetFolder = folders.firstOrNull { localFolderKey(it.fullName) == folderKey }
            ?: return SyncOutcome.Failure("Folder not found on this account")

        val targetFolderId = folderId(accountId, folderKey)

        // Serialized per folder: SyncWorker's periodic backstop and MailIdleService's IDLE push
        // can both call this for the same account/folder at nearly the same time. Without the
        // lock both could read the same stale lastSyncedUid before either writes it back,
        // double-fetch the same "new" messages, and double-notify for mail the user already saw.
        return mutexFor(targetFolderId).withLock {
            val existingLastUid = folderDao.getById(targetFolderId)?.lastSyncedUid ?: 0L
            // Only actually consulted for a folder's very first sync (sinceUid <= 0) — every
            // later sync is a UID delta regardless of this setting.
            val syncWindowDays = settingsProvider.currentSettings().syncWindowDays
            // Lets a delta sync also pick up a message whose UID isn't actually higher than
            // existingLastUid (added to the mailbox out of normal delivery order) — see
            // ImapClient.fetchFolderMessages's knownUids doc. Pointless (and skipped) on a first
            // sync, so only bother querying it for a folder that's actually synced before.
            val knownUids = if (existingLastUid > 0) messageDao.getUidsForFolder(accountId, folderKey).toSet() else emptySet()

            val flagCounterBeforeFetch = flagPushCounter.get()
            val fetchResult = imapClient.fetchFolderMessages(
                config = imapConfig,
                folderFullName = targetFolder.fullName,
                sinceUid = existingLastUid,
                syncWindowDays = syncWindowDays,
                knownUids = knownUids,
            ).getOrElse {
                return@withLock SyncOutcome.Failure(describeMailError(it, imapConfig.host))
            }

            if (fetchResult.messages.isNotEmpty()) {
                persistMessages(
                    accountId,
                    folderKey,
                    fetchResult.messages.map { info ->
                        val id = messageId(accountId, folderKey, info.uid)
                        info.copy(
                            isRead = localFlagSince("seen:$id", flagCounterBeforeFetch) ?: info.isRead,
                            isFlagged = localFlagSince("flagged:$id", flagCounterBeforeFetch) ?: info.isFlagged,
                        )
                    },
                )
            }
            applyServerFlags(accountId, folderKey, fetchResult.serverFlags, flagCounterBeforeFetch)
            folderDao.updateLastSyncedUid(targetFolderId, fetchResult.newLastSyncedUid)

            // Prunes local rows for messages deleted/moved on the server via another client.
            // presentUids is null for fakes/tests that don't model it — skip reconciliation then
            // rather than treating "no data" as "folder is empty".
            fetchResult.presentUids?.let { presentUids ->
                messageDao.getIdsMissing(accountId, folderKey, presentUids).forEach { deleteAttachmentsAndCache(it) }
                messageDao.deleteMissing(accountId, folderKey, presentUids)
                retryFailedFlagPushes(accountId, folderKey, presentUids.toSet())
            }

            if (fetchResult.deletedUids.isNotEmpty()) {
                // Already hidden by the pruning above either way. With nowhere to rescue them to
                // (see trashRescueFor) they just stay as they are on the server.
                trashRescueFor(accountId, folderKey)?.let { rescue ->
                    imapClient.moveDeletedToTrash(imapConfig, targetFolder.fullName, rescue).onFailure {
                        _backgroundSyncErrors.tryEmit(
                            "Couldn't move emails deleted in another app to Trash — ${describeMailError(it, imapConfig.host)}",
                        )
                    }
                }
            }

            val newMessages = fetchResult.messages
                .filter { it.uid in fetchResult.newlyArrivedUids }
                .map { it.toEntity(accountId, folderKey) }
            SyncOutcome.Success(fetchResult.messages.size, newMessages)
        }
    }

    /**
     * Brings already-cached messages in line with read/flagged/replied changes made in another
     * client, except where the user has changed the same flag here and the server doesn't know
     * yet. "Replied" is only ever added: a best-effort push (see [markAnswered]) may have failed.
     */
    private suspend fun applyServerFlags(accountId: String, folderKey: String, serverFlags: Map<Long, ImapMessageFlags>, sinceCounter: Long) {
        if (serverFlags.isEmpty()) return
        for (row in messageDao.getFlags(accountId, folderKey)) {
            val server = serverFlags[row.uid] ?: continue
            val isRead = localFlagSince("seen:${row.id}", sinceCounter) ?: server.isRead
            val isFlagged = localFlagSince("flagged:${row.id}", sinceCounter) ?: server.isFlagged
            if (row.isRead != isRead) messageDao.markRead(row.id, isRead)
            if (row.isFlagged != isFlagged) messageDao.markFlagged(row.id, isFlagged)
            if (server.isAnswered && !row.isAnswered) messageDao.markAnswered(row.id, true)
        }
    }

    /**
     * Where messages marked \Deleted in this folder should be moved to, or null if they should
     * only be hidden:
     * - in any trash folder, they've been deleted twice — that's another client emptying it;
     * - in Drafts, they're mostly old revisions a client left behind when re-saving a draft;
     * - with no Trash folder, there's nowhere to put them.
     */
    private suspend fun trashRescueFor(accountId: String, folderKey: String): TrashRescue? {
        val trashKey = findTrashFolderKey(accountId) ?: return null
        if (folderKey == trashKey || SpecialFolderKind.TRASH.matches(folderKey) || folderKey.contains("draft", ignoreCase = true)) return null

        val folders = folderDao.getForAccount(accountId)
        val trash = folders.firstOrNull { localFolderKey(it.fullName) == trashKey } ?: return null
        val sentKey = findSentFolderKey(accountId)
        val (otherTrash, others) = folders
            .filter { it.id != trash.id && localFolderKey(it.fullName) != folderKey }
            .partition { SpecialFolderKind.TRASH.matches(it.fullName) }
        return TrashRescue(
            trashFolderFullName = trash.fullName,
            otherTrashFolders = otherTrash.map { it.fullName },
            otherFolders = others.map { it.fullName }.filterNot { name ->
                // A copy in Sent (mail to yourself) doesn't mean the received one was filed
                // there, and Gmail's "[Gmail]" folders are views that also hold every message.
                localFolderKey(name) == sentKey || SpecialFolderKind.SENT.matches(name) ||
                    name.startsWith("[Gmail]", ignoreCase = true) || name.startsWith("[Google Mail]", ignoreCase = true)
            },
        )
    }

    /** Shared by [syncFolder] and [loadOlderMessages] — upserts messages plus their attachment metadata. */
    private suspend fun persistMessages(accountId: String, folderKey: String, messages: List<ImapMessageInfo>) {
        messageDao.upsertAll(messages.map { it.toEntity(accountId, folderKey) })
        for (info in messages) {
            val id = messageId(accountId, folderKey, info.uid)
            attachmentDao.deleteForMessage(id)
            if (info.attachments.isNotEmpty()) {
                attachmentDao.upsertAll(
                    info.attachments.mapIndexed { index, attachment ->
                        AttachmentEntity(
                            id = "$id|$index",
                            messageId = id,
                            indexInMessage = index,
                            fileName = attachment.fileName,
                            mimeType = attachment.mimeType,
                            sizeBytes = attachment.sizeBytes,
                        )
                    },
                )
            }
        }
    }

    /**
     * "Load older mail" — pages backward past whatever [syncFolder] already cached, using the
     * lowest currently-cached UID as the boundary. Purely additive: never touches
     * `lastSyncedUid`, so it can't interfere with the normal forward delta sync.
     */
    suspend fun loadOlderMessages(accountId: String, folderKey: String): SyncOutcome {
        val account = accountRepository.getAccount(accountId) ?: return SyncOutcome.Failure("Account not found")
        val password = accountRepository.getPassword(accountId) ?: return SyncOutcome.Failure("Missing saved credentials")
        val folder = folderDao.getForAccount(accountId).firstOrNull { localFolderKey(it.fullName) == folderKey }
            ?: return SyncOutcome.Failure("Folder not found")
        val lowestCachedUid = messageDao.getMinUid(accountId, folderKey)
            ?: return SyncOutcome.Failure("Sync this folder at least once before loading older mail")

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        return mutexFor(folder.id).withLock {
            val older = imapClient.fetchOlderMessages(imapConfig, folder.fullName, beforeUid = lowestCachedUid, limit = LOAD_OLDER_PAGE_SIZE)
                .getOrElse { return@withLock SyncOutcome.Failure(describeMailError(it, imapConfig.host)) }

            if (older.isNotEmpty()) {
                persistMessages(accountId, folderKey, older)
            }
            SyncOutcome.Success(older.size)
        }
    }

    /**
     * Moves a message to another folder on the server. The moved message gets a new UID in the
     * destination folder (server-assigned) — rather than guess it, this just drops the local row
     * for the source folder; the destination folder's own next sync picks the message up fresh.
     */
    suspend fun moveMessage(accountId: String, folderKey: String, uid: Long, targetFolderKey: String): MoveOutcome {
        val account = accountRepository.getAccount(accountId)
            ?: return MoveOutcome.Failure("Account not found")
        val password = accountRepository.getPassword(accountId)
            ?: return MoveOutcome.Failure("Missing saved credentials")

        val folders = folderDao.getForAccount(accountId)
        val sourceFolder = folders.firstOrNull { localFolderKey(it.fullName) == folderKey }
            ?: return MoveOutcome.Failure("Source folder not found")
        val targetFolder = folders.firstOrNull { localFolderKey(it.fullName) == targetFolderKey }
            ?: return MoveOutcome.Failure("Target folder not found")

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        val result = imapClient.moveMessage(imapConfig, sourceFolder.fullName, uid, targetFolder.fullName, trashRescueFor(accountId, folderKey))
        return if (result.isSuccess) {
            removeMessageLocally(accountId, folderKey, uid)
            MoveOutcome.Success(targetFolderKey)
        } else {
            MoveOutcome.Failure(describeMailError(result.exceptionOrNull() ?: Throwable("Could not move message"), imapConfig.host))
        }
    }

    /**
     * Reverses a move: looks up the message's new server-assigned UID in [currentFolderKey] (the
     * move's destination) directly by its Message-ID header — [moveMessage] never tracks that
     * UID itself, since the destination folder's own next sync was always expected to pick the
     * message up fresh. Deliberately a targeted [ImapClient.findMessageByMessageId] rather than
     * a normal [syncFolder]: a plain re-sync bounds its first-sync fetch by the configured sync
     * window/message-count cap using the message's *original* received date (preserved by IMAP
     * COPY), which has nothing to do with how recently it landed in this folder — a message
     * older than that window would never be found even though it's the newest arrival here.
     */
    suspend fun undoMove(accountId: String, originalFolderKey: String, currentFolderKey: String, messageIdHeader: String?): UndoMoveOutcome {
        if (messageIdHeader.isNullOrBlank()) {
            return UndoMoveOutcome.Failure("Can't undo — this message has no Message-ID to find it by")
        }
        val account = accountRepository.getAccount(accountId) ?: return UndoMoveOutcome.Failure("Account not found")
        val password = accountRepository.getPassword(accountId) ?: return UndoMoveOutcome.Failure("Missing saved credentials")
        val folder = folderDao.getForAccount(accountId).firstOrNull { localFolderKey(it.fullName) == currentFolderKey }
            ?: return UndoMoveOutcome.Failure("Folder not found")

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        val found = imapClient.findMessageByMessageId(imapConfig, folder.fullName, messageIdHeader)
            .getOrElse { return UndoMoveOutcome.Failure(describeMailError(it, imapConfig.host)) }
            ?: return UndoMoveOutcome.Failure("Couldn't find the message to undo — it may have been moved again")

        persistMessages(accountId, currentFolderKey, listOf(found))
        return when (val result = moveMessage(accountId, currentFolderKey, found.uid, originalFolderKey)) {
            is MoveOutcome.Success -> UndoMoveOutcome.Success
            is MoveOutcome.Failure -> UndoMoveOutcome.Failure(result.reason)
        }
    }

    /**
     * Moves a message to this account's Trash folder — a real server-side move, not just a local
     * cache removal. Trash is identified by the account's configured `trashFolderFullName` when
     * set (see `EditAccountScreen`), otherwise falls back to name-guessing (no IMAP SPECIAL-USE
     * extension support, which not every server advertises); fails clearly rather than silently
     * no-opping if none is found.
     */
    suspend fun moveMessageToTrash(accountId: String, folderKey: String, uid: Long): MoveOutcome {
        val trashFolderKey = findTrashFolderKey(accountId)
            ?: return MoveOutcome.Failure("No Trash folder found on this account")
        return moveMessage(accountId, folderKey, uid, trashFolderKey)
    }

    /** Same idea as [moveMessageToTrash], for the account's configured/guessed Archive folder. */
    suspend fun moveMessageToArchive(accountId: String, folderKey: String, uid: Long): MoveOutcome {
        val archiveFolderKey = findArchiveFolderKey(accountId)
            ?: return MoveOutcome.Failure("No Archive folder found on this account")
        return moveMessage(accountId, folderKey, uid, archiveFolderKey)
    }

    /** Public (not private) so callers like "is this folder Trash?" UI checks and [emptyTrash] can reuse the same resolution. */
    suspend fun findTrashFolderKey(accountId: String): String? {
        val configured = accountRepository.getAccount(accountId)?.trashFolderFullName
        if (configured != null) return localFolderKey(configured)
        return folderDao.getForAccount(accountId)
            .firstOrNull { it.fullName.contains("trash", ignoreCase = true) || it.fullName.contains("deleted", ignoreCase = true) }
            ?.let { localFolderKey(it.fullName) }
    }

    private suspend fun findArchiveFolderKey(accountId: String): String? {
        val configured = accountRepository.getAccount(accountId)?.archiveFolderFullName
        if (configured != null) return localFolderKey(configured)
        return folderDao.getForAccount(accountId)
            .firstOrNull { it.fullName.contains("archive", ignoreCase = true) }
            ?.let { localFolderKey(it.fullName) }
    }

    /** Same idea as [findTrashFolderKey]/[findArchiveFolderKey], for the account's configured/guessed Spam or Junk folder. */
    suspend fun findSpamFolderKey(accountId: String): String? {
        val configured = accountRepository.getAccount(accountId)?.spamFolderFullName
        if (configured != null) return localFolderKey(configured)
        return folderDao.getForAccount(accountId)
            .firstOrNull { it.fullName.contains("spam", ignoreCase = true) || it.fullName.contains("junk", ignoreCase = true) }
            ?.let { localFolderKey(it.fullName) }
    }

    /**
     * Same idea as [findTrashFolderKey]/[findArchiveFolderKey]/[findSpamFolderKey] — the
     * account's own explicit Settings choice (AccountEntity.sentFolderFullName) always wins; a
     * kind left at "auto-detect" (null) falls back to the single best name match. Used to build
     * the compose screen's address autocomplete (see [getAutocompleteContacts]) and the Folders
     * screen's "special folders" shortcut section, not for any move/trash-style operation, so a
     * missing/misnamed Sent folder just means an empty suggestion list rather than a failed action.
     */
    suspend fun findSentFolderKey(accountId: String): String? {
        val configured = accountRepository.getAccount(accountId)?.sentFolderFullName
        if (configured != null) return localFolderKey(configured)
        return folderDao.getForAccount(accountId)
            .firstOrNull { it.fullName.contains("sent", ignoreCase = true) }
            ?.let { localFolderKey(it.fullName) }
    }

    /**
     * Best-effort refresh of every active account's Sent folder, purely so [getAutocompleteContacts]
     * has real data to draw from — Sent isn't part of the normal INBOX-only periodic sync (see
     * [syncAccount]). Failures (no Sent folder found/configured, offline, bad credentials, ...)
     * are swallowed here: autocomplete simply falls back to whatever's already cached, the same
     * way it would for a brand-new account that hasn't synced yet.
     */
    suspend fun refreshAutocompleteSource() {
        for (account in accountRepository.getAllAccountsOnce().filter { it.isActive }) {
            val sentFolderKey = findSentFolderKey(account.id) ?: continue
            runCatching { syncFolder(account.id, sentFolderKey) }
        }
    }

    /**
     * Recipient addresses drawn from every active account's cached Sent folder — "people this
     * account has actually emailed", which is what the user asked autocomplete to be built from,
     * rather than every address that's ever shown up in an inbox (spam, mailing lists, ...).
     * Purely a local-cache read; call [refreshAutocompleteSource] first to keep that cache warm.
     * Dedupes by address (case-insensitive), preferring whichever cached message happened to carry
     * a display name for it.
     */
    suspend fun getAutocompleteContacts(): List<EmailContact> {
        val contacts = LinkedHashMap<String, EmailContact>()
        for (account in accountRepository.getAllAccountsOnce().filter { it.isActive }) {
            val sentFolderKey = findSentFolderKey(account.id) ?: continue
            for (row in messageDao.getAddressColumns(account.id, sentFolderKey)) {
                for (raw in splitAddressList(row.toAddresses) + splitAddressList(row.ccAddresses)) {
                    val contact = parseContact(raw) ?: continue
                    val key = contact.address.lowercase()
                    val existing = contacts[key]
                    if (existing == null || (existing.displayName.isNullOrBlank() && !contact.displayName.isNullOrBlank())) {
                        contacts[key] = contact
                    }
                }
            }
        }
        return contacts.values.sortedBy { (it.displayName ?: it.address).lowercase() }
    }

    /**
     * The most recently emailed people across every active account's cached Sent folder, newest
     * first — feeds the OS share sheet's "recent people" direct-share targets (see
     * ContactShortcuts), as opposed to [getAutocompleteContacts], which is alphabetical since
     * that's friendlier for scanning a typed-ahead list. Same local-cache-only contract as
     * [getAutocompleteContacts]: call [refreshAutocompleteSource] first to keep it warm.
     */
    suspend fun getRecentContacts(limit: Int): List<EmailContact> {
        data class Dated(val contact: EmailContact, val sentDateEpochMillis: Long)
        val byAddress = LinkedHashMap<String, Dated>()
        for (account in accountRepository.getAllAccountsOnce().filter { it.isActive }) {
            val sentFolderKey = findSentFolderKey(account.id) ?: continue
            // Already ORDER BY sentDateEpochMillis DESC, so within one account the first sighting
            // of an address is its most recent use — but merging multiple accounts needs an
            // explicit date comparison since each account's rows interleave independently.
            for (row in messageDao.getAddressColumns(account.id, sentFolderKey)) {
                for (raw in splitAddressList(row.toAddresses) + splitAddressList(row.ccAddresses)) {
                    val contact = parseContact(raw) ?: continue
                    val key = contact.address.lowercase()
                    val existing = byAddress[key]
                    if (existing == null || existing.sentDateEpochMillis < row.sentDateEpochMillis) {
                        byAddress[key] = Dated(contact, row.sentDateEpochMillis)
                    }
                }
            }
        }
        return byAddress.values.sortedByDescending { it.sentDateEpochMillis }.take(limit).map { it.contact }
    }

    private fun splitAddressList(raw: String?): List<String> =
        raw?.split(";")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()

    private fun parseContact(raw: String): EmailContact? = try {
        val address = InternetAddress(raw)
        address.address?.takeIf { it.isNotBlank() }?.let { EmailContact(address.personal, it) }
    } catch (e: AddressException) {
        null
    }

    /** Raw RFC822 headers for one message — see ImapClient.fetchRawHeaders. Never cached; always a fresh round trip. */
    suspend fun fetchMessageHeaders(accountId: String, folderKey: String, uid: Long): Result<String> {
        val (imapConfig, folder) = resolveImapContext(accountId, folderKey)
            ?: return Result.failure(IllegalStateException("Account or folder not found"))
        return imapClient.fetchRawHeaders(imapConfig, folder.fullName, uid)
    }

    /**
     * Permanently deletes every message in this account's Trash folder — a real server-side
     * expunge, not just a local cache clear. Prunes the local cache for that folder too via the
     * same "nothing is present" trick [syncFolder] uses for normal deletion reconciliation.
     */
    suspend fun emptyTrash(accountId: String): SyncOutcome {
        val trashFolderKey = findTrashFolderKey(accountId) ?: return SyncOutcome.Failure("No Trash folder found on this account")
        val account = accountRepository.getAccount(accountId) ?: return SyncOutcome.Failure("Account not found")
        val password = accountRepository.getPassword(accountId) ?: return SyncOutcome.Failure("Missing saved credentials")
        val folder = folderDao.getForAccount(accountId).firstOrNull { localFolderKey(it.fullName) == trashFolderKey }
            ?: return SyncOutcome.Failure("Folder not found")

        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )

        imapClient.emptyFolder(imapConfig, folder.fullName).getOrElse { return SyncOutcome.Failure(describeMailError(it, imapConfig.host)) }
        messageDao.getIdsMissing(accountId, trashFolderKey, presentUids = emptyList()).forEach { deleteAttachmentsAndCache(it) }
        messageDao.deleteMissing(accountId, trashFolderKey, presentUids = emptyList())
        return SyncOutcome.Success(0)
    }

    /**
     * Writes a draft to the outbox as PENDING; the caller is responsible for triggering a send.
     * [id] can be supplied by the caller (rather than generated here) so attachments copied to
     * disk ahead of send time — see [attachFilesToOutbox] — can be tagged with the same id their
     * outbox row will end up using.
     */
    suspend fun queueMessageForSending(accountId: String, draft: ComposeDraft, id: String = UUID.randomUUID().toString()): String {
        outboxDao.insert(
            OutboxEntity(
                id = id,
                accountId = accountId,
                toAddresses = draft.to.joinToString(";"),
                ccAddresses = draft.cc.takeIf { it.isNotEmpty() }?.joinToString(";"),
                bccAddresses = draft.bcc.takeIf { it.isNotEmpty() }?.joinToString(";"),
                subject = draft.subject,
                body = draft.body,
                bodyHtml = draft.bodyHtml,
                inReplyToMessageIdHeader = draft.inReplyToMessageIdHeader,
                referencesHeader = draft.referencesHeader,
                status = OutboxStatus.PENDING,
                errorMessage = null,
                createdAtEpochMillis = System.currentTimeMillis(),
            ),
        )
        return id
    }

    /** All saved drafts across every account, newest-edited first — for the Drafts list screen. */
    fun observeDrafts(): Flow<List<DraftEntity>> = draftDao.observeAll()

    suspend fun getDraft(draftId: String): DraftEntity? = draftDao.getById(draftId)

    /** Upserts a draft under [draftId] — called on a debounce from ComposeViewModel as the user types, not just explicitly. */
    suspend fun saveDraft(draftId: String, content: DraftContent) {
        draftDao.upsert(
            DraftEntity(
                id = draftId,
                accountId = content.accountId,
                to = content.to,
                cc = content.cc,
                bcc = content.bcc,
                subject = content.subject,
                bodyHtml = content.bodyHtml,
                quotedHtml = content.quotedHtml,
                quotedText = content.quotedText,
                inReplyToMessageIdHeader = content.inReplyToMessageIdHeader,
                referencesHeader = content.referencesHeader,
                updatedAtEpochMillis = System.currentTimeMillis(),
                pendingAttachments = content.pendingAttachments?.encode(),
            ),
        )
        attachFilesToOutbox(draftId, content.attachments)
    }

    /** The files saved with a draft — stored under the same id its outbox row will have once it's sent. */
    suspend fun getDraftAttachments(draftId: String): List<PickedAttachment> =
        outboxAttachmentDao.getForOutbox(draftId)
            .filter { File(it.localFilePath).exists() }
            .map { PickedAttachment(it.fileName, it.mimeType, it.sizeBytes, it.localFilePath) }

    /** Removes only the draft itself — its attachments now belong to the outbox item it was sent as. To throw a draft away, see [discardDraft]. */
    suspend fun deleteDraft(draftId: String) = draftDao.delete(draftId)

    /** Throws a draft away, attachments included (unless it's since been queued for sending under the same id). */
    suspend fun discardDraft(draftId: String) {
        draftDao.delete(draftId)
        if (outboxDao.getById(draftId) == null) deleteOutboxAttachmentFiles(draftId, outboxAttachmentDao.getForOutbox(draftId))
    }

    /**
     * Records [files], already copied into private storage (see AttachmentStorage.copyForOutbox),
     * as everything attached to a draft or outbox item — replacing whatever was recorded before.
     * Call before [queueMessageForSending]: once the message is queued, a background flush could
     * otherwise send it in the moment before its attachments are recorded.
     */
    suspend fun attachFilesToOutbox(outboxId: String, files: List<PickedAttachment>) {
        outboxAttachmentDao.deleteForOutbox(outboxId)
        if (files.isEmpty()) return
        outboxAttachmentDao.insertAll(
            files.map { file ->
                OutboxAttachmentEntity(
                    id = UUID.randomUUID().toString(),
                    outboxId = outboxId,
                    fileName = file.fileName,
                    mimeType = file.mimeType,
                    sizeBytes = file.sizeBytes,
                    localFilePath = file.localFilePath,
                )
            },
        )
    }

    /**
     * Attempts to send every PENDING/FAILED outbox item. Called both right after composing (via
     * a network-constrained one-time work request) and on every periodic sync, so a message
     * queued while offline still goes out once connectivity returns even if the app was closed.
     * [onSentCopyWarning] hears about a message that was sent but whose Sent-folder copy couldn't
     * be saved — the background workers turn that into a notification, since nobody is looking at
     * a screen when this runs.
     */
    suspend fun flushOutbox(onSentCopyWarning: suspend (item: OutboxEntity, warning: String) -> Unit = { _, _ -> }): Boolean {
        var allSucceeded = true
        for (item in outboxDao.getUnsent()) {
            when (val outcome = sendOutboxItem(item)) {
                is SendOutcome.Failure -> allSucceeded = false
                is SendOutcome.Success -> outcome.sentCopyWarning?.let { onSentCopyWarning(item, it) }
            }
        }
        return allSucceeded
    }

    /**
     * Permanently-failed outbox items, newest first — without this, [sendOutboxItem] recording
     * `OutboxStatus.FAILED` with a reason was invisible: the compose screen already shows "sent"
     * the moment a message is queued (see ComposeViewModel.send), so a real failure (bad
     * recipient, rejected attachment, expired auth) previously vanished into a background
     * retry loop the user never saw. Surfaced on the Drafts screen — see DraftListScreen.
     */
    fun observeFailedOutbox(): Flow<List<OutboxEntity>> = outboxDao.observeFailed()

    /** Re-attempts one failed item right away rather than waiting for the next periodic sync or network-constrained worker run. */
    suspend fun retryOutboxItem(outboxId: String): SendOutcome {
        val item = outboxDao.getById(outboxId) ?: return SendOutcome.Failure("Message no longer exists")
        return sendOutboxItem(item)
    }

    /** Discards a failed outbox item for good — otherwise [flushOutbox] would keep retrying something the user has already given up on indefinitely. */
    suspend fun discardOutboxItem(outboxId: String) = outboxMutexFor(outboxId).withLock {
        deleteOutboxAttachmentFiles(outboxId, outboxAttachmentDao.getForOutbox(outboxId))
        outboxDao.delete(outboxId)
        outboxItemMutexes.remove(outboxId)
    }

    private suspend fun sendOutboxItem(item: OutboxEntity): SendOutcome = outboxMutexFor(item.id).withLock {
        // A caller already holding this same (not-yet-evicted) Mutex instance when discardOutboxItem
        // deletes the row can still be granted the lock afterward — re-checking here, now that the
        // lock is actually held, is what actually closes that window rather than just narrowing it.
        if (outboxDao.getById(item.id) == null) return@withLock SendOutcome.Failure("Message no longer exists")

        val account = accountRepository.getAccount(item.accountId)
        if (account == null) {
            outboxDao.updateStatus(item.id, OutboxStatus.FAILED, "Account not found")
            return@withLock SendOutcome.Failure("Account not found")
        }
        val password = accountRepository.getPassword(item.accountId)
        if (password == null) {
            outboxDao.updateStatus(item.id, OutboxStatus.FAILED, "Missing saved credentials")
            return@withLock SendOutcome.Failure("Missing saved credentials")
        }

        val smtpConfig = SmtpConfig(
            host = account.smtpHost,
            port = account.smtpPort,
            security = account.smtpSecurity,
            username = account.username,
            password = password,
        )
        val outboxAttachments = outboxAttachmentDao.getForOutbox(item.id)
        // Reading attachment bytes off disk can fail for the same reasons SmtpSender.send can —
        // most commonly here, discardOutboxItem deleting the file (guarded against by the mutex
        // above for THIS item, but an admin/storage tool, or any other I/O hiccup, isn't) — so
        // this needs the same Result-wrapped handling as the actual send, not an uncaught
        // exception escaping into whatever called flushOutbox.
        val outgoing = runCatching {
            OutgoingMessage(
                fromAddress = account.emailAddress,
                fromPersonal = account.displayName,
                to = item.toAddresses.splitAddresses(),
                cc = item.ccAddresses?.splitAddresses() ?: emptyList(),
                bcc = item.bccAddresses?.splitAddresses() ?: emptyList(),
                subject = item.subject,
                body = item.body,
                bodyHtml = item.bodyHtml,
                inReplyTo = item.inReplyToMessageIdHeader,
                references = item.referencesHeader,
                attachments = outboxAttachments.map { attachment ->
                    OutgoingAttachment(
                        fileName = attachment.fileName,
                        mimeType = attachment.mimeType,
                        bytes = File(attachment.localFilePath).readBytes(),
                    )
                },
            )
        }.getOrElse {
            val reason = describeMailError(it, smtpConfig.host)
            outboxDao.updateStatus(item.id, OutboxStatus.FAILED, reason)
            return@withLock SendOutcome.Failure(reason)
        }

        val result = smtpSender.send(smtpConfig, outgoing)
        if (result.isSuccess) {
            // Recorded as SENT before anything else — nothing after this point may ever make a
            // delivered message look unsent (a retry would send it to everyone again).
            outboxDao.updateStatus(item.id, OutboxStatus.SENT, null)
            deleteOutboxAttachmentFiles(item.id, outboxAttachments)
            outboxItemMutexes.remove(item.id)
            val warning = if (shouldSaveSentCopy(account)) saveSentCopy(account, password, result.getOrThrow()) else null
            SendOutcome.Success(sentCopyWarning = warning)
        } else {
            val reason = describeMailError(result.exceptionOrNull() ?: Throwable("Could not send message"), smtpConfig.host)
            outboxDao.updateStatus(item.id, OutboxStatus.FAILED, reason)
            SendOutcome.Failure(reason)
        }
    }

    /**
     * Files [rawMessage] (exactly what was just sent) in the account's Sent folder — the explicit
     * per-account choice, else the same auto-detect findSentFolderKey uses — then refreshes that
     * folder's local cache so the copy shows up without waiting for the next sync. Best-effort:
     * returns a user-facing reason on failure instead of throwing, since the send itself already
     * succeeded. Null means the copy was saved.
     */
    private suspend fun saveSentCopy(account: AccountEntity, password: String, rawMessage: ByteArray): String? {
        val folders = folderDao.getForAccount(account.id)
        val sentFullName = account.sentFolderFullName
            ?: FolderTree.autoDetect(folders, SpecialFolderKind.SENT)?.fullName
            ?: return "Sent, but no Sent folder was found to save a copy in — choose one in the account's settings"
        val imapConfig = ImapConfig(
            host = account.imapHost,
            port = account.imapPort,
            security = account.imapSecurity,
            username = account.username,
            password = password,
        )
        val appended = imapClient.appendMessage(imapConfig, sentFullName, rawMessage)
        appended.exceptionOrNull()?.let { error ->
            return "Sent, but couldn't save a copy to the Sent folder: ${describeMailError(error, account.imapHost)}"
        }
        if (folders.any { it.fullName == sentFullName }) {
            runCatching { syncFolder(account.id, localFolderKey(sentFullName)) }
        }
        return null
    }

    /** Shared by a successful send (its outbox row is about to become SENT) and [discardOutboxItem] (the row is being dropped outright) — both need the same private-storage copies gone, not just the DB rows. */
    private suspend fun deleteOutboxAttachmentFiles(outboxId: String, attachments: List<OutboxAttachmentEntity>) {
        if (attachments.isEmpty()) return
        outboxAttachmentDao.deleteForOutbox(outboxId)
        for (attachment in attachments) {
            runCatching { File(attachment.localFilePath).delete() }
        }
        runCatching { File(attachments.first().localFilePath).parentFile?.delete() }
    }

    private fun String.splitAddresses(): List<String> = split(";").map { it.trim() }.filter { it.isNotBlank() }

    private fun ImapMessageInfo.toEntity(accountId: String, folderKey: String) = MessageEntity(
        id = messageId(accountId, folderKey, uid),
        accountId = accountId,
        folderName = folderKey,
        uid = uid,
        messageIdHeader = messageIdHeader,
        conversationId = ConversationThreading.computeConversationId(
            messageIdHeader = messageIdHeader,
            inReplyToHeader = inReplyToHeader,
            referencesHeader = referencesHeader,
            subject = subject,
        ),
        subject = subject,
        fromAddress = fromAddress,
        fromPersonal = fromPersonal,
        toAddresses = toAddresses,
        ccAddresses = ccAddresses,
        sentDateEpochMillis = sentDateEpochMillis,
        receivedDateEpochMillis = receivedDateEpochMillis,
        isRead = isRead,
        isFlagged = isFlagged,
        hasAttachments = hasAttachments,
        bodyPreview = bodyPreview,
        bodyText = bodyText,
        bodyHtml = bodyHtml,
        isAnswered = isAnswered,
    )

    private fun folderId(accountId: String, folderKey: String) = "$accountId|$folderKey"

    private fun messageId(accountId: String, folderKey: String, uid: Long) = "$accountId|$folderKey|$uid"

    private fun localFolderKey(fullName: String): String = Companion.localFolderKey(fullName)

    /** Splits on the last hierarchy delimiter — no delimiter found means a top-level folder. */
    private fun parentFullName(fullName: String, separator: Char): String? {
        val index = fullName.lastIndexOf(separator)
        return if (index <= 0) null else fullName.substring(0, index)
    }

    companion object {
        const val INBOX_FOLDER_KEY = "INBOX"

        /** Page size for [loadOlderMessages] — same order of magnitude as ImapClientImpl's initial-sync cap. */
        const val LOAD_OLDER_PAGE_SIZE = 50

        // The server's "INBOX" folder isn't guaranteed to come back with that exact casing;
        // folder rows for the inbox are always keyed by this normalized constant so lookups stay
        // consistent. Every other folder is keyed by its own server-reported fullName. Public so
        // the UI layer (e.g. the folder list screen building a nav key) doesn't have to duplicate
        // this matching rule.
        fun localFolderKey(fullName: String): String =
            if (fullName.equals("INBOX", ignoreCase = true)) INBOX_FOLDER_KEY else fullName
    }
}
