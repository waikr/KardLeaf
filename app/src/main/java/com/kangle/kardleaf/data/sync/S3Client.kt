package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.prefs.S3Credentials
import com.kangle.kardleaf.data.repository.prefs.S3Settings
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory

internal class S3HttpException(
    val status: Int,
    val code: String? = null,
    val path: String? = null,
) : IOException("S3 HTTP $status")

internal class S3Client(
    private val settings: S3Settings,
    private val credentials: S3Credentials,
    private val http: OkHttpClient = syncHttp,
    private val network: SyncNetwork = SyncNetwork(),
    private val support: PutSupport = PutSupport(),
) : SyncFiles {
    private val endpoint = settings.endpoint.toHttpUrl()
    private fun url(path: String? = null, query: Map<String, String> = emptyMap()): HttpUrl {
        val builder = endpoint.newBuilder()
        if (settings.forcePathStyle) builder.addPathSegment(settings.bucket)
        else builder.host("${settings.bucket}.${endpoint.host}")
        if (path != null) builder.addEncodedPathSegments(S3Signing.encode(SyncPaths.key(settings.prefix, path), keepSlash = true))
        query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    private suspend fun request(
        method: String, url: HttpUrl, file: File? = null, headers: Map<String, String> = emptyMap(),
        path: String? = null, bytes: ByteArray? = null, xml: Boolean = false, part: FilePart? = null,
    ): Response {
        // Sign and send the very same bytes for small snapshots. Large files remain streamed.
        val payload = bytes ?: file?.takeIf { it.length() <= 64 * 1024 }?.readBytes()
        val payloadHash = if (part != null) part.hash() else if (file == null || payload != null)
            MessageDigest.getInstance("SHA-256").digest(payload ?: byteArrayOf()).s3Hex()
        else file.inputStream().use { stream ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().s3Hex()
        }
        // Alibaba OSS switches to its Amazon S3-compatible API only when this marker is present.
        // It is deliberately outside SignedHeaders, matching OSS's documented S3 requests.
        val signed = S3Signing.headers(method, url, settings.region, credentials, payloadHash, headers)
        val type = (if (xml) "application/xml" else "application/octet-stream").toMediaType()
        val body = part ?: payload?.toRequestBody(type) ?: file?.asRequestBody(type) ?:
            if (method == "PUT" || method == "POST") byteArrayOf().toRequestBody() else null
        val builder = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .header("x-oss-s3-compat", "true")
            .method(method, body)
        signed.forEach { (key, value) -> builder.header(key, value) }
        val response = network.send(http, builder.build())
        if (!response.isSuccessful) {
            val code = response.code
            val errorCode = response.use { it.body?.byteStream()?.use { stream ->
                stream.readBytesBounded(64 * 1024).toString(Charsets.UTF_8)
                    .let { Regex("<Code>\\s*([A-Za-z0-9._-]{1,80})\\s*</Code>", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
            } }
            throw S3HttpException(code, errorCode, path)
        }
        return response
    }

    private val implicit = mutableSetOf<String>()
    private val oss = endpoint.host.endsWith("aliyuncs.com")
    private fun conditions(expected: SyncStat?): Map<String, String> = when {
        oss -> emptyMap()
        expected == null -> mapOf("If-None-Match" to "*")
        expected.etag.isNotBlank() -> mapOf("If-Match" to expected.etag)
        else -> emptyMap()
    }

    suspend fun vaultNames(): List<String> {
        val names = linkedSetOf<String>()
        pages(discover = true) { page ->
            names.addAll(page.prefixes)
            // Some compatible services ignore delimiter and list the objects instead.
            page.files.keys.filter { '/' in it }.mapTo(names) { it.substringBefore('/') }
        }
        return names.toList()
    }

    private suspend fun pages(discover: Boolean, accept: (S3ListPage) -> Unit) {
        var token: String? = null
        val seenTokens = hashSetOf<String>()
        do {
            val query = linkedMapOf("list-type" to "2", "max-keys" to "1000", "encoding-type" to "url", "prefix" to SyncPaths.prefix(settings.prefix))
            if (discover) query["delimiter"] = "/"
            token?.let { query["continuation-token"] = it }
            val page = request("GET", url(query = query)).use { response ->
                require(response.code == 200) { "S3 列表响应不完整" }
                val body = response.body ?: error("S3 列表响应为空")
                require(body.contentLength() <= 8 * 1024 * 1024) { "S3 列表响应过大" }
                val bytes = body.byteStream().use { it.readBytesBounded(8 * 1024 * 1024) }
                parseS3Page(bytes, SyncPaths.prefix(settings.prefix))
            }
            accept(page)
            token = page.nextToken
            if (token != null) require(seenTokens.add(token!!)) { "S3 分页游标重复" }
        } while (token != null)
    }

    override suspend fun list(): Inventory {
        implicit.clear()
        val files = linkedMapOf<String, SyncStat>()
        pages(discover = false) { page ->
            require(page.prefixes.isEmpty()) { "S3 列表响应不完整" }
            page.files.forEach { (path, state) ->
                require(!files.containsKey(path)) { "S3 分页包含重复对象，请重试" }
                if (SyncPaths.included(path, settings.syncUnderscore)) files[path] = state
            }
        }
        files.keys.toList().forEach { path ->
            var parent = path.removeSuffix("/").substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                require(!files.containsKey(parent)) { "远端文件与目录同名" }
                if ("$parent/" !in files) {
                    implicit.add(parent)
                    files["$parent/"] = SyncStat(directory = true)
                }
                parent = parent.substringBeforeLast('/', "")
            }
        }
        val result = linkedMapOf<String, SyncStat>()
        for ((path, stat) in files) {
            val key = path.removeSuffix("/")
            check(result.put(key, if (stat.directory) SyncStat(directory = true) else stat) == null) { "远端文件与目录同名" }
        }
        return Inventory(result)
    }

    override suspend fun stat(key: String, directory: Boolean): SyncStat? {
        if (directory && key in implicit) return SyncStat(directory = true)
        return head(if (directory) "$key/" else key)
    }

    private suspend fun head(path: String): SyncStat? = try {
        request("HEAD", url(path), path = path).use { response -> state(response, path.endsWith('/')) }
    } catch (error: S3HttpException) {
        if (error.status == 404) null else throw error
    }

    override suspend fun read(key: String, target: File, expected: SyncStat) {
        val path = key
        val conditions = if (expected.etag.isEmpty()) emptyMap() else mapOf("If-Match" to expected.etag)
        request("GET", url(path), headers = conditions, path = path).use { response ->
            val actual = state(response, false)
            require(actual.sameVersion(expected)) { "远端文件已变化，请重新预览" }
            var length = 0L
            (response.body ?: error("S3 下载响应为空")).byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        length += count
                    }
                }
            }
            require(length == expected.size) { "S3 下载长度不完整" }
        }
    }

    override suspend fun prepareWrite(key: String, expected: SyncStat?, size: Long) {
        if (size >= PART_SIZE) return // Multipart verifies immediately before completion.
        if (oss || !support.permits(expected, { name, header, value ->
            request("PUT", url(name), headers = mapOf(header to value)).close()
        }, { name -> request("DELETE", url(name)).close() })) verify(key, expected)
    }

    override suspend fun write(key: String, source: File, modified: Long, expected: SyncStat?): SyncStat {
        val headers = mapOf("x-amz-meta-mtime" to "${modified / 1000.0}", "x-amz-meta-ctime" to "${modified / 1000.0}")
        // OSS rejects conditional PUT. SyncEngine verifies the current HEAD immediately before publication.
        val tag = if (source.length() >= PART_SIZE) multipart(key, source, headers, expected)
        else request("PUT", url(key), source, headers + conditions(expected), key).use { response ->
            val version = response.header("ETag")
            if (response.code in setOf(200, 201, 204) && version?.strongTag() == true) {
                return SyncStat(source.length(), modified, etag = version)
            }
            version
        }
        val saved = head(key) ?: error("上传后对象不存在")
        require(saved.size == source.length() && (tag == null || saved.uid == saved.copy(etag = tag).uid)) { "上传校验失败" }
        return saved
    }

    // Sync Engine packages/s3/src/s3/multipart.ts. The staged file permits bounded, cancellable reads.
    private suspend fun multipart(key: String, source: File, meta: Map<String, String>, expected: SyncStat?): String? {
        val id = request("POST", url(key, mapOf("uploads" to "")), headers = meta).use {
            val root = parseSyncXml(checkNotNull(it.body).byteStream().readBytesBounded(256 * 1024))
            require(root.localName == "InitiateMultipartUploadResult") { "S3 分片初始化失败" }
            root.getElementsByTagNameNS("*", "UploadId").item(0)?.textContent?.takeIf(String::isNotEmpty)
                ?: error("S3 缺少分片上传标识")
        }
        val session = url(key, mapOf("uploadId" to id))
        try {
            val tags = source.uploadParts(network.concurrency) { number, part ->
                val dest = url(key, mapOf("partNumber" to number.toString(), "uploadId" to id))
                request("PUT", dest, part = part).use { it.header("ETag") ?: error("S3 分片缺少 ETag") }
            }
            val xml = buildString {
                append("<CompleteMultipartUpload>")
                tags.forEachIndexed { i, tag ->
                    val escaped = tag.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    append("<Part><PartNumber>${i + 1}</PartNumber><ETag>$escaped</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }
            verify(key, expected)
            return request("POST", session, headers = conditions(expected), bytes = xml.toByteArray(), xml = true).use {
                val root = parseSyncXml(checkNotNull(it.body).byteStream().readBytesBounded(256 * 1024))
                require(root.localName == "CompleteMultipartUploadResult") { "S3 分片合并失败" }
                root.getElementsByTagNameNS("*", "ETag").item(0)?.textContent
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) { runCatching { request("DELETE", session).close() } }
            throw failure
        }
    }

    override suspend fun mkdir(key: String) {
        request("PUT", url("$key/"), headers = conditions(null)).close()
        implicit.remove(key)
    }

    override suspend fun delete(key: String, expected: SyncStat) {
        if (expected.directory && implicit.remove(key)) return
        val path = if (expected.directory) "$key/" else key
        request("DELETE", url(path), headers = conditions(expected), path = path).close()
        require(head(path) == null) { "远端删除后对象再次变化" }
    }

    override suspend fun move(old: String, key: String, expected: SyncStat): SyncStat {
        val src = S3Signing.encode(SyncPaths.key(settings.prefix, old), keepSlash = true)
        val headers = mutableMapOf("x-amz-copy-source" to "/${settings.bucket}/$src")
        if (expected.etag.isNotEmpty()) headers["x-amz-copy-source-if-match"] = expected.etag
        val tag = request("PUT", url(key), headers = headers).use { response ->
            val root = parseSyncXml(checkNotNull(response.body).byteStream().readBytesBounded(256 * 1024))
            require(root.localName == "CopyObjectResult") { "S3 复制失败，已保留原文件" }
            root.getElementsByTagNameNS("*", "ETag").item(0)?.textContent ?: error("S3 复制结果不完整")
        }
        val saved = head(key) ?: error("S3 复制目标不存在")
        require(saved.size == expected.size && saved.uid == saved.copy(etag = tag).uid) { "S3 复制校验失败" }
        verify(old, expected)
        delete(old, expected)
        return saved
    }

    private fun state(response: Response, directory: Boolean): SyncStat = SyncStat(
        size = response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 } ?: error("S3 缺少文件大小"),
        modifiedMs = parseS3Date(response.header("Last-Modified").orEmpty()),
        etag = response.header("ETag").orEmpty(),
        directory = directory,
    )
}

internal object S3Signing {
    fun encode(value: String, keepSlash: Boolean = false): String = buildString {
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val c = byte.toInt() and 255
            if (c in 65..90 || c in 97..122 || c in 48..57 || c in listOf(45, 46, 95, 126) || (keepSlash && c == 47)) append(c.toChar())
            else append("%%%02X".format(c))
        }
    }

    fun headers(method: String, url: HttpUrl, region: String, credentials: S3Credentials, payload: String,
        extra: Map<String, String> = emptyMap(), now: Date = Date()): Map<String, String> {
        val timestamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
        val date = timestamp.take(8)
        val headers = sortedMapOf("host" to (url.host + if (url.port != if (url.isHttps) 443 else 80) ":${url.port}" else ""),
            "x-amz-content-sha256" to payload, "x-amz-date" to timestamp)
        extra.forEach { (key, value) -> headers[key.lowercase(Locale.ROOT)] = value.trim().replace(Regex("\\s+"), " ") }
        val query = (0 until url.querySize).map { encode(url.queryParameterName(it)) to encode(url.queryParameterValue(it).orEmpty()) }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second }).joinToString("&") { "${it.first}=${it.second}" }
        val names = headers.keys.joinToString(";")
        val canonical = listOf(method, url.encodedPath, query, headers.entries.joinToString("") { "${it.key}:${it.value}\n" }, names, payload).joinToString("\n")
        val scope = "$date/$region/s3/aws4_request"
        fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray(Charsets.UTF_8))
        val signingKey = hmac(hmac(hmac(hmac(("AWS4" + credentials.secretKey).toByteArray(Charsets.UTF_8), date), region), "s3"), "aws4_request")
        val signature = hmac(signingKey, "AWS4-HMAC-SHA256\n$timestamp\n$scope\n${s3Hash(canonical)}").s3Hex()
        headers["Authorization"] = "AWS4-HMAC-SHA256 Credential=${credentials.accessKey}/$scope,SignedHeaders=$names,Signature=$signature"
        return headers
    }
}

internal data class S3ListPage(val files: Map<String, SyncStat>, val nextToken: String?, val prefixes: List<String> = emptyList())

internal fun parseSyncXml(bytes: ByteArray): Element {
    val xml = bytes.toString(Charsets.UTF_8)
    require(xml.toByteArray(Charsets.UTF_8).contentEquals(bytes) && !xml.contains('\u0000') &&
        !Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) { "XML 不允许 DTD 或实体声明" }
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        // Android providers do not all implement these features. Reject declarations above on every platform.
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }
    return factory.newDocumentBuilder().parse(bytes.inputStream()).documentElement
}

internal fun parseS3Page(bytes: ByteArray, prefix: String): S3ListPage {
    val root = parseSyncXml(bytes)
    require(root.localName == "ListBucketResult" || root.nodeName == "ListBucketResult") { "S3 列表格式无效" }
    fun Element.value(name: String) = getElementsByTagNameNS("*", name).item(0)?.textContent.orEmpty()
    val encoded = root.value("EncodingType") == "url"
    val files = linkedMapOf<String, SyncStat>()
    val nodes = root.getElementsByTagNameNS("*", "Contents")
    for (index in 0 until nodes.length) {
        val node = nodes.item(index) as Element
        // OSS returns form-style '+' for spaces in URL-encoded list keys; URLDecoder
        // also decodes %2B back to a literal plus, so both cases round-trip correctly.
        val key = node.value("Key").let { if (encoded) URLDecoder.decode(it, "UTF-8") else it }
        require(key.isNotEmpty() && key.startsWith(prefix)) { "S3 返回了 Prefix 之外的对象" }
        val path = key.removePrefix(prefix)
        if (path.isEmpty()) continue
        SyncPaths.validate(path)
        val size = node.value("Size").toLongOrNull()?.takeIf { it >= 0 } ?: error("S3 列表缺少大小")
        require(!path.endsWith('/') || size == 0L) { "目录标记必须为零字节" }
        val etag = node.value("ETag")
        require(files.put(path, SyncStat(size, parseS3Date(node.value("LastModified")), etag = etag, directory = path.endsWith('/'))) == null) { "S3 列表对象重复" }
    }
    val groups = root.getElementsByTagNameNS("*", "CommonPrefixes")
    val prefixes = List(groups.length) { index ->
        val raw = (groups.item(index) as Element).value("Prefix")
        val path = if (encoded) URLDecoder.decode(raw, "UTF-8") else raw
        require(path.startsWith(prefix) && path.endsWith('/')) { "S3 目录越界" }
        SyncPaths.vaultName(path.removePrefix(prefix).removeSuffix("/"))
    }
    val truncated = root.value("IsTruncated")
    require(truncated == "true" || truncated == "false") { "S3 列表缺少分页完成标记" }
    return S3ListPage(files, if (truncated == "true") root.value("NextContinuationToken").takeIf { it.isNotEmpty() } ?: error("S3 分页未完成但无游标") else null, prefixes)
}

private val dates = object : ThreadLocal<Map<String, SimpleDateFormat>>() {
    override fun initialValue() = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "EEE, dd MMM yyyy HH:mm:ss zzz").associateWith { pattern ->
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
    }
}

internal fun parseS3Date(value: String): Long {
    val pattern = when {
        ',' in value -> "EEE, dd MMM yyyy HH:mm:ss zzz"
        '.' in value -> "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
        else -> "yyyy-MM-dd'T'HH:mm:ss'Z'"
    }
    return runCatching { dates.get()!!.getValue(pattern).parse(value)?.time }.getOrNull() ?: error("S3 修改时间无效")
}

internal fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= limit) { "响应超出大小限制" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
