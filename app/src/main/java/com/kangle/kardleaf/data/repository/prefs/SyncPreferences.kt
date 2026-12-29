package com.kangle.kardleaf.data.repository.prefs

import com.google.gson.Gson
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.kangle.kardleaf.data.sync.*
import com.kangle.kardleaf.data.utils.KardLeafLog
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class DavSettings(val server: String, val user: String, val password: String, val folder: String)

internal enum class Backend(val label: String) { WEBDAV("WebDAV"), S3("S3") }

// No generated toString: both backends hold secrets.
internal class SyncForm(
    val backend: Backend, val options: SyncOptions,
    val dav: DavSettings = DavSettings("", "", "", "KardLeaf"),
    val s3: S3Settings = S3Settings(), val accessKey: String = "", val secret: String = "",
) {
    fun validated(saved: () -> SyncForm): SyncForm {
        options.validate()
        if (backend == Backend.WEBDAV) return this
        s3.validate()
        if (accessKey.isBlank() && secret.isBlank()) {
            val prior = saved()
            require(prior.backend == backend && prior.s3.endpoint == s3.endpoint &&
                prior.s3.forcePathStyle == s3.forcePathStyle && prior.s3.bucket == s3.bucket) { "更换服务地址需要重新输入密钥" }
            return SyncForm(backend, options, s3 = s3, accessKey = prior.accessKey, secret = prior.secret)
        }
        require(accessKey.isNotBlank() && secret.isNotBlank()) { "请同时输入 Access Key ID 和 Secret Access Key" }
        return this
    }

    fun identity(root: String, name: String): String {
        val fields = if (backend == Backend.S3) with(s3) {
            listOf(endpoint.trimEnd('/'), region, bucket, SyncPaths.prefix(prefix), forcePathStyle, syncUnderscore, s3Hash(accessKey))
        } else with(dav) { listOf(server.trimEnd('/'), user, folder.trim('/')) }
        return s3Hash(Gson().toJson(listOf(backend.name, root, name) + fields))
    }
}

internal data class SyncOptions(
    val strategy: Strategy = Strategy.BOTH,
    val policy: ConflictPolicy = ConflictPolicy.BOTH,
    val patterns: String = "",
    val maxMiB: Int = 0,
    val detectMoves: Boolean = true,
    val interval: Int = 300,
    val realtime: Boolean = false,
    val snackbar: Boolean = false,
    val nextcloud: Boolean = false,
    val concurrency: Int = 8,
    val requestMs: Int = 0,
    val startup: Boolean = false,
    val startupSec: Int = 5,
    val focus: Boolean = false,
    val focusSec: Int = 300,
    val scheduled: Boolean = false,
    val debounceSec: Int = 1,
    val fast: Boolean = false,
    val receiveChanges: Boolean = true,
) {
    val automatic get() = startup || focus || scheduled || realtime

    fun stamp(identity: String) = s3Hash("$identity/$strategy/$policy/$maxMiB/$detectMoves/$nextcloud/$patterns")

    fun validate() {
        require(interval in 5..86400 && maxMiB >= 0 && concurrency in 1..50 && requestMs in 0..60000 &&
            startupSec in 0..86400 && focusSec in 0..86400 && debounceSec in 0..86400) { "请检查间隔、并发数或文件大小" }
        SyncRules(strategy, patterns)
    }
}

internal class SyncPreferences(
    context: Context,
    private val prefs: SharedPreferences,
) {
    private val securePrefs = context.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)

    private val gson = Gson()
    private val prefix = "cloud"
    private fun approval(root: String) = "cloud_pair_" + s3Hash(root)

    fun configured(root: String) = prefs.contains(approval(root))
    fun forget(root: String) = prefs.edit().remove(approval(root)).apply()
    fun approved(root: String, stamp: String) = prefs.getString(approval(root), null) == stamp
    fun approve(root: String, stamp: String) {
        check(prefs.edit().putString(approval(root), stamp).commit()) { "首次同步状态保存失败" }
    }

    val backend: Backend? get() = Backend.entries.find { it.name == securePrefs.getString(prefix, null) }

    fun connection(): SyncForm {
        val type = backend ?: error("请先保存云同步设置")
        val data = securePrefs.getString("cloud_connection", null)?.let(::decryptPassword)
            ?: error("连接信息无法解密，请重新填写")
        val fields = gson.fromJson(data, Array<String>::class.java)
        return if (type == Backend.WEBDAV) SyncForm(type, options(), DavSettings(fields[0], fields[1], fields[2], fields[3]))
        else SyncForm(type, options(), s3 = gson.fromJson(fields[0], S3Settings::class.java),
            accessKey = fields[1], secret = fields[2])
    }

    fun options(): SyncOptions {
        val prefs = securePrefs
        return SyncOptions(
            Strategy.entries.find { it.name == prefs.getString(prefix + "_strategy", null) } ?: Strategy.BOTH,
            ConflictPolicy.entries.find { it.name == prefs.getString(prefix + "_policy", null) } ?: ConflictPolicy.BOTH,
            prefs.getString(prefix + "_patterns", "").orEmpty(), prefs.getInt(prefix + "_size", 0),
            prefs.getBoolean(prefix + "_moves", true), prefs.getInt(prefix + "_interval", 300),
            prefs.getBoolean(prefix + "_realtime", false), prefs.getBoolean(prefix + "_snackbar", false),
            prefs.getBoolean(prefix + "_nextcloud", false),
            concurrency = prefs.getInt(prefix + "_concurrency", 8),
            requestMs = prefs.getInt(prefix + "_requestMs", 0),
            startup = prefs.getBoolean(prefix + "_startup", false),
            startupSec = prefs.getInt(prefix + "_startupSec", 5),
            focus = prefs.getBoolean(prefix + "_focus", false),
            focusSec = prefs.getInt(prefix + "_focusSec", 300),
            scheduled = prefs.getBoolean(prefix + "_scheduled", false),
            debounceSec = prefs.getInt(prefix + "_debounceSec", 1),
            fast = prefs.getBoolean(prefix + "_fast", false),
            receiveChanges = prefs.getBoolean(prefix + "_receive", true),
        )
    }

    // The endpoint, credentials and options are replaced together, including on a backend change.
    fun save(form: SyncForm) {
        val options = form.options
        val fields = if (form.backend == Backend.S3) arrayOf(gson.toJson(form.s3), form.accessKey, form.secret)
            else with(form.dav) { arrayOf(server, user, password, folder) }
        val encrypted = encryptPassword(gson.toJson(fields)) ?: error("连接信息加密失败")
        val edit = securePrefs.edit().putString(prefix, form.backend.name).putString("cloud_connection", encrypted)
            .putString(prefix + "_strategy", options.strategy.name)
            .putString(prefix + "_policy", options.policy.name).putString(prefix + "_patterns", options.patterns)
            .putInt(prefix + "_size", options.maxMiB).putBoolean(prefix + "_moves", options.detectMoves)
            .putInt(prefix + "_interval", options.interval).putBoolean(prefix + "_snackbar", options.snackbar)
            .putBoolean(prefix + "_nextcloud", options.nextcloud)
            .putInt(prefix + "_concurrency", options.concurrency).putInt(prefix + "_requestMs", options.requestMs)
            .putBoolean(prefix + "_startup", options.startup).putInt(prefix + "_startupSec", options.startupSec)
            .putBoolean(prefix + "_focus", options.focus).putInt(prefix + "_focusSec", options.focusSec)
            .putBoolean(prefix + "_scheduled", options.scheduled).putBoolean(prefix + "_realtime", options.realtime)
            .putInt(prefix + "_debounceSec", options.debounceSec).putBoolean(prefix + "_fast", options.fast)
            .putBoolean(prefix + "_receive", options.receiveChanges)
        check(edit.commit()) { "云同步设置保存失败" }
    }

    fun needsRefresh(root: String) = prefs.getBoolean("s3_${s3Hash(root)}_refresh", false)
    fun markRefresh(root: String, pending: Boolean) {
        // Keep the interrupt flag used by older builds until pending SAF writes have been recovered.
        check(prefs.edit().putBoolean("s3_${s3Hash(root)}_refresh", pending).commit()) { "同步刷新状态保存失败" }
    }

    fun dirtyMs(root: String) = changes.time(root)
    fun savedPaths(root: String, time: Long) = changes.paths(root, time)
    fun handled(root: String, time: Long) = changes.handled(root, time)
    fun markDirty(root: String) = changes.mark(root, null, monotonicMs())
    fun markSaved(root: String, path: String) = changes.mark(root, path, monotonicMs())

    private fun encryptPassword(password: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreatePasswordKey())
        val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }.onFailure {
        KardLeafLog.e(SECURITY_TAG, "Failed to encrypt sync credentials", it)
    }.getOrNull()

    private fun decryptPassword(value: String): String? = runCatching {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        if (bytes.size <= 12) return@runCatching null
        val iv = bytes.copyOfRange(0, 12)
        val encrypted = bytes.copyOfRange(12, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreatePasswordKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.onFailure {
        KardLeafLog.e(SECURITY_TAG, "Failed to decrypt sync credentials", it)
    }.getOrNull()

    private fun getOrCreatePasswordKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(PASSWORD_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                PASSWORD_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return keyGenerator.generateKey()
    }

    private companion object {
        val changes = SavedChanges()
        const val SECURE_PREFS_NAME = "kardleaf_secure_prefs"
        const val PASSWORD_KEY_ALIAS = "kardleaf_cloud_connection"
        const val SECURITY_TAG = "KardLeafSyncSecurity"
    }
}

// Keep successful saves even when an observer also reports a generic directory change.
// A scan may acknowledge only the events it saw, not saves made during transfer.
internal class SavedChanges {
    private val times = mutableMapOf<String, Long>()
    private val pending = mutableMapOf<String, MutableMap<String, Long>>()

    @Synchronized fun mark(root: String, path: String?, now: Long) {
        val next = maxOf(now, (times[root] ?: 0L) + 1)
        times[root] = next
        if (path != null) pending.getOrPut(root) { linkedMapOf() }[path] = next
    }
    @Synchronized fun time(root: String) = times[root] ?: 0L
    @Synchronized fun paths(root: String, through: Long): Set<String> =
        pending[root]?.filterValues { it <= through }?.keys.orEmpty()

    @Synchronized fun handled(root: String, through: Long) {
        pending[root]?.entries?.removeAll { it.value <= through }
    }
}
