package com.kangle.kardleaf.data.database

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class RoomSearchQueryPolicyTest {
    @Test
    fun noteSearchUsesFullContentLike() {
        val source = readSource("src/main/java/com/kangle/kardleaf/data/database/NoteDao.kt")

        assertTrue(source.contains("OR content LIKE '%' || :likeQuery || '%'"))
        assertTrue(source.contains("""ESCAPE '\'"""))
    }

    @Test
    fun titleOnlySearchUsesAContentShell() {
        val daoSource = readSource("src/main/java/com/kangle/kardleaf/data/database/NoteDao.kt")
        val repositorySource = readSource("src/main/java/com/kangle/kardleaf/data/repository/RoomNoteRepository.kt")

        assertTrue(daoSource.contains("fun getAllSearchableNoteShells(includePrivate: Boolean = false): Flow<List<NoteEntity>>"))
        assertTrue(daoSource.contains("'' AS content"))
        assertTrue(repositorySource.contains("options.matchTitle && !options.matchContent"))
        assertTrue(repositorySource.contains("noteDao.getAllSearchableNoteShells(unlocked)"))
    }

    @Test
    fun historySearchMatchesFullContentAndReturnsPreview() {
        val source = readSource("src/main/java/com/kangle/kardleaf/data/database/NoteHistoryDao.kt")

        assertTrue(source.contains("OR content LIKE '%' || :likeQuery || '%'"))
        assertTrue(source.contains("""ESCAPE '\'"""))
        assertTrue(source.contains("substr(content, 1, 200) AS content"))
    }

    @Test
    fun historySummaryDoesNotUseOrJoin() {
        val source = readSource("src/main/java/com/kangle/kardleaf/data/database/NoteHistoryDao.kt")

        assertFalse(source.contains(" OR n.recordId = h.noteId"))
        assertFalse(source.contains(" OR note_by_record.recordId = h.noteId"))
        assertTrue(source.contains("LEFT JOIN notes note_by_path ON note_by_path.filePath = h.noteId"))
        assertTrue(source.contains("LEFT JOIN notes note_by_record ON note_by_record.recordId = h.noteId"))
    }

    @Test
    fun lockedQueriesFilterBeforeReturningRows() {
        fun query(dao: String, method: String): String {
            val source = readSource("src/main/java/com/kangle/kardleaf/data/database/$dao.kt")
            val signature = "fun $method("
            assertTrue(method, signature in source)
            return source.substringBefore(signature).substringAfterLast("@Query(")
        }
        listOf(
            "getAllActiveNotes", "getAllNotesWithArchive", "getTrashedNotes", "getArchivedNotes",
            "getNotesByFolder", "getNotesByFolderRecursive", "getFavoriteNotes", "getNotesByYamlTag",
            "searchNoteMatches", "getAllSearchableNotes", "getAllSearchableNoteShells",
        ).forEach { method -> assertTrue(method, "FolderLock.VISIBLE_SQL" in query("NoteDao", method)) }
        listOf("getWidgetRecentNoteShells", "getWidgetNoteShellsByFolder").forEach { method ->
            assertTrue(method, "FolderLock.PUBLIC_FOLDER_SQL" in query("NoteDao", method).substringBefore("LIMIT"))
        }
        assertTrue("FolderLock.VISIBLE_SQL" in query("TaskDao", "observeMarkdownTaskSources"))
        assertTrue("FolderLock.VISIBLE_RECORD_SQL" in query("NoteHistoryDao", "searchHistoryPreview"))
        assertTrue("FolderLock.VISIBLE_RECORD_SQL" in query("NoteHistoryDao", "getHistoryNoteSummaries"))
        assertTrue("FolderLock.VISIBLE_RECORD_SQL" in query("NoteRemarkDao", "getRemarkNoteSummaries"))
    }

    private fun readSource(path: String): String {
        val candidates = listOf(Path.of(path), Path.of("app").resolve(path))
        return candidates.first(Files::exists).toFile().readText()
    }
}
