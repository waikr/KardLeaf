package com.kangle.kardleaf.ui

import com.kangle.kardleaf.BuildConfig
import com.kangle.kardleaf.data.repository.FolderLock
import com.kangle.kardleaf.data.repository.PrefsManager.HomeBottomToolbarItemId
import com.kangle.kardleaf.data.utils.KardLeafLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTreePickerTest {
    @Test
    fun privacyAllowsNotesButNotSubfolders() {
        val privacy = MainViewModel.NoteFilter.Label(FolderLock.PRIVATE_FOLDER)
        val category = MainViewModel.NoteFilter.Label(".encrypted-日记")
        assertTrue(!homeBottomToolbarItemAvailable(HomeBottomToolbarItemId.NEW_FOLDER, privacy))
        assertTrue(homeBottomToolbarItemAvailable(HomeBottomToolbarItemId.NEW_NOTE, privacy))
        assertTrue(homeBottomToolbarItemAvailable(HomeBottomToolbarItemId.NEW_FOLDER, category))
    }

    @Test
    fun folderPagerKeepsProtectedSiblingsInSavedOrder() {
        val order = listOf("生活/普通", "生活/.hidden-日记", "生活/.encrypted-财务")
        KardLeafLog.setUserLoggingEnabled(false)
        val pages = try {
            buildFolderPagerPages(
                labels = order.reversed() + "生活/.encrypted-财务/六月",
                currentFilter = MainViewModel.NoteFilter.Label("生活/.encrypted-财务"),
                savedOrderFor = { parent -> if (parent == "生活") order else emptyList() },
            )
        } finally {
            KardLeafLog.setUserLoggingEnabled(BuildConfig.KARDLEAF_DEV_VARIANT)
        }
        assertEquals(order, pages.map { it.path })
        assertEquals(listOf("普通", "日记", "财务"), pages.map { it.name })
    }

    @Test
    fun prefixedFolderKeepsIdAndDisplaysItsOriginalName() {
        val nodes = buildFileTreePickerFolderNodes(listOf("生活/.hidden-日记/五月", "生活/日记", "生活/.encrypted-日记/六月"))
        assertEquals(3, nodes.count { it.label == "日记" })
        assertEquals("生活/.encrypted-日记", nodes.single { it.label == "六月" }.parentId)
        val diary = nodes.single { it.id == "生活/.hidden-日记" }
        assertEquals("生活", diary.parentId)
        assertEquals(diary.id, nodes.single { it.label == "五月" }.parentId)
    }

    @Test
    fun parentNavigationUsesThePhysicalParent() {
        assertEquals("", navigationParentFolderPath(".hidden-日记"))
        assertEquals("生活", navigationParentFolderPath("生活/.hidden-日记"))
        assertEquals("生活/.hidden-日记", navigationParentFolderPath("生活/.hidden-日记/五月"))
    }

    @Test
    fun buildsSortedTreeWithMissingFolderAncestors() {
        val nodes = buildFileTreePickerFolderNodes(
            listOf("Work/2026/Reports", "Work/2026/Plans", "Archive"),
        )

        assertEquals(
            listOf("Archive", "Work", "Work/2026", "Work/2026/Plans", "Work/2026/Reports"),
            nodes.map { it.id },
        )
        assertEquals(listOf(0, 0, 1, 2, 2), nodes.map { it.depth })
        assertEquals("Work", nodes[2].parentId)
        assertTrue(nodes.first { it.id == "Work" }.hasChildren)
    }
}
