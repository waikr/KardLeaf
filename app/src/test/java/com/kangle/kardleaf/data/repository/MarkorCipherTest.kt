package com.kangle.kardleaf.data.repository

import java.security.GeneralSecurityException
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkorCipherTest {
    // Produced by the original JavaPasswordbasedCryption for API 23 and 26 respectively.
    private val samples = listOf(
        "VTAwMfcu7BJQj/DdzEluYANBOFG7erY/8r1KaEhzQ4aWRl15rkH+XOAGA8l+pHIf7/TAn6xJL7fx4B+w8fTM6ZJ+zHBRS+Y8Z/Ft5kt9d10gm93FUPqfvkf7NHb3uWah0Lui4yqk4X6EEFxLBu8XPDtqqe/FKSIQIfVzMMcoioHg0Jw=",
        "VjAwMf+gpG0JYuk7VkhgJR2M1JsF3sKj3xVD7V3NZLqT4OEpfZdtDqgf8W6P0vOAjiCSpUYgQ8YuTGWKUfn143+aj8pBdRiMASj9zfJtNWLePN8yQlua5EClgOBOtXLMB0z74VRLO+s15t8H7srhW2CUQ9orALJ6usKbjKnlW05+SsE=",
    )

    @Test fun readsMarkorFiles() {
        samples.forEach {
            val bytes = Base64.getDecoder().decode(it)
            assertEquals("Markor 中文\r\n", MarkorCipher.decrypt(bytes, "test123".toCharArray()).decodeToString())
        }
    }

    @Test fun rejectsWrongPasswordCorruptionAndTruncation() {
        val data = Base64.getDecoder().decode(samples.last())
        val pass = "test123".toCharArray()
        assertTrue(runCatching { MarkorCipher.decrypt(data, "wrong".toCharArray()) }.exceptionOrNull() is GeneralSecurityException)
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        assertTrue(runCatching { MarkorCipher.decrypt(data, pass) }.exceptionOrNull() is GeneralSecurityException)
        assertTrue(runCatching { MarkorCipher.decrypt(data.copyOf(5), pass) }.isFailure)
        data[0] = 0
        assertTrue(runCatching { MarkorCipher.decrypt(data, pass) }.isFailure)
    }

    @Test fun savesWithNewNonceAndSalt() {
        for (legacy in listOf(false, true)) {
            val pass = "密码🌿".toCharArray()
            for (plain in listOf("", "---\ntags: [生活]\n---\n# 日记🌿")) {
                val first = MarkorCipher.encrypt(plain.toByteArray(), pass, legacy)
                val next = MarkorCipher.encrypt(plain.toByteArray(), pass, legacy)
                assertEquals(if (legacy) "U001" else "V001", first.decodeToString(0, 4))
                assertEquals(plain.toByteArray().size + 116, first.size)
                assertFalse(first.copyOfRange(4, 36).contentEquals(next.copyOfRange(4, 36)))
                assertFalse(first.copyOfRange(36, 100).contentEquals(next.copyOfRange(36, 100)))
                assertArrayEquals(plain.toByteArray(), MarkorCipher.decrypt(next, pass))
            }
        }
    }

    @Test fun oldPasswordIsNotParsedAsAList() {
        val old = """["A","B"]"""
        assertEquals(listOf(old), decodePasswords(old.toByteArray(), false))
        val saved = listOf("A", "密码🌿\n\"\\", "C")
        assertEquals(saved, decodePasswords(com.google.gson.Gson().toJson(saved).toByteArray(), true))
    }

    @Test fun usesMatchingPasswordAfterReorderingForNotesAndRecords() {
        for (sample in samples) {
            val bytes = Base64.getDecoder().decode(sample)
            val order = listOf("A", "test123", "C")
            val opened = MarkorCipher.open(bytes, order)
            assertEquals(order[1], opened.password)
            val edited = "编辑后".toByteArray()
            val saved = MarkorCipher.encrypt(edited, opened.password.toCharArray(), false)
            assertArrayEquals(edited, MarkorCipher.open(saved, order.reversed()).bytes)
            assertTrue(runCatching { MarkorCipher.open(saved, listOf("C", "A")) }.exceptionOrNull() is MarkorPasswordRequired)
            val external = MarkorCipher.encrypt(edited, "C".toCharArray(), true)
            assertEquals("C", MarkorCipher.open(external, order).password)
        }
    }

    @Test fun distinguishesWrongPasswordFromMalformedFiles() {
        val bytes = Base64.getDecoder().decode(samples.last())
        fun failure(data: ByteArray) = runCatching { MarkorCipher.open(data, listOf("A", "B")) }.exceptionOrNull()
        assertEquals("密码错误，请输入其他密码", failure(bytes)?.message)
        assertEquals("密文不完整", failure(bytes.copyOf(115))?.message)
        bytes[3] = '2'.code.toByte()
        assertEquals("不支持的 Markor 文件版本", failure(bytes)?.message)
    }

    @Test fun resumeRequiresOriginalCiphertextAndIdenticalPlaintext() {
        for (plain in listOf(byteArrayOf(), "---\r\n标题\r\n---\r\n正文".toByteArray())) {
            val encrypted = MarkorCipher.encrypt(plain, "B".toCharArray(), true)
            val fingerprint = conversionFingerprint(encrypted)
            fun resume(marker: String?, cipher: ByteArray, text: ByteArray) =
                resumeMarkorPair(marker, cipher, text) { MarkorCipher.open(it, listOf("A", "B")) }
            assertEquals("B", resume(fingerprint, encrypted, plain))
            assertTrue(runCatching { resume(null, encrypted, plain) }.isFailure)
            assertTrue(runCatching { resume(fingerprint, encrypted, plain + 1.toByte()) }.isFailure)
            val unrelated = MarkorCipher.encrypt(plain, "B".toCharArray(), true)
            assertTrue(runCatching { resume(fingerprint, unrelated, plain) }.isFailure)
            assertTrue(runCatching { resume(fingerprint, encrypted.copyOf(20), plain) }.isFailure)
        }
    }

    @Test fun interruptedBatchResumesOnlyOriginalPathsInItsDirection() {
        val originals = setOf("日记/a.md", "日记/子目录/b.txt", "日记/c.md")
        for (encrypt in listOf(true, false)) {
            val sources = if (encrypt) originals else originals.mapTo(hashSetOf()) { "$it.jenc" }
            val batch = MarkorBatch("vault", "日记", encrypt, sources)
            val other = if (encrypt) "日记/a.md.jenc" else "日记/a.md"
            val afterRestart = sources.drop(1) + listOf(other, "日记/new.md", "日记/new.md.jenc", "日记本/a.md")
            assertEquals(sources.drop(1), afterRestart.filter(batch::includes))
            assertFalse(batch.copy(encrypt = !encrypt).includes(sources.first()))
            assertFalse(batch.copy(folder = "日").includes(sources.first()))
        }
    }

    @Test fun resumedProgressUsesOriginalTotalAcrossRestarts() {
        val batch = MarkorBatch("vault", "notes", true, (1..100).mapTo(hashSetOf()) { "notes/$it.md" })
        assertEquals(0, batch.processed(100, 0))
        assertEquals(30, batch.processed(70, 0))
        assertEquals(55, batch.processed(70, 25))
        assertEquals(55, batch.processed(45, 0))
        assertEquals(100, batch.processed(45, 45))
    }

    @Test fun recordKeysSurvivePartialConversionInBothDirections() {
        for ((old, target) in listOf("a.md" to "a.md.jenc", "a.md.jenc" to "a.md")) {
            val stable = "note-id"
            assertEquals(stable, markorRecordSource(setOf(stable), old, stable))
            assertEquals(old, markorRecordSource(setOf(old), old, stable))
            assertEquals(old, markorRecordSource(setOf(old), old, target))
            assertEquals(target, markorRecordSource(setOf(target), old, target))
            assertEquals(null, markorRecordSource(emptySet(), old, target))
            assertTrue(runCatching { markorRecordSource(setOf(old, target), old, target) }.isFailure)
        }
    }

    @Test fun preservesCompoundExtension() {
        assertEquals("a.b", "a.b.md.jenc".noteBaseName())
        assertEquals(".md.jenc", "a.b.md.jenc".noteSuffix())
        assertEquals(".txt.jenc", "a.txt.jenc".noteSuffix())
        assertEquals(".md", "a.md".noteSuffix())
        assertFalse("a.jenc.md".isJenc())
    }
}
