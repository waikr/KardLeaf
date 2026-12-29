package com.kangle.kardleaf.data.templates

import com.kangle.kardleaf.data.repository.FolderLock
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.documentfile.provider.DocumentFile
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.kangle.kardleaf.data.utils.KardLeafLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

const val DEFAULT_TEMPLATE_FOLDER = "模板"
const val DEFAULT_TEMPLATE_DATE_FORMAT = "YYYY-MM-DD"
const val DEFAULT_TEMPLATE_TIME_FORMAT = "HH:mm"

private const val TEMPLATE_SYSTEM_FOLDER = ".KardLeaf"
private const val TEMPLATE_CONFIG_FILE = "templates.json"
private const val MAX_TEMPLATE_CONFIG_BYTES = 64 * 1024L
private const val MAX_TEMPLATE_BYTES = 1024 * 1024L
// ponytail: keep the popup bounded; add paging only if very large vaults need it.
private const val MAX_TEMPLATE_FOLDER_SUGGESTIONS = 50
private const val MAX_LOG_CHILD_NAMES = 20
private const val TEMPLATE_LOG_TAG = "KardLeafTemplates"

data class TemplateSettings(
    val folder: String = DEFAULT_TEMPLATE_FOLDER,
    val dateFormat: String = DEFAULT_TEMPLATE_DATE_FORMAT,
    val timeFormat: String = DEFAULT_TEMPLATE_TIME_FORMAT,
)

data class TemplateConfigLoadResult(
    val settings: TemplateSettings,
    val message: String? = null,
)

data class TemplateFile(
    val relativePath: String,
    val uri: Uri,
)

data class TemplateScanResult(
    val settings: TemplateSettings,
    val files: List<TemplateFile> = emptyList(),
    val message: String? = null,
    val errors: List<String> = emptyList(),
)

data class TemplateRenderResult(
    val content: String? = null,
    val errorMessage: String? = null,
)

internal data class DecodedTemplateConfig(
    val settings: TemplateSettings,
    val rawObject: JsonObject,
    val message: String? = null,
)

internal object TemplateConfigCodec {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    fun decode(raw: String?): DecodedTemplateConfig {
        if (raw.isNullOrBlank()) {
            return DecodedTemplateConfig(TemplateSettings(), JsonObject(), "templates.json 为空，已使用安全默认值")
        }
        val objectValue = runCatching { JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject }
            .getOrNull()
            ?: return DecodedTemplateConfig(TemplateSettings(), JsonObject(), "templates.json 格式错误，已使用安全默认值")

        val folder = objectValue.stringValue("folder")?.let(::normalizeTemplateFolder)
        val dateFormat = objectValue.stringValue("dateFormat")
            ?.takeIf(TemplateRenderer::isPatternUsable)
        val timeFormat = objectValue.stringValue("timeFormat")
            ?.takeIf(TemplateRenderer::isPatternUsable)
        val invalidFields = buildList {
            if (objectValue.has("folder") && folder == null) add("folder")
            if (objectValue.has("dateFormat") && dateFormat == null) add("dateFormat")
            if (objectValue.has("timeFormat") && timeFormat == null) add("timeFormat")
        }
        val settings = TemplateSettings(
            folder = folder ?: DEFAULT_TEMPLATE_FOLDER,
            dateFormat = dateFormat ?: DEFAULT_TEMPLATE_DATE_FORMAT,
            timeFormat = timeFormat ?: DEFAULT_TEMPLATE_TIME_FORMAT,
        )
        val message = invalidFields.takeIf { it.isNotEmpty() }
            ?.joinToString(", ", prefix = "templates.json 字段无效：")
            ?.plus("，已使用安全默认值")
        return DecodedTemplateConfig(settings, objectValue, message)
    }

    fun encode(settings: TemplateSettings, raw: String?): String {
        val objectValue = runCatching { JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject }
            .getOrNull()
            ?: JsonObject()
        objectValue.addProperty("folder", normalizeTemplateFolder(settings.folder) ?: DEFAULT_TEMPLATE_FOLDER)
        objectValue.addProperty(
            "dateFormat",
            settings.dateFormat.takeIf(TemplateRenderer::isPatternUsable) ?: DEFAULT_TEMPLATE_DATE_FORMAT,
        )
        objectValue.addProperty(
            "timeFormat",
            settings.timeFormat.takeIf(TemplateRenderer::isPatternUsable) ?: DEFAULT_TEMPLATE_TIME_FORMAT,
        )
        return gson.toJson(objectValue)
    }

    private fun JsonObject.stringValue(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()
}

internal object TemplateRenderer {
    private val tokenPattern = Regex("""\{\{(title|date|time)(?::([^{}]*))?\}\}|\{\{[^{}]*\}\}""")
    private val momentTokens = listOf(
        "YYYY" to "yyyy",
        "MM" to "MM",
        "DD" to "dd",
        "HH" to "HH",
        "mm" to "mm",
        "ss" to "ss",
    )

    fun render(
        template: String,
        title: String,
        dateFormat: String = DEFAULT_TEMPLATE_DATE_FORMAT,
        timeFormat: String = DEFAULT_TEMPLATE_TIME_FORMAT,
        date: Date = Date(),
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = tokenPattern.replace(template) { match ->
        val name = match.groupValues[1]
        if (name.isBlank()) return@replace match.value
        val customFormat = match.groupValues[2].takeIf { it.isNotEmpty() }
        when (name) {
            "title" -> match.value.takeIf { customFormat == null }?.let { title } ?: match.value
            "date" -> format(customFormat ?: dateFormat, date, locale, timeZone) ?: match.value
            "time" -> format(customFormat ?: timeFormat, date, locale, timeZone) ?: match.value
            else -> match.value
        }
    }

    fun isPatternUsable(pattern: String): Boolean =
        pattern.isNotBlank() && format(pattern, Date(0L), Locale.US, TimeZone.getTimeZone("UTC")) != null

    fun preview(pattern: String): String =
        format(pattern, Date(), Locale.getDefault(), TimeZone.getDefault()).orEmpty()

    fun hasYamlFrontMatter(template: String): Boolean =
        template.removePrefix("\uFEFF").lineSequence().firstOrNull()?.trimEnd('\r')?.trim() == "---"

    fun stripYamlFrontMatter(template: String): String {
        val source = template.removePrefix("\uFEFF")
        if (!hasYamlFrontMatter(source)) return template
        val firstLineEnd = source.indexOf('\n').let { if (it >= 0) it else source.length }
        var cursor = if (firstLineEnd < source.length) firstLineEnd + 1 else source.length
        while (cursor < source.length) {
            val lineEnd = source.indexOf('\n', cursor).let { if (it >= 0) it else source.length }
            val line = source.substring(cursor, lineEnd).trimEnd('\r').trim()
            if (line == "---" || line == "...") {
                val bodyStart = if (lineEnd < source.length) lineEnd + 1 else lineEnd
                return source.substring(bodyStart)
            }
            cursor = if (lineEnd < source.length) lineEnd + 1 else lineEnd
        }
        return template
    }

    private fun format(
        momentPattern: String,
        date: Date,
        locale: Locale,
        timeZone: TimeZone,
    ): String? = runCatching {
        SimpleDateFormat(momentToJavaPattern(momentPattern), locale).apply {
            this.timeZone = timeZone
            isLenient = false
        }.format(date)
    }.getOrNull()

    private fun momentToJavaPattern(pattern: String): String {
        val result = StringBuilder(pattern.length)
        var index = 0
        while (index < pattern.length) {
            val token = momentTokens.firstOrNull { (moment, _) -> pattern.startsWith(moment, index) }
            if (token != null) {
                result.append(token.second)
                index += token.first.length
                continue
            }
            val character = pattern[index]
            if (character.code in 0..127 && character.isLetter()) {
                result.append('\'').append(character).append('\'')
            } else if (character == '\'') {
                result.append("''")
            } else {
                result.append(character)
            }
            index++
        }
        return result.toString()
    }
}

internal fun normalizeTemplateFolder(value: String): String? {
    val raw = value.trim().replace('\\', '/')
    if (raw.startsWith('/')) return null
    val normalized = raw.trimEnd('/')
    if (normalized.isBlank()) return ""
    val segments = normalized.split('/')
    if (segments.any { it.isBlank() || it == "." || it == ".." || it == TEMPLATE_SYSTEM_FOLDER }) return null
    return segments.joinToString("/")
}

private fun String.logValue(): String = replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n")

class TemplateStore(private val context: Context) {
    private val scanCacheLock = Any()
    private var cachedScanRoot: String? = null
    private var cachedScanResult: TemplateScanResult? = null

    fun cachedScan(rootUri: Uri?): TemplateScanResult? {
        val rootKey = rootUri?.toString() ?: return null
        return synchronized(scanCacheLock) {
            cachedScanResult?.takeIf { cachedScanRoot == rootKey }
        }
    }

    private fun cacheScan(rootUri: Uri?, result: TemplateScanResult) {
        val rootKey = rootUri?.toString() ?: return
        synchronized(scanCacheLock) {
            cachedScanRoot = rootKey
            cachedScanResult = result
        }
    }

    suspend fun loadConfig(rootUri: Uri?): TemplateConfigLoadResult = withContext(Dispatchers.IO) {
        loadConfigSync(rootUri)
    }

    suspend fun saveConfig(rootUri: Uri?, settings: TemplateSettings): Result<Unit> = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "saveConfig start rootUri=${rootUri?.toString() ?: "null"} folder=${settings.folder.logValue()} " +
                "dateFormat=${settings.dateFormat.logValue()} timeFormat=${settings.timeFormat.logValue()}",
        )
        val result = runCatching {
            val root = readableRoot(rootUri) ?: error("当前笔记库不可读取")
            if (!root.canWrite()) error("当前笔记库没有写入权限")
            val systemFolder = findChild(root, TEMPLATE_SYSTEM_FOLDER)
                ?: root.createDirectory(TEMPLATE_SYSTEM_FOLDER)
                ?: error("无法创建 .KardLeaf 目录")
            if (!systemFolder.isDirectory || !systemFolder.canWrite()) error(".KardLeaf 目录没有写入权限")
            val configFile = findChild(systemFolder, TEMPLATE_CONFIG_FILE)
            val raw = if (configFile != null) {
                if (!configFile.isFile || !configFile.canRead()) error("无法读取 .KardLeaf/templates.json")
                readUtf8(configFile, MAX_TEMPLATE_CONFIG_BYTES)
            } else {
                null
            }
            val target = configFile ?: systemFolder.createFile("application/json", TEMPLATE_CONFIG_FILE)
                ?: error("无法创建 .KardLeaf/templates.json")
            context.contentResolver.openOutputStream(target.uri, "wt")?.use { output ->
                OutputStreamWriter(output, StandardCharsets.UTF_8).use { writer ->
                    writer.write(TemplateConfigCodec.encode(settings, raw))
                    writer.flush()
                }
            } ?: error("无法写入 .KardLeaf/templates.json")
        }
        result.onFailure { error ->
            KardLeafLog.e(TEMPLATE_LOG_TAG, "save templates config failed", error)
        }
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "saveConfig done success=${result.isSuccess} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
        )
        result
    }

    suspend fun checkFolder(rootUri: Uri?, folder: String): String? = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "checkFolder start rootUri=${rootUri?.toString() ?: "null"} input=${folder.logValue()}",
        )
        val result = runCatching {
            val normalized = normalizeTemplateFolder(folder)
            if (normalized == null) {
                KardLeafLog.d(TEMPLATE_LOG_TAG, "checkFolder invalid input=${folder.logValue()}")
                "模板文件夹路径无效：只能填写仓库根目录下的相对路径"
            } else {
                KardLeafLog.d(TEMPLATE_LOG_TAG, "checkFolder normalized=${normalized.logValue()}")
                val root = readableRoot(rootUri)
                if (root == null) {
                    "当前笔记库不可读取，请重新授予仓库权限"
                } else {
                    val directory = resolveDirectory(root, normalized)
                    val message = when {
                        directory == null -> "模板文件夹不存在：${normalized.ifBlank { "仓库根目录" }}"
                        !directory.canRead() -> "模板文件夹没有读取权限"
                        else -> null
                    }
                    KardLeafLog.d(
                        TEMPLATE_LOG_TAG,
                        "checkFolder resolved=${documentSummary(directory)} message=${message ?: "OK"}",
                    )
                    message
                }
            }
        }.getOrElse { error ->
            KardLeafLog.e(TEMPLATE_LOG_TAG, "check templates folder failed", error)
            "模板文件夹检查失败：请确认仓库权限有效"
        }
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "checkFolder done result=${result ?: "OK"} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
        )
        result
    }

    suspend fun suggestTemplateFolders(rootUri: Uri?, query: String): List<String> = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "suggestFolders start rootUri=${rootUri?.toString() ?: "null"} query=${query.logValue()}",
        )
        val result = runCatching {
            val root = readableRoot(rootUri) ?: return@runCatching emptyList()
            val normalizedQuery = query.trim().replace('\\', '/')
            if (normalizedQuery.startsWith('/')) return@runCatching emptyList()
            val slashIndex = normalizedQuery.lastIndexOf('/')
            val parentPath = if (slashIndex >= 0) normalizedQuery.substring(0, slashIndex).trim('/') else ""
            val childQuery = if (slashIndex >= 0) normalizedQuery.substring(slashIndex + 1) else normalizedQuery
            val parent = resolveDirectory(root, parentPath) ?: return@runCatching emptyList()
            val childrenResult = runCatching { parent.listFiles().toList() }
            if (childrenResult.isFailure) {
                KardLeafLog.e(
                    TEMPLATE_LOG_TAG,
                    "suggestFolders listFiles failed parent=${documentSummary(parent)}",
                    childrenResult.exceptionOrNull() ?: IllegalStateException("unknown listFiles error"),
                )
                return@runCatching emptyList()
            }
            val children = childrenResult.getOrThrow()
            children.asSequence()
                .filter { child ->
                    child.isDirectory &&
                        child.canRead() &&
                        child.name?.trim().orEmpty().isNotBlank() &&
                        !FolderLock.isMarker(child.name.orEmpty()) && child.name != TEMPLATE_SYSTEM_FOLDER
                }
                .map { child ->
                    val name = child.name!!.trim()
                    if (parentPath.isBlank()) name else "$parentPath/$name"
                }
                .filter { it.substringAfterLast('/').contains(childQuery, ignoreCase = true) }
                .sorted()
                .take(MAX_TEMPLATE_FOLDER_SUGGESTIONS)
                .toList()
        }.getOrElse { error ->
            KardLeafLog.e(TEMPLATE_LOG_TAG, "suggestFolders failed", error)
            emptyList()
        }
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "suggestFolders done count=${result.size} values=${result.joinToString("|").logValue()} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
        )
        result
    }

    suspend fun scanTemplates(rootUri: Uri?): TemplateScanResult = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        KardLeafLog.d(TEMPLATE_LOG_TAG, "scanTemplates start rootUri=${rootUri?.toString() ?: "null"}")
        val config = loadConfigSync(rootUri)
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "scanTemplates config folder=${config.settings.folder.logValue()} dateFormat=${config.settings.dateFormat.logValue()} " +
                "timeFormat=${config.settings.timeFormat.logValue()} message=${config.message ?: "none"}",
        )
        val root = readableRoot(rootUri)
            ?: return@withContext TemplateScanResult(config.settings, message = config.message ?: "当前笔记库不可读取").also {
                cacheScan(rootUri, it)
                KardLeafLog.d(
                    TEMPLATE_LOG_TAG,
                    "scanTemplates stop reason=root-unreadable elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
                )
            }
        val folder = normalizeTemplateFolder(config.settings.folder)
        if (folder == null) {
            return@withContext TemplateScanResult(config.settings, message = "模板文件夹路径无效").also {
                cacheScan(rootUri, it)
                KardLeafLog.d(
                    TEMPLATE_LOG_TAG,
                    "scanTemplates stop reason=invalid-folder folder=${config.settings.folder.logValue()} " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
                )
            }
        }
        val directory = resolveDirectory(root, folder)
            ?: return@withContext TemplateScanResult(
                settings = config.settings,
                message = listOfNotNull(config.message, "模板文件夹不存在：${folder.ifBlank { "仓库根目录" }}").joinToString("；"),
            ).also {
                cacheScan(rootUri, it)
                KardLeafLog.d(
                    TEMPLATE_LOG_TAG,
                    "scanTemplates stop reason=directory-not-found folder=${folder.logValue()} " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
                )
            }
        val files = mutableListOf<TemplateFile>()
        val errors = mutableListOf<String>()
        scanDirectory(directory, "", files, errors)
        return@withContext TemplateScanResult(
            settings = config.settings,
            files = files.sortedBy { it.relativePath },
            message = config.message,
            errors = errors,
        ).also {
            cacheScan(rootUri, it)
            KardLeafLog.d(
                TEMPLATE_LOG_TAG,
                "scanTemplates done directory=${documentSummary(directory)} files=${files.size} errors=${errors.size} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
            )
        }
    }

    suspend fun renderTemplate(
        file: TemplateFile,
        settings: TemplateSettings,
        title: String,
    ): TemplateRenderResult = withContext(Dispatchers.IO) {
        runCatching {
            check(!FolderLock.contains(settings.folder) && !FolderLock.contains(file.relativePath)) { "隐私分类不能作为模板来源" }
            val document = DocumentFile.fromSingleUri(context, file.uri)
                ?.takeIf { it.isFile && it.canRead() }
                ?: error("无法读取模板：${file.relativePath}")
            val template = readUtf8(document, MAX_TEMPLATE_BYTES).removePrefix("\uFEFF")
            val body = TemplateRenderer.stripYamlFrontMatter(template)
            if (body.length != template.length) {
                KardLeafLog.d(
                    TEMPLATE_LOG_TAG,
                    "renderTemplate ignored frontMatter file=${file.relativePath.logValue()} " +
                        "removedChars=${template.length - body.length}",
                )
            }
            TemplateRenderResult(
                content = TemplateRenderer.render(
                    template = body,
                    title = title,
                    dateFormat = settings.dateFormat,
                    timeFormat = settings.timeFormat,
                ),
            )
        }.getOrElse { error ->
            KardLeafLog.e(TEMPLATE_LOG_TAG, "read template failed path=${file.relativePath}", error)
            TemplateRenderResult(errorMessage = error.message ?: "读取模板失败")
        }
    }

    private fun loadConfigSync(rootUri: Uri?): TemplateConfigLoadResult = runCatching {
        loadConfigSyncUnsafe(rootUri)
    }.getOrElse { error ->
        KardLeafLog.e(TEMPLATE_LOG_TAG, "load templates config failed", error)
        TemplateConfigLoadResult(TemplateSettings(), "读取模板配置失败，已使用安全默认值")
    }

    private fun loadConfigSyncUnsafe(rootUri: Uri?): TemplateConfigLoadResult {
        KardLeafLog.d(TEMPLATE_LOG_TAG, "loadConfig rootUri=${rootUri?.toString() ?: "null"}")
        val root = readableRoot(rootUri)
            ?: return TemplateConfigLoadResult(TemplateSettings(), "当前笔记库不可读取，请重新授予仓库权限")
        val systemFolder = findChild(root, TEMPLATE_SYSTEM_FOLDER)
            ?: return TemplateConfigLoadResult(
                TemplateSettings(),
                "未找到 .KardLeaf/templates.json，已使用默认值；保存模板设置后会创建配置",
            )
        if (!systemFolder.isDirectory || !systemFolder.canRead()) {
            return TemplateConfigLoadResult(TemplateSettings(), ".KardLeaf 目录不可读取，已使用安全默认值")
        }
        val configFile = findChild(systemFolder, TEMPLATE_CONFIG_FILE)
            ?: return TemplateConfigLoadResult(
                TemplateSettings(),
                "未找到 .KardLeaf/templates.json，已使用默认值；保存模板设置后会创建配置",
            )
        if (!configFile.isFile || !configFile.canRead()) {
            return TemplateConfigLoadResult(TemplateSettings(), "无法读取 .KardLeaf/templates.json，已使用安全默认值")
        }
        val decoded = TemplateConfigCodec.decode(readUtf8(configFile, MAX_TEMPLATE_CONFIG_BYTES))
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "loadConfig decoded file=${documentSummary(configFile)} folder=${decoded.settings.folder.logValue()} " +
                "dateFormat=${decoded.settings.dateFormat.logValue()} timeFormat=${decoded.settings.timeFormat.logValue()} " +
                "message=${decoded.message ?: "none"}",
        )
        return TemplateConfigLoadResult(decoded.settings, decoded.message)
    }

    private fun readableRoot(rootUri: Uri?): DocumentFile? {
        val startedAt = SystemClock.elapsedRealtime()
        if (rootUri == null) {
            KardLeafLog.d(TEMPLATE_LOG_TAG, "readableRoot uri=null result=null")
            return null
        }
        val rawResult = runCatching { DocumentFile.fromTreeUri(context, rootUri) }
        val raw = rawResult.getOrNull()
        val readable = runCatching { raw?.takeIf { it.isDirectory && it.canRead() } }.getOrNull()
        rawResult.exceptionOrNull()?.let { error ->
            KardLeafLog.e(TEMPLATE_LOG_TAG, "readableRoot fromTreeUri failed uri=$rootUri", error)
        }
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "readableRoot uri=$rootUri raw=${documentSummary(raw)} accepted=${documentSummary(readable)} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
        )
        return readable
    }

    private fun resolveDirectory(root: DocumentFile, path: String): DocumentFile? {
        if (FolderLock.contains(path)) return null
        val startedAt = SystemClock.elapsedRealtime()
        val result = runCatching {
            if (path.isBlank()) return@runCatching root
            var current = root
            path.split('/').forEachIndexed { index, segment ->
                if (segment == TEMPLATE_SYSTEM_FOLDER) error("system directory")
                val parent = current
                val childrenResult = runCatching { parent.listFiles().toList() }
                if (childrenResult.isFailure) {
                    KardLeafLog.e(
                        TEMPLATE_LOG_TAG,
                        "resolveDirectory listFiles failed path=${path.logValue()} index=$index segment=${segment.logValue()} " +
                            "parent=${documentSummary(parent)}",
                        childrenResult.exceptionOrNull() ?: IllegalStateException("unknown listFiles error"),
                    )
                    return@runCatching null
                }
                val children = childrenResult.getOrThrow()
                val listedMatch = children.firstOrNull { it.name?.trim() == segment }
                val fallback = if (listedMatch == null) {
                    runCatching { parent.findFile(segment) }.getOrNull()
                } else {
                    null
                }
                val candidate = listedMatch ?: fallback
                val next = runCatching { candidate?.takeIf { it.isDirectory } }.getOrNull()
                val childNames = if (candidate == null) {
                    children.take(MAX_LOG_CHILD_NAMES).joinToString(",") { it.name?.trim().orEmpty().ifBlank { "<unnamed>" } }
                } else {
                    ""
                }
                KardLeafLog.d(
                    TEMPLATE_LOG_TAG,
                    "resolveDirectory step path=${path.logValue()} index=$index segment=${segment.logValue()} " +
                        "parent=${documentSummary(parent)} listedCount=${children.size} " +
                        "listedMatch=${documentSummary(listedMatch)} fallback=${documentSummary(fallback)} " +
                        "next=${documentSummary(next)} childNames=${childNames.logValue()}",
                )
                current = next ?: return@runCatching null
            }
            current
        }.getOrElse { error ->
            KardLeafLog.e(TEMPLATE_LOG_TAG, "resolveDirectory failed path=${path.logValue()}", error)
            null
        }
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "resolveDirectory done path=${path.logValue()} result=${documentSummary(result)} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}",
        )
        return result
    }

    private fun findChild(parent: DocumentFile, name: String): DocumentFile? {
        val direct = runCatching { parent.findFile(name) }.getOrNull()
        if (direct != null) {
            KardLeafLog.d(
                TEMPLATE_LOG_TAG,
                "findChild name=${name.logValue()} source=findFile parent=${documentSummary(parent)} " +
                    "child=${documentSummary(direct)}",
            )
            return direct
        }
        val listed = runCatching { parent.listFiles().firstOrNull { it.name == name } }.getOrNull()
        KardLeafLog.d(
            TEMPLATE_LOG_TAG,
            "findChild name=${name.logValue()} source=listFiles parent=${documentSummary(parent)} " +
                "child=${documentSummary(listed)}",
        )
        return listed
    }

    private fun documentSummary(document: DocumentFile?): String {
        if (document == null) return "null"
        val name = runCatching { document.name }.getOrNull()?.logValue().orEmpty().ifBlank { "<unnamed>" }
        val uri = runCatching { document.uri.toString() }.getOrDefault("<unknown>")
        val isDirectory = runCatching { document.isDirectory }.getOrDefault(false)
        val isFile = runCatching { document.isFile }.getOrDefault(false)
        val canRead = runCatching { document.canRead() }.getOrDefault(false)
        val canWrite = runCatching { document.canWrite() }.getOrDefault(false)
        val length = runCatching { document.length() }.getOrDefault(-1L)
        return "name=$name uri=$uri directory=$isDirectory file=$isFile canRead=$canRead canWrite=$canWrite length=$length"
    }

    private fun scanDirectory(
        directory: DocumentFile,
        parentPath: String,
        files: MutableList<TemplateFile>,
        errors: MutableList<String>,
    ) {
        val children = runCatching { directory.listFiles() }.getOrElse { error ->
            errors += "无法读取模板目录 ${parentPath.ifBlank { "仓库根目录" }}：${error.message ?: "权限错误"}"
            return
        }
        children.forEach { child ->
            val name = child.name?.trim().orEmpty()
            if (name.isBlank() || name == TEMPLATE_SYSTEM_FOLDER || FolderLock.isMarker(name)) return@forEach
            val relativePath = if (parentPath.isBlank()) name else "$parentPath/$name"
            when {
                child.isDirectory && child.canRead() -> scanDirectory(child, relativePath, files, errors)
                child.isDirectory -> errors += "模板目录无法读取，已跳过：$relativePath"
                child.isFile && name.endsWith(".md", ignoreCase = true) -> {
                    if (!child.canRead()) {
                        errors += "模板无法读取，已跳过：$relativePath"
                    } else if (child.length() > MAX_TEMPLATE_BYTES) {
                        errors += "模板过大，已跳过：$relativePath"
                    } else {
                        files += TemplateFile(relativePath, child.uri)
                    }
                }
            }
        }
    }

    private fun readUtf8(file: DocumentFile, maxBytes: Long): String {
        if (file.length() > maxBytes) error("文件过大，超过 ${maxBytes / 1024}KB：${file.name.orEmpty()}")
        val input = context.contentResolver.openInputStream(file.uri) ?: error("无法打开文件：${file.name.orEmpty()}")
        return input.use { stream -> readUtf8(stream, maxBytes) }
    }

    private fun readUtf8(input: InputStream, maxBytes: Long): String {
        val buffer = ByteArray(8 * 1024)
        val output = ByteArrayOutputStream()
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) error("文件过大，超过 ${maxBytes / 1024}KB")
            output.write(buffer, 0, count)
        }
        return output.toString(StandardCharsets.UTF_8.name())
    }
}
