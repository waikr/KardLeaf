package com.kangle.kardleaf.data.sync

import android.content.Context
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

internal class VaultFiles(
    private val context: Context,
    rootUri: String,
    private val root: DocumentFile,
    private val underscore: Boolean,
    private val descend: (String) -> Boolean = { true },
    private val checkpoint: () -> Unit = {},
    private val access: suspend (Boolean, suspend () -> Unit) -> Unit,
) : SyncFiles {
    private val resolver = context.contentResolver
    private val journal = journalFile(context, rootUri)
    private val recovery = File(context.noBackupFilesDir, "s3-recovery/${s3Hash(rootUri)}")
    private val gson = Gson()
    private val scanned = hashMapOf<String, DocumentFile>()
    // A provider can preserve both size and modification time when replacing a file.
    val writtenNames = mutableSetOf<String>()
    private data class Entry(val file: DocumentFile, val name: String, val size: Long, val time: Long, val directory: Boolean)
    private data class Publication(
        @field:SerializedName(value = "path", alternate = ["a"])
        val path: String,
        @field:SerializedName(value = "temporary", alternate = ["b"])
        val temporary: String,
        @field:SerializedName(value = "backup", alternate = ["c"])
        val backup: String,
    )

    private fun create(dir: DocumentFile, name: String, mime: String): DocumentFile {
        val uri = DocumentsContract.createDocument(resolver, dir.uri, mime, name) ?: error("无法创建同步文件或目录")
        val file = DocumentFile.fromSingleUri(context, uri) ?: error("新建文件无法访问")
        if (file.name != name) { file.delete(); error("存储提供方更改了文件名，已停止同步") }
        return file
    }

    private fun rename(file: DocumentFile, name: String): DocumentFile {
        // SingleDocumentFile.renameTo/createDirectory are unsupported; use SAF directly, retaining the returned URI.
        val uri = DocumentsContract.renameDocument(resolver, file.uri, name) ?: error("存储提供方不支持安全重命名")
        return (DocumentFile.fromSingleUri(context, uri) ?: error("重命名后的文件无法访问")).also {
            check(it.name == name) { "存储提供方更改了目标文件名，已停止同步" }
        }
    }

    private fun children(dir: DocumentFile, scanning: Boolean = false): List<Entry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root.uri, DocumentsContract.getDocumentId(dir.uri))
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        return (resolver.query(uri, projection, null, null, null) ?: error("无法完整扫描笔记库，请检查目录权限")).use { cursor ->
            require(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                cursor.extras.getString(DocumentsContract.EXTRA_ERROR) == null) { "笔记库目录尚未完整加载" }
            val items = mutableListOf<Entry>()
            val names = hashSetOf<String>()
            while (cursor.moveToNext()) {
                if (scanning) checkpoint()
                val name = cursor.getString(1) ?: error("目录项缺少名称")
                require(names.add(name)) { "笔记库有重复文件名" }
                val childUri = DocumentsContract.buildDocumentUriUsingTree(root.uri, cursor.getString(0))
                val file = DocumentFile.fromSingleUri(context, childUri) ?: error("目录项无法访问")
                items += Entry(file, name, if (cursor.isNull(3)) -1 else cursor.getLong(3),
                    if (cursor.isNull(4)) 0 else cursor.getLong(4), (cursor.getString(2) ?: error("无法识别文件类型")) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
            items
        }
    }

    private fun find(path: String): DocumentFile? {
        SyncPaths.validate(path)
        var current = root
        for (segment in path.removeSuffix("/").split('/')) {
            current = children(current).firstOrNull { it.name == segment }?.file ?: return null
        }
        return current
    }

    private fun parent(path: String, create: Boolean): DocumentFile? {
        var current = root
        for (segment in path.removeSuffix("/").split('/').dropLast(1)) {
            val entry = children(current).firstOrNull { it.name == segment }
            current = if (entry == null) {
                if (!create) return null
                create(current, segment, DocumentsContract.Document.MIME_TYPE_DIR)
            } else {
                require(entry.directory) { "同步路径与已有文件冲突" }
                entry.file
            }
        }
        return current
    }

    private val accessMutex = Mutex()

    private suspend fun <T> locked(apply: Boolean = false, block: suspend () -> T): T = accessMutex.withLock {
        var result: Result<T>? = null
        access(apply) {
            if (apply && requiresRecovery()) recover()
            result = Result.success(block())
        }
        checkNotNull(result).getOrThrow()
    }

    suspend fun saveConfiguration(filename: String, json: String) = locked {
        checkpoint()
        check(!requiresRecovery())
        val folder = children(root).firstOrNull { it.name.equals(".KardLeaf", true) }?.name ?: ".KardLeaf"
        val path = "$folder/$filename"
        val previous = state(path)
        val temp = File.createTempFile("settings-", ".json", context.cacheDir)
        try {
            temp.writeText(json)
            val hash = temp.digest()
            if (previous == null || snapshot(path, null, previous) != hash) apply(path, temp, previous, hash)
        } finally {
            temp.delete()
        }
    }

    suspend fun backupTo(
        directory: DocumentFile,
        canRead: (String) -> Boolean,
        progress: ((VaultExportProgress) -> Unit)? = null,
    ) = locked {
        checkpoint()
        check(!requiresRecovery())
        fun location(file: DocumentFile) = SyncLocation.document(
            checkNotNull(file.uri.authority), DocumentsContract.getDocumentId(file.uri),
        )
        require(!location(root).contains(location(directory))) { "请选择笔记库以外的文件夹" }
        // Retain the directory listings for manual export so counting needs no second SAF scan.
        val listings = mutableMapOf<String, List<Entry>>()
        var total = 0
        var completed = 0
        suspend fun countFiles(dir: DocumentFile, prefix: String) {
            val entries = children(dir, scanning = true)
            listings[prefix] = entries
            for (entry in entries) {
                currentCoroutineContext().ensureActive()
                require('/' !in entry.name)
                val path = prefix + entry.name
                if (!SyncPaths.included(path, underscore = true)) continue
                check(canRead(path)) { "请先解锁隐私仓库" }
                if (entry.directory) countFiles(entry.file, "$path/") else total++
            }
        }
        if (progress != null) {
            countFiles(root, "")
            progress(VaultExportProgress(0, total))
        }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.ROOT).format(java.util.Date())
        val name = "${root.name ?: "KardLeaf"}-$stamp"
        val output = create(directory, ".kl-${UUID.randomUUID()}.tmp", DocumentsContract.Document.MIME_TYPE_DIR)
        try {
            val job = currentCoroutineContext()
            val buffer = ByteArray(64 * 1024)
            var lastReport = 0L
            suspend fun copyTree(dir: DocumentFile, target: DocumentFile, prefix: String) {
                for (entry in listings.remove(prefix) ?: children(dir)) {
                    currentCoroutineContext().ensureActive()
                    checkpoint()
                    require('/' !in entry.name)
                    val path = prefix + entry.name
                    if (!SyncPaths.included(path, underscore = true)) continue
                    check(canRead(path)) { "请先解锁隐私仓库" }
                    if (entry.directory) {
                        val child = create(target, entry.name, DocumentsContract.Document.MIME_TYPE_DIR)
                        copyTree(entry.file, child, "$path/")
                    } else {
                        val file = create(target, entry.name, "application/octet-stream")
                        checkNotNull(resolver.openOutputStream(file.uri, "wt")).use { stream ->
                            copyVaultFile(path, entry.size, stream, buffer, onWritten = { bytes ->
                                job.ensureActive()
                                if (progress != null && monotonicMs() - lastReport >= 100) {
                                    checkpoint()
                                    lastReport = monotonicMs()
                                    progress(VaultExportProgress(completed, total, bytes, entry.size))
                                }
                            }) { checkNotNull(resolver.openInputStream(entry.file.uri)) }
                        }
                        completed++
                        progress?.invoke(VaultExportProgress(completed, total))
                    }
                }
            }
            copyTree(root, output, "")
            job.ensureActive()
            checkpoint()
            rename(output, name)
        } catch (failure: Throwable) {
            runCatching { output.delete() }
            throw failure
        }
    }

    override suspend fun list() = locked { Inventory(scan()) }
    override suspend fun stat(key: String, directory: Boolean) = locked { state(key) }
    override suspend fun read(key: String, target: File, expected: SyncStat) = locked { snapshot(key, target, expected); Unit }
    override suspend fun checksum(key: String, expected: SyncStat, temp: File): String = locked { snapshot(key, null, expected) }
    // apply() checks again under the journal lock, including immediately before publication.
    override suspend fun prepareWrite(key: String, expected: SyncStat?, size: Long) = Unit
    override suspend fun write(key: String, source: File, modified: Long, expected: SyncStat?) = locked(true) {
        writtenNames += key.substringAfterLast('/')
        apply(key, source, expected, source.digest())
        state(key)?.takeIf { !it.directory && it.size == source.length() } ?: error("写入后本地文件异常")
    }

    override suspend fun mkdir(key: String) = locked(true) {
        require(state(key) == null && SyncPaths.included(key, underscore)) { "本地目录已变化" }
        create(parent(key, true) ?: error("无法找到父目录"), key.substringAfterLast('/'), DocumentsContract.Document.MIME_TYPE_DIR)
        Unit
    }

    override suspend fun delete(key: String, expected: SyncStat) = locked(true) { apply(key, null, expected) }

    override suspend fun move(old: String, key: String, expected: SyncStat) = locked(true) {
        writtenNames += key.substringAfterLast('/')
        if (old.substringBeforeLast('/', "") == key.substringBeforeLast('/', "")) {
            renameWithinFolder(old, key, expected)
        } else {
            val temp = File.createTempFile("move-", ".part", context.cacheDir)
            try {
                snapshot(old, temp, expected)
                apply(key, temp, null, temp.digest())
                val written = checkNotNull(state(key))
                apply(old, null, expected)
                written
            } finally { temp.delete() }
        }
    }

    private suspend fun scan(): Map<String, SyncStat> {
        val result = linkedMapOf<String, SyncStat>()
        scanned.clear()
        val pathRoot = if (root.uri.authority == "com.android.externalstorage.documents")
            DocumentsContract.getDocumentId(root.uri).trimEnd('/') else null
        suspend fun walk(dir: DocumentFile, prefix: String) {
            currentCoroutineContext().ensureActive()
            checkpoint()
            for (entry in children(dir, scanning = true)) {
                checkpoint()
                val path = prefix + entry.name
                if (!SyncPaths.included(path, underscore)) continue
                require('/' !in entry.name) { "目录项名称无效" }
                if (!entry.directory) SyncPaths.checkConversion(path)
                result[path] = metadata(entry)
                if (entry.directory) {
                    if (descend(path)) walk(entry.file, "$path/")
                } else if (pathRoot != null && DocumentsContract.getDocumentId(entry.file.uri) == "$pathRoot/$path") {
                    // Only path-based documents stay bound to their scanned location after moves.
                    scanned[path] = entry.file
                }
            }
        }
        walk(root, "")
        return result
    }

    private suspend fun state(path: String): SyncStat? {
        SyncPaths.validate(path)
        val dir = parent(path, false) ?: return null
        val entry = children(dir).firstOrNull { it.name == path.removeSuffix("/").substringAfterLast('/') } ?: return null
        return metadata(entry)
    }

    private suspend fun metadata(entry: Entry): SyncStat = when {
        entry.directory -> SyncStat(directory = true)
        entry.size < 0 || entry.time <= 0 -> fingerprint(entry.file, entry.time, yieldToSave = true)
        else -> SyncStat(entry.size, entry.time)
    }

    private suspend fun fingerprint(file: DocumentFile, modifiedMs: Long, target: File? = null,
        yieldToSave: Boolean = false): SyncStat {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val output = target?.outputStream()
        try {
            (resolver.openInputStream(file.uri) ?: error("无法读取同步文件")).use { input ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (yieldToSave) checkpoint()
                    val count = input.read(bytes)
                    if (count < 0) break
                    digest.update(bytes, 0, count)
                    output?.write(bytes, 0, count)
                    size += count
                }
            }
        } finally { output?.close() }
        require(file.lastModified() == modifiedMs) { "本地文件正在保存，请稍后重试" }
        return SyncStat(size, modifiedMs, digest.digest().s3Hex())
    }

    private suspend fun snapshot(path: String, target: File?, expected: SyncStat): String {
        require(!expected.directory)
        SyncPaths.checkConversion(path)
        checkpoint()
        val file = scanned[path] ?: find(path) ?: error("本地文件已删除，请重新预览")
        val actual = fingerprint(file, file.lastModified(), target, yieldToSave = true)
        require(expected.sameVersion(actual) && (expected.verified.isEmpty() || actual.hash == expected.verified)) {
            "本地文件已变化，请重新预览"
        }
        return actual.hash
    }

    private suspend fun apply(path: String, source: File?, expected: SyncStat?, expectedHash: String = "") {
        require(SyncPaths.included(path, underscore)) { "该路径不参与同步" }
        require(state(path) == expected?.copy(verified = "")) { "本地文件已变化，请重新预览" }
        if (expected?.directory == true) {
            val file = find(path) ?: error("本地目录已变化")
            require(children(file).isEmpty()) { "目录中仍有文件，已保留目录" }
            check(file.delete()) { "无法删除空目录" }
            return
        }
        val folder = parent(path, source != null) ?: error("同步目录已变化")
        val name = path.substringAfterLast('/')
        val old = children(folder).firstOrNull { it.name == name }?.file
        if (old != null && expected != null) {
            check(recovery.isDirectory || recovery.mkdirs()) { "无法保留本地恢复副本" }
            val backup = File(recovery, "${s3Hash(path)}-local")
            snapshot(path, backup, expected)
            writeSyncAtomic(File(recovery, "${s3Hash(path)}-local.json"), gson.toJson(mapOf("path" to path, "time" to System.currentTimeMillis())))
        }
        if (source == null) {
            require(state(path) == expected?.copy(verified = "")) { "本地文件已变化" }
            if (old != null) check(old.delete()) { "本地删除失败" }
            return
        }
        val temporaryName = ".${UUID.randomUUID()}.kardleaf-s3-tmp"
        val backupName = ".${UUID.randomUUID()}.kardleaf-s3-tmp"
        writeSyncAtomic(journal, gson.toJson(Publication(path, temporaryName, backupName)))
        val temporary = create(folder, temporaryName, "application/octet-stream")
        var published = false
        try {
            (resolver.openOutputStream(temporary.uri, "wt") ?: error("无法写入同步临时文件")).use { output -> source.inputStream().use { it.copyTo(output) } }
            val verified = fingerprint(temporary, temporary.lastModified())
            require(verified.size == source.length() && verified.hash == expectedHash) { "本地写入校验失败" }
            require(state(path) == expected?.copy(verified = "")) { "本地文件在下载时发生变化" }
            val oldBackup = old?.let { rename(it, backupName) }
            rename(temporary, name)
            published = true
            oldBackup?.let { check(it.delete()) { "无法清理原文件备份，将在下次同步重试" } }
            check(journal.delete()) { "同步恢复记录清理失败" }
        } finally {
            if (!published) {
                if (journal.exists()) recover() else temporary.delete()
            }
        }
    }

    fun requiresRecovery() = hasJournal(journal)

    companion object {
        private fun journalFile(context: Context, root: String) =
            File(context.noBackupFilesDir, "s3-local/${s3Hash(root)}.json")

        private fun hasJournal(file: File) = file.exists() || File(file.path + ".bak").exists()

        fun requiresRecovery(context: Context, root: String) = hasJournal(journalFile(context, root))
    }

    private suspend fun renameWithinFolder(old: String, key: String, expected: SyncStat): SyncStat {
        require(state(old) == expected.copy(verified = "") && state(key) == null) { "移动路径已变化" }
        rename(find(old) ?: error("原文件已变化"), key.substringAfterLast('/'))
        return state(key) ?: error("移动后找不到文件")
    }

    fun recover() {
        if (!requiresRecovery()) return
        val record = android.util.AtomicFile(journal).openRead().bufferedReader().use { gson.fromJson(it, Publication::class.java) }
        SyncPaths.validate(record.path)
        require(listOf(record.temporary, record.backup).all { '/' !in it && '\\' !in it && it.endsWith(".kardleaf-s3-tmp") }) { "同步恢复记录无效" }
        val folder = parent(record.path, false) ?: error("同步恢复目录丢失")
        val entries = children(folder).associateBy { it.name }
        val name = record.path.substringAfterLast('/')
        val backup = entries[record.backup]?.file
        if (entries[name] == null && backup != null) rename(backup, name)
        else if (entries[name] != null) backup?.let { check(it.delete()) { "无法清理同步恢复文件" } }
        entries[record.temporary]?.file?.let { check(it.delete()) { "无法清理同步临时文件" } }
        check(journal.delete()) { "无法清理同步恢复记录" }
    }
}

internal data class VaultExportProgress(
    val completed: Int = 0,
    val total: Int? = null,
    val written: Long = 0,
    val size: Long = 0,
) {
    val fraction: Float get() {
        val count = total ?: return 0f
        if (count == 0) return 0f
        val partial = if (size > 0) written.toFloat() / size else 0f
        return ((completed + partial.coerceIn(0f, 1f)) / count).coerceAtMost(0.99f)
    }
}

internal fun copyVaultFile(
    path: String, size: Long, output: OutputStream,
    buffer: ByteArray = ByteArray(64 * 1024), onWritten: (Long) -> Unit = {}, open: () -> InputStream,
) {
    SyncPaths.checkConversion(path)
    var copied = 0L
    open().use { input ->
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            copied += count
            onWritten(copied)
        }
    }
    check(size < 0 || copied == size)
}
