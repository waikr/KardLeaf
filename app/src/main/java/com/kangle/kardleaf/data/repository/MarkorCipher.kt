package com.kangle.kardleaf.data.repository

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal fun String.isJenc() = endsWith(".jenc")
internal fun String.noteBaseName() = removeSuffix(".jenc").substringBeforeLast('.')
internal fun String.noteSuffix() = if (isJenc()) substring(noteBaseName().length) else ".md"
internal fun String.noteMime() = if (isJenc()) "application/octet-stream" else "text/markdown"

internal class MarkorPasswordRequired : java.io.IOException("密码错误，请输入其他密码")

// Markor JavaPasswordbasedCryption: version | nonce | salt | ciphertext with tag.
internal object MarkorCipher {
    private val random = SecureRandom()
    private const val HEADER = 4 + 32 + 64

    fun encrypt(bytes: ByteArray, password: CharArray, legacy: Boolean): ByteArray {
        val version = if (legacy) "U001" else "V001"
        val nonce = ByteArray(32).also(random::nextBytes)
        val salt = ByteArray(64).also(random::nextBytes)
        val cipher = cipher(version, password, nonce, salt, Cipher.ENCRYPT_MODE)
        val output = ByteArray(HEADER + cipher.getOutputSize(bytes.size))
        ByteBuffer.wrap(output).put(version.toByteArray()).put(nonce).put(salt)
        val written = cipher.doFinal(bytes, 0, bytes.size, output, HEADER)
        return if (written + HEADER == output.size) output else output.copyOf(written + HEADER)
    }

    fun decrypt(bytes: ByteArray, password: CharArray): ByteArray {
        require(bytes.size >= HEADER + 16) { "密文不完整" }
        val version = String(bytes, 0, 4, Charsets.US_ASCII)
        return cipher(version, password, bytes.copyOfRange(4, 36), bytes.copyOfRange(36, HEADER), Cipher.DECRYPT_MODE)
            .doFinal(bytes, HEADER, bytes.size - HEADER)
    }

    class Opened(val bytes: ByteArray, val password: String)

    fun open(bytes: ByteArray, passwords: List<String>): Opened {
        for (password in passwords) {
            val chars = password.toCharArray()
            try {
                return Opened(decrypt(bytes, chars), password)
            } catch (_: javax.crypto.BadPaddingException) {
                // GCM authentication failed. Only this failure can be retried with another password.
            } catch (e: java.security.NoSuchAlgorithmException) {
                throw java.io.IOException("当前系统不支持此加密版本", e)
            } finally {
                chars.fill('\u0000')
            }
        }
        throw MarkorPasswordRequired()
    }

    private fun cipher(version: String, password: CharArray, nonce: ByteArray, salt: ByteArray, mode: Int): Cipher {
        val algorithm = when (version) {
            "V001" -> "PBKDF2WithHmacSHA512"
            "U001" -> "PBKDF2WithHmacSHA1"
            else -> error("不支持的 Markor 文件版本")
        }
        require(password.isNotEmpty())
        val spec = PBEKeySpec(password, salt, 10000, 256)
        val key = try {
            SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            key.fill(0)
        }
    }
}

// A fingerprint of the actual ciphertext identifies our pending publication,
// including notes without a YAML ID. No plaintext or password goes into the marker.
internal fun conversionFingerprint(ciphertext: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(ciphertext)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun resumeMarkorPair(
    fingerprint: String?,
    ciphertext: ByteArray,
    plaintext: ByteArray,
    open: (ByteArray) -> MarkorCipher.Opened,
): String {
    check(fingerprint != null && fingerprint == conversionFingerprint(ciphertext)) { "无法确认同名文件来源，已保留双方" }
    val opened = open(ciphertext)
    check(opened.bytes.contentEquals(plaintext)) { "文件内容已变化，已保留双方" }
    return opened.password
}

// Legacy records may still use the note path even when the note has a stable ID.
internal fun markorRecordSource(ids: Set<String>, old: String, key: String): String? {
    check(old !in ids || key !in ids) { "历史或备注目标冲突，已保留双方" }
    return when {
        old in ids -> old
        key in ids -> key
        else -> null
    }
}
