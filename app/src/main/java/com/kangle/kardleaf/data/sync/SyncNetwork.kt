package com.kangle.kardleaf.data.sync

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

internal fun monotonicMs() = System.nanoTime() / 1_000_000

internal val syncHttp = OkHttpClient.Builder()
    .dispatcher(Dispatcher().apply { maxRequestsPerHost = 50 })
    .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    // OkHttp can otherwise replay a 503 with Retry-After: 0 internally, including a DELETE.
    .addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code == 503 && response.header("Retry-After") == "0")
            response.newBuilder().header("Retry-After", "1").build() else response
    }.build()

internal class SyncNetwork(
    val concurrency: Int = 8,
    private val intervalMs: Int = 0,
    private val detail: (String) -> Unit = {},
) {
    private var next = 0L
    private var attempts = 0
    private var retries = 0
    private var duration = 0L
    private val codes = sortedMapOf<Int, Int>()
    @Volatile var retryAt = 0L
        private set

    private suspend fun pace() {
        while (true) {
            val wait = synchronized(this) {
                val now = monotonicMs()
                if (retryAt - now > 10_000L) throw IOException("服务限流，稍后重试")
                if (now >= next) {
                    next = now + intervalMs
                    return
                }
                next - now
            }
            delay(wait)
        }
    }

    @Synchronized private fun track(method: String, code: Int, elapsed: Long, attempt: Int) {
        attempts++
        if (attempt > 0) retries++
        duration += elapsed
        codes[code] = (codes[code] ?: 0) + 1
        detail("$method · ${if (code == 0) "连接失败" else "HTTP $code"} · ${elapsed}ms · 重试 $attempt")
    }

    @Synchronized fun summary() = "网络 $attempts 次 · 重试 $retries 次 · 等待响应累计 ${duration}ms · " +
        codes.entries.joinToString { "${if (it.key == 0) "断开" else it.key}×${it.value}" }

    suspend fun send(http: OkHttpClient, request: Request): Response {
        val read = request.method in setOf("GET", "HEAD", "PROPFIND")
        var attempt = 0
        while (true) {
            pace()
            val start = monotonicMs()
            val response = try {
                suspendCancellableCoroutine<Response> { pending ->
                    val call = http.newCall(request)
                    pending.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            pending.resumeWithException(IOException("同步网络连接失败"))
                        }
                        override fun onResponse(call: Call, response: Response) {
                            pending.resume(response) { response.close() }
                        }
                    })
                }
            } catch (e: IOException) {
                track(request.method, 0, monotonicMs() - start, attempt)
                if (!read || attempt >= 2) throw e
                null
            }
            if (response != null) {
                track(request.method, response.code, monotonicMs() - start, attempt)
                if (response.code !in setOf(408, 429, 500, 502, 503, 504)) return response
            }
            val retryAfter = response?.header("Retry-After")?.let { value ->
                value.toLongOrNull()?.coerceIn(0, 86400)?.times(1000)
                    ?: runCatching { parseS3Date(value) - System.currentTimeMillis() }.getOrNull()
            } ?: 0L
            val wait = maxOf(400L shl attempt, retryAfter)
            if (response?.code == 429 || response?.code == 503) {
                synchronized(this) {
                    retryAt = maxOf(retryAt, monotonicMs() + wait)
                    next = maxOf(next, retryAt)
                }
            }
            if (response != null && (!read || attempt >= 2 || wait > 10_000L)) return response
            response?.close()
            attempt++
            delay(wait)
        }
    }
}

internal fun String.strongTag() = length > 2 && first() == '"' && last() == '"' &&
    substring(1, lastIndex).none { it == '"' || it <= ' ' || it.code == 127 }

// Never use a real note for a negative PUT test. A server can return ETags but ignore both conditions.
// Only regular PUTs qualify. COPY, MOVE, multipart completion and deletes still need fresh checks.
internal class PutSupport {
    private val lock = Mutex()
    private var checkedAt = 0L
    private var replace = false
    private var create = false

    suspend fun permits(expected: SyncStat?, probe: suspend (String, String, String) -> Unit,
        clean: suspend (String) -> Unit): Boolean {
        if (expected != null && !expected.etag.strongTag()) return false
        return lock.withLock {
            if (checkedAt == 0L || monotonicMs() - checkedAt > 15 * 60_000) {
                val id = UUID.randomUUID()
                val key = ".$id.kardleaf-sync-tmp"
                suspend fun rejects(header: String, value: String): Boolean = try {
                    probe(key, header, value)
                    false
                } catch (error: DavException) { if (error.status == 412) true else throw error }
                  catch (error: S3HttpException) { if (error.status == 412) true else throw error }
                replace = false
                create = false
                try {
                    probe(key, "If-None-Match", "*")
                    try {
                        replace = rejects("If-Match", "\"absent-$id\"")
                        create = rejects("If-None-Match", "*")
                    } finally {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { clean(key) }
                    }
                } catch (e: DavException) {
                    if (e.status !in setOf(400, 403, 405, 409, 412, 501)) throw e
                } catch (e: S3HttpException) {
                    if (e.status !in setOf(400, 403, 405, 409, 412, 501)) throw e
                }
                checkedAt = monotonicMs()
            }
            if (expected == null) create else replace
        }
    }
}
