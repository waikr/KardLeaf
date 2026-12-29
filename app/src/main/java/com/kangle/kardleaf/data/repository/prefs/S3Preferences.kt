package com.kangle.kardleaf.data.repository.prefs

import com.google.gson.annotations.SerializedName
import com.kangle.kardleaf.data.sync.SyncPaths
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class S3Settings(
    @field:SerializedName(value = "endpoint", alternate = ["a"])
    val endpoint: String = "",
    @field:SerializedName(value = "region", alternate = ["b"])
    val region: String = "",
    @field:SerializedName(value = "bucket", alternate = ["c"])
    val bucket: String = "",
    @field:SerializedName(value = "prefix", alternate = ["d"])
    val prefix: String = "",
    @field:SerializedName(value = "forcePathStyle", alternate = ["e"])
    val forcePathStyle: Boolean = false,
    @field:SerializedName(value = "syncUnderscore", alternate = ["f"])
    val syncUnderscore: Boolean = true,
) {
    fun validate() {
        val url = endpoint.toHttpUrlOrNull() ?: error("S3 Endpoint 无效")
        require(url.username.isEmpty() && url.password.isEmpty() && url.encodedPath == "/" && url.query == null && url.fragment == null) {
            "Endpoint 应为 HTTP 或 HTTPS 服务地址，不含路径、账号或查询参数"
        }
        require(region.matches(Regex("[a-zA-Z0-9-]+"))) { "请填写有效 Region" }
        require(bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) && !bucket.contains("..")) { "Bucket 名称无效" }
        require(!forcePathStyle || !url.host.endsWith("aliyuncs.com")) { "阿里云 OSS 需要关闭 Force Path Style" }
        SyncPaths.prefix(prefix)
    }
}

// Deliberately not a data class: generated toString/copy must not expose credentials.
internal class S3Credentials(val accessKey: String, val secretKey: String)
