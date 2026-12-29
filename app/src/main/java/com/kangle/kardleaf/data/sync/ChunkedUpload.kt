// Shared by S3 and Nextcloud, as in Sync Engine shared/chunked-upload.
// MIT notice in assets/sync-engine-LICENSE.txt.
package com.kangle.kardleaf.data.sync

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

internal const val PART_SIZE = 5 * 1024 * 1024

internal suspend fun parallelFor(count: Int, concurrency: Int, run: suspend (Int) -> Unit) = coroutineScope {
    val cursor = AtomicInteger()
    List(minOf(concurrency, count)) {
        async {
            while (true) {
                val index = cursor.getAndIncrement()
                if (index >= count) break
                currentCoroutineContext().ensureActive()
                run(index)
            }
        }
    }.awaitAll()
    Unit
}

// Only a small streaming buffer per worker. Parts are reopened from the same immutable snapshot.
internal class FilePart(private val file: File, private val offset: Long, private val length: Long) : RequestBody() {
    override fun contentType() = "application/octet-stream".toMediaType()
    override fun contentLength() = length
    private inline fun stream(block: (ByteArray, Int) -> Unit) {
        RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            val buffer = ByteArray(64 * 1024)
            var left = length
            while (left > 0) {
                val count = minOf(left, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, count)
                block(buffer, count)
                left -= count
            }
        }
    }

    override fun writeTo(sink: BufferedSink) = stream { bytes, count -> sink.write(bytes, 0, count) }
    suspend fun hash(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        stream { bytes, count ->
            currentCoroutineContext().ensureActive()
            digest.update(bytes, 0, count)
        }
        return digest.digest().s3Hex()
    }
}

internal suspend fun <T : Any> File.uploadParts(concurrency: Int, send: suspend (Int, FilePart) -> T): List<T> {
    val size = length()
    val count = (size + PART_SIZE - 1) / PART_SIZE
    require(count in 1..10000) { "文件超出分片上限" }
    val results = MutableList<T?>(count.toInt()) { null }
    parallelFor(results.size, concurrency) { index ->
        val offset = index.toLong() * PART_SIZE
        results[index] = send(index + 1, FilePart(this, offset, minOf(PART_SIZE.toLong(), size - offset)))
    }
    return results.requireNoNulls()
}
