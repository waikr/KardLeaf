package com.kangle.kardleaf.ui.editor.quillpad

import android.graphics.Bitmap
import com.kangle.kardleaf.ui.editor.typography.EditorTypography
import com.kangle.kardleaf.ui.editor.typography.resolve
import android.text.Spannable
import android.text.style.LineHeightSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kangle.kardleaf.ui.editor.EditorViewportAnchor
import com.kangle.kardleaf.ui.editor.EditorViewportEdge
import com.kangle.kardleaf.ui.editor.native.KardLeafEditorSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KardLeafQuillpadEditorViewTest {
    // Inject the decoded bitmap at the loader boundary. The editor still applies
    // its real spans and handles layout, selection, touch and removal.
    private fun EditText.showTestImage(): QuillpadInlineImageLineHeightSpan {
        val start = text.indexOf("![image]")
        val end = text.indexOf('\n', start)
        val bitmap = Bitmap.createBitmap(240, 200, Bitmap.Config.ARGB_8888)
        val apply = javaClass.declaredMethods.single { it.name == "applyInlineImagePreviewSpan" }
        val constructor = apply.parameterTypes.first().declaredConstructors.single()
        constructor.isAccessible = true
        val image = constructor.newInstance(start, end, start, end, "1.jpg", bitmap, bitmap.width, bitmap.height)
        apply.isAccessible = true
        apply.invoke(this, image, "", width - totalPaddingLeft - totalPaddingRight)
        return text.getSpans(start, end, QuillpadInlineImageLineHeightSpan::class.java).single()
    }

    @Test
    fun hiddenImageDoesNotInterceptTextTaps() = onMain { view ->
        val body = "正文\n".repeat(4) + "![image](1.jpg)\n下一段"
        var clicks = 0
        view.configureForTest(onImage = { clicks++ })
        view.bindDocument("image", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        view.layoutAt(720)
        val edit = view.body()
        val originalHeight = edit.layout.height
        val span = edit.showTestImage()
        val visibleHeight = edit.layout.height
        assertTrue(visibleHeight >= originalHeight + span.reservedHeightPx - 2)
        fun tapAtLineBottom() {
            val line = edit.layout.getLineForOffset(edit.text.getSpanEnd(span) - 1)
            val y = edit.totalPaddingTop + edit.layout.getLineBottom(line) - span.previewGapPx - 30f
            val time = android.os.SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(time, time, action, edit.width / 2f, y, 0)
                try { edit.onTouchEvent(event) } finally { event.recycle() }
            }
        }
        edit.requestFocus()
        edit.setSelection(span.syntaxStart + 1)
        assertTrue(span.hiddenForSelection)
        assertEquals(originalHeight, edit.layout.height)
        tapAtLineBottom()
        assertEquals(0, clicks)
        edit.setSelection(0)
        assertEquals(visibleHeight, edit.layout.height)
        tapAtLineBottom()
        assertEquals(1, clicks)
        view.refreshContentInlineImagePreviews()
        assertEquals(originalHeight, edit.layout.height)
        assertEquals(body, edit.text.toString())
    }

    @Test
    fun selectingOnlyPreviousParagraphKeepsImageVisible() = onMain { view ->
        val body = "上一段\n![image](1.jpg)\n下一段"
        view.configureForTest()
        view.bindDocument("image", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        view.layoutAt(720)
        val edit = view.body()
        val span = edit.showTestImage()
        val height = edit.layout.height
        edit.requestFocus()
        edit.setSelection(0, span.syntaxStart)
        assertEquals(height, edit.layout.height)
        edit.setSelection(span.syntaxStart, 0)
        assertEquals(height, edit.layout.height)
        edit.setSelection(0, span.syntaxStart + 1)
        assertTrue(edit.layout.height < height)
        edit.setSelection(span.syntaxStart)
        assertTrue(span.hiddenForSelection)
        view.refreshContentInlineImagePreviews()
    }

    @Test
    fun typingAboveImageKeepsItsHeightWithoutRemeasuringIt() = onMain { view ->
        val body = "前文\n".repeat(60) + "![image](1.jpg)\n下一段"
        view.configureForTest(letter = 1f)
        view.bindDocument("image", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        view.layoutAt(720)
        val edit = view.body()
        val span = edit.showTestImage()
        val height = edit.layout.height
        var measures = 0
        val probe = LineHeightSpan { _, _, _, _, _, _ -> measures++ }
        edit.text.setSpan(probe, span.syntaxStart, span.syntaxEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        edit.text.insert(1, "字")
        edit.text.delete(1, 2)
        assertEquals(height, edit.layout.height)
        assertEquals(span.syntaxStart, edit.text.getSpanStart(span))
        assertEquals(0, measures)
        view.refreshContentInlineImagePreviews()
    }

    @Test
    fun inlineImageSpanReflowsLayoutWithoutChangingMarkdown() {
        var failure: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                val markdown = "![image](1.jpg)\nnext line"
                val syntaxEnd = markdown.indexOf('\n')
                val editor =
                    EditText(ApplicationProvider.getApplicationContext()).apply {
                        layoutParams =
                            ViewGroup.LayoutParams(
                                600,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                        setText(markdown)
                        setSingleLine(false)
                        setLineSpacing(8f, 1.5f)
                    }
                val widthSpec = View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                editor.measure(widthSpec, heightSpec)
                editor.layout(0, 0, editor.measuredWidth, editor.measuredHeight)
                val layoutHeightBefore = editor.layout.height
                val bitmap = Bitmap.createBitmap(80, 100, Bitmap.Config.ARGB_8888)
                val reservedHeight = 116
                val span =
                    QuillpadInlineImageLineHeightSpan(
                        reference = "1.jpg",
                        bitmap = bitmap,
                        widthPx = 80,
                        heightPx = 100,
                        reservedHeightPx = reservedHeight,
                        previewGapPx = 8,
                        lineSpacingMultiplier = 1.5f,
                        syntaxStart = 0,
                        syntaxEnd = syntaxEnd,
                        syntaxLineStart = 0,
                        syntaxLineEnd = syntaxEnd,
                    )
                span.attachTo(editor.text, 0, syntaxEnd)
                editor.measure(widthSpec, heightSpec)
                editor.layout(0, 0, editor.measuredWidth, editor.measuredHeight)

                assertTrue(editor.layout.height >= layoutHeightBefore + reservedHeight - 2)
                assertEquals(markdown, editor.text.toString())
                bitmap.recycle()
            } catch (throwable: Throwable) {
                failure = throwable
            }
        }
        failure?.let { throw it }
    }

    @Test
    fun unchangedConfigureAndBindAreNoOps() =
        onMain { view ->
            view.configureForTest()
            view.configureForTest()
            val snapshot = KardLeafEditorSnapshot("title", "body", TextRange.Zero)
            view.bindDocument("a", "title", "body", snapshot)
            view.bindDocument("a", "title", "body", snapshot)

            val counters = view.debugCounters()
            assertEquals(1, counters.configureApplied)
            assertEquals(0, counters.fullTextSnapshots)
            assertEquals("body", view.getContentString())
        }

    @Test
    fun documentSwitchAlwaysReplacesPreviousBody() =
        onMain { view ->
            view.bindDocument("a", "one", "first", KardLeafEditorSnapshot("one", "first", TextRange.Zero))
            view.bindDocument("b", "two", "second", KardLeafEditorSnapshot("two", "second", TextRange(3)))

            assertEquals("second", view.getContentString())
            assertEquals(TextRange(3), view.getContentSelection())
            assertEquals(0, view.debugCounters().fullTextSnapshots)
        }

    @Test
    fun editWithoutVisibleImeDoesNotScheduleReveal() =
        onMain { view ->
            view.bindDocument("a", "", "body", KardLeafEditorSnapshot("", "body", TextRange(4)))
            view.replaceContentSelection("!")

            assertEquals(0, view.debugCounters().revealScheduled)
        }

    @Test
    fun programmaticMindMapReplacementDoesNotContinueTrailingList() =
        onMain { view ->
            val original = "# 根\n## A\n### A1\n"
            val updated = "$original- 新节点\n"
            view.bindDocument("mind-map", "", original, KardLeafEditorSnapshot("", original, TextRange(original.length)))
            view.setContentSelection(0, original.length)
            view.replaceContentSelection(updated)

            assertEquals(updated, view.getContentString())
        }

    @Test
    fun visibleImeWithoutFocusDoesNotRequestReveal() =
        onMain { view ->
            view.configureForTest()
            val body = List(400) { "long line $it" }.joinToString("\n")
            view.bindDocument("a", "", body, KardLeafEditorSnapshot("", body, TextRange(body.length)))
            view.updateComposeImeBottom(800)
            assertEquals(800, view.getChildAt(0).paddingBottom)
            assertEquals(0, view.debugCounters().revealScheduled)

            view.replaceContentSelection("!")

            assertEquals(0, view.debugCounters().revealScheduled)
            view.updateComposeImeBottom(0)
            assertEquals(0, view.getChildAt(0).paddingBottom)
        }

    @Test
    fun focusedEmptyNoteStaysAtTopWhenImeSpaceIsReserved() =
        onMain { view ->
            view.configureForTest()
            view.bindDocument("new", "", "", KardLeafEditorSnapshot("", "", TextRange.Zero))
            val exactWidth = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val exactHeight = View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY)
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 2000)
            val scrollView = view.getChildAt(0) as ViewGroup
            val content = (scrollView.getChildAt(0) as ViewGroup).getChildAt(1) as EditText

            assertTrue(content.requestFocus())
            view.updateComposeImeBottom(800)
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 2000)

            assertEquals(2000, view.height)
            assertEquals(800, scrollView.paddingBottom)
            assertEquals(0, scrollView.scrollY)
        }

    @Test
    fun firstNewlineBehindImeScrollsEvenWhenContentHeightIsUnchanged() = verifyImeNewlines(0f)

    @Test
    fun paragraphSpacingStillKeepsNewlineAboveIme() = verifyImeNewlines(8f)

    private fun verifyImeNewlines(gap: Float) =
        onMain { view ->
            view.configureForTest(paragraph = gap)
            view.bindDocument("new", "", "", KardLeafEditorSnapshot("", "", TextRange.Zero))
            fun layoutEditor() {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, 1080, 2000)
            }
            layoutEditor()
            val scroll = view.getChildAt(0) as ViewGroup
            val content = (scroll.getChildAt(0) as ViewGroup).getChildAt(1) as EditText
            assertTrue(content.requestFocus())
            val visibleHeight = content.top + content.totalPaddingTop + content.layout.getLineBottom(0)
            view.updateComposeImeBottom(scroll.height - visibleHeight)
            layoutEditor()
            val initialHeight = content.height
            assertEquals(0, scroll.scrollY)

            repeat(3) {
                content.editableText.append('\n')
                layoutEditor()
                content.viewTreeObserver.dispatchOnPreDraw()
                if (gap == 0f) assertEquals(initialHeight, content.height)
                else assertTrue(content.height > initialHeight)
                val bottom = content.top + content.totalPaddingTop + content.layout.getLineBottom(it + 1)
                assertTrue(bottom <= scroll.scrollY + visibleHeight)
            }
        }

    @Test
    fun focusedLongNoteScrollsCursorAboveReservedImeSpace() =
        onMain { view ->
            view.configureForTest()
            val body = List(80) { "long line $it" }.joinToString("\n")
            view.bindDocument("long", "", body, KardLeafEditorSnapshot("", body, TextRange(body.length)))
            val exactWidth = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val exactHeight = View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY)
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 2000)
            val scrollView = view.getChildAt(0) as ViewGroup
            val content = (scrollView.getChildAt(0) as ViewGroup).getChildAt(1) as EditText

            assertTrue(content.requestFocus())
            view.updateComposeImeBottom(800)

            val cursorLine = content.layout.getLineForOffset(body.length)
            val cursorBottom = content.top + content.totalPaddingTop + content.layout.getLineBottom(cursorLine)
            assertTrue(scrollView.scrollY > 0)
            assertTrue(cursorBottom <= scrollView.scrollY + scrollView.height - 800)
        }

    @Test
    fun selectedLongNoteScrollsActiveEndpointIntoView() =
        onMain { view ->
            view.configureForTest()
            val body = List(120) { "long line $it" }.joinToString("\n")
            val endpoint = body.indexOf("long line 90") + "long line 90".length
            view.bindDocument("long", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
            val exactWidth = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val exactHeight = View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY)
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 900)
            val scrollView = view.getChildAt(0) as ViewGroup
            val content = (scrollView.getChildAt(0) as ViewGroup).getChildAt(1) as EditText

            assertTrue(content.requestFocus())
            view.setContentSelection(0, endpoint)

            val selectionLine = content.layout.getLineForOffset(endpoint)
            val selectionBottom = content.top + content.totalPaddingTop + content.layout.getLineBottom(selectionLine)
            assertTrue(scrollView.scrollY > 0)
            assertTrue(selectionBottom <= scrollView.scrollY + scrollView.height - 8)
        }

    @Test
    fun initialViewportAnchorIsAppliedBeforeFirstDraw() =
        onMain { view ->
            view.configureForTest()
            val body = List(200) { "long line $it" }.joinToString("\n")
            val offset = body.indexOf("long line 120")
            view.setInitialViewportAnchor(EditorViewportAnchor(offset, 0.5f, EditorViewportEdge.CENTER))
            view.bindDocument("long", "", body, KardLeafEditorSnapshot("", body, TextRange(offset)))
            val exactWidth = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val exactHeight = View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY)
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 2000)
            view.viewTreeObserver.dispatchOnPreDraw()

            val scrollView = view.getChildAt(0) as ViewGroup
            assertTrue(scrollView.scrollY > 0)
        }

    @Test
    fun focusedLongNoteFollowsCursorAfterNewLineLayout() =
        onMain { view ->
            view.configureForTest()
            val body = List(80) { "long line $it" }.joinToString("\n")
            view.bindDocument("long", "", body, KardLeafEditorSnapshot("", body, TextRange(body.length)))
            val exactWidth = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            val exactHeight = View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY)
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 2000)
            val scrollView = view.getChildAt(0) as ViewGroup
            val content = (scrollView.getChildAt(0) as ViewGroup).getChildAt(1) as EditText

            assertTrue(content.requestFocus())
            view.updateComposeImeBottom(800)
            val scrollBefore = scrollView.scrollY
            view.replaceContentSelection("\n")
            view.measure(exactWidth, exactHeight)
            view.layout(0, 0, 1080, 2000)

            val cursorLine = content.layout.getLineForOffset(content.selectionEnd)
            val cursorBottom = content.top + content.totalPaddingTop + content.layout.getLineBottom(cursorLine)
            assertTrue(scrollView.scrollY > scrollBefore)
            assertTrue(cursorBottom <= scrollView.scrollY + scrollView.height - 800)
        }

    @Test
    fun undoRestoresTextAndSelection() =
        onMain { view ->
            view.bindDocument("a", "", "body", KardLeafEditorSnapshot("", "body", TextRange(4)))
            view.replaceContentSelection("!")
            view.undoContent()

            assertEquals("body", view.getContentString())
            assertEquals(TextRange(4), view.getContentSelection())
        }

    @Test
    fun paragraphGapFollowsHardBreakOnly() = onMain { view ->
        val body = "中".repeat(50) + "\nnext"
        view.configureForTest(paragraph = 0f)
        view.bindDocument("a", "", body, KardLeafEditorSnapshot("", body, TextRange(2, 5)))
        val edit = view.body()
        view.layoutAt(360)
        val last = edit.layout.lineCount - 1
        assertTrue(last > 1)
        val before = edit.layout.getLineTop(last)
        val wrap = edit.layout.getLineTop(1)
        view.configureForTest(paragraph = 16f)
        view.layoutAt(360)
        assertEquals(wrap, edit.layout.getLineTop(1))
        assertEquals(16f * view.resources.displayMetrics.density, (edit.layout.getLineTop(last) - before).toFloat(), 1.5f)
        assertEquals(body, view.getContentString())
        assertEquals(TextRange(2, 5), view.getContentSelection())
    }

    @Test
    fun typingWithCustomSpacingDoesNotRemeasureUnchangedParagraphs() = onMain { view ->
        val paragraph = "长文排版".repeat(100) + "\n"
        val body = paragraph.repeat(80)
        view.configureForTest(paragraph = 12f, letter = 1f)
        view.bindDocument("typing", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        val edit = view.body()
        var measured = 0
        // Count actual line measurements, independent of device speed. Probe
        // both a nearby long paragraph and another near the end of the note.
        for (index in listOf(3, 70)) {
            val start = paragraph.length * index
            val probe = LineHeightSpan { _, _, _, _, _, _ -> measured++ }
            edit.text.setSpan(probe, start, start + paragraph.length, Spannable.SPAN_PARAGRAPH)
        }
        view.layoutAt(640)
        assertTrue(measured > 0)
        measured = 0
        edit.text.insert(10, "字")
        edit.text.delete(10, 11)
        edit.text.insert(10, "\n")
        edit.text.delete(10, 11)
        assertEquals(0, measured)
        assertEquals(body, edit.text.toString())
    }

    @Test
    fun incrementalParagraphHeightsMatchFreshLayoutAcrossEdits() = onMain { view ->
        val original = "a\n".repeat(40) + "end"
        view.configureForTest()
        view.bindDocument("multi", "", original, KardLeafEditorSnapshot("", original, TextRange.Zero))
        val editable = view.body().text
        fun verify() {
            view.layoutAt(600)
            val current = view.body().layout
            val reference = KardLeafQuillpadEditorView(view.context)
            val body = editable.toString()
            reference.configureForTest()
            reference.bindDocument("ref", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
            reference.layoutAt(600)
            val expected = reference.body().layout
            assertEquals(expected.lineCount, current.lineCount)
            for (i in 0..current.lineCount) assertEquals("line $i", expected.getLineTop(i), current.getLineTop(i))
        }
        verify()
        editable.delete(31, 32)
        verify()
        editable.insert(31, "\n\n")
        verify()
        editable.replace(4, 55, "中\nEnglish\n")
        verify()
        editable.append("\nxyz")
        verify()
        editable.insert(0, "head\n")
        verify()
        editable.clear()
        editable.append("one\ntwo\nthree")
        verify()
        view.configureForTest(paragraph = 0f)
        assertTrue(editable.getSpans(0, editable.length, LineHeightSpan::class.java).isEmpty())
        editable.insert(4, "\n")
        view.configureForTest()
        verify()
    }

    @Test
    fun longDocumentKeepsReadingPositionAndUndoAfterReflow() = onMain { view ->
        val body = "中文，KardLeaf 1234\n".repeat(2000)
        view.configureForTest()
        val start = android.os.SystemClock.elapsedRealtime()
        view.bindDocument("long", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        view.layoutAt(640)
        android.util.Log.d("KLTypeTest", "load2000ms=" + (android.os.SystemClock.elapsedRealtime() - start))
        val edit = view.body()
        val scroll = view.getChildAt(0)
        scroll.scrollTo(0, edit.height / 2)
        fun firstOffset(): Int {
            val line = edit.layout.getLineForVertical(scroll.scrollY - edit.top - edit.totalPaddingTop)
            return edit.layout.getLineStart(line)
        }
        val first = firstOffset()
        assertTrue(first > 0)
        view.setContentSelection(first, first + 2)
        view.replaceContentSelection("新文")
        view.layoutAt(640)
        val selection = view.getContentSelection()
        view.configureForTest(paragraph = 22f)
        view.layoutAt(640)
        assertEquals(first, firstOffset())
        assertEquals(selection, view.getContentSelection())
        view.undoContent()
        assertEquals(body, view.getContentString())
        view.redoContent()
        assertEquals(body.replaceRange(first, first + 2, "新文"), view.getContentString())
    }

    @Test
    fun trailingItalicInkIsVisibleAtTheWrapThreshold() = onMain { view ->
        view.configureForTest()
        val body = "Aff"
        view.bindDocument("b", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        val edit = view.body()
        edit.text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC), 0, body.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        view.layoutAt(600)
        val width = kotlin.math.ceil(edit.layout.getLineWidth(0)).toInt() + edit.totalPaddingLeft + edit.totalPaddingRight
        view.layoutAt(width)
        assertEquals(1, edit.layout.lineCount)
        val origin = edit.totalPaddingLeft
        val height = edit.layout.height
        val reference = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val actual = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(actual).apply {
            translate(0f, -edit.totalPaddingTop.toFloat())
            edit.draw(this)
        }
        android.graphics.Canvas(reference).apply {
            translate(origin.toFloat(), 0f)
            edit.layout.draw(this)
        }
        var ink = 0
        for (y in 0 until height) for (x in (width - edit.totalPaddingRight) until width) {
            if (reference.getPixel(x, y) ushr 24 > 32) {
                ink++
                assertTrue("Missing trailing ink", actual.getPixel(x, y) ushr 24 > 0)
            }
        }
        assertTrue("No right overhang in test font", ink > 0)
    }

    private fun KardLeafQuillpadEditorView.body(): EditText =
        ((getChildAt(0) as ViewGroup).getChildAt(0) as ViewGroup).getChildAt(1) as EditText

    private fun View.layoutAt(w: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    @Test
    fun sideBearingsSurviveTextViewClip() = onMain { view ->
        view.configureForTest()
        val body = "jazz"
        view.bindDocument("a", "", body, KardLeafEditorSnapshot("", body, TextRange.Zero))
        val edit = view.body()
        edit.text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        view.layoutAt(600)
        val origin = edit.left + edit.totalPaddingLeft
        val height = edit.layout.height
        val reference = Bitmap.createBitmap(600, height, Bitmap.Config.ARGB_8888)
        val actual = Bitmap.createBitmap(600, height, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(actual).apply {
            translate(edit.left.toFloat(), -edit.totalPaddingTop.toFloat())
            edit.draw(this)
        }
        android.graphics.Canvas(reference).apply {
            translate(origin.toFloat(), 0f)
            edit.layout.draw(this)
        }
        var ink = 0
        var missing = 0
        for (y in 0 until height) for (x in 0 until origin) {
            if (reference.getPixel(x, y) ushr 24 > 32) {
                ink++
                if (actual.getPixel(x, y) ushr 24 == 0) missing++
            }
        }
        assertTrue("No left overhang in test font", ink > 0)
        assertEquals("clipped pixels of $ink", 0, missing)
    }

    private fun KardLeafQuillpadEditorView.configureForTest(
        paragraph: Float = 8f, letter: Float = 0f, onImage: (String) -> Unit = {},
    ) {
        configure(
            titleHint = "title",
            contentHint = "content",
            textColor = 0xff000000.toInt(),
            hintColor = 0xff888888.toInt(),
            titleTextSizeSp = 22f,
            typography = EditorTypography(height = 1.5f, letterSp = letter, paragraphDp = paragraph)
                .resolve(context, android.graphics.Typeface.DEFAULT),
            showTitle = true,
            readOnly = false,
            onTitleChanged = {},
            onContentChanged = {},
            onSelectionChanged = { _, _ -> },
            onUndoRedoChanged = {},
            onUserInteraction = {},
            onFastScrollSourceScrolled = {},
            onInlineImageClicked = onImage,
        )
    }

    private fun onMain(block: (KardLeafQuillpadEditorView) -> Unit) {
        var failure: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                block(KardLeafQuillpadEditorView(ApplicationProvider.getApplicationContext()))
            } catch (throwable: Throwable) {
                failure = throwable
            }
        }
        failure?.let { throw it }
    }
}
