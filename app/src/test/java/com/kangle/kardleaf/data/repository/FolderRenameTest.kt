package com.kangle.kardleaf.data.repository

import com.kangle.kardleaf.data.database.NoteEntity
import com.kangle.kardleaf.ui.normalizeObsidianTarget
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderRenameTest {
    @Test
    fun conversionCoversBareNamesAndQualifiedTargetsInBothDirections() {
        val note = NoteEntity(
            filePath = "Work/Plan.md", fileName = "Plan.md", folder = "Work", title = "Plan",
            contentPreview = "", content = "", lastModifiedMs = 1, color = 0,
            isPinned = false, isArchived = false, isTrashed = false,
        )
        for (suffix in listOf(".md", ".txt")) {
            val plain = note.copy(fileName = "Plan$suffix", filePath = "Work/Plan$suffix")
            val encrypted = plain.copy(fileName = "${plain.fileName}.jenc", filePath = "${plain.filePath}.jenc")
            for ((before, after) in listOf(plain to encrypted, encrypted to plain)) {
                val targets = before.renamedWikilinkTargets(after.filePath, after.fileName, after.title)
                    .map(::normalizeObsidianTarget).toSet()
                val base = if (suffix == ".md") "plan" else "plan.txt"
                assertEquals(setOf("plan", base, "work/$base", "plan$suffix.jenc", "work/plan$suffix.jenc"), targets)
            }
        }
    }

    @Test
    fun detectsCaseOnlyFolderRenames() {
        assertTrue(isCaseOnlyFolderRename("test", "Test"))
        assertFalse(isCaseOnlyFolderRename("test", "test"))
        assertFalse(isCaseOnlyFolderRename("test", "Test2"))
    }

    @Test
    fun remapsOnlyTheRenamedSubtree() {
        assertEquals("Projects New/note.md", remapTreePath("Projects/note.md", "Projects", "Projects New"))
        assertEquals(
            "Archive/Projects/Ideas/note.md",
            remapTreePath("Projects/Ideas/note.md", "Projects", "Archive/Projects"),
        )
        assertEquals("Other/note.md", remapTreePath("Other/note.md", "Projects", "Projects New"))
    }

    @Test
    fun validatesFolderMovesWithoutAllowingCyclesOrCrossParentRename() {
        assertTrue(isValidFolderRelocation("Projects/Ideas", "Archive/Ideas"))
        assertTrue(isValidFolderRelocation("Projects/Ideas", "Ideas"))
        assertTrue(isValidFolderRelocation("Projects/Ideas", "Projects/Renamed"))
        assertFalse(isValidFolderRelocation("Projects", "Projects"))
        assertFalse(isValidFolderRelocation("Projects", "Projects/Ideas/Projects"))
        assertFalse(isValidFolderRelocation("Projects/Ideas", "Archive/Renamed"))
    }

    @Test
    fun resolvesRootAndNestedFileMovePaths() {
        assertEquals("Archive/root.md", resolveFileTreeMovePath("root.md", "Archive"))
        assertEquals("Published/note.md", resolveFileTreeMovePath("Drafts/2026/note.md", "Published"))
        assertEquals("note.md", resolveFileTreeMovePath("Drafts/note.md", ""))
        assertEquals(null, resolveFileTreeMovePath("Drafts/note.md", "Drafts"))
    }
}
