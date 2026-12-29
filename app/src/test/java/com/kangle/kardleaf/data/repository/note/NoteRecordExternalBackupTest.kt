package com.kangle.kardleaf.data.repository.note

import com.kangle.kardleaf.data.repository.MarkorPasswordRequired
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class NoteRecordExternalBackupTest {
    @Test
    fun lockedHistoryDoesNotBlockOtherNotesOrPermitOverwritingCiphertext() {
        val records = LockedRecords()
        val locked = "history/a.json"
        val readable = listOf(locked, "history/b.json", "remarks/a.json").mapNotNull { path ->
            records.read(path) { if (path == locked) throw MarkorPasswordRequired() else path }
        }
        assertEquals(listOf("history/b.json", "remarks/a.json"), readable)
        readable.forEach(records::requireWritable)
        assertTrue(records.any)
        assertThrows(IllegalStateException::class.java) { records.requireWritable(locked) }
        val unlocked = LockedRecords()
        assertEquals("restored", unlocked.read(locked) { "restored" })
        unlocked.requireWritable(locked)
    }

    @Test
    fun ordinaryReadErrorsStillAbortTheImport() {
        assertThrows(IOException::class.java) {
            LockedRecords().read("remarks/a.json") { throw IOException("unavailable") }
        }
    }

    @Test
    fun committedFileIsOutsideTemporaryCleanupAndFailedLoadsInvalidateSignature() {
        // Source boundary check; real SAF rename/IO fault injection still requires Android.
        val relative = Path.of("src/main/java/com/kangle/kardleaf/data/repository/note/NoteRecordExternalBackup.kt")
        val source = listOf(relative, Path.of("app").resolve(relative)).first(Files::exists).toFile().readText()
        val publish = source.substringAfter("private fun writeSafely(").substringBefore("private fun deleteRecordFile(")
        val cleanup = publish.indexOf("temp.delete()")
        assertTrue(cleanup >= 0)
        assertTrue(publish.indexOf("throw error", cleanup) < publish.indexOf("onExternalWrite()"))
        assertTrue(publish.indexOf("throw error", cleanup) < publish.indexOf("current?.delete()"))
        assertTrue(publish.indexOf("throw error", cleanup) < publish.indexOf("KardLeafLog.d("))
        val load = source.substringAfter("private suspend fun loadFromExternalStoreLocked(")
            .substringBefore("private suspend fun replaceRoomCache(")
        assertTrue(load.substringAfter("catch (error: Exception)").contains("loadedSignature = null"))
    }

    @Test
    fun localPublicationDoesNotHideUnrelatedExternalChanges() {
        val loaded = mapOf("history/a.json" to 1, "remarks/b.json" to 2)
        val published = updatedRecordSignature(loaded, "history/a.json", 3)
        val external = mapOf("history/a.json" to 3, "remarks/b.json" to 4)

        assertEquals(mapOf("history/a.json" to 3, "remarks/b.json" to 2), published)
        assertNotEquals(external, published) // Refresh must still import the changed remark.
        assertEquals(1, loaded["history/a.json"]) // No mutation of the previous baseline.
    }

    @Test
    fun repeatedWritesMigrationAndDeletionTrackOnlyCommittedKeys() {
        val loaded = mapOf("history/old.json" to 1, "remarks/other.json" to 2)
        val migrated = updatedRecordSignature(
            updatedRecordSignature(loaded, "history/new.json", 3),
            "history/old.json",
            null,
        )
        val savedAgain = updatedRecordSignature(migrated, "history/new.json", 4)
        assertEquals(mapOf("history/new.json" to 4, "remarks/other.json" to 2), savedAgain)
        assertEquals(
            mapOf("remarks/other.json" to 2),
            updatedRecordSignature(savedAgain, "history/new.json", null),
        )
        assertNull(updatedRecordSignature<Int>(null, "history/new.json", 4))
        assertNull(updatedRecordSignature<Int>(null, "history/new.json", null))
    }
}
