package com.kangle.kardleaf.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderLockTest {
    @Test
    fun privateFolderIsAlwaysEncryptedAndSeparateFromUserCategories() {
        val root = ".KardLeaf/encrypted"
        assertEquals(root, FolderLock.PRIVATE_FOLDER)
        assertEquals("隐私", FolderLock.displayName(root))
        assertEquals("隐私/日记.md.jenc", FolderLock.displayPath("$root/日记.md.jenc"))
        assertNull(FolderLock.destination(root))
        assertFalse(FolderLock.canRelocate(root, ".encrypted-日记"))
        assertFalse(FolderLock.isPrivateSubfolder(FolderLock.parent("$root/日记.md.jenc")))
        assertTrue(FolderLock.isPrivateSubfolder(FolderLock.parent("$root/外部/子目录/日记.md")))
        assertFalse(FolderLock.isPrivateSubfolder(".encrypted-日记/子目录"))
        assertFalse(FolderLock.canCreateLabel(root))
        assertFalse(FolderLock.canCreateLabel("$root/子分类"))
        assertFalse(FolderLock.canRelocate("工作", "$root/工作"))
        assertTrue(FolderLock.canCreateLabel(".encrypted-日记/子分类"))
        for (path in listOf(root, "$root/子目录")) {
            assertTrue(FolderLock.inPrivateFolder(path))
            assertFalse(FolderLock.canAccess("$path/日记.md.jenc", false))
            assertTrue(FolderLock.canAccess("$path/日记.md.jenc", true))
            assertEquals(root, FolderLock.encryptionRoot(path))
            assertEquals("日记.md.jenc", FolderLock.targetName(path, "日记.md"))
            assertEquals("日记.md.jenc", FolderLock.targetName(path, "日记.md.jenc"))
            assertFalse(FolderLock.independentlyEncrypted("$path/日记.md.jenc"))
        }
        for (path in listOf("encrypted", ".KardLeaf/encrypted-old", ".KardLeaf/history")) {
            assertFalse(FolderLock.contains(path))
        }
        assertEquals(".encrypted-日记", FolderLock.encryptionRoot(".encrypted-日记"))
    }

    @Test
    fun bothStrategiesInheritWithoutChangingChildNamesOrAccessOnDisk() {
        for (strategy in FolderProtection.entries) {
            for (original in listOf("财务", "私人/财务")) {
                val root = requireNotNull(FolderLock.destination(original, strategy = strategy))
                val child = "$root/2026年/一月"
                assertEquals(strategy, FolderLock.protection(root))
                assertEquals(strategy, FolderLock.protection(child))
                assertEquals("$original/2026年/一月", FolderLock.displayPath(child))
                assertEquals(strategy.prefix + "新名", FolderLock.renamedLeaf(root, "新名"))
                assertEquals("新名", FolderLock.renamedLeaf(child, "新名"))
                assertEquals(original, FolderLock.destination(root))
                assertNull(FolderLock.destination(child))
                assertFalse(FolderLock.canAccess("$child/账单.md.jenc", false))
                assertTrue(FolderLock.canAccess("$child/账单.md.jenc", true))
                assertEquals(if (strategy == FolderProtection.Encrypted) root else null, FolderLock.encryptionRoot(child))
            }
        }
    }

    @Test
    fun encryptedTargetsUseCompoundSuffixOnceAndKeepIndependentEncryption() {
        val folder = "账目/.encrypted-财务/2026"
        assertEquals(".encrypted-财务", FolderLock.destination("财务", strategy = FolderProtection.Encrypted))
        assertEquals("账单.md.jenc", FolderLock.targetName(folder, "账单.md"))
        assertEquals("账单.txt.jenc", FolderLock.targetName(folder, "账单.txt"))
        assertEquals(".md.jenc", FolderLock.targetName(folder, ".md"))
        for (target in listOf(folder, ".hidden-财务", "财务")) {
            assertEquals("账单.md.jenc", FolderLock.targetName(target, "账单.md.jenc"))
        }
        assertEquals("普通.md", FolderLock.targetName(".hidden-财务/子目录", "普通.md"))
        assertNull(FolderLock.encryptionRoot("工作/a.encrypted-b/记录"))
        assertEquals("工作/.ENCRYPTED-b", FolderLock.encryptionRoot("工作/.ENCRYPTED-b/记录"))
        assertFalse(FolderLock.contains(".config/.encrypted/.hidden"))
        assertFalse(FolderLock.contains("工作/独立.md.jenc"))
    }

    @Test
    fun onlyIndependentFilesGetAKeyAndAllowSingleDecryption() {
        for (parent in listOf("", "工作/", "工作/项目/", ".hidden-生活/资料/")) {
            assertFalse(FolderLock.independentlyEncrypted("${parent}日记.md"))
            assertTrue(FolderLock.independentlyEncrypted("${parent}日记.md.jenc"))
        }
        val root = "工作/.encrypted-项目"
        assertTrue(FolderLock.isRoot(root))
        assertFalse(FolderLock.isRoot("$root/子分类"))
        assertFalse(FolderLock.independentlyEncrypted("$root/日记.md.jenc"))
        assertFalse(FolderLock.independentlyEncrypted("$root/子分类/2026/日记.txt.jenc"))
    }

    @Test
    fun movesIntoProtectedParentsAreAllowedButRenamesCannotRemoveOrSwitchStrategy() {
        assertTrue(FolderLock.canRelocate("资料", ".encrypted-财务/资料"))
        assertTrue(FolderLock.canRelocate(".hidden-生活", ".hidden-日常"))
        assertTrue(FolderLock.canRelocate("家/.encrypted-财务", "家/.encrypted-账本"))
        assertFalse(FolderLock.canRelocate(".encrypted-财务", "财务"))
        assertFalse(FolderLock.canRelocate("普通", ".encrypted-普通"))
        assertFalse(FolderLock.canRelocate(".hidden-财务", ".encrypted-财务"))
        assertFalse(FolderLock.canRelocate(".encrypted-财务/资料", "资料"))
        assertFalse(FolderLock.canRelocate(".encrypted-财务/资料", ".encrypted-财务/.hidden-资料"))
    }

    @Test
    fun interruptedRemovalNeverIncludesNewEncryptedFiles() {
        val folder = "工作/.encrypted-财务"
        val source = "$folder/2026/一月.md.jenc"
        val batch = MarkorBatch("vault", folder, false, setOf(source))
        assertTrue(batch.includes(source))
        assertFalse(batch.includes("$folder/2026/二月.md.jenc"))
        assertFalse(batch.includes(source.removeSuffix(".jenc")))
    }

    @Test
    fun lockAndRemoveKeepOriginalParentAndRestoreName() {
        for (path in listOf("日记", "生活/日记", "工作/2026/五月 记录", "A/b_100%")) {
            val hidden = requireNotNull(FolderLock.destination(path))
            assertTrue(FolderLock.isRoot(hidden))
            assertEquals(path, FolderLock.destination(hidden))
            assertEquals(FolderLock.parent(path), FolderLock.parent(hidden))
            assertEquals(path, FolderLock.displayPath(hidden))
            assertEquals(path.count { it == '/' }, hidden.count { it == '/' })
            assertTrue(isValidFolderRelocation(path, hidden))
            assertTrue(isValidFolderRelocation(hidden, path))
            assertEquals("$hidden/子类/a.md", remapTreePath("$path/子类/a.md", path, hidden))
        }
        assertEquals(".hidden-日记", FolderLock.destination("日记"))
        assertEquals("生活/.hidden-日记", FolderLock.destination("生活/日记"))
        assertEquals("生活/.hidden-账单", FolderLock.destination("生活/账单"))
    }

    @Test
    fun descendantsInheritTheLockWithoutNesting() {
        assertTrue(FolderLock.isRoot("生活/.HIDDEN-日记"))
        assertFalse(FolderLock.isRoot(".hidden-日记/五月"))
        assertFalse(FolderLock.isRoot(".hidden-日记/.hidden-五月"))
        assertNull(FolderLock.destination(".hidden-日记/五月"))
        assertNull(FolderLock.destination(".hidden-日记/.hidden-五月"))
        assertNull(FolderLock.destination(".hidden-"))
        assertEquals("生活/日记/五月", FolderLock.displayPath("生活/.hidden-日记/五月"))
        assertEquals(".hidden-日记/五月/Archived", FolderLock.archivePath(".hidden-日记/五月"))
        assertEquals(".KardLeaf/Archive", FolderLock.archivePath("普通目录"))
    }

    @Test
    fun globalArchiveKeepsItsOwnFolderEvenWhenAnotherArchiveHasTheSameName() {
        val folders = listOf("工作", "生活/.hidden-日记", "工作/.hidden-记录")
        assertEquals("工作", FolderLock.globalArchiveFolder(folders) { FolderLock.contains(it) })
        assertEquals("工作", FolderLock.globalArchiveFolder(folders.reversed()) { FolderLock.contains(it) })
        assertEquals("", FolderLock.globalArchiveFolder(folders) { true })
        assertEquals("", FolderLock.globalArchiveFolder(null) { false })
    }

    @Test
    fun denyNestedAndReservedMoves() {
        listOf("", "/", "../a", "a//b", "a/.", "x/.hidden", ".KardLeaf/history",
            "a/.hidden-b/c", ".hidden-a/.hidden-b", "a\\b").forEach {
            assertNull(it, FolderLock.destination(it))
        }
    }

    @Test
    fun onlyPrefixesAtFolderBoundariesRequireAuthentication() {
        listOf(".hidden-a/b/c.md", "生活/.hidden-日记", "x/.hidden-b/c.md", "x\\.HIDDEN-b", "/.hidden-b/").forEach {
            assertFalse(FolderLock.canAccess(it, false))
            assertTrue(FolderLock.canAccess(it, true))
        }
        listOf("private/a", "x/.private2/日记", "x/abc.hidden-a/b", "A/.hidden").forEach {
            assertTrue(FolderLock.canAccess(it, false))
        }
    }

    @Test
    fun systemAndCustomTrashFoldersAreReserved() {
        assertNull(FolderLock.destination("Trash"))
        assertNull(FolderLock.destination("生活/Archived"))
        assertNull(FolderLock.destination("回收站/日记", "回收站"))
        assertNull(FolderLock.destination("日记", ".hidden-回收站"))
        assertEquals(".hidden-Trashcan", FolderLock.destination("Trashcan"))
    }

    @Test
    fun timeoutBoundary() {
        assertFalse(FolderLock.expired(100, 60_099))
        assertTrue(FolderLock.expired(100, 60_100))
    }

    @Test
    fun independentPinUsesSaltAndRejectsWrongOrMalformedValues() {
        val hash = FolderPin.create("0123")
        assertTrue(FolderPin.matches("0123", hash))
        assertFalse(FolderPin.matches("0124", hash))
        assertFalse(FolderPin.matches("0123", "oops"))
        assertNotEquals(hash, FolderPin.create("0123"))
    }
}
