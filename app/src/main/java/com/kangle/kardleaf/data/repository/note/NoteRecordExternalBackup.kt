package com.kangle.kardleaf.data.repository.note

import com.kangle.kardleaf.data.repository.MarkorPassword
import com.kangle.kardleaf.data.repository.MarkorPasswordRequired
import com.kangle.kardleaf.data.repository.isJenc
import android.content.Context
import android.os.SystemClock
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.kangle.kardleaf.data.database.AppDatabase
import com.kangle.kardleaf.data.database.NoteHistoryDao
import com.kangle.kardleaf.data.database.NoteHistoryEntity
import com.kangle.kardleaf.data.database.NoteRemarkDao
import com.kangle.kardleaf.data.database.NoteRemarkEntity
import com.kangle.kardleaf.data.utils.KardLeafLog
import com.kangle.kardleaf.data.utils.EditorBackTrace
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/**
 * `.KardLeaf/{remarks,history}` 是备注与历史版本的主数据，Room 仅为查询缓存。
 * 文件 IO 与 Room 缓存替换由同一 Mutex 串行。
 */
internal class NoteRecordExternalBackup(
    private val context: Context,
    private val database: AppDatabase,
    private val markor: MarkorPassword,
    private val notePassword: suspend (com.kangle.kardleaf.data.database.NoteEntity) -> String,
    private val historyDao: NoteHistoryDao,
    private val remarkDao: NoteRemarkDao,
    private val onExternalWrite: () -> Unit,
    private val externalRefreshPaused: () -> Boolean = { false },
) {
    private val gson = Gson()
    private val mutex = syncFileMutex

    @Volatile
    private var rootDir: DocumentFile? = null

    private val recordPasswords = mutableMapOf<String, String>()
    private var lockedRecords = LockedRecords()
    @Volatile private var loadedSignature: Map<String, FileSignature>? = null

    internal fun needsSyncReload() = loadedSignature == null && externalRefreshPaused()

    private data class FileSignature(
        val modifiedAtMs: Long,
        val length: Long,
    )

    private data class RemarkPayload(
        @field:SerializedName(value = "id", alternate = ["a"])
        val id: Long,
        @field:SerializedName(value = "content", alternate = ["b"])
        val content: String,
        @field:SerializedName(value = "createdAtMs", alternate = ["c"])
        val createdAtMs: Long,
        @field:SerializedName(value = "updatedAtMs", alternate = ["d"])
        val updatedAtMs: Long,
    )

    private data class RemarksFilePayload(
        @field:SerializedName(value = "version", alternate = ["a"])
        val version: Int = FILE_VERSION,
        @field:SerializedName(value = "noteId", alternate = ["b"])
        val noteId: String,
        @field:SerializedName(value = "remarks", alternate = ["c"])
        val remarks: List<RemarkPayload>,
    )

    private data class HistoryVersionPayload(
        @field:SerializedName(value = "id", alternate = ["a"])
        val id: Long,
        @field:SerializedName(value = "title", alternate = ["b"])
        val title: String,
        @field:SerializedName(value = "content", alternate = ["c"])
        val content: String,
        @field:SerializedName(value = "savedAtMs", alternate = ["d"])
        val savedAtMs: Long,
    )

    private data class HistoryFilePayload(
        @field:SerializedName(value = "version", alternate = ["a"])
        val version: Int = FILE_VERSION,
        @field:SerializedName(value = "noteId", alternate = ["b"])
        val noteId: String,
        @field:SerializedName(value = "versions", alternate = ["c"])
        val versions: List<HistoryVersionPayload>,
    )

    fun onRootChanged(root: DocumentFile?) {
        rootDir = root
        recordPasswords.clear()
        lockedRecords = LockedRecords()
        loadedSignature = null
    }

    suspend fun loadFromExternalStore(fromSync: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock { loadFromExternalStoreLocked(fromSync) }
        }

    internal suspend fun withSyncFileAccess(applying: Boolean, block: suspend () -> Unit) = mutex.withLock {
        try { block() } finally { if (applying) loadedSignature = null }
    }

    suspend fun refreshFromExternalIfChanged(requireAll: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (snapshotSignature() != loadedSignature || (requireAll && lockedRecords.any)) {
                    if (!loadFromExternalStoreLocked()) return@withLock false
                }
                !requireAll || !lockedRecords.any
            }
        }

    suspend fun syncRemarks(vararg noteIds: String?) =
        withContext(Dispatchers.IO) {
            syncFromRoom(noteIds) { syncRemarksFile(it) }
        }

    suspend fun syncHistory(vararg noteIds: String?) =
        withContext(Dispatchers.IO) {
            syncFromRoom(noteIds) { syncHistoryFile(it) }
        }

    // Publish records while both versions of the note still exist. A retry may
    // find one record already rekeyed and the other still under the old path.
    suspend fun convertRecords(key: String, historyId: String?, remarkId: String?, password: String?) {
        syncFromRoom(arrayOf(key)) {
            if (historyId != null) writeHistoryFile(key, historyDao.getHistoryList(historyId), historyId, password)
            if (remarkId != null) writeRemarksFile(key, remarkDao.getRemarksList(remarkId), remarkId, password)
        }
    }

    suspend fun forgetRemovedPasswords() = mutex.withLock {
        recordPasswords.entries.removeAll { !markor.accepts(it.value) }
        loadedSignature = null
    }

    suspend fun syncFullFromRoom() =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(!externalRefreshPaused()) { "同步尚未完成，历史和备注文件未修改" }
                check(!lockedRecords.any && loadedSignature != null) { "请先读取并解锁历史和备注，再进行全量写回" }
                try {
                    writeFullSnapshot(historyDao.getAllHistory(), remarkDao.getAllRemarks())
                    loadedSignature = snapshotSignature()
                } catch (error: Exception) {
                    loadedSignature = null
                    runCatching { loadFromExternalStoreLocked() }
                    throw error
                }
            }
        }

    private suspend fun syncFromRoom(
        noteIds: Array<out String?>,
        sync: suspend (String) -> Unit,
    ) {
        val ids = noteIds.filterNotNull().filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return
        val startedAt = SystemClock.elapsedRealtime()
        val trace = coroutineContext[EditorBackTrace]
        trace?.mark("recordDispatch")
        mutex.withLock {
            trace?.mark("recordLock")
            // Publication invalidates this snapshot. Once reloaded, note indexing need not block record writes.
            check(!needsSyncReload()) { "同步尚未完成，历史和备注文件未修改" }
            try {
                ids.forEach { sync(it) }
                // Each successful publication updates only its own signature. Scanning here
                // is expensive and would acknowledge unrelated external edits without loading them.
                KardLeafLog.d(TAG, "record sync count=${ids.size} elapsed=${SystemClock.elapsedRealtime() - startedAt}ms")
            } catch (error: Exception) {
                loadedSignature = null
                runCatching { loadFromExternalStoreLocked() }
                throw error
            }
        }
    }

    private suspend fun loadFromExternalStoreLocked(fromSync: Boolean = false): Boolean {
        if (!fromSync && externalRefreshPaused()) return false
        val root = rootDir ?: return false
        return try {
            val dirs = if (fromSync) {
                strictChildren(root).firstOrNull { it.name == BACKUP_DIR_NAME }?.let(::strictChildren).orEmpty()
            } else {
                recoverInterruptedWrites(resolveDir(REMARKS_DIR_NAME, create = false))
                recoverInterruptedWrites(resolveDir(HISTORY_DIR_NAME, create = false))
                null
            }
            fun files(name: String) = dirs?.let { children ->
                children.firstOrNull { it.name == name }?.let(::strictChildren) ?: emptyArray()
            }
            recordPasswords.clear()
            val locks = LockedRecords()
            val histories = readAllHistory(files(HISTORY_DIR_NAME), locks)
            val remarks = readAllRemarks(files(REMARKS_DIR_NAME), locks)
            validateUniqueIds(histories.map { it.id }, "history")
            validateUniqueIds(remarks.map { it.id }, "remarks")
            replaceRoomCache(histories, remarks)
            lockedRecords = locks
            loadedSignature = snapshotSignature()
            removeLegacyMarker()
            true
        } catch (error: Exception) {
            loadedSignature = null
            if (error is kotlinx.coroutines.CancellationException) throw error
            KardLeafLog.e(TAG, "External record store load failed root=${root.uri}", error)
            false
        }
    }

    private suspend fun replaceRoomCache(
        histories: List<NoteHistoryEntity>,
        remarks: List<NoteRemarkEntity>,
    ) {
        database.withTransaction {
            historyDao.deleteAll()
            remarkDao.deleteAll()
            if (histories.isNotEmpty()) historyDao.insertAll(histories)
            if (remarks.isNotEmpty()) remarkDao.insertAll(remarks)
        }
    }

    private suspend fun syncRemarksFile(noteId: String) {
        val remarks = remarkDao.getRemarksList(noteId)
        if (remarks.isEmpty()) {
            deleteRecordFile(REMARKS_DIR_NAME, noteId)
            return
        }
        writeRemarksFile(noteId, remarks)
    }

    private suspend fun syncHistoryFile(noteId: String) {
        val history = historyDao.getHistoryList(noteId)
        coroutineContext[EditorBackTrace]?.mark("historyQuery")
        if (history.isEmpty()) {
            deleteRecordFile(HISTORY_DIR_NAME, noteId)
            return
        }
        writeHistoryFile(noteId, history)
    }

    private suspend fun writeFullSnapshot(
        histories: List<NoteHistoryEntity>,
        remarks: List<NoteRemarkEntity>,
    ) {
        val remarksByNote = remarks.groupBy { it.noteId }
        val historyByNote = histories.groupBy { it.noteId }
        remarksByNote.forEach { (noteId, records) -> writeRemarksFile(noteId, records) }
        historyByNote.forEach { (noteId, records) -> writeHistoryFile(noteId, records) }
        pruneStaleFiles(resolveDir(REMARKS_DIR_NAME, create = false), remarksByNote.keys)
        pruneStaleFiles(resolveDir(HISTORY_DIR_NAME, create = false), historyByNote.keys)
    }

    private suspend fun writeRemarksFile(
        noteId: String,
        remarks: List<NoteRemarkEntity>,
        sourceId: String? = null,
        password: String? = null,
    ) {
        val payload =
            RemarksFilePayload(
                noteId = noteId,
                remarks = remarks.map { RemarkPayload(it.id, it.content, it.createdAtMs, it.updatedAtMs) },
            )
        writeJsonFile(REMARKS_DIR_NAME, noteId, payload, sourceId, password)
    }

    private suspend fun writeHistoryFile(
        noteId: String,
        history: List<NoteHistoryEntity>,
        sourceId: String? = null,
        password: String? = null,
    ) {
        val payload =
            HistoryFilePayload(
                noteId = noteId,
                versions = history.map { HistoryVersionPayload(it.id, it.title, it.content, it.savedAtMs) },
            )
        writeJsonFile(HISTORY_DIR_NAME, noteId, payload, sourceId, password)
    }

    private suspend fun writeJsonFile(
        subDirName: String,
        noteId: String,
        payload: Any,
        sourceId: String?,
        conversionPassword: String?,
    ) {
        val trace = coroutineContext[EditorBackTrace]
        val dir = resolveDir(subDirName, create = true) ?: throw IOException("Cannot create $subDirName")
        trace?.mark("recordDir")
        val fileName = backupFileName(noteId)
        val path = "$subDirName/$fileName"
        if (sourceId == null && loadedSignature == null && path !in recordPasswords) {
            // The store may be waiting for another password. Never replace unread ciphertext.
            dir.findFile(fileName)?.let { readRecord(it, subDirName) }
        }
        lockedRecords.requireWritable(path)
        if (sourceId == noteId && recordPasswords[path] == conversionPassword) return
        val password = when {
            sourceId != null -> conversionPassword
            path in recordPasswords -> recordPasswords.getValue(path)
            else -> {
                val note = database.noteDao().getNoteShellByRecordKey(noteId)
                if (noteId.isJenc() || note?.filePath?.isJenc() == true) notePassword(checkNotNull(note)) else null
            }
        }
        trace?.mark("recordCheck")
        val bytes = gson.toJson(payload).toByteArray(Charsets.UTF_8)
        val output = if (password != null) markor.encrypt(bytes, password) else bytes
        if (sourceId != null && sourceId != noteId) {
            // Move the old payload first so a crash never leaves duplicate record IDs.
            // Until publication, its embedded noteId still points to the source.
            val oldName = backupFileName(sourceId)
            lockedRecords.requireWritable("$subDirName/$oldName")
            dir.findFile(oldName)?.let { old ->
                check(dir.findFile(fileName) == null && old.renameTo(fileName)) { "历史或备注目标冲突" }
            }
            recordPasswords.remove("$subDirName/$oldName")
            loadedSignature = updatedRecordSignature(loadedSignature, "$subDirName/$oldName", null)
        }
        trace?.mark("recordEncode")
        val published = writeSafely(dir, fileName, output, trace)
        if (password == null) recordPasswords.remove(path) else recordPasswords[path] = password
        loadedSignature = updatedRecordSignature(
            loadedSignature,
            "$subDirName/$fileName",
            FileSignature(published.lastModified(), published.length()),
        )
    }

    private fun removeLegacyMarker() {
        try {
            val dir = resolveBackupRoot(create = false) ?: return
            val marker = "records.json"
            dir.listFiles().forEach { file ->
                val name = file.name
                if ((name == marker || name == backupName(marker)) && file.isFile) {
                    if (file.delete()) onExternalWrite()
                    else KardLeafLog.w(TAG, "Could not remove obsolete record marker")
                }
            }
        } catch (error: Exception) {
            KardLeafLog.w(TAG, "Could not remove obsolete record marker", error)
        }
    }

    private fun writeSafely(
        dir: DocumentFile,
        fileName: String,
        bytes: ByteArray,
        trace: EditorBackTrace?,
    ): DocumentFile {
        val startedAt = SystemClock.elapsedRealtime()
        require(bytes.size <= MAX_JSON_FILE_BYTES) { "$fileName is too large" }
        recoverFile(dir, fileName)
        trace?.mark("recordRecovery")
        val temp =
            dir.createFile(BINARY_MIME, ".$fileName.${UUID.randomUUID()}$TEMP_FILE_SUFFIX")
                ?: throw IOException("Cannot create temporary file for $fileName")
        val backupName = backupName(fileName)
        val preparedAt = SystemClock.elapsedRealtime()
        trace?.mark("createTemp")
        val writtenAt: Long
        val verifiedAt: Long
        val current: DocumentFile?
        try {
            context.contentResolver.openOutputStream(temp.uri, "wt")?.use { it.write(bytes) }
                ?: throw IOException("Cannot open temporary file for $fileName")
            writtenAt = SystemClock.elapsedRealtime()
            trace?.mark("writeTemp")
            if (!readBytes(temp).contentEquals(bytes)) throw IOException("Temporary file verification failed for $fileName")
            verifiedAt = SystemClock.elapsedRealtime()
            trace?.mark("verifyTemp")

            val staleBackup = dir.findFile(backupName)?.takeIf { it.isFile }
            if (staleBackup != null && !staleBackup.delete()) throw IOException("Cannot remove stale backup for $fileName")
            trace?.mark("checkBackup")
            current = dir.findFile(fileName)?.takeIf { it.isFile }
            trace?.mark("findRecord")
            if (current != null && !current.renameTo(backupName)) throw IOException("Cannot back up $fileName")
            trace?.mark("renameBackup")
            if (!temp.renameTo(fileName)) {
                current?.renameTo(fileName)
                throw IOException("Cannot publish $fileName")
            }
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
        // temp now names the committed file. Post-publication failures must never delete it.
        trace?.mark("publishRecord")
        current?.delete()
        trace?.mark("deleteBackup")
        onExternalWrite()
        KardLeafLog.d(
            TAG,
            "record publish bytes=${bytes.size} prepare=${preparedAt - startedAt}ms " +
                "write=${writtenAt - preparedAt}ms verify=${verifiedAt - writtenAt}ms " +
                "publish=${SystemClock.elapsedRealtime() - verifiedAt}ms total=${SystemClock.elapsedRealtime() - startedAt}ms",
        )
        return temp
    }

    private fun deleteRecordFile(
        subDirName: String,
        noteId: String,
    ) {
        val fileName = backupFileName(noteId)
        lockedRecords.requireWritable("$subDirName/$fileName")
        val dir = resolveDir(subDirName, create = false)
        if (dir != null) {
            recoverFile(dir, fileName)
            val file = dir.findFile(fileName)?.takeIf { it.isFile }
            if (file != null) {
                if (!file.delete()) throw IOException("Cannot delete $subDirName/$fileName")
                onExternalWrite()
            }
        }
        recordPasswords.remove("$subDirName/$fileName")
        loadedSignature = updatedRecordSignature(loadedSignature, "$subDirName/$fileName", null)
    }

    private fun pruneStaleFiles(
        dir: DocumentFile?,
        liveNoteIds: Set<String>,
    ) {
        if (dir == null) return
        recoverInterruptedWrites(dir)
        val expected = liveNoteIds.mapTo(mutableSetOf()) { backupFileName(it) }
        dir.listFiles().forEach { child ->
            val name = child.name ?: return@forEach
            if (child.isFile && name.endsWith(JSON_SUFFIX) && name !in expected) {
                if (!child.delete()) throw IOException("Cannot prune ${dir.name}/$name")
                onExternalWrite()
            }
        }
    }

    private fun readRecord(file: DocumentFile, dir: String, locks: LockedRecords = lockedRecords): String? {
        val bytes = readBytes(file)
        return when (String(bytes, 0, minOf(4, bytes.size), Charsets.US_ASCII)) {
            "U001", "V001" -> {
                val path = "$dir/${file.name}"
                val opened = locks.read(path) { markor.open(bytes) } ?: return null
                recordPasswords[path] = opened.password
                opened.bytes.decodeToString()
            }
            else -> bytes.decodeToString()
        }
    }

    private fun readAllRemarks(files: Array<DocumentFile>?, locks: LockedRecords): List<NoteRemarkEntity> {
        return (files ?: resolveDir(REMARKS_DIR_NAME, create = false)?.listFiles() ?: return emptyList())
            .filter { (files != null || it.isFile) && it.name.orEmpty().endsWith(JSON_SUFFIX) }
            .sortedBy { it.name }
            .flatMap { file ->
                val payload =
                    gson.fromJson(readRecord(file, REMARKS_DIR_NAME, locks) ?: return@flatMap emptyList(), RemarksFilePayload::class.java)
                        ?: throw IOException("Invalid remarks file ${file.name}")
                require(payload.version == FILE_VERSION) { "Unsupported remarks version ${payload.version}" }
                require(payload.noteId.isNotBlank()) { "Blank noteId in ${file.name}" }
                payload.remarks.map {
                    require(it.id > 0L) { "Invalid remark id in ${file.name}" }
                    NoteRemarkEntity(it.id, payload.noteId, it.content, it.createdAtMs, it.updatedAtMs)
                }
            }
    }

    private fun readAllHistory(files: Array<DocumentFile>?, locks: LockedRecords): List<NoteHistoryEntity> {
        return (files ?: resolveDir(HISTORY_DIR_NAME, create = false)?.listFiles() ?: return emptyList())
            .filter { (files != null || it.isFile) && it.name.orEmpty().endsWith(JSON_SUFFIX) }
            .sortedBy { it.name }
            .flatMap { file ->
                val payload =
                    gson.fromJson(readRecord(file, HISTORY_DIR_NAME, locks) ?: return@flatMap emptyList(), HistoryFilePayload::class.java)
                        ?: throw IOException("Invalid history file ${file.name}")
                require(payload.version == FILE_VERSION) { "Unsupported history version ${payload.version}" }
                require(payload.noteId.isNotBlank()) { "Blank noteId in ${file.name}" }
                payload.versions.map {
                    require(it.id > 0L) { "Invalid history id in ${file.name}" }
                    NoteHistoryEntity(it.id, payload.noteId, it.title, it.content, it.savedAtMs)
                }
            }
    }

    private fun strictChildren(dir: DocumentFile): Array<DocumentFile> {
        val uri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(dir.uri, android.provider.DocumentsContract.getDocumentId(dir.uri))
        val projection = arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        return (context.contentResolver.query(uri, projection, null, null, null) ?: throw IOException("Record directory unavailable")).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val child = android.provider.DocumentsContract.buildDocumentUriUsingTree(dir.uri, cursor.getString(0))
                    val file = DocumentFile.fromSingleUri(context, child) ?: throw IOException("Record file unavailable")
                    require(file.name != null) { "Record metadata unavailable" }
                    add(file)
                }
            }.toTypedArray()
        }
    }

    private fun validateUniqueIds(
        ids: List<Long>,
        label: String,
    ) {
        require(ids.size == ids.toSet().size) { "Duplicate $label ids in external store" }
    }

    private fun readBytes(file: DocumentFile): ByteArray {
        val declaredLength = file.length()
        require(declaredLength in 0..MAX_JSON_FILE_BYTES.toLong()) { "${file.name} is too large" }
        val input = context.contentResolver.openInputStream(file.uri) ?: throw IOException("Cannot read ${file.name}")
        return input.use { stream ->
            val output = ByteArrayOutputStream(declaredLength.coerceAtMost(64 * 1024L).toInt())
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_JSON_FILE_BYTES) { "${file.name} is too large" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun recoverInterruptedWrites(dir: DocumentFile?) {
        if (dir == null) return
        val children = dir.listFiles()
        children.filter { it.isFile && it.name.orEmpty().endsWith(TEMP_FILE_SUFFIX) }.forEach { it.delete() }
        children.filter { it.isFile && it.name.orEmpty().endsWith(BACKUP_FILE_SUFFIX) }.forEach { backup ->
            val name = backup.name.orEmpty()
            val finalName = name.removePrefix(".").removeSuffix(BACKUP_FILE_SUFFIX)
            if (dir.findFile(finalName)?.isFile == true) {
                backup.delete()
            } else {
                backup.renameTo(finalName)
            }
        }
    }

    private fun recoverFile(
        dir: DocumentFile,
        fileName: String,
    ) {
        val backup = dir.findFile(backupName(fileName))?.takeIf { it.isFile } ?: return
        if (dir.findFile(fileName)?.isFile == true) {
            backup.delete()
        } else {
            backup.renameTo(fileName)
        }
    }

    private fun snapshotSignature(): Map<String, FileSignature> {
        val result = linkedMapOf<String, FileSignature>()
        val appDir = resolveBackupRoot(create = false) ?: return result
        listOf(REMARKS_DIR_NAME, HISTORY_DIR_NAME).forEach { dirName ->
            appDir.findFile(dirName)?.takeIf { it.isDirectory }?.listFiles()
                ?.filter { it.isFile && it.name.orEmpty().endsWith(JSON_SUFFIX) }
                ?.forEach { file ->
                    result["$dirName/${file.name}"] = FileSignature(file.lastModified(), file.length())
                }
        }
        return result
    }

    private fun resolveBackupRoot(create: Boolean): DocumentFile? {
        val root = rootDir ?: return null
        return root.findFile(BACKUP_DIR_NAME)?.takeIf { it.isDirectory }
            ?: if (create) root.createDirectory(BACKUP_DIR_NAME) else null
    }

    private fun resolveDir(
        name: String,
        create: Boolean,
    ): DocumentFile? {
        val backupRoot = resolveBackupRoot(create) ?: return null
        return backupRoot.findFile(name)?.takeIf { it.isDirectory }
            ?: if (create) backupRoot.createDirectory(name) else null
    }

    private fun backupFileName(noteId: String): String = noteRecordBackupFileName(noteId)

    private fun backupName(fileName: String) = ".$fileName$BACKUP_FILE_SUFFIX"

    private fun md5Hex(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        private val syncFileMutex = Mutex()
        const val TAG = "NoteRecordExternalBackup"
        const val FILE_VERSION = 1
        const val BACKUP_DIR_NAME = ".KardLeaf"
        const val REMARKS_DIR_NAME = "remarks"
        const val HISTORY_DIR_NAME = "history"
        const val JSON_SUFFIX = ".json"
        const val TEMP_FILE_SUFFIX = ".kardleaf-sync-tmp"
        const val BACKUP_FILE_SUFFIX = ".kardleaf-record-bak"
        const val BINARY_MIME = "application/octet-stream"
        const val MAX_JSON_FILE_BYTES = 64 * 1024 * 1024
    }
}

/** Locked files stay on disk and out of the readable Room snapshot. */
internal class LockedRecords {
    private val paths = mutableSetOf<String>()
    val any get() = paths.isNotEmpty()

    fun <T> read(path: String, open: () -> T): T? = try {
        open()
    } catch (_: MarkorPasswordRequired) {
        paths += path
        null
    }

    fun requireWritable(path: String) {
        check(path !in paths) { "请先解锁这篇笔记的历史或备注" }
    }
}

/** Never turn an unloaded store into a loaded one, or acknowledge untouched external files. */
internal fun <T : Any> updatedRecordSignature(
    loaded: Map<String, T>?,
    key: String,
    signature: T?,
): Map<String, T>? = loaded?.toMutableMap()?.apply {
    if (signature == null) remove(key) else put(key, signature)
}

internal fun noteRecordBackupFileName(noteId: String): String {
        val sanitized =
            buildString {
                noteId.forEach { ch -> append(if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_') }
            }.trim('_').take(40)
        val hash = java.security.MessageDigest.getInstance("MD5").digest(noteId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(8)
        return if (sanitized.isEmpty()) "$hash.json" else "$sanitized-$hash.json"
    }
