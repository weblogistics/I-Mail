package com.coursework.unifiedmail.domain.folders

import com.coursework.unifiedmail.data.local.FolderEntity

/** The per-account folders with an explicit Settings override (AccountEntity.*FolderFullName). */
enum class SpecialFolderKind(private val needles: List<String>) {
    SENT(listOf("sent")),
    TRASH(listOf("trash", "deleted")),
    ARCHIVE(listOf("archive")),
    SPAM(listOf("spam", "junk"));

    /** Mirrors MailRepository's find*FolderKey fallback: a case-insensitive match on the server full name. */
    fun matches(fullName: String): Boolean = needles.any { fullName.contains(it, ignoreCase = true) }
}

data class FolderTreeNode(
    val folder: FolderEntity,
    val children: List<FolderTreeNode>,
    val depth: Int,
)

/**
 * Builds a folder hierarchy from a flat list, purely from `FolderEntity.parentFullName` (derived
 * at sync time from the server's own hierarchy delimiter — see MailRepository.parentFullName) —
 * no Room/Android dependency, same as ConversationThreading, so this is plain-JUnit-testable.
 */
object FolderTree {

    fun build(folders: List<FolderEntity>): List<FolderTreeNode> {
        // A folder can reference a parent that was itself filtered out of the synced list (e.g.
        // Gmail's "[Gmail]" container doesn't hold messages, so ImapClientImpl.fetchFolders never
        // returns it, but "[Gmail]/Sent Mail" still names it as a parent) — treat that case as
        // top-level rather than silently dropping the folder from the tree.
        val knownFullNames = folders.map { it.fullName }.toSet()
        val byParent = folders.groupBy { folder -> folder.parentFullName?.takeIf { it in knownFullNames } }

        fun buildLevel(parentFullName: String?, depth: Int): List<FolderTreeNode> =
            byParent[parentFullName].orEmpty()
                .sortedWith(compareBy({ defaultFolderRank(it) }, { it.displayName.lowercase() }))
                .map { folder -> FolderTreeNode(folder, buildLevel(folder.fullName, depth + 1), depth) }

        return buildLevel(null, 0)
    }

    /**
     * Inbox/Sent/Drafts/Outbox first, in that order, then everything else alphabetically — these
     * are the folders someone actually checks constantly, so they shouldn't be buried wherever
     * they happen to fall alphabetically (e.g. "Archive" sorting ahead of "Inbox").
     */
    private fun defaultFolderRank(folder: FolderEntity): Int {
        val name = folder.displayName
        return when {
            folder.fullName.equals("INBOX", ignoreCase = true) -> 0
            name.contains("sent", ignoreCase = true) -> 1
            name.contains("draft", ignoreCase = true) -> 2
            name.contains("outbox", ignoreCase = true) -> 3
            else -> 4
        }
    }

    /**
     * The folders worth pulling out above the full tree as shortcuts: Inbox/Sent/Drafts/Outbox
     * (the same set [defaultFolderRank] ranks first) followed by the account's
     * Trash/Archive/Spam as [resolveSpecialFolders] resolves them. At most one folder per kind
     * for the same reason resolveSpecialFolders is careful about it — a bare "name contains
     * sent" match over every folder can hit several lookalikes. [sentFolderFullName] is an
     * explicit override (an account's own Settings choice, same as the other three) that wins
     * over the "contains sent" heuristic when set.
     */
    fun commonFolders(
        folders: List<FolderEntity>,
        trashFolderFullName: String? = null,
        archiveFolderFullName: String? = null,
        spamFolderFullName: String? = null,
        sentFolderFullName: String? = null,
    ): List<FolderEntity> {
        val defaults = listOfNotNull(
            folders.firstOrNull { it.fullName.equals("INBOX", ignoreCase = true) },
            resolveFolder(folders, sentFolderFullName) { it.displayName.contains("sent", ignoreCase = true) },
            folders.firstOrNull { it.displayName.contains("draft", ignoreCase = true) },
            folders.firstOrNull { it.displayName.contains("outbox", ignoreCase = true) },
        )
        val special = resolveSpecialFolders(folders, trashFolderFullName, archiveFolderFullName, spamFolderFullName)
        return (defaults + special).distinctBy { it.id }
    }

    /** Depth-first flattening for a LazyColumn, skipping a node's subtree while it's collapsed. */
    fun flattenVisible(nodes: List<FolderTreeNode>, collapsedFullNames: Set<String>): List<FolderTreeNode> =
        nodes.flatMap { node ->
            val subtree = if (node.folder.fullName in collapsedFullNames) emptyList() else flattenVisible(node.children, collapsedFullNames)
            listOf(node) + subtree
        }

    /**
     * The account's actual Trash/Archive/Spam folders, for a "special folders" section — its own
     * explicit Settings choice always wins; a kind left at "auto-detect" (null) falls back to the
     * single best name match, using the same heuristic as MailRepository's own
     * findTrashFolderKey/findArchiveFolderKey/findSpamFolderKey, so this list agrees with what
     * Move-to-Trash/Archive actually do. Deliberately picks at most ONE folder per kind — matching
     * every folder that merely contains "sent"/"spam"/etc previously flooded this section with
     * lookalikes (two "Sent", two "Spam", an unrelated folder that happened to match).
     */
    fun resolveSpecialFolders(
        folders: List<FolderEntity>,
        trashFolderFullName: String?,
        archiveFolderFullName: String?,
        spamFolderFullName: String?,
    ): List<FolderEntity> = listOfNotNull(
        resolveFolder(folders, trashFolderFullName) { it.fullName.contains("trash", ignoreCase = true) || it.fullName.contains("deleted", ignoreCase = true) },
        resolveFolder(folders, archiveFolderFullName) { it.fullName.contains("archive", ignoreCase = true) },
        resolveFolder(folders, spamFolderFullName) { it.fullName.contains("spam", ignoreCase = true) || it.fullName.contains("junk", ignoreCase = true) },
    ).distinctBy { it.id }

    /**
     * What "Auto-detect" actually resolves to for [kind] — the exact same full-name heuristic as
     * MailRepository's findSentFolderKey/findTrashFolderKey/findArchiveFolderKey/findSpamFolderKey
     * (first match in the account's folder order), so the folder picker can show the user which
     * folder auto-detect will really use instead of leaving it a guess.
     */
    fun autoDetect(folders: List<FolderEntity>, kind: SpecialFolderKind): FolderEntity? =
        folders.firstOrNull { kind.matches(it.fullName) }

    /** Full names of [folder]'s ancestors, nearest first — stops at a parent missing from [folders] (see [build]) and guards against a cyclic parent chain. */
    fun ancestorFullNames(folder: FolderEntity, folders: List<FolderEntity>): List<String> {
        val byFullName = folders.associateBy { it.fullName }
        val result = mutableListOf<String>()
        var parent = folder.parentFullName?.let { byFullName[it] }
        while (parent != null && parent.fullName !in result && parent.fullName != folder.fullName) {
            result += parent.fullName
            parent = parent.parentFullName?.let { byFullName[it] }
        }
        return result
    }

    /** "Parent › Child › Folder" display path — unambiguous where two folders share a display name (e.g. two "Sent"s under different parents). */
    fun pathLabel(folder: FolderEntity, folders: List<FolderEntity>): String {
        val byFullName = folders.associateBy { it.fullName }
        val names = ancestorFullNames(folder, folders).reversed().mapNotNull { byFullName[it]?.displayName } + folder.displayName
        return names.joinToString(" › ")
    }

    /**
     * The initial collapsed set for a tree picker: every folder that has children starts collapsed
     * so a large mailbox opens compact, except the ancestors of [keepVisibleFullNames] (the current
     * selection, say), which start expanded so that folder is visible without hunting for it.
     */
    fun initiallyCollapsed(folders: List<FolderEntity>, keepVisibleFullNames: Collection<String>): Set<String> {
        val parents = folders.mapNotNull { it.parentFullName }.toSet()
        val byFullName = folders.associateBy { it.fullName }
        val keepOpen = keepVisibleFullNames
            .mapNotNull { byFullName[it] }
            .flatMap { ancestorFullNames(it, folders) }
            .toSet()
        return folders.map { it.fullName }.filter { it in parents && it !in keepOpen }.toSet()
    }

    /** Shared by [commonFolders] and [resolveSpecialFolders]: an explicit Settings choice always wins; null falls back to the name-based heuristic. */
    private fun resolveFolder(folders: List<FolderEntity>, configured: String?, heuristic: (FolderEntity) -> Boolean): FolderEntity? =
        configured?.let { name -> folders.firstOrNull { it.fullName == name } }
            ?: folders.firstOrNull(heuristic)
}
