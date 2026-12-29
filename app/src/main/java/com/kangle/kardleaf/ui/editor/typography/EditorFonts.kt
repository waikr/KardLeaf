package com.kangle.kardleaf.ui.editor.typography

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.LruCache
import android.webkit.WebResourceResponse
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

internal object EditorFonts {
    const val PREFIX = "klfont:"
    const val ORIGIN = "https://kardleaf-font.invalid/"
    private val fileId = Regex("[a-f0-9]{64}\\.(ttf|otf)")
    private val cache = LruCache<String, Typeface>(3)
    private const val MAX_BYTES = 64L * 1024 * 1024

    data class Entry(val family: String, val name: String)
    data class Imported(val entry: Entry, val duplicate: Boolean)
    enum class Problem { FORMAT, SIZE, INVALID, IO }
    class ImportFailure(val problem: Problem) : IOException()

    private fun dir(context: Context) = File(context.filesDir, "editor-fonts")
    private fun names(context: Context) = context.getSharedPreferences("editor-font-names", Context.MODE_PRIVATE)
    private fun entry(context: Context, file: File) =
        Entry(PREFIX + file.name, names(context).getString(file.name, null) ?: file.name.take(10))

    fun entries(context: Context) = dir(context).listFiles().orEmpty()
        .filter { fileId.matches(it.name) && it.isFile }
        .map { entry(context, it) }.sortedBy { it.name }

    private fun file(context: Context, family: String): File? {
        if (!family.startsWith(PREFIX)) return null
        val id = family.removePrefix(PREFIX)
        return if (fileId.matches(id)) File(dir(context), id) else null
    }

    // GsFontPreferenceCompat.typeface (Markor, Gregor Santner, CC0-1.0), adapted
    // to private, content-addressed files. Never interpret a user family as a path.
    fun load(context: Context, family: String): Typeface? {
        if (!family.startsWith(PREFIX)) return when (family.lowercase()) {
            "system", "" -> Typeface.DEFAULT
            "sans" -> Typeface.SANS_SERIF
            else -> Typeface.create(family, Typeface.NORMAL)
        }
        val font = file(context, family)?.takeIf { it.isFile } ?: return null
        return cache.get(font.absolutePath) ?: runCatching {
            checkedFace(font).also { cache.put(font.absolutePath, it) }
        }.getOrNull()
    }

    private fun checkedFace(font: File): Typeface {
        // createFromFile may silently substitute DEFAULT. Builder returns null on failure.
        val face = if (Build.VERSION.SDK_INT >= 26) Typeface.Builder(font).build()
            else Typeface.createFromFile(font)
        return face?.takeUnless { it == Typeface.DEFAULT } ?: throw ImportFailure(Problem.INVALID)
    }

    fun importFile(context: Context, uri: Uri): Imported {
        val resolver = context.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty()
        return resolver.openInputStream(uri)?.use { store(context, name, it) } ?: throw ImportFailure(Problem.IO)
    }

    @Synchronized
    fun store(context: Context, name: String, input: InputStream): Imported {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext != "ttf" && ext != "otf") throw ImportFailure(Problem.FORMAT)
        val folder = dir(context).apply { mkdirs() }
        val tmp = File.createTempFile("import-", ".part", folder)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            tmp.outputStream().use { output ->
                val buffer = ByteArray(32768)
                var length = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    length += count
                    if (length > MAX_BYTES) throw ImportFailure(Problem.SIZE)
                    output.write(buffer, 0, count)
                    hash.update(buffer, 0, count)
                }
                output.fd.sync()
            }
            val format = validateDirectory(tmp)
            val id = hash.digest().joinToString("") { "%02x".format(it) } + ".$format"
            val target = File(folder, id)
            if (target.exists() && load(context, PREFIX + id) != null) return Imported(entry(context, target), true)
            val face = try { checkedFace(tmp) } catch (_: RuntimeException) { throw ImportFailure(Problem.INVALID) }
            if (!tmp.renameTo(target)) throw ImportFailure(Problem.IO)
            cache.put(target.absolutePath, face)
            val label = name.substringAfterLast('/').filterNot { it.isISOControl() }.take(100)
            names(context).edit().putString(id, label).apply()
            return Imported(entry(context, target), false)
        } finally {
            tmp.delete()
        }
    }

    private fun validateDirectory(font: File): String = RandomAccessFile(font, "r").use { reader ->
        fun invalid(): Nothing = throw ImportFailure(Problem.INVALID)
        if (reader.length() < 12) invalid()
        val format = when (reader.readInt()) {
            0x00010000, 0x74727565 -> "ttf"
            0x4f54544f -> "otf"
            else -> invalid()
        }
        val count = reader.readUnsignedShort()
        if (count !in 1..4095 || 12L + count * 16L > reader.length()) invalid()
        reader.seek(12)
        val tables = mutableSetOf<Int>()
        repeat(count) {
            val tag = reader.readInt()
            reader.readInt()
            val offset = reader.readInt().toLong()
            val length = reader.readInt().toLong()
            if (offset < 0 || length < 0 || offset + length > reader.length()) invalid()
            if (length > 0) tables.add(tag)
        }
        // cmap, head, maxp
        if (!tables.containsAll(listOf(0x636d6170, 0x68656164, 0x6d617870))) invalid()
        format
    }

    @Synchronized
    fun delete(context: Context, family: String): Boolean {
        val font = file(context, family) ?: return false
        if (font.exists() && !font.delete()) return false
        names(context).edit().remove(font.name).apply()
        cache.remove(font.absolutePath)
        return true
    }

    fun response(context: Context, url: String, selected: String): WebResourceResponse? {
        if (!url.startsWith(ORIGIN)) return null
        val font = file(context, selected)
        val stream = if (font != null && url == ORIGIN + font.name) runCatching { font.inputStream() }.getOrNull() else null
        if (font == null || stream == null) return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)
        return WebResourceResponse("font/" + font.extension, null, 200, "OK",
            mapOf("Access-Control-Allow-Origin" to "null", "Cache-Control" to "no-store"), stream)
    }
}
