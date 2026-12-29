package com.kangle.kardleaf.data.sync

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.File
import java.io.IOException

internal class DavException(val status: Int) : IOException("WebDAV HTTP $status")

internal class WebDavFiles(
    server: String, private val username: String, private val password: String, folder: String,
    private val http: OkHttpClient = syncHttp,
    private val createRoot: Boolean = true,
    private val nextcloud: Boolean = false,
    private val network: SyncNetwork = SyncNetwork(),
    private val support: PutSupport = PutSupport(),
    private val descend: (String) -> Boolean = { true },
) : SyncFiles {
    private val base = server.trim().toHttpUrlOrNull() ?: error("WebDAV 地址无效")
    private val auth = Credentials.basic(username, password, Charsets.UTF_8)
    private val segments = SyncPaths.prefix(folder.trim().trim('/')).split('/').filter { it.isNotEmpty() }
    private val root = base.newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()

    init {
        require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null) {
            "WebDAV 地址不能包含账号、密码或查询参数"
        }
        require(username.isNotBlank() && password.isNotBlank()) { "请填写 WebDAV 账号和密码" }
    }

    private fun url(key: String, directory: Boolean = false): HttpUrl = root.newBuilder().apply {
        if (key.isNotEmpty()) SyncPaths.validate(key).split('/').forEach { addPathSegment(it) }
        if (directory) addPathSegment("")
    }.build()

    @Volatile private var digest: DavDigest? = null

    private suspend fun send(builder: Request.Builder, retry: Boolean = true): Response {
        val original = builder.build()
        val header = digest?.authorization(original) ?: auth
        val req = builder.header("Authorization", header).header("Accept-Encoding", "identity").build()
        val response = network.send(http, req)
        if (response.code == 401 && retry) {
            val challenge = response.challenges().firstOrNull { it.scheme.equals("Digest", true) }
            val next = challenge?.authParams?.let { DavDigest.parse(it, username, password) }
            if (next != null) {
                response.close()
                digest = next
                return send(builder, false)
            }
        }
        if (!response.isSuccessful || (response.code == 207 && req.method != "PROPFIND")) {
            response.close()
            throw DavException(response.code)
        }
        return response
    }

    private suspend fun find(target: HttpUrl, children: Boolean): Map<String, SyncStat> {
        var page = target
        val seen = hashSetOf<HttpUrl>()
        val entries = linkedMapOf<String, SyncStat>()
        while (true) {
            require(seen.add(page) && seen.size <= 100) { "WebDAV 分页未完成" }
            val (files, next) = try {
                findPage(page, children)
            } catch (error: DavException) {
                if (seen.size > 1 && error.status == 404) throw IOException("WebDAV 分页读取失败")
                throw error
            }
            require(files.isNotEmpty()) { "WebDAV 目录读取不完整" }
            for ((name, stat) in files) {
                val prior = entries.put(name, stat)
                require(prior == null || name.isEmpty() && stat == prior) { "WebDAV 分页包含重复文件" }
            }
            if (next == null) break
            val link = page.resolve(next) ?: error("WebDAV 分页地址无效")
            // Never forward Basic or Digest to a Link target outside this collection.
            require(children && link.newBuilder().query(null).build() == target) { "WebDAV 分页地址越界" }
            page = link
        }
        require(entries.containsKey("") && (!children || entries.getValue("").directory)) { "WebDAV 目录读取不完整" }
        return entries
    }

    private suspend fun findPage(target: HttpUrl, children: Boolean): Pair<Stats, String?> {
        val request = Request.Builder().url(target).header("Depth", if (children) "1" else "0")
            .method("PROPFIND", properties.toRequestBody("application/xml; charset=utf-8".toMediaType()))
        return send(request).use { response ->
            check(response.code == 207) { "WebDAV 未返回目录列表" }
            val xml = parseSyncXml(checkNotNull(response.body).byteStream().readBytesBounded(16 * 1024 * 1024))
            require(xml.localName == "multistatus") { "WebDAV 列表格式无效" }
            val entries = linkedMapOf<String, SyncStat>()
            val prefix = target.pathSegments.dropLastWhile { it.isEmpty() }
            for (item in xml.elements("response")) {
                val href = item.value("href")
                require(href.isNotEmpty() && !unsafeHref.containsMatchIn(href)) { "WebDAV 路径无效" }
                val path = target.resolve(href)?.pathSegments?.dropLastWhile { it.isEmpty() } ?: error("WebDAV 路径无效")
                require(path.take(prefix.size) == prefix && path.size <= prefix.size + if (children) 1 else 0) {
                    "WebDAV 返回了目录外的文件"
                }
                val name = path.drop(prefix.size).firstOrNull().orEmpty()
                if (name.isNotEmpty()) {
                    require('/' !in name)
                    SyncPaths.validate(name)
                }
                val props = item.elements("propstat").filter { success.containsMatchIn(it.value("status")) }
                    .flatMap { it.elements("prop") }
                val types = props.flatMap { it.elements("resourcetype") }
                require(types.isNotEmpty()) {
                    "WebDAV 未完整返回文件属性"
                }
                fun field(key: String) = props.firstNotNullOfOrNull { it.value(key).takeIf(String::isNotEmpty) }.orEmpty()
                val dir = types.any { it.elements("collection").isNotEmpty() }
                val stat = if (dir) SyncStat(directory = true) else {
                    val size = field("getcontentlength").toLongOrNull()?.takeIf { it >= 0 } ?: error("WebDAV 缺少文件大小")
                    val tag = field("getetag")
                    val time = field("getlastmodified").takeIf { it.isNotEmpty() }?.let(::parseS3Date) ?: 0L
                    require(tag.isNotBlank() || time > 0) { "WebDAV 缺少版本信息" }
                    SyncStat(size, time, etag = tag)
                }
                require(entries.put(name, stat) == null) { "WebDAV 返回重复文件" }
            }
            val links = response.headers("Link").joinToString(",")
            val next = nextLink.find(links)?.groupValues?.get(1)
            require(next != null || !nextRelation.containsMatchIn(links)) { "WebDAV 分页地址无效" }
            entries to next
        }
    }

    suspend fun vaultNames(): List<String> {
        val entries = try {
            find(url("", true), true)
        } catch (e: DavException) {
            if (e.status != 404 || segments.isEmpty() || stat("", true) != null) throw e
            require(find(base, false).getValue("").directory) { "WebDAV 服务地址不是目录" }
            return emptyList()
        }
        return entries.filter { (name, stat) -> name.isNotEmpty() && stat.directory }.keys.toList()
    }

    override suspend fun list(): Inventory {
        val entries = try {
            find(url("", true), true)
        } catch (e: DavException) {
            if (e.status != 404 || !createRoot) throw e
            // Only a confirmed missing root invalidates the record store. A failed subtree never does.
            if (stat("", true) != null) throw e
            val parent = base.newBuilder()
            for (part in segments) {
                parent.addPathSegment(part)
                val dir = parent.build().newBuilder().addPathSegment("").build()
                try {
                    send(Request.Builder().url(dir).method("MKCOL", null)).close()
                } catch (exists: DavException) {
                    if (exists.status != 405 || find(dir, false)[""]?.directory != true) throw exists
                }
            }
            val fresh = find(url("", true), true)
            require(fresh.size == 1) { "远端目录已变化，请重试" }
            return Inventory(emptyMap(), recreatedRoot = true)
        }
        val result = linkedMapOf<String, SyncStat>()
        val pending = ArrayDeque<String>()
        fun collect(prefix: String, files: Map<String, SyncStat>) {
            for ((name, file) in files) {
                if (name.isEmpty()) continue
                val key = prefix + name
                if (!SyncPaths.included(key, true)) continue
                result[key] = file
                if (file.directory && descend(key)) pending.addLast(key)
            }
        }
        collect("", entries)
        coroutineScope {
            // A single owner updates the queue and result map. Each completed listing frees a slot.
            val completed = kotlinx.coroutines.channels.Channel<Pair<String, Map<String, SyncStat>>>(network.concurrency)
            var active = 0
            while (active > 0 || pending.isNotEmpty()) {
                while (active < network.concurrency && pending.isNotEmpty()) {
                    val key = pending.removeFirst()
                    active++
                    launch { completed.send(key to find(url(key, true), true)) }
                }
                val (key, files) = completed.receive()
                active--
                collect("$key/", files)
            }
        }
        return Inventory(result)
    }

    override suspend fun stat(key: String, directory: Boolean): SyncStat? = try {
        find(url(key, directory), false).getValue("")
    } catch (e: DavException) {
        if (e.status == 404) null else throw e
    }

    private fun Request.Builder.condition(expected: SyncStat?) = apply {
        if (expected == null) header("If-None-Match", "*")
        else if (expected.etag.isNotBlank() && !expected.etag.startsWith("W/")) header("If-Match", expected.etag)
    }

    override suspend fun read(key: String, target: File, expected: SyncStat) {
        val strong = expected.etag.strongTag()
        if (!strong) verify(key, expected)
        send(Request.Builder().url(url(key)).condition(expected)).use { response ->
            require(response.code == 200) { "WebDAV 下载不完整" }
            val tag = response.header("ETag")
            if (strong && tag == null) verify(key, expected)
            if (tag != null && expected.etag.isNotEmpty()) require(expected.copy(etag = tag).uid == expected.uid)
            checkNotNull(response.body).byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
        require(target.length() == expected.size) { "WebDAV 下载长度不完整" }
    }

    override suspend fun prepareWrite(key: String, expected: SyncStat?, size: Long) {
        if (nextcloud && size >= PART_SIZE) return // Rechecked immediately before MOVE.
        if (!support.permits(expected, { name, header, value ->
            send(Request.Builder().url(url(name)).header(header, value).put(byteArrayOf().toRequestBody())).close()
        }, { name -> send(Request.Builder().url(url(name)).delete()).close() })) verify(key, expected)
    }

    override suspend fun write(key: String, source: File, modified: Long, expected: SyncStat?): SyncStat {
        val file = source.asRequestBody("application/octet-stream".toMediaType())
        val tag = if (nextcloud && source.length() >= PART_SIZE) chunkedWrite(key, source, expected)
        else send(Request.Builder().url(url(key)).condition(expected).put(file)).use { response ->
            val version = response.header("ETag")
            if (response.code in setOf(200, 201, 204) && version?.strongTag() == true) {
                return SyncStat(source.length(), modified, etag = version)
            }
            version
        }
        val result = stat(key) ?: error("WebDAV 上传后文件不存在")
        require(!result.directory && result.size == source.length() &&
            (tag == null || result.etag.isBlank() || result.uid == result.copy(etag = tag).uid)) { "WebDAV 上传校验失败" }
        return result
    }

    private suspend fun chunkedWrite(key: String, source: File, expected: SyncStat?): String? {
        val files = base.pathSegments.indexOfLast { it == "files" }
        val endpoint = base.newBuilder()
        if (files >= 0) endpoint.encodedPath("/" + base.encodedPathSegments.take(files).joinToString("/"))
        val folder = endpoint.addPathSegment("uploads").addPathSegment(username)
            .addPathSegment(java.util.UUID.randomUUID().toString()).build()
        val destination = url(key).toString()
        fun request(name: String) = Request.Builder().url(folder.newBuilder().addPathSegment(name).build())
            .header("Destination", destination)
        send(request("").method("MKCOL", null)).close()
        try {
            source.uploadParts(network.concurrency) { number, body ->
                send(request(number.toString()).header("OC-Total-Length", source.length().toString()).put(body)).close()
            }
            verify(key, expected)
            return send(request(".file").header("Overwrite", if (expected == null) "F" else "T").method("MOVE", null))
                .use { it.header("ETag") ?: it.header("OC-ETag") }
        } catch (failure: Exception) {
            withContext(NonCancellable) { runCatching { send(request("").delete()).close() } }
            throw failure
        }
    }

    override suspend fun mkdir(key: String) {
        send(Request.Builder().url(url(key, true)).method("MKCOL", null)).close()
    }

    override suspend fun delete(key: String, expected: SyncStat) {
        val target = url(key, expected.directory)
        if (expected.directory) require(find(target, true).size == 1) { "远端目录非空，已保留" }
        send(Request.Builder().url(target).condition(expected).delete()).close()
        check(stat(key, expected.directory) == null) { "远端删除未完成" }
    }

    override suspend fun move(old: String, key: String, expected: SyncStat): SyncStat {
        send(Request.Builder().url(url(old)).condition(expected).header("Destination", url(key).toString())
            .header("Overwrite", "F").method("MOVE", null)).close()
        return stat(key)?.takeIf { !it.directory && it.size == expected.size } ?: error("WebDAV 移动校验失败")
    }

    private companion object {
        val nextRelation = Regex("""(?i)\brel\s*=\s*"?next\b""")
        val nextLink = Regex("""(?i)<([^>]+)>\s*;[^,<>]*\brel\s*=\s*"?next\b""")
        val unsafeHref = Regex("""(?i)(%2f|%5c|\\|(?:^|/)(?:\.|%2e){1,2}(?:/|$))""")
        val success = Regex("""\s2\d\d(?:\s|$)""")
        const val properties = """<?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/>
            <d:getlastmodified/><d:getetag/></d:prop></d:propfind>"""
        fun Element.elements(name: String): List<Element> {
            val found = mutableListOf<Element>()
            var child = firstChild
            while (child != null) {
                if (child is Element && child.localName == name) found.add(child)
                child = child.nextSibling
            }
            return found
        }
        fun Element.value(name: String): String {
            var child = firstChild
            while (child != null) {
                if (child is Element && child.localName == name) return child.textContent?.trim().orEmpty()
                child = child.nextSibling
            }
            return ""
        }
    }
}
