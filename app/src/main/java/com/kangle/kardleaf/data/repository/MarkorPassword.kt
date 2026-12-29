package com.kangle.kardleaf.data.repository

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.Gson
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class MarkorPassword(context: Context) {
    private val prefs = context.getSharedPreferences("markor_passwords", Context.MODE_PRIVATE)
    var root = ""
        private set
    @Volatile var saved = emptyList<String>()
        private set
    @Volatile private var session = emptyList<String>()
    val configured get() = saved.isNotEmpty() || session.isNotEmpty()
    val default get() = checkNotNull(saved.firstOrNull()) { "请先设置加密密码" }

    fun bind(uri: String) {
        root = uri
        session = emptyList()
        saved = emptyList()
        val stored = prefs.getString(uri, null) ?: return
        saved = runCatching {
            val list = stored.startsWith("list:")
            val data = Base64.decode(stored.removePrefix("list:"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
            cipher.updateAAD((if (list) "list:$uri" else uri).toByteArray())
            val bytes = cipher.doFinal(data, 12, data.size - 12)
            try { decodePasswords(bytes, list) } finally { bytes.fill(0) }
        }.getOrDefault(emptyList())
    }

    fun replace(passwords: List<String>) {
        check(root.isNotBlank()) { "请先选择笔记库" }
        require(passwords.none { it.isEmpty() } && passwords.distinct().size == passwords.size) { "密码为空或已存在" }
        val encoded = if (passwords.isEmpty()) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            check(cipher.iv.size == 12)
            cipher.updateAAD("list:$root".toByteArray())
            val bytes = Gson().toJson(passwords).toByteArray()
            try {
                "list:" + Base64.encodeToString(cipher.iv + cipher.doFinal(bytes), Base64.NO_WRAP)
            } finally { bytes.fill(0) }
        }
        check(prefs.edit().putString(root, encoded).commit()) { "无法保存加密密码" }
        saved = passwords.toList()
        session = session - passwords.toSet()
    }

    fun useTemporarily(password: String) {
        if (!accepts(password)) session = session + password
    }

    fun discardTemporary(password: String) {
        session = session - password
    }

    fun accepts(password: String) = password in saved || password in session

    private fun key(): SecretKey {
        val alias = "kardleaf_markor_password"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun encrypt(bytes: ByteArray, password: String): ByteArray {
        check(accepts(password)) { "请重新输入此文件的加密密码" }
        val chars = password.toCharArray()
        return try { MarkorCipher.encrypt(bytes, chars, Build.VERSION.SDK_INT < 26) }
        finally { chars.fill('\u0000') }
    }

    fun open(bytes: ByteArray) = MarkorCipher.open(bytes, saved + session)
    fun decrypt(bytes: ByteArray) = open(bytes).bytes
}

internal fun decodePasswords(bytes: ByteArray, list: Boolean): List<String> =
    if (list) Gson().fromJson(bytes.decodeToString(), Array<String>::class.java).toList()
    else listOf(bytes.decodeToString())

// Only the original source paths are eligible. Never decrypt new arrivals on restart.
internal data class MarkorBatch(val root: String, val folder: String, val encrypt: Boolean, val sources: Set<String>) {
    fun includes(path: String) = path in sources && path.startsWith("$folder/") && path.isJenc() != encrypt

    fun processed(remaining: Int, attempted: Int) = sources.size - remaining + attempted
}

internal class MarkorConversionResult(val message: String, val success: Boolean = true)
