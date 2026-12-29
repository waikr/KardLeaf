package com.kangle.kardleaf.ui.editor.typography

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kangle.kardleaf.data.repository.prefs.EditorPreferences
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorTypographyAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun legacyPrefsReloadAndReset() {
        val prefs = context.getSharedPreferences("typography-test", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("editor_font_family", "serif")
            .putFloat("editor_font_size_sp", 23.5f).putFloat("editor_paragraph_spacing_dp", 12f).commit()
        try {
            val old = EditorPreferences(prefs).typography()
            assertEquals(EditorTypography("serif", 23.5f, paragraphDp = 12f), old)
            val next = old.copy(lineDp = 4.5f, letterSp = -.5f)
            EditorPreferences(prefs).saveTypography(next)
            assertEquals(next, EditorPreferences(prefs).typography())
            EditorPreferences(prefs).saveTypography(EditorTypography())
            assertEquals(EditorTypography(), EditorPreferences(prefs).typography())
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun importDuplicateSwitchDeleteMissingAndCorruption() {
        val fonts = File("/system/fonts").listFiles().orEmpty()
        val ttf = fonts.firstOrNull { it.name == "DroidSansMono.ttf" }
        val otf = fonts.firstOrNull { it.extension == "otf" }
        assumeTrue(ttf != null && otf != null)
        for (source in listOfNotNull(ttf, otf)) {
            val first = source.inputStream().use { EditorFonts.store(context, "../a." + source.extension, it) }
            val family = first.entry.family
            try {
                val duplicate = source.inputStream().use { EditorFonts.store(context, "b.ttf", it) }
                assertTrue(duplicate.duplicate)
                assertEquals(first.entry, duplicate.entry)
                val face = EditorFonts.load(context, family)
                assertNotNull(face)
                assertSame(face, EditorFonts.load(context, family))
                assertNotEquals(face, EditorFonts.load(context, "system"))
                assertTrue(EditorFonts.entries(context).contains(first.entry))
                assertEquals(404, EditorFonts.response(context, EditorFonts.ORIGIN + "../secret", family)?.statusCode)
            } finally {
                if (!first.duplicate) {
                    assertTrue(EditorFonts.delete(context, family))
                    assertNull(EditorFonts.load(context, family))
                }
            }
        }
        for (name in listOf("bad.ttf", "bad.otf", "bad.txt")) {
            val error = runCatching { EditorFonts.store(context, name, "bad".byteInputStream()) }.exceptionOrNull()
            assertTrue(error is EditorFonts.ImportFailure)
        }
        assertNull(EditorFonts.load(context, "klfont:../file"))
    }

    @Test fun scaleDensityAndWrapThresholds() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (scale in listOf(1f, 1.15f, 1.3f, 1.5f, 2f)) {
                for ((width, dpi) in listOf(320 to 160, 412 to 420, 600 to 320, 900 to 240)) {
                    val config = Configuration(context.resources.configuration).apply {
                        fontScale = scale
                        densityDpi = dpi
                    }
                    val local = context.createConfigurationContext(config)
                    val metrics = local.resources.displayMetrics
                    val edit = EditText(local).apply {
                        background = null
                        setSingleLine(false)
                        setHorizontallyScrolling(false)
                        breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                    }
                    val paragraph = ParagraphSpacing()
                    for ((size, height, letter, line) in listOf(
                        listOf(12f, 1f, -1f, 0f), listOf(16f, 1.55f, 0f, 4f), listOf(30f, 2.5f, 3f, 32f),
                    )) {
                        val style = EditorTypography(sizeSp = size, height = height, letterSp = letter, lineDp = line)
                            .resolve(local, Typeface.DEFAULT)
                        edit.applyTypography(style)
                        assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, metrics), edit.textSize, .01f)
                        assertEquals(style.letterPx, edit.letterSpacing * edit.textSize, .01f)
                        assertEquals(line * metrics.density, edit.lineSpacingExtra, .01f)
                        assertEquals(height, edit.lineSpacingMultiplier, .01f)
                        val available = (width * metrics.density).toInt() - edit.totalPaddingLeft - edit.totalPaddingRight
                        val count = (available / edit.paint.measureText("测")).toInt().coerceAtLeast(2)
                        val word = "测".repeat(count)
                        val boundary = kotlin.math.ceil(edit.paint.measureText(word)).toInt()
                        val body = "$word\n中，Á 👩‍💻 123！\nhttps://example.org/" + "longword".repeat(10)
                        edit.setText(body)
                        paragraph.configure(edit.text, style)
                        paragraph.changed(edit.text, 0, edit.length())
                        edit.setSelection(1, 2)
                        var first = -1
                        for (delta in listOf(-2, 0, 2)) {
                            val w = boundary + delta + edit.totalPaddingLeft + edit.totalPaddingRight
                            edit.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                            edit.layout(0, 0, w, edit.measuredHeight)
                            val layout = edit.layout
                            assertEquals(boundary + delta, layout.width)
                            assertTrue(layout.getLineEnd(0) >= first)
                            first = layout.getLineEnd(0)
                            assertEquals(1, edit.selectionStart)
                            assertEquals(2, edit.selectionEnd)
                            assertEquals(body, edit.text.toString())
                            for (i in 0 until layout.lineCount) {
                                assertTrue(layout.getLineTop(i) < layout.getLineBottom(i))
                                assertTrue(layout.getLineBaseline(i) <= layout.getLineBottom(i))
                            }
                        }
                    }
                }
            }
        }
    }
}
