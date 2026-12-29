// WebDAV authentication from Sync Engine webdav/auth.ts. MIT notice in assets/sync-engine-LICENSE.txt.
package com.kangle.kardleaf.data.sync

import okhttp3.Request
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

internal class DavDigest private constructor(
    private val username: String,
    private val realm: String,
    private val nonce: String,
    private val opaque: String?,
    private val qop: Boolean,
    private val algorithm: Boolean,
    private val ha1: String,
) {
    private val counter = AtomicInteger()
    fun authorization(request: Request): String {
        val uri = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
        val ha2 = md5("${request.method}:$uri")
        val params = mutableListOf("username=" + quote(username), "realm=" + quote(realm),
            "nonce=" + quote(nonce), "uri=" + quote(uri))
        val digest = if (qop) {
            val nc = counter.incrementAndGet().toString(16).padStart(8, '0')
            val cnonce = UUID.randomUUID().toString()
            params += listOf("qop=auth", "nc=$nc", "cnonce=" + quote(cnonce))
            md5("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
        } else md5("$ha1:$nonce:$ha2")
        params += "response=" + quote(digest)
        if (opaque != null) params += "opaque=" + quote(opaque)
        if (algorithm) params += "algorithm=MD5"
        return "Digest " + params.joinToString(", ")
    }

    companion object {
        fun parse(fields: Map<String?, String>, user: String, password: String): DavDigest? {
            val realm = fields["realm"]?.takeIf { it.isNotEmpty() } ?: return null
            val nonce = fields["nonce"]?.takeIf { it.isNotEmpty() } ?: return null
            val algorithm = fields["algorithm"]
            if (algorithm != null && !algorithm.equals("MD5", true)) return null
            val qop = fields["qop"]
            if (qop != null && qop.split(',').none { it.trim() == "auth" }) return null
            return DavDigest(user, realm, nonce, fields["opaque"], qop != null, algorithm != null, md5("$user:$realm:$password"))
        }

        private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        private fun md5(value: String) = MessageDigest.getInstance("MD5").digest(value.toByteArray()).s3Hex()
    }
}
