package com.coursework.unifiedmail.domain.folders

import com.coursework.unifiedmail.data.local.FolderEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderTreeTest {

    private fun folder(fullName: String, parentFullName: String? = null) = FolderEntity(
        id = fullName,
        accountId = "acct-1",
        fullName = fullName,
        displayName = fullName.substringAfterLast('/'),
        parentFullName = parentFullName,
    )

    @Test
    fun `top-level folders have no children by default`() {
        val tree = FolderTree.build(listOf(folder("INBOX"), folder("Sent")))

        assertEquals(2, tree.size)
        assertEquals(0, tree[0].depth)
        assertEquals(emptyList<Any>(), tree[0].children)
    }

    @Test
    fun `nested folders attach under their parent at increasing depth`() {
        val tree = FolderTree.build(
            listOf(
                folder("Work"),
                folder("Work/Projects", parentFullName = "Work"),
                folder("Work/Projects/2024", parentFullName = "Work/Projects"),
            ),
        )

        assertEquals(1, tree.size)
        val work = tree.single()
        assertEquals("Work", work.folder.fullName)
        assertEquals(0, work.depth)

        val projects = work.children.single()
        assertEquals("Work/Projects", projects.folder.fullName)
        assertEquals(1, projects.depth)

        val year = projects.children.single()
        assertEquals("Work/Projects/2024", year.folder.fullName)
        assertEquals(2, year.depth)
    }

    @Test
    fun `a folder referencing a parent that was filtered out of sync falls back to top-level`() {
        // e.g. Gmail's "[Gmail]" container doesn't hold messages so never gets synced itself.
        val tree = FolderTree.build(listOf(folder("[Gmail]/Sent Mail", parentFullName = "[Gmail]")))

        assertEquals(1, tree.size)
        assertEquals("[Gmail]/Sent Mail", tree.single().folder.fullName)
        assertEquals(0, tree.single().depth)
    }

    @Test
    fun `flattenVisible skips a collapsed node's subtree but keeps the node itself`() {
        val tree = FolderTree.build(
            listOf(folder("Work"), folder("Work/Projects", parentFullName = "Work")),
        )

        val expanded = FolderTree.flattenVisible(tree, collapsedFullNames = emptySet())
        assertEquals(listOf("Work", "Work/Projects"), expanded.map { it.folder.fullName })

        val collapsed = FolderTree.flattenVisible(tree, collapsedFullNames = setOf("Work"))
        assertEquals(listOf("Work"), collapsed.map { it.folder.fullName })
    }

    @Test
    fun `resolveSpecialFolders prefers the account's configured folder over the name heuristic`() {
        val folders = listOf(folder("Deleted Items"), folder("My Archive"), folder("Junk Email"))

        val resolved = FolderTree.resolveSpecialFolders(
            folders,
            trashFolderFullName = "Deleted Items",
            archiveFolderFullName = null,
            spamFolderFullName = null,
        )

        assertEquals(listOf("Deleted Items", "My Archive", "Junk Email"), resolved.map { it.fullName })
    }

    @Test
    fun `resolveSpecialFolders never returns more than one folder per kind`() {
        // Two folders both look like "Sent"/"Spam" — a plain "contains" heuristic over every
        // folder would previously surface both; this must pick a single winner per kind.
        val folders = listOf(folder("Spam"), folder("Junk"), folder("Archive"))

        val resolved = FolderTree.resolveSpecialFolders(
            folders,
            trashFolderFullName = null,
            archiveFolderFullName = null,
            spamFolderFullName = null,
        )

        assertEquals(listOf("Archive", "Spam"), resolved.map { it.fullName })
    }

    @Test
    fun `commonFolders lists the default folders first, then the account's special ones`() {
        val folders = listOf(
            folder("Work"),
            folder("Trash"),
            folder("Drafts"),
            folder("INBOX"),
            folder("Sent"),
        )

        val common = FolderTree.commonFolders(folders)

        assertEquals(listOf("INBOX", "Sent", "Drafts", "Trash"), common.map { it.fullName })
    }

    @Test
    fun `commonFolders picks one folder per kind and skips kinds the account doesn't have`() {
        // "Sent" and "Sent Items" both match the sent heuristic — only one may be a shortcut,
        // and there's no Drafts/Outbox/Archive/Spam here to surface at all.
        val folders = listOf(folder("INBOX"), folder("Sent"), folder("Sent Items"))

        val common = FolderTree.commonFolders(folders)

        assertEquals(listOf("INBOX", "Sent"), common.map { it.fullName })
    }

    @Test
    fun `commonFolders prefers the account's configured Sent folder over the name heuristic`() {
        // Two folders both look like "Sent" — without an explicit override, the heuristic would
        // win on whichever happens to come first; the account's own Settings choice must win
        // regardless of list order, same as trash/archive/spam already do.
        val folders = listOf(folder("INBOX"), folder("Sent Items"), folder("Sent"))

        val common = FolderTree.commonFolders(folders, sentFolderFullName = "Sent Items")

        assertEquals(listOf("INBOX", "Sent Items"), common.map { it.fullName })
    }

    @Test
    fun `resolveSpecialFolders returns nothing for kinds with no configured folder and no name match`() {
        val folders = listOf(folder("Work"))

        val resolved = FolderTree.resolveSpecialFolders(folders, null, null, null)

        assertEquals(emptyList<String>(), resolved.map { it.fullName })
    }

    private val gmailLike = listOf(
        folder("INBOX"),
        folder("[Gmail]/Sent Mail", parentFullName = "[Gmail]"),
        folder("[Gmail]", parentFullName = null),
        folder("Projects"),
        folder("Projects/Sent", parentFullName = "Projects"),
        folder("Projects/Client/Archive", parentFullName = "Projects/Client"),
        folder("Projects/Client", parentFullName = "Projects"),
    )

    @Test
    fun `autoDetect uses the first full-name match, like MailRepository`() {
        assertEquals("[Gmail]/Sent Mail", FolderTree.autoDetect(gmailLike, SpecialFolderKind.SENT)?.fullName)
        assertEquals("Projects/Client/Archive", FolderTree.autoDetect(gmailLike, SpecialFolderKind.ARCHIVE)?.fullName)
        assertEquals(null, FolderTree.autoDetect(gmailLike, SpecialFolderKind.SPAM))
        assertEquals("Junk E-mail", FolderTree.autoDetect(listOf(folder("Junk E-mail")), SpecialFolderKind.SPAM)?.fullName)
        assertEquals("Deleted Items", FolderTree.autoDetect(listOf(folder("Deleted Items")), SpecialFolderKind.TRASH)?.fullName)
    }

    @Test
    fun `pathLabel disambiguates folders with the same display name`() {
        val projectsSent = gmailLike.first { it.fullName == "Projects/Sent" }
        assertEquals("Projects › Sent", FolderTree.pathLabel(projectsSent, gmailLike))
        val deep = gmailLike.first { it.fullName == "Projects/Client/Archive" }
        assertEquals("Projects › Client › Archive", FolderTree.pathLabel(deep, gmailLike))
        assertEquals("INBOX", FolderTree.pathLabel(gmailLike.first(), gmailLike))
    }

    @Test
    fun `ancestorFullNames stops at a missing parent and survives a cycle`() {
        val orphan = folder("Gone/Child", parentFullName = "Gone")
        assertEquals(emptyList<String>(), FolderTree.ancestorFullNames(orphan, listOf(orphan)))

        val a = folder("A", parentFullName = "B")
        val b = folder("B", parentFullName = "A")
        assertEquals(listOf("B"), FolderTree.ancestorFullNames(a, listOf(a, b)))
    }

    @Test
    fun `initiallyCollapsed collapses parents except the selection's ancestors`() {
        val collapsed = FolderTree.initiallyCollapsed(gmailLike, listOf("Projects/Client/Archive"))
        assertEquals(setOf("[Gmail]"), collapsed)

        val nothingSelected = FolderTree.initiallyCollapsed(gmailLike, emptyList())
        assertEquals(setOf("[Gmail]", "Projects", "Projects/Client"), nothingSelected)
    }

    @Test
    fun `collapsed tree still shows the selected folder`() {
        val collapsed = FolderTree.initiallyCollapsed(gmailLike, listOf("Projects/Client/Archive"))
        val visible = FolderTree.flattenVisible(FolderTree.build(gmailLike), collapsed).map { it.folder.fullName }
        assertEquals(true, "Projects/Client/Archive" in visible)
        assertEquals(false, "[Gmail]/Sent Mail" in visible)
    }
}
