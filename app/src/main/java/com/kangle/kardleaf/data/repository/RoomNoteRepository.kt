package com.kangle.kardleaf.data.repository

import com.kangle.kardleaf.data.task.TaskMarkdownStore
import com.kangle.kardleaf.data.sync.SyncGate
import com.kangle.kardleaf.data.sync.VaultFiles
import com.kangle.kardleaf.data.sync.VaultExportProgress
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import com.kangle.kardleaf.data.utils.EditorOpenSession
import com.kangle.kardleaf.data.utils.KardLeafLog
import com.kangle.kardleaf.data.utils.EditorBackTrace
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.content.pm.ApplicationInfo
import android.os.Build
import android.provider.DocumentsContract
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import androidx.room.withTransaction
import com.kangle.kardleaf.data.database.AppDatabase
import com.kangle.kardleaf.data.database.LabelDao
import com.kangle.kardleaf.data.database.LabelEntity
import com.kangle.kardleaf.data.database.NoteDao
import com.kangle.kardleaf.data.database.NoteEntity
import com.kangle.kardleaf.data.database.NoteMetadataEntity
import com.kangle.kardleaf.data.database.NoteLinkDao
import com.kangle.kardleaf.data.database.NoteLinkEntity
import com.kangle.kardleaf.data.database.NoteLinkResolutionStatus
import com.kangle.kardleaf.data.database.NoteRemarkDao
import com.kangle.kardleaf.data.database.NoteRemarkEntity
import com.kangle.kardleaf.data.database.NoteHistoryDao
import com.kangle.kardleaf.data.database.NoteHistoryEntity
import com.kangle.kardleaf.data.model.AppConfig
import com.kangle.kardleaf.data.model.HistoryCleanupPreview
import com.kangle.kardleaf.data.model.Note
import com.kangle.kardleaf.data.model.NoteHistory
import com.kangle.kardleaf.data.model.NoteRecordSummary
import com.kangle.kardleaf.data.model.NoteRemark
import com.kangle.kardleaf.data.model.NoteSearchMatch
import com.kangle.kardleaf.data.model.NoteSearchOptions
import com.kangle.kardleaf.data.utils.KardLeafContentLimits
import com.kangle.kardleaf.data.utils.LocalPreviewImageResource
import com.kangle.kardleaf.data.utils.NoteFormatUtils
import com.kangle.kardleaf.data.utils.NoteTextStats
import com.kangle.kardleaf.data.utils.SearchQueryUtils
import com.kangle.kardleaf.ui.normalizeObsidianTarget
import com.kangle.kardleaf.ui.parseObsidianLinks
import com.kangle.kardleaf.ui.uniqueAnnotationBaseName
import com.kangle.kardleaf.ui.classifyDrawingSidecar
import com.kangle.kardleaf.ui.DrawingSidecarClassification
import com.kangle.kardleaf.ui.DrawingSidecarError
import com.kangle.kardleaf.ui.findSearchMatch
import com.kangle.kardleaf.data.repository.note.NoteContentCache
import com.kangle.kardleaf.data.repository.note.NoteHistoryStore
import com.kangle.kardleaf.data.repository.note.NoteRecordExternalBackup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStreamWriter
import android.os.SystemClock
import android.os.Process
import android.util.Base64
import android.util.LruCache
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap

class RoomNoteRepository(
    private val context: Context,
    private val metadataManager: MetadataManager,
    private val prefsManager: PrefsManager,
) : NoteRepository {
    data class DeleteNotesResult(
        val successIds: List<String>,
        val failedIds: List<String>,
        val restorableIds: List<String> = successIds,
    ) {
        val successCount: Int get() = successIds.size
        val failedCount: Int get() = failedIds.size
    }

    data class MovedNotePath(
        val oldPath: String,
        val newPath: String,
    )

    private data class TrashMoveResult(
        val sourcePath: String,
        val trashPath: String,
    )

    private data class RecordKeyMove(
        val oldKey: String,
        val newKey: String,
        val movedHistory: Int,
        val movedRemarks: Int,
    )

    private data class MergeSource(
        val entity: NoteEntity,
        val file: DocumentFile,
        val rawContent: String,
        val note: Note,
    )

    data class NoteImage(
        val reference: String,
        val dataUri: String,
    )

    data class ImageViewerResource(
        val reference: String,
        val bitmap: Bitmap?,
        val mimeType: String?,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val exifOrientation: Int,
        val documentType: String,
        val drawingSource: String?,
        val editable: Boolean,
        val errorMessage: String? = null,
    )

    data class ImageEditorResource(
        val mode: String,
        val openedReference: String,
        val backgroundBitmap: Bitmap?,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val mimeType: String?,
        val exifOrientation: Int,
        val drawingSource: String?,
    )

    data class ImageAnnotationSaveResult(
        val reference: String,
        val newlyCreated: Boolean,
    )

    data class WikilinkCandidate(
        val id: String,
        val recordId: String,
        val title: String,
        val path: String,
        val folder: String,
    )

    data class WikilinkResolution(
        val status: String,
        val targetPath: String? = null,
        val targetRecordId: String? = null,
        val candidates: List<String> = emptyList(),
        val candidateDetails: List<WikilinkCandidate> = emptyList(),
    )

    private data class ReferencedDocument(
        val parent: DocumentFile,
        val file: DocumentFile,
        // provider 的 documentId 已验证为「父路径/文件名」结构，可用拼接直达子文件而无需目录枚举
        val viaDirectUri: Boolean = false,
    )

    private data class ResolvedImageReference(
        val fileUri: Uri,
        val parentUri: Uri?,
        val viaDirectUri: Boolean,
    )

    private data class LimitedImageRead(
        val bytes: ByteArray? = null,
        val exceededLimit: Boolean = false,
    )

    companion object {
        private const val NOTE_PREVIEW_CHAR_LIMIT = 200
        private const val SEARCH_RESULT_LIMIT = 100
        private const val LOCAL_WRITE_OBSERVER_COOLDOWN_MS = 1500L
        private const val STARTUP_PERF_TRACE_TAG = "KardLeafStartupPerf"
        private const val NOTE_THUMBNAIL_CACHE_MAX_BYTES = 24 * 1024 * 1024
        private const val THUMBNAIL_RESOLVE_TIMEOUT_MS = 15_000L
        private const val IMAGE_DATA_URI_CACHE_MAX_BYTES = 24 * 1024 * 1024
        private const val IMAGE_RESOLVE_PARALLELISM = 4
        private const val THUMBNAIL_RESOLVE_LOCK_STRIPES = 64
        private const val RESOLVED_IMAGE_REFERENCE_CACHE_SIZE = 256
        private const val YAML_TAG_TRACE_TAG = "KardLeafYamlTags"
        private const val SAVE_PATH_TRACE_TAG = "KardLeafSavePath"
        private const val FILE_TREE_TRACE_TAG = "KardLeafFileTree"
        private const val LARGE_NOTE_OPEN_TRACE_TAG = "KardLeafLargeNoteOpen"
        private const val OPEN_PATH_PROBE_TAG = "KardLeafOpenPathProbe"
        private const val PREVIEW_MEDIA_TRACE_TAG = "KardLeafPreviewMedia"
        private const val USER_PERF_TRACE_TAG = "KardLeafUserPerf"
        private const val IMAGE_TRACE_TAG = "KardLeafImageTrace"
        private const val ENABLE_IMAGE_TRACE = false
        private const val ROOM_CONTENT_AUDIT_TAG = "KardLeafRoomContentAudit"
        private const val SEARCH_TRACE_TAG = "KardLeafSearchTrace"
        private const val HEATMAP_STATS_TAG = "KardLeafHeatmapStats"
        private const val HEATMAP_STATS_PREFS = "kardleaf_heatmap_stats"
        private const val HEATMAP_STATS_DAY_KEY = "character_count_day"
        private const val HEATMAP_STATS_ROOT_KEY = "character_count_root"
        private const val HEATMAP_STATS_VALUE_KEY = "character_count_value"
        private const val WIKILINK_PREFS = "kardleaf_wikilinks"
        private const val WIKILINK_REBUILD_V17_KEY = "rebuild_v17_done"
        private const val TRASH_FILE_MARKER = ".__kardleaf_trash__"
        private const val ARCHIVE_ROOT_PATH = ".KardLeaf/Archive"
        private const val TASK_STORE_FOLDER = FolderLock.SYSTEM_FOLDER
        private const val TASK_STORE_FILE = "任务清单.md"
        private val MERGE_MANAGED_METADATA_KEYS = setOf(
            NoteFormatUtils.KARDLEAF_ID_KEY,
            "created",
            "updated",
            NoteFormatUtils.TAGS_KEY,
            NoteFormatUtils.SOURCE_TYPE_KEY,
            NoteFormatUtils.SOURCE_URL_KEY,
            NoteFormatUtils.NOTE_TYPE_KEY,
            "color",
            "reminder",
        )
    }

    private val database = AppDatabase.getDatabase(context)
    private val noteDao: NoteDao = database.noteDao()
    private val labelDao: LabelDao = database.labelDao()
    private val noteHistoryDao: NoteHistoryDao = database.noteHistoryDao()
    private val noteRemarkDao: NoteRemarkDao = database.noteRemarkDao()
    private val noteLinkDao: NoteLinkDao = database.noteLinkDao()
    private val markor = MarkorPassword(context)
    private val historyStore = NoteHistoryStore(noteHistoryDao, prefsManager)
    private val recordExternalBackup = NoteRecordExternalBackup(
        markor = markor,
        notePassword = { note ->
            val file = checkNotNull(findNoteDocumentDirectFirst(note, "record-password")) { "找不到加密笔记" }
            textCache.password(file)
        },
        context = context,
        database = database,
        historyDao = noteHistoryDao,
        remarkDao = noteRemarkDao,
        onExternalWrite = {
            lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
            prefsManager.getRootUri()?.let(prefsManager.syncPreferences::markDirty)
        },
        externalRefreshPaused = { pendingSyncRefresh() },
    )
    private var appConfig = AppConfig()
    private var rootDir: DocumentFile? = null
    private var rootTreeUri: Uri? = null
    private var rootDocumentId: String? = null

    private data class FileSignature(
        val lastModified: Long,
        val length: Long,
    )

    private data class ThumbnailSourceSignature(
        val uri: String,
        val lastModified: Long,
        val length: Long,
        val strongMetadata: Boolean,
    )

    private data class HistorySnapshotContentSource(
        val rawContent: String? = null,
        val cleanContent: String? = null,
        val tags: List<String> = emptyList(),
        val fallbackReason: String? = null,
    )

    // ponytail: one vault-wide queue keeps dependent SAF mutations ordered; use keyed locks only if measured throughput requires it.
    private val fileTreeMutationMutex = SyncGate.fileMutex
    private val heatmapStatsMutex = Mutex()
    private val heatmapStatsPrefs = context.getSharedPreferences(HEATMAP_STATS_PREFS, Context.MODE_PRIVATE)
    private val wikilinkPrefs = context.getSharedPreferences(WIKILINK_PREFS, Context.MODE_PRIVATE)
    private val _libraryCharacterCount = MutableStateFlow(readCachedLibraryCharacterCount())
    val libraryCharacterCount: StateFlow<Long?> = _libraryCharacterCount.asStateFlow()
    private val refreshGeneration = AtomicLong(0L)
    private val indexingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val noteLinkSourceLocks = ConcurrentHashMap<String, Mutex>()
    private val noteLinkSourceVersions = ConcurrentHashMap<String, AtomicLong>()
    private val noteLinkResolutionMutex = Mutex()
    private val textCache = NoteContentCache(context, markor)
    private val fileSignatures = mutableMapOf<String, FileSignature>()
    private val flowEmissionCounts = ConcurrentHashMap<String, Int>()
    private val roomContentAuditKeys = ConcurrentHashMap<String, Boolean>()
    private val thumbnailProbeSeq = AtomicLong(0L)
    private val thumbnailResolveLocks = Array(THUMBNAIL_RESOLVE_LOCK_STRIPES) { Mutex() }
    private val thumbnailSourceSignatures = ConcurrentHashMap<String, ThumbnailSourceSignature>()
    private val noteThumbnailCache =
        object : LruCache<String, Bitmap>(NOTE_THUMBNAIL_CACHE_MAX_BYTES) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                value.byteCount.coerceAtLeast(1)
        }
    private val resolvedImageReferenceCache =
        LruCache<String, ResolvedImageReference>(RESOLVED_IMAGE_REFERENCE_CACHE_SIZE)
    private val imageDataUriCache =
        object : LruCache<String, String>(IMAGE_DATA_URI_CACHE_MAX_BYTES) {
            override fun sizeOf(key: String, value: String): Int =
                (value.length.toLong() * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
        }
    private val imageResolveSemaphore = Semaphore(IMAGE_RESOLVE_PARALLELISM)
    private val _isIndexing = MutableStateFlow(false)
    val isIndexing: StateFlow<Boolean> = _isIndexing.asStateFlow()
    private var lastLocalWriteElapsedMs = 0L

    private fun logStartupPerf(message: String) {
        KardLeafLog.d(STARTUP_PERF_TRACE_TAG, message)
    }

    private fun markSyncDirty() {
        prefsManager.markSyncDirty()
    }

    private fun logFlowEmission(name: String, size: Int, elapsedMs: Long) {
        val count = flowEmissionCounts.merge(name, 1) { old, one -> old + one } ?: 1
        if (count <= 20 || elapsedMs >= 16L) {
            logStartupPerf(
                "repository flow $name emit#$count size=$size mapElapsed=${elapsedMs}ms thread=${Thread.currentThread().name}",
            )
        }
    }

    private fun logRoomContentAuditOnce(
        key: String,
        message: String,
    ) {
        if (!isDebuggableBuild()) return
        if (roomContentAuditKeys.putIfAbsent(key, true) == null) {
            KardLeafLog.d(ROOM_CONTENT_AUDIT_TAG, message)
        }
    }

    private fun logRoomContentAudit(message: String) {
        if (isDebuggableBuild()) {
            KardLeafLog.d(ROOM_CONTENT_AUDIT_TAG, message)
        }
    }

    private fun isDebuggableBuild(): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun logLightweightListQueryOnce(
        name: String,
        size: Int,
    ) {
        logRoomContentAuditOnce(
            key = "light-list-$name",
            message = "list query uses lightweight Room projection source=$name rows=$size contentColumn=preview",
        )
    }

    private suspend fun getFullNoteEntityByPathForAudit(
        filePath: String,
        reason: String,
    ): NoteEntity? {
        logRoomContentAuditOnce(
            key = "select-star-notes-$reason",
            message = "remaining SELECT * notes path reason=$reason",
        )
        return noteDao.getNoteByPath(filePath)
    }

    override suspend fun setRootFolder(
        uriString: String,
        scanImmediately: Boolean,
    ) {
        setRootFolder(uriString, scanImmediately, scanWhenDatabaseEmpty = true)
    }

    suspend fun setRootFolder(
        uriString: String,
        scanImmediately: Boolean,
        scanWhenDatabaseEmpty: Boolean,
    ): Boolean =
        setRootFolderInternal(
            uriString = uriString,
            scanImmediately = scanImmediately,
            scanWhenDatabaseEmpty = scanWhenDatabaseEmpty,
        )

    suspend fun setRootFolderForQuickSave(uriString: String): Boolean =
        setRootFolderInternal(
            uriString = uriString,
            scanImmediately = false,
            scanWhenDatabaseEmpty = false,
        )

    private suspend fun setRootFolderInternal(
        uriString: String,
        scanImmediately: Boolean,
        scanWhenDatabaseEmpty: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val uri = Uri.parse(uriString)

            // Validate permission first
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                // Permission might already be granted or not persistable, proceed with caution
                KardLeafLog.w("RoomNoteRepository", "Could not take persistable permission: ${e.message}")
            }

            val resolvedRoot = resolveRootDocument(uri)
            val docFile = resolvedRoot?.documentFile
            val canRead = docFile?.canRead() == true
            if (resolvedRoot == null || docFile == null || !canRead) {
                KardLeafLog.e("RoomNoteRepository", "Root folder is not readable or null: $uriString")
                return@withContext false
            }

            automaticEncryption.value = emptySet()
            markor.bind(uriString)
            clearTextCache()
            rootDir = docFile
            rootTreeUri = resolvedRoot.treeUri
            rootDocumentId = resolvedRoot.documentId
            resolvedImageReferenceCache.evictAll()
            invalidateThumbnailCaches()
            synchronized(imageDataUriCache) { imageDataUriCache.evictAll() }
            recordExternalBackup.onRootChanged(docFile)
            _libraryCharacterCount.value = readCachedLibraryCharacterCount()
            val rootName = docFile.name

            appConfig = metadataManager.loadConfig(docFile)

            if (!recordExternalBackup.loadFromExternalStore()) {
                KardLeafLog.w("RoomNoteRepository", "History/remarks external store load failed; keeping Room cache")
            }

            val dbCount = noteDao.countAllNotes()
            val willScan = scanImmediately || (scanWhenDatabaseEmpty && dbCount == 0)
            if (willScan) {
                refreshNotes()
            }
            true
        } catch (e: Exception) {
            KardLeafLog.e("RoomNoteRepository", "Error setting root folder: $uriString", e)
            false
        }
    }

    private data class ResolvedRootDocument(
        val documentFile: DocumentFile,
        val treeUri: Uri,
        val documentId: String,
    )

    private fun resolveRootDocument(uri: Uri): ResolvedRootDocument? {
        val requestedDocumentId = resolveRootDocumentId(uri) ?: return null
        val directResolved = resolveRootDocumentFromTreeUri(uri, requestedDocumentId)
        if (directResolved?.documentFile?.canRead() == true) return directResolved

        return context.contentResolver.persistedUriPermissions
            .asSequence()
            .filter { it.isReadPermission && it.uri.authority == uri.authority }
            .mapNotNull { permission -> resolveRootDocumentFromTreeUri(permission.uri, requestedDocumentId) }
            .firstOrNull()
    }

    private fun resolveRootDocumentFromTreeUri(
        treeUri: Uri,
        requestedDocumentId: String,
    ): ResolvedRootDocument? {
        val treeDocumentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        if (requestedDocumentId != treeDocumentId && !requestedDocumentId.startsWith("$treeDocumentId/")) {
            return null
        }
        val treeRoot = DocumentFile.fromTreeUri(context, treeUri) ?: return null
        val documentFile = if (requestedDocumentId == treeDocumentId) {
            treeRoot
        } else {
            val relativePath = requestedDocumentId.removePrefix("$treeDocumentId/")
            relativePath
                .split('/')
                .filter { it.isNotBlank() }
                .fold(treeRoot as DocumentFile?) { current, segment -> current?.findFile(segment) }
        } ?: return null
        return ResolvedRootDocument(
            documentFile = documentFile,
            treeUri = treeUri,
            documentId = requestedDocumentId,
        )
    }

    private fun currentRootDocumentId(): String? = rootDocumentId

    private fun findDocumentByDirectUri(
        relativePath: String,
        expectDirectory: Boolean,
    ): DocumentFile? {
        val treeUri = rootTreeUri ?: return null
        val rootId = currentRootDocumentId() ?: return null
        val normalized = relativePath.replace('\\', '/').trim('/')
        if (normalized.isBlank()) return rootDir
        val documentUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, "$rootId/$normalized")
        }.getOrNull() ?: return null
        val document = DocumentFile.fromSingleUri(context, documentUri) ?: return null
        val matchesType = runCatching {
            if (expectDirectory) document.isDirectory else document.isFile
        }.getOrDefault(false)
        return document.takeIf { matchesType }
    }

    private fun resolveRootDocumentId(uri: Uri): String? =
        runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?: runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()

    internal val foldersUnlocked = MutableStateFlow(false)

    internal fun canRead(path: String) = FolderLock.canAccess(path, foldersUnlocked.value)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun visibleNotes(query: (Boolean) -> Flow<List<NoteEntity>>): Flow<List<NoteEntity>> =
        foldersUnlocked.flatMapLatest { unlocked -> query(unlocked) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun markdownTaskSources() = foldersUnlocked.flatMapLatest { unlocked ->
        database.taskDao().observeMarkdownTaskSources(unlocked)
    }

    private fun visibleLink(link: NoteLinkEntity) =
        canRead(link.sourcePath) && canRead(link.targetPath.orEmpty())

    private fun Flow<List<NoteLinkEntity>>.visibleLinks() =
        combine(foldersUnlocked) { links, _ -> links.filter(::visibleLink) }

    override fun getAllNotes(): Flow<List<Note>> {
        return visibleNotes { noteDao.getAllActiveNotes(it) }.map { entities ->
            logLightweightListQueryOnce("activeNotes", entities.size)
            val startMs = SystemClock.elapsedRealtime()
            val result = entities.map { it.toNote() }
            logFlowEmission("activeNotes", result.size, SystemClock.elapsedRealtime() - startMs)
            result
        }
    }

    suspend fun refreshLibraryCharacterCountIfDue(): Long? = withContext(Dispatchers.IO) {
        heatmapStatsMutex.withLock {
            val currentRoot = prefsManager.getRootUri().orEmpty()
            val cachedRoot = heatmapStatsPrefs.getString(HEATMAP_STATS_ROOT_KEY, null)
            val cachedValue = heatmapStatsPrefs.getLong(HEATMAP_STATS_VALUE_KEY, -1L).takeIf { it >= 0L }
            val todayKey = currentHeatmapStatsDayKey()
            val lastDayKey = heatmapStatsPrefs.getLong(HEATMAP_STATS_DAY_KEY, Long.MIN_VALUE)

            if (cachedRoot != currentRoot) {
                _libraryCharacterCount.value = null
            }
            if (currentRoot.isBlank() || rootDir == null || _isIndexing.value) {
                return@withLock if (cachedRoot == currentRoot) cachedValue else null
            }
            if (cachedRoot == currentRoot && lastDayKey == todayKey) {
                _libraryCharacterCount.value = cachedValue
                return@withLock cachedValue
            }

            val startedAt = SystemClock.elapsedRealtime()
            KardLeafLog.d(HEATMAP_STATS_TAG, "library character count start")
            val notes = noteDao.getAllNoteMetadataSync().filter { !it.isTrashed && !FolderLock.contains(it.folder) }
            var characterCount = 0L
            var countedFiles = 0
            var missingFiles = 0
            var failedFiles = 0
            val threadId = Process.myTid()
            val previousPriority = runCatching { Process.getThreadPriority(threadId) }.getOrNull()
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            try {
                for (metadata in notes) {
                    currentCoroutineContext().ensureActive()
                    val entity = metadata.toLookupNoteEntity()
                    val file = findNoteDocumentByDirectUri(entity) ?: findNoteDocument(entity)
                    if (file == null) {
                        missingFiles++
                        continue
                    }
                    val count = countHeatmapCharacters(file)
                    if (count == null) {
                        failedFiles++
                    } else {
                        characterCount += count
                        countedFiles++
                    }
                }
            } finally {
                previousPriority?.let { priority ->
                    runCatching { Process.setThreadPriority(priority) }
                }
            }

            if (failedFiles > 0) {
                heatmapStatsPrefs.edit()
                    .putLong(HEATMAP_STATS_DAY_KEY, todayKey)
                    .putString(HEATMAP_STATS_ROOT_KEY, currentRoot)
                    .apply {
                        if (cachedRoot != currentRoot) {
                            remove(HEATMAP_STATS_VALUE_KEY)
                        }
                    }
                    .apply()
                KardLeafLog.w(
                    HEATMAP_STATS_TAG,
                    "library character count failed active=${notes.size} counted=$countedFiles missing=$missingFiles failed=$failedFiles " +
                        "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms",
                )
                return@withLock if (cachedRoot == currentRoot) cachedValue else null
            }

            heatmapStatsPrefs.edit()
                .putLong(HEATMAP_STATS_DAY_KEY, todayKey)
                .putString(HEATMAP_STATS_ROOT_KEY, currentRoot)
                .putLong(HEATMAP_STATS_VALUE_KEY, characterCount)
                .apply()
            _libraryCharacterCount.value = characterCount
            KardLeafLog.d(
                HEATMAP_STATS_TAG,
                "library character count done active=${notes.size} counted=$countedFiles missing=$missingFiles " +
                    "characters=$characterCount elapsed=${SystemClock.elapsedRealtime() - startedAt}ms",
            )
            characterCount
        }
    }

    override fun getAllNotesWithArchive(): Flow<List<Note>> {
        return visibleNotes { noteDao.getAllNotesWithArchive(it) }.map { entities ->
            logLightweightListQueryOnce("allNotesWithArchive", entities.size)
            val startMs = SystemClock.elapsedRealtime()
            val result = entities.map { it.toNote() }
            logFlowEmission("allNotesWithArchive", result.size, SystemClock.elapsedRealtime() - startMs)
            result
        }
    }

    override fun getFavoriteNotes(): Flow<List<Note>> {
        return visibleNotes { noteDao.getFavoriteNotes(it) }.map { entities ->
            logLightweightListQueryOnce("favoriteNotes", entities.size)
            entities.map { it.toNote() }
        }
    }

    fun getTrashedNotes(): Flow<List<Note>> {
        return visibleNotes { noteDao.getTrashedNotes(it) }.map { entities ->
            logLightweightListQueryOnce("trashedNotes", entities.size)
            entities.map { it.toNote() }
        }
    }

    fun getArchivedNotes(): Flow<List<Note>> {
        return visibleNotes { noteDao.getArchivedNotes(it) }.map { entities ->
            logLightweightListQueryOnce("archivedNotes", entities.size)
            entities.map { it.toNote() }
        }
    }

    fun getNotesByFolder(folder: String): Flow<List<Note>> {
        return visibleNotes { noteDao.getNotesByFolder(folder, it) }.map { entities ->
            logLightweightListQueryOnce("notesByFolder", entities.size)
            val startMs = SystemClock.elapsedRealtime()
            val result = entities.map { it.toNote() }
            logFlowEmission("notesByFolder:$folder", result.size, SystemClock.elapsedRealtime() - startMs)
            result
        }
    }

    fun getNotesByFolderRecursive(folder: String): Flow<List<Note>> {
        val normalized = folder.trimEnd('/')
        return visibleNotes { noteDao.getNotesByFolderRecursive(normalized, "$normalized/%", it) }.map { entities ->
            logLightweightListQueryOnce("notesByFolderRecursive", entities.size)
            val startMs = SystemClock.elapsedRealtime()
            val result = entities.map { it.toNote() }
            logFlowEmission("notesByFolderRecursive:$normalized", result.size, SystemClock.elapsedRealtime() - startMs)
            result
        }
    }

    override fun getLabels(): Flow<List<String>> = labelDao.getAllLabels()

    private fun logYamlTagTrace(message: String) {
        KardLeafLog.d(YAML_TAG_TRACE_TAG, message)
    }

    fun getYamlTags(): Flow<List<String>> = getAllNotesWithArchive().map { notes ->
        notes.flatMap { it.tags }.distinctBy { it.lowercase(Locale.ROOT) }
            .sortedWith(compareBy(java.lang.String.CASE_INSENSITIVE_ORDER) { it })
    }

    fun getNotesByYamlTag(tag: String): Flow<List<Note>> {
        val needle = NoteFormatUtils.tagsToStorage(listOf(tag))
        return visibleNotes { noteDao.getNotesByYamlTag(needle, it) }.map { entities ->
            logLightweightListQueryOnce("notesByYamlTag", entities.size)
            entities.map { it.toNote() }
        }
    }

    suspend fun updateNoteTags(
        notePath: String,
        tags: Collection<String>,
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (!canRead(notePath)) return@withContext false
            val entity = noteDao.getNoteShellByPath(notePath)
            if (entity == null) {
                logYamlTagTrace("updateNoteTags missing entity path=$notePath inputTags=${NoteFormatUtils.normalizeTags(tags)}")
                return@withContext false
            }
            val normalizedTags = NoteFormatUtils.normalizeTags(tags)
            logYamlTagTrace(
                "updateNoteTags path=$notePath oldDbTags=${NoteFormatUtils.tagsFromStorage(entity.yamlTags)} inputTags=$normalizedTags",
            )
            writeYamlTags(entity, normalizedTags)
        }

    suspend fun updateNoteTimestamps(
        notePath: String,
        createdAtMs: Long,
        updatedAtMs: Long,
    ): Note? =
        withContext(Dispatchers.IO) {
            if (!canRead(notePath)) return@withContext null
            val entity = noteDao.getNoteShellByPath(notePath) ?: return@withContext null
            val file = findNoteDocumentDirectFirst(entity, traceReason = "updateNoteTimestamps")
                ?: findDocumentByPath(notePath, traceReason = "updateNoteTimestamps.fallbackPath")
                ?: return@withContext null
            val rawContent = readTextOrNull(file) ?: return@withContext null
            val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
            val note = entity.toNote(
                updatedAtMs = NoteFormatUtils.extractUpdatedAt(frontMatter),
            ).copy(
                content = frontMatter.cleanContent,
                contentPreview = frontMatter.cleanContent.take(200),
                createdAt = Date(createdAtMs),
                updatedAt = Date(updatedAtMs),
            )
            val savedPath = saveNoteInternal(
                note = note,
                oldFile = note.file,
                saveHistory = false,
                preferDirectLookup = false,
                createdAtOverride = Date(createdAtMs),
                updatedAtOverride = Date(updatedAtMs),
            )
            if (savedPath.isBlank()) null else getNoteForEditor(savedPath)
        }

    suspend fun renameYamlTag(
        oldTag: String,
        newTag: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val oldNormalized = NoteFormatUtils.normalizeTags(listOf(oldTag)).firstOrNull() ?: return@withContext false
            val newNormalized = NoteFormatUtils.normalizeTags(listOf(newTag)).firstOrNull() ?: return@withContext false
            if (oldNormalized.equals(newNormalized, ignoreCase = true)) return@withContext false
            val entities = noteDao.getNotesByYamlTagSync(NoteFormatUtils.tagsToStorage(listOf(oldNormalized))).filter { canRead(it.filePath) }
            var changed = false
            entities.forEach { entity ->
                val updatedTags = NoteFormatUtils.tagsFromStorage(entity.yamlTags)
                    .map { tag -> if (tag.equals(oldNormalized, ignoreCase = true)) newNormalized else tag }
                changed = writeYamlTags(entity, updatedTags) || changed
            }
            changed
        }

    suspend fun deleteYamlTag(tag: String): Boolean =
        withContext(Dispatchers.IO) {
            val normalized = NoteFormatUtils.normalizeTags(listOf(tag)).firstOrNull() ?: return@withContext false
            val entities = noteDao.getNotesByYamlTagSync(NoteFormatUtils.tagsToStorage(listOf(normalized))).filter { canRead(it.filePath) }
            var changed = false
            entities.forEach { entity ->
                val updatedTags = NoteFormatUtils.tagsFromStorage(entity.yamlTags)
                    .filterNot { it.equals(normalized, ignoreCase = true) }
                changed = writeYamlTags(entity, updatedTags) || changed
            }
            changed
        }

    private suspend fun writeYamlTags(
        entity: NoteEntity,
        tags: Collection<String>,
    ): Boolean = fileTreeMutationMutex.withLock {
        if (!canRead(entity.filePath) || !readyForWrite(entity.filePath)) return@withLock false
        val file = findNoteDocument(entity)
        if (file == null) {
            logYamlTagTrace("writeYamlTags fileNotFound path=${entity.filePath} title=${entity.title} inputTags=${NoteFormatUtils.normalizeTags(tags)} dbTags=${NoteFormatUtils.tagsFromStorage(entity.yamlTags)}")
            return@withLock false
        }
        val rawContent = readTextOrNull(file) ?: return@withLock false
        val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
        val normalizedTags = NoteFormatUtils.normalizeTags(tags)
        val rawTags = NoteFormatUtils.extractTags(frontMatter)
        logYamlTagTrace(
            "writeYamlTags start path=${entity.filePath} title=${entity.title} rawTags=$rawTags dbTags=${NoteFormatUtils.tagsFromStorage(entity.yamlTags)} inputTags=$normalizedTags rawLen=${rawContent.length}",
        )
        val noteForFile = entity.toNote().copy(
            content = frontMatter.cleanContent,
            contentPreview = frontMatter.cleanContent.take(200),
            tags = normalizedTags,
        )
        val fullContent = NoteFormatUtils.constructFileContent(
            note = noteForFile,
            existingRawContent = rawContent,
            replaceTags = true,
        )
        val outputFrontMatter = NoteFormatUtils.parseFrontMatter(fullContent)
        val outputTags = NoteFormatUtils.extractTags(outputFrontMatter)
        logYamlTagTrace(
            "writeYamlTags prepared path=${entity.filePath} outputTags=$outputTags outputLen=${fullContent.length}",
        )
        val password = if (entity.fileName.isJenc()) textCache.password(file) else null
        writeNoteText(file, entity.fileName, fullContent, password)

        lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
        textCache.update(file, fullContent, password)
        val writtenLastModified = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        noteDao.insertNote(
            entity.copy(
                recordId = NoteFormatUtils.extractKardLeafId(outputFrontMatter) ?: entity.filePath,
                contentPreview = frontMatter.cleanContent.take(200),
                content = frontMatter.cleanContent,
                lastModifiedMs = writtenLastModified,
                createdAtMs = NoteFormatUtils.extractCreatedAt(outputFrontMatter) ?: entity.createdAtMs,
                yamlTags = NoteFormatUtils.tagsToStorage(normalizedTags),
            ),
        )
        fileSignatures[entity.filePath] = FileSignature(writtenLastModified, file.length())
        markSyncDirty()
        logYamlTagTrace(
            "writeYamlTags done path=${entity.filePath} savedDbTags=${NoteFormatUtils.tagsFromStorage(NoteFormatUtils.tagsToStorage(normalizedTags))} lastModified=$writtenLastModified length=${file.length()}",
        )
        true
    }

    override suspend fun createLabel(name: String): Boolean =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
                val root = rootDir ?: return@withLock false
                val path = normalizeFolderPath(name)
                if (!canRead(path) || !FolderLock.canCreateLabel(path)) return@withLock false
                if (path.isBlank()) return@withLock false
                val parentPath = path.substringBeforeLast("/", missingDelimiterValue = "")
                val folderName = path.substringAfterLast("/")
                val parent = findFolder(root, parentPath) ?: return@withLock false
                val siblings = parent.listFiles()
                if (siblings.any { it.name == folderName && !it.isDirectory }) return@withLock false
                val existing = siblings.firstOrNull { it.name == folderName && it.isDirectory }
                val directory = existing ?: parent.createDirectory(folderName) ?: return@withLock false
                val roomSucceeded = runCatching { labelDao.insert(LabelEntity(path)) }.isSuccess
                if (!roomSucceeded) {
                    if (existing == null) runCatching { directory.delete() }
                    return@withLock false
                }
                if (existing == null) markSyncDirty()
                true
            }
        }

    override suspend fun deleteLabel(name: String): Boolean =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
                val root = rootDir ?: return@withLock false
                if (!canModifyFolder(name)) return@withLock false
                val count = noteDao.countNotesInFolder(name)
                if (count > 0) return@withLock false

                deleteFolder(root, name)
                getTrashRoot(root, create = false)?.let { deleteFolder(it, name) }
                if (prefsManager.getTrashFolderName() != "Trash") {
                    root.findFile("Trash")?.let { deleteFolder(it, name) }
                }

                labelDao.delete(name)
                markSyncDirty()
                true
            }
        }

    override suspend fun deleteLabelWithContents(name: String): Boolean =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
                val root = rootDir ?: return@withLock false
                val folder = normalizeFolderPath(name)
                if (folder.isBlank() || !canModifyFolder(folder)) return@withLock false

                val folderPrefix = "$folder/%"
                val entities = noteDao.getNoteShellsInFolderTree(folder)
                    .filter { !it.isTrashed }
                if (entities.isNotEmpty()) {
                    val movedNotes = moveNoteEntitiesToTrash(entities)
                    if (movedNotes.isNotEmpty()) {
                        movedNotes.forEach { prefsManager.setNotePinned(it.sourcePath, false) }
                        movedNotes.forEach { prefsManager.setNoteFavorite(it.sourcePath, false) }
                    }
                    if (movedNotes.size != entities.size) return@withLock false
                }

                deleteFolder(root, folder)
                labelDao.deleteTree(folder, folderPrefix)
                markSyncDirty()
                true
            }
        }

    override suspend fun renameLabel(oldName: String, newName: String): Boolean =
        renameLabel(oldName, newName) { _, _ -> }

    internal suspend fun renameLabel(
        oldName: String,
        newName: String,
        progress: (Int, Int) -> Unit,
    ): Boolean =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
                val managedPath = TaskMarkdownStore.managedNotePath(prefsManager)
                if (managedPath.startsWith("$oldName/") && FolderLock.contains(newName)) return@withLock false
                if (!canRead(oldName) || !canRead(newName) || !FolderLock.canRelocate(oldName, newName)) return@withLock false
                if (!FolderLock.isRoot(oldName) && !canModifyFolder(oldName)) return@withLock false
                val encrypt = !FolderLock.encrypted(oldName) && FolderLock.encrypted(newName)
                if (FolderLock.contains(newName) || FolderLock.contains(oldName)) checkConversionReady()
                if (encrypt) check(markor.saved.isNotEmpty()) { "请先添加文件加密密码" }
                val entering = !FolderLock.contains(oldName) && FolderLock.contains(newName)
                if (!renameLabelLocked(oldName, newName, changingLock = entering)) return@withLock false
                if (encrypt) encryptFolderAfterMove(newName, progress)
                true
            }
        }

    private suspend fun canModifyFolder(path: String): Boolean {
        if (path.isBlank() || !canRead(path) || FolderLock.isRoot(path) ||
            FolderLock.inPrivateFolder(path) || path == TASK_STORE_FOLDER) return false
        return getLabels().first().none { FolderLock.isRoot(it) && it.startsWith("$path/") }
    }

    private fun checkConversionReady() {
        check(markor.root == prefsManager.getRootUri() && !_isIndexing.value && !pendingSyncRefresh()) {
            "请等待笔记库刷新完成后重试"
        }
        check(prefsManager.markorBatch(markor.root) == null) { "请先完成上次中断的转换" }
    }

    internal val protectionError = MutableStateFlow<String?>(null)

    // A failed conversion must leave the actual protected path in the UI and on disk.
    private suspend fun encryptFolderAfterMove(path: String, progress: (Int, Int) -> Unit) {
        try {
            val result = convertMarkorLocked(path, true, true, progress = progress)
            if (!result.success) protectionError.value = result.message
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            protectionError.value = "分类已移动，加密未完成。请检查加密密码和存储权限后刷新笔记库。"
        }
    }

    internal suspend fun changeFolderLock(
        path: String,
        strategy: FolderProtection,
        newPassword: String? = null,
        progress: (Int, Int) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        fileTreeMutationMutex.withLock {
            check(foldersUnlocked.value) { "请先解锁隐私仓库" }
            checkConversionReady()
            val destination = protectionDestination(path, strategy)
            val adding = !FolderLock.isRoot(path)
            if (adding && strategy == FolderProtection.Encrypted) {
                if (newPassword != null) {
                    check(markor.saved.isEmpty()) { "默认密码已变更，请重新选择分类" }
                    setMarkorPasswordsLocked(listOf(newPassword), refreshIndex = true)
                    check(foldersUnlocked.value) { "密码已保存，请重新解锁隐私仓库后加密分类" }
                }
                check(markor.saved.isNotEmpty()) { "请先添加文件加密密码" }
            }
            if (!adding && FolderLock.encrypted(path)) {
                val result = convertMarkorLocked(path, true, false, progress = progress)
                check(result.success) { result.message }
            } else {
                applyProtectionRename(path, destination)
                if (adding && strategy == FolderProtection.Encrypted) encryptFolderAfterMove(destination, progress)
            }
            destination
        }
    }

    private suspend fun protectionDestination(path: String, strategy: FolderProtection): String {
        val root = checkNotNull(rootDir) { "请先打开笔记库" }
        val trash = prefsManager.getTrashFolderName()
        val destination = checkNotNull(FolderLock.destination(path, trash, strategy)) { "此分类不支持更改保护方式" }
        val labels = getLabels().first()
        check(path in labels) { "未找到分类，请刷新笔记库" }
        check(labels.none { FolderLock.isRoot(it) && it.startsWith("$path/") }) { "请先解除子分类的保护" }
        check(!TaskMarkdownStore.managedNotePath(prefsManager).startsWith("$path/")) {
            "请先在任务设置中将全局任务清单移出这个分类"
        }
        val parent = checkNotNull(findFolder(root, FolderLock.parent(path))) { "找不到父目录" }
        val leaf = destination.substringAfterLast('/')
        check(parent.listFiles().none { it.name.equals(leaf, ignoreCase = true) }) {
            "目标已有同名文件或分类，请先重命名"
        }
        return destination
    }

    private suspend fun applyProtectionRename(path: String, destination: String) {
        withContext(kotlinx.coroutines.NonCancellable) {
            check(renameLabelLocked(path, destination, changingLock = true)) {
                "分类改名失败，请刷新并检查文件权限或同名冲突"
            }
            clearTextCache()
        }
    }

    // This is only needed for previously archived notes outside the folder. Move documents
    // natively, without reading or rewriting Markdown. Keep the local archive readable on failure.
    private fun prepareFolderArchives(root: DocumentFile, notes: List<NoteEntity>) {
        val archived = notes.filter { it.isArchived && !it.isTrashed }
        if (archived.isEmpty()) return
        val global = getArchiveFolder(root, create = false)
        val directories = mutableMapOf<String, DocumentFile>()
        for (note in archived) {
            val local = directories.getOrPut(note.folder) {
                checkNotNull(getOrCreateFolder(root, joinPath(note.folder, "Archived"))) { "无法准备分类归档目录" }
            }
            val existing = local.findFile(note.fileName)
            if (existing?.isFile == true) continue
            check(existing == null) { "分类归档目录中有同名文件夹" }
            val source = checkNotNull(global?.findFile(note.fileName)?.takeIf { it.isFile }) { "找不到原归档，请刷新笔记库后重试" }
            val moved = relocateDocument(source, checkNotNull(global), local, note.fileName, note.fileName)
            check(moved != null && moved.name == note.fileName) { "无法移动已有归档，请先恢复归档笔记再锁定" }
        }
    }

    private suspend fun renameLabelLocked(oldName: String, newName: String, changingLock: Boolean = false): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        val root = rootDir ?: return false
        val oldPath = normalizeFolderPath(oldName)
        val newPath = normalizeFolderPath(newName)
        if (!isValidFolderRelocation(oldPath, newPath)) return false

        val oldParent = oldPath.substringBeforeLast("/", missingDelimiterValue = "")
        val newParent = newPath.substringBeforeLast("/", missingDelimiterValue = "")
        val oldSegment = oldPath.substringAfterLast("/")
        val newSegment = newPath.substringAfterLast("/")
        val sameParent = oldParent == newParent
        val sourceParent = findFolder(root, oldParent) ?: return false
        val targetParent = if (sameParent) sourceParent else findFolder(root, newParent) ?: return false
        val folder = sourceParent.findFile(oldSegment)?.takeIf { it.isDirectory } ?: return false
        if (targetParent.findFile(newSegment)?.uri?.let { it != folder.uri } == true) return false
        val affectedNotes = noteDao.getNoteShellsInFolderTree(oldPath).filter { sameParent || !it.isTrashed }

        val trashParent = if (sameParent) getTrashRoot(root, create = false)?.let { findFolder(it, oldParent) } else null
        val trashFolder = trashParent?.findFile(oldSegment)?.takeIf { it.isDirectory && it.name != newSegment }
        if (changingLock) {
            check(trashParent?.findFile(newSegment) == null) { "回收站中存在同名分类，请先处理冲突" }
            prepareFolderArchives(root, affectedNotes)
        }

        val safStartedAt = SystemClock.elapsedRealtime()
        val relocatedFolder = runCatching {
            relocateDocument(folder, sourceParent, targetParent, oldSegment, newSegment)
        }.onFailure {
            KardLeafLog.e(FILE_TREE_TRACE_TAG, "relocate folder SAF failed oldHash=${oldPath.hashCode()}", it)
        }.getOrNull() ?: return false

        val trashRenamed = if (trashParent != null && trashFolder != null) {
            runCatching { renameFolderDocument(trashParent, trashFolder, oldSegment, newSegment) }.getOrDefault(false)
        } else {
            false
        }
        if (trashFolder != null && !trashRenamed) {
            val rolledBack = runCatching {
                relocateDocument(relocatedFolder, targetParent, sourceParent, newSegment, oldSegment)
            }.getOrNull() != null
            KardLeafLog.e(
                FILE_TREE_TRACE_TAG,
                "relocate trash mirror failed oldHash=${oldPath.hashCode()} activeRolledBack=$rolledBack",
            )
            if (changingLock) check(rolledBack) { "回收站改名失败，目录回退未完成，请检查并刷新" }
            return false
        }

        val recordMoves = mutableListOf<RecordKeyMove>()
        val roomSucceeded = runCatching {
            database.withTransaction {
                if (sameParent) {
                    noteDao.renameFolderPaths(oldPath, newPath)
                    noteLinkDao.renameFolderSourcePaths(oldPath, newPath)
                } else {
                    noteLinkDao.moveActiveFolderSourcePaths(oldPath, newPath)
                    noteDao.moveActiveFolderPaths(oldPath, newPath)
                }
                labelDao.renameTree(oldPath, newPath)
                noteLinkDao.markFolderTargetsUnresolved(oldPath)
                affectedNotes.filter { it.recordId == it.filePath }.forEach { note ->
                    val newNotePath = remapTreePath(note.filePath, oldPath, newPath)
                    recordMoves += RecordKeyMove(
                        oldKey = note.filePath,
                        newKey = newNotePath,
                        movedHistory = noteHistoryDao.replaceNoteId(note.filePath, newNotePath),
                        movedRemarks = noteRemarkDao.replaceNoteId(note.filePath, newNotePath),
                    )
                }
            }
        }.onFailure { error ->
            KardLeafLog.e(FILE_TREE_TRACE_TAG, "rename folder Room update failed oldHash=${oldPath.hashCode()}", error)
        }.isSuccess

        if (!roomSucceeded) {
            val restored = runCatching { relocateDocument(relocatedFolder, targetParent, sourceParent, newSegment, oldSegment) }.getOrNull()
            val trashRestored = !trashRenamed || (trashParent != null && runCatching {
                trashParent.findFile(newSegment)?.let { renameFolderDocument(trashParent, it, newSegment, oldSegment) }
            }.getOrNull() == true)
            if (changingLock) check(restored != null && trashRestored) { "目录回退未完成，请检查笔记库并刷新" }
            return false
        }

        recordMoves.forEach { move ->
            syncRecordStoreAfterKeyChange(
                move.movedHistory,
                move.movedRemarks,
                move.oldKey,
                move.newKey,
            )
        }
        remapFileTreeCaches(oldPath, newPath)
        // The drawer and privacy manager both rename directories through this path.
        val parentOrder = prefsManager.getFolderDisplayOrder(oldParent)
        if (oldPath in parentOrder) {
            val updated = if (sameParent) parentOrder.map { if (it == oldPath) newPath else it } else parentOrder - oldPath
            prefsManager.saveFolderDisplayOrder(oldParent, updated)
        }
        val start = prefsManager.getDefaultStartLabel()
        if (start == oldPath || start.startsWith("$oldPath/")) prefsManager.saveDefaultStartLabel(remapTreePath(start, oldPath, newPath))
        for (folderPath in getLabels().first()) {
            if (folderPath != newPath && !folderPath.startsWith("$newPath/")) continue
            val previous = remapTreePath(folderPath, newPath, oldPath)
            val order = prefsManager.getFolderDisplayOrder(previous)
            if (order.isNotEmpty()) {
                prefsManager.saveFolderDisplayOrder(folderPath, order.map { remapTreePath(it, oldPath, newPath) })
                prefsManager.clearFolderDisplayOrder(previous)
            }
        }
        val affectedTargets = affectedNotes.flatMap { note ->
            val newNotePath = remapTreePath(note.filePath, oldPath, newPath)
            if (changingLock) listOf(note.filePath, newNotePath, note.title, note.fileName)
            else listOf(note.filePath, newNotePath)
        }
        indexingScope.launch {
            fileTreeMutationMutex.withLock { runCatching { reconcileWikilinkTargets(affectedTargets) } }
        }
        markSyncDirty()
        KardLeafLog.d(
            FILE_TREE_TRACE_TAG,
            "rename folder repo done oldHash=${oldPath.hashCode()} notes=${affectedNotes.size} " +
                "safElapsed=${SystemClock.elapsedRealtime() - safStartedAt}ms totalElapsed=${SystemClock.elapsedRealtime() - startedAt}ms",
        )
        return true
    }

    /** Renames only the Markdown document and its derived cache keys; file contents are never rewritten. */
    suspend fun renameNoteFile(notePath: String, requestedTitle: String): String =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
                renameNoteFileLocked(notePath, requestedTitle)
            }
        }

    private suspend fun renameNoteFileLocked(notePath: String, requestedTitle: String): String {
        val root = rootDir ?: return ""
        val oldPath = normalizeFolderPath(notePath)
        if (!canRead(oldPath) || !readyForWrite(oldPath)) return ""
        val oldEntity = noteDao.getNoteShellByPath(oldPath) ?: return ""
        val folderPath = oldPath.substringBeforeLast("/", missingDelimiterValue = "")
        val oldFileName = oldPath.substringAfterLast("/")
        val parent = findFolder(root, folderPath) ?: return ""
        val siblings = parent.listFiles()
        val source = findNoteDocumentByDirectUri(oldEntity, "file-tree-rename")
            ?: siblings.firstOrNull { it.name == oldFileName && it.isFile }
            ?: return ""

        val baseTitle = NoteFormatUtils.sanitizeMarkdownFileBaseName(requestedTitle)
        var finalTitle = baseTitle
        val suffix = oldFileName.noteSuffix()
        var finalFileName = finalTitle + suffix
        var target = siblings.firstOrNull { it.name == finalFileName }
        var counter = 1
        while (target != null && target.uri != source.uri) {
            finalTitle = "$baseTitle($counter)"
            finalFileName = finalTitle + suffix
            target = siblings.firstOrNull { it.name == finalFileName }
            counter++
        }
        val newPath = joinPath(folderPath, finalFileName)
        if (newPath == oldPath) return oldPath

        val renamed = runCatching { renameFolderDocument(parent, source, oldFileName, finalFileName) }
            .onFailure { KardLeafLog.e(FILE_TREE_TRACE_TAG, "rename note SAF failed pathHash=${oldPath.hashCode()}", it) }
            .getOrDefault(false)
        if (!renamed) return ""

        var movedHistory = 0
        var movedRemarks = 0
        val lastModified = source.lastModified().takeIf { it > 0L } ?: oldEntity.lastModifiedMs
        val roomSucceeded = runCatching {
            database.withTransaction {
                check(noteDao.renameNotePath(oldPath, newPath, finalFileName, finalTitle, lastModified) == 1) {
                    "Missing Room note for $oldPath"
                }
                noteLinkDao.renameSourcePath(oldPath, newPath)
                noteLinkDao.markTargetUnresolved(oldPath, oldEntity.recordId)
                if (oldEntity.recordId == oldPath) {
                    movedHistory = noteHistoryDao.replaceNoteId(oldPath, newPath)
                    movedRemarks = noteRemarkDao.replaceNoteId(oldPath, newPath)
                }
            }
        }.onFailure { error ->
            KardLeafLog.e(FILE_TREE_TRACE_TAG, "rename note Room update failed pathHash=${oldPath.hashCode()}", error)
        }.isSuccess

        if (!roomSucceeded) {
            val renamedFile = parent.findFile(finalFileName) ?: source
            runCatching { renameFolderDocument(parent, renamedFile, finalFileName, oldFileName) }
            return ""
        }

        prefsManager.replacePinnedNotePath(oldPath, newPath)
        prefsManager.replaceFavoriteNotePath(oldPath, newPath)
        fileSignatures.remove(oldPath)?.let { fileSignatures[newPath] = it }
        syncRecordStoreAfterKeyChange(movedHistory, movedRemarks, oldPath, newPath)
        val affectedTargets = oldEntity.renamedWikilinkTargets(newPath, finalFileName, finalTitle)
        indexingScope.launch { runCatching { reconcileWikilinkTargets(affectedTargets) } }
        markSyncDirty()
        return newPath
    }

    /** Moves one file-tree Markdown document without rewriting its contents. */
    suspend fun moveNoteFile(notePath: String, targetFolder: String): String =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
                moveNoteFileLocked(notePath, targetFolder)
            }
        }

    private suspend fun moveNoteFileLocked(notePath: String, targetFolder: String): String {
        val root = rootDir ?: return ""
        val oldPath = normalizeFolderPath(notePath)
        val oldEntity = noteDao.getNoteShellByPath(oldPath)?.takeIf { !it.isTrashed && !it.isArchived } ?: return ""
        val oldFolder = oldPath.substringBeforeLast("/", missingDelimiterValue = "")
        val fileName = oldPath.substringAfterLast("/")
        val normalizedTarget = normalizeFolderPath(targetFolder)
        if (FolderLock.contains(normalizedTarget) && oldPath == TaskMarkdownStore.managedNotePath(prefsManager)) return ""
        if (!canRead(oldPath) || !canRead(normalizedTarget)) return ""
        val newPath = resolveFileTreeMovePath(oldPath, normalizedTarget) ?: return ""
        if (FolderLock.encrypted(normalizedTarget) && !fileName.isJenc()) {
            return moveNotesLocked(listOf(oldEntity.toNote()), normalizedTarget, false, false, false)
                .singleOrNull()?.newPath.orEmpty()
        }
        val logicalSourceParent = findFolder(root, oldFolder) ?: return ""
        val source = findNoteDocumentByDirectUri(oldEntity, "file-tree-move")
            ?: logicalSourceParent.findFile(fileName)?.takeIf { it.isFile }
            ?: return ""
        val sourceParent = listOfNotNull(
            logicalSourceParent.findFile("Pinned")?.takeIf { it.isDirectory },
            logicalSourceParent,
        ).firstOrNull { parent -> parent.findFile(fileName)?.uri == source.uri } ?: return ""
        val targetParent = findFolder(root, normalizedTarget) ?: return ""
        val targetConflict = targetParent.findFile(fileName) != null ||
            targetParent.findFile("Pinned")?.findFile(fileName) != null
        if (targetConflict) return ""

        val movedFile = runCatching {
            relocateDocument(source, sourceParent, targetParent, fileName, fileName)
        }.onFailure {
            KardLeafLog.e(FILE_TREE_TRACE_TAG, "move note SAF failed pathHash=${oldPath.hashCode()}", it)
        }.getOrNull() ?: return ""

        var movedHistory = 0
        var movedRemarks = 0
        val lastModified = movedFile.lastModified().takeIf { it > 0L } ?: oldEntity.lastModifiedMs
        val roomSucceeded = runCatching {
            database.withTransaction {
                check(noteDao.moveNotePath(oldPath, newPath, normalizedTarget, lastModified) == 1) {
                    "Missing Room note for $oldPath"
                }
                noteLinkDao.renameSourcePath(oldPath, newPath)
                noteLinkDao.markTargetUnresolved(oldPath, oldEntity.recordId)
                if (oldEntity.recordId == oldPath) {
                    movedHistory = noteHistoryDao.replaceNoteId(oldPath, newPath)
                    movedRemarks = noteRemarkDao.replaceNoteId(oldPath, newPath)
                }
            }
        }.onFailure { error ->
            KardLeafLog.e(FILE_TREE_TRACE_TAG, "move note Room update failed pathHash=${oldPath.hashCode()}", error)
        }.isSuccess

        if (!roomSucceeded) {
            val rolledBack = runCatching {
                relocateDocument(movedFile, targetParent, sourceParent, fileName, fileName)
            }.getOrNull() != null
            KardLeafLog.e(FILE_TREE_TRACE_TAG, "move note rolled back pathHash=${oldPath.hashCode()} success=$rolledBack")
            return ""
        }

        prefsManager.replacePinnedNotePath(oldPath, newPath)
        prefsManager.replaceFavoriteNotePath(oldPath, newPath)
        fileSignatures.remove(oldPath)?.let { fileSignatures[newPath] = it }
        syncRecordStoreAfterKeyChange(movedHistory, movedRemarks, oldPath, newPath)
        indexingScope.launch { runCatching { reconcileWikilinkTargets(listOf(oldPath, newPath)) } }
        markSyncDirty()
        return newPath
    }

    private fun remapFileTreeCaches(oldFolder: String, newFolder: String) {
        val movedSignatures = fileSignatures
            .filterKeys { it == oldFolder || it.startsWith("$oldFolder/") }
            .mapKeys { (path, _) -> remapTreePath(path, oldFolder, newFolder) }
        fileSignatures.keys.removeAll { it == oldFolder || it.startsWith("$oldFolder/") }
        fileSignatures.putAll(movedSignatures)
        prefsManager.replacePinnedNotePaths(
            prefsManager.getPinnedNotePaths().map { remapTreePath(it, oldFolder, newFolder) },
        )
        prefsManager.replaceFavoriteNotePaths(
            prefsManager.getFavoriteNotePaths().map { remapTreePath(it, oldFolder, newFolder) },
        )
    }

    /**
     * Returns the Room copy only. This is used by the editor open path so the
     * screen can be shown immediately, without blocking navigation on SAF file IO.
     * A normal getNote() call can still run afterwards to verify the file version.
     */
    suspend fun getCachedNote(id: String): Note? {
        if (!canRead(id)) return null
        return withContext(Dispatchers.IO) {
            val startMs = SystemClock.elapsedRealtime()
            KardLeafLog.d(LARGE_NOTE_OPEN_TRACE_TAG, "repo getCachedNote start path=$id")
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "internal cachedNote start path=$id thread=${Thread.currentThread().name}",
            )
            // Do not read the full `content` column here. Very large notes can exceed
            // Android CursorWindow's per-row limit when Room executes SELECT *.
            val result = noteDao.getNoteShellByPath(id)?.toNote()
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getCachedNote done path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "contentLen=${result?.content?.length ?: -1} previewLen=${result?.contentPreview?.length ?: -1}",
            )
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "internal cachedNote done path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "ok=${result != null} folder=${result?.folder} contentLen=${result?.content?.length ?: -1} " +
                    "previewLen=${result?.contentPreview?.length ?: -1} thread=${Thread.currentThread().name}",
            )
            result
        }
    }

    suspend fun getNoteForEditor(
        id: String,
        openSession: EditorOpenSession? = null,
        reportFailure: Boolean = false,
    ): Note? {
        if (!canRead(id)) return null
        return withContext(Dispatchers.IO) {
            val startMs = SystemClock.elapsedRealtime()
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getNoteForEditor start path=$id ${openSession?.trace() ?: "sessionId=-1"}",
            )
            openSession?.let { KardLeafLog.d(USER_PERF_TRACE_TAG, "editorOpen repositoryLoadStart ${it.trace()}") }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "editorLoad start path=$id parent=${normalizeFolderPath(id.substringBeforeLast("/", missingDelimiterValue = ""))} " +
                    "thread=${Thread.currentThread().name}",
            )
            // Editor opening should load metadata from Room and full text from the
            // markdown file, instead of selecting a huge cached content column.
            val openedRoot = rootDir
            val entityQueryStartMs = SystemClock.elapsedRealtime()
            val entity = noteDao.getNoteShellByPath(id) ?: run {
                KardLeafLog.w(LARGE_NOTE_OPEN_TRACE_TAG, "repo getNoteForEditor no entity path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms entityQueryElapsed=${SystemClock.elapsedRealtime() - entityQueryStartMs}ms")
                KardLeafLog.w(
                    OPEN_PATH_PROBE_TAG,
                    "internal entity missing path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "entityQueryElapsed=${SystemClock.elapsedRealtime() - entityQueryStartMs}ms",
                )
                return@withContext null
            }
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getNoteForEditor entity query done path=$id entityQueryElapsed=${SystemClock.elapsedRealtime() - entityQueryStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getNoteForEditor entity path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "entityContentLen=${entity.content.length} entityPreviewLen=${entity.contentPreview.length}",
            )
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "internal entity done path=$id folder=${entity.folder} fileName=${entity.fileName} archived=${entity.isArchived} " +
                    "trashed=${entity.isTrashed} pinned=${entity.isPinned} entityQueryElapsed=${SystemClock.elapsedRealtime() - entityQueryStartMs}ms " +
                    "contentLen=${entity.content.length} previewLen=${entity.contentPreview.length}",
            )
            val findFileStartMs = SystemClock.elapsedRealtime()
            KardLeafLog.d(OPEN_PATH_PROBE_TAG, "external locate start path=$id folder=${entity.folder} fileName=${entity.fileName}")
            val file = findNoteDocumentDirectFirst(entity, traceReason = "getNoteForEditor")
                ?: findDocumentByPath(id, traceReason = "getNoteForEditor.fallbackPath")
                ?: run {
                    KardLeafLog.w(
                        LARGE_NOTE_OPEN_TRACE_TAG,
                        "repo getNoteForEditor no file path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "findFileElapsed=${SystemClock.elapsedRealtime() - findFileStartMs}ms",
                    )
                    KardLeafLog.w(
                        OPEN_PATH_PROBE_TAG,
                        "external locate missing path=$id folder=${entity.folder} fileName=${entity.fileName} " +
                            "findFileElapsed=${SystemClock.elapsedRealtime() - findFileStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                    )
                    return@withContext null
                }
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getNoteForEditor find file done path=$id findFileElapsed=${SystemClock.elapsedRealtime() - findFileStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getNoteForEditor file path=$id name=${file.name} length=${file.length()} lastModified=${file.lastModified()} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external locate done path=$id fileName=${file.name} uri=${file.uri} " +
                    "length=${file.length()} lastModified=${file.lastModified()} " +
                    "findFileElapsed=${SystemClock.elapsedRealtime() - findFileStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            val readResult = readNoteFromFileForEditor(entity, file, reportFailure, bypassCache = pendingSyncRefresh())
                ?: return@withContext null
            val latest = readResult.entity
            if (entity.contentPreview != latest.contentPreview) {
                fileTreeMutationMutex.withLock {
                    // Only publish the file we just opened if no save or vault switch overtook the read.
                    if (rootDir === openedRoot && canRead(id) && noteDao.getNoteShellByPath(id) == entity) {
                        noteDao.insertNote(latest)
                        fileSignatures[id] = FileSignature(latest.lastModifiedMs, file.length())
                        scheduleNoteLinkIndex(latest)
                    }
                }
            }
            val result =
                readResult.entity.toNote(
                    noteType = readResult.noteType,
                    sourceType = readResult.sourceType,
                    sourceUrl = readResult.sourceUrl,
                    updatedAtMs = readResult.updatedAtMs,
                )
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo getNoteForEditor done path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "contentLen=${result.content.length} previewLen=${result.contentPreview.length} " +
                    (openSession?.trace(result.content.length) ?: "sessionId=-1"),
            )
            openSession?.let { KardLeafLog.d(USER_PERF_TRACE_TAG, "editorOpen repositoryLoadDone ${it.trace(result.content.length)}") }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "editorLoad done path=$id elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "contentLen=${result.content.length} previewLen=${result.contentPreview.length} folder=${result.folder}",
            )
            result
        }
    }

    suspend fun getNoteForShare(id: String): Note? {
        val note = getNoteForEditor(id)
        logRoomContentAudit(
            "share external markdown full read success=${note != null} fullLen=${note?.content?.length ?: -1}",
        )
        return note
    }

    override suspend fun getNote(id: String): Note? {
        if (!canRead(id)) return null
        return withContext(Dispatchers.IO) { fileTreeMutationMutex.withLock {
            // Do not SELECT * here. This method is also used by editor side panels
            // and external-open paths, and large cached content can exceed CursorWindow.
            val entity = noteDao.getNoteShellByPath(id) ?: return@withLock null
            val file = findNoteDocumentDirectFirst(entity, traceReason = "getNote")
                ?: findDocumentByPath(id, traceReason = "getNote.fallbackPath")
                ?: run {
                    return@withLock entity.toNote()
                }
            val fileModified = file.lastModified()
            val readResult = readNoteFromFileForEditor(entity, file) ?: return@withLock null
            val updated = readResult.entity.copy(
                lastModifiedMs = fileModified.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
            if ((fileModified > 0L && fileModified != entity.lastModifiedMs) || updated.createdAtMs != entity.createdAtMs) {
                noteDao.insertNote(updated)
            }
            updated.toNote(
                noteType = readResult.noteType,
                sourceType = readResult.sourceType,
                sourceUrl = readResult.sourceUrl,
                updatedAtMs = readResult.updatedAtMs,
            )
        }
        }
    }

    suspend fun notePathExists(path: String): Boolean =
        withContext(Dispatchers.IO) {
            val normalized = normalizeFolderPath(path)
            if (normalized.isBlank()) return@withContext false
            if (noteDao.getNoteShellByPath(normalized) != null) return@withContext true
            findDocumentByDirectUri(normalized, expectDirectory = false)?.let { return@withContext true }
            findDocumentByPath(normalized, traceReason = "notePathExists") != null
        }

    suspend fun folderPathExists(path: String): Boolean =
        withContext(Dispatchers.IO) {
            val normalized = normalizeFolderPath(path)
            if (normalized.isBlank()) return@withContext true
            findFolder(rootDir ?: return@withContext false, normalized) != null
        }

    fun relativeFolderPathFromTreeUri(uri: Uri): String? = relativeFolderFromTreeUri(uri)

    suspend fun saveNote(
        note: Note,
        oldFile: java.io.File? = null,
    ): String = withNoteSavePriority {
        saveNoteInternal(note, oldFile, saveHistory = false, preferDirectLookup = false)
    }

    override suspend fun saveNote(
        note: Note,
        oldFile: java.io.File?,
        saveHistory: Boolean,
    ): String = withNoteSavePriority {
        saveNoteInternal(note, oldFile, saveHistory, preferDirectLookup = false)
    }

    suspend fun saveNoteFromQuickEditor(
        note: Note,
        oldFile: java.io.File? = null,
        saveHistory: Boolean = false,
    ): String = withNoteSavePriority {
        saveNoteInternal(note, oldFile, saveHistory, preferDirectLookup = true)
    }

    private suspend fun withNoteSavePriority(block: suspend () -> String): String {
        val trace = currentCoroutineContext()[EditorBackTrace]
        SyncGate.requestNoteSave()
        trace?.mark("requestSave")
        return fileTreeMutationMutex.withLock {
            trace?.mark("fileLock")
            // Restore the record baseline before mutating Room, even if the editor is still
            // blocking task reconciliation. Never read a half-published record as a deletion.
            if (recordExternalBackup.needsSyncReload()) withContext(Dispatchers.IO) {
                val root = checkNotNull(prefsManager.getRootUri())
                syncRoot(root)
                check(!VaultFiles.requiresRecovery(context, root) &&
                    recordExternalBackup.loadFromExternalStore(fromSync = true)) { "同步后的历史或备注尚未恢复" }
            }
            block()
        }
    }

    override suspend fun mergeNotes(
        noteIds: List<String>,
        options: MergeNotesOptions,
    ): MergeNotesResult = withContext(Dispatchers.IO) {
        val orderedPaths = noteIds.map(::normalizeFolderPath).filter { it.isNotBlank() }.distinct()
        val sourceCount = (orderedPaths.size - 1).coerceAtLeast(0)
        if (orderedPaths.size < 2 || (!orderedPaths.first().isJenc() && orderedPaths.any { it.isJenc() })) {
            return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
        }

        if (orderedPaths.any(FolderLock::contains) && TaskMarkdownStore.managedNotePath(prefsManager) in orderedPaths) {
            return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
        }
        val entitiesByPath = noteDao.getNoteShellsByPaths(orderedPaths).filter { canRead(it.filePath) }.associateBy { it.filePath }
        if (entitiesByPath.size != orderedPaths.size) {
            return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
        }
        if (entitiesByPath.values.any { it.isArchived || it.isTrashed }) {
            return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
        }

        val sources = mutableListOf<MergeSource>()
        for (path in orderedPaths) {
            val entity = entitiesByPath[path] ?: return@withContext MergeNotesResult(
                sourceCount = sourceCount,
                failedSourceCount = sourceCount,
            )
            val file = findNoteDocumentDirectFirst(entity, traceReason = "mergeNotes")
                ?: findDocumentByPath(path, traceReason = "mergeNotes.fallbackPath")
                ?: return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
            val rawContent = readTextOrNull(file, bypassCache = true)
                ?: return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
            val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
            val note = entity.toNote(
                noteType = NoteFormatUtils.extractNoteType(frontMatter),
                sourceType = NoteFormatUtils.extractSourceType(frontMatter),
                sourceUrl = NoteFormatUtils.extractSourceUrl(frontMatter),
                updatedAtMs = NoteFormatUtils.extractUpdatedAt(frontMatter),
            ).copy(
                content = frontMatter.cleanContent,
                contentPreview = frontMatter.cleanContent.take(NOTE_PREVIEW_CHAR_LIMIT),
                createdAt = Date(NoteFormatUtils.extractCreatedAt(frontMatter) ?: entity.createdAtMs),
                tags = NoteFormatUtils.extractTags(frontMatter),
            )
            sources += MergeSource(entity = entity, file = file, rawContent = rawContent, note = note)
        }

        val target = sources.first()
        val targetFolder = target.note.folder
        val notesForMerge = sources.map { source ->
            val content = if (
                prefsManager.getImagePathMode() == PrefsManager.ImagePathMode.RELATIVE &&
                source.note.folder != targetFolder
            ) {
                rewriteRelativeImageRefs(source.note.content, source.note.folder, targetFolder)
            } else {
                source.note.content
            }
            source.note.copy(content = content)
        }
        val separator = options.separator.takeIf { it == "\n\n" || it == "\n" || it.isEmpty() }
            ?: MergeNotesOptions.DEFAULT_SEPARATOR
        val mergedContent = mergeMarkdownBlocks(
            notes = notesForMerge,
            includeTitles = options.includeTitles,
            separator = separator,
        )
        val mergedTags = if (options.mergeMetadata) {
            NoteFormatUtils.normalizeTags(notesForMerge.flatMap { it.tags })
        } else {
            target.note.tags
        }
        val mergedFrontMatter = if (options.mergeMetadata) {
            mergeFrontMatterForNotes(
                targetRawContent = target.rawContent,
                sourceRawContents = sources.drop(1).map { it.rawContent },
            )
        } else {
            null
        }
        val savedPath = saveNoteInternal(
            note = target.note.copy(
                content = mergedContent,
                contentPreview = mergedContent.take(NOTE_PREVIEW_CHAR_LIMIT),
                tags = mergedTags,
            ),
            oldFile = target.note.file,
            saveHistory = true,
            preferDirectLookup = false,
            existingRawContentOverride = mergedFrontMatter,
        )
        if (savedPath.isBlank()) {
            return@withContext MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount)
        }

        val sourceSources = sources.drop(1)
        val handledPaths = if (options.moveSourcesToTrash) {
            moveNoteEntitiesToTrash(sourceSources.map { it.entity }).also { moved ->
                val movedPaths = moved.map { it.sourcePath }.toSet()
                moved.forEach {
                    prefsManager.setNotePinned(it.sourcePath, false)
                    prefsManager.setNoteFavorite(it.sourcePath, false)
                }
                sourceSources
                    .filter { it.entity.filePath in movedPaths }
                    .forEach { source ->
                        noteLinkDao.deleteBySource(source.entity.filePath, source.entity.recordId)
                        noteLinkDao.markTargetUnresolved(source.entity.filePath, source.entity.recordId)
                    }
            }.map { it.sourcePath }
        } else {
            deleteMergedSourceNotes(sourceSources)
        }
        if (handledPaths.isNotEmpty()) reconcileAllWikilinkResolutions()

        MergeNotesResult(
            targetPath = savedPath,
            sourceCount = sourceCount,
            handledSourceCount = handledPaths.size,
            failedSourceCount = sourceCount - handledPaths.size,
        )
    }

    private fun mergeFrontMatterForNotes(
        targetRawContent: String,
        sourceRawContents: List<String>,
    ): String? {
        val valuesByKey = linkedMapOf<String, MutableList<String>>()
        val displayKeyByKey = linkedMapOf<String, String>()

        fun addProperty(property: NoteFormatUtils.FrontMatterProperty) {
            val normalizedKey = property.key.lowercase(Locale.ROOT)
            val values = valuesByKey.getOrPut(normalizedKey) { mutableListOf() }
            displayKeyByKey.putIfAbsent(normalizedKey, property.key)
            property.values.forEach { value ->
                if (value !in values) values += value
            }
        }

        NoteFormatUtils.parseFrontMatter(targetRawContent).properties.forEach(::addProperty)
        sourceRawContents
            .flatMap { NoteFormatUtils.parseFrontMatter(it).properties }
            .filterNot { it.key.lowercase(Locale.ROOT) in MERGE_MANAGED_METADATA_KEYS }
            .forEach(::addProperty)

        if (valuesByKey.isEmpty()) return null
        return buildString {
            append("---\n")
            valuesByKey.forEach { (normalizedKey, values) ->
                val key = displayKeyByKey.getValue(normalizedKey)
                if (values.size == 1) {
                    append(key)
                    append(": ")
                    append(quoteMergedYamlValue(values.first()))
                    append('\n')
                } else {
                    append(key)
                    append(":\n")
                    values.forEach { value ->
                        append("  - ")
                        append(quoteMergedYamlValue(value))
                        append('\n')
                    }
                }
            }
            append("---\n\n")
        }
    }

    private fun quoteMergedYamlValue(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"").replace('\n', ' ')}\""

    private suspend fun deleteMergedSourceNotes(sources: List<MergeSource>): List<String> {
        val deletedSources = sources.filter { source ->
            val deleted = source.file.delete()
            if (!deleted) {
                KardLeafLog.e("RoomNoteRepository", "Failed to delete merged source note: ${source.entity.filePath}")
            }
            deleted
        }
        if (deletedSources.isEmpty()) return emptyList()

        val deletedPaths = deletedSources.map { it.entity.filePath }
        deletedSources.forEach { source ->
            noteLinkDao.deleteBySource(source.entity.filePath, source.entity.recordId)
            noteLinkDao.markTargetUnresolved(source.entity.filePath, source.entity.recordId)
            deleteNoteRecordsForPath(source.entity.filePath, source.entity.recordId)
            prefsManager.setNotePinned(source.entity.filePath, false)
            prefsManager.setNoteFavorite(source.entity.filePath, false)
            fileSignatures.remove(source.entity.filePath)
        }
        noteDao.deleteNotesByPaths(deletedPaths)
        markSyncDirty()
        return deletedPaths
    }

    private suspend fun saveNoteInternal(
        note: Note,
        oldFile: java.io.File?,
        saveHistory: Boolean,
        preferDirectLookup: Boolean,
        createdAtOverride: Date? = null,
        updatedAtOverride: Date? = null,
        existingRawContentOverride: String? = null,
    ): String =
        withContext(Dispatchers.IO) {
            val operationStartedAt = SystemClock.elapsedRealtime()
            val trace = currentCoroutineContext()[EditorBackTrace]
            trace?.mark("dispatchIO")
            val root = rootDir ?: return@withContext ""
            val folderName = normalizeFolderPath(note.folder)
            if (FolderLock.contains(folderName) && oldFile?.path == TaskMarkdownStore.managedNotePath(prefsManager)) return@withContext ""
            if (!canRead(folderName) && oldFile?.parent != folderName) return@withContext ""

            // Determine the actual root for searching/saving based on status
            val effectiveRoot =
                when {
                    note.isTrashed -> getTrashRoot(root, create = true)
                    else -> root
                } ?: root

            // A direct URI resolves to SingleDocumentFile, which cannot enumerate or create children.
            // Resolve the parent through the tree so findFile/createFile remain supported.
            var targetDir = getOrCreateFolder(effectiveRoot, folderName) ?: return@withContext ""
            trace?.mark("targetFolder")

            if (note.isArchived && !note.isTrashed) {
                targetDir = targetDir.findFile("Archived")?.takeIf { it.findFile(oldFile?.name ?: note.file.name) != null }
                    ?: getArchiveFolder(root, create = true, folderName) ?: return@withContext ""
            }

            val baseTitle = NoteFormatUtils.sanitizeMarkdownFileBaseName(note.title)
            var finalTitle = baseTitle
            val originalSuffix = (oldFile ?: note.file).name.noteSuffix()
            val suffix = FolderLock.targetName(folderName, originalSuffix)
            val encryptOnMove = oldFile != null && originalSuffix != suffix
            if (oldFile != null && !readyForWrite(oldFile.path)) return@withContext ""
            if ((oldFile == null || encryptOnMove) && suffix.isJenc() && markor.saved.isEmpty()) {
                protectionError.value = "未保存笔记，请先在设置 → 安全中添加加密密码。"
                return@withContext ""
            }
            var finalFileName = finalTitle + suffix
            if (suffix.isJenc() && !markor.configured) return@withContext ""

            var previousPath: String? = null
            var previousRawContent: String? = null
            var previousRawTags: List<String> = emptyList()
            var previousDbTags: List<String> = emptyList()
            var previousRecordId: String? = null
            var oldFileDoc: DocumentFile? = null

            if (oldFile != null) {
                trace?.mark("checkTarget")
                val oldName = oldFile.name
                val oldParentName = normalizeFolderPath(oldFile.parent.orEmpty())
                previousPath = joinPath(oldParentName, oldName)
                val previousEntity = getFullNoteEntityByPathForAudit(previousPath, "save-history-snapshot")
                trace?.mark("oldRoom")
                previousRecordId = previousEntity?.recordId
                previousDbTags = NoteFormatUtils.tagsFromStorage(previousEntity?.yamlTags)
                logYamlTagTrace(
                    "saveNote oldEntity path=$previousPath exists=${previousEntity != null} oldDbTags=${previousEntity?.yamlTags?.let { NoteFormatUtils.tagsFromStorage(it) }.orEmpty()} oldTitle=${previousEntity?.title}",
                )

                oldFileDoc =
                    if (preferDirectLookup) {
                        previousEntity?.let { findNoteDocumentByDirectUri(it, "quick-save") }
                    } else {
                        null
                    }
                if (oldFileDoc == null) {
                    val folderDoc = findFolder(root, oldParentName)
                    trace?.mark("oldFolder")
                    val trashRoot = getTrashRoot(root, create = false)
                    trace?.mark("trashRoot")
                    val trashDoc = trashRoot?.let { findFolder(it, oldParentName) }
                    trace?.mark("trashFolder")
                    oldFileDoc = if (previousEntity?.isArchived == true) {
                        folderDoc?.findFile("Archived")?.findFile(oldName)
                            ?: findArchiveNoteDocument(root, oldName)
                    } else {
                        folderDoc?.findFile(oldName)
                            ?: folderDoc?.findFile("Pinned")?.findFile(oldName)
                            ?: folderDoc?.findFile("Archived")?.findFile(oldName)
                            ?: trashDoc?.findFile(oldName)
                    }
                }

                trace?.mark("findOldFile")
                val historySnapshotContentSource = readHistorySnapshotContentSource(oldFileDoc)
                trace?.mark("readOldFile")
                previousRawContent = historySnapshotContentSource.rawContent
                if ((oldName.isJenc() || encryptOnMove) && previousRawContent == null) return@withContext ""
                previousRawTags = historySnapshotContentSource.tags
                logYamlTagTrace(
                    "saveNote oldFileDoc path=$previousPath found=${oldFileDoc != null} oldRawLen=${previousRawContent?.length ?: -1} oldRawTags=$previousRawTags",
                )

                if (saveHistory &&
                    previousEntity != null &&
                    hasTitleOrContentChanged(previousEntity, note, historySnapshotContentSource.cleanContent)
                ) {
                    saveHistorySnapshot(
                        entity = previousEntity,
                        externalRawContent = historySnapshotContentSource.rawContent,
                        externalContent = historySnapshotContentSource.cleanContent,
                        externalFallbackReason = historySnapshotContentSource.fallbackReason,
                    )
                    trace?.mark("historyDone")
                }
            }

            var filePath = joinPath(folderName, finalFileName)
            var targetFileDoc =
                oldFileDoc?.takeIf { preferDirectLookup && previousPath == filePath }
                    ?: (if (preferDirectLookup) findDocumentByDirectUri(filePath, expectDirectory = false) else null)
                    ?: targetDir.findFile(finalFileName)
            var counter = 1
            while (true) {
                val sameFile = targetFileDoc != null && oldFileDoc != null && targetFileDoc.uri == oldFileDoc.uri
                val fileConflict = targetFileDoc != null && !sameFile
                // Markdown 文件是主数据；Room 缓存中的孤立路径不能占用文件名。
                if (!fileConflict) break

                finalTitle = "$baseTitle($counter)"
                finalFileName = finalTitle + suffix
                filePath = joinPath(folderName, finalFileName)
                targetFileDoc =
                    (if (preferDirectLookup) findDocumentByDirectUri(filePath, expectDirectory = false) else null)
                        ?: targetDir.findFile(finalFileName)
                counter++
            }

            trace?.mark("findTargetFile")
            logYamlTagTrace(
                "saveNote start targetPath=$filePath oldFile=${oldFile?.path} noteTitle=${note.title} noteTags=${note.tags} noteContentLen=${note.content.length} saveHistory=$saveHistory",
            )
            KardLeafLog.d(
                SAVE_PATH_TRACE_TAG,
                "repo saveNote start targetPath=$filePath oldFile=${oldFile?.path} noteTitle=${note.title} " +
                    "contentLen=${note.content.length} contentHash=${note.content.hashCode()} saveHistory=$saveHistory " +
                    "setupElapsed=${SystemClock.elapsedRealtime() - operationStartedAt}ms",
            )

            val password = when {
                !finalFileName.isJenc() -> null
                encryptOnMove -> markor.default
                oldFileDoc != null -> textCache.password(oldFileDoc)
                else -> markor.saved.firstOrNull() ?: return@withContext ""
            }
            val createdNewFile = targetFileDoc == null
            if (createdNewFile) {
                targetFileDoc = targetDir.createFile(finalFileName.noteMime(), finalFileName)
            }
            val writableTarget = targetFileDoc ?: run {
                KardLeafLog.e("RoomNoteRepository", "Failed to create note file: $filePath")
                return@withContext ""
            }

            val targetMatchesOldFile = oldFileDoc?.uri == writableTarget.uri
            val targetRawContent =
                when {
                    createdNewFile -> null
                    existingRawContentOverride != null -> existingRawContentOverride
                    preferDirectLookup && targetMatchesOldFile && previousRawContent != null -> previousRawContent
                    else -> readText(writableTarget)
                }
            trace?.mark("readTargetFile")
            val targetFrontMatter = targetRawContent?.let(NoteFormatUtils::parseFrontMatter)
            val targetTags = targetFrontMatter?.let { NoteFormatUtils.extractTags(it) }.orEmpty()
            val existingContent =
                if (previousPath != null && previousPath != filePath && !previousRawContent.isNullOrBlank()) {
                    previousRawContent
                } else {
                    targetRawContent ?: previousRawContent
                }
            val existingTags =
                when {
                    existingContent == null -> emptyList()
                    previousRawContent != null && existingContent == previousRawContent -> previousRawTags
                    targetRawContent != null && existingContent == targetRawContent -> targetTags
                    else -> NoteFormatUtils.extractTags(existingContent)
                }
            val preservedTags =
                if (note.tags.isEmpty()) {
                    existingTags.ifEmpty { previousDbTags }
                } else {
                    note.tags
                }
            val noteForWrite = if (preservedTags == note.tags) note else note.copy(tags = preservedTags)
            logYamlTagTrace(
                "saveNote contentSource targetPath=$filePath previousPath=$previousPath targetLen=${targetRawContent?.length ?: -1} targetTags=$targetTags existingLen=${existingContent?.length ?: -1} existingTags=$existingTags previousLen=${previousRawContent?.length ?: -1} previousTags=$previousRawTags previousDbTags=$previousDbTags preservedTags=$preservedTags",
            )
            val fullContent = NoteFormatUtils.constructFileContent(
                note = noteForWrite,
                existingRawContent = existingContent,
                replaceTags = true,
                createdAtOverride = createdAtOverride,
                updatedAtOverride = updatedAtOverride,
            )
            val outputFrontMatter = NoteFormatUtils.parseFrontMatter(fullContent)
            val noteRecordId = NoteFormatUtils.extractKardLeafId(outputFrontMatter) ?: filePath
            val outputTags = NoteFormatUtils.extractTags(outputFrontMatter)
            val writtenYamlTags = NoteFormatUtils.tagsToStorage(outputTags)
            logYamlTagTrace(
                "saveNote output targetPath=$filePath recordId=$noteRecordId outputTags=$outputTags writtenYamlTags=${NoteFormatUtils.tagsFromStorage(writtenYamlTags)} outputLen=${fullContent.length}",
            )

            val fileWriteStartedAt = SystemClock.elapsedRealtime()
            trace?.mark("buildMarkdown")
            val writtenLastModified =
                try {
                    if (finalFileName.isJenc()) check(writableTarget.name == finalFileName)
                    writeNoteText(writableTarget, finalFileName, fullContent, password)
                    trace?.mark("writeMarkdown")
                    if (encryptOnMove) {
                        check(readTextOrNull(writableTarget, bypassCache = true) == fullContent) { "加密目标内容校验失败" }
                        check(recordExternalBackup.refreshFromExternalIfChanged(requireAll = true)) { "历史或备注读取失败" }
                        encryptMovedRecords(checkNotNull(previousPath), filePath, noteRecordId, checkNotNull(password))
                    }
                    lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
                    textCache.update(writableTarget, fullContent, password)
                    val modified = writableTarget.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    trace?.mark("updateCache")
                    KardLeafLog.d(
                        SAVE_PATH_TRACE_TAG,
                        "repo file-written path=$filePath rawLen=${fullContent.length} rawHash=${fullContent.hashCode()} " +
                            "contentLen=${note.content.length} contentHash=${note.content.hashCode()} modified=$modified " +
                            "fileElapsed=${SystemClock.elapsedRealtime() - fileWriteStartedAt}ms " +
                            "totalElapsed=${SystemClock.elapsedRealtime() - operationStartedAt}ms",
                    )
                    modified
                } catch (e: Exception) {
                    KardLeafLog.e("RoomNoteRepository", "Failed to write note file: $filePath", e)
                    if (createdNewFile && previousPath != filePath) {
                        writableTarget.delete()
                    } else if (existingContent != null) {
                        runCatching {
                            writeNoteText(writableTarget, finalFileName, existingContent, password)
                            textCache.update(writableTarget, existingContent, password)
                            KardLeafLog.w(
                                "RoomNoteRepository",
                                "write failed; restored previous Markdown path=$filePath length=${existingContent.length}",
                            )
                        }.onFailure { restoreError ->
                            KardLeafLog.e(
                                "RoomNoteRepository",
                                "write failed and previous Markdown restore failed path=$filePath",
                                restoreError,
                            )
                        }
                    }
                    return@withContext ""
                }

            val oldPathToRemove =
                previousPath?.takeIf { it != filePath && oldFileDoc != null && oldFileDoc.uri != writableTarget.uri }
            if (oldPathToRemove != null && oldFileDoc?.delete() != true) {
                KardLeafLog.e("RoomNoteRepository", "Failed to delete old note file after save: $oldPathToRemove")
                if (!targetMatchesOldFile) {
                    val cleanedUp = writableTarget.delete()
                    KardLeafLog.w(
                        "RoomNoteRepository",
                        "cleaned up new duplicate target after old-file delete failure path=$filePath success=$cleanedUp",
                    )
                }
                return@withContext ""
            }

            val createdAtMs =
                NoteFormatUtils.extractCreatedAt(outputFrontMatter)
                    ?: createdAtOverride?.time
                    ?: previousPath?.let { noteDao.getNoteShellByPath(it)?.createdAtMs }
                    ?: noteDao.getNoteShellByPath(filePath)?.createdAtMs
                    ?: note.createdAt.time
            val entity =
                NoteEntity(
                    filePath = filePath,
                    recordId = noteRecordId,
                    fileName = finalFileName,
                    folder = folderName,
                    title = finalTitle,
                    contentPreview = note.content.take(200),
                    content = note.content,
                    lastModifiedMs = writtenLastModified,
                    createdAtMs = createdAtMs,
                    color = note.color,
                    reminder = note.reminder,
                    isPinned = note.isPinned,
                    isFavorite = note.isFavorite,
                    isArchived = note.isArchived,
                    isTrashed = note.isTrashed,
                    deletedAtMs = note.deletedAt?.time,
                    firstImageReference = extractFirstImageReference(note.content).orEmpty(),
                    yamlTags = writtenYamlTags,
                )
            val roomWriteStartedAt = SystemClock.elapsedRealtime()
            trace?.mark("buildRow")
            noteDao.insertNote(entity)
            trace?.mark("writeRoom")
            oldPathToRemove?.let { noteDao.deleteNoteByPath(it) }
            oldPathToRemove?.let { oldPath ->
                val oldRecordId = previousRecordId ?: oldPath
                noteLinkDao.deleteBySource(oldPath, oldRecordId)
                noteLinkDao.markTargetUnresolved(oldPath, oldRecordId)
            }
            scheduleNoteLinkIndex(entity)
            logYamlTagTrace(
                "saveNote dbInserted path=$filePath dbTags=${NoteFormatUtils.tagsFromStorage(entity.yamlTags)} createdAtMs=$createdAtMs lastModifiedMs=$writtenLastModified",
            )
            KardLeafLog.d(
                SAVE_PATH_TRACE_TAG,
                "repo db-inserted path=$filePath contentLen=${entity.content.length} contentHash=${entity.content.hashCode()} " +
                    "previewLen=${entity.contentPreview.length} previewHash=${entity.contentPreview.hashCode()} " +
                    "roomElapsed=${SystemClock.elapsedRealtime() - roomWriteStartedAt}ms " +
                    "totalElapsed=${SystemClock.elapsedRealtime() - operationStartedAt}ms",
            )
            val writtenLength =
                if (preferDirectLookup && !filePath.isJenc()) {
                    fullContent.toByteArray(Charsets.UTF_8).size.toLong()
                } else {
                    writableTarget.length()
                }
            fileSignatures[filePath] = FileSignature(writtenLastModified, writtenLength)
            if (!preferDirectLookup || previousPath != null) {
                syncNoteRecordsWithResolvedId(filePath, noteRecordId)
            }
            previousPath?.takeIf { it != filePath }?.let {
                logYamlTagTrace("saveNote pathChanged oldPath=$it newPath=$filePath recordId=$noteRecordId outputTags=$outputTags")
                fileSignatures.remove(it)
                prefsManager.replacePinnedNotePath(it, filePath)
                prefsManager.replaceFavoriteNotePath(it, filePath)
                if (noteRecordId == filePath) {
                    val movedHistory = noteHistoryDao.replaceNoteId(it, filePath)
                    val movedRemarks = noteRemarkDao.replaceNoteId(it, filePath)
                    val historyLimit = prefsManager.getHistoryVersionLimit()
                    if (historyLimit > 0) {
                        noteHistoryDao.pruneOldVersions(filePath, historyLimit)
                    }
                    syncRecordStoreAfterKeyChange(movedHistory, movedRemarks, it, filePath)
                } else {
                    syncNoteRecordsWithResolvedId(it, noteRecordId)
                    val historyLimit = prefsManager.getHistoryVersionLimit()
                    if (historyLimit > 0) {
                        // Stable IDs survive a rename; only a real prune needs another publication.
                        if (noteHistoryDao.pruneOldVersions(noteRecordId, historyLimit) > 0) {
                            recordExternalBackup.syncHistory(noteRecordId)
                        }
                    }
                }
            }
            prefsManager.setNotePinned(filePath, note.isPinned && !note.isArchived && !note.isTrashed)
            prefsManager.setNoteFavorite(filePath, note.isFavorite && !note.isTrashed)
            if (previousPath == filePath) {
                prefsManager.getRootUri()?.let { prefsManager.syncPreferences.markSaved(it, filePath) }
            } else markSyncDirty()
            KardLeafLog.d(
                SAVE_PATH_TRACE_TAG,
                "repo saveNote done path=$filePath pathChanged=${previousPath != null && previousPath != filePath} " +
                    "totalElapsed=${SystemClock.elapsedRealtime() - operationStartedAt}ms",
            )

            trace?.mark("saveTail")
            return@withContext filePath
        }

    override fun getNoteHistory(noteId: String): Flow<List<NoteHistory>> = flow {
        if (!canRead(noteId)) return@flow emit(emptyList())
        val recordId = fileTreeMutationMutex.withLock { resolveNoteRecordId(noteId) }
        emitAll(historyStore.getHistory(recordId))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun searchHistoryPreview(query: String): Flow<List<NoteHistory>> =
        foldersUnlocked.flatMapLatest { historyStore.searchPreview(query, it) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun searchNoteMatches(query: String, options: NoteSearchOptions): Flow<List<NoteSearchMatch>> =
        foldersUnlocked.flatMapLatest { searchOrdinaryNoteMatches(query, options, it) }

    private fun searchOrdinaryNoteMatches(
        query: String,
        options: NoteSearchOptions,
        unlocked: Boolean,
    ): Flow<List<NoteSearchMatch>> {
        val safeQuery = query
        val searchStartMs = SystemClock.elapsedRealtime()
        val searchMode = if (options == NoteSearchOptions()) "default-like" else "advanced-scan"
        KardLeafLog.d(
            SEARCH_TRACE_TAG,
            "notes request mode=$searchMode options=$options ${SearchQueryUtils.describeForLog(query)}",
        )
        if (safeQuery.isEmpty() && !options.hasMetadataFilters) {
            KardLeafLog.d(
                SEARCH_TRACE_TAG,
                "notes skip mode=$searchMode reason=blankQuery ${SearchQueryUtils.describeForLog(query)}",
            )
            return flowOf(emptyList())
        }
        if (options == NoteSearchOptions() && safeQuery.all { it.code < 128 } && '\r' !in safeQuery && '\n' !in safeQuery) {
            val likeQuery = SearchQueryUtils.escapeLikePattern(safeQuery)
            return noteDao.searchNoteMatches(safeQuery, likeQuery, SEARCH_RESULT_LIMIT, unlocked).map { matches ->
                val unpositioned = matches.count { it.startOffset < 0 }
                KardLeafLog.d(
                    SEARCH_TRACE_TAG,
                    "notes result mode=default-like queryLen=${safeQuery.length} count=${matches.size} " +
                        "limit=$SEARCH_RESULT_LIMIT unpositioned=$unpositioned " +
                        "title=${matches.count { it.scope == "标题" }} content=${matches.count { it.scope == "正文" }} " +
                        "first=${matches.firstOrNull()?.let { it.scope + ":" + it.startOffset }} " +
                        "elapsed=${SystemClock.elapsedRealtime() - searchStartMs}ms",
                )
                matches
            }
        }
        val regex =
            if (options.useRegex && safeQuery.isNotEmpty()) {
                runCatching {
                    Regex(SearchQueryUtils.normalizeLineBreaks(safeQuery).text, setOf(RegexOption.MULTILINE) + if (options.matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE))
                }.getOrNull() ?: run {
                    KardLeafLog.d(
                        SEARCH_TRACE_TAG,
                        "notes skip mode=advanced-scan reason=invalidRegex ${SearchQueryUtils.describeForLog(query)}",
                    )
                    return flowOf(emptyList())
                }
            } else {
                null
            }
        // ponytail: advanced search scans cached note text; move to FTS only when large-vault profiling justifies it.
        val searchableNotes =
            if (options.matchTitle && !options.matchContent) {
                noteDao.getAllSearchableNoteShells(unlocked)
            } else {
                noteDao.getAllSearchableNotes(unlocked)
            }
        return searchableNotes.map { notes ->
            val matches =
                notes.asSequence()
                    .mapNotNull { entity ->
                        findSearchMatch(
                            note = entity.toNote(),
                            query = safeQuery,
                            options = options,
                            compiledRegex = regex,
                        )?.let { match ->
                            NoteSearchMatch(
                                noteId = entity.filePath,
                                scope = match.scope,
                                snippet = match.snippet,
                                startOffset = match.startOffset,
                                matchedText = match.matchedText,
                            )
                        }
                    }
                    .take(SEARCH_RESULT_LIMIT)
                    .toList()
            val unpositioned = matches.count { it.startOffset < 0 }
            KardLeafLog.d(
                SEARCH_TRACE_TAG,
                "notes result mode=advanced-scan queryLen=${safeQuery.length} candidates=${notes.size} count=${matches.size} " +
                    "limit=$SEARCH_RESULT_LIMIT unpositioned=$unpositioned " +
                    "title=${matches.count { it.scope == "标题" }} content=${matches.count { it.scope == "正文" }} " +
                    "first=${matches.firstOrNull()?.let { it.scope + ":" + it.startOffset }} " +
                    "elapsed=${SystemClock.elapsedRealtime() - searchStartMs}ms",
            )
            matches
        }.flowOn(Dispatchers.Default)
    }

    internal suspend fun saveVaultSettings(
        root: String, backupTarget: Uri? = null, progress: ((VaultExportProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val opened = checkNotNull(rootDir)
        val requiresUnlock = backupTarget != null && prefsManager.folderPinHash() != null
        val files = VaultFiles(context, root, opened, underscore = true, checkpoint = {
            check(root == markor.root && rootDir === opened && !_isIndexing.value && !pendingSyncRefresh()) {
                "请等待笔记库准备完成"
            }
            check(!requiresUnlock || foldersUnlocked.value) { "请先解锁隐私仓库" }
        }, access = { applying, block ->
            withSyncFileAccess(applying) {
                check(root == prefsManager.getRootUri() && prefsManager.markorBatch(root) == null) {
                    "请先完成分类加解密"
                }
                block()
            }
        })
        val (filename, json) = DeviceSettings(prefsManager).snapshot(context)
        files.saveConfiguration(filename, json)
        if (backupTarget != null) {
            files.backupTo(checkNotNull(DocumentFile.fromTreeUri(context, backupTarget)), ::canRead, progress)
        }
    }

    fun getOutgoingWikilinks(notePath: String): Flow<List<NoteLinkEntity>> = flow {
        val entity = noteDao.getNoteShellByPath(notePath)
        if (entity == null) {
            emit(emptyList())
        } else {
            val queryStartedAt = SystemClock.elapsedRealtime()
            emitAll(
                noteLinkDao.getOutgoing(entity.filePath, entity.recordId).visibleLinks().onEach { links ->
                    KardLeafLog.d(
                        "KardLeafWikiLinkTrace",
                        "outgoing sourcePath=${entity.filePath} occurrenceCount=${links.size} " +
                            "queryElapsed=${SystemClock.elapsedRealtime() - queryStartedAt}ms",
                    )
                },
            )
        }
    }

    fun getBacklinks(notePath: String): Flow<List<NoteLinkEntity>> = flow {
        val entity = noteDao.getNoteShellByPath(notePath)
        if (entity == null) {
            emit(emptyList())
        } else {
            val queryStartedAt = SystemClock.elapsedRealtime()
            emitAll(
                noteLinkDao.getBacklinks(entity.recordId, entity.filePath).visibleLinks().onEach { links ->
                    KardLeafLog.d(
                        "KardLeafBacklinkTrace",
                        "targetPath=${entity.filePath} sourceCount=${links.map { it.sourcePath }.distinct().size} " +
                            "occurrenceCount=${links.size} queryElapsed=${SystemClock.elapsedRealtime() - queryStartedAt}ms",
                    )
                },
            )
        }
    }

    suspend fun getAllNoteLinks(): List<NoteLinkEntity> =
        withContext(Dispatchers.IO) { noteLinkDao.getAllSync().filter(::visibleLink) }

    suspend fun getWikilinkCandidates(query: String, limit: Int = 50): List<WikilinkCandidate> =
        withContext(Dispatchers.IO) {
            val needle = query.trim().lowercase(Locale.ROOT)
            noteDao.getAllNoteMetadataSync()
                .asSequence()
                .filter { !it.isTrashed && canRead(it.filePath) }
                .map { entity ->
                    WikilinkCandidate(
                        id = entity.filePath,
                        recordId = entity.recordId,
                        title = entity.title,
                        path = joinPath(entity.folder, entity.fileName),
                        folder = entity.folder,
                    )
                }
                .filter { needle.isBlank() || listOf(it.title, it.path, it.folder).any { value -> value.lowercase(Locale.ROOT).contains(needle) } }
                .sortedWith(compareBy<WikilinkCandidate> { !it.title.equals(query.trim(), ignoreCase = true) }.thenBy { it.path.lowercase(Locale.ROOT) })
                .take(limit.coerceIn(1, 100))
                .toList()
        }

    suspend fun resolveWikilinkTarget(target: String, sourcePath: String = ""): WikilinkResolution =
        withContext(Dispatchers.IO) {
            val lookupTarget = target.substringBefore('|').substringBefore('#').trim()
            val metadata = noteDao.getAllNoteMetadataSync().filter { canRead(it.filePath) }
            val candidates = resolveWikilinkCandidates(lookupTarget, sourcePath, metadata)
            val result = when (candidates.size) {
                0 -> WikilinkResolution(NoteLinkResolutionStatus.UNRESOLVED)
                1 -> WikilinkResolution(
                    status = NoteLinkResolutionStatus.RESOLVED,
                    targetPath = candidates.single().filePath,
                    targetRecordId = candidates.single().recordId,
                    candidates = listOf(candidates.single().filePath),
                    candidateDetails = candidates.map { it.toWikilinkCandidate() },
                )
                else -> WikilinkResolution(
                    status = NoteLinkResolutionStatus.AMBIGUOUS,
                    candidates = candidates.map { it.filePath },
                    candidateDetails = candidates.map { it.toWikilinkCandidate() },
                )
            }
            KardLeafLog.d(
                "KardLeafWikiLinkTrace",
                "resolve queryLen=${target.trim().length} candidateCount=${candidates.size} status=${result.status} " +
                    "sourcePath=$sourcePath targetNormalized=${normalizeObsidianTarget(lookupTarget)}",
            )
            result
        }

    private suspend fun indexNoteLinksForEntity(
        entity: NoteEntity,
        metadataOverride: List<NoteMetadataEntity>? = null,
        version: Long? = null,
    ) = withContext(Dispatchers.IO) {
        val sourceKey = entity.filePath
        val lock = noteLinkSourceLocks.getOrPut(sourceKey) { Mutex() }
        lock.withLock {
            val startMs = SystemClock.elapsedRealtime()
            val latestVersion = noteLinkSourceVersions[sourceKey]?.get()
            if (version != null && latestVersion != version) {
                KardLeafLog.d("KardLeafWikiLinkTrace", "index skipped stale sourcePath=$sourceKey version=$version latest=$latestVersion")
                return@withLock
            }
            val current = noteDao.getNoteShellByPath(entity.filePath)
            if (current == null || current.lastModifiedMs != entity.lastModifiedMs) {
                KardLeafLog.d(
                    "KardLeafWikiLinkTrace",
                    "index skipped stale db sourcePath=$sourceKey entityModified=${entity.lastModifiedMs} dbModified=${current?.lastModifiedMs}",
                )
                return@withLock
            }
            val sourceRecordId = entity.recordId.ifBlank { entity.filePath }
            val parsed = parseObsidianLinks(entity.content)
            val metadata = metadataOverride ?: noteDao.getAllNoteMetadataSync()
            val links = parsed.map { parsedLink ->
                val candidates = resolveWikilinkCandidates(parsedLink.target, entity.filePath, metadata)
                val status = when (candidates.size) {
                    0 -> NoteLinkResolutionStatus.UNRESOLVED
                    1 -> NoteLinkResolutionStatus.RESOLVED
                    else -> NoteLinkResolutionStatus.AMBIGUOUS
                }
                val resolved = candidates.singleOrNull()
                NoteLinkEntity(
                    sourceRecordId = sourceRecordId,
                    sourcePath = entity.filePath,
                    targetRaw = parsedLink.rawTarget,
                    targetNormalized = normalizeObsidianTarget(parsedLink.target),
                    targetRecordId = resolved?.recordId,
                    targetPath = resolved?.filePath,
                    alias = parsedLink.alias,
                    heading = parsedLink.heading,
                    blockId = parsedLink.blockId,
                    startOffset = parsedLink.startOffset,
                    endOffset = parsedLink.endOffset,
                    contextSnippet = parsedLink.contextSnippet,
                    resolutionStatus = status,
                )
            }
            if (version != null && noteLinkSourceVersions[sourceKey]?.get() != version) {
                KardLeafLog.d("KardLeafWikiLinkTrace", "index dropped after parse sourcePath=$sourceKey version=$version")
                return@withLock
            }
            noteLinkDao.deleteBySource(entity.filePath, sourceRecordId)
            if (links.isNotEmpty()) noteLinkDao.insertAll(links)
            KardLeafLog.d(
                "KardLeafWikiLinkTrace",
                "index sourceRecordId=$sourceRecordId sourcePath=${entity.filePath} contentLength=${entity.content.length} " +
                    "linkCount=${links.size} resolvedCount=${links.count { it.resolutionStatus == NoteLinkResolutionStatus.RESOLVED }} " +
                    "unresolvedCount=${links.count { it.resolutionStatus == NoteLinkResolutionStatus.UNRESOLVED }} " +
                    "ambiguousCount=${links.count { it.resolutionStatus == NoteLinkResolutionStatus.AMBIGUOUS }} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
        }
    }

    private fun resolveWikilinkCandidates(
        target: String,
        sourcePath: String,
        metadata: List<NoteMetadataEntity>,
    ): List<NoteMetadataEntity> {
        val normalized = normalizeObsidianTarget(target)
        if (normalized.isBlank()) return emptyList()
        val normalizedSourcePath = normalizeObsidianTarget(sourcePath)
        val sourceFolder = normalizedSourcePath.substringBeforeLast('/', "")
        val targetHasPath = normalized.contains('/')
        val exactPath = metadata.filter { entity ->
            val path = normalizeObsidianTarget(entity.filePath)
            val displayPath = normalizeObsidianTarget(joinPath(entity.folder, entity.fileName))
            !entity.isTrashed && (path == normalized || displayPath == normalized)
        }
        if (targetHasPath) return exactPath.distinctBy { it.filePath }
        val sameFolder = metadata.filter { entity ->
            !entity.isTrashed && normalizeObsidianTarget(entity.folder) == sourceFolder &&
                (normalizeObsidianTarget(entity.title) == normalized || normalizeObsidianTarget(entity.fileName) == normalized)
        }
        if (sameFolder.isNotEmpty()) return sameFolder.distinctBy { it.filePath }
        return metadata.filter { entity ->
            !entity.isTrashed &&
                (normalizeObsidianTarget(entity.title) == normalized || normalizeObsidianTarget(entity.fileName) == normalized)
        }.distinctBy { it.filePath }
    }

    private fun NoteMetadataEntity.toWikilinkCandidate(): WikilinkCandidate =
        WikilinkCandidate(
            id = filePath,
            recordId = recordId,
            title = title,
            path = joinPath(folder, fileName),
            folder = folder,
        )

    private suspend fun resolvePendingLinksForTarget(entity: NoteEntity) = withContext(Dispatchers.IO) {
        reconcileWikilinkTargets(
            listOf(entity.title, entity.filePath, joinPath(entity.folder, entity.fileName)),
        )
    }

    private suspend fun reconcileWikilinkTargets(targets: Collection<String>) {
        val normalizedTargets = targets.map(::normalizeObsidianTarget).filter { it.isNotBlank() }.toSet()
        if (normalizedTargets.isEmpty()) return
        reconcileWikilinkResolutions {
            normalizedTargets.chunked(500).flatMap { noteLinkDao.getLinksToNormalized(it) }
        }
    }

    private suspend fun reconcileAllWikilinkResolutions() =
        reconcileWikilinkResolutions { noteLinkDao.getAllSync() }

    private suspend fun reconcileWikilinkResolutions(
        loadLinks: suspend () -> List<NoteLinkEntity>,
    ) = withContext(Dispatchers.IO) {
        noteLinkResolutionMutex.withLock {
            val links = loadLinks()
            if (links.isEmpty()) return@withLock
            val metadata = noteDao.getAllNoteMetadataSync()
            links.forEach { link ->
                val candidates = resolveWikilinkCandidates(link.targetNormalized, link.sourcePath, metadata)
                val resolved = candidates.singleOrNull()
                val status = when (candidates.size) {
                    0 -> NoteLinkResolutionStatus.UNRESOLVED
                    1 -> NoteLinkResolutionStatus.RESOLVED
                    else -> NoteLinkResolutionStatus.AMBIGUOUS
                }
                if (link.resolutionStatus != status || link.targetPath != resolved?.filePath || link.targetRecordId != resolved?.recordId) {
                    noteLinkDao.update(
                        link.copy(
                            targetRecordId = resolved?.recordId,
                            targetPath = resolved?.filePath,
                            resolutionStatus = status,
                        ),
                    )
                }
            }
            KardLeafLog.d("KardLeafWikiLinkTrace", "reconcile links=${links.size} metadata=${metadata.size}")
        }
    }

    private suspend fun scheduleNoteLinkIndex(entity: NoteEntity) {
        val sourceKey = entity.filePath
        val version = noteLinkSourceVersions.getOrPut(sourceKey) { AtomicLong() }.incrementAndGet()
        indexingScope.launch { fileTreeMutationMutex.withLock {
            runCatching {
                indexNoteLinksForEntity(entity, version = version)
                if (noteLinkSourceVersions[sourceKey]?.get() == version) {
                    reconcileAllWikilinkResolutions()
                }
            }.onFailure { error ->
                KardLeafLog.e("KardLeafWikiLinkTrace", "index failed sourcePath=${entity.filePath}", error)
            }
        }
        }
    }

    override suspend fun deleteNoteHistory(historyId: Long) { fileTreeMutationMutex.withLock {
        val noteId = noteHistoryDao.getHistoryById(historyId)?.noteId
        historyStore.delete(historyId)
        recordExternalBackup.syncHistory(noteId)
    } }

    override suspend fun restoreNoteHistory(
        noteId: String,
        historyId: Long,
    ): String =
        withContext(Dispatchers.IO) {
            if (!canRead(noteId)) return@withContext ""
            val current = noteDao.getNoteShellByPath(noteId) ?: return@withContext ""
            val recordId = resolveNoteRecordId(noteId)
            val history = noteHistoryDao.getHistoryById(historyId) ?: return@withContext ""
            if (history.noteId != recordId && history.noteId != noteId) return@withContext ""

            val restored =
                current.toNote().copy(
                    title = history.title,
                    content = history.content,
                    lastModified = Date(),
                )
            saveNote(restored, current.toNote().file, saveHistory = true)
        }

    private suspend fun privateRecordIds(): Set<String> =
        if (foldersUnlocked.value) emptySet() else noteDao.getProtectedRecordIds().toSet()

    override suspend fun getHistoryCleanupPreview(keep: Int): List<HistoryCleanupPreview> {
        val hidden = privateRecordIds()
        return historyStore.getCleanupPreview(keep).filter { canRead(it.noteId) && it.noteId !in hidden }
    }

    override suspend fun cleanupOldHistoryVersions() {
        fileTreeMutationMutex.withLock {
            val hidden = privateRecordIds()
            historyStore.cleanupOldVersions { canRead(it) && it !in hidden }
            recordExternalBackup.syncFullFromRoom()
        }
    }

    fun getNoteRemarks(noteId: String): Flow<List<NoteRemark>> = flow {
        if (!canRead(noteId)) return@flow emit(emptyList())
        val recordId = fileTreeMutationMutex.withLock { resolveNoteRecordId(noteId) }
        emitAll(noteRemarkDao.getRemarks(recordId).map { rows -> rows.map { it.toNoteRemark() } })
    }

    suspend fun getNoteFrontMatterProperties(noteId: String): List<NoteFormatUtils.FrontMatterProperty> =
        withContext(Dispatchers.IO) {
            if (!canRead(noteId)) return@withContext emptyList()
            val entity = noteDao.getNoteShellByPath(noteId) ?: return@withContext emptyList()
            val file = findNoteDocumentDirectFirst(entity, traceReason = "getNoteFrontMatterProperties")
                ?: findDocumentByPath(noteId, traceReason = "getNoteFrontMatterProperties.fallbackPath")
                ?: return@withContext emptyList()
            NoteFormatUtils.extractFrontMatterProperties(readTextOrNull(file) ?: return@withContext emptyList())
        }


    suspend fun getNoteTextStatsForProperties(noteId: String): NoteTextStats =
        withContext(Dispatchers.IO) {
            if (!canRead(noteId)) return@withContext NoteTextStats()
            val entity = noteDao.getNoteShellByPath(noteId) ?: return@withContext NoteTextStats()
            val file = findNoteDocumentDirectFirst(entity, traceReason = "getNoteTextStatsForProperties")
                ?: findDocumentByPath(noteId, traceReason = "getNoteTextStatsForProperties.fallbackPath")
            if (file != null && noteId.isJenc()) {
                NoteTextStats.fromText(readTextOrNull(file).orEmpty())
            } else if (file != null) {
                countTextStatsFromDocument(file)
            } else {
                NoteTextStats.fromText(entity.contentPreview)
            }
        }


    private fun countTextStatsFromDocument(file: DocumentFile): NoteTextStats {
        return try {
            context.contentResolver.openInputStream(file.uri)?.use { inputStream ->
                BufferedReader(inputStream.reader()).use { reader ->
                    NoteTextStats.fromLines(reader.lineSequence())
                }
            } ?: NoteTextStats()
        } catch (e: Exception) {
            KardLeafLog.e("RoomNoteRepository", "Exception counting markdown text stats.", e)
            NoteTextStats()
        }
    }

    suspend fun addNoteRemark(noteId: String, content: String): String? =
        withContext(Dispatchers.IO) { fileTreeMutationMutex.withLock {
            if (noteId.isBlank() || content.isBlank()) return@withLock null
            val recordId = resolveOrCreateNoteRecordIdForRemark(noteId) ?: return@withLock null
            val now = System.currentTimeMillis()
            noteRemarkDao.upsert(
                NoteRemarkEntity(
                    noteId = recordId,
                    content = content,
                    createdAtMs = now,
                    updatedAtMs = now,
                ),
            )
            recordExternalBackup.syncRemarks(recordId)
            recordId
        } }

    suspend fun updateNoteRemark(
        remarkId: Long,
        content: String,
    ) = withContext(Dispatchers.IO) { fileTreeMutationMutex.withLock {
        noteRemarkDao.updateContent(
            id = remarkId,
            content = content,
            updatedAtMs = System.currentTimeMillis(),
        )
        recordExternalBackup.syncRemarks(noteRemarkDao.getRemarkById(remarkId)?.noteId)
    } }

    suspend fun deleteNoteRemark(remarkId: Long) =
        withContext(Dispatchers.IO) { fileTreeMutationMutex.withLock {
            val noteId = noteRemarkDao.getRemarkById(remarkId)?.noteId
            noteRemarkDao.deleteById(remarkId)
            recordExternalBackup.syncRemarks(noteId)
        } }

    suspend fun deleteNoteRemarks(noteId: String) =
        withContext(Dispatchers.IO) { fileTreeMutationMutex.withLock {
            if (noteId.isBlank()) return@withLock
            val recordId = resolveNoteRecordId(noteId)
            noteRemarkDao.deleteByNoteId(noteId)
            if (recordId != noteId) {
                noteRemarkDao.deleteByNoteId(recordId)
            }
            recordExternalBackup.syncRemarks(noteId, recordId)
        } }

    suspend fun getRemarkNoteSummaries(): List<NoteRecordSummary> =
        withContext(Dispatchers.IO) {
            noteRemarkDao.getRemarkNoteSummaries(foldersUnlocked.value).filter { canRead(it.noteId) }
        }

    suspend fun getHistoryNoteSummaries(): List<NoteRecordSummary> =
        withContext(Dispatchers.IO) {
            noteHistoryDao.getHistoryNoteSummaries(foldersUnlocked.value).filter { canRead(it.noteId) }
        }

    suspend fun resolveRecordNotePath(recordKey: String): String? =
        withContext(Dispatchers.IO) {
            val key = recordKey.trim()
            if (key.isBlank()) return@withContext null

            noteDao.getNoteShellByRecordKey(key)?.let { return@withContext it.filePath.takeIf(::canRead) }

            // 只在用户点击记录但缓存索引还没建立时做一次兜底扫描，避免打开设置页时卡住。
            noteDao.getAllNoteMetadataSync().forEach { metadata ->
                val file = findDocumentByPath(metadata.filePath) ?: return@forEach
                val recordId = readKardLeafRecordId(file) ?: return@forEach
                if (recordId == key) {
                    noteDao.updateRecordId(metadata.filePath, recordId)
                    return@withContext metadata.filePath.takeIf(::canRead)
                }
            }
            null
        }

    private fun readKardLeafRecordId(file: DocumentFile): String? {
        return runCatching {
            if (file.name.orEmpty().isJenc()) {
                return@runCatching context.contentResolver.openInputStream(file.uri)?.use {
                    NoteFormatUtils.extractKardLeafId(markor.decrypt(it.readBytes()).decodeToString())
                }
            }
            context.contentResolver.openInputStream(file.uri)?.use { inputStream ->
                BufferedReader(inputStream.reader()).use { reader ->
                    val firstLine = reader.readLine() ?: return@use null
                    if (firstLine.trim() != "---") return@use null

                    val frontMatter = StringBuilder().append(firstLine).append('\n')
                    var lineCount = 1
                    while (lineCount < 80) {
                        val line = reader.readLine() ?: break
                        frontMatter.append(line).append('\n')
                        lineCount++
                        if (line.trim() == "---") break
                    }
                    NoteFormatUtils.extractKardLeafId(frontMatter.toString())
                }
            }
        }.getOrNull()
    }


    override suspend fun deleteNote(id: String) {
        deleteNoteWithResult(id)
    }

    suspend fun deleteNoteWithResult(id: String): Boolean =
        deleteNotesWithResult(listOf(id)).successIds.contains(id)

    override suspend fun deleteNotes(noteIds: List<String>) {
        deleteNotesWithResult(noteIds)
    }

    suspend fun deleteNotesWithResult(noteIds: List<String>): DeleteNotesResult =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock { deleteNotesWithResultLocked(noteIds) }
        }

    private suspend fun deleteNotesWithResultLocked(noteIds: List<String>): DeleteNotesResult {
        val requestedIds = noteIds.distinct()
        if (requestedIds.isEmpty()) {
            return DeleteNotesResult(successIds = emptyList(), failedIds = emptyList())
        }
        val entities = noteDao.getNoteShellsByPaths(requestedIds).filter { canRead(it.filePath) }
        if (entities.isEmpty()) {
            return DeleteNotesResult(successIds = emptyList(), failedIds = requestedIds)
        }

        val movedNotes = moveNoteEntitiesToTrash(entities)
        val successIds = movedNotes.map { it.sourcePath }
        if (successIds.isNotEmpty()) {
            successIds.forEach { prefsManager.setNotePinned(it, false) }
            successIds.forEach { prefsManager.setNoteFavorite(it, false) }
            markSyncDirty()
        }
        val successSet = successIds.toSet()

        return DeleteNotesResult(
            successIds = successIds,
            failedIds = requestedIds.filter { it !in successSet },
            restorableIds = movedNotes.map { it.trashPath },
        )
    }

    suspend fun deleteTrashedNotesPermanentlyWithResult(noteIds: List<String>): DeleteNotesResult =
        withContext(Dispatchers.IO) {
            val requestedIds = noteIds.distinct()
            if (requestedIds.isEmpty()) {
                return@withContext DeleteNotesResult(successIds = emptyList(), failedIds = emptyList())
            }
            val entitiesByPath = noteDao.getNoteShellsByPaths(requestedIds)
                .filter { it.isTrashed && canRead(it.filePath) }
                .associateBy { it.filePath }
            val successIds = mutableListOf<String>()

            requestedIds.forEach { id ->
                val entity = entitiesByPath[id] ?: return@forEach
                val file = findNoteDocument(entity)
                val deleted = file?.delete() ?: true
                if (deleted) {
                    successIds += id
                } else {
                    KardLeafLog.e("RoomNoteRepository", "Failed to permanently delete trashed note file: $id")
                }
            }

            if (successIds.isNotEmpty()) {
                successIds.forEach {
                    val recordId = entitiesByPath[it]?.recordId ?: it
                    noteLinkDao.deleteBySource(it, recordId)
                    noteLinkDao.markTargetUnresolved(it, recordId)
                    prefsManager.setNotePinned(it, false)
                    prefsManager.setNoteFavorite(it, false)
                    deleteNoteRecordsForPath(it, recordId)
                }
                noteDao.deleteNotesByPaths(successIds)
                markSyncDirty()
            }
            val successSet = successIds.toSet()

            DeleteNotesResult(
                successIds = successIds,
                failedIds = requestedIds.filter { it !in successSet },
            )
        }

    override suspend fun archiveNote(id: String) =
        fileTreeMutationMutex.withLock { withContext(Dispatchers.IO) {
            if (!canRead(id) || !moveNoteToSystemFolder(id, isArchive = true)) return@withContext
            noteDao.archiveNote(id)
            markSyncDirty()
        } }

    override suspend fun archiveNotes(noteIds: List<String>) =
        fileTreeMutationMutex.withLock { withContext(Dispatchers.IO) {
            val entities = noteDao.getNoteShellsByPaths(noteIds).filter { canRead(it.filePath) }
            if (entities.isEmpty()) return@withContext
            val movedEntities = moveNoteEntitiesToSystemFolder(entities, isArchive = true)
            if (movedEntities.isEmpty()) return@withContext
            noteDao.archiveNotes(movedEntities.map { it.filePath })
            markSyncDirty()
        } }

    override suspend fun restoreNote(id: String) =
        fileTreeMutationMutex.withLock { withContext(Dispatchers.IO) {
            if (!canRead(id)) return@withContext
            val entity = noteDao.getNoteShellByPath(id) ?: return@withContext
            val root = rootDir ?: return@withContext

            val folder = entity.folder
            val fileName = entity.fileName

            if (entity.isTrashed) {
                val trashRoot = getTrashRoot(root, create = false) ?: return@withContext
                val sourceFolder = findFolder(trashRoot, folder) ?: return@withContext
                val sourceFile = sourceFolder.findFile(fileName)?.takeIf { it.isFile } ?: return@withContext
                val targetFolder = getOrCreateFolder(root, folder) ?: return@withContext
                val restoredFileName = findAvailableFileName(
                    targetFolder = targetFolder,
                    preferredFileName = originalFileNameFromTrash(fileName),
                ) ?: return@withContext
                val restoredPath = joinPath(folder, restoredFileName)
                val restoredFile = moveMarkdownDocumentReturningTarget(
                    sourceFile = sourceFile,
                    targetFolder = targetFolder,
                    fileName = restoredFileName,
                    reason = "restoreNote",
                ) ?: return@withContext

                val roomUpdated = runCatching {
                    noteDao.restoreNoteFromTrashPath(
                        trashPath = id,
                        restoredPath = restoredPath,
                        restoredFileName = restoredFileName,
                    ) == 1
                }.onFailure { error ->
                    KardLeafLog.e("RoomNoteRepository", "restoreNote Room update failed: $id", error)
                }.getOrDefault(false)

                if (!roomUpdated) {
                    val rolledBack = moveMarkdownDocument(
                        sourceFile = restoredFile,
                        targetFolder = sourceFolder,
                        fileName = fileName,
                        reason = "restoreNote rollback",
                    )
                    KardLeafLog.e(
                        "RoomNoteRepository",
                        "restoreNote Room update rejected trash=$id restored=$restoredPath rolledBack=$rolledBack",
                    )
                    return@withContext
                }

                fileSignatures.remove(id)
                fileSignatures[restoredPath] = FileSignature(restoredFile.lastModified(), restoredFile.length())
                noteDao.getNoteByPath(restoredPath)?.let { scheduleNoteLinkIndex(it) }
                markSyncDirty()
                return@withContext
            }

            val archiveSource = findFolder(root, folder)?.findFile("Archived")?.findFile(fileName)
                ?: findArchiveNoteDocument(root, fileName)
            val targetFolder = getOrCreateFolder(root, folder) ?: return@withContext
            if (archiveSource == null || !moveMarkdownDocument(archiveSource, targetFolder, fileName, "restoreNote")) {
                return@withContext
            }

            noteDao.restoreNote(id)
            markSyncDirty()
        } }

    override suspend fun togglePinStatus(
        noteIds: List<String>,
        isPinned: Boolean,
    ) = withContext(Dispatchers.IO) {
        val entities = noteDao.getNoteShellsByPaths(noteIds).filter { canRead(it.filePath) && it.isPinned != isPinned }
        entities.forEach { entity ->
            prefsManager.setNotePinned(entity.filePath, isPinned)
        }
        noteDao.updatePinStatuses(entities.map { it.filePath }, isPinned)
    }

    override suspend fun toggleFavoriteStatus(
        noteIds: List<String>,
        isFavorite: Boolean,
    ) = withContext(Dispatchers.IO) {
        val entities = noteDao.getNoteShellsByPaths(noteIds).filter { canRead(it.filePath) && it.isFavorite != isFavorite && !it.isTrashed }
        entities.forEach { entity ->
            prefsManager.setNoteFavorite(entity.filePath, isFavorite)
        }
        noteDao.updateFavoriteStatuses(entities.map { it.filePath }, isFavorite)
    }

    override suspend fun moveNotes(
        notes: List<Note>,
        targetFolder: String,
    ) {
        moveNotesWithResult(notes, targetFolder)
    }

    suspend fun moveNotesWithResult(
        notes: List<Note>,
        targetFolder: String,
        allowNameConflict: Boolean = true,
        createTargetFolder: Boolean = true,
        rewriteRelativeImages: Boolean = true,
    ): List<MovedNotePath> = fileTreeMutationMutex.withLock {
        moveNotesLocked(notes, targetFolder, allowNameConflict, createTargetFolder, rewriteRelativeImages)
    }

    private suspend fun moveNotesLocked(
        notes: List<Note>,
        targetFolder: String,
        allowNameConflict: Boolean,
        createTargetFolder: Boolean,
        rewriteRelativeImages: Boolean,
    ): List<MovedNotePath> = withContext(Dispatchers.IO) {
        val root = rootDir ?: return@withContext emptyList()
        if (!canRead(targetFolder) || notes.any { !canRead(it.id) }) return@withContext emptyList()
        if (FolderLock.contains(targetFolder) && notes.any { it.id == TaskMarkdownStore.managedNotePath(prefsManager) }) {
            return@withContext emptyList()
        }
        val encrypting = FolderLock.encrypted(targetFolder) && notes.any { !it.file.name.isJenc() }
        if (encrypting && (markor.saved.isEmpty() || !recordExternalBackup.refreshFromExternalIfChanged(requireAll = true))) {
            protectionError.value = "无法加密并移动笔记，请检查加密密码、历史和备注。"
            return@withContext emptyList()
        }
        val movedPaths = mutableListOf<MovedNotePath>()

        notes.forEach {
            val fileName = it.file.name
            val sourceFolder = it.folder
            val isArchived = it.isArchived
            val isTrashed = it.isTrashed
            val isPinned = it.isPinned

            val sourceFile = findMoveSourceDocument(
                root = root,
                folder = sourceFolder,
                fileName = fileName,
                isArchived = isArchived,
                isTrashed = isTrashed,
                isPinned = isPinned,
            )

            var targetRoot =
                when {
                    isTrashed -> getTrashRoot(root, create = false)
                    else -> root
                }

            var targetFolderDoc = targetRoot?.let { rootFolder ->
                if (createTargetFolder) getOrCreateFolder(rootFolder, targetFolder)
                else findFolder(rootFolder, targetFolder)
            }

            if (isArchived && !isTrashed) {
                targetFolderDoc = targetFolderDoc?.findFile("Archived") ?: targetFolderDoc?.createDirectory("Archived")
            }

            if (sourceFile != null && targetFolderDoc != null) {
                try {
                    // 如果源和目标在同一文件夹，跳过
                    if (sourceFolder == targetFolder) {
                        return@forEach
                    }

                    val rawContent = readTextOrNull(sourceFile, bypassCache = true) ?: return@forEach
                    if (rawContent.isEmpty() && !fileName.isJenc() && sourceFile.length() > 0L) return@forEach
                    // RELATIVE 图片路径模式下，移动笔记时同步更新笔记内图片相对引用
                    val content =
                        if (rewriteRelativeImages && prefsManager.getImagePathMode() == PrefsManager.ImagePathMode.RELATIVE) {
                            rewriteRelativeImageRefs(rawContent, sourceFolder, targetFolder)
                        } else {
                            rawContent
                        }

                    // 文件名冲突处理：如果目标位置已有同名文件（且不是源文件本身），加 (1) (2) ... 后缀
                    val targetName = FolderLock.targetName(targetFolder, fileName)
                    var resolvedFileName = targetName
                    var counter = 1
                    val maxRetries = 100
                    if (!allowNameConflict && targetFolderDoc.findFile(targetName) != null) return@forEach
                    while (allowNameConflict && targetFolderDoc.findFile(resolvedFileName) != null && counter <= maxRetries) {
                        val dotIndex = fileName.removeSuffix(".jenc").lastIndexOf('.')
                        val baseName = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
                        val ext = if (dotIndex > 0) targetName.substring(dotIndex) else ""
                        resolvedFileName = "$baseName ($counter)$ext"
                        counter++
                    }

                    if (counter > maxRetries && targetFolderDoc.findFile(resolvedFileName) != null) return@forEach
                    val oldPath = joinPath(sourceFolder, fileName)
                    val newPath = joinPath(targetFolder, resolvedFileName)
                    val entity = getFullNoteEntityByPathForAudit(oldPath, "move-note-copy-cached-content") ?: return@forEach
                    val movedRecordId = NoteFormatUtils.extractKardLeafId(content)
                        ?: entity.recordId.takeUnless { id -> id == oldPath || id.isBlank() } ?: newPath
                    val newFile = targetFolderDoc.createFile(resolvedFileName.noteMime(), resolvedFileName)
                    if (newFile == null) {
                        KardLeafLog.e("RoomNoteRepository", "Failed to create moved note: $resolvedFileName")
                        return@forEach
                    }
                    try {
                        check(newFile.name == resolvedFileName) { "存储位置修改了目标名称" }
                        val password = when {
                            fileName.isJenc() -> textCache.password(sourceFile)
                            targetName.isJenc() -> markor.default
                            else -> null
                        }
                        writeNoteText(newFile, resolvedFileName, content, password)
                        check(readTextOrNull(newFile, bypassCache = true) == content) { "移动目标内容校验失败" }
                        if (targetName != fileName) {
                            encryptMovedRecords(oldPath, newPath, movedRecordId, checkNotNull(password))
                        }
                    } catch (e: Exception) {
                        KardLeafLog.e("RoomNoteRepository", "Failed to write moved note: $resolvedFileName", e)
                        newFile.delete()
                        return@forEach
                    }
                    if (!sourceFile.delete()) {
                        KardLeafLog.e("RoomNoteRepository", "Failed to delete moved source note: $fileName")
                        newFile.delete()
                        return@forEach
                    }

                    noteDao.deleteNoteByPath(oldPath)
                    val movedEntity = entity.copy(filePath = newPath, recordId = movedRecordId, folder = targetFolder, fileName = resolvedFileName)
                    noteLinkDao.deleteBySource(oldPath, entity.recordId)
                    noteLinkDao.markTargetUnresolved(oldPath, entity.recordId)
                    noteDao.insertNote(movedEntity)
                    scheduleNoteLinkIndex(movedEntity)
                    movedPaths += MovedNotePath(oldPath = oldPath, newPath = newPath)
                    if (isPinned) {
                        prefsManager.replacePinnedNotePath(oldPath, newPath)
                    }
                    if (entity.isFavorite) {
                        prefsManager.replaceFavoriteNotePath(oldPath, newPath)
                    }
                    if (movedRecordId == newPath) {
                        val movedHistory = noteHistoryDao.replaceNoteId(oldPath, newPath)
                        val movedRemarks = noteRemarkDao.replaceNoteId(oldPath, newPath)
                        syncRecordStoreAfterKeyChange(movedHistory, movedRemarks, oldPath, newPath)
                    } else {
                        val movedHistory = noteHistoryDao.replaceNoteId(oldPath, movedRecordId)
                        val movedRemarks = noteRemarkDao.replaceNoteId(oldPath, movedRecordId)
                        syncNoteRecordsWithResolvedId(newPath, movedRecordId)
                        syncRecordStoreAfterKeyChange(movedHistory, movedRemarks, oldPath, movedRecordId)
                    }
                } catch (e: Exception) {
                    KardLeafLog.e("RoomNoteRepository", "Failed to move note: $fileName", e)
                }
            }
        }
        if (movedPaths.isNotEmpty()) {
            markSyncDirty()
        }
        if (encrypting && movedPaths.size < notes.count { it.folder != targetFolder }) {
            protectionError.value = "部分笔记加密或移动失败，请检查文件、密码和存储权限。"
        }
        movedPaths
    }

    private class RecordIds(val histories: Set<String>, val remarks: Set<String>) {
        operator fun contains(key: String) = key in histories || key in remarks
    }

    private suspend fun existingRecordIds(keys: Set<String>): RecordIds {
        val histories = mutableSetOf<String>()
        val remarks = mutableSetOf<String>()
        for (batch in keys.chunked(500)) {
            histories.addAll(noteHistoryDao.getHistoryNoteIds(batch))
            remarks.addAll(noteRemarkDao.getRemarkNoteIds(batch))
        }
        return RecordIds(histories, remarks)
    }

    private suspend fun encryptMovedRecords(
        oldPath: String, newPath: String, key: String, password: String,
    ) {
        val records = existingRecordIds(setOf(oldPath, newPath, key))
        check(newPath !in records) { "目标记录已存在" }
        val history = markorRecordSource(records.histories, oldPath, key)
        val remark = markorRecordSource(records.remarks, oldPath, key)
        // Keep the old key until the move succeeds. The regular move then publishes the new key.
        for (id in setOfNotNull(history, remark)) {
            recordExternalBackup.convertRecords(id, history?.takeIf { it == id }, remark?.takeIf { it == id }, password)
        }
    }

    private val pendingConversions = context.getSharedPreferences("markor_pending", Context.MODE_PRIVATE)
    private fun conversionKey(path: String) = "$rootTreeUri\n$path"

    internal val hasMarkorPassword get() = markor.configured

    internal val markorPasswords get() = markor.saved

    internal suspend fun setMarkorPasswords(passwords: List<String>, refreshIndex: Boolean = true) = withContext(Dispatchers.IO) {
        fileTreeMutationMutex.withLock {
            check(rootDir != null && !pendingSyncRefresh()) { "请等待笔记库准备完成" }
            setMarkorPasswordsLocked(passwords, refreshIndex)
        }
    }

    private suspend fun setMarkorPasswordsLocked(passwords: List<String>, refreshIndex: Boolean) {
        val previous = markor.saved
        markor.replace(passwords)
        if (previous.any { it !in passwords }) clearTextCache()
        if (passwords != previous) recordExternalBackup.forgetRemovedPasswords()
        if (refreshIndex && passwords.any { it !in previous }) {
            val root = markor.root
            // Wait for any folder conversion in this mutation to finish before scanning.
            indexingScope.launch {
                fileTreeMutationMutex.withLock {
                    if (markor.root == root && prefsManager.getRootUri() == root) {
                        refreshNotesLocked(false, reloadMarkor = true)
                    }
                }
            }
        }
    }

    internal suspend fun unlockMarkor(path: String, password: String, remember: Boolean) = withContext(Dispatchers.IO) {
        fileTreeMutationMutex.withLock {
            check(canRead(path) && !pendingSyncRefresh()) { "笔记库暂不可用" }
            val note = checkNotNull(noteDao.getNoteShellByPath(path)) { "找不到加密笔记" }
            val file = checkNotNull(findNoteDocumentDirectFirst(note, "markor-password")) { "找不到加密文件" }
            val bytes = checkNotNull(context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() })
            val text = MarkorCipher.open(bytes, listOf(password)).bytes.decodeToString(throwOnInvalidSequence = true)
            if (remember) markor.replace((markor.saved + password).distinct()) else markor.useTemporarily(password)
            textCache.update(file, text, password)
            upsertNoteFromDocument(path, file, note, bypassCache = false)
            recordExternalBackup.loadFromExternalStore()
            Unit
        }
    }

    // Only folders discovered while scanning are queued. Never scan the vault on unlock.
    internal val automaticEncryption = MutableStateFlow<Set<String>>(emptySet())

    private fun queueEncryption(folders: Set<String>) {
        if (folders.isEmpty()) return
        val interrupted = prefsManager.markorBatch(markor.root)?.let { FolderLock.encryptionRoot(it.folder) }
        automaticEncryption.update { pending -> pending + folders.filterNot { it == interrupted } }
    }

    internal suspend fun convertMarkor(
        path: String,
        folder: Boolean,
        encrypt: Boolean,
        entered: String,
        remember: Boolean,
        resume: MarkorBatch?,
        progress: (Int, Int) -> Unit,
    ): MarkorConversionResult = withContext(Dispatchers.IO) {
        fileTreeMutationMutex.withLock {
            if (resume == null) checkConversionReady()
            if (folder) {
                check(FolderLock.encrypted(path) && (encrypt || resume != null)) { "请通过隐私仓库解除分类保护" }
            } else {
                check(canRead(path) && (encrypt || FolderLock.independentlyEncrypted(path))) { "此分类不允许单篇解密" }
            }
            if (resume != null) check(prefsManager.markorBatch(markor.root) == resume) { "转换任务已改变，请刷新笔记库" }
            convertMarkorLocked(path, folder, encrypt, entered, remember, resume, progress)
        }
    }

    private suspend fun convertMarkorLocked(
        path: String,
        folder: Boolean,
        encrypt: Boolean,
        entered: String = "",
        remember: Boolean = false,
        resume: MarkorBatch? = null,
        progress: (Int, Int) -> Unit,
    ): MarkorConversionResult {
        val vault = markor.root
        check(vault == prefsManager.getRootUri() && (resume == null ||
            (resume.root == vault && resume.folder == path && resume.encrypt == encrypt && folder))) { "笔记库或转换范围已改变" }
        val trial = entered.takeIf { !encrypt && it.isNotEmpty() && !markor.accepts(it) }
        check(markor.configured || trial != null) { "请先设置 Markor 文件密码" }
        check(!_isIndexing.value && !pendingSyncRefresh()) { "笔记库正在刷新，请稍后重试" }
        val root = checkNotNull(rootDir)
        val tree = checkNotNull(rootTreeUri)
        val task = TaskMarkdownStore.managedNotePath(prefsManager)
        val removing = folder && !encrypt
        if (removing) {
            check(FolderLock.isRoot(path) && FolderLock.encrypted(path))
            automaticEncryption.update { it - path }
        }
        val metadata = if (folder) noteDao.getNoteShellsInFolderTree(path) else {
            val counterpart = if (encrypt) "$path.jenc" else path.removeSuffix(".jenc")
            noteDao.getNoteShellsByPaths(listOf(path, counterpart))
        }
        val existingPaths = metadata.associateBy { it.filePath }
        val candidates = metadata.filter {
            val match = when {
                resume != null -> resume.includes(it.filePath)
                folder -> it.filePath.startsWith("$path/")
                else -> it.filePath == path && !it.isArchived && !it.isTrashed
            }
            match && it.filePath != task && it.fileName.isJenc() != encrypt
        }
        suspend fun finishConversion(success: Boolean) {
            if (removing && success) {
                try {
                    check(noteDao.getNoteShellsInFolderTree(path).none { it.fileName.isJenc() }) {
                        "分类中仍有未解密的笔记，已保留保护。请重新确认解密范围。"
                    }
                    applyProtectionRename(path, protectionDestination(path, FolderProtection.Encrypted))
                } finally {
                    currentCoroutineContext().ensureActive()
                    prefsManager.clearMarkorBatch(vault)
                }
            } else if (folder) prefsManager.clearMarkorBatch(vault)
        }
        if (candidates.isEmpty()) {
            finishConversion(true)
            return MarkorConversionResult("没有需要转换的笔记")
        }
        if (trial != null) markor.useTemporarily(trial)
        if (!recordExternalBackup.refreshFromExternalIfChanged(requireAll = true)) {
            if (trial != null) markor.discardTemporary(trial)
            error("历史或备注读取失败，请在安全设置中补齐密码并检查文件后重试")
        }
        fun targetName(note: NoteEntity) = if (encrypt) note.fileName + ".jenc" else note.fileName.removeSuffix(".jenc")
        val records = existingRecordIds(buildSet {
            for (note in candidates) {
                add(note.filePath)
                add(joinPath(note.folder, targetName(note)))
                add(note.recordId)
            }
        })
        val pinned = prefsManager.getPinnedNotePaths()
        val favorites = prefsManager.getFavoriteNotePaths()
        var done = 0
        var failed = 0
        var firstError = ""
        val batch = resume ?: if (folder) {
            MarkorBatch(vault, path, encrypt, candidates.mapTo(hashSetOf()) { it.filePath })
                .also(prefsManager::saveMarkorBatch)
        } else null
        fun reportProgress() {
            val attempted = done + failed
            progress(batch?.processed(candidates.size, attempted) ?: attempted, batch?.sources?.size ?: candidates.size)
        }
        reportProgress()
        // Keep SAF calls outside Room transactions and coalesce invalidations.
        val updates = mutableListOf<suspend () -> Unit>()
        val completed = mutableListOf<String>()
        val affectedTargets = mutableSetOf<String>()
        suspend fun publishBatch() {
            if (updates.isEmpty()) return
            database.withTransaction { updates.forEach { it() } }
            val editor = pendingConversions.edit()
            completed.forEach { editor.remove(it) }
            editor.apply()
            completed.clear()
            updates.clear()
        }
        try {
            for ((group, notes) in candidates.groupBy { Triple(it.folder, it.isTrashed, it.isArchived) }) {
                val (parentPath, trashed, archived) = group
                val (parent, children) = try {
                    val base = if (trashed) checkNotNull(getTrashRoot(root, create = false)) else root
                    val directory = if (archived && !trashed) joinPath(parentPath, "Archived") else parentPath
                    val dir = checkNotNull(findFolder(base, directory)) { "找不到分类目录" }
                    dir to querySafChildren(tree, DocumentsContract.getDocumentId(dir.uri), failOnError = true)
                        .associateBy { it.name }
                } catch (e: Exception) {
                    if (e is CancellationException || !folder) throw e
                    failed += notes.size
                    firstError = "分类目录和存储权限"
                    reportProgress()
                    continue
                }
                for (note in notes) {
                    currentCoroutineContext().ensureActive()
                    val old = note.filePath
                    val name = targetName(note)
                    val dest = joinPath(parentPath, name)
                    val marker = conversionKey(old)
                    val pending = pendingConversions.getString(marker, null)
                    val existing = children[name]
                    try {
                        val indexed = existingPaths[dest]
                        check(dest != task && (indexed == null || (existing != null && indexed.isArchived == archived && indexed.isTrashed == trashed))) { "目标已占用" }
                        check(existing != null || dest !in records) { "目标记录已存在" }
                        check(existing == null || pending != null) { "无法确认同名文件来源，已保留双方" }
                        val source = checkNotNull(children[note.fileName]) { "源文件不存在，请刷新笔记库" }
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, source.documentId)
                        val resolver = context.contentResolver
                        val input = checkNotNull(resolver.openInputStream(uri)?.use { it.readBytes() })
                        check(input.size.toLong() == source.size && !source.isDirectory) { "源文件大小发生变化" }
                        val target: DocumentFile
                        val password: String?
                        val output: ByteArray
                        if (existing != null) {
                            val targetUri = DocumentsContract.buildDocumentUriUsingTree(tree, existing.documentId)
                            check(targetUri != uri && !existing.isDirectory) { "目标文件冲突" }
                            target = checkNotNull(DocumentFile.fromSingleUri(context, targetUri))
                            output = checkNotNull(resolver.openInputStream(targetUri)?.use { it.readBytes() })
                            check(output.size.toLong() == existing.size) { "目标文件不完整，已保留双方" }
                            val matched = resumeMarkorPair(pending, if (encrypt) output else input,
                                if (encrypt) input else output, markor::open)
                            password = if (encrypt) matched else null
                        } else {
                            // Interrupted writes stay outside the note index until verified.
                            if (pending != null) children[".kl-$pending.tmp"]?.let { temp ->
                                check(!temp.isDirectory && DocumentsContract.deleteDocument(resolver,
                                    DocumentsContract.buildDocumentUriUsingTree(tree, temp.documentId))) { "无法清理转换临时文件" }
                            }
                            password = if (encrypt) markor.default else null
                            output = if (password != null) markor.encrypt(input, password) else markor.decrypt(input)
                            val fingerprint = conversionFingerprint(if (encrypt) output else input)
                            check(pendingConversions.edit().putString(marker, fingerprint).commit()) { "无法记录转换进度" }
                            val tempName = ".kl-$fingerprint.tmp"
                            val temp = checkNotNull(parent.createFile("application/octet-stream", tempName)) { "无法创建临时文件" }
                            check(temp.uri != uri && temp.name == tempName) { "临时文件冲突" }
                            checkNotNull(resolver.openOutputStream(temp.uri, "wt")).use { it.write(output) }
                            check(resolver.openInputStream(temp.uri)?.use { it.readBytes() }?.contentEquals(output) == true) {
                                "目标写入不完整"
                            }
                            check(temp.renameTo(name) && temp.name == name) { "无法发布目标文件" }
                            target = temp
                        }
                        val plain = if (encrypt) input else output
                        val id = if (note.recordId == old || source.lastModified != note.lastModifiedMs) {
                            NoteFormatUtils.extractKardLeafId(plain.decodeToString()) ?: old
                        } else note.recordId
                        val key = if (id == old) dest else id
                        // The file may contain a stable ID that has not reached Room yet.
                        val sources = if (key == dest || key == note.recordId) records else existingRecordIds(setOf(old, key))
                        val historyId = markorRecordSource(sources.histories, old, key)
                        val remarkId = markorRecordSource(sources.remarks, old, key)
                        val hasRecords = historyId != null || remarkId != null
                        if (hasRecords) {
                            recordExternalBackup.convertRecords(key, historyId, remarkId, password)
                        }
                        if (source.lastModified > 0) {
                            check(DocumentFile.fromSingleUri(context, uri)?.lastModified() == source.lastModified) {
                                "源文件已被外部修改，已保留双方"
                            }
                        }
                        val modified = target.lastModified()
                        if (existing != null) check(modified == existing.lastModified) { "目标已变化，已保留双方" }
                        check(DocumentsContract.deleteDocument(resolver, uri)) { "无法删除源文件，请重试" }
                        completed.add(marker)
                        updates.add {
                            if (dest in existingPaths) {
                                noteLinkDao.deleteBySource(dest, dest)
                                noteDao.deleteNoteByPath(dest)
                            }
                            val title = name.noteBaseName()
                            check(noteDao.renameNotePath(old, dest, name, title, modified) == 1)
                            if (id != note.recordId) noteDao.updateRecordId(dest, key)
                            noteLinkDao.renameSourcePath(old, dest)
                            noteLinkDao.markTargetUnresolved(old, id)
                            if (historyId == old) noteHistoryDao.replaceNoteId(old, key)
                            if (remarkId == old) noteRemarkDao.replaceNoteId(old, key)
                            affectedTargets.addAll(note.renamedWikilinkTargets(dest, name, title))
                            indexed?.let { affectedTargets.add(it.title) }
                        }
                        if (updates.size >= 40 || hasRecords) publishBatch()
                        val signature = fileSignatures.remove(old)
                        fileSignatures[dest] = if (source.lastModified == note.lastModifiedMs &&
                            (signature == null || signature.length == source.size)
                        ) FileSignature(modified, output.size.toLong()) else FileSignature(-1L, -1L)
                        if (old in pinned) prefsManager.replacePinnedNotePath(old, dest)
                        if (old in favorites) prefsManager.replaceFavoriteNotePath(old, dest)
                        done++
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        if (!folder && !encrypt && e is MarkorPasswordRequired) throw e
                        failed++
                        if (firstError.isEmpty()) firstError = if (folder) {
                            if (e is MarkorPasswordRequired) "文件加密密码或密文完整性" else "同名冲突、密码或读写权限"
                        } else e.message ?: "密码或读写错误"
                    }
                    reportProgress()
                    if (trial != null && done == 1 && remember && trial !in markor.saved) {
                        markor.replace(markor.saved + trial)
                    }
                }
            }
        } finally {
            if (trial != null && done == 0) markor.discardTemporary(trial)
            publishBatch()
            lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
            clearTextCache()
            markSyncDirty()
            if (!folder) check(refreshNotesLocked(false).success) { "转换后的目录刷新失败，请重新刷新笔记库" }
            reconcileWikilinkTargets(affectedTargets)
        }
        finishConversion(failed == 0)
        return if (failed == 0) MarkorConversionResult("已转换 $done 篇")
        else MarkorConversionResult("已转换 $done 篇，$failed 篇未完成。请检查 $firstError" +
            if (folder) "。分类仍受保护，请处理后重试。" else "", success = false)
    }

    override suspend fun refreshNotes(): RefreshResult =
        refreshNotesInternal(forceReloadIfMetadataUnchanged = false)

    suspend fun refreshNotesFromExternalChange(): RefreshResult =
        refreshNotesInternal(forceReloadIfMetadataUnchanged = true)

    // Wait for the index outside the file lock so a foreground save can run between reads.
    internal suspend fun refreshNotesForUser(): RefreshResult = refreshAndAwaitIndex(null)

    private suspend fun refreshAndAwaitIndex(syncedNames: Set<String>?): RefreshResult = coroutineScope {
        fileTreeMutationMutex.withLock { refreshNotesLocked(false, syncedNames, indexOwner = this@coroutineScope) }
    }

    // A registered subfolder can be backed by a persisted grant on its parent.
    // Resolve the exact document without rebinding the open library or loading its Room cache.
    internal fun registeredSyncRoot(root: String): DocumentFile {
        val uri = Uri.parse(root)
        val target = resolveRootDocument(uri)?.documentFile
        check(target != null && target.uri.authority == uri.authority &&
            resolveRootDocumentId(target.uri) == resolveRootDocumentId(uri) &&
            target.isDirectory && target.canRead() && target.canWrite()) { "请检查笔记库目录和读写授权" }
        return target
    }

    internal fun syncRoot(root: String): DocumentFile {
        val requested = Uri.parse(root)
        val opened = checkNotNull(rootDir) { "笔记库尚未准备完成" }
        check(root == prefsManager.getRootUri() && requested.authority == opened.uri.authority &&
            resolveRootDocumentId(requested) == currentRootDocumentId()) { "笔记库已切换，请重新预览" }
        return opened
    }

    internal suspend fun withSyncFileAccess(applying: Boolean, block: suspend () -> Unit) =
        com.kangle.kardleaf.data.task.TaskMarkdownStore.withSyncFileAccess {
            fileTreeMutationMutex.withLock {
                recordExternalBackup.withSyncFileAccess(applying) {
                    block()
                }
            }
        }

    internal suspend fun refreshAfterSync(writtenNames: Set<String>): RefreshResult {
        clearTextCache()
        invalidateThumbnailCaches()
        val recordsReady = fileTreeMutationMutex.withLock { recordExternalBackup.loadFromExternalStore(fromSync = true) }
        val result = refreshAndAwaitIndex(writtenNames)
        check(recordsReady) { "同步文件已保存，历史或备注缓存待修复；原缓存已保留" }
        return result
    }

    internal suspend fun refreshTasksAfterSync() {
        val tasks = TaskMarkdownStore(context, this).synchronizeAfterSync()
        check(tasks.success) { "同步文件已保存，任务缓存需要在任务页处理" }
    }

    internal suspend fun readTaskNoteAfterSync(path: String): Note? = fileTreeMutationMutex.withLock {
        // Only a missing row after the completed scan means the managed file is absent.
        val entity = noteDao.getNoteShellByPath(path) ?: return@withLock null
        check(canRead(path) && !entity.isTrashed && !entity.isArchived) { "任务清单不可用" }
        val file = findNoteDocumentDirectFirst(entity, traceReason = "syncTask")
            ?: findDocumentByPath(path, traceReason = "syncTask.fallbackPath")
            ?: throw IOException("任务清单读取失败")
        readNoteFromFileForEditor(entity, file)?.entity?.toNote() ?: throw IOException("任务清单读取失败")
    }

    private fun preserveExternalRecordsForSync(): Boolean =
        prefsManager.getRootUri()?.let { prefsManager.syncPreferences.configured(it) } == true

    internal fun pendingSyncRefresh(): Boolean = prefsManager.getRootUri()?.let {
        SyncGate.activeRoot == it || prefsManager.syncPreferences.needsRefresh(it)
    } == true

    suspend fun refreshSingleNoteByUri(
        uri: Uri,
        bypassCache: Boolean = true,
    ): Note? =
        withContext(Dispatchers.IO) {
            val path = relativeNotePathFromDocumentUri(uri) ?: run {
                return@withContext null
            }
            val file = DocumentFile.fromSingleUri(context, uri)?.takeIf { it.isFile }
            refreshSingleNoteByPathInternal(
                path = path,
                preferredFile = file,
                bypassCache = bypassCache,
            )
        }

    suspend fun refreshSingleNoteByPath(
        path: String,
        bypassCache: Boolean = true,
    ): Note? =
        withContext(Dispatchers.IO) {
            refreshSingleNoteByPathInternal(
                path = normalizeFolderPath(path),
                preferredFile = null,
                bypassCache = bypassCache,
            )
        }

    private suspend fun refreshSingleNoteByPathInternal(
        path: String,
        preferredFile: DocumentFile?,
        bypassCache: Boolean,
    ): Note? = fileTreeMutationMutex.withLock {
        if (pendingSyncRefresh()) return@withLock null
        if (FolderLock.isPrivateSubfolder(FolderLock.parent(path))) return@withLock null
        if (path.isBlank() || !isMarkdownTextFile(path.substringAfterLast("/"))) {
            return@withLock null
        }

        val existing = noteDao.getNoteShellByPath(path)
        val file =
            preferredFile?.takeIf { it.isFile }
                ?: existing?.let { findNoteDocumentDirectFirst(it, traceReason = "refreshSingleNoteByPath") }
                ?: findDocumentByPath(path, traceReason = "refreshSingleNoteByPath.fallbackPath")

        if (file == null || !file.isFile) {
            if (existing != null) {
                noteLinkDao.deleteBySource(path, existing.recordId)
                noteLinkDao.markTargetUnresolved(path, existing.recordId)
                val pending = pendingConversions.contains(conversionKey(path))
                if (!pending && !preserveExternalRecordsForSync()) deleteNoteRecordsForPath(path, existing.recordId)
                noteDao.deleteNoteByPath(path)
                if (pending) pendingConversions.edit().remove(conversionKey(path)).apply()
                reconcileAllWikilinkResolutions()
                fileSignatures.remove(path)
                prefsManager.setNotePinned(path, false)
                prefsManager.setNoteFavorite(path, false)
            }
            return@withLock null
        }

        val entity = try {
            upsertNoteFromDocument(path, file, existing, bypassCache)
        } catch (error: IOException) {
            if (!path.isJenc()) throw error
            return@withLock null
        }
        if (!path.isJenc()) FolderLock.encryptionRoot(entity.folder)?.let { queueEncryption(setOf(it)) }
        return@withLock entity.toNote().takeIf { canRead(path) }
    }

    private suspend fun upsertNoteFromDocument(
        path: String,
        file: DocumentFile,
        existing: NoteEntity?,
        bypassCache: Boolean,
    ): NoteEntity {
        val rawContent = readTextOrNull(file, bypassCache) ?: throw IOException("无法读取笔记")
        val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
        val parsedYamlTags = NoteFormatUtils.extractTags(frontMatter)
        val parsedRecordId = NoteFormatUtils.extractKardLeafId(frontMatter) ?: path
        val existingYamlTags = existing?.yamlTags?.let { NoteFormatUtils.tagsFromStorage(it) }.orEmpty()
        if (parsedYamlTags.isNotEmpty() || existingYamlTags.isNotEmpty()) {
            logYamlTagTrace("upsertNoteFromDocument path=$path parsedTags=$parsedYamlTags existingDbTags=$existingYamlTags rawLen=${rawContent.length} bypassCache=$bypassCache")
        }
        val fileName = file.name ?: path.substringAfterLast("/")
        val folderName = existing?.folder ?: path.substringBeforeLast("/", missingDelimiterValue = "")
        val lastModified = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        val length = file.length()
        val entity =
            NoteEntity(
                filePath = path,
                recordId = parsedRecordId,
                fileName = fileName,
                folder = folderName,
                title = fileName.noteBaseName(),
                contentPreview = frontMatter.cleanContent.take(200),
                content = frontMatter.cleanContent,
                lastModifiedMs = lastModified,
                createdAtMs = NoteFormatUtils.extractCreatedAt(frontMatter) ?: existing?.createdAtMs ?: lastModified,
                color = 0xFFFFFFFF,
                reminder = frontMatter.reminder,
                isPinned = prefsManager.isNotePinned(path),
                isFavorite = prefsManager.isNoteFavorite(path),
                isArchived = existing?.isArchived ?: false,
                isTrashed = existing?.isTrashed ?: false,
                deletedAtMs = existing?.deletedAtMs,
                firstImageReference = extractFirstImageReference(frontMatter.cleanContent).orEmpty(),
                yamlTags = NoteFormatUtils.tagsToStorage(parsedYamlTags),
            )
        noteDao.insertNote(entity)
        scheduleNoteLinkIndex(entity)
        fileSignatures[path] = FileSignature(lastModified, length)
        if (!entity.isTrashed) {
            labelDao.insertAll(folderPathWithParents(entity.folder).map { LabelEntity(it) })
        }
        return entity
    }

    private suspend fun refreshNotesInternal(forceReloadIfMetadataUnchanged: Boolean): RefreshResult =
        fileTreeMutationMutex.withLock { refreshNotesLocked(forceReloadIfMetadataUnchanged) }

    private suspend fun refreshNotesLocked(
        forceReloadIfMetadataUnchanged: Boolean,
        syncedNames: Set<String>? = null,
        reloadMarkor: Boolean = false,
        indexOwner: CoroutineScope? = null,
    ): RefreshResult =
        withContext(Dispatchers.IO) {
            val fromSync = syncedNames != null
            val manual = indexOwner != null && !fromSync
            if (!fromSync && pendingSyncRefresh()) {
                return@withContext RefreshResult(generation = refreshGeneration.get(), success = false)
            }
            val refreshStartMs = SystemClock.elapsedRealtime()
            val root = rootDir ?: run {
                logStartupPerf("refreshNotesInternal skip root=null force=$forceReloadIfMetadataUnchanged")
                return@withContext RefreshResult(generation = refreshGeneration.get(), success = false)
            }
            var indexingContinuesInBackground = false
            var refreshResult = RefreshResult(generation = refreshGeneration.get(), success = false)
            try {
                val generation = refreshGeneration.incrementAndGet()
                refreshResult = RefreshResult(generation = generation, success = false)
                _isIndexing.value = true
                logStartupPerf("refreshNotesInternal start force=$forceReloadIfMetadataUnchanged thread=${Thread.currentThread().name}")
                if (!fromSync && !recordExternalBackup.refreshFromExternalIfChanged()) {
                    KardLeafLog.w("RoomNoteRepository", "History/remarks refresh failed; keeping Room cache")
                }
                // 1. Get current DB state
                val dbLoadStartMs = SystemClock.elapsedRealtime()
                val dbNotes = noteDao.getAllNoteMetadataSync().associateBy { it.filePath }
                val dbPaths = dbNotes.keys
                val archivedNotesByFileName = dbNotes.values
                    .filter { it.isArchived && !it.isTrashed }
                    .groupBy({ it.fileName }, { it.folder })
                logStartupPerf(
                    "refreshNotesInternal db loaded count=${dbNotes.size} elapsed=${SystemClock.elapsedRealtime() - dbLoadStartMs}ms total=${SystemClock.elapsedRealtime() - refreshStartMs}ms",
                )

                // 2. Scan file system for file metadata and real folders.
                val fsFiles = mutableMapOf<String, FileMeta>()
                val fsFolders = mutableSetOf<String>()

                val scanStartMs = SystemClock.elapsedRealtime()
                try {
                    val usedFastScan = scanVaultMetaFast(root, fsFiles, fsFolders, archivedNotesByFileName)
                    if (!usedFastScan) {
                        check(!fromSync) { "同步刷新需要完整的目录扫描，已保留原缓存" }
                        // Scan root notes and user folders recursively.
                        scanFolderMeta(root, "", isArchived = false, isTrashed = false, fsFiles, fsFolders)
                        findFolder(root, FolderLock.PRIVATE_FOLDER)?.let {
                            scanFolderMeta(it, FolderLock.PRIVATE_FOLDER, false, false, fsFiles, fsFolders)
                        }
                        scanArchiveMeta(root, archivedNotesByFileName, fsFiles)

                        // Scan Trash root files and its label folders.
                        getTrashRoot(root, create = false)?.listFiles()?.let { trashChildren ->
                            trashChildren
                                .filter { it.isFile && isMarkdownTextFile(it.name.orEmpty()) }
                                .forEach { file ->
                                    val fileName = file.name ?: return@forEach
                                    val filePath = fileName
                                    if (fsFiles[filePath]?.isTrashed == false) {
                                        KardLeafLog.w("RoomNoteRepository", "trash scan collision kept active path=$filePath")
                                        return@forEach
                                    }
                                    fsFiles[filePath] =
                                        FileMeta(
                                            file = file,
                                            fileName = fileName,
                                            folderName = "",
                                            lastModified = file.lastModified(),
                                            length = file.length(),
                                            isPinned = false,
                                            isArchived = false,
                                            isTrashed = true,
                                        )
                                }
                            trashChildren.filter { it.isDirectory }.forEach { folder ->
                                folder.name?.let { name ->
                                    if (name == TASK_STORE_FOLDER) {
                                        folder.findFile("encrypted")?.takeIf { it.isDirectory }?.let {
                                            scanFolderMeta(it, FolderLock.PRIVATE_FOLDER, false, true, fsFiles, fsFolders)
                                        }
                                    } else {
                                        scanFolderMeta(folder, name, isArchived = false, isTrashed = true, fsFiles, fsFolders)
                                    }
                                }
                            }
                        }
                    }
                    logStartupPerf(
                        "refreshNotesInternal scan done files=${fsFiles.size} elapsed=${SystemClock.elapsedRealtime() - scanStartMs}ms total=${SystemClock.elapsedRealtime() - refreshStartMs}ms",
                    )
                } catch (e: Exception) {
                    KardLeafLog.e("RoomNoteRepository", "Error scanning root structure", e)
                    logStartupPerf("refreshNotesInternal scan failed elapsed=${SystemClock.elapsedRealtime() - scanStartMs}ms")
                    return@withContext refreshResult
                }

                val fsPaths = fsFiles.keys
                val toEncrypt = mutableSetOf<String>()

                // 3. Determine changes
                val toDelete = dbPaths.filter { !fsPaths.contains(it) }
                val metadataChangedPaths =
                    fsPaths.filter { path ->
                        val meta = fsFiles[path]!!
                        if (!path.isJenc()) FolderLock.encryptionRoot(meta.folderName)?.let(toEncrypt::add)
                        val dbNote = dbNotes[path]
                        val currentSignature = meta.signature
                        val previousSignature = fileSignatures[path]

                        dbNote == null || (reloadMarkor && path.isJenc()) || syncedNames?.contains(meta.fileName) == true ||
                            dbNote.fileName != meta.fileName || dbNote.folder != meta.folderName ||
                            meta.lastModified != dbNote.lastModifiedMs ||
                            meta.isArchived != dbNote.isArchived ||
                            meta.isTrashed != dbNote.isTrashed ||
                            (dbNote.contentPreview.isEmpty() && meta.length > 0L) ||
                            dbNote.firstImageReference == null ||
                            (previousSignature != null && previousSignature != currentSignature)
                    }

                val isLocalWriteCooldown =
                    SystemClock.elapsedRealtime() - lastLocalWriteElapsedMs < LOCAL_WRITE_OBSERVER_COOLDOWN_MS
                // After a process restart only the pending flag survives, not the list of written files.
                val shouldForceReloadAllContent = manual || (fromSync && SyncGate.activeRoot == null) ||
                    forceReloadIfMetadataUnchanged &&
                        !isLocalWriteCooldown &&
                        toDelete.isEmpty() &&
                        metadataChangedPaths.isEmpty() &&
                        fsPaths.isNotEmpty()

                val wikilinksNeedRebuild = !wikilinkPrefs.getBoolean(WIKILINK_REBUILD_V17_KEY, false)

                val toProcess =
                    if (shouldForceReloadAllContent || wikilinksNeedRebuild) {
                        fsPaths.toList()
                    } else {
                        metadataChangedPaths
                    }

                logStartupPerf(
                    "refreshNotesInternal diff db=${dbPaths.size} fs=${fsPaths.size} delete=${toDelete.size} changed=${metadataChangedPaths.size} " +
                        "toProcess=${toProcess.size} forceAll=$shouldForceReloadAllContent localCooldown=$isLocalWriteCooldown total=${SystemClock.elapsedRealtime() - refreshStartMs}ms",
                )

                if (shouldForceReloadAllContent) {
                    clearTextCache()
                }

                // 4. First phase: write metadata-only entities immediately.
                val newMetadataEntities = mutableListOf<NoteEntity>()
                // Keep the old timestamp with its preview until the file has been read successfully.
                metadataChangedPaths.forEach { path ->
                    val meta = fsFiles[path] ?: return@forEach
                    val existing = dbNotes[path]
                    if (existing == null) {
                        newMetadataEntities += buildMetadataOnlyEntity(meta)
                    } else if (existing.isArchived != meta.isArchived || existing.isTrashed != meta.isTrashed) {
                        val deletedAt = if (meta.isTrashed) existing.deletedAtMs ?: meta.lastModified else null
                        noteDao.updateArchiveAndTrashState(path, meta.isArchived, meta.isTrashed, deletedAt)
                    }
                }

                // 5. Update DB
                val dbWriteStartMs = SystemClock.elapsedRealtime()
                if (toDelete.isNotEmpty()) {
                    val finished = pendingConversions.edit()
                    toDelete.forEach { path ->
                        val recordId = dbNotes[path]?.recordId ?: path
                        noteLinkDao.deleteBySource(path, recordId)
                        noteLinkDao.markTargetUnresolved(path, recordId)
                        // A completed SAF conversion may precede its batched Room rename.
                        val counterpart = if (path.isJenc()) path.removeSuffix(".jenc") else "$path.jenc"
                        if (counterpart in fsPaths && pendingConversions.contains(conversionKey(path))) {
                            prefsManager.replacePinnedNotePath(path, counterpart)
                            prefsManager.replaceFavoriteNotePath(path, counterpart)
                            finished.remove(conversionKey(path))
                        } else if (!preserveExternalRecordsForSync()) {
                            // A directory outside the scanner's scope is not evidence its files were deleted.
                            val unscanned = dbNotes[path]?.folder.orEmpty().split('/').any {
                                it.startsWith('.') && it != TASK_STORE_FOLDER && !FolderLock.isMarker(it)
                            }
                            if (!unscanned) deleteNoteRecordsForPath(path, recordId)
                        }
                    }
                    noteDao.deleteNotesByPaths(toDelete)
                    finished.apply()
                    reconcileAllWikilinkResolutions()
                }
                if (newMetadataEntities.isNotEmpty()) {
                    noteDao.insertNotes(newMetadataEntities)
                }

                logStartupPerf(
                    "refreshNotesInternal db write done new=${newMetadataEntities.size} delete=${toDelete.size} " +
                        "elapsed=${SystemClock.elapsedRealtime() - dbWriteStartMs}ms total=${SystemClock.elapsedRealtime() - refreshStartMs}ms",
                )

                // 6. Sync Labels (Simple approach: rebuild from current valid notes)
                // Ideally we'd do this incrementally too, but labels are lightweight.
                val currentLabels = mutableSetOf<String>()
                try {
                    currentLabels.addAll(fsFolders)
                    fsFiles.values
                        .filter { !it.isTrashed }
                        .forEach { meta ->
                            currentLabels.addAll(folderPathWithParents(meta.folderName))
                        }

                    // Update labels in DB
                    // We can just nuke and rebuild labels as they are just folder names
                    database.withTransaction {
                        labelDao.deleteAll()
                        labelDao.insertAll(currentLabels.map { LabelEntity(it) })
                    }
                } catch (e: Exception) {
                    KardLeafLog.e("RoomNoteRepository", "Error syncing labels", e)
                }

                fileSignatures.clear()
                fileSignatures.putAll(fsFiles.mapValues { it.value.signature })

                refreshResult =
                    RefreshResult(
                        generation = generation,
                        addedPaths = metadataChangedPaths.filterTo(linkedSetOf()) { path -> dbNotes[path] == null },
                        modifiedPaths = metadataChangedPaths.filterTo(linkedSetOf()) { path -> dbNotes[path] != null },
                        deletedPaths = toDelete.toSet(),
                    )

                queueEncryption(toEncrypt)
                if (toProcess.isNotEmpty()) {
                    val contentTargets = toProcess.mapNotNull { path -> fsFiles[path]?.let { path to it } }
                    indexingContinuesInBackground = true
                    _isIndexing.value = true
                    logStartupPerf(
                        "refreshNotesInternal indexing scheduled targets=${contentTargets.size} bypassCache=$shouldForceReloadAllContent total=${SystemClock.elapsedRealtime() - refreshStartMs}ms",
                    )
                    (indexOwner ?: indexingScope).launch(Dispatchers.IO) {
                        val indexingStartMs = SystemClock.elapsedRealtime()
                        try {
                            indexNoteContentInBackground(
                                targets = contentTargets,
                                existing = dbNotes,
                                bypassCache = fromSync || shouldForceReloadAllContent,
                                generation = generation,
                                strict = indexOwner != null,
                            )
                            if (wikilinksNeedRebuild && generation == refreshGeneration.get()) {
                                wikilinkPrefs.edit().putBoolean(WIKILINK_REBUILD_V17_KEY, true).apply()
                            }
                        } finally {
                            if (generation == refreshGeneration.get()) _isIndexing.value = false
                            logStartupPerf(
                                "indexing done targets=${contentTargets.size} elapsed=${SystemClock.elapsedRealtime() - indexingStartMs}ms",
                            )
                        }
                    }
                } else {
                    logStartupPerf("refreshNotesInternal indexing not needed total=${SystemClock.elapsedRealtime() - refreshStartMs}ms")
                }
            } catch (e: Exception) {
                KardLeafLog.e("RoomNoteRepository", "Critical error in refreshNotes", e)
                if (fromSync || manual) refreshResult = refreshResult.copy(success = false)
            } finally {
                if (!indexingContinuesInBackground) {
                    _isIndexing.value = false
                }
                logStartupPerf(
                    "refreshNotesInternal done generation=${refreshResult.generation} success=${refreshResult.success} " +
                        "added=${refreshResult.addedPaths.size} modified=${refreshResult.modifiedPaths.size} " +
                        "deleted=${refreshResult.deletedPaths.size} total=${SystemClock.elapsedRealtime() - refreshStartMs}ms",
                )
            }
            refreshResult
        }

    private fun buildMetadataOnlyEntity(meta: FileMeta): NoteEntity {
        val path = joinPath(meta.folderName, meta.fileName)
        return NoteEntity(
            filePath = path,
            fileName = meta.fileName,
            folder = meta.folderName,
            title = meta.fileName.noteBaseName(),
            contentPreview = "",
            content = "",
            lastModifiedMs = meta.lastModified,
            color = 0xFFFFFFFF,
            isPinned = prefsManager.isNotePinned(path),
            isFavorite = prefsManager.isNoteFavorite(path),
            isArchived = meta.isArchived,
            isTrashed = meta.isTrashed,
            deletedAtMs = if (meta.isTrashed) meta.lastModified else null,
        )
    }

    private suspend fun indexNoteContentInBackground(
        targets: List<Pair<String, FileMeta>>,
        existing: Map<String, NoteMetadataEntity>,
        bypassCache: Boolean,
        generation: Long,
        strict: Boolean = false,
    ) {
        var failedReads = 0
        fun isCurrent(): Boolean {
            val current = generation == refreshGeneration.get()
            check(current || !strict) { "索引被新一轮刷新替代" }
            return current
        }
        targets.chunked(25).forEachIndexed { batchIndex, batch ->
            val batchStartMs = SystemClock.elapsedRealtime()
            val notesToUpsert =
                batch.mapNotNull { (path, meta) ->
                    if (path.isJenc() && !markor.configured) return@mapNotNull null
                    try {
                        val rawContent = fileTreeMutationMutex.withLock {
                            if (!isCurrent()) return
                            if (fileSignatures[path] !== meta.signature) return@mapNotNull null
                            textCache.read(meta.file, bypassCache, reportFailure = true)
                        } ?: throw IOException("笔记读取失败，已保留原缓存")
                        val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
                        val parsedYamlTags = NoteFormatUtils.extractTags(frontMatter)
                        val parsedRecordId = NoteFormatUtils.extractKardLeafId(frontMatter) ?: path
                        val existingYamlTags = existing[path]?.yamlTags?.let { NoteFormatUtils.tagsFromStorage(it) }.orEmpty()
                        if (parsedYamlTags.isNotEmpty() || existingYamlTags.isNotEmpty()) {
                            logYamlTagTrace("indexNoteContent path=$path parsedTags=$parsedYamlTags existingDbTags=$existingYamlTags rawLen=${rawContent.length} bypassCache=$bypassCache")
                        }
                        NoteEntity(
                            filePath = path,
                            recordId = parsedRecordId,
                            fileName = meta.fileName,
                            folder = meta.folderName,
                            title = meta.fileName.noteBaseName(),
                            contentPreview = frontMatter.cleanContent.take(200),
                            content = frontMatter.cleanContent,
                            lastModifiedMs = meta.lastModified,
                            createdAtMs = NoteFormatUtils.extractCreatedAt(frontMatter) ?: existing[path]?.createdAtMs ?: meta.lastModified,
                            color = 0xFFFFFFFF,
                            reminder = frontMatter.reminder,
                            isPinned = prefsManager.isNotePinned(path),
                            isFavorite = prefsManager.isNoteFavorite(path),
                            isArchived = meta.isArchived,
                            isTrashed = meta.isTrashed,
                            deletedAtMs = if (meta.isTrashed) existing[path]?.deletedAtMs ?: meta.lastModified else null,
                            firstImageReference = extractFirstImageReference(frontMatter.cleanContent).orEmpty(),
                            yamlTags = NoteFormatUtils.tagsToStorage(parsedYamlTags),
                        )
                    } catch (_: MarkorPasswordRequired) {
                        null
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        failedReads++
                        if (!strict) KardLeafLog.e("RoomNoteRepository", "Error indexing file: $path", e)
                        null
                    }
                }
            if (notesToUpsert.isNotEmpty()) fileTreeMutationMutex.withLock {
                if (!isCurrent()) return
                // A save replaces its signature object even when the provider reuses size and timestamp.
                val scanned = batch.toMap()
                val currentByPath = noteDao.getNoteShellsByPaths(notesToUpsert.map { it.filePath }).associateBy { it.filePath }
                val freshNotes = notesToUpsert.filter { note ->
                    val current = currentByPath[note.filePath] ?: return@filter false
                    val before = existing[note.filePath]
                    fileSignatures[note.filePath] === scanned.getValue(note.filePath).signature &&
                        current.lastModifiedMs == (before?.lastModifiedMs ?: note.lastModifiedMs) &&
                        current.fileName == (before?.fileName ?: note.fileName) &&
                        current.folder == (before?.folder ?: note.folder) &&
                        current.isArchived == note.isArchived && current.isTrashed == note.isTrashed
                }
                if (freshNotes.isNotEmpty()) {
                    noteDao.insertNotes(freshNotes)
                    val metadata = noteDao.getAllNoteMetadataSync()
                    freshNotes.forEach { entity ->
                        val sourceKey = entity.filePath
                        val version = noteLinkSourceVersions.getOrPut(sourceKey) { AtomicLong() }.incrementAndGet()
                        runCatching { indexNoteLinksForEntity(entity, metadata, version) }
                            .onFailure { error -> if (strict) throw error; KardLeafLog.e("KardLeafWikiLinkTrace", "index batch failed sourcePath=${entity.filePath}", error) }
                    }
                    runCatching { reconcileAllWikilinkResolutions() }
                        .onFailure { error -> if (strict) throw error; KardLeafLog.e("KardLeafWikiLinkTrace", "reconcile batch failed", error) }
                }
            }
            val batchElapsedMs = SystemClock.elapsedRealtime() - batchStartMs
            if (batchIndex < 8 || batchElapsedMs >= 40L) {
                logStartupPerf(
                    "indexing batch#${batchIndex + 1} size=${batch.size} upsert=${notesToUpsert.size} elapsed=${batchElapsedMs}ms",
                )
            }
        }
        // Keep the retry flag, but do not let one unreadable file starve later batches.
        if (strict) check(failedReads == 0) { "有 $failedReads 篇笔记读取失败，已保留原缓存" }
    }

    private data class FileMeta(
        val file: DocumentFile,
        val fileName: String,
        val folderName: String,
        val lastModified: Long,
        val length: Long,
        val isPinned: Boolean,
        val isArchived: Boolean,
        val isTrashed: Boolean,
    ) {
        val signature = FileSignature(lastModified = lastModified, length = length)
    }

    private data class SafChild(
        val documentId: String,
        val name: String,
        val mimeType: String,
        val lastModified: Long,
        val size: Long,
    ) {
        val isDirectory: Boolean
            get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private fun scanVaultMetaFast(
        root: DocumentFile,
        output: MutableMap<String, FileMeta>,
        folderOutput: MutableSet<String>,
        archivedNotesByFileName: Map<String, List<String>>,
    ): Boolean {
        val treeUri = rootTreeUri ?: return false
        val rootDocumentId = currentRootDocumentId() ?: return false

        scanSafFolderMeta(
            treeUri = treeUri,
            documentId = rootDocumentId,
            folderName = "",
            isArchived = false,
            isTrashed = false,
            output = output,
            folderOutput = folderOutput,
        )
        scanSafArchiveMeta(treeUri, rootDocumentId, archivedNotesByFileName, output)

        val trashName = prefsManager.getTrashFolderName()
        val trashDocumentId =
            findSafChildDirectoryId(treeUri, rootDocumentId, trashName, failOnError = true)
                ?: if (trashName != "Trash") {
                    findSafChildDirectoryId(treeUri, rootDocumentId, "Trash", failOnError = true)
                } else {
                    null
                }
        if (trashDocumentId != null) {
            val trashChildren = querySafChildren(treeUri, trashDocumentId, failOnError = true)
            scanPrivateFolder(treeUri, trashChildren, true, output, folderOutput)
            trashChildren
                .filter { !it.isDirectory && isMarkdownTextFile(it.name) }
                .forEach { child ->
                    addSafFileMeta(
                        treeUri = treeUri,
                        child = child,
                        folderName = "",
                        isPinned = false,
                        isArchived = false,
                        isTrashed = true,
                        output = output,
                    )
                }
            trashChildren
                .filter { it.isDirectory }
                .filter { it.name.isNotBlank() && (!it.name.startsWith(".") || FolderLock.isMarker(it.name)) }
                .forEach { folder ->
                    scanSafFolderMeta(
                        treeUri = treeUri,
                        documentId = folder.documentId,
                        folderName = folder.name,
                        isArchived = false,
                        isTrashed = true,
                        output = output,
                        folderOutput = folderOutput,
                    )
                }
        }

        return true
    }

    private fun scanSafArchiveMeta(
        treeUri: Uri,
        rootDocumentId: String,
        archivedNotesByFileName: Map<String, List<String>>,
        output: MutableMap<String, FileMeta>,
    ) {
        val systemDocumentId = findSafChildDirectoryId(treeUri, rootDocumentId, ".KardLeaf", failOnError = true) ?: return
        querySafChildren(treeUri, systemDocumentId, failOnError = true)
            .firstOrNull { !it.isDirectory && it.name == TASK_STORE_FILE }
            ?.let { taskFile ->
                addSafFileMeta(
                    treeUri = treeUri,
                    child = taskFile,
                    folderName = TASK_STORE_FOLDER,
                    isPinned = false,
                    isArchived = false,
                    isTrashed = false,
                    output = output,
                )
            }
        val archiveDocumentId = findSafChildDirectoryId(treeUri, systemDocumentId, "Archive", failOnError = true) ?: return
        querySafChildren(treeUri, archiveDocumentId, failOnError = true)
            .filter { !it.isDirectory && isMarkdownTextFile(it.name) }
            .forEach { child ->
                val folderName = FolderLock.globalArchiveFolder(archivedNotesByFileName[child.name]) {
                    output[joinPath(it, child.name)]?.isArchived == true
                }
                val path = joinPath(folderName, child.name)
                if (path in output) {
                    KardLeafLog.w("RoomNoteRepository", "archive scan collision kept existing path=$path")
                    return@forEach
                }
                addSafFileMeta(
                    treeUri = treeUri,
                    child = child,
                    folderName = folderName,
                    isPinned = false,
                    isArchived = true,
                    isTrashed = false,
                    output = output,
                )
            }
    }

    private fun scanPrivateFolder(
        treeUri: Uri,
        children: List<SafChild>,
        trashed: Boolean,
        output: MutableMap<String, FileMeta>,
        folderOutput: MutableSet<String>,
    ) {
        val system = children.firstOrNull { it.isDirectory && it.name == TASK_STORE_FOLDER } ?: return
        val encrypted = findSafChildDirectoryId(treeUri, system.documentId, "encrypted", failOnError = true) ?: return
        scanSafFolderMeta(treeUri, encrypted, FolderLock.PRIVATE_FOLDER, false, trashed, output, folderOutput)
    }

    private fun scanSafFolderMeta(
        treeUri: Uri,
        documentId: String,
        folderName: String,
        isArchived: Boolean,
        isTrashed: Boolean,
        output: MutableMap<String, FileMeta>,
        folderOutput: MutableSet<String>,
    ) {
        if (!isTrashed) {
            folderOutput.addAll(folderPathWithParents(folderName))
        }
        val children = querySafChildren(treeUri, documentId, failOnError = true)
        if (folderName.isEmpty()) scanPrivateFolder(treeUri, children, isTrashed, output, folderOutput)

        children
            .asSequence()
            .filter { !it.isDirectory && isMarkdownTextFile(it.name) }
            .forEach { child ->
                addSafFileMeta(
                    treeUri = treeUri,
                    child = child,
                    folderName = folderName,
                    isPinned = false,
                    isArchived = isArchived,
                    isTrashed = isTrashed,
                    output = output,
                )
            }

        if (!isArchived && !isTrashed) {
            children
                .firstOrNull { it.isDirectory && it.name == "Archived" }
                ?.let { archivedFolder ->
                    querySafChildren(treeUri, archivedFolder.documentId, failOnError = true)
                        .asSequence()
                        .filter { !it.isDirectory && isMarkdownTextFile(it.name) }
                        .forEach { child ->
                            addSafFileMeta(
                                treeUri = treeUri,
                                child = child,
                                folderName = folderName,
                                isPinned = false,
                                isArchived = true,
                                isTrashed = false,
                                output = output,
                            )
                        }
                }
        }

        if (folderName == FolderLock.PRIVATE_FOLDER) return
        children
            .asSequence()
            .filter { it.isDirectory }
            .filter { child -> isUserLabelFolderName(child.name) }
            .forEach { child ->
                scanSafFolderMeta(
                    treeUri = treeUri,
                    documentId = child.documentId,
                    folderName = joinPath(folderName, child.name),
                    isArchived = isArchived,
                    isTrashed = isTrashed,
                    output = output,
                    folderOutput = folderOutput,
                )
            }
    }

    private fun addSafFileMeta(
        treeUri: Uri,
        child: SafChild,
        folderName: String,
        isPinned: Boolean,
        isArchived: Boolean,
        isTrashed: Boolean,
        output: MutableMap<String, FileMeta>,
    ) {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.documentId)
        val file = DocumentFile.fromSingleUri(context, docUri)
        if (file == null) {
            return
        }
        val filePath = joinPath(folderName, child.name)
        if (isTrashed && output[filePath]?.isTrashed == false) {
            KardLeafLog.w("RoomNoteRepository", "trash scan collision kept active path=$filePath")
            return
        }
        output[filePath] =
            FileMeta(
                file = file,
                fileName = child.name,
                folderName = folderName,
                lastModified = child.lastModified,
                length = child.size,
                isPinned = isPinned,
                isArchived = isArchived,
                isTrashed = isTrashed,
            )
    }

    private fun querySafChildren(
        treeUri: Uri,
        documentId: String,
        failOnError: Boolean = false,
    ): List<SafChild> {
        val startMs = SystemClock.elapsedRealtime()
        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val projection =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE,
            )
        return runCatching {
            val queryStartMs = SystemClock.elapsedRealtime()
            val result =
                context.contentResolver.query(childUri, projection, null, null, null)?.use { cursor ->
                    val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val result = mutableListOf<SafChild>()
                    while (cursor.moveToNext()) {
                        val childDocumentId = cursor.getStringOrNull(idIndex) ?: continue
                        val name = cursor.getStringOrNull(nameIndex) ?: continue
                        val mimeType = cursor.getStringOrNull(mimeIndex).orEmpty()
                        result +=
                            SafChild(
                                documentId = childDocumentId,
                                name = name,
                                mimeType = mimeType,
                                lastModified = cursor.getLongOrZero(modifiedIndex),
                                size = cursor.getLongOrZero(sizeIndex),
                            )
                    }
                    result
                } ?: if (failOnError) {
                    error("SAF query returned no cursor for $documentId")
                } else {
                    emptyList()
                }
            val elapsedMs = SystemClock.elapsedRealtime() - startMs
            if (elapsedMs >= 48L || result.size >= 100) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external querySafChildren documentId=$documentId count=${result.size} " +
                        "queryElapsed=${SystemClock.elapsedRealtime() - queryStartMs}ms totalElapsed=${elapsedMs}ms",
                )
            }
            result
        }.getOrElse { error ->
            KardLeafLog.w(
                OPEN_PATH_PROBE_TAG,
                "external querySafChildren failed documentId=$documentId elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                error,
            )
            if (failOnError) throw IllegalStateException("SAF scan failed for $documentId", error)
            emptyList()
        }
    }

    private fun findSafChildDirectoryId(
        treeUri: Uri,
        parentDocumentId: String,
        name: String,
        failOnError: Boolean = false,
    ): String? =
        querySafChildren(treeUri, parentDocumentId, failOnError = failOnError)
            .firstOrNull { it.isDirectory && it.name == name }
            ?.documentId

    private fun android.database.Cursor.getStringOrNull(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index) else null

    private fun android.database.Cursor.getLongOrZero(index: Int): Long =
        if (index >= 0 && !isNull(index)) getLong(index) else 0L

    private fun relativeNotePathFromDocumentUri(uri: Uri): String? {
        val treeUri = rootTreeUri ?: return null
        val rootDocumentId = currentRootDocumentId() ?: return null
        val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        if (documentId == rootDocumentId) return null
        if (!documentId.startsWith("$rootDocumentId/")) return null
        val relativePath = normalizeFolderPath(documentId.removePrefix("$rootDocumentId/"))
        if (FolderLock.isPrivateSubfolder(FolderLock.parent(relativePath))) return null
        return relativePath.takeIf { isMarkdownTextFile(it.substringAfterLast("/")) }
    }

    private fun findDocumentByPath(
        path: String,
        traceReason: String? = null,
    ): DocumentFile? {
        val startMs = SystemClock.elapsedRealtime()
        val root = rootDir ?: run {
            if (traceReason != null) {
                KardLeafLog.w(OPEN_PATH_PROBE_TAG, "external findDocumentByPath noRoot reason=$traceReason path=$path")
            }
            return null
        }
        val normalized = normalizeFolderPath(path)
        val folder = normalized.substringBeforeLast("/", missingDelimiterValue = "")
        val fileName = normalized.substringAfterLast("/")
        if (traceReason != null) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external findDocumentByPath start reason=$traceReason path=$path folder=$folder fileName=$fileName",
            )
        }
        val folderStartMs = SystemClock.elapsedRealtime()
        val parentFolder = findFolder(root, folder, traceReason = traceReason?.let { "$it.parent" })
        val folderElapsedMs = SystemClock.elapsedRealtime() - folderStartMs
        val findFileStartMs = SystemClock.elapsedRealtime()
        val result = parentFolder?.findFile(fileName)?.takeIf { it.isFile }
        val findFileElapsedMs = SystemClock.elapsedRealtime() - findFileStartMs
        if (traceReason != null || folderElapsedMs >= 16L || findFileElapsedMs >= 16L) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external findDocumentByPath done reason=${traceReason ?: "slow"} path=$path folder=$folder fileName=$fileName " +
                    "parentFound=${parentFolder != null} fileFound=${result != null} folderElapsed=${folderElapsedMs}ms " +
                    "findFileElapsed=${findFileElapsedMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
        }
        return result
    }

    private fun isMarkdownTextFile(fileName: String): Boolean =
        fileName.removeSuffix(".jenc").let { it.endsWith(".md", true) || it.endsWith(".txt", true) }

    private fun addFileNameMarker(
        fileName: String,
        marker: String,
    ): String {
        val extensionIndex = fileName.removeSuffix(".jenc").lastIndexOf('.').takeIf { it > 0 } ?: fileName.length
        return fileName.substring(0, extensionIndex) + marker + fileName.substring(extensionIndex)
    }

    private fun findAvailableTrashFileName(
        targetFolder: DocumentFile,
        preferredFileName: String,
    ): String? {
        if (targetFolder.findFile(preferredFileName) == null) return preferredFileName

        val timestamp = System.currentTimeMillis()
        for (index in 0 until 100) {
            val suffix = if (index == 0) "$TRASH_FILE_MARKER$timestamp" else "$TRASH_FILE_MARKER$timestamp-$index"
            val candidate = addFileNameMarker(preferredFileName, suffix)
            if (targetFolder.findFile(candidate) == null) return candidate
        }
        KardLeafLog.e("RoomNoteRepository", "moveNoteToTrash failed to allocate target name: $preferredFileName")
        return null
    }

    private fun originalFileNameFromTrash(fileName: String): String {
        val markerIndex = fileName.lastIndexOf(TRASH_FILE_MARKER)
        if (markerIndex <= 0) return fileName
        val extensionIndex = fileName.removeSuffix(".jenc").lastIndexOf('.')
        if (extensionIndex <= markerIndex + TRASH_FILE_MARKER.length) return fileName
        return fileName.substring(0, markerIndex) + fileName.substring(extensionIndex)
    }

    private fun findAvailableFileName(
        targetFolder: DocumentFile,
        preferredFileName: String,
    ): String? {
        if (targetFolder.findFile(preferredFileName) == null) return preferredFileName

        val extensionIndex = preferredFileName.removeSuffix(".jenc").lastIndexOf('.').takeIf { it > 0 } ?: preferredFileName.length
        val baseName = preferredFileName.substring(0, extensionIndex)
        val extension = preferredFileName.substring(extensionIndex)
        for (index in 1..100) {
            val candidate = "$baseName ($index)$extension"
            if (targetFolder.findFile(candidate) == null) return candidate
        }
        KardLeafLog.e("RoomNoteRepository", "restoreNote failed to allocate target name: $preferredFileName")
        return null
    }

    private fun isUserLabelFolderName(name: String): Boolean =
        name.isNotBlank() &&
            (!name.startsWith(".") || FolderLock.isMarker(name)) &&
            name != "Archived" &&
            name != prefsManager.getTrashFolderName() &&
            name != "Trash"

    private fun scanArchiveMeta(
        root: DocumentFile,
        archivedNotesByFileName: Map<String, List<String>>,
        output: MutableMap<String, FileMeta>,
    ) {
        findFolder(root, TASK_STORE_FOLDER)
            ?.findFile(TASK_STORE_FILE)
            ?.takeIf { it.isFile }
            ?.let { taskFile ->
                output[joinPath(TASK_STORE_FOLDER, TASK_STORE_FILE)] = FileMeta(
                    file = taskFile,
                    fileName = TASK_STORE_FILE,
                    folderName = TASK_STORE_FOLDER,
                    lastModified = taskFile.lastModified(),
                    length = taskFile.length(),
                    isPinned = false,
                    isArchived = false,
                    isTrashed = false,
                )
            }
        val archiveFolder = getArchiveFolder(root, create = false) ?: return
        archiveFolder.listFiles()
            .filter { it.isFile && isMarkdownTextFile(it.name.orEmpty()) }
            .forEach { file ->
                val fileName = file.name ?: return@forEach
                val folderName = FolderLock.globalArchiveFolder(archivedNotesByFileName[fileName]) {
                    output[joinPath(it, fileName)]?.isArchived == true
                }
                val path = joinPath(folderName, fileName)
                if (path in output) {
                    KardLeafLog.w("RoomNoteRepository", "archive scan collision kept existing path=$path")
                    return@forEach
                }
                output[path] = FileMeta(
                    file = file,
                    fileName = fileName,
                    folderName = folderName,
                    lastModified = file.lastModified(),
                    length = file.length(),
                    isPinned = false,
                    isArchived = true,
                    isTrashed = false,
                )
            }
    }

    private fun scanFolderMeta(
        folder: DocumentFile,
        folderName: String,
        isArchived: Boolean,
        isTrashed: Boolean,
        output: MutableMap<String, FileMeta>,
        folderOutput: MutableSet<String>,
    ) {
        if (!isTrashed) {
            folderOutput.addAll(folderPathWithParents(folderName))
        }

        fun processFiles(
            dir: DocumentFile,
            isPinned: Boolean,
            isArchiveTarget: Boolean,
        ) {
            try {
                val listStartMs = SystemClock.elapsedRealtime()
                val listed = dir.listFiles()
                val listElapsedMs = SystemClock.elapsedRealtime() - listStartMs
                if (listElapsedMs >= 48L || listed.size >= 100) {
                    KardLeafLog.d(
                        OPEN_PATH_PROBE_TAG,
                        "external scanFolder listFiles folder=$folderName dir=${dir.name} count=${listed.size} " +
                            "elapsed=${listElapsedMs}ms pinned=$isPinned archived=$isArchiveTarget trashed=$isTrashed",
                    )
                }
                listed.filter { it.isFile && isMarkdownTextFile(it.name.orEmpty()) }.forEach {
                        file ->
                    val fileName = file.name ?: return@forEach
                    val filePath = joinPath(folderName, fileName)
                    if (isTrashed && output[filePath]?.isTrashed == false) {
                        KardLeafLog.w("RoomNoteRepository", "trash scan collision kept active path=$filePath")
                        return@forEach
                    }
                    output[filePath] =
                        FileMeta(
                            file = file,
                            fileName = fileName,
                            folderName = folderName,
                            lastModified = file.lastModified(),
                            length = file.length(),
                            isPinned = isPinned,
                            isArchived = isArchiveTarget,
                            isTrashed = isTrashed,
                        )
                }
            } catch (e: Exception) {
                KardLeafLog.e("RoomNoteRepository", "Error scanning folder: ${dir.uri}", e)
                throw e
            }
        }

        processFiles(folder, isPinned = false, isArchiveTarget = isArchived)

        if (!isArchived && !isTrashed) {
            try {
                folder.findFile("Archived")?.let {
                    processFiles(it, isPinned = false, isArchiveTarget = true)
                }
            } catch (e: Exception) {
                KardLeafLog.e("RoomNoteRepository", "Error scanning subfolders in $folderName", e)
                throw e
            }
        }

        if (folderName == FolderLock.PRIVATE_FOLDER) return
        val childListStartMs = SystemClock.elapsedRealtime()
        val children = folder.listFiles()
        val childListElapsedMs = SystemClock.elapsedRealtime() - childListStartMs
        if (childListElapsedMs >= 48L || children.size >= 100) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external scanFolder children folder=$folderName dir=${folder.name} count=${children.size} " +
                    "elapsed=${childListElapsedMs}ms archived=$isArchived trashed=$isTrashed",
            )
        }
        children
            .filter { it.isDirectory }
            .filter { child ->
                val name = child.name.orEmpty()
                name.isNotBlank() &&
                    (!name.startsWith(".") || FolderLock.isMarker(name)) &&
                    name != "Archived" &&
                    name != prefsManager.getTrashFolderName() &&
                    name != "Trash"
            }
            .forEach { child ->
                val childName = child.name ?: return@forEach
                scanFolderMeta(
                    folder = child,
                    folderName = joinPath(folderName, childName),
                    isArchived = isArchived,
                    isTrashed = isTrashed,
                    output = output,
                    folderOutput = folderOutput,
                )
            }
    }

    private suspend fun moveNoteToSystemFolder(
        id: String,
        isArchive: Boolean
    ): Boolean {
        val entity = noteDao.getNoteShellByPath(id) ?: return false
        return moveNoteEntitiesToSystemFolder(listOf(entity), isArchive).isNotEmpty()
    }

    private suspend fun moveNoteEntitiesToTrash(
        entities: List<NoteEntity>,
    ): List<TrashMoveResult> {
        val root = rootDir ?: return emptyList()
        val trashRoot = getTrashRoot(root, create = true) ?: return emptyList()
        val deletedAtMs = System.currentTimeMillis()
        val movedNotes = mutableListOf<TrashMoveResult>()

        entities.forEach { entity ->
            val sourceFile = findMoveSourceDocument(
                root = root,
                folder = entity.folder,
                fileName = entity.fileName,
                isArchived = entity.isArchived,
                isTrashed = false,
                isPinned = entity.isPinned,
            )
            if (sourceFile == null) {
                KardLeafLog.e("RoomNoteRepository", "Missing source note file for trash move: ${entity.filePath}")
                return@forEach
            }

            val targetFolder = getOrCreateFolder(trashRoot, entity.folder) ?: run {
                KardLeafLog.e("RoomNoteRepository", "Failed to create trash folder for: ${entity.filePath}")
                return@forEach
            }
            val trashFileName = findAvailableTrashFileName(targetFolder, entity.fileName) ?: return@forEach
            val trashPath = joinPath(entity.folder, trashFileName)
            val targetFile = moveMarkdownDocumentReturningTarget(
                sourceFile = sourceFile,
                targetFolder = targetFolder,
                fileName = trashFileName,
                reason = "moveNoteToTrash",
            ) ?: return@forEach

            val roomUpdated = runCatching {
                noteDao.moveNoteToTrashPath(
                    sourcePath = entity.filePath,
                    trashPath = trashPath,
                    trashFileName = trashFileName,
                    deletedAtMs = deletedAtMs,
                ) == 1
            }.onFailure { error ->
                KardLeafLog.e("RoomNoteRepository", "moveNoteToTrash Room update failed: ${entity.filePath}", error)
            }.getOrDefault(false)

            if (!roomUpdated) {
                val sourceFolder = getOrCreateFolder(root, entity.folder)
                val rolledBack = sourceFolder != null && moveMarkdownDocument(
                    sourceFile = targetFile,
                    targetFolder = sourceFolder,
                    fileName = entity.fileName,
                    reason = "moveNoteToTrash rollback",
                )
                KardLeafLog.e(
                    "RoomNoteRepository",
                    "moveNoteToTrash Room update rejected source=${entity.filePath} trash=$trashPath rolledBack=$rolledBack",
                )
                return@forEach
            }

            fileSignatures.remove(entity.filePath)
            fileSignatures[trashPath] = FileSignature(targetFile.lastModified(), targetFile.length())
            KardLeafLog.d(
                "RoomNoteRepository",
                "moveNoteToTrash done source=${entity.filePath} trash=$trashPath renamed=${trashFileName != entity.fileName}",
            )
            movedNotes += TrashMoveResult(sourcePath = entity.filePath, trashPath = trashPath)
        }
        return movedNotes
    }

    private suspend fun moveNoteEntitiesToSystemFolder(
        entities: List<NoteEntity>,
        isArchive: Boolean
    ): List<NoteEntity> {
        val root = rootDir ?: return emptyList()
        val movedEntities = mutableListOf<NoteEntity>()
        entities.forEach { entity ->
            val folder = entity.folder
            val fileName = entity.fileName

            val sourceFile = findMoveSourceDocument(
                root = root,
                folder = folder,
                fileName = fileName,
                isArchived = entity.isArchived,
                isTrashed = entity.isTrashed,
                isPinned = entity.isPinned,
            )

            if (sourceFile == null) {
                KardLeafLog.e("RoomNoteRepository", "Missing source note file for system move: ${entity.filePath}")
                return@forEach
            }

            val targetLabelFolder = if (isArchive) {
                getArchiveFolder(root, create = true, folder)
            } else {
                val sysRoot = getTrashRoot(root, create = true)
                sysRoot?.let { getOrCreateFolder(it, folder) }
            }

            if (targetLabelFolder != null &&
                moveMarkdownDocument(sourceFile, targetLabelFolder, fileName, "moveNoteToSystemFolder")
            ) {
                movedEntities += entity
            }
        }
        return movedEntities
    }

    private fun findMoveSourceDocument(
        root: DocumentFile,
        folder: String,
        fileName: String,
        isArchived: Boolean,
        isTrashed: Boolean,
        isPinned: Boolean,
    ): DocumentFile? {
        val effectiveRoot = if (isTrashed) getTrashRoot(root, create = false) else root
        val sourceFolderDoc = effectiveRoot?.let { findFolder(it, folder) }
            ?: return if (isArchived && !isTrashed) findArchiveNoteDocument(root, fileName) else null
        return when {
            isTrashed -> sourceFolderDoc.findFile(fileName)
            isArchived -> sourceFolderDoc.findFile("Archived")?.findFile(fileName) ?: findArchiveNoteDocument(root, fileName)
            isPinned -> sourceFolderDoc.findFile("Pinned")?.findFile(fileName)
                ?: sourceFolderDoc.findFile(fileName)
            else -> sourceFolderDoc.findFile(fileName)
        }?.takeIf { it.isFile }
    }

    private suspend fun moveMarkdownDocument(
        sourceFile: DocumentFile,
        targetFolder: DocumentFile,
        fileName: String,
        reason: String,
    ): Boolean =
        moveMarkdownDocumentReturningTarget(sourceFile, targetFolder, fileName, reason) != null

    private suspend fun moveMarkdownDocumentReturningTarget(
        sourceFile: DocumentFile,
        targetFolder: DocumentFile,
        fileName: String,
        reason: String,
    ): DocumentFile? {
        if (targetFolder.findFile(fileName) != null) {
            KardLeafLog.e("RoomNoteRepository", "$reason target conflict: $fileName")
            return null
        }
        val newFile = targetFolder.createFile(fileName.noteMime(), fileName) ?: run {
            KardLeafLog.e("RoomNoteRepository", "$reason failed to create target: $fileName")
            return null
        }
        val sourceLength = sourceFile.length()
        var copiedBytes = -1L
        try {
            context.contentResolver.openInputStream(sourceFile.uri)?.use { input ->
                context.contentResolver.openOutputStream(newFile.uri)?.use { output ->
                    copiedBytes = input.copyTo(output)
                    output.flush()
                } ?: throw IOException("openOutputStream returned null")
            } ?: throw IOException("openInputStream returned null")
        } catch (e: Exception) {
            KardLeafLog.e("RoomNoteRepository", "$reason failed to copy target: $fileName", e)
            newFile.delete()
            return null
        }
        val targetLength = newFile.length()
        if ((sourceLength > 0L && copiedBytes != sourceLength) ||
            (targetLength > 0L && targetLength != copiedBytes)
        ) {
            KardLeafLog.e(
                "RoomNoteRepository",
                "$reason copy length mismatch: $fileName source=$sourceLength copied=$copiedBytes target=$targetLength",
            )
            newFile.delete()
            return null
        }
        if (!sourceFile.delete()) {
            KardLeafLog.e("RoomNoteRepository", "$reason failed to delete source: $fileName")
            newFile.delete()
            return null
        }
        return newFile
    }

    private fun readCachedLibraryCharacterCount(): Long? {
        val currentRoot = prefsManager.getRootUri().orEmpty()
        val cachedRoot = heatmapStatsPrefs.getString(HEATMAP_STATS_ROOT_KEY, null)
        return heatmapStatsPrefs.getLong(HEATMAP_STATS_VALUE_KEY, -1L)
            .takeIf { cachedRoot == currentRoot && it >= 0L }
    }

    private fun currentHeatmapStatsDayKey(): Long =
        Calendar.getInstance().let { calendar ->
            calendar.get(Calendar.YEAR) * 1000L + calendar.get(Calendar.DAY_OF_YEAR)
        }

    private fun NoteMetadataEntity.toLookupNoteEntity(): NoteEntity =
        NoteEntity(
            filePath = filePath,
            recordId = recordId,
            fileName = fileName,
            folder = folder,
            title = title,
            contentPreview = contentPreview,
            content = "",
            lastModifiedMs = lastModifiedMs,
            createdAtMs = createdAtMs,
            color = color,
            reminder = reminder,
            isPinned = isPinned,
            isFavorite = isFavorite,
            isArchived = isArchived,
            isTrashed = isTrashed,
            deletedAtMs = deletedAtMs,
            firstImageReference = firstImageReference,
            yamlTags = yamlTags,
        )

    private suspend fun countHeatmapCharacters(file: DocumentFile): Long? {
        return try {
            val input = if (file.name.orEmpty().isJenc()) {
                readTextOrNull(file)?.reader()?.buffered()
            } else {
                context.contentResolver.openInputStream(file.uri)?.bufferedReader()
            }
            input?.use { reader ->
                var characterCount = 0L
                var lineIndex = 0
                var inFrontMatter = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    val skipLine = when {
                        lineIndex == 0 && trimmed == "---" -> {
                            inFrontMatter = true
                            true
                        }
                        inFrontMatter && trimmed == "---" -> {
                            inFrontMatter = false
                            true
                        }
                        inFrontMatter -> true
                        else -> false
                    }
                    if (!skipLine) {
                        characterCount += line.count { !it.isWhitespace() }.toLong()
                    }
                    lineIndex++
                }
                characterCount
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            KardLeafLog.w(HEATMAP_STATS_TAG, "library character count read failed uri=${file.uri}", error)
            null
        }
    }

    private fun writeNoteText(file: DocumentFile, name: String, content: String, password: String?) {
        val bytes = if (name.isJenc()) markor.encrypt(content.toByteArray(), checkNotNull(password)) else null
        context.contentResolver.openOutputStream(file.uri, "wt")?.use { stream ->
            if (bytes != null) stream.write(bytes)
            else OutputStreamWriter(stream).use { it.write(content) }
        } ?: throw IOException("openOutputStream returned null")
    }

    private suspend fun readText(
        file: DocumentFile,
        bypassCache: Boolean = false,
    ): String = textCache.read(file, bypassCache)
        ?: if (file.name.orEmpty().isJenc()) throw IOException("无法解密笔记，请检查 Markor 密码") else ""

    private suspend fun readTextOrNull(
        file: DocumentFile,
        bypassCache: Boolean = false,
    ): String? = textCache.read(file, bypassCache)

    internal suspend fun clearFolderSessionCaches() {
        clearTextCache()
        invalidateThumbnailCaches()
    }

    private suspend fun clearTextCache() = textCache.clear()

    private data class NoteFileReadResult(
        val entity: NoteEntity,
        val noteType: String?,
        val sourceType: String?,
        val sourceUrl: String?,
        val updatedAtMs: Long?,
    )

    private suspend fun readNoteFromFileForEditor(
        entity: NoteEntity,
        file: DocumentFile,
        reportFailure: Boolean = false,
        bypassCache: Boolean = false,
    ): NoteFileReadResult? {
        val startMs = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor start path=${entity.filePath} fileName=${file.name} length=${file.length()}",
        )
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external readNoteForEditor start path=${entity.filePath} folder=${entity.folder} fileName=${file.name} length=${file.length()}",
        )
        val rawContent = textCache.read(file, bypassCache = bypassCache, reportFailure = reportFailure) ?: run {
            KardLeafLog.w(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "repo readNoteForEditor readText missing path=${entity.filePath} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return null
        }
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor readText done path=${entity.filePath} rawLen=${rawContent.length} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        val parseStartMs = SystemClock.elapsedRealtime()
        val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor parseFrontMatter done path=${entity.filePath} cleanLen=${frontMatter.cleanContent.length} " +
                "parseElapsed=${SystemClock.elapsedRealtime() - parseStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        val tagsStartMs = SystemClock.elapsedRealtime()
        val parsedTags = NoteFormatUtils.extractTags(frontMatter)
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor extractTags done path=${entity.filePath} tags=${parsedTags.size} " +
                "tagsElapsed=${SystemClock.elapsedRealtime() - tagsStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        val recordIdStartMs = SystemClock.elapsedRealtime()
        val parsedRecordId = NoteFormatUtils.extractKardLeafId(frontMatter) ?: entity.filePath
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor extractRecordId done path=${entity.filePath} recordIdElapsed=${SystemClock.elapsedRealtime() - recordIdStartMs}ms " +
                "totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        val imageRefStartMs = SystemClock.elapsedRealtime()
        val firstImageReference = extractFirstImageReference(frontMatter.cleanContent).orEmpty()
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor extractFirstImage done path=${entity.filePath} imageRefLen=${firstImageReference.length} " +
                "imageElapsed=${SystemClock.elapsedRealtime() - imageRefStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "repo readNoteForEditor parsed path=${entity.filePath} rawLen=${rawContent.length} cleanLen=${frontMatter.cleanContent.length} " +
                "tags=${parsedTags.size} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external readNoteForEditor parsed path=${entity.filePath} rawLen=${rawContent.length} cleanLen=${frontMatter.cleanContent.length} " +
                "tags=${parsedTags.size} firstImageRefLen=${firstImageReference.length} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        return NoteFileReadResult(
            entity = entity.copy(
                recordId = parsedRecordId,
                title = file.name?.noteBaseName() ?: entity.title,
                contentPreview = frontMatter.cleanContent.take(200),
                content = frontMatter.cleanContent,
                lastModifiedMs = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                createdAtMs = NoteFormatUtils.extractCreatedAt(frontMatter) ?: entity.createdAtMs,
                color = 0xFFFFFFFF,
                reminder = frontMatter.reminder,
                firstImageReference = firstImageReference,
                yamlTags = NoteFormatUtils.tagsToStorage(parsedTags),
            ),
            noteType = NoteFormatUtils.extractNoteType(frontMatter),
            sourceType = NoteFormatUtils.extractSourceType(frontMatter),
            sourceUrl = NoteFormatUtils.extractSourceUrl(frontMatter),
            updatedAtMs = NoteFormatUtils.extractUpdatedAt(frontMatter),
        )
    }

    private suspend fun readLatestNoteFromFile(
        entity: NoteEntity,
        file: DocumentFile,
        fileModified: Long,
    ): NoteEntity? {
        val readResult = readNoteFromFileForEditor(entity, file) ?: return null
        val updated = readResult.entity.copy(
            lastModifiedMs = fileModified.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
        noteDao.insertNote(updated)
        return updated
    }

    suspend fun resolveMarkdownImagesForWebPreview(
        markdown: String,
        currentFolder: String,
    ): String =
        withContext(Dispatchers.IO) {
            val startMs = SystemClock.elapsedRealtime()
            if (markdown.isBlank()) return@withContext markdown
            val references = linkedSetOf<String>()
            NoteFormatUtils.obsidianImageReferenceRegex
                .findAll(markdown)
                .mapTo(references) { it.groupValues[1].trim() }
            NoteFormatUtils.localMarkdownImageReferenceWithAltRegex
                .findAll(markdown)
                .mapTo(references) { it.groupValues[2].trim().trim('"', '\'') }
            if (references.isEmpty()) return@withContext markdown

            val resolvedUrls =
                coroutineScope {
                    references.map { reference ->
                        async {
                            reference to
                                imageResolveSemaphore.withPermit {
                                    resolveImageWebUrl(currentFolder, reference)
                                }
                        }
                    }.awaitAll().toMap(linkedMapOf())
                }
            val referenceLabels = linkedMapOf<String, String>()

            fun resolveReference(
                reference: String,
                alt: String,
                original: String,
            ): String {
                if (resolvedUrls[reference] == null) {
                    val normalized = reference.trim().lowercase(Locale.ROOT)
                    return if (
                        normalized.startsWith("http://") ||
                        normalized.startsWith("https://") ||
                        normalized.startsWith("data:")
                    ) {
                        original
                    } else {
                        // Only resolved local SAF images are allowed into the preview page.
                        "![$alt](about:blank)"
                    }
                }
                val label =
                    referenceLabels.getOrPut(reference) {
                        "__kardleaf_preview_image_${referenceLabels.size}__"
                    }
                return "![$alt][$label]"
            }

            val withObsidianImages =
                NoteFormatUtils.obsidianImageReferenceRegex.replace(markdown) { match ->
                    val reference = match.groupValues[1].trim()
                    resolveReference(reference, alt = "", original = match.value)
                }
            val resolvedBody =
                NoteFormatUtils.localMarkdownImageReferenceWithAltRegex.replace(withObsidianImages) { match ->
                    val alt = match.groupValues[1]
                    val reference = match.groupValues[2].trim().trim('"', '\'')
                    resolveReference(reference, alt, match.value)
                }
            val resolvedMarkdown =
                if (referenceLabels.isEmpty()) {
                    resolvedBody
                } else {
                    buildString {
                        append(resolvedBody)
                        append("\n\n")
                        referenceLabels.forEach { (reference, label) ->
                            append('[').append(label).append("]: ")
                            append(resolvedUrls.getValue(reference)).append('\n')
                        }
                    }
                }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external resolveMarkdownImagesForWebPreview folder=$currentFolder markdownLen=${markdown.length} " +
                    "references=${references.size} resolved=${referenceLabels.size} resultLen=${resolvedMarkdown.length} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            resolvedMarkdown
        }

    suspend fun resolveMarkdownImages(
        markdown: String,
        currentFolder: String,
    ): String =
        withContext(Dispatchers.IO) {
            val startMs = SystemClock.elapsedRealtime()
            if (markdown.isBlank()) return@withContext markdown
            val obsidianCount = NoteFormatUtils.obsidianImageReferenceRegex.findAll(markdown).count()
            val markdownCount = NoteFormatUtils.localMarkdownImageReferenceWithAltRegex.findAll(markdown).count()
            if (obsidianCount > 0 || markdownCount > 0) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external resolveMarkdownImages start folder=$currentFolder markdownLen=${markdown.length} " +
                        "obsidianRefs=$obsidianCount markdownRefs=$markdownCount",
                )
            }

            val references = linkedSetOf<String>()
            NoteFormatUtils.obsidianImageReferenceRegex
                .findAll(markdown)
                .mapTo(references) { it.groupValues[1].trim() }
            NoteFormatUtils.localMarkdownImageReferenceWithAltRegex
                .findAll(markdown)
                .mapTo(references) { it.groupValues[2].trim().trim('"', '\'') }
            val resolvedDataUris =
                coroutineScope {
                    references.map { reference ->
                        async {
                            reference to
                                imageResolveSemaphore.withPermit {
                                    resolveImageDataUri(currentFolder, reference, mode = "preview")
                                }
                        }
                    }.awaitAll().toMap(linkedMapOf())
                }
            val referenceLabels = linkedMapOf<String, String>()

            fun resolveReference(
                reference: String,
                alt: String,
                original: String,
            ): String {
                val dataUri = resolvedDataUris[reference]
                if (dataUri == null) return original
                val label =
                    referenceLabels.getOrPut(reference) {
                        "__kardleaf_resolved_image_${referenceLabels.size}__"
                    }
                return "![$alt][$label]"
            }

            val withObsidianImages =
                NoteFormatUtils.obsidianImageReferenceRegex.replace(markdown) { match ->
                    val reference = match.groupValues[1].trim()
                    resolveReference(reference, alt = "", original = match.value)
                }
            val resolvedBody =
                NoteFormatUtils.localMarkdownImageReferenceWithAltRegex.replace(withObsidianImages) { match ->
                    val alt = match.groupValues[1]
                    val reference = match.groupValues[2].trim().trim('\"', '\'')
                    resolveReference(reference, alt, match.value)
                }
            val resolvedMarkdown =
                if (referenceLabels.isEmpty()) {
                    resolvedBody
                } else {
                    buildString {
                        append(resolvedBody)
                        append("\n\n")
                        referenceLabels.forEach { (reference, label) ->
                            append('[').append(label).append("]: ")
                            append(resolvedDataUris.getValue(reference)).append('\n')
                        }
                    }
                }
            if (obsidianCount > 0 || markdownCount > 0) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external resolveMarkdownImages done folder=$currentFolder markdownLen=${markdown.length} " +
                        "resultLen=${resolvedMarkdown.length} refs=${obsidianCount + markdownCount} " +
                        "uniqueResolved=${referenceLabels.size} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                )
            }
            resolvedMarkdown
        }

    suspend fun importDrawingImage(
        bitmap: Bitmap,
        drawingSource: String,
        currentFolder: String,
    ): String =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
            try {
            val root = rootDir ?: return@withContext ""
            val configuredImageFolder = prefsManager.getImageFolder()
            val imageFolderUri = prefsManager.getImageFolderUri()?.let { Uri.parse(it) }
            val imagePathMode = prefsManager.getImagePathMode()
            val relativeImageLocation = prefsManager.getRelativeImageLocation()
            val useCurrentNoteFolder =
                imagePathMode == PrefsManager.ImagePathMode.RELATIVE &&
                    relativeImageLocation == PrefsManager.RelativeImageLocation.CURRENT_NOTE_FOLDER
            val targetFolder =
                if (useCurrentNoteFolder) {
                    findFolder(root, currentFolder) ?: getOrCreateFolder(root, currentFolder)
                } else {
                    imageFolderUri
                        ?.let { DocumentFile.fromTreeUri(context, it)?.takeIf { folder -> folder.isDirectory && folder.canWrite() } }
                        ?: getOrCreateFolder(root, configuredImageFolder)
                } ?: return@withContext ""

            val baseName = "drawing_${System.currentTimeMillis()}"
            var targetName = "$baseName.png"
            var index = 1
            while (targetFolder.findFile(targetName) != null || targetFolder.findFile(drawingSourceNameForImageName(targetName)) != null) {
                targetName = "$baseName-$index.png"
                index++
            }

            val targetFile = targetFolder.createFile("image/png", targetName) ?: return@withContext ""
            val copied = writeDrawingBitmap(targetFile, bitmap)
            if (!copied) {
                targetFile.delete()
                return@withContext ""
            }

            val sourceName = drawingSourceNameForImageName(targetName)
            val sourceFile = targetFolder.createFile("application/json", sourceName)
            val sourceSaved = sourceFile?.let { writeTextDocument(it, drawingSource) } == true
            if (!sourceSaved) {
                targetFile.delete()
                sourceFile?.delete()
                return@withContext ""
            }

            val referenceFolder =
                when {
                    imagePathMode == PrefsManager.ImagePathMode.ROOT ->
                        imageFolderUri?.let(::relativeFolderFromTreeUri) ?: configuredImageFolder
                    useCurrentNoteFolder -> ""
                    else -> {
                        val fixedFolder = imageFolderUri?.let(::relativeFolderFromTreeUri) ?: configuredImageFolder
                        relativePath(currentFolder, joinPath(fixedFolder, targetName)).substringBeforeLast("/", missingDelimiterValue = "")
                    }
                }
            val reference =
                if (referenceFolder.isBlank()) {
                    targetName
                } else {
                    joinPath(referenceFolder, targetName)
                }
            "![[${reference}]]"
            } finally { prefsManager.markSyncDirty() }
            }
        }

    suspend fun updateDrawingImage(
        bitmap: Bitmap,
        drawingSource: String,
        currentFolder: String,
        reference: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
            try {
            val target = findReferencedDocument(currentFolder, reference) ?: return@withContext false
            if (!writeDrawingBitmap(target.file, bitmap)) return@withContext false

            val sourceName = drawingSourceNameForImageName(target.file.name.orEmpty())
            val sourceFile = target.parent.findFile(sourceName)
                ?: target.parent.createFile("application/json", sourceName)
                ?: return@withContext false
            val saved = writeTextDocument(sourceFile, drawingSource)
            if (saved) invalidateThumbnailCaches()
            saved
            } finally { prefsManager.markSyncDirty() }
            }
        }

    suspend fun loadDrawingSource(
        currentFolder: String,
        reference: String,
    ): String? =
        withContext(Dispatchers.IO) {
            val sourceReference = drawingSourceReferenceForImageReference(reference) ?: return@withContext null
            val sourceFile = findImageFile(currentFolder, sourceReference) ?: return@withContext null
            readText(sourceFile, bypassCache = true).takeIf { it.isNotBlank() }
        }

    suspend fun loadImageViewerResource(
        currentFolder: String,
        reference: String,
        maxWidthPx: Int = 2048,
        maxHeightPx: Int = 2048,
    ): ImageViewerResource? =
        withContext(Dispatchers.IO) {
            val target = findReferencedDocument(currentFolder, reference) ?: return@withContext null
            val fileName = target.file.name.orEmpty()
            val mimeType = imageMimeType(fileName)
            val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val sidecarCandidates =
                listOf(
                    annotationSidecarNameForImageName(fileName),
                    drawingSourceNameForImageName(fileName),
                ).distinct()
            var sidecarSource: String? = null
            var sidecarClassification: DrawingSidecarClassification = DrawingSidecarClassification.None
            for (name in sidecarCandidates) {
                val source = findChildFile(target, name)?.let { file ->
                    readText(file, bypassCache = true).takeIf { it.isNotBlank() }
                } ?: continue
                val classification = classifyDrawingSidecar(source, name.endsWith(".kardleaf.json"))
                if (classification is DrawingSidecarClassification.Valid) {
                    sidecarSource = source
                    sidecarClassification = classification
                    break
                }
                if (classification is DrawingSidecarClassification.Invalid && name.endsWith(".kardleaf.json")) {
                    sidecarClassification = classification
                    break
                }
            }
            val documentType = (sidecarClassification as? DrawingSidecarClassification.Valid)?.document?.documentType ?: "image"
            val missingSource =
                (sidecarClassification as? DrawingSidecarClassification.Valid)
                    ?.document
                    ?.takeIf { it.documentType == "imageAnnotation" }
                    ?.sourceReference
                    ?.let { findChildFile(target, it) == null } == true
            val decoded = decodeOrientedSampledBitmap(target.file, maxWidthPx, maxHeightPx)
            val editableFormat =
                extension in setOf("png", "jpg", "jpeg") ||
                    (extension == "webp" && !isAnimatedWebP(target.file))
            val error =
                when {
                    mimeType == null -> "暂不支持这种图片格式"
                    decoded == null -> "图片加载失败或文件已损坏"
                    sidecarClassification is DrawingSidecarClassification.Invalid ->
                        when ((sidecarClassification as DrawingSidecarClassification.Invalid).error) {
                            DrawingSidecarError.UnsupportedVersion -> "图片标注文档版本不受支持"
                            DrawingSidecarError.Incomplete -> "图片标注文档不完整"
                            DrawingSidecarError.Malformed -> "图片标注文档已损坏"
                        }
                    missingSource -> "标注源图片已丢失"
                    else -> null
                }
            val resource =
                ImageViewerResource(
                    reference = reference,
                    bitmap = decoded?.bitmap,
                    mimeType = mimeType,
                    sourceWidth = decoded?.sourceWidth ?: 0,
                    sourceHeight = decoded?.sourceHeight ?: 0,
                    exifOrientation = decoded?.exifOrientation ?: ExifInterface.ORIENTATION_UNDEFINED,
                    documentType = documentType,
                    drawingSource = sidecarSource,
                    editable = error == null && editableFormat,
                    errorMessage = error,
                )
            KardLeafLog.d(
                "KardLeafImageViewer",
                "viewer sidecar=${sidecarClassification::class.simpleName} type=${resource.documentType} mime=${resource.mimeType.orEmpty()} " +
                    "source=${resource.sourceWidth}x${resource.sourceHeight} " +
                    "decoded=${resource.bitmap?.width ?: 0}x${resource.bitmap?.height ?: 0} " +
                    "orientation=${resource.exifOrientation} editable=${resource.editable}",
            )
            resource
        }

    suspend fun loadImageEditorResource(
        currentFolder: String,
        resource: ImageViewerResource,
    ): ImageEditorResource? =
        withContext(Dispatchers.IO) {
            when (resource.documentType) {
                "drawing" ->
                    ImageEditorResource(
                        mode = "drawing",
                        openedReference = resource.reference,
                        backgroundBitmap = null,
                        sourceWidth = resource.sourceWidth,
                        sourceHeight = resource.sourceHeight,
                        mimeType = resource.mimeType,
                        exifOrientation = resource.exifOrientation,
                        drawingSource = resource.drawingSource,
                    )
                "imageAnnotation" -> {
                    val source = resource.drawingSource ?: return@withContext null
                    val json = runCatching { org.json.JSONObject(source) }.getOrNull() ?: return@withContext null
                    if (json.optInt("version") != 2) return@withContext null
                    val background = json.optJSONObject("background") ?: return@withContext null
                    val sourceReference =
                        background.optString("sourceReference").takeIf { it.isNotBlank() }
                            ?: return@withContext null
                    val previewParent =
                        normalizeFolderPath(Uri.decode(resource.reference).substringBefore('#'))
                            .substringBeforeLast("/", missingDelimiterValue = "")
                    val resolvedSourceReference =
                        if (previewParent.isBlank()) {
                            sourceReference
                        } else {
                            joinPath(previewParent, sourceReference)
                        }
                    val sourceTarget = findReferencedDocument(currentFolder, resolvedSourceReference) ?: return@withContext null
                    val decoded = decodeOrientedSampledBitmap(sourceTarget.file, 3072, 3072) ?: return@withContext null
                    KardLeafLog.d(
                        "KardLeafImageAnnotation",
                        "annotation restore version=2 source=${decoded.sourceWidth}x${decoded.sourceHeight} " +
                            "strokes=${json.optJSONArray("strokes")?.length() ?: 0}",
                    )
                    ImageEditorResource(
                        mode = "imageAnnotation",
                        openedReference = resource.reference,
                        backgroundBitmap = decoded.bitmap,
                        sourceWidth = decoded.sourceWidth,
                        sourceHeight = decoded.sourceHeight,
                        mimeType = background.optString("mimeType").ifBlank { imageMimeType(sourceTarget.file.name.orEmpty()) },
                        exifOrientation = background.optInt("exifOrientation", decoded.exifOrientation),
                        drawingSource = source,
                    )
                }
                "image" -> {
                    if (!resource.editable) return@withContext null
                    val target = findReferencedDocument(currentFolder, resource.reference) ?: return@withContext null
                    val decoded = decodeOrientedSampledBitmap(target.file, 3072, 3072) ?: return@withContext null
                    ImageEditorResource(
                        mode = "newAnnotation",
                        openedReference = resource.reference,
                        backgroundBitmap = decoded.bitmap,
                        sourceWidth = decoded.sourceWidth,
                        sourceHeight = decoded.sourceHeight,
                        mimeType = resource.mimeType,
                        exifOrientation = decoded.exifOrientation,
                        drawingSource = null,
                    )
                }
                else -> null
            }
        }

    suspend fun saveImageAnnotation(
        currentFolder: String,
        editorResource: ImageEditorResource,
        previewBitmap: Bitmap,
        drawingSource: String,
    ): ImageAnnotationSaveResult? =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
            try {
            val startMs = SystemClock.elapsedRealtime()
            val json = runCatching { org.json.JSONObject(drawingSource) }.getOrNull() ?: return@withContext null
            if (json.optInt("version") != 2 || json.optString("documentType") != "imageAnnotation") {
                return@withContext null
            }
            if (editorResource.mode == "imageAnnotation") {
                val previewTarget = findReferencedDocument(currentFolder, editorResource.openedReference) ?: return@withContext null
                val sidecarName = annotationSidecarNameForImageName(previewTarget.file.name.orEmpty())
                val sidecar = previewTarget.parent.findFile(sidecarName) ?: return@withContext null
                val sourceReference = json.optJSONObject("background")?.optString("sourceReference").orEmpty()
                val sourceFile = previewTarget.parent.findFile(sourceReference) ?: return@withContext null
                val exportBitmap = renderImageAnnotationExport(sourceFile, json) ?: return@withContext null
                val exportSize = "${exportBitmap.width}x${exportBitmap.height}"
                val previewSaved = writeDrawingBitmap(previewTarget.file, exportBitmap)
                exportBitmap.recycle()
                val jsonSaved = previewSaved && writeTextDocument(sidecar, json.toString(2))
                KardLeafLog.d(
                    "KardLeafImageAnnotation",
                    "annotation save existing source=true json=$jsonSaved preview=$previewSaved " +
                        "export=$exportSize elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                )
                return@withContext if (jsonSaved) {
                    invalidateThumbnailCaches()
                    ImageAnnotationSaveResult(editorResource.openedReference, newlyCreated = false)
                } else {
                    null
                }
            }

            if (editorResource.mode != "newAnnotation") return@withContext null
            val originalTarget = findReferencedDocument(currentFolder, editorResource.openedReference) ?: return@withContext null
            val originalName = originalTarget.file.name.orEmpty()
            val originalExtension = originalName.substringAfterLast('.', "").lowercase(Locale.ROOT).ifBlank { "img" }
            val originalMime = editorResource.mimeType ?: imageMimeType(originalName) ?: return@withContext null
            val baseSeed = "annotation_${System.currentTimeMillis()}"
            val baseName =
                uniqueAnnotationBaseName(baseSeed) { candidate ->
                    originalTarget.parent.findFile("$candidate.png") != null ||
                        originalTarget.parent.findFile("$candidate.kardleaf.json") != null ||
                        originalTarget.parent.findFile("$candidate.source.$originalExtension") != null
                }
            val sourceName = "$baseName.source.$originalExtension"
            val jsonName = "$baseName.kardleaf.json"
            val previewName = "$baseName.png"
            val created = mutableListOf<DocumentFile>()

            fun fail(): ImageAnnotationSaveResult? {
                created.forEach { it.delete() }
                return null
            }
            val sourceFile = originalTarget.parent.createFile(originalMime, sourceName) ?: return@withContext null
            created += sourceFile
            val sourceCopied =
                runCatching {
                    val input = context.contentResolver.openInputStream(originalTarget.file.uri) ?: return@runCatching false
                    val output = context.contentResolver.openOutputStream(sourceFile.uri, "wt") ?: return@runCatching false
                    input.use { source -> output.use { destination -> source.copyTo(destination) } }
                    true
                }.getOrDefault(false)
            if (!sourceCopied) return@withContext fail()
            val background = json.optJSONObject("background") ?: org.json.JSONObject().also { json.put("background", it) }
            background
                .put("type", "image")
                .put("sourceReference", sourceFile.name ?: sourceName)
                .put("mimeType", originalMime)
                .put("sourceWidth", editorResource.sourceWidth)
                .put("sourceHeight", editorResource.sourceHeight)
                .put("exifOrientation", editorResource.exifOrientation)
            val jsonFile = originalTarget.parent.createFile("application/json", jsonName) ?: return@withContext fail()
            created += jsonFile
            if (!writeTextDocument(jsonFile, json.toString(2))) return@withContext fail()
            val previewFile = originalTarget.parent.createFile("image/png", previewName) ?: return@withContext fail()
            created += previewFile
            val exportBitmap = renderImageAnnotationExport(sourceFile, json) ?: return@withContext fail()
            val exportSize = "${exportBitmap.width}x${exportBitmap.height}"
            val previewSaved = writeDrawingBitmap(previewFile, exportBitmap)
            exportBitmap.recycle()
            if (!previewSaved) return@withContext fail()
            val cleanOpenedReference = normalizeFolderPath(Uri.decode(editorResource.openedReference).substringBefore('#'))
            val referenceParent = cleanOpenedReference.substringBeforeLast("/", missingDelimiterValue = "")
            val newReference =
                if (referenceParent.isBlank()) {
                    previewFile.name ?: previewName
                } else {
                    joinPath(referenceParent, previewFile.name ?: previewName)
                }
            KardLeafLog.d(
                "KardLeafImageAnnotation",
                "annotation save new source=$sourceCopied json=true preview=true export=$exportSize " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            ImageAnnotationSaveResult(newReference, newlyCreated = true)
            } finally { prefsManager.markSyncDirty() }
            }
        }

    private data class DecodedOrientedBitmap(
        val bitmap: Bitmap,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val exifOrientation: Int,
    )

    private fun renderImageAnnotationExport(
        sourceFile: DocumentFile,
        drawing: org.json.JSONObject,
    ): Bitmap? {
        val canvasSize = drawing.optJSONObject("canvas") ?: return null
        val sourceWidth = canvasSize.optInt("width").coerceAtLeast(1)
        val sourceHeight = canvasSize.optInt("height").coerceAtLeast(1)
        val scale = kotlin.math.min(1f, kotlin.math.sqrt(16_000_000.0 / (sourceWidth.toDouble() * sourceHeight)).toFloat())
        val exportWidth = (sourceWidth * scale).toInt().coerceAtLeast(1)
        val exportHeight = (sourceHeight * scale).toInt().coerceAtLeast(1)
        val decoded = decodeOrientedSampledBitmap(sourceFile, exportWidth, exportHeight) ?: return null
        return try {
            Bitmap.createBitmap(exportWidth, exportHeight, Bitmap.Config.ARGB_8888).also { output ->
                val canvas = Canvas(output)
                canvas.drawBitmap(decoded.bitmap, null, RectF(0f, 0f, exportWidth.toFloat(), exportHeight.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val strokes = drawing.optJSONArray("strokes") ?: return@also
                for (index in 0 until strokes.length()) {
                    val stroke = strokes.optJSONObject(index) ?: continue
                    val points = stroke.optJSONArray("points") ?: continue
                    if (points.length() == 0) continue
                    val path = Path()
                    val first = points.optJSONObject(0) ?: continue
                    var lastX = first.optDouble("x").toFloat() * exportWidth / sourceWidth
                    var lastY = first.optDouble("y").toFloat() * exportHeight / sourceHeight
                    path.moveTo(lastX, lastY)
                    for (pointIndex in 1 until points.length()) {
                        val point = points.optJSONObject(pointIndex) ?: continue
                        val x = point.optDouble("x").toFloat() * exportWidth / sourceWidth
                        val y = point.optDouble("y").toFloat() * exportHeight / sourceHeight
                        path.quadTo(lastX, lastY, (lastX + x) / 2f, (lastY + y) / 2f)
                        lastX = x
                        lastY = y
                    }
                    path.lineTo(lastX, lastY)
                    val tool = stroke.optString("tool")
                    paint.color = stroke.optInt("color")
                    paint.strokeWidth = stroke.optDouble("width").toFloat() * exportWidth / sourceWidth
                    paint.alpha = if (tool == "Highlighter") 110 else 255
                    paint.xfermode = if (tool == "AreaEraser") PorterDuffXfermode(PorterDuff.Mode.CLEAR) else null
                    canvas.drawPath(path, paint)
                }
                paint.xfermode = null
            }
        } finally {
            decoded.bitmap.recycle()
        }
    }

    private fun decodeOrientedSampledBitmap(
        imageFile: DocumentFile,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): DecodedOrientedBitmap? {
        // 快路径：单次 openFileDescriptor + lseek 复位，避免 3 次跨进程打开文件流
        val startMs = SystemClock.elapsedRealtime()
        val fdDecoded =
            runCatching {
                context.contentResolver.openFileDescriptor(imageFile.uri, "r")?.use { pfd ->
                    decodeOrientedSampledBitmapFromFd(pfd.fileDescriptor, maxWidthPx, maxHeightPx)
                }
            }.getOrNull()
        if (fdDecoded != null) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external decodeOriented fd name=${imageFile.name} source=${fdDecoded.sourceWidth}x${fdDecoded.sourceHeight} " +
                    "decoded=${fdDecoded.bitmap.width}x${fdDecoded.bitmap.height} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return fdDecoded
        }
        return decodeOrientedSampledBitmapFromStreams(imageFile, maxWidthPx, maxHeightPx)
    }

    private fun decodeOrientedSampledBitmapFromFd(
        fd: FileDescriptor,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): DecodedOrientedBitmap? {
        // 非可 seek 的 fd（如管道型 provider）在此抛 ErrnoException，由调用方回退到流式解码
        Os.lseek(fd, 0L, OsConstants.SEEK_SET)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fd, null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val rawOrientation =
            runCatching {
                Os.lseek(fd, 0L, OsConstants.SEEK_SET)
                ExifInterface(fd).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val orientation =
            rawOrientation.takeIf { it in ExifInterface.ORIENTATION_NORMAL..ExifInterface.ORIENTATION_ROTATE_270 }
                ?: ExifInterface.ORIENTATION_NORMAL
        val swapsDimensions =
            orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE
        val sourceWidth = if (swapsDimensions) bounds.outHeight else bounds.outWidth
        val sourceHeight = if (swapsDimensions) bounds.outWidth else bounds.outHeight
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = calculateMaxBoundInSampleSize(sourceWidth, sourceHeight, maxWidthPx, maxHeightPx)
            }
        Os.lseek(fd, 0L, OsConstants.SEEK_SET)
        val decoded = BitmapFactory.decodeFileDescriptor(fd, null, options) ?: return null
        val matrix = exifOrientationMatrix(orientation)
        val oriented =
            if (matrix.isIdentity) {
                decoded
            } else {
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also { corrected ->
                    if (corrected !== decoded) decoded.recycle()
                }
            }
        return DecodedOrientedBitmap(oriented, sourceWidth, sourceHeight, orientation)
    }

    private fun decodeOrientedSampledBitmapFromStreams(
        imageFile: DocumentFile,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): DecodedOrientedBitmap? =
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(imageFile.uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            val rawOrientation =
                runCatching {
                    context.contentResolver.openInputStream(imageFile.uri)?.use { input ->
                        ExifInterface(input).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL,
                        )
                    }
                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
            val orientation =
                rawOrientation.takeIf { it in ExifInterface.ORIENTATION_NORMAL..ExifInterface.ORIENTATION_ROTATE_270 }
                    ?: ExifInterface.ORIENTATION_NORMAL
            val swapsDimensions =
                orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                    orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                    orientation == ExifInterface.ORIENTATION_TRANSVERSE
            val sourceWidth = if (swapsDimensions) bounds.outHeight else bounds.outWidth
            val sourceHeight = if (swapsDimensions) bounds.outWidth else bounds.outHeight
            val options =
                BitmapFactory.Options().apply {
                    inSampleSize = calculateMaxBoundInSampleSize(sourceWidth, sourceHeight, maxWidthPx, maxHeightPx)
                }
            val decoded =
                context.contentResolver.openInputStream(imageFile.uri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, options)
                } ?: return@runCatching null
            val matrix = exifOrientationMatrix(orientation)
            val oriented =
                if (matrix.isIdentity) {
                    decoded
                } else {
                    Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also { corrected ->
                        if (corrected !== decoded) decoded.recycle()
                    }
                }
            DecodedOrientedBitmap(oriented, sourceWidth, sourceHeight, orientation)
        }.getOrNull()

    private fun calculateMaxBoundInSampleSize(
        width: Int,
        height: Int,
        maxWidth: Int,
        maxHeight: Int,
    ): Int {
        var sampleSize = 1
        while (width / sampleSize > maxWidth || height / sampleSize > maxHeight) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun exifOrientationMatrix(orientation: Int): Matrix =
        Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    setRotate(90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    setRotate(-90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
            }
        }

    private fun annotationSidecarNameForImageName(imageName: String): String {
        val baseName = imageName.substringBeforeLast(".", missingDelimiterValue = imageName).ifBlank { "annotation" }
        return "$baseName.kardleaf.json"
    }

    private fun isAnimatedWebP(file: DocumentFile): Boolean =
        runCatching {
            val bytes =
                context.contentResolver.openInputStream(file.uri)?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    val count = input.read(buffer)
                    if (count <= 0) ByteArray(0) else buffer.copyOf(count)
                } ?: return@runCatching false
            val marker = bytes.toString(Charsets.ISO_8859_1)
            marker.contains("ANIM") || marker.contains("ANMF")
        }.getOrDefault(false)

    private fun writeDrawingBitmap(
        targetFile: DocumentFile,
        bitmap: Bitmap,
    ): Boolean =
        runCatching {
            context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            } == true
        }.getOrDefault(false)

    private fun writeTextDocument(
        targetFile: DocumentFile,
        text: String,
    ): Boolean =
        runCatching {
            val output = context.contentResolver.openOutputStream(targetFile.uri, "wt") ?: return@runCatching false
            output.use { stream ->
                OutputStreamWriter(stream).use { writer -> writer.write(text) }
            }
            true
        }.getOrDefault(false)

    private fun drawingSourceNameForImageName(imageName: String): String {
        val baseName = imageName.substringBeforeLast(".", missingDelimiterValue = imageName).ifBlank { "drawing" }
        return "$baseName.json"
    }

    private fun drawingSourceReferenceForImageReference(reference: String): String? {
        val cleanRef = normalizeFolderPath(Uri.decode(reference))
        if (cleanRef.isBlank()) return null
        val parent = cleanRef.substringBeforeLast("/", missingDelimiterValue = "")
        val name = cleanRef.substringAfterLast("/")
        val sourceName = drawingSourceNameForImageName(name)
        return if (parent.isBlank()) sourceName else joinPath(parent, sourceName)
    }

    suspend fun getImageImportTooLargeMessage(sourceUri: Uri): String? =
        withContext(Dispatchers.IO) {
            val sourceSize = queryOpenableSize(sourceUri) ?: return@withContext null
            if (sourceSize > KardLeafContentLimits.IMAGE_IMPORT_MAX_BYTES) {
                "图片过大（${formatFileSize(sourceSize)}），已取消导入。建议压缩到 ${formatFileSize(KardLeafContentLimits.IMAGE_IMPORT_MAX_BYTES)} 以内。"
            } else {
                null
            }
        }

    suspend fun importAttachment(sourceUri: Uri, currentFolder: String): String =
        withContext(Dispatchers.IO) {
            require(sourceUri.scheme == "content")
            val root = rootDir ?: error("请先选择笔记仓库")
            val sourceName = queryDisplayName(sourceUri).ifBlank { "attachment" }
            val mime = context.contentResolver.getType(sourceUri)?.takeUnless { it == "application/octet-stream" }
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                    sourceName.substringAfterLast('.', "").lowercase(Locale.ROOT),
                ) ?: "application/octet-stream"
            KardLeafLog.d(
                PREVIEW_MEDIA_TRACE_TAG,
                "import start sourceScheme=${sourceUri.scheme} mime=$mime extension=${sourceName.substringAfterLast('.', "").lowercase(Locale.ROOT)}",
            )
            if (mime.startsWith("image/")) return@withContext importImage(sourceUri, currentFolder)
            fileTreeMutationMutex.withLock {
            val targetFolder = getOrCreateFolder(root, "attachments") ?: error("无法创建附件目录")
            val safeName = sourceName.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(160)
            val target = targetFolder.createFile(mime, "${java.util.UUID.randomUUID()}-$safeName")
                ?: error("无法创建附件文件")
            try {
                val expectedSize = queryOpenableSize(sourceUri)?.takeIf { it >= 0 }
                val copied = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                    context.contentResolver.openOutputStream(target.uri, "wt")?.use { output ->
                        input.copyTo(output)
                    } ?: error("无法写入附件")
                } ?: error("无法读取附件")
                KardLeafLog.d(PREVIEW_MEDIA_TRACE_TAG, "import copied mime=$mime bytes=$copied")
                check(expectedSize == null || expectedSize == copied) { "附件读取不完整，请重试" }
                currentCoroutineContext().ensureActive()
                val path = relativePath(currentFolder, "attachments/${target.name ?: error("无法读取附件名称")}")
                val label = sourceName.replace(Regex("[\\p{Cntrl}]"), " ")
                    .replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
                KardLeafLog.d(
                    PREVIEW_MEDIA_TRACE_TAG,
                    "import done mime=$mime bytes=$copied referenceHash=${path.hashCode()} referenceLen=${path.length}",
                )
                prefsManager.markSyncDirty()
                "[$label](<${Uri.encode(path, "/.")}>)"
            } catch (error: Exception) {
                KardLeafLog.w(PREVIEW_MEDIA_TRACE_TAG, "import failed mime=$mime", error)
                target.delete()
                throw error
            }
            }
        }

    suspend fun resolvePreviewAttachments(markdown: String, currentFolder: String): Map<String, String> =
        withContext(Dispatchers.IO) {
            val references = linkedSetOf<String>()
            org.commonmark.parser.Parser.builder().build().parse(markdown).accept(
                object : org.commonmark.node.AbstractVisitor() {
                    override fun visit(link: org.commonmark.node.Link) {
                        references.add(link.destination)
                        visitChildren(link)
                    }
                },
            )
            KardLeafLog.d(
                PREVIEW_MEDIA_TRACE_TAG,
                "resolve start folder=$currentFolder markdownLen=${markdown.length} references=${references.size}",
            )
            val result = references.mapNotNull { reference ->
                val extension = reference
                    .substringBefore('#')
                    .substringAfterLast('.', "")
                    .lowercase(Locale.ROOT)
                    .takeIf { it.isNotBlank() }
                    ?: "<none>"
                val referenceSummary = "refHash=${reference.hashCode()} refLen=${reference.length} ext=$extension"
                try {
                    val uri = Uri.parse(reference)
                    if (uri.scheme != null || reference.startsWith("//") || reference.startsWith("#")) {
                        KardLeafLog.d(PREVIEW_MEDIA_TRACE_TAG, "resolve skip reason=external_or_fragment $referenceSummary")
                        return@mapNotNull null
                    }
                    val resolvedDocument = findReferencedDocument(currentFolder, reference.substringBefore('#'))
                        ?: run {
                            KardLeafLog.w(PREVIEW_MEDIA_TRACE_TAG, "resolve miss $referenceSummary")
                            return@mapNotNull null
                        }
                    val file = resolvedDocument.file
                    val mime = (
                        context.contentResolver.getType(file.uri)
                            ?.takeUnless { it == "application/octet-stream" }
                            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                                file.name.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT),
                            ) ?: "application/octet-stream"
                        )
                    KardLeafLog.d(
                        PREVIEW_MEDIA_TRACE_TAG,
                        "resolve hit $referenceSummary mime=$mime media=${mime.startsWith("video/") || mime.startsWith("audio/")} " +
                            "bytes=${file.length()} viaDirect=${resolvedDocument.viaDirectUri}",
                    )
                    val previewUrl = if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        LocalPreviewImageResource.buildMediaUrl(file.uri, mime, file.lastModified(), file.length())
                    } else {
                        LocalPreviewImageResource.buildUrl(file.uri, mime, file.lastModified(), file.length())
                    }
                    Uri.decode(reference) to previewUrl
                } catch (error: Exception) {
                    KardLeafLog.w(
                        PREVIEW_MEDIA_TRACE_TAG,
                        "resolve failed $referenceSummary",
                        error,
                    )
                    null
                }
            }.toMap()
            val mediaCount = result.values.count { value ->
                val mime = Uri.parse(value).getQueryParameter("mime")
                mime?.startsWith("video/") == true || mime?.startsWith("audio/") == true
            }
            KardLeafLog.d(
                PREVIEW_MEDIA_TRACE_TAG,
                "resolve done references=${references.size} resolved=${result.size} mediaCount=$mediaCount",
            )
            result
        }

    suspend fun importImage(
        sourceUri: Uri,
        currentFolder: String,
    ): String =
        withContext(Dispatchers.IO) {
            fileTreeMutationMutex.withLock {
            val importStartMs = SystemClock.elapsedRealtime()
            KardLeafLog.d(
                "KardLeafCM6Trace",
                "[insert-image] repository import start currentFolder=$currentFolder scheme=${sourceUri.scheme.orEmpty()} mime=${context.contentResolver.getType(sourceUri).orEmpty()}",
            )
            val sourceSize = queryOpenableSize(sourceUri)
            if (sourceSize != null && sourceSize > KardLeafContentLimits.IMAGE_IMPORT_MAX_BYTES) {
                KardLeafLog.w(
                    "KardLeafCM6Trace",
                    "[insert-image] repository import blocked size=$sourceSize limit=${KardLeafContentLimits.IMAGE_IMPORT_MAX_BYTES}",
                )
                return@withContext ""
            }
            val root = rootDir ?: return@withContext ""
            val configuredImageFolder = prefsManager.getImageFolder()
            val imageFolderUri = prefsManager.getImageFolderUri()?.let { Uri.parse(it) }
            val imagePathMode = prefsManager.getImagePathMode()
            val relativeImageLocation = prefsManager.getRelativeImageLocation()
            val useCurrentNoteFolder =
                imagePathMode == PrefsManager.ImagePathMode.RELATIVE &&
                    relativeImageLocation == PrefsManager.RelativeImageLocation.CURRENT_NOTE_FOLDER
            val targetFolder =
                if (useCurrentNoteFolder) {
                    findFolder(root, currentFolder) ?: getOrCreateFolder(root, currentFolder)
                } else {
                    imageFolderUri
                        ?.let { DocumentFile.fromTreeUri(context, it)?.takeIf { folder -> folder.isDirectory && folder.canWrite() } }
                        ?: getOrCreateFolder(root, configuredImageFolder)
                } ?: return@withContext ""
            val nameStartMs = SystemClock.elapsedRealtime()
            val sourceName = queryDisplayName(sourceUri).ifBlank { "image" }
            KardLeafLog.d(
                "KardLeafCM6Trace",
                "[insert-image] repository query name elapsed=${SystemClock.elapsedRealtime() - nameStartMs}ms sourceName=$sourceName",
            )
            val extension = sourceName.substringAfterLast(".", "")
                .lowercase()
                .takeIf { it in setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "avif") }
                ?: extensionFromMime(context.contentResolver.getType(sourceUri))
                ?: "png"
            val baseName = sourceName.substringBeforeLast(".").ifBlank { "image" }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .take(80)
                .ifBlank { "image" }

            var targetName = "$baseName.$extension"
            var index = 1
            val nameConflictStartMs = SystemClock.elapsedRealtime()
            while (targetFolder.findFile(targetName) != null) {
                targetName = "$baseName-$index.$extension"
                index++
            }
            KardLeafLog.d(
                "KardLeafCM6Trace",
                "[insert-image] repository target name elapsed=${SystemClock.elapsedRealtime() - nameConflictStartMs}ms conflictChecks=$index targetName=$targetName",
            )

            val mimeType = imageMimeType(targetName) ?: "image/$extension"
            val createStartMs = SystemClock.elapsedRealtime()
            val targetFile = targetFolder.createFile(mimeType, targetName) ?: return@withContext ""
            KardLeafLog.d(
                "KardLeafCM6Trace",
                "[insert-image] repository create file elapsed=${SystemClock.elapsedRealtime() - createStartMs}ms mime=$mimeType targetName=$targetName",
            )
            var copiedBytes = -1L
            val copyStartMs = SystemClock.elapsedRealtime()
            val copied =
                runCatching {
                    copiedBytes = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                        context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { output ->
                            input.copyTo(output)
                        } ?: -1L
                    } ?: -1L
                    copiedBytes >= 0L
                }.getOrElse { error ->
                    KardLeafLog.w("KardLeafCM6Trace", "[insert-image] repository copy failed targetName=$targetName", error)
                    false
                }
            KardLeafLog.d(
                "KardLeafCM6Trace",
                "[insert-image] repository copy done elapsed=${SystemClock.elapsedRealtime() - copyStartMs}ms bytes=$copiedBytes success=$copied targetName=$targetName",
            )
            if (!copied) {
                targetFile.delete()
                return@withContext ""
            }

            val referenceFolder =
                when {
                    imagePathMode == PrefsManager.ImagePathMode.ROOT ->
                        imageFolderUri?.let(::relativeFolderFromTreeUri) ?: configuredImageFolder
                    useCurrentNoteFolder -> ""
                    else -> {
                        val fixedFolder = imageFolderUri?.let(::relativeFolderFromTreeUri) ?: configuredImageFolder
                        relativePath(currentFolder, joinPath(fixedFolder, targetName)).substringBeforeLast("/", missingDelimiterValue = "")
                    }
                }
            val reference =
                if (referenceFolder.isBlank()) {
                    targetName
                } else {
                    joinPath(referenceFolder, targetName)
                }
            KardLeafLog.d(
                "KardLeafCM6Trace",
                "[insert-image] repository import done elapsed=${SystemClock.elapsedRealtime() - importStartMs}ms reference=$reference",
            )
            prefsManager.markSyncDirty()
            "![[${reference}]]"
            }
        }

    private fun extractFirstImageReference(markdown: String): String? {
        if (markdown.isBlank()) return null
        return (
            NoteFormatUtils.obsidianImageReferenceRegex
                .findAll(markdown)
                .map { it.range.first to it.groupValues[1].trim() } +
                NoteFormatUtils.localMarkdownImageReferenceRegex
                    .findAll(markdown)
                    .map { it.range.first to it.groupValues[1].trim().trim('"', '\'') }
            )
            .filter { (_, reference) -> reference.isNotBlank() && !isExternalImageReference(reference) }
            .minByOrNull { it.first }
            ?.second
    }

    private fun isExternalImageReference(reference: String): Boolean {
        val normalized = reference.trim().lowercase()
        return normalized.startsWith("http://") ||
            normalized.startsWith("https://") ||
            normalized.startsWith("data:") ||
            normalized.startsWith("file:")
    }

    /**
     * RELATIVE 图片路径模式下，移动笔记时把笔记内的图片引用从“相对源目录”改写为“相对目标目录”。
     * 仅处理本地图片引用（Obsidian `![[ref]]` 与标准 `![alt](ref)`），跳过 http/data/file 等绝对 URL。
     */
    private fun rewriteRelativeImageRefs(markdown: String, fromFolder: String, toFolder: String): String =
        NoteFormatUtils.rewriteRelativeImageRefsForMove(markdown, fromFolder, toFolder)

    private fun normalizePath(path: String): String {
        val parts = path.split("/").filter { it.isNotBlank() }
        val stack = mutableListOf<String>()
        for (p in parts) {
            when {
                p == "." -> {}
                p == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else stack.add("..")
                else -> stack.add(p)
            }
        }
        return stack.joinToString("/")
    }

    private fun relativePath(fromFolder: String, toPath: String): String {
        val fromParts = normalizePath(fromFolder).split("/").filter { it.isNotBlank() }
        val toParts = normalizePath(toPath).split("/").filter { it.isNotBlank() }
        var common = 0
        while (common < fromParts.size && common < toParts.size && fromParts[common] == toParts[common]) common++
        val up = fromParts.size - common
        val down = toParts.drop(common)
        val parts = mutableListOf<String>()
        repeat(up) { parts.add("..") }
        parts.addAll(down)
        return if (parts.isEmpty()) "" else parts.joinToString("/")
    }

    suspend fun resolveNoteThumbnailBitmap(note: Note): Bitmap? =
        withContext(Dispatchers.IO) {
            val startMs = SystemClock.elapsedRealtime()
            val reference = note.firstImageReference?.takeIf { it.isNotBlank() }
                ?: extractFirstImageReference(note.content)
                ?: run {
                    KardLeafLog.d(
                        OPEN_PATH_PROBE_TAG,
                        "external thumbnail noReference path=${note.file.path} folder=${note.folder} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                    )
                    return@withContext null
                }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external thumbnail start path=${note.file.path} folder=${note.folder} ref=$reference contentLen=${note.content.length}",
            )
            val requestKey = thumbnailStableCacheKey(note, reference, maxWidthPx = 240, maxHeightPx = 200)
            val bitmap = withTimeoutOrNull(THUMBNAIL_RESOLVE_TIMEOUT_MS) {
                thumbnailResolveLock(requestKey).withLock {
                    resolveImageThumbnailBitmapInternal(note, reference, maxWidthPx = 240, maxHeightPx = 200)
                }
            }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external thumbnail done path=${note.file.path} folder=${note.folder} ref=$reference ok=${bitmap != null} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            bitmap
        }

    suspend fun resolveImageThumbnailBitmap(
        note: Note,
        reference: String,
    ): Bitmap? =
        withContext(Dispatchers.IO) {
            val requestKey = thumbnailStableCacheKey(note, reference, maxWidthPx = 360, maxHeightPx = 360)
            withTimeoutOrNull(THUMBNAIL_RESOLVE_TIMEOUT_MS) {
                thumbnailResolveLock(requestKey).withLock {
                    resolveImageThumbnailBitmapInternal(note, reference, maxWidthPx = 360, maxHeightPx = 360)
                }
            }
        }

    private fun resolveImageThumbnailBitmapInternal(
        note: Note,
        reference: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Bitmap? {
        val startMs = SystemClock.elapsedRealtime()
        val traceId = thumbnailProbeSeq.incrementAndGet()
        val cleanReference = reference.takeIf { it.isNotBlank() } ?: return null
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external thumbnail internalStart trace=$traceId path=${note.file.path} folder=${note.folder} " +
                "rawLen=${reference.length} cleanLen=${cleanReference.length} hasSpace=${cleanReference.any { it.isWhitespace() }} " +
                "hasQuote=${cleanReference.contains('\"')} max=${maxWidthPx}x$maxHeightPx ref=$cleanReference",
        )
        val stableCacheKey = thumbnailStableCacheKey(note, cleanReference, maxWidthPx, maxHeightPx)
        val cacheKey = thumbnailVersionedCacheKey(note, cleanReference, maxWidthPx, maxHeightPx)
        val locateStartMs = SystemClock.elapsedRealtime()
        val imageFile = findImageFile(note.folder, cleanReference) ?: run {
            synchronized(noteThumbnailCache) {
                noteThumbnailCache.remove(cacheKey)
                noteThumbnailCache.remove(stableCacheKey)
            }
            thumbnailSourceSignatures.remove(stableCacheKey)
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external thumbnail imageMissing trace=$traceId path=${note.file.path} folder=${note.folder} ref=$cleanReference " +
                    "locateElapsed=${SystemClock.elapsedRealtime() - locateStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return null
        }
        val locateElapsedMs = SystemClock.elapsedRealtime() - locateStartMs
        val sourceSignature = thumbnailSourceSignature(imageFile)
        val cached = synchronized(noteThumbnailCache) {
            noteThumbnailCache.get(cacheKey) ?: noteThumbnailCache.get(stableCacheKey)
        }
        if (cached != null && !cached.isRecycled && sourceSignature.strongMetadata && thumbnailSourceSignatures[stableCacheKey] == sourceSignature) {
            synchronized(noteThumbnailCache) { noteThumbnailCache.put(cacheKey, cached) }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external thumbnail cacheHit trace=$traceId path=${note.file.path} folder=${note.folder} ref=$cleanReference " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return cached
        }
        synchronized(noteThumbnailCache) {
            noteThumbnailCache.remove(cacheKey)
            noteThumbnailCache.remove(stableCacheKey)
        }
        thumbnailSourceSignatures.remove(stableCacheKey)
        val decodeStartMs = SystemClock.elapsedRealtime()
        val bitmap = decodeOrientedSampledBitmap(imageFile, maxWidthPx = maxWidthPx, maxHeightPx = maxHeightPx)?.bitmap ?: run {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external thumbnail decodeNull trace=$traceId path=${note.file.path} folder=${note.folder} ref=$cleanReference name=${imageFile.name} " +
                    "locateElapsed=${locateElapsedMs}ms decodeElapsed=${SystemClock.elapsedRealtime() - decodeStartMs}ms " +
                    "totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return null
        }
        if (sourceSignature.strongMetadata) {
            synchronized(noteThumbnailCache) {
                noteThumbnailCache.put(cacheKey, bitmap)
                noteThumbnailCache.put(stableCacheKey, bitmap)
            }
            thumbnailSourceSignatures[stableCacheKey] = sourceSignature
        }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external thumbnail decoded trace=$traceId path=${note.file.path} folder=${note.folder} ref=$cleanReference name=${imageFile.name} " +
                "locateElapsed=${locateElapsedMs}ms decodeElapsed=${SystemClock.elapsedRealtime() - decodeStartMs}ms " +
                "totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        return bitmap
    }

    private fun thumbnailStableCacheKey(
        note: Note,
        reference: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): String =
        "stable|${rootTreeUri ?: prefsManager.getRootUri().orEmpty()}|${note.file.path}|" +
            "$maxWidthPx|$maxHeightPx|${reference.trim()}"

    private fun thumbnailVersionedCacheKey(
        note: Note,
        reference: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): String =
        "versioned|${rootTreeUri ?: prefsManager.getRootUri().orEmpty()}|${note.file.path}|${note.lastModified.time}|" +
            "$maxWidthPx|$maxHeightPx|${reference.trim()}"

    private fun thumbnailResolveLock(cacheKey: String): Mutex =
        thumbnailResolveLocks[(cacheKey.hashCode() and Int.MAX_VALUE) % thumbnailResolveLocks.size]

    private fun invalidateThumbnailCaches() {
        synchronized(noteThumbnailCache) { noteThumbnailCache.evictAll() }
        thumbnailSourceSignatures.clear()
    }

    private fun thumbnailSourceSignature(
        imageFile: DocumentFile,
    ): ThumbnailSourceSignature {
        val sourceLastModified = runCatching { imageFile.lastModified() }.getOrDefault(0L)
        return ThumbnailSourceSignature(
            uri = imageFile.uri.toString(),
            lastModified = sourceLastModified,
            length = runCatching { imageFile.length() }.getOrDefault(0L),
            strongMetadata = sourceLastModified > 0L,
        )
    }

    // 同步读内存缓存：供 Compose 首帧直接出图，避免灰色占位闪烁
    fun peekNoteThumbnail(note: Note): Bitmap? {
        val reference = (note.firstImageReference?.takeIf { it.isNotBlank() } ?: extractFirstImageReference(note.content))
            ?.takeIf { it.isNotBlank() } ?: return null
        return peekThumbnailBitmap(note, reference, maxWidthPx = 240, maxHeightPx = 200)
    }

    fun peekImageThumbnail(
        note: Note,
        reference: String,
    ): Bitmap? = peekThumbnailBitmap(note, reference, maxWidthPx = 360, maxHeightPx = 360)

    private fun peekThumbnailBitmap(
        note: Note,
        reference: String,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Bitmap? {
        val cleanReference = reference.takeIf { it.isNotBlank() } ?: return null
        val versionedKey = thumbnailVersionedCacheKey(note, cleanReference, maxWidthPx, maxHeightPx)
        val stableKey = thumbnailStableCacheKey(note, cleanReference, maxWidthPx, maxHeightPx)
        val cached = synchronized(noteThumbnailCache) {
            noteThumbnailCache.get(versionedKey) ?: noteThumbnailCache.get(stableKey)
        }
        return cached?.takeIf { !it.isRecycled }
    }

    suspend fun resolveNoteImages(
        markdown: String,
        currentFolder: String,
    ): List<NoteImage> =
        withContext(Dispatchers.IO) {
            val startMs = SystemClock.elapsedRealtime()
            if (markdown.isBlank()) return@withContext emptyList()

            val found = linkedSetOf<String>()
            NoteFormatUtils.obsidianImageReferenceRegex
                .findAll(markdown)
                .forEach { found.add(it.groupValues[1].trim()) }
            NoteFormatUtils.localMarkdownImageReferenceRegex
                .findAll(markdown)
                .forEach { found.add(it.groupValues[1].trim().trim('"', '\'')) }

            if (found.isNotEmpty()) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external resolveNoteImages start folder=$currentFolder markdownLen=${markdown.length} refs=${found.size}",
                )
            }
            val result =
                coroutineScope {
                    found.map { reference ->
                        async {
                            imageResolveSemaphore.withPermit {
                                resolveImageDataUri(currentFolder, reference, mode = "livePreview")?.let { dataUri ->
                                    NoteImage(reference = reference, dataUri = dataUri)
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
            if (found.isNotEmpty()) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external resolveNoteImages done folder=$currentFolder refs=${found.size} resolved=${result.size} " +
                        "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                )
            }
            result
        }

    private fun relativeFolderFromTreeUri(uri: Uri): String? {
        val treeUri = rootTreeUri ?: return null
        if (uri.authority != treeUri.authority) return null
        val rootDocumentId = currentRootDocumentId() ?: return null
        val imageDocumentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        return when {
            imageDocumentId == rootDocumentId -> ""
            imageDocumentId.startsWith("$rootDocumentId/") -> normalizeFolderPath(imageDocumentId.removePrefix("$rootDocumentId/"))
            else -> null
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
                }
        }.getOrNull().orEmpty()
    }

    private fun queryOpenableSize(uri: Uri): Long? {
        val queriedSize = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else -1L
                }
        }.getOrNull()?.takeIf { it > 0L }
        if (queriedSize != null) return queriedSize

        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                descriptor.length.takeIf { it > 0L }
            }
        }.getOrNull()
    }

    private fun extensionFromMime(mimeType: String?): String? =
        when (mimeType?.lowercase()) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/svg+xml" -> "svg"
            "image/avif" -> "avif"
            else -> null
        }

    private fun resolveImageWebUrl(
        currentFolder: String,
        reference: String,
    ): String? {
        val imageFile =
            findImageFileByDirectUri(currentFolder, reference)
                ?: findImageFile(currentFolder, reference)
                ?: return null
        val mimeType =
            imageMimeType(imageFile.name.orEmpty())
                ?: context.contentResolver.getType(imageFile.uri)?.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: return null
        val sourceLastModified = runCatching { imageFile.lastModified() }.getOrDefault(0L)
        val sourceLength = runCatching { imageFile.length() }.getOrDefault(0L)
        return LocalPreviewImageResource.buildUrl(
            sourceUri = imageFile.uri,
            mimeType = mimeType,
            lastModified = sourceLastModified,
            length = sourceLength,
        )
    }

    private fun resolveImageDataUri(
        currentFolder: String,
        reference: String,
        mode: String,
    ): String? {
        val startMs = SystemClock.elapsedRealtime()
        val traceRef = imageTraceRef(reference)
        imageTrace { "imageResolve start ref=$traceRef mode=$mode" }
        val directStartMs = SystemClock.elapsedRealtime()
        findImageFileByDirectUri(currentFolder, reference)?.let { directFile ->
            readImageDataUri(directFile, currentFolder, reference, startMs)?.let { dataUri ->
                imageTrace { "imageResolve directUri hit cost=${SystemClock.elapsedRealtime() - directStartMs}ms" }
                imageTrace { "imageResolve done source=directUri total=${SystemClock.elapsedRealtime() - startMs}ms" }
                return dataUri
            }
            imageTrace { "imageResolve directUri failed reason=unreadable_or_unknown_type cost=${SystemClock.elapsedRealtime() - directStartMs}ms" }
        }
        imageTrace { "imageResolve fallback findFile start" }
        val fallbackStartMs = SystemClock.elapsedRealtime()
        val imageFile = findImageFile(currentFolder, reference) ?: run {
            val fallbackElapsedMs = SystemClock.elapsedRealtime() - fallbackStartMs
            imageTrace { "imageResolve fallback miss cost=${fallbackElapsedMs}ms" }
            imageTrace { "imageResolve done source=miss total=${SystemClock.elapsedRealtime() - startMs}ms" }
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external resolveImageDataUri missing folder=$currentFolder ref=$reference elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return null
        }
        imageTrace { "imageResolve fallback hit cost=${SystemClock.elapsedRealtime() - fallbackStartMs}ms" }
        return readImageDataUri(imageFile, currentFolder, reference, startMs).also { dataUri ->
            imageTrace { "imageResolve done source=${if (dataUri != null) "fallback" else "miss"} total=${SystemClock.elapsedRealtime() - startMs}ms" }
        }
    }

    private fun readImageDataUri(
        imageFile: DocumentFile,
        currentFolder: String,
        reference: String,
        startMs: Long,
    ): String? {
        val mimeType = imageMimeType(imageFile.name.orEmpty())
            ?: context.contentResolver.getType(imageFile.uri)?.takeIf { it.startsWith("image/", ignoreCase = true) }
            ?: return null
        val imageSize = imageFile.length()
        val sourceLastModified = runCatching { imageFile.lastModified() }.getOrDefault(0L)
        val cacheKey =
            "${imageFile.uri}|$sourceLastModified|$imageSize|$mimeType"
        if (sourceLastModified > 0L) {
            synchronized(imageDataUriCache) {
                imageDataUriCache.get(cacheKey)
            }?.let { cached ->
                imageTrace { "imageResolve dataUri cacheHit total=${SystemClock.elapsedRealtime() - startMs}ms" }
                return cached
            }
        }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external resolveImageDataUri file folder=$currentFolder ref=$reference name=${imageFile.name} size=$imageSize " +
                "locateElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        if (imageSize > KardLeafContentLimits.IMAGE_DATA_URI_MAX_BYTES) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external resolveImageDataUri oversized folder=$currentFolder ref=$reference size=$imageSize elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return thumbnailImageDataUri(imageFile)?.also { dataUri ->
                if (sourceLastModified > 0L) synchronized(imageDataUriCache) { imageDataUriCache.put(cacheKey, dataUri) }
            }
        }
        val readStartMs = SystemClock.elapsedRealtime()
        val readResult = readImageBytesWithinLimit(imageFile.uri, KardLeafContentLimits.IMAGE_DATA_URI_MAX_BYTES)
        if (readResult.exceededLimit) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external resolveImageDataUri exceededLimit folder=$currentFolder ref=$reference readElapsed=${SystemClock.elapsedRealtime() - readStartMs}ms " +
                    "totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return thumbnailImageDataUri(imageFile)?.also { dataUri ->
                if (sourceLastModified > 0L) synchronized(imageDataUriCache) { imageDataUriCache.put(cacheKey, dataUri) }
            }
        }
        val bytes = readResult.bytes ?: return null

        val dataUri = "data:$mimeType;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        if (sourceLastModified > 0L) synchronized(imageDataUriCache) { imageDataUriCache.put(cacheKey, dataUri) }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external resolveImageDataUri done folder=$currentFolder ref=$reference bytes=${bytes.size} dataUriLen=${dataUri.length} " +
                "readElapsed=${SystemClock.elapsedRealtime() - readStartMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        return dataUri
    }

    private inline fun imageTrace(message: () -> String) {
        if (ENABLE_IMAGE_TRACE) KardLeafLog.d(IMAGE_TRACE_TAG, message())
    }

    private fun imageTraceRef(reference: String): String {
        val clean = Uri.decode(reference).substringBefore("#").replace("\\", "/").trim()
        val name = clean.substringAfterLast("/").take(80).ifBlank { "<blank>" }
        return "name=$name hash=${Integer.toHexString(reference.hashCode())}"
    }

    private fun readImageBytesWithinLimit(
        uri: Uri,
        maxBytes: Long,
    ): LimitedImageRead =
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return@runCatching LimitedImageRead(exceededLimit = true)
                    output.write(buffer, 0, read)
                }
                LimitedImageRead(bytes = output.toByteArray())
            } ?: LimitedImageRead()
        }.getOrDefault(LimitedImageRead())

    private fun thumbnailImageDataUri(imageFile: DocumentFile): String? {
        val bitmap = decodeSampledBitmap(imageFile, maxWidthPx = 360, maxHeightPx = 360) ?: return null
        val output = ByteArrayOutputStream()
        return if (bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)) {
            "data:image/jpeg;base64,${Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)}"
        } else {
            null
        }
    }

    private fun formatFileSize(bytes: Long): String =
        when {
            bytes >= 1024L * 1024L -> "${bytes / (1024L * 1024L)} MB"
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }

    private fun findImageFile(
        currentFolder: String,
        reference: String,
    ): DocumentFile? = findReferencedDocument(currentFolder, reference)?.file

    private fun findImageFileByDirectUri(
        currentFolder: String,
        reference: String,
    ): DocumentFile? {
        val rawRef = reference.trim().trim('"', '\'')
        val parsedUri = runCatching { Uri.parse(rawRef) }.getOrNull()
        if (parsedUri != null && parsedUri.scheme.equals("content", ignoreCase = true)) {
            val configuredImageFolderUri = prefsManager.getImageFolderUri()
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (!listOfNotNull(rootTreeUri, configuredImageFolderUri).any { isUriWithinTree(parsedUri, it) }) {
                imageTrace { "imageResolve directUri blocked outside granted roots" }
                return null
            }
            val direct = DocumentFile.fromSingleUri(context, parsedUri)?.takeIf { it.isFile }
            if (direct == null) imageTrace { "imageResolve directUri missing" }
            return direct
        }

        val treeUri = rootTreeUri ?: run {
            imageTrace { "imageResolve directUri missing" }
            return null
        }
        val rootDocumentId = currentRootDocumentId() ?: run {
            imageTrace { "imageResolve directUri missing" }
            return null
        }
        val cleanRef = normalizeFolderPath(Uri.decode(reference))
        if (cleanRef.isBlank()) {
            imageTrace { "imageResolve directUri missing" }
            return null
        }
        imageReferenceVariants(cleanRef).flatMap { imageReferenceCandidates(currentFolder, it) }.distinct().forEach { path ->
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "$rootDocumentId/$path")
            val document = DocumentFile.fromSingleUri(context, documentUri)
            if (runCatching { document?.isFile == true }.getOrDefault(false) && document != null) {
                return document
            }
        }
        imageReferenceVariants(cleanRef).forEach { variant ->
            findImageFileInConfiguredImageFolder(currentFolder, variant)?.let { return it }
        }
        imageTrace { "imageResolve directUri missing" }
        return null
    }

    private fun isUriWithinTree(uri: Uri, treeUri: Uri): Boolean {
        if (uri.authority != treeUri.authority) return false
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return false
        val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return false
        return documentId == rootId || documentId.startsWith("$rootId/")
    }

    private fun findImageFileInConfiguredImageFolder(
        currentFolder: String,
        cleanRef: String,
    ): DocumentFile? {
        val imageFolderUri = prefsManager.getImageFolderUri()?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return null
        val imageFolderDocumentId = runCatching { DocumentsContract.getTreeDocumentId(imageFolderUri) }.getOrNull() ?: return null
        val configuredFolder = normalizeFolderPath(prefsManager.getImageFolder())
        if (configuredFolder.isBlank()) return null

        imageReferenceCandidates(currentFolder, cleanRef)
            .mapNotNull { path ->
                normalizePath(path)
                    .takeIf { it.startsWith("$configuredFolder/") }
                    ?.removePrefix("$configuredFolder/")
                    ?.takeIf { it.isNotBlank() }
            }
            .distinct()
            .forEach { relativePath ->
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(imageFolderUri, "$imageFolderDocumentId/$relativePath")
                val document = DocumentFile.fromSingleUri(context, documentUri)
                if (runCatching { document?.isFile == true }.getOrDefault(false) && document != null) {
                    return document
                }
            }
        return null
    }

    private fun findReferencedDocument(
        currentFolder: String,
        reference: String,
    ): ReferencedDocument? {
        val startMs = SystemClock.elapsedRealtime()
        val root = rootDir ?: return null
        val cleanRef = normalizeFolderPath(Uri.decode(reference))
        if (cleanRef.isBlank()) return null

        val current = normalizeFolderPath(currentFolder)
        val cacheKey = "$current|$cleanRef"
        resolvedImageReferenceCache.get(cacheKey)?.let { cached ->
            val file = DocumentFile.fromSingleUri(context, cached.fileUri)
            if (file != null && runCatching { file.isFile }.getOrDefault(false)) {
                val parent = cached.parentUri?.let { DocumentFile.fromTreeUri(context, it) } ?: root
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external findReferencedDocument cacheHit folder=$currentFolder ref=$reference " +
                        "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                )
                return ReferencedDocument(parent = parent, file = file, viaDirectUri = cached.viaDirectUri)
            }
            resolvedImageReferenceCache.remove(cacheKey)
        }

        val candidates = imageReferenceVariants(cleanRef)
            .flatMap { imageReferenceCandidates(current, it) }
            .distinct()
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external findReferencedDocument start folder=$currentFolder ref=$reference cleanRef=$cleanRef candidates=${candidates.size}",
        )

        // 快路径：按 documentId 拼路径直接探测，单候选一次 provider 查询，免逐目录枚举
        val treeUri = rootTreeUri
        val rootDocId = currentRootDocumentId()
        if (treeUri != null && rootDocId != null) {
            candidates.forEachIndexed { index, path ->
                val probeStartMs = SystemClock.elapsedRealtime()
                val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "$rootDocId/$path")
                val file = DocumentFile.fromSingleUri(context, fileUri)
                val isFile = file != null && runCatching { file.isFile }.getOrDefault(false)
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external findReferencedDocument directProbe index=$index path=$path found=$isFile " +
                        "elapsed=${SystemClock.elapsedRealtime() - probeStartMs}ms",
                )
                if (isFile && file != null) {
                    val parentPath = path.substringBeforeLast("/", missingDelimiterValue = "")
                    val parentUri =
                        if (parentPath.isBlank()) {
                            null
                        } else {
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, "$rootDocId/$parentPath")
                        }
                    val parent = parentUri?.let { DocumentFile.fromTreeUri(context, it) } ?: root
                    resolvedImageReferenceCache.put(
                        cacheKey,
                        ResolvedImageReference(fileUri = fileUri, parentUri = parentUri, viaDirectUri = true),
                    )
                    KardLeafLog.d(
                        OPEN_PATH_PROBE_TAG,
                        "external findReferencedDocument done folder=$currentFolder ref=$reference found=true direct=true " +
                            "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                    )
                    return ReferencedDocument(parent = parent, file = file, viaDirectUri = true)
                }
            }
        }

        // 慢路径：逐目录枚举，兼容 documentId 非路径结构的 provider
        var result: ReferencedDocument? = null
        candidates.forEachIndexed { index, path ->
            if (result != null) return@forEachIndexed
            val candidateStartMs = SystemClock.elapsedRealtime()
            val parentPath = path.substringBeforeLast("/", missingDelimiterValue = "")
            val name = path.substringAfterLast("/")
            val parent = findFolder(root, parentPath, traceReason = "imageRef[$index]")
            val parentElapsedMs = SystemClock.elapsedRealtime() - candidateStartMs
            val findFileStartMs = SystemClock.elapsedRealtime()
            val file = parent?.findFile(name)?.takeIf { it.isFile }
            val findFileElapsedMs = SystemClock.elapsedRealtime() - findFileStartMs
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external findReferencedDocument candidate folder=$currentFolder ref=$reference index=$index path=$path " +
                    "parentFound=${parent != null} fileFound=${file != null} parentElapsed=${parentElapsedMs}ms " +
                    "findFileElapsed=${findFileElapsedMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            if (parent != null && file != null) {
                resolvedImageReferenceCache.put(
                    cacheKey,
                    ResolvedImageReference(fileUri = file.uri, parentUri = parent.uri, viaDirectUri = false),
                )
                result = ReferencedDocument(parent = parent, file = file)
            }
        }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external findReferencedDocument done folder=$currentFolder ref=$reference found=${result != null} " +
                "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        return result
    }

    // 通过 documentId 拼接直取同目录下的兄弟文件；仅在 viaDirectUri 已验证时信任「不存在」结论
    private fun findChildFile(
        target: ReferencedDocument,
        name: String,
    ): DocumentFile? {
        if (name.isBlank()) return null
        if (target.viaDirectUri && !name.contains('/')) {
            val childUri =
                runCatching {
                    val parentDocId = DocumentsContract.getDocumentId(target.parent.uri)
                    DocumentsContract.buildDocumentUriUsingTree(target.parent.uri, "$parentDocId/$name")
                }.getOrNull()
            if (childUri != null) {
                return DocumentFile.fromSingleUri(context, childUri)
                    ?.takeIf { runCatching { it.isFile }.getOrDefault(false) }
            }
        }
        return target.parent.findFile(name)?.takeIf { it.isFile }
    }

    private fun imageReferenceCandidates(
        currentFolder: String,
        cleanRef: String,
    ): List<String> =
        listOf(
            joinPath(currentFolder, cleanRef),
            cleanRef,
            joinPath(currentFolder, "attachments/$cleanRef"),
            joinPath(currentFolder, "附件/$cleanRef"),
            "attachments/$cleanRef",
            "附件/$cleanRef",
        )
            .map(::normalizePath)
            .filter { path ->
                path.isNotBlank() && path != ".." && !path.startsWith("../")
            }
            .distinct()

    private fun imageReferenceVariants(cleanRef: String): List<String> =
        listOf(cleanRef, cleanRef.substringBefore('#')).filter { it.isNotBlank() }.distinct()

    private fun decodeSampledBitmap(
        imageFile: DocumentFile,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Bitmap? {
        val startMs = SystemClock.elapsedRealtime()
        // 快路径：单次 openFileDescriptor + lseek 复位，避免两次跨进程打开文件流
        val fdBitmap =
            runCatching {
                context.contentResolver.openFileDescriptor(imageFile.uri, "r")?.use { pfd ->
                    val fd = pfd.fileDescriptor
                    Os.lseek(fd, 0L, OsConstants.SEEK_SET)
                    val fdBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFileDescriptor(fd, null, fdBounds)
                    if (fdBounds.outWidth <= 0 || fdBounds.outHeight <= 0) return@use null
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = calculateInSampleSize(fdBounds.outWidth, fdBounds.outHeight, maxWidthPx, maxHeightPx)
                    }
                    Os.lseek(fd, 0L, OsConstants.SEEK_SET)
                    BitmapFactory.decodeFileDescriptor(fd, null, options)
                }
            }.getOrNull()
        if (fdBitmap != null) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external decodeSampledBitmap fd name=${imageFile.name} decoded=${fdBitmap.width}x${fdBitmap.height} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return fdBitmap
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStartMs = SystemClock.elapsedRealtime()
        context.contentResolver.openInputStream(imageFile.uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        }
        val boundsElapsedMs = SystemClock.elapsedRealtime() - boundsStartMs
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external decodeSampledBitmap invalidBounds name=${imageFile.name} boundsElapsed=${boundsElapsedMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            return null
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxWidthPx, maxHeightPx)
        }
        val decodeStartMs = SystemClock.elapsedRealtime()
        val bitmap = context.contentResolver.openInputStream(imageFile.uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external decodeSampledBitmap done name=${imageFile.name} bounds=${bounds.outWidth}x${bounds.outHeight} " +
                "target=${maxWidthPx}x$maxHeightPx sample=${options.inSampleSize} ok=${bitmap != null} " +
                "boundsElapsed=${boundsElapsedMs}ms decodeElapsed=${SystemClock.elapsedRealtime() - decodeStartMs}ms " +
                "totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
        )
        return bitmap
    }

    private fun calculateInSampleSize(
        width: Int,
        height: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Int {
        var inSampleSize = 1
        val halfWidth = width / 2
        val halfHeight = height / 2
        while (halfWidth / inSampleSize >= reqWidth || halfHeight / inSampleSize >= reqHeight) {
            inSampleSize *= 2
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun imageMimeType(fileName: String): String? =
        when (fileName.substringAfterLast(".", "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "avif" -> "image/avif"
            else -> null
        }

    override suspend fun emptyTrash() =
        withContext(Dispatchers.IO) {
            val deletedEntities = noteDao.getTrashedNoteShellsSync()
                .filter { canRead(it.filePath) }
                .filter { entity ->
                    val deleted = findNoteDocument(entity)?.delete() == true
                    if (!deleted) KardLeafLog.e("RoomNoteRepository", "Failed to delete trashed note file: ${entity.filePath}")
                    deleted
                }

            if (deletedEntities.isNotEmpty()) {
                deletedEntities.forEach { entity ->
                    deleteNoteRecordsForPath(entity.filePath, entity.recordId)
                }
                noteDao.deleteNotesByPaths(deletedEntities.map { it.filePath })
                markSyncDirty()
            }
        }

    override suspend fun cleanupExpiredTrash(olderThanDays: Int) =
        withContext(Dispatchers.IO) {
            if (olderThanDays <= 0) return@withContext
            val cutoffMs = System.currentTimeMillis() - olderThanDays * 24L * 60L * 60L * 1000L
            val expiredPaths = noteDao.getTrashedNotePathsBefore(cutoffMs)
            if (expiredPaths.isEmpty()) return@withContext
            val expiredEntities = noteDao.getNoteShellsByPaths(expiredPaths)
            val deletedEntities = expiredEntities
                .filter { entity ->
                    val deleted = findNoteDocument(entity)?.delete() == true
                    if (!deleted) KardLeafLog.e("RoomNoteRepository", "Failed to delete expired trashed note file: ${entity.filePath}")
                    deleted
                }
            if (deletedEntities.isNotEmpty()) {
                deletedEntities.forEach { entity ->
                    prefsManager.setNotePinned(entity.filePath, false)
                    prefsManager.setNoteFavorite(entity.filePath, false)
                }
                deletedEntities.forEach { entity ->
                    deleteNoteRecordsForPath(entity.filePath, entity.recordId)
                }
                noteDao.deleteNotesByPaths(deletedEntities.map { it.filePath })
                markSyncDirty()
            }
        }

    private suspend fun resolveNoteRecordId(notePath: String): String {
        if (notePath.isBlank()) return notePath
        val entity = noteDao.getNoteShellByPath(notePath) ?: return notePath
        val rawContent =
            (findNoteDocumentDirectFirst(entity, traceReason = "resolveNoteRecordId")
                ?: findDocumentByPath(notePath, traceReason = "resolveNoteRecordId.fallbackPath"))
                ?.let { readTextOrNull(it) }
        if (notePath.isJenc() && rawContent == null) return entity.recordId
        val kardLeafId = rawContent?.let { NoteFormatUtils.extractKardLeafId(it) }?.takeIf { it.isNotBlank() }
        val recordId = kardLeafId ?: notePath
        syncNoteRecordsWithResolvedId(notePath, recordId)
        return recordId
    }

    private fun readyForWrite(path: String): Boolean {
        if (path.isJenc() || !FolderLock.encrypted(FolderLock.parent(path))) return true
        protectionError.value = "此笔记尚未完成加密，请检查默认加密密码并刷新笔记库。"
        return false
    }

    private suspend fun resolveOrCreateNoteRecordIdForRemark(notePath: String): String? {
        if (!canRead(notePath) || !readyForWrite(notePath)) return null
        if (notePath.isBlank()) return notePath
        val entity = noteDao.getNoteShellByPath(notePath) ?: return notePath
        val file = findNoteDocumentDirectFirst(entity, traceReason = "resolveOrCreateNoteRecordIdForRemark")
            ?: findDocumentByPath(notePath, traceReason = "resolveOrCreateNoteRecordIdForRemark.fallbackPath")
            ?: return notePath
        val rawContent = readTextOrNull(file) ?: return null
        val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
        NoteFormatUtils.extractKardLeafId(frontMatter)?.let { recordId ->
            syncNoteRecordsWithResolvedId(notePath, recordId)
            return recordId
        }

        val noteForFrontMatter = entity.toNote().copy(content = frontMatter.cleanContent)
        val fullContent = NoteFormatUtils.constructFileContent(noteForFrontMatter, rawContent)
        val recordId = NoteFormatUtils.extractKardLeafId(fullContent) ?: notePath
        if (recordId == notePath) return notePath

        val password = if (entity.fileName.isJenc()) textCache.password(file) else null
        writeNoteText(file, entity.fileName, fullContent, password)
        lastLocalWriteElapsedMs = SystemClock.elapsedRealtime()
        textCache.update(file, fullContent, password)

        val writtenLastModified = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        val readResult = readNoteFromFileForEditor(entity, file) ?: return notePath
        val updatedEntity = readResult.entity.copy(lastModifiedMs = writtenLastModified)
        noteDao.insertNote(updatedEntity)
        fileSignatures[notePath] = FileSignature(writtenLastModified, file.length())
        syncNoteRecordsWithResolvedId(notePath, recordId)
        return recordId
    }

    private suspend fun syncNoteRecordsWithResolvedId(
        notePath: String,
        recordId: String,
    ) {
        if (notePath.isBlank() || recordId.isBlank() || notePath == recordId) return
        noteDao.updateRecordId(notePath, recordId)
        val movedHistory = noteHistoryDao.replaceNoteId(notePath, recordId)
        val movedRemarks = noteRemarkDao.replaceNoteId(notePath, recordId)
        syncRecordStoreAfterKeyChange(movedHistory, movedRemarks, notePath, recordId)
    }

    /** noteId 键变化后仅在确有记录被迁移时同步外部主数据，避免热路径上的无谓文件 IO。 */
    private suspend fun syncRecordStoreAfterKeyChange(
        movedHistory: Int,
        movedRemarks: Int,
        oldKey: String,
        newKey: String,
    ) {
        if (movedHistory > 0) recordExternalBackup.syncHistory(oldKey, newKey)
        if (movedRemarks > 0) recordExternalBackup.syncRemarks(oldKey, newKey)
    }

    private suspend fun deleteNoteRecordsForPath(notePath: String, knownRecordId: String? = null) {
        if (notePath.isBlank()) return
        val recordId = knownRecordId?.takeIf { it.isNotBlank() } ?: resolveNoteRecordId(notePath)
        noteHistoryDao.deleteByNoteId(notePath)
        noteRemarkDao.deleteByNoteId(notePath)
        if (recordId != notePath) {
            noteHistoryDao.deleteByNoteId(recordId)
            noteRemarkDao.deleteByNoteId(recordId)
        }
        recordExternalBackup.syncRemarks(notePath, recordId)
        recordExternalBackup.syncHistory(notePath, recordId)
    }

    private fun NoteEntity.toNote(
        noteType: String? = null,
        sourceType: String? = null,
        sourceUrl: String? = null,
        updatedAtMs: Long? = null,
    ): Note {
        val noteTags = NoteFormatUtils.tagsFromStorage(yamlTags)
        if (noteTags.isNotEmpty()) {
            logYamlTagTrace("toNote path=$filePath title=$title tags=$noteTags yamlTagsRawLen=${yamlTags.length}")
        }
        return Note(
            file = java.io.File(folder, fileName),
            title = title,
            content = content,
            contentPreview = contentPreview.ifBlank { content.take(200) },
            lastModified = Date(lastModifiedMs),
            createdAt = Date(createdAtMs),
            updatedAt = Date(updatedAtMs ?: lastModifiedMs),
            color = color,
            reminder = reminder,
            isPinned = isPinned,
            isFavorite = isFavorite,
            isArchived = isArchived,
            isTrashed = isTrashed,
            deletedAt = deletedAtMs?.let { Date(it) },
            firstImageReference = firstImageReference?.takeIf { it.isNotBlank() },
            tags = noteTags,
            sourceType = sourceType,
            sourceUrl = sourceUrl,
            noteType = noteType,
        )
    }

    private suspend fun readHistorySnapshotContentSource(oldFileDoc: DocumentFile?): HistorySnapshotContentSource {
        if (oldFileDoc == null) {
            return HistorySnapshotContentSource(fallbackReason = "old-file-missing")
        }
        return try {
            val rawContent = readText(oldFileDoc)
            if (rawContent.isEmpty() && !oldFileDoc.name.orEmpty().isJenc() && oldFileDoc.length() > 0L) {
                return HistorySnapshotContentSource(fallbackReason = "old-file-read-empty")
            }
            val frontMatter = NoteFormatUtils.parseFrontMatter(rawContent)
            HistorySnapshotContentSource(
                rawContent = rawContent,
                cleanContent = frontMatter.cleanContent,
                tags = NoteFormatUtils.extractTags(frontMatter),
            )
        } catch (e: Exception) {
            HistorySnapshotContentSource(fallbackReason = "old-file-read-failed")
        }
    }

    private suspend fun saveHistorySnapshot(
        entity: NoteEntity,
        externalRawContent: String?,
        externalContent: String?,
        externalFallbackReason: String?,
    ) {
        val historyLimit = prefsManager.getHistoryVersionLimit()
        if (historyLimit <= 0) return
        val trace = currentCoroutineContext()[EditorBackTrace]
        // Reuse the same Markdown read that supplied the history body and metadata.
        val recordId = if (externalRawContent != null) {
            val resolvedId = NoteFormatUtils.extractKardLeafId(externalRawContent) ?: entity.filePath
            syncNoteRecordsWithResolvedId(entity.filePath, resolvedId)
            resolvedId
        } else {
            resolveNoteRecordId(entity.filePath)
        }
        trace?.mark("historyKey")
        val snapshotContent = externalContent ?: entity.content.also {
            logRoomContentAudit(
                "history snapshot fallback to Room content reason=${externalFallbackReason ?: "external-content-null"} path=${entity.filePath} roomLen=${entity.content.length}",
            )
        }
        noteHistoryDao.insert(
            NoteHistoryEntity(
                noteId = recordId,
                title = entity.title,
                content = snapshotContent,
                savedAtMs = System.currentTimeMillis(),
            ),
        )
        noteHistoryDao.pruneOldVersions(recordId, historyLimit)
        trace?.mark("historyRoom")
        recordExternalBackup.syncHistory(recordId)
    }

    private fun hasTitleOrContentChanged(
        entity: NoteEntity,
        note: Note,
        externalContent: String? = null,
    ): Boolean {
        return entity.title != note.title || (externalContent ?: entity.content) != note.content
    }

    private fun getArchiveFolder(
        root: DocumentFile,
        create: Boolean,
        folder: String = "",
    ): DocumentFile? {
        val path = FolderLock.archivePath(folder)
        return if (create) getOrCreateFolder(root, path) else findFolder(root, path)
    }

    private fun findArchiveNoteDocument(
        root: DocumentFile,
        fileName: String,
    ): DocumentFile? =
        getArchiveFolder(root, create = false)?.findFile(fileName)?.takeIf { it.isFile }

    private fun getTrashRoot(
        root: DocumentFile,
        create: Boolean,
    ): DocumentFile? {
        val configuredName = prefsManager.getTrashFolderName()
        val configured = root.findFile(configuredName)
        if (configured != null) return configured
        if (!create && configuredName != "Trash") {
            root.findFile("Trash")?.let { return it }
        }
        return if (create) root.createDirectory(configuredName) else null
    }

    private fun findNoteDocumentByDirectUri(
        entity: NoteEntity,
        traceReason: String? = null,
    ): DocumentFile? {
        val startMs = SystemClock.elapsedRealtime()
        val treeUri = rootTreeUri ?: run {
            if (traceReason != null) {
                KardLeafLog.w(OPEN_PATH_PROBE_TAG, "external directUri noTreeUri reason=$traceReason path=${entity.filePath}")
            }
            return null
        }
        val rootDocumentId =
            currentRootDocumentId()
                ?: run {
                    if (traceReason != null) {
                        KardLeafLog.w(OPEN_PATH_PROBE_TAG, "external directUri noRootDocumentId reason=$traceReason path=${entity.filePath}")
                    }
                    return null
                }

        val basePath = joinPath(entity.folder, entity.fileName)
        val candidates = mutableListOf<String>().apply {
            if (!entity.isTrashed) {
                if (entity.isArchived) {
                    add(joinPath(entity.folder, "Archived/${entity.fileName}"))
                    add(joinPath(ARCHIVE_ROOT_PATH, entity.fileName))
                }
                if (entity.isPinned) add(joinPath(entity.folder, "Pinned/${entity.fileName}"))
                add(basePath)
            }
        }.distinct()

        if (candidates.isEmpty()) {
            if (traceReason != null) {
                KardLeafLog.d(OPEN_PATH_PROBE_TAG, "external directUri skip reason=$traceReason path=${entity.filePath} trashed=${entity.isTrashed}")
            }
            return null
        }

        for (candidate in candidates) {
            val documentId = "$rootDocumentId/$candidate"
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
            val checkStartMs = SystemClock.elapsedRealtime()
            val document = DocumentFile.fromSingleUri(context, documentUri)
            val isFile = runCatching { document?.isFile == true }.getOrDefault(false)
            val checkElapsedMs = SystemClock.elapsedRealtime() - checkStartMs
            if (traceReason != null || checkElapsedMs >= 16L) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external directUri check reason=${traceReason ?: "slow"} path=${entity.filePath} " +
                        "candidate=$candidate found=$isFile elapsed=${checkElapsedMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                )
            }
            if (isFile && document != null) {
                if (traceReason != null) {
                    KardLeafLog.d(
                        OPEN_PATH_PROBE_TAG,
                        "external directUri hit reason=$traceReason path=${entity.filePath} candidate=$candidate " +
                            "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                    )
                }
                return document
            }
        }

        if (traceReason != null) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external directUri miss reason=$traceReason path=${entity.filePath} candidates=${candidates.size} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
        }
        return null
    }

    private fun findNoteDocumentDirectFirst(
        entity: NoteEntity,
        traceReason: String,
    ): DocumentFile? {
        val direct = findNoteDocumentByDirectUri(entity, traceReason = "$traceReason.directUri")
        if (direct != null) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external reuseDirectUri directUriReuseHit reason=$traceReason path=${entity.filePath} " +
                    "uri=${direct.uri} skipFindFileAfterDirectHit",
            )
            return direct
        }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "external fallbackFindFileAfterDirectMiss reason=$traceReason path=${entity.filePath}",
        )
        return findNoteDocument(entity, traceReason = "$traceReason.fallbackFindFile")
    }

    private fun findNoteDocument(
        entity: NoteEntity,
        traceReason: String? = null,
    ): DocumentFile? {
        val startMs = SystemClock.elapsedRealtime()
        val root = rootDir ?: run {
            if (traceReason != null) {
                KardLeafLog.w(OPEN_PATH_PROBE_TAG, "external findNoteDocument noRoot reason=$traceReason path=${entity.filePath}")
            }
            return null
        }
        if (traceReason != null) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external findNoteDocument start reason=$traceReason path=${entity.filePath} folder=${entity.folder} " +
                    "fileName=${entity.fileName} archived=${entity.isArchived} trashed=${entity.isTrashed} pinned=${entity.isPinned}",
            )
        }
        val baseFolderStartMs = SystemClock.elapsedRealtime()
        val baseFolder =
            if (entity.isTrashed) {
                getTrashRoot(root, create = false)?.let {
                    findFolder(it, entity.folder, traceReason = traceReason?.let { reason -> "$reason.trashFolder" })
                }
            } else {
                findFolder(root, entity.folder, traceReason = traceReason?.let { "$it.baseFolder" })
            } ?: run {
                if (traceReason != null) {
                    KardLeafLog.w(
                        OPEN_PATH_PROBE_TAG,
                        "external findNoteDocument noBaseFolder reason=$traceReason path=${entity.filePath} folder=${entity.folder} " +
                            "baseFolderElapsed=${SystemClock.elapsedRealtime() - baseFolderStartMs}ms",
                    )
                }
                return null
            }
        val baseFolderElapsedMs = SystemClock.elapsedRealtime() - baseFolderStartMs

        fun findDirect(label: String, folder: DocumentFile, fileName: String): DocumentFile? {
            val findStartMs = SystemClock.elapsedRealtime()
            val found = folder.findFile(fileName)?.takeIf { it.isFile }
            val findElapsedMs = SystemClock.elapsedRealtime() - findStartMs
            if (traceReason != null || findElapsedMs >= 16L) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external findNoteDocument findFile reason=${traceReason ?: "slow"} label=$label path=${entity.filePath} " +
                        "fileName=$fileName found=${found != null} elapsed=${findElapsedMs}ms",
                )
            }
            return found
        }

        val result = when {
            entity.isTrashed -> findDirect("trashBase", baseFolder, entity.fileName)
            entity.isArchived -> run {
                val archivedFolderStartMs = SystemClock.elapsedRealtime()
                val archivedFolder = baseFolder.findFile("Archived")
                val archivedFolderElapsedMs = SystemClock.elapsedRealtime() - archivedFolderStartMs
                if (traceReason != null || archivedFolderElapsedMs >= 16L) {
                    KardLeafLog.d(
                        OPEN_PATH_PROBE_TAG,
                        "external findNoteDocument archivedFolder reason=${traceReason ?: "slow"} path=${entity.filePath} " +
                            "found=${archivedFolder != null} elapsed=${archivedFolderElapsedMs}ms",
                    )
                }
                archivedFolder?.let { findDirect("archived", it, entity.fileName) } ?: findArchiveNoteDocument(root, entity.fileName) ?: findDirect("baseFallback", baseFolder, entity.fileName)
            }
            entity.isPinned -> {
                val pinnedFolderStartMs = SystemClock.elapsedRealtime()
                val pinnedFolder = baseFolder.findFile("Pinned")
                val pinnedFolderElapsedMs = SystemClock.elapsedRealtime() - pinnedFolderStartMs
                if (traceReason != null || pinnedFolderElapsedMs >= 16L) {
                    KardLeafLog.d(
                        OPEN_PATH_PROBE_TAG,
                        "external findNoteDocument pinnedFolder reason=${traceReason ?: "slow"} path=${entity.filePath} " +
                            "found=${pinnedFolder != null} elapsed=${pinnedFolderElapsedMs}ms",
                    )
                }
                pinnedFolder?.let { findDirect("pinned", it, entity.fileName) } ?: findDirect("baseFallback", baseFolder, entity.fileName)
            }
            else -> findDirect("base", baseFolder, entity.fileName)
        }
        if (traceReason != null || baseFolderElapsedMs >= 16L) {
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "external findNoteDocument done reason=${traceReason ?: "slow"} path=${entity.filePath} " +
                    "folder=${entity.folder} fileName=${entity.fileName} found=${result != null} " +
                    "baseFolderElapsed=${baseFolderElapsedMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
        }
        return result
    }

    private fun findFolder(
        root: DocumentFile,
        path: String,
        traceReason: String? = null,
    ): DocumentFile? {
        val startMs = SystemClock.elapsedRealtime()
        val normalized = normalizeFolderPath(path)
        if (normalized.isBlank()) {
            if (traceReason != null) {
                KardLeafLog.d(OPEN_PATH_PROBE_TAG, "external findFolder root reason=$traceReason path=$path elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
            }
            return root
        }
        var current: DocumentFile = root
        normalized.split("/").forEachIndexed { index, segment ->
            val segmentStartMs = SystemClock.elapsedRealtime()
            val next = current.findFile(segment)?.takeIf { it.isDirectory }
            val segmentElapsedMs = SystemClock.elapsedRealtime() - segmentStartMs
            if (traceReason != null || segmentElapsedMs >= 16L) {
                KardLeafLog.d(
                    OPEN_PATH_PROBE_TAG,
                    "external findFolder segment reason=${traceReason ?: "slow"} path=$normalized index=$index segment=$segment " +
                        "found=${next != null} elapsed=${segmentElapsedMs}ms totalElapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                )
            }
            current = next ?: return null
        }
        if (traceReason != null) {
            KardLeafLog.d(OPEN_PATH_PROBE_TAG, "external findFolder done reason=$traceReason path=$normalized elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
        }
        return current
    }

    private fun getOrCreateFolder(
        root: DocumentFile,
        path: String,
    ): DocumentFile? {
        val normalized = normalizeFolderPath(path)
        if (normalized.isBlank()) return root
        var current: DocumentFile = root
        normalized.split("/").forEach { segment ->
            current =
                current.findFile(segment)?.takeIf { it.isDirectory }
                    ?: current.createDirectory(segment)
                    ?: return null
        }
        return current
    }

    private fun relocateDocument(
        document: DocumentFile,
        sourceParent: DocumentFile,
        targetParent: DocumentFile,
        oldName: String,
        newName: String,
    ): DocumentFile? {
        if (sourceParent.uri == targetParent.uri) {
            return if (renameFolderDocument(sourceParent, document, oldName, newName)) {
                sourceParent.findFile(newName) ?: document
            } else {
                null
            }
        }
        if (oldName != newName || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        val sourceParentUri = moveDocumentUri(sourceParent) ?: return null
        val targetParentUri = moveDocumentUri(targetParent) ?: return null
        val movedUri = DocumentsContract.moveDocument(
            context.contentResolver,
            document.uri,
            sourceParentUri,
            targetParentUri,
        ) ?: return null
        return DocumentFile.fromSingleUri(context, movedUri)
    }

    private fun moveDocumentUri(document: DocumentFile): Uri? {
        val uri = document.uri
        if (!DocumentsContract.isTreeUri(uri)) return uri
        val documentId = runCatching { DocumentsContract.getDocumentId(uri) }
            .recoverCatching { DocumentsContract.getTreeDocumentId(uri) }
            .getOrNull() ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(uri, documentId)
    }

    private fun renameFolderDocument(
        parent: DocumentFile,
        folder: DocumentFile,
        oldName: String,
        newName: String,
    ): Boolean {
        if (!isCaseOnlyFolderRename(oldName, newName)) {
            if (!folder.renameTo(newName)) return false
            if (!FolderLock.isMarker(oldName) && !FolderLock.isMarker(newName)) return true
            if (folder.name == newName) return true
            check(folder.renameTo(oldName)) { "存储位置更改了目标名称，回退失败，请检查文件夹" }
            return false
        }
        val temporaryName = ".kardleaf-rename-${System.nanoTime()}"
        if (!folder.renameTo(temporaryName)) return false
        val temporaryFolder = parent.findFile(temporaryName)
        val renamed = temporaryFolder?.renameTo(newName) == true
        if (!renamed) temporaryFolder?.renameTo(oldName)
        return renamed
    }

    private fun deleteFolder(
        root: DocumentFile,
        path: String,
    ) {
        val normalized = normalizeFolderPath(path)
        if (normalized.isBlank()) return
        val parent = normalized.substringBeforeLast("/", missingDelimiterValue = "")
        val name = normalized.substringAfterLast("/")
        val parentFolder = findFolder(root, parent) ?: return
        parentFolder.findFile(name)?.takeIf { it.isDirectory }?.delete()
    }

    private fun normalizeFolderPath(path: String): String {
        return path
            .replace("\\", "/")
            .split("/")
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "." }
            .joinToString("/")
    }

    private fun joinPath(
        folder: String,
        fileName: String,
    ): String = normalizeFolderPath(folder).takeIf { it.isNotBlank() }?.let { "$it/$fileName" } ?: fileName

    private fun folderPathWithParents(path: String): List<String> {
        val parts = normalizeFolderPath(path).split("/").filter { it.isNotBlank() }
        return parts.indices.map { index -> parts.take(index + 1).joinToString("/") }
    }
}

internal fun NoteEntity.renamedWikilinkTargets(newPath: String, newFileName: String, newTitle: String) =
    listOf(title, fileName, filePath, newTitle, newFileName, newPath)

internal fun isCaseOnlyFolderRename(currentName: String, newName: String): Boolean =
    currentName != newName && currentName.equals(newName, ignoreCase = true)

internal fun isValidFolderRelocation(oldPath: String, newPath: String): Boolean {
    if (oldPath.isBlank() || newPath.isBlank() || oldPath == newPath || newPath.startsWith("$oldPath/")) return false
    val oldParent = oldPath.substringBeforeLast("/", missingDelimiterValue = "")
    val newParent = newPath.substringBeforeLast("/", missingDelimiterValue = "")
    return oldParent == newParent || oldPath.substringAfterLast("/") == newPath.substringAfterLast("/")
}

internal fun resolveFileTreeMovePath(sourcePath: String, targetParent: String): String? {
    val source = sourcePath.replace('\\', '/').trim('/')
    val parent = targetParent.replace('\\', '/').trim('/')
    val fileName = source.substringAfterLast('/').takeIf { source.isNotBlank() && it.isNotBlank() } ?: return null
    val target = if (parent.isBlank()) fileName else "$parent/$fileName"
    return target.takeUnless { it == source }
}

internal fun remapTreePath(path: String, oldPath: String, newPath: String): String =
    when {
        path == oldPath -> newPath
        path.startsWith("$oldPath/") -> newPath + path.removePrefix(oldPath)
        else -> path
    }

private fun NoteRemarkEntity.toNoteRemark(): NoteRemark =
    NoteRemark(
        id = id,
        noteId = noteId,
        content = content,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
    )
