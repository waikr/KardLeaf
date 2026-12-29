package com.kangle.kardleaf.data.sync

import com.kangle.kardleaf.data.repository.DeviceSettings
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class VaultBackupTest {
    @Test fun devicePreviewAppliesOnlyChangedAllowedSettingsAfterConfirmation() {
        var enabled = false
        val settings = DeviceSettings().apply {
            option("enabled", "图片预览", false, { enabled = it }, String::toBooleanStrict)
            option("same", "未改变", true, { fail() }, String::toBooleanStrict)
        }
        val preview = settings.preview("settings-a.json",
            """{"version":1,"device":"设备 A","settings":{"enabled":"true","same":true,"password":"ignored"}}""")
        assertEquals("设备 A", preview.device)
        assertEquals(listOf("图片预览"), preview.changes.keys.toList())
        assertFalse(enabled)
        assertTrue(runCatching {
            settings.preview("bad.json", """{"version":1,"device":"B","settings":{"enabled":"invalid"}}""")
        }.isFailure)
        assertFalse(enabled)
        preview.changes.values.forEach { it() }
        assertTrue(enabled)
    }

    @Test fun exportProgressTracksWrittenChunksAndWaitsForPublication() {
        val output = ByteArrayOutputStream()
        val steps = mutableListOf<Float>()
        copyVaultFile("file.md", 8, output, ByteArray(4), { written ->
            assertEquals(output.size().toLong(), written)
            steps += VaultExportProgress(1, 2, written, 8).fraction
        }) { ByteArray(8).inputStream() }
        assertEquals(listOf(0.75f, 0.99f), steps)
        assertEquals(0.5f, VaultExportProgress(1, 2, 80, -1).fraction)
        assertEquals(0f, VaultExportProgress(0, 0).fraction)
    }

    @Test fun cancellingMidFileStopsWriting() {
        val output = ByteArrayOutputStream()
        val result = runCatching {
            copyVaultFile("file.md", 8, output, ByteArray(4), { throw kotlinx.coroutines.CancellationException() }) {
                ByteArray(8).inputStream()
            }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(4, output.size())
    }

    @Test fun preservesFileBytes() {
        for (bytes in listOf("# 你好".toByteArray(), byteArrayOf(0, -1, 3), byteArrayOf())) {
            val output = ByteArrayOutputStream()
            copyVaultFile(".encrypted-private/a.md.jenc", -1, output) { bytes.inputStream() }
            assertArrayEquals(bytes, output.toByteArray())
        }
    }

    @Test fun rejectsShortReadsAndUnfinishedEncryption() {
        for (path in listOf("short.md", ".encrypted-private/plain.md")) {
            val failure = runCatching {
                copyVaultFile(path, 5, ByteArrayOutputStream()) {
                    if (path != "short.md") fail("不应打开未转换的明文")
                    "x".byteInputStream()
                }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
        }
    }
}
