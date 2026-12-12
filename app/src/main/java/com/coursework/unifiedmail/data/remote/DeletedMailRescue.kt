package com.coursework.unifiedmail.data.remote

import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.search.AndTerm
import javax.mail.search.FlagTerm
import javax.mail.search.HeaderTerm

/**
 * Where messages another client marked \Deleted should end up — see [DeletedMailRescue]. Built by
 * MailRepository.trashRescueFor, which returns none for a folder this must not be applied to.
 */
data class TrashRescue(
    val trashFolderFullName: String,
    /** Any *other* trash-like folder (e.g. "Deleted Items" next to "Trash") — a copy there counts as already in the trash. */
    val otherTrashFolders: List<String> = emptyList(),
    /** Ordinary folders: a live copy in one of these means the message was filed there, not deleted. */
    val otherFolders: List<String> = emptyList(),
)

/**
 * IMAP has no real "delete": clients set \Deleted and, sooner or later, EXPUNGE. Desktop Outlook
 * commonly leaves out the second step, so a message deleted there stays in its folder, merely
 * marked. This finishes the job: each marked message ends up in Trash and leaves its folder.
 *
 * The rule throughout is that an original is only expunged once a copy is known to exist
 * elsewhere, and that any failure part-way leaves the original on the server.
 */
internal object DeletedMailRescue {
    private val MARKED_DELETED = FlagTerm(Flags(Flags.Flag.DELETED), true)
    private val NOT_DELETED = FlagTerm(Flags(Flags.Flag.DELETED), false)

    // Small enough that one COPY can't realistically outlast the read timeout, and that a
    // connection lost mid-way only affects this many messages.
    private const val COPY_BATCH_SIZE = 25

    // Up to this many messages are looked up with one SEARCH each; beyond it, listing the
    // folder's Message-IDs once is cheaper than a round trip per message.
    private const val MAX_INDIVIDUAL_SEARCHES = 5

    /** [source] must be open READ_WRITE. [exceptUid] is left alone (a message the caller is itself moving). Returns how many messages were cleared out of [source]. */
    fun run(store: IMAPStore, source: IMAPFolder, rescue: TrashRescue, exceptUid: Long? = null): Int {
        val marked = source.search(MARKED_DELETED).filter { exceptUid == null || source.getUID(it) != exceptUid }
        if (marked.isEmpty()) return 0
        source.fetch(marked.toTypedArray(), FetchProfile().apply { add(MESSAGE_ID) })

        val wanted = marked.mapNotNull { messageIdOf(it) }.toMutableSet()
        val alreadyElsewhere = mutableSetOf<String>()
        // Outlook often files its own copy in Trash before marking the original. A copy that's
        // itself marked there still counts: the user has emptied the trash since, so making a
        // fresh copy would bring back something they deleted twice.
        for (name in listOf(rescue.trashFolderFullName) + rescue.otherTrashFolders) {
            alreadyElsewhere += messageIdsPresent(store, name, wanted - alreadyElsewhere, liveOnly = false)
        }
        // Moving a message between folders leaves exactly the same marked original behind as
        // deleting it does. Only a live copy counts here — a marked one is on its way out too.
        for (name in rescue.otherFolders) {
            alreadyElsewhere += messageIdsPresent(store, name, wanted - alreadyElsewhere, liveOnly = true)
        }

        val (copied, notCopied) = marked.partition { messageIdOf(it) in alreadyElsewhere }
        for (batch in notCopied.chunked(COPY_BATCH_SIZE)) copyUnmarked(store, source, batch, rescue.trashFolderFullName)
        expungeOnly(store, source, copied + notCopied, exceptUid)
        return marked.size
    }

    /**
     * Expunges [messages] and nothing else. Plain EXPUNGE removes *every* marked message, which
     * could include one another client marked a moment ago that hasn't been rescued — so without
     * UIDPLUS (which can name the messages), this holds off if there is one. [messages] then just
     * stay marked, and so hidden, until the next sync clears them.
     */
    fun expungeOnly(store: IMAPStore, folder: IMAPFolder, messages: List<Message>, exceptUid: Long? = null) {
        if (messages.isEmpty()) return
        if (store.hasCapability("UIDPLUS")) {
            folder.expunge(messages.toTypedArray())
            return
        }
        val ours = messages.map { folder.getUID(it) }.toSet()
        val marked = folder.search(MARKED_DELETED).map { folder.getUID(it) }
        if (marked.all { it in ours && it != exceptUid }) folder.expunge()
    }

    /**
     * COPY preserves flags, so copying a message while it's marked would put an already-deleted
     * copy in Trash. The mark comes off first and goes back on only after the copy succeeded: if
     * anything fails in between, the worst case is the message reappearing in its folder.
     */
    private fun copyUnmarked(store: IMAPStore, source: IMAPFolder, batch: List<Message>, trashFolderFullName: String) {
        val messages = batch.toTypedArray()
        val deleted = Flags(Flags.Flag.DELETED)
        source.setFlags(messages, deleted, false)
        try {
            source.copyMessages(messages, store.getFolder(trashFolderFullName))
        } catch (e: Exception) {
            runCatching { source.setFlags(messages, deleted, true) }
            throw e
        }
        source.setFlags(messages, deleted, true)
    }

    /** Which of [wanted] exist in a folder. A folder that can't be read counts as having none, which errs towards keeping a copy in Trash. */
    private fun messageIdsPresent(store: IMAPStore, folderFullName: String, wanted: Set<String>, liveOnly: Boolean): Set<String> {
        if (wanted.isEmpty()) return emptySet()
        return runCatching {
            val folder = store.getFolder(folderFullName) as IMAPFolder
            folder.open(Folder.READ_ONLY)
            try {
                if (wanted.size <= MAX_INDIVIDUAL_SEARCHES) {
                    wanted.filter { id ->
                        val byId = HeaderTerm(MESSAGE_ID, id)
                        folder.search(if (liveOnly) AndTerm(byId, NOT_DELETED) else byId).isNotEmpty()
                    }.toSet()
                } else {
                    val messages = folder.messages
                    folder.fetch(
                        messages,
                        FetchProfile().apply {
                            add(MESSAGE_ID)
                            add(FetchProfile.Item.FLAGS)
                        },
                    )
                    messages.filter { !liveOnly || !it.isSet(Flags.Flag.DELETED) }
                        .mapNotNull { messageIdOf(it) }
                        .filter { it in wanted }
                        .toSet()
                }
            } finally {
                folder.close(false)
            }
        }.getOrDefault(emptySet())
    }

    private fun messageIdOf(message: Message): String? =
        message.getHeader(MESSAGE_ID)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private const val MESSAGE_ID = "Message-ID"
}
