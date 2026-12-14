package com.coursework.unifiedmail.data.remote

import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.UIDFolder
import javax.mail.internet.ContentType
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimePart
import javax.mail.internet.MimeUtility
import javax.mail.search.AndTerm
import javax.mail.search.BodyTerm
import javax.mail.search.ComparisonTerm
import javax.mail.search.FlagTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.HeaderTerm
import javax.mail.search.OrTerm
import javax.mail.search.ReceivedDateTerm
import javax.mail.search.SubjectTerm

data class ImapFolderInfo(
    val fullName: String,
    val displayName: String,
    // Hierarchy delimiter for this folder's fullName (e.g. '/' or '.') — lets callers derive a
    // parent path without hardcoding a delimiter, since it varies by server/namespace.
    val separator: Char = '/',
)

data class ImapAttachmentInfo(
    val fileName: String,
    val mimeType: String?,
    val sizeBytes: Long?,
)

data class ImapMessageInfo(
    val uid: Long,
    val messageIdHeader: String?,
    val inReplyToHeader: String?,
    val referencesHeader: String?,
    val subject: String?,
    val fromAddress: String?,
    val fromPersonal: String?,
    val toAddresses: String?,
    val ccAddresses: String?,
    val sentDateEpochMillis: Long?,
    val receivedDateEpochMillis: Long?,
    val isRead: Boolean,
    val isFlagged: Boolean,
    val hasAttachments: Boolean,
    val bodyPreview: String,
    val bodyText: String?,
    val bodyHtml: String?,
    // Position in this list == indexInMessage in AttachmentEntity — see MailRepository.syncFolder.
    val attachments: List<ImapAttachmentInfo> = emptyList(),
    val isAnswered: Boolean = false,
)

data class DownloadedAttachment(
    val fileName: String,
    val mimeType: String?,
    val bytes: ByteArray,
)

/** The server's current view of the marks other clients can change on a message already cached here. */
data class ImapMessageFlags(val isRead: Boolean, val isFlagged: Boolean, val isAnswered: Boolean)

data class ImapFetchResult(
    val messages: List<ImapMessageInfo>,
    val newLastSyncedUid: Long,
    // Every UID currently in the folder, not just newly-fetched ones — lets the caller prune
    // local rows for messages deleted/moved on the server via another client. Messages marked
    // \Deleted are left out (see [deletedUids]), so they're pruned too. Defaults to null (not
    // reconciled) for callers/tests that don't care about deletions.
    val presentUids: List<Long>? = null,
    // Messages another client marked \Deleted but never expunged — still in the folder as far as
    // the server's concerned, deleted as far as the user is. See [DeletedMailRescue].
    val deletedUids: List<Long> = emptyList(),
    // Current flags of every message in [presentUids], so read/flagged changes made in another
    // client reach messages that are already cached — the UID delta never looks at those again.
    val serverFlags: Map<Long, ImapMessageFlags> = emptyMap(),
    // The subset of [messages] that actually just arrived (UID > sinceUid) — as opposed to an
    // older message [messages] also includes because the out-of-order-UID gap-fill backfilled
    // it (see fetchFolderMessages' gapInfos). Driving a "new mail" notification off every row in
    // [messages] would re-notify about a message the user already saw days ago, the moment some
    // unrelated backfill happens to run in the same sync — this is what a caller should actually
    // treat as new. Defaults to empty for callers/tests that don't care (search, "load older").
    val newlyArrivedUids: Set<Long> = emptySet(),
)

/** Behind an interface so MailRepository can be unit-tested against a fake instead of real IMAP. */
interface ImapClient {
    suspend fun fetchFolders(config: ImapConfig): Result<List<ImapFolderInfo>>

    suspend fun fetchFolderMessages(
        config: ImapConfig,
        folderFullName: String,
        sinceUid: Long,
        syncWindowDays: Int,
        // Every UID this account/folder already has a local row for — lets a delta sync (sinceUid
        // > 0) also pick up a message present on the server whose UID isn't actually higher than
        // sinceUid (added to the mailbox out of normal delivery order: a migration, a
        // filesystem-level copy, ...), which a plain "UID > sinceUid" request would otherwise
        // never fetch, ever. Ignored on a first sync (sinceUid <= 0), which already fetches
        // everything in the window regardless. Empty by default for callers/tests that don't care.
        knownUids: Set<Long> = emptySet(),
    ): Result<ImapFetchResult>

    /**
     * Fetches up to [limit] messages with UID strictly less than [beforeUid], most recent first —
     * "load older mail" pagination past whatever [fetchFolderMessages] already cached (that
     * method is delta/window-bound and never revisits older mail on its own). Purely additive:
     * never touches a sync watermark, unlike [fetchFolderMessages].
     */
    suspend fun fetchOlderMessages(
        config: ImapConfig,
        folderFullName: String,
        beforeUid: Long,
        limit: Int,
    ): Result<List<ImapMessageInfo>>

    /**
     * Portable move: COPY to the target folder, flag the original \Deleted, EXPUNGE the source.
     * Works on any IMAP server, unlike relying on the optional MOVE extension. The moved
     * message gets a new UID in the destination folder (assigned by the server) — callers
     * should not assume the source [uid] carries over.
     *
     * The expunge also clears messages other clients marked \Deleted in the source folder; with
     * a [rescue], those are moved to Trash first (see [DeletedMailRescue]).
     */
    suspend fun moveMessage(
        config: ImapConfig,
        sourceFolderFullName: String,
        uid: Long,
        targetFolderFullName: String,
        rescue: TrashRescue? = null,
    ): Result<Unit>

    /**
     * Moves every message another client marked \Deleted in [folderFullName] to Trash — see
     * [DeletedMailRescue]. Returns how many were cleared out of the folder.
     */
    suspend fun moveDeletedToTrash(
        config: ImapConfig,
        folderFullName: String,
        rescue: TrashRescue,
    ): Result<Int>

    /** Pushes the local read/unread state to the server's \Seen flag. */
    suspend fun setSeenFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        seen: Boolean,
    ): Result<Unit>

    /** Pushes the local flagged state to the server's \Flagged flag. */
    suspend fun setFlaggedFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        flagged: Boolean,
    ): Result<Unit>

    /** Marks a message \Answered on the server — best-effort, after sending a reply from this app. */
    suspend fun setAnsweredFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
    ): Result<Unit>

    /** Permanently deletes every message in a folder (flags \Deleted, then expunges) — "Empty trash". */
    suspend fun emptyFolder(
        config: ImapConfig,
        folderFullName: String,
    ): Result<Unit>

    /**
     * Server-side search — matches on subject, sender, or body (an OR of all three), unlike the
     * app's own local search which only ever sees whatever's already been synced. Explicit,
     * user-initiated fallback for when local results come up empty; capped like an initial sync
     * (most recent first) so a broad query on a big mailbox can't run away.
     */
    suspend fun searchFolder(
        config: ImapConfig,
        folderFullName: String,
        query: String,
    ): Result<List<ImapMessageInfo>>

    /**
     * Finds a message by its exact Message-ID header, independent of date or count windows —
     * unlike [fetchFolderMessages], which bounds its first-sync fetch by [syncWindowDays] and
     * [ImapClientImpl.MAX_INITIAL_SYNC_MESSAGES]. Needed by [MailRepository.undoMove]: the
     * message being searched for was just moved into this folder, but its own *original*
     * received date (preserved by IMAP COPY) can easily fall outside the sync window even though
     * it's the newest arrival in the folder — a plain re-sync would silently never find it.
     */
    suspend fun findMessageByMessageId(
        config: ImapConfig,
        folderFullName: String,
        messageIdHeader: String,
    ): Result<ImapMessageInfo?>

    /**
     * Re-fetches the whole message by UID (a fresh connection, same as every other method here)
     * and walks its multipart tree counting attachment-classified parts until reaching
     * [attachmentIndex] — deliberately not using IMAP's low-level dotted-part-number addressing
     * (`BODY[1.2]`), which JavaMail has no simple high-level API for; re-fetching is simple/robust
     * at the mailbox sizes this app targets, same tradeoff as the deletion-reconciliation UID
     * re-listing. Bytes are never cached at sync time, so this is always a fresh round trip.
     */
    suspend fun fetchAttachment(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        attachmentIndex: Int,
    ): Result<DownloadedAttachment>

    /**
     * Every attachment of one message, over a single connection — for forwarding. Reads what the
     * message really contains from the server rather than relying on cached attachment rows, which
     * can predate a change in what counts as an attachment. All or nothing: any part failing to
     * download fails the whole call, so a caller never mistakes a partial set for a complete one.
     */
    suspend fun fetchAllAttachments(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
    ): Result<List<DownloadedAttachment>>

    /**
     * Raw RFC822 header block for a message — the "view headers"/"view original" style debugging
     * aid, one line per header in server order. Fetched fresh on demand rather than cached: only
     * the handful of parsed fields actually used elsewhere (From/To/Subject/Message-ID/...) are
     * ever persisted to MessageEntity, so the full header set has to come from the server.
     */
    suspend fun fetchRawHeaders(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
    ): Result<String>

    /**
     * IMAP APPEND of a complete RFC 822 message ([rawMessage]) to [folderFullName], flagged
     * \Seen — how a sent message gets a copy in the Sent folder (SMTP never files anything).
     */
    suspend fun appendMessage(
        config: ImapConfig,
        folderFullName: String,
        rawMessage: ByteArray,
    ): Result<Unit>
}

/**
 * Thin wrapper over JavaMail's IMAP support. Every public function opens its own connection and
 * closes it before returning — fine at the sync frequencies and mailbox sizes this app targets;
 * a persistent/pooled connection (needed for IMAP IDLE push) is out of scope for now.
 */
class ImapClientImpl @Inject constructor() : ImapClient {

    override suspend fun fetchFolders(config: ImapConfig): Result<List<ImapFolderInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                store.defaultFolder.list("*")
                    .filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
                    .map {
                        ImapFolderInfo(
                            fullName = it.fullName,
                            displayName = it.name,
                            separator = runCatching { it.separator }.getOrDefault('/'),
                        )
                    }
            } finally {
                store.close()
            }
        }
    }

    /**
     * Fetches messages newer than [sinceUid]. On first sync ([sinceUid] <= 0), [syncWindowDays]
     * bounds how far back to look (via IMAP `SEARCH SINCE`) — `0` (matches
     * AppSettings.ALL_MAIL_SYNC_WINDOW_DAYS; not referenced directly to keep this package
     * decoupled from data.settings) means no date bound at all. Either way the result is still
     * capped at [MAX_INITIAL_SYNC_MESSAGES] (most recent first) to avoid downloading
     * years/thousands of messages of mailbox history the first time an account or folder is
     * synced, regardless of how wide the configured window is.
     */
    override suspend fun fetchFolderMessages(
        config: ImapConfig,
        folderFullName: String,
        sinceUid: Long,
        syncWindowDays: Int,
        knownUids: Set<Long>,
    ): Result<ImapFetchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_ONLY)
                try {
                    val highestUid = folder.getUIDNext() - 1
                    val newLastSyncedUid = maxOf(sinceUid, highestUid)
                    val fullFetchProfile = FetchProfile().apply {
                        add(FetchProfile.Item.ENVELOPE)
                        add(FetchProfile.Item.FLAGS)
                        add(UIDFolder.FetchProfileItem.UID)
                        add(FetchProfile.Item.CONTENT_INFO)
                    }

                    // Cheap UID+FLAGS listing of the whole folder, so the caller can prune local
                    // rows for messages deleted/moved via another client and pick up read/flagged
                    // changes made there — everything below only ever looks at UID > sinceUid
                    // otherwise, so neither would ever be noticed. Done first so the fetches below
                    // can skip anything marked \Deleted (JavaMail hands back these same cached
                    // Message objects, so checking the flag costs no further round trips).
                    val allMessages = folder.messages
                    if (allMessages.isNotEmpty()) {
                        folder.fetch(
                            allMessages,
                            FetchProfile().apply {
                                add(UIDFolder.FetchProfileItem.UID)
                                add(FetchProfile.Item.FLAGS)
                            },
                        )
                    }
                    val (deletedMessages, liveMessages) = allMessages.partition { it.isSet(Flags.Flag.DELETED) }

                    val messages: Array<Message> = if (sinceUid <= 0) {
                        val candidates = if (syncWindowDays > 0) {
                            val cutoff = Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(syncWindowDays.toLong()))
                            folder.search(ReceivedDateTerm(ComparisonTerm.GE, cutoff)).filter { !it.isSet(Flags.Flag.DELETED) }
                        } else {
                            liveMessages
                        }
                        // IMAP SEARCH/folder.messages order isn't guaranteed newest-first, so sort
                        // by sequence number (ascending = oldest first, same as the old
                        // count-slicing did) before taking the most recent MAX_INITIAL_SYNC_MESSAGES.
                        candidates.sortedBy { it.messageNumber }.takeLast(MAX_INITIAL_SYNC_MESSAGES).toTypedArray()
                    } else if (sinceUid >= highestUid) {
                        // Nothing new. getMessagesByUID(start, LASTUID) issues a "start:*" UID
                        // range, and IMAP servers resolve a range whose start exceeds the
                        // mailbox's actual highest UID by falling back to just the highest-UID
                        // message rather than an empty result (a well-known IMAP/JavaMail
                        // gotcha). Calling it anyway here would "discover" the current newest
                        // message as if it had just arrived on every sync that finds nothing
                        // genuinely new — notifying about it regardless of how long it's actually
                        // been sitting there read and flagged.
                        emptyArray()
                    } else {
                        folder.getMessagesByUID(sinceUid + 1, UIDFolder.LASTUID)
                            .filter { !it.isSet(Flags.Flag.DELETED) }
                            .toTypedArray()
                    }

                    if (messages.isNotEmpty()) {
                        folder.fetch(messages, fullFetchProfile)
                    }

                    val infos = messages.mapNotNull { message ->
                        runCatching { toMessageInfo(folder, message) }.getOrNull()
                    }

                    val serverFlags = liveMessages.associate { folder.getUID(it) to flagsOf(folder, it) }

                    // A message added to the mailbox out of normal delivery order (a migration, a
                    // filesystem-level copy onto the server, ...) can end up with a UID that isn't
                    // actually higher than sinceUid, so the delta fetch above never asks for it —
                    // and since it's still present on the server, presentUids-based pruning
                    // doesn't catch it either (that only removes rows for UIDs that are GONE).
                    // Reusing liveMessages here (already open, UID already fetched) rather than a
                    // second IMAP round trip to find them again.
                    //
                    // Bounded below by the lowest UID we already have a local row for
                    // (knownUids.min): a first sync only ever fetches the most recent
                    // MAX_INITIAL_SYNC_MESSAGES, but newLastSyncedUid is still set to the server's
                    // true latest UID, so every older message that was deliberately never synced
                    // is also "not in knownUids and below sinceUid" — without this floor every one
                    // of those would look exactly like a genuine gap and get fully re-fetched on
                    // every single sync, forever (this is what was actually driving the OOM during
                    // "Refresh all mail": not ~50 messages, but the whole mailbox history).
                    val gapInfos = if (sinceUid > 0) {
                        val alreadyCovered = knownUids + infos.map { it.uid }
                        val oldestKnownUid = knownUids.minOrNull() ?: 0L
                        val gapMessages = liveMessages.filter { message ->
                            val uid = folder.getUID(message)
                            uid > oldestKnownUid && uid !in alreadyCovered
                        }
                        if (gapMessages.isNotEmpty()) {
                            folder.fetch(gapMessages.toTypedArray(), fullFetchProfile)
                        }
                        gapMessages.mapNotNull { message -> runCatching { toMessageInfo(folder, message) }.getOrNull() }
                    } else {
                        emptyList()
                    }

                    ImapFetchResult(
                        messages = infos + gapInfos,
                        newLastSyncedUid = newLastSyncedUid,
                        // infos too: one that arrived after the listing above isn't in it, and
                        // would be pruned again the moment it was stored.
                        presentUids = (serverFlags.keys + infos.map { it.uid }).toList(),
                        deletedUids = deletedMessages.map { folder.getUID(it) },
                        serverFlags = serverFlags,
                        // Just infos, not gapInfos — gap-filled messages are backfilled *old* mail
                        // the user may well have already seen (and dismissed a notification for)
                        // on another client; they must never count as "newly arrived" again.
                        newlyArrivedUids = infos.map { it.uid }.toSet(),
                    )
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun fetchOlderMessages(
        config: ImapConfig,
        folderFullName: String,
        beforeUid: Long,
        limit: Int,
    ): Result<List<ImapMessageInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            if (beforeUid <= 1L) return@runCatching emptyList()

            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_ONLY)
                try {
                    val older = folder.getMessagesByUID(1, beforeUid - 1)
                    val messages = (if (older.isEmpty()) older else folder.search(NOT_DELETED, older))
                        .sortedBy { it.messageNumber }
                        .takeLast(limit)
                        .toTypedArray()

                    if (messages.isNotEmpty()) {
                        val fetchProfile = FetchProfile().apply {
                            add(FetchProfile.Item.ENVELOPE)
                            add(FetchProfile.Item.FLAGS)
                            add(UIDFolder.FetchProfileItem.UID)
                            add(FetchProfile.Item.CONTENT_INFO)
                        }
                        folder.fetch(messages, fetchProfile)
                    }

                    messages.mapNotNull { message -> runCatching { toMessageInfo(folder, message) }.getOrNull() }
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun moveMessage(
        config: ImapConfig,
        sourceFolderFullName: String,
        uid: Long,
        targetFolderFullName: String,
        rescue: TrashRescue?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security)) as IMAPStore
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val sourceFolder = store.getFolder(sourceFolderFullName) as IMAPFolder
                sourceFolder.open(Folder.READ_WRITE)
                try {
                    val message = sourceFolder.getMessageByUID(uid)
                        ?: error("Message no longer exists on the server (uid=$uid)")
                    // Best effort: failing to tidy up someone else's deletions is no reason to
                    // refuse this move. expungeOnly below leaves anything unrescued alone.
                    if (rescue != null) runCatching { DeletedMailRescue.run(store, sourceFolder, rescue, exceptUid = uid) }

                    val targetFolder = store.getFolder(targetFolderFullName)
                    // COPY preserves flags — a message another client marked since the last sync
                    // would otherwise arrive in the target already deleted.
                    if (message.isSet(Flags.Flag.DELETED)) message.setFlag(Flags.Flag.DELETED, false)
                    sourceFolder.copyMessages(arrayOf(message), targetFolder)
                    message.setFlag(Flags.Flag.DELETED, true)
                    if (rescue != null) {
                        DeletedMailRescue.expungeOnly(store, sourceFolder, listOf(message))
                    } else {
                        sourceFolder.expunge()
                    }
                    Unit
                } finally {
                    sourceFolder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun moveDeletedToTrash(
        config: ImapConfig,
        folderFullName: String,
        rescue: TrashRescue,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            // The longer timeout: a first run can have months of marked messages to work through.
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security, MailSessionFactory.SEARCH_READ_TIMEOUT_MS))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security)) as IMAPStore
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_WRITE)
                try {
                    DeletedMailRescue.run(store, folder, rescue)
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun setSeenFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        seen: Boolean,
    ): Result<Unit> = setFlag(config, folderFullName, uid, Flags.Flag.SEEN, seen)

    override suspend fun setFlaggedFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        flagged: Boolean,
    ): Result<Unit> = setFlag(config, folderFullName, uid, Flags.Flag.FLAGGED, flagged)

    override suspend fun setAnsweredFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
    ): Result<Unit> = setFlag(config, folderFullName, uid, Flags.Flag.ANSWERED, true)

    override suspend fun emptyFolder(
        config: ImapConfig,
        folderFullName: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_WRITE)
                try {
                    val messages = folder.messages
                    if (messages.isNotEmpty()) {
                        folder.setFlags(messages, Flags(Flags.Flag.DELETED), true)
                        folder.expunge()
                    }
                    Unit
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    private suspend fun setFlag(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        flag: Flags.Flag,
        value: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_WRITE)
                try {
                    val message = folder.getMessageByUID(uid)
                        ?: error("Message no longer exists on the server (uid=$uid)")
                    message.setFlag(flag, value)
                    Unit
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun searchFolder(
        config: ImapConfig,
        folderFullName: String,
        query: String,
    ): Result<List<ImapMessageInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            // A longer read timeout than every other operation here — see SEARCH_READ_TIMEOUT_MS.
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security, MailSessionFactory.SEARCH_READ_TIMEOUT_MS))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_ONLY)
                try {
                    val term = AndTerm(NOT_DELETED, OrTerm(arrayOf(SubjectTerm(query), FromStringTerm(query), BodyTerm(query))))
                    val matches = folder.search(term)
                        .sortedByDescending { it.messageNumber }
                        .take(SERVER_SEARCH_LIMIT)
                        .toTypedArray()

                    if (matches.isNotEmpty()) {
                        val fetchProfile = FetchProfile().apply {
                            add(FetchProfile.Item.ENVELOPE)
                            add(FetchProfile.Item.FLAGS)
                            add(UIDFolder.FetchProfileItem.UID)
                            add(FetchProfile.Item.CONTENT_INFO)
                        }
                        folder.fetch(matches, fetchProfile)
                    }

                    matches.mapNotNull { message ->
                        runCatching { toMessageInfo(folder, message) }.getOrNull()
                    }
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun findMessageByMessageId(
        config: ImapConfig,
        folderFullName: String,
        messageIdHeader: String,
    ): Result<ImapMessageInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_ONLY)
                try {
                    val message = folder.search(AndTerm(NOT_DELETED, HeaderTerm("Message-ID", messageIdHeader))).firstOrNull()
                        ?: return@runCatching null
                    val fetchProfile = FetchProfile().apply {
                        add(FetchProfile.Item.ENVELOPE)
                        add(FetchProfile.Item.FLAGS)
                        add(UIDFolder.FetchProfileItem.UID)
                        add(FetchProfile.Item.CONTENT_INFO)
                    }
                    folder.fetch(arrayOf(message), fetchProfile)
                    toMessageInfo(folder, message)
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun fetchAttachment(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        attachmentIndex: Int,
    ): Result<DownloadedAttachment> = withAttachmentParts(config, folderFullName, uid) { parts ->
        parts.getOrNull(attachmentIndex)?.let(::download)
            ?: error("Attachment no longer exists on the server (uid=$uid, index=$attachmentIndex)")
    }

    override suspend fun fetchAllAttachments(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
    ): Result<List<DownloadedAttachment>> = withAttachmentParts(config, folderFullName, uid) { parts -> parts.map(::download) }

    private fun download(part: Part) = DownloadedAttachment(
        fileName = attachmentFileName(part),
        mimeType = attachmentMimeType(part),
        bytes = part.inputStream.use { it.readBytes() },
    )

    private suspend fun <T> withAttachmentParts(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
        block: (List<Part>) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_ONLY)
                try {
                    val message = folder.getMessageByUID(uid)
                        ?: error("Message no longer exists on the server (uid=$uid)")
                    val parts = readParts(message).attachments
                    // readParts skips parts it can't read; if that was because the connection
                    // dropped, the list is incomplete rather than genuinely shorter.
                    if (!folder.isOpen) error("The connection was lost while reading the message")
                    block(parts)
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun fetchRawHeaders(
        config: ImapConfig,
        folderFullName: String,
        uid: Long,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName) as IMAPFolder
                folder.open(Folder.READ_ONLY)
                try {
                    val message = folder.getMessageByUID(uid)
                        ?: error("Message no longer exists on the server (uid=$uid)")
                    Collections.list(message.allHeaders).joinToString("\n") { header -> "${header.name}: ${header.value}" }
                } finally {
                    folder.close(false)
                }
            } finally {
                store.close()
            }
        }
    }

    override suspend fun appendMessage(
        config: ImapConfig,
        folderFullName: String,
        rawMessage: ByteArray,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val session = Session.getInstance(MailSessionFactory.imapProperties(config.security))
            val store = session.getStore(MailSessionFactory.imapProtocol(config.security))
            store.connect(config.host, config.port, config.username, config.password)
            try {
                val folder = store.getFolder(folderFullName)
                if (!folder.exists()) error("Sent folder \"$folderFullName\" doesn't exist on the server")
                // Parsed back from the exact bytes sent, so the copy keeps the same Message-ID
                // and headers (threading, replies) rather than being a re-serialized lookalike.
                val copy = MimeMessage(session, ByteArrayInputStream(rawMessage))
                copy.setFlag(Flags.Flag.SEEN, true)
                // APPEND works on a closed folder — no need to SELECT it first.
                folder.appendMessages(arrayOf(copy))
            } finally {
                store.close()
            }
        }
    }

    private fun contentIdOf(p: Part): String? =
        (p as? MimePart)?.contentID?.trim('<', '>')?.takeIf { it.isNotBlank() }

    private fun flagsOf(folder: IMAPFolder, message: Message) = ImapMessageFlags(
        // Many IMAP servers never set \Seen on a message the client just appended to Sent —
        // "read" doesn't really apply to something the user authored, so for the whole
        // conversation's thread row to not read as unread just because the user's own reply
        // sits in it, a Sent-folder copy is always treated as read regardless of the server's
        // flag. Same name-based heuristic as MailRepository.findSentFolderKey.
        isRead = message.isSet(Flags.Flag.SEEN) || folder.fullName.contains("sent", ignoreCase = true),
        isFlagged = message.isSet(Flags.Flag.FLAGGED),
        isAnswered = message.isSet(Flags.Flag.ANSWERED),
    )

    private fun toMessageInfo(folder: IMAPFolder, message: Message): ImapMessageInfo {
        val flags = flagsOf(folder, message)
        val from = message.from?.firstOrNull() as? InternetAddress
        val toAddresses = message.getRecipients(Message.RecipientType.TO)
            ?.filterIsInstance<InternetAddress>()
            ?.joinToString("; ") { it.toUnicodeString() }
        val ccAddresses = message.getRecipients(Message.RecipientType.CC)
            ?.filterIsInstance<InternetAddress>()
            ?.joinToString("; ") { it.toUnicodeString() }

        val body = parseBody(message)
        val preview = (body.plainText ?: "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(BODY_PREVIEW_CHARS)

        return ImapMessageInfo(
            uid = folder.getUID(message),
            messageIdHeader = message.getHeader("Message-ID")?.firstOrNull(),
            inReplyToHeader = message.getHeader("In-Reply-To")?.firstOrNull(),
            referencesHeader = message.getHeader("References")?.firstOrNull(),
            subject = message.subject,
            fromAddress = from?.address,
            fromPersonal = from?.personal,
            toAddresses = toAddresses,
            ccAddresses = ccAddresses,
            sentDateEpochMillis = message.sentDate?.time,
            receivedDateEpochMillis = message.receivedDate?.time,
            isRead = flags.isRead,
            isFlagged = flags.isFlagged,
            hasAttachments = body.attachments.isNotEmpty(),
            bodyPreview = preview,
            bodyText = body.plainText,
            bodyHtml = body.html,
            attachments = body.attachments,
            isAnswered = flags.isAnswered,
        )
    }

    private data class ParsedBody(val plainText: String?, val html: String?, val attachments: List<ImapAttachmentInfo>)

    /**
     * Same classification JavaMail parts get everywhere in this class — extracted so sync-time
     * attachment metadata ([parseBody]) and download-time part-location ([fetchAttachment]) can
     * never drift apart from each other.
     */
    /**
     * [Part.getFileName] doesn't decode RFC 2047 encoded-words (`=?UTF-8?B?...?=`), which many
     * clients use for non-ASCII names — left encoded, the real extension is hidden, so nothing
     * downstream can infer the file type from it.
     */
    private fun attachmentFileName(part: Part): String {
        val declared = part.fileName?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) }?.takeIf { it.isNotBlank() }
        if (declared != null) return declared
        // A forwarded email attached as a real message (not inline-quoted text) routinely has no
        // filename at all — generic "attachment" with no extension leaves nothing for
        // MimeTypeMap to resolve a viewer from, reproducing the "random app chooser" bug already
        // fixed for PDFs with unreliable metadata.
        return when {
            part.isMimeType("message/rfc822") -> "forwarded-message.eml"
            part.isMimeType("image/jpeg") -> "image.jpg"
            part.isMimeType("image/*") -> "image." + attachmentMimeType(part)?.substringAfter('/')?.substringBefore('+').orEmpty().ifBlank { "png" }
            else -> "attachment"
        }
    }

    /**
     * [Part.getContentType] is the raw header, parameters and original casing included (e.g.
     * `APPLICATION/PDF; name="a.pdf"`). Android matches intent MIME types exactly and
     * case-sensitively, so handing that to ACTION_VIEW matches only catch-all apps — keep just the
     * lowercased base type.
     */
    private fun attachmentMimeType(part: Part): String? =
        runCatching { ContentType(part.contentType).baseType.lowercase() }.getOrNull()

    private fun isAttachmentPart(part: Part): Boolean =
        part.disposition?.equals(Part.ATTACHMENT, ignoreCase = true) == true ||
            (!part.fileName.isNullOrBlank() && !part.isMimeType("text/*")) ||
            // A forwarded email attached as a real message (common from Outlook/support
            // workflows) has no multipart/text/html content of its own to recurse into — treated
            // as "none of the above" and recursed into like any other container, its content
            // silently vanishes entirely rather than just failing to render nicely.
            part.isMimeType("message/rfc822")

    /** What a message is made of — see [readParts]. [attachments] is in the order [ImapAttachmentInfo]'s index refers to. */
    private class MessageParts(val plainText: String?, val html: String?, val inlineImages: Map<String, Part>, val attachments: List<Part>)

    /**
     * Walks a (possibly multipart) message once, capturing plain text and HTML independently —
     * a multipart/alternative message commonly has both, and the list preview / plain-text
     * fallback should always prefer the genuine text/plain part rather than an HTML-stripped
     * derivation of it. Used both at sync time ([parseBody]) and at download time
     * ([withAttachmentParts]), so an attachment's index always means the same part in both.
     *
     * An image with a Content-ID is only treated as part of the body if the HTML actually shows it
     * (`cid:...`) and it fits within [MAX_INLINE_IMAGES_TOTAL_BYTES]. Any other is an attachment
     * like any file: Gmail and others put a Content-ID on ordinary attached photos too, and
     * going by that header alone made those photos vanish without a trace. They're listed after
     * the regular attachments so the indexes of already-cached attachment rows don't shift.
     */
    private fun readParts(message: Part): MessageParts {
        var plainText: String? = null
        var html: String? = null
        val files = mutableListOf<Part>()
        val imagesWithId = mutableListOf<Pair<String, Part>>()

        fun walk(p: Part) {
            runCatching {
                when {
                    p.isMimeType("multipart/*") -> {
                        val multipart = p.content as Multipart
                        for (i in 0 until multipart.count) {
                            val bodyPart = multipart.getBodyPart(i)
                            val contentId = contentIdOf(bodyPart)
                            when {
                                contentId != null && bodyPart.isMimeType("image/*") -> imagesWithId += contentId to bodyPart
                                isAttachmentPart(bodyPart) -> files += bodyPart
                                else -> walk(bodyPart)
                            }
                        }
                    }
                    plainText == null && p.isMimeType("text/plain") -> {
                        plainText = (p.content as? String)?.take(BODY_TEXT_MAX_CHARS)?.let(::sanitizePlainText)
                    }
                    html == null && p.isMimeType("text/html") -> {
                        html = (p.content as? String)?.take(BODY_HTML_MAX_CHARS)
                    }
                }
            }
            // Best-effort: malformed/unfetchable parts are skipped rather than failing the sync.
        }
        walk(message)

        val shownIds = html?.takeIf { imagesWithId.isNotEmpty() }
            ?.let { body -> cidPattern(imagesWithId.map { it.first }).findAll(body).map { it.groupValues[1].lowercase() }.toSet() }
            .orEmpty()
        val inlineImages = LinkedHashMap<String, Part>()
        val looseImages = mutableListOf<Part>()
        var inlineBytes = 0L
        for ((id, image) in imagesWithId) {
            val key = id.lowercase()
            val size = if (key in shownIds && key !in inlineImages) decodedSizeOf(image) else null
            if (size != null && inlineBytes + size <= MAX_INLINE_IMAGES_TOTAL_BYTES) {
                inlineImages[key] = image
                inlineBytes += size
            } else {
                looseImages += image
            }
        }
        return MessageParts(plainText, html, inlineImages, files + looseImages)
    }

    /** From the size the server declares, so deciding whether an image fits doesn't mean downloading it first. Null if it can't be told. */
    private fun decodedSizeOf(part: Part): Long? = runCatching {
        val declared = part.size.toLong()
        when {
            declared <= 0 -> part.inputStream.use { it.readBytes() }.size.toLong()
            (part as? MimePart)?.encoding.equals("base64", ignoreCase = true) -> declared * 3 / 4
            else -> declared
        }
    }.getOrNull()

    /**
     * The message as it gets cached. Attachment bytes are never fetched here (kept sync light) —
     * only metadata. Images shown in the HTML are the one exception: they're downloaded now and
     * inlined as `data:` URIs, since there's no separate "download this part" step in this UI for
     * something the HTML expects to just render.
     */
    private fun parseBody(part: Part): ParsedBody {
        val parts = readParts(part)
        val images = parts.inlineImages.mapNotNull { (id, image) ->
            runCatching { id to (image.contentType to image.inputStream.use { it.readBytes() }) }.getOrNull()
        }.toMap()
        return ParsedBody(
            plainText = parts.plainText ?: stripHtml(parts.html)?.take(BODY_TEXT_MAX_CHARS),
            html = parts.html?.let { resolveInlineImages(it, images) },
            attachments = parts.attachments.map { attachment ->
                ImapAttachmentInfo(
                    fileName = attachmentFileName(attachment),
                    mimeType = attachmentMimeType(attachment),
                    sizeBytes = runCatching { attachment.size.toLong() }.getOrNull()?.takeIf { it >= 0 },
                )
            },
        )
    }

    /**
     * Replaces `cid:<id>` references in [html] with `data:` URIs for whichever ids were captured
     * during the walk. A single regex pass over [html] rather than one sequential
     * String.replace() per image — that would materialize a full copy of (an ever-growing)
     * [html] for every inline image, which gets expensive in peak memory for a message with
     * several of them, multiplied by however many messages a sync batch holds in memory at once
     * (see ImapClientImpl.fetchFolderMessages).
     */
    private fun resolveInlineImages(html: String, inlineImages: Map<String, Pair<String, ByteArray>>): String {
        if (inlineImages.isEmpty()) return html
        return cidPattern(inlineImages.keys).replace(html) { match ->
            val (contentType, bytes) = inlineImages.getValue(match.groupValues[1].lowercase())
            val mimeType = contentType.substringBefore(';').trim().ifBlank { "image/png" }
            "data:$mimeType;base64,${Base64.getEncoder().encodeToString(bytes)}"
        }
    }

    /**
     * Longest id first: regex alternation matches whichever alternative succeeds first at a
     * given position, not the longest one — if one Content-ID were a prefix of another (e.g.
     * "img1" and "img12"), the shorter one matching first would leave the rest of the longer
     * id's text as a stray literal suffix in the output instead of being replaced.
     */
    private fun cidPattern(ids: Collection<String>) =
        Regex("(?i)cid:(" + ids.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) } + ")")

    private fun looksLikeHtml(text: String): Boolean =
        Regex("(?i)</?(html|body|div|span|p|br|table|tr|td|a|img|strong|em|ul|li)\\b").containsMatchIn(text)

    /**
     * One strip-tags-then-decode-entities pass. Order matters: tags are removed first so a
     * decoded `&lt;` doesn't get mistaken for a real one, and decoding runs last so entities
     * inside now-removed tags (e.g. an `&amp;` in a URL attribute) can't leak through.
     */
    private fun stripTagsAndDecodeOnce(text: String): String {
        val withoutScriptsAndStyles = text
            // Whole-block removal — these two need their content gone, not just the surrounding
            // tags, otherwise a <style>/<script> block's *contents* (CSS rules, JS) are left
            // behind as plain text — exactly what looked like "showing the code" in the list
            // preview for HTML-only marketing/newsletter mail, which commonly embeds a large
            // inline stylesheet.
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
            // Outlook's conditional comments (<!--[if mso]>...<![endif]-->) and ordinary
            // comments — otherwise their raw markup leaks through the same way script/style did.
            .replace(Regex("(?s)<!--.*?-->"), " ")
        val withoutTags = if (looksLikeHtml(withoutScriptsAndStyles)) {
            withoutScriptsAndStyles.replace(Regex("<[^>]*>"), " ")
        } else {
            withoutScriptsAndStyles
        }
        return decodeHtmlEntities(withoutTags)
    }

    /**
     * Some senders' mail-merge tools HTML-escape their own HTML source into the message body —
     * so the raw MIME content has no real `<tags>` to strip (just `&lt;html&gt;&lt;body&gt;...`),
     * and a single strip-then-decode pass just turns that escaped markup back into visible tag
     * text ("<html><body><span>...") instead of the genuine content underneath. Running a second
     * pass catches tags that only became real after the first pass decoded their entities, which
     * is exactly when this happens; capped at two passes since real email never needs more and an
     * unbounded loop would be an easy place for a malicious message to hang the sync. Returns
     * whether a second pass was needed, so callers can tell genuine content from recovered-from-
     * escaping content and decide how to treat whitespace accordingly.
     */
    private fun extractReadableText(raw: String): Pair<String, Boolean> {
        val once = stripTagsAndDecodeOnce(raw)
        return if (looksLikeHtml(once)) stripTagsAndDecodeOnce(once) to true else once to false
    }

    /**
     * Used for a genuine text/plain MIME part — keeps line breaks, unlike [stripHtml], since real
     * plain text relies on them for formatting that a decoded-from-HTML fallback never has. The
     * one exception is text recovered from HTML-escaped markup (see [extractReadableText]): at
     * that point it's effectively HTML-derived text, not real plain text, so it gets the same
     * whitespace treatment [stripHtml] gives genuine HTML — otherwise the spaces left behind by
     * stripping the now-real tags show up as stray gaps instead of being collapsed away.
     */
    private fun sanitizePlainText(text: String): String {
        val (result, recoveredFromEscaping) = extractReadableText(text)
        return if (recoveredFromEscaping) result.replace(Regex("\\s+"), " ").trim() else result
    }

    /**
     * Falls back to this when a message has no usable text/plain part (see [parseBody]) — used
     * for both the list preview and the plain-text detail view, so this has to produce actual
     * readable text, not tag-soup.
     */
    private fun stripHtml(html: String?): String? = html
        ?.let { extractReadableText(it).first }
        ?.replace(Regex("\\s+"), " ")
        ?.trim()

    /**
     * A small, deliberately non-exhaustive entity table — just the ones common enough in real
     * email HTML (typographic quotes/dashes, &nbsp;, the XML-predefined five) that leaving them
     * encoded would read as noise in a plain-text preview — plus generic numeric/hex entities.
     */
    private fun decodeHtmlEntities(text: String): String = text
        .replace(Regex("&nbsp;", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("&(?:rsquo|#8217|#x2019);", RegexOption.IGNORE_CASE), "’")
        .replace(Regex("&(?:lsquo|#8216|#x2018);", RegexOption.IGNORE_CASE), "‘")
        .replace(Regex("&(?:rdquo|#8221|#x201d);", RegexOption.IGNORE_CASE), "”")
        .replace(Regex("&(?:ldquo|#8220|#x201c);", RegexOption.IGNORE_CASE), "“")
        .replace(Regex("&(?:mdash|#8212|#x2014);", RegexOption.IGNORE_CASE), "—")
        .replace(Regex("&(?:ndash|#8211|#x2013);", RegexOption.IGNORE_CASE), "–")
        .replace(Regex("&(?:hellip|#8230|#x2026);", RegexOption.IGNORE_CASE), "…")
        .replace(Regex("&(?:apos|#39|#x27);", RegexOption.IGNORE_CASE), "'")
        .replace(Regex("&quot;", RegexOption.IGNORE_CASE), "\"")
        .replace(Regex("&lt;", RegexOption.IGNORE_CASE), "<")
        .replace(Regex("&gt;", RegexOption.IGNORE_CASE), ">")
        // Generic numeric entities not covered above — decoded last so none of the specific
        // replacements re-match text a numeric decode just produced.
        .replace(Regex("&#x([0-9a-fA-F]+);")) { m -> m.groupValues[1].toIntOrNull(16)?.let { runCatching { String(Character.toChars(it)) }.getOrNull() } ?: m.value }
        .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.let { runCatching { String(Character.toChars(it)) }.getOrNull() } ?: m.value }
        // &amp; last of all — decoding it earlier could turn e.g. "&amp;lt;" into "&lt;" and then
        // have that wrongly decoded a second time by the &lt; rule above.
        .replace(Regex("&amp;", RegexOption.IGNORE_CASE), "&")

    private companion object {
        val NOT_DELETED = FlagTerm(Flags(Flags.Flag.DELETED), false)
        const val BODY_TEXT_MAX_CHARS = 20_000
        const val BODY_HTML_MAX_CHARS = 200_000
        const val BODY_PREVIEW_CHARS = 140
        // Combined raw-byte budget for inline (cid:) images embedded per message — bounds how
        // much a single sync can inflate one row's stored HTML (~1.4x after base64 encoding).
        // Base64 inflates this by a third, and it's stored inside bodyHtml alongside the HTML
        // (≤ BODY_HTML_MAX_CHARS) and plain text — the whole row has to stay under Android's
        // ~2 MB CursorWindow or SQLite can't read it back at all.
        const val MAX_INLINE_IMAGES_TOTAL_BYTES = 900 * 1024L
        // Safety valve independent of the user's configured sync window (which can be "All
        // mail") — the previous hardcoded initial-sync limit, kept as an upper bound rather than
        // removed outright.
        const val MAX_INITIAL_SYNC_MESSAGES = 50
        // Same reasoning as MAX_INITIAL_SYNC_MESSAGES — a server search is explicit and
        // user-initiated, but still shouldn't be able to pull an unbounded number of full
        // message bodies from a broad query on a large mailbox.
        const val SERVER_SEARCH_LIMIT = 50
    }
}
