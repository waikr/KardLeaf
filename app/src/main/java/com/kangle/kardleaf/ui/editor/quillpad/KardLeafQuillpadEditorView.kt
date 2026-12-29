package com.kangle.kardleaf.ui.editor.quillpad

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import androidx.core.widget.doOnTextChanged
import androidx.core.view.doOnNextLayout
import com.kangle.kardleaf.ui.editor.typography.BODY_INSET_DP
import com.kangle.kardleaf.ui.editor.typography.ParagraphSpacing
import com.kangle.kardleaf.ui.editor.typography.ResolvedTypography
import com.kangle.kardleaf.ui.editor.typography.applyTypography
import com.kangle.kardleaf.ui.editor.typography.refreshLineHeights
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.Spannable
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.UpdateAppearance
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.getSystemService
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.widget.NestedScrollView
import com.kangle.kardleaf.BuildConfig
import com.kangle.kardleaf.data.utils.EditorOpenSession
import com.kangle.kardleaf.data.utils.KardLeafLog
import com.kangle.kardleaf.data.utils.KardLeafLogTags.BETA_EDITOR_DIAGNOSTIC
import com.kangle.kardleaf.data.utils.NoteFormatUtils
import com.kangle.kardleaf.ui.editor.EditorViewportAnchor
import com.kangle.kardleaf.ui.editor.EditorViewportEdge
import com.kangle.kardleaf.ui.editor.api.EditorFastScrollMetrics
import com.kangle.kardleaf.ui.editor.api.KardLeafEditorKernelView
import com.kangle.kardleaf.ui.editor.buildNoteSearchMatches
import com.kangle.kardleaf.ui.editor.native.KardLeafEditorController
import com.kangle.kardleaf.ui.editor.native.KardLeafEditorSnapshot
import com.kangle.kardleaf.ui.editor.native.KardLeafInlineImagePreviewResolver
import org.qosp.notes.ui.editor.markdown.MarkdownSpan
import org.qosp.notes.ui.editor.markdown.indentCurrentLine
import org.qosp.notes.ui.editor.markdown.insertCodeBlock
import org.qosp.notes.ui.editor.markdown.insertDivider
import org.qosp.notes.ui.editor.markdown.insertMarkdown
import org.qosp.notes.ui.editor.markdown.outdentCurrentLine
import org.qosp.notes.ui.editor.markdown.insertUnderline
import org.qosp.notes.ui.editor.markdown.setHeadingLevel
import org.qosp.notes.ui.editor.markdown.toggleBulletCurrentLine
import org.qosp.notes.ui.editor.markdown.toggleChecklistCurrentLine
import org.qosp.notes.ui.editor.markdown.toggleOrderedCurrentLine
import org.qosp.notes.ui.utils.views.ExtendedEditText
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import android.graphics.Color as AndroidColor

private const val QUILLPAD_PERF_TAG = "KardLeafQuillpadPerf"
private const val USER_PERF_TAG = "KardLeafUserPerf"
private const val QUILLPAD_IME_TAG = "KardLeafQuillpadIme"
private const val BETA_IMAGE_LAYOUT_TAG = "KardLeafBetaImageLayout"
private val SEARCH_HIGHLIGHT_COLOR = 0x8CFFD60A.toInt()
private val SEARCH_CURRENT_HIGHLIGHT_COLOR = 0xC0FF9800.toInt()

private const val INLINE_IMAGE_PREVIEW_MAX_CHARS = 30_000
private const val INLINE_IMAGE_PREVIEW_MAX_COUNT = 12
private const val INLINE_IMAGE_PREVIEW_DEBOUNCE_MS = 350L

private object QuillpadTextDisplayInvalidationSpan : UpdateAppearance

private data class QuillpadInlineImageMatch(
    val syntaxStart: Int,
    val syntaxEnd: Int,
    val syntaxLineStart: Int,
    val syntaxLineEnd: Int,
    val reference: String,
)

internal data class QuillpadInlineImageIdentity(
    val syntaxStart: Int,
    val syntaxEnd: Int,
    val reference: String,
)

internal data class QuillpadInlineImageReconciliation(
    val missing: List<QuillpadInlineImageIdentity>,
    val obsolete: List<QuillpadInlineImageIdentity>,
)

internal fun reconcileQuillpadInlineImages(
    requested: List<QuillpadInlineImageIdentity>,
    applied: List<QuillpadInlineImageIdentity>,
): QuillpadInlineImageReconciliation {
    val requestedSet = requested.toHashSet()
    val appliedSet = applied.toHashSet()
    return QuillpadInlineImageReconciliation(
        missing = requested.filterNot(appliedSet::contains),
        obsolete = applied.filterNot(requestedSet::contains),
    )
}

private data class QuillpadInlineImageItem(
    val syntaxStart: Int,
    val syntaxEnd: Int,
    val syntaxLineStart: Int,
    val syntaxLineEnd: Int,
    val reference: String,
    val bitmap: Bitmap,
    val widthPx: Int,
    val heightPx: Int,
)

internal data class QuillpadImageTextMetric(
    val offset: Int,
    val line: Int,
    val primaryHorizontal: Float,
    val lineTop: Int,
    val lineBottom: Int,
)

internal data class QuillpadImageLayoutBaseline(
    val contentLength: Int,
    val contentHash: Int,
    val measuredHeight: Int,
    val layoutHeight: Int,
    val metrics: List<QuillpadImageTextMetric>,
)

private data class QuillpadImageGeometry(
    val firstLine: Int,
    val lastLine: Int,
    val lineCount: Int,
    val syntaxTextTop: Int,
    val syntaxTextBottom: Int,
    val imageTop: Int,
    val imageBottom: Int,
    val nextLineTop: Int,
    val reservedAreaBottom: Int,
    val spanApplied: Boolean,
)

// Preserve the Markdown text width and reserve only vertical space below its final visual line.
internal class QuillpadInlineImageLineHeightSpan(
    val reference: String,
    val bitmap: Bitmap,
    val widthPx: Int,
    val heightPx: Int,
    val reservedHeightPx: Int,
    val previewGapPx: Int,
    private val lineSpacingMultiplier: Float,
    val syntaxStart: Int,
    val syntaxEnd: Int,
    val syntaxLineStart: Int,
    val syntaxLineEnd: Int,
) : LineHeightSpan {
    var hiddenForSelection: Boolean = false
    var diagnosticBaseline: QuillpadImageLayoutBaseline? = null

    fun attachTo(text: Spannable, start: Int, end: Int) {
        text.setSpan(this, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (!hiddenForSelection) text.refreshLineHeights(start, end)
    }

    fun detachFrom(text: Spannable) {
        val start = text.getSpanStart(this)
        val end = text.getSpanEnd(this)
        text.removeSpan(this)
        if (!hiddenForSelection && start >= 0 && end > start) text.refreshLineHeights(start, end)
    }

    override fun chooseHeight(
        text: CharSequence?,
        start: Int,
        end: Int,
        spanstartv: Int,
        v: Int,
        fm: Paint.FontMetricsInt,
    ) {
        val spanned = text as? Spanned ?: return
        val finalSyntaxOffset = spanned.getSpanEnd(this) - 1
        if (finalSyntaxOffset < start || finalSyntaxOffset >= end || hiddenForSelection) return

        val textLength = spanned.length
        val lastCharIsNewLine = textLength > 0 && spanned[textLength - 1] == '\n'
        val isLastLine =
            (end == textLength && !lastCharIsNewLine) ||
                (start == textLength && lastCharIsNewLine)
        val layoutMultiplier = if (isLastLine) 1f else lineSpacingMultiplier.coerceAtLeast(0.01f)
        val metricExtra = ceil(reservedHeightPx / layoutMultiplier.toDouble()).toInt().coerceAtLeast(1)
        fm.descent += metricExtra
        fm.bottom += metricExtra
    }

    fun shouldHideForSelection(
        text: Spanned,
        editorFocused: Boolean,
    ): Boolean {
        if (!editorFocused) return false
        val anchor = text.getSpanStart(this).takeIf { it >= 0 } ?: syntaxStart
        val paragraphStart = if (anchor <= 0) 0 else text.lastIndexOf('\n', anchor - 1) + 1
        val paragraphEnd = text.indexOf('\n', anchor).let { if (it < 0) text.length else it }
        val selectionStart = Selection.getSelectionStart(text)
        val selectionEnd = Selection.getSelectionEnd(text)
        if (selectionStart < 0 || selectionEnd < 0) return false
        val lower = minOf(selectionStart, selectionEnd)
        val upper = maxOf(selectionStart, selectionEnd)
        return if (lower == upper) {
            lower in paragraphStart..paragraphEnd
        } else {
            // Android excludes the upper offset. Selecting the preceding line
            // through its newline doesn't select this image paragraph.
            lower <= paragraphEnd && upper > paragraphStart
        }
    }
}

private class QuillpadSearchHighlightSpan(color: Int) : BackgroundColorSpan(color)

internal data class QuillpadDebugCounters(
    val androidViewUpdates: Int,
    val configureCalls: Int,
    val configureApplied: Int,
    val bindCalls: Int,
    val fullTextSnapshots: Int,
    val revealScheduled: Int,
    val revealExecuted: Int,
)

private data class QuillpadEditorConfig(
    val titleHint: String,
    val contentHint: String,
    val textColor: Int,
    val hintColor: Int,
    val titleTextSizeSp: Float,
    val typography: ResolvedTypography,
    val showTitle: Boolean,
    val currentFolder: String,
    val inlineImagePreviewEnabled: Boolean,
    val readOnly: Boolean,
)

private data class TextGeneration(
    val sequence: Long,
    val sessionId: Long,
    val documentKey: String,
    val contentLength: Int,
) {
    val trace: String
        get() = "generation=$sessionId.$sequence generationDocumentKey=${documentKey.hashCode()} generationContentLen=$contentLength"
}

private class KernelExtendedEditText(
    context: Context,
    private val role: String,
) : ExtendedEditText(context) {
    var diagnostic: ((String) -> Unit)? = null

    private val imagePreviewToken = AtomicInteger(0)
    private val imagePreviewRefreshRunnable = Runnable { refreshInlineImagePreviewsNow() }
    private var imagePreviewPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private val imagePreviewWatcher =
        object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?,
                start: Int,
                count: Int,
                after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?,
                start: Int,
                before: Int,
                count: Int,
            ) {
                val inserted =
                    s?.subSequence(start.coerceAtLeast(0), (start + count).coerceAtMost(s.length))?.toString().orEmpty()
                val hasCompleteImageSyntax =
                    NoteFormatUtils.obsidianImageReferenceRegex.containsMatchIn(inserted) ||
                        NoteFormatUtils.localMarkdownImageReferenceRegex.containsMatchIn(inserted)
                imagePreviewRefreshImmediately =
                    count > 0 && hasCompleteImageSyntax
            }

            override fun afterTextChanged(s: Editable?) {
                val immediate = imagePreviewRefreshImmediately
                imagePreviewRefreshImmediately = false
                scheduleInlineImagePreviewRefresh(immediate)
            }
        }
    private var imagePreviewExecutor = if (role == "content") Executors.newSingleThreadExecutor() else null
    private var imagePreviewResolver = if (role == "content") KardLeafInlineImagePreviewResolver(context) else null
    private var imagePreviewEnabled = false
    private var imagePreviewReleased = false
    private var imagePreviewRefreshImmediately = false

    @Volatile
    private var imagePreviewDocumentKey = ""
    private var imagePreviewFolder = ""
    private var imagePreviewLineSpacingMultiplier = 1f
    private var imagePreviewItems: List<QuillpadInlineImageLineHeightSpan> = emptyList()
    private var imagePreviewAppliedFolder = ""
    private var imagePreviewAppliedWidth = -1
    private var imagePreviewAppliedLineSpacingMultiplier = -1f
    private var inlineImageClickCallback: ((String) -> Unit)? = null
    private var previewTouchReference: String? = null
    private var previewTouchClickCancelled = false
    private var previewTouchStartX = 0f
    private var previewTouchStartY = 0f
    private var previewTouchSelectionStart = 0
    private var previewTouchSelectionEnd = 0
    private val previewClipPath = Path()
    private val imagePreviewPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val previewBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26000000
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }

    init {
        if (role == "content") addTextChangedListener(imagePreviewWatcher)
    }

    fun configureInlineImagePreview(
        enabled: Boolean,
        currentFolder: String,
        lineSpacingMultiplier: Float,
        onClick: (String) -> Unit,
    ) {
        inlineImageClickCallback = onClick
        val normalizedFolder = currentFolder.trim().trim('/')
        val normalizedMultiplier = lineSpacingMultiplier.coerceAtLeast(0.01f)
        val changed =
            imagePreviewEnabled != enabled ||
                imagePreviewFolder != normalizedFolder ||
                imagePreviewLineSpacingMultiplier != normalizedMultiplier
        imagePreviewEnabled = enabled
        imagePreviewFolder = normalizedFolder
        imagePreviewLineSpacingMultiplier = normalizedMultiplier
        if (changed) scheduleInlineImagePreviewRefresh()
    }

    fun refreshInlineImagePreview() {
        clearInlineImagePreviewSpans()
        scheduleInlineImagePreviewRefresh(immediate = true)
    }

    fun bindInlineImagePreviewDocument(documentKey: String) {
        if (imagePreviewDocumentKey == documentKey) return
        imagePreviewDocumentKey = documentKey
        imagePreviewToken.incrementAndGet()
        clearInlineImagePreviewSpans()
    }

    fun updateInlineImagePreviewSelection() {
        if (role != "content" || imagePreviewItems.isEmpty()) return
        val editable = text ?: return
        val editorFocused = hasFocus() && previewTouchReference == null
        val changedSpans = mutableListOf<QuillpadInlineImageLineHeightSpan>()
        imagePreviewItems.forEach { span ->
            val hidden = span.shouldHideForSelection(editable, editorFocused)
            if (span.hiddenForSelection == hidden) return@forEach
            val start = editable.getSpanStart(span)
            val end = editable.getSpanEnd(span)
            if (start >= 0 && end > start) {
                val baseline = captureImageLayoutBaseline(span)
                logImageLayout("layoutBefore reason=selection", span, baseline)
                span.hiddenForSelection = hidden
                span.diagnosticBaseline = baseline
                editable.refreshLineHeights(start, end)
                logImageLayout("visibilityChanged hidden=$hidden", span, requestLayoutCalled = true)
                changedSpans += span
            }
        }
        if (changedSpans.isEmpty()) {
            logImageSelectionChecks()
            return
        }
        requestLayout()
        invalidate()
        invalidateShiftedTextBlocksFrom(changedSpans.minOf { editable.getSpanStart(it) })
        scheduleImagePreviewPreDraw("selection", changedSpans)
    }

    fun releaseInlineImagePreview() {
        if (imagePreviewReleased) return
        imagePreviewReleased = true
        removeCallbacks(imagePreviewRefreshRunnable)
        imagePreviewToken.incrementAndGet()
        clearInlineImagePreviewSpans()
        removeImagePreviewPreDrawListener()
        imagePreviewExecutor?.shutdownNow()
        imagePreviewExecutor = null
        imagePreviewResolver = null
        inlineImageClickCallback = null
    }

    fun inlineImageSpanCount(): Int = imagePreviewItems.size

    override fun focusSearch(direction: Int): View? {
        diagnostic?.invoke("focusSearch role=$role direction=$direction constrained=true")
        return this
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        diagnostic?.invoke("createInputConnectionStart role=$role")
        val startedAt = SystemClock.elapsedRealtimeNanos()
        return super.onCreateInputConnection(outAttrs).also {
            diagnostic?.invoke("createInputConnectionDone role=$role durationUs=${(SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000}")
        }
    }

    override fun onFocusChanged(
        focused: Boolean,
        direction: Int,
        previouslyFocusedRect: Rect?,
    ) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        diagnostic?.invoke("focusChanged role=$role focused=$focused direction=$direction")
        updateInlineImagePreviewSelection()
    }

    override fun onDraw(canvas: Canvas) {
        val startedAt = SystemClock.elapsedRealtimeNanos()
        super.onDraw(canvas)
        val drawDurationUs = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000
        if (drawDurationUs >= 2_000 || imagePreviewItems.isNotEmpty()) {
            diagnostic?.invoke(
                "editTextDraw role=$role durationUs=$drawDurationUs imagePreviewCount=${imagePreviewItems.size}",
            )
        }
        val layout = layout ?: return
        if (imagePreviewItems.isEmpty()) return

        canvas.save()
        canvas.translate(totalPaddingLeft.toFloat() - scrollX, totalPaddingTop.toFloat() - scrollY)
        imagePreviewItems.forEach { item ->
            val bounds = previewBounds(item, layout) ?: return@forEach
            val radius = resources.displayMetrics.density * 8f
            previewClipPath.reset()
            previewClipPath.addRoundRect(bounds, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(previewClipPath)
            canvas.drawBitmap(item.bitmap, null, bounds, imagePreviewPaint)
            canvas.restore()
            canvas.drawRoundRect(bounds, radius, radius, previewBorderPaint)
        }
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = handleEditorTouch(event)

    private fun handleEditorTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) diagnostic?.invoke("tapStart role=$role")
        if (role == "content" && imagePreviewItems.isNotEmpty()) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hit = findPreviewAt(event.x, event.y)
                    previewTouchReference = hit?.reference
                    previewTouchClickCancelled = false
                    previewTouchStartX = event.x
                    previewTouchStartY = event.y
                    previewTouchSelectionStart = selectionStart.coerceAtLeast(0)
                    previewTouchSelectionEnd = selectionEnd.coerceAtLeast(0)
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
                    if (!previewTouchClickCancelled && kotlin.math.hypot(
                            (event.x - previewTouchStartX).toDouble(),
                            (event.y - previewTouchStartY).toDouble(),
                        ) > slop
                    ) {
                        previewTouchClickCancelled = true
                        previewTouchReference = null
                        updateInlineImagePreviewSelection()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val reference = previewTouchReference
                    val hit = findPreviewAt(event.x, event.y)?.reference
                    if (!previewTouchClickCancelled && !reference.isNullOrBlank() && reference == hit) {
                        super.onTouchEvent(event)
                        val length = length()
                        setSelection(
                            previewTouchSelectionStart.coerceIn(0, length),
                            previewTouchSelectionEnd.coerceIn(0, length),
                        )
                        previewTouchReference = null
                        previewTouchClickCancelled = false
                        updateInlineImagePreviewSelection()
                        inlineImageClickCallback?.invoke(reference)
                        return true
                    }
                    previewTouchReference = null
                    previewTouchClickCancelled = false
                    updateInlineImagePreviewSelection()
                }
                MotionEvent.ACTION_CANCEL -> {
                    previewTouchReference = null
                    previewTouchClickCancelled = false
                    updateInlineImagePreviewSelection()
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performLongClick(): Boolean {
        previewTouchClickCancelled = true
        previewTouchReference = null
        updateInlineImagePreviewSelection()
        return super.performLongClick()
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val startedAt = SystemClock.elapsedRealtimeNanos()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        diagnostic?.invoke(
            "editTextMeasure role=$role durationUs=${(SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000} " +
                "measured=${measuredWidth}x$measuredHeight widthSpec=${View.MeasureSpec.getSize(widthMeasureSpec)} " +
                "heightSpec=${View.MeasureSpec.getSize(heightMeasureSpec)}",
        )
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val startedAt = SystemClock.elapsedRealtimeNanos()
        super.onLayout(changed, left, top, right, bottom)
        diagnostic?.invoke(
            "editTextLayout role=$role durationUs=${(SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000} " +
                "changed=$changed bounds=${right - left}x${bottom - top}",
        )
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) scheduleInlineImagePreviewRefresh()
    }

    private fun scheduleInlineImagePreviewRefresh(immediate: Boolean = false) {
        removeCallbacks(imagePreviewRefreshRunnable)
        if (role != "content" || imagePreviewReleased) return
        imagePreviewToken.incrementAndGet()
        if (!imagePreviewEnabled || length() > INLINE_IMAGE_PREVIEW_MAX_CHARS) {
            clearInlineImagePreviewSpans()
            return
        }
        val editable = text
        val availableWidth = (width - totalPaddingLeft - totalPaddingRight).coerceAtLeast(1)
        val previewContextChanged =
            imagePreviewFolder != imagePreviewAppliedFolder ||
                imagePreviewLineSpacingMultiplier != imagePreviewAppliedLineSpacingMultiplier ||
                (width > 0 && availableWidth != imagePreviewAppliedWidth)
        if (previewContextChanged) {
            clearInlineImagePreviewSpans()
        } else if (editable != null) {
            removeInlineImagePreviewSpans(imagePreviewItems.filter { !inlineImageSpanStillMatches(it, editable) })
        }
        if (immediate) {
            post(imagePreviewRefreshRunnable)
        } else {
            postDelayed(imagePreviewRefreshRunnable, INLINE_IMAGE_PREVIEW_DEBOUNCE_MS)
        }
    }

    private fun inlineImageSpanStillMatches(
        span: QuillpadInlineImageLineHeightSpan,
        editable: Editable,
    ): Boolean {
        val start = editable.getSpanStart(span)
        val end = editable.getSpanEnd(span)
        if (start < 0 || end <= start) return false
        val syntax = editable.subSequence(start, end).toString()
        val obsidianMatch = NoteFormatUtils.obsidianImageReferenceRegex.find(syntax)
        val markdownMatch = NoteFormatUtils.localMarkdownImageReferenceRegex.find(syntax)
        val match = obsidianMatch ?: markdownMatch ?: return false
        if (match.range.first != 0 || match.range.last != syntax.lastIndex) return false
        val reference =
            match.groupValues.getOrNull(1)?.trim()?.let { value ->
                if (obsidianMatch != null) value else value.trim('"', '\'')
            }
        return reference == span.reference
    }

    private fun refreshInlineImagePreviewsNow() {
        if (!imagePreviewEnabled || imagePreviewReleased || role != "content") return
        val source = text?.toString().orEmpty()
        if (source.length > INLINE_IMAGE_PREVIEW_MAX_CHARS || width <= 0) {
            clearInlineImagePreviewSpans()
            return
        }
        val token = imagePreviewToken.incrementAndGet()
        val documentKey = imagePreviewDocumentKey
        val matches = findInlineImageMatches(source)
        if (matches.isEmpty()) {
            clearInlineImagePreviewSpans()
            return
        }
        matches.forEach { match -> logImageScan(match, source, token, documentKey) }

        val availableWidth = (width - totalPaddingLeft - totalPaddingRight).coerceAtLeast(1)
        val folder = imagePreviewFolder
        val previewContextChanged =
            folder != imagePreviewAppliedFolder ||
                availableWidth != imagePreviewAppliedWidth ||
                imagePreviewLineSpacingMultiplier != imagePreviewAppliedLineSpacingMultiplier
        if (imagePreviewItems.isNotEmpty() && previewContextChanged) {
            clearInlineImagePreviewSpans()
        }

        val appliedByIdentity = mutableMapOf<QuillpadInlineImageIdentity, QuillpadInlineImageLineHeightSpan>()
        val detachedSpans = mutableListOf<QuillpadInlineImageLineHeightSpan>()
        imagePreviewItems.forEach { span ->
            val spanStart = text?.getSpanStart(span) ?: -1
            val spanEnd = text?.getSpanEnd(span) ?: -1
            if (spanStart < 0 || spanEnd <= spanStart) {
                detachedSpans += span
            } else {
                appliedByIdentity[QuillpadInlineImageIdentity(spanStart, spanEnd, span.reference)] = span
            }
        }
        val matchByIdentity =
            matches.associateBy { match ->
                QuillpadInlineImageIdentity(match.syntaxStart, match.syntaxEnd, match.reference)
            }
        val reconciliation = reconcileQuillpadInlineImages(matchByIdentity.keys.toList(), appliedByIdentity.keys.toList())
        val obsoleteSpans =
            detachedSpans + reconciliation.obsolete.mapNotNull(appliedByIdentity::get)
        removeInlineImagePreviewSpans(obsoleteSpans)
        val missingMatches = reconciliation.missing.mapNotNull(matchByIdentity::get)
        if (missingMatches.isEmpty()) return

        val resolver = imagePreviewResolver ?: return
        val executor = imagePreviewExecutor ?: return
        val maxPreviewHeight = dp(220)
        try {
            executor.execute load@{
                missingMatches.forEach { match ->
                    if (imagePreviewReleased || token != imagePreviewToken.get()) return@load
                    val startedAt = SystemClock.elapsedRealtime()
                    logImageLoad(
                        event = "loadStart",
                        match = match,
                        token = token,
                        documentKey = documentKey,
                        sourceWidth = -1,
                        sourceHeight = -1,
                        targetWidth = availableWidth,
                        targetHeight = maxPreviewHeight,
                        elapsedMs = 0,
                    )
                    val bitmap = resolver.resolveBitmap(folder, match.reference, availableWidth, maxPreviewHeight)
                    val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                    if (bitmap == null) {
                        logImageLoad(
                            event = "loadFailed reason=resolveBitmapNull",
                            match = match,
                            token = token,
                            documentKey = documentKey,
                            sourceWidth = -1,
                            sourceHeight = -1,
                            targetWidth = -1,
                            targetHeight = -1,
                            elapsedMs = elapsedMs,
                        )
                        return@forEach
                    }
                    val scale =
                        minOf(
                            availableWidth.toFloat() / bitmap.width.coerceAtLeast(1),
                            maxPreviewHeight.toFloat() / bitmap.height.coerceAtLeast(1),
                            1f,
                        )
                    val targetWidth = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
                    val targetHeight = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
                    logImageLoad(
                        event = "loadSuccess",
                        match = match,
                        token = token,
                        documentKey = documentKey,
                        sourceWidth = bitmap.width,
                        sourceHeight = bitmap.height,
                        targetWidth = targetWidth,
                        targetHeight = targetHeight,
                        elapsedMs = elapsedMs,
                    )
                    val preview =
                        QuillpadInlineImageItem(
                            syntaxStart = match.syntaxStart,
                            syntaxEnd = match.syntaxEnd,
                            syntaxLineStart = match.syntaxLineStart,
                            syntaxLineEnd = match.syntaxLineEnd,
                            reference = match.reference,
                            bitmap = bitmap,
                            widthPx = targetWidth,
                            heightPx = targetHeight,
                        )
                    if (imagePreviewReleased || token != imagePreviewToken.get()) {
                        recycleBitmap(bitmap)
                        return@load
                    }
                    val posted =
                        post {
                            if (
                                imagePreviewReleased ||
                                token != imagePreviewToken.get() ||
                                documentKey != imagePreviewDocumentKey ||
                                source != text?.toString().orEmpty()
                            ) {
                                recycleBitmap(bitmap)
                                return@post
                            }
                            applyInlineImagePreviewSpan(preview, folder, availableWidth)
                        }
                    if (!posted) {
                        recycleBitmap(bitmap)
                        return@load
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // The view was disposed while a delayed refresh was being submitted.
        }
    }

    private fun applyInlineImagePreviewSpan(
        preview: QuillpadInlineImageItem,
        folder: String,
        availableWidth: Int,
    ) {
        val editable = text
        if (editable == null) {
            recycleBitmap(preview.bitmap)
            return
        }
        val spanStart = preview.syntaxStart.coerceIn(0, editable.length)
        val spanEnd = preview.syntaxEnd.coerceIn(spanStart, editable.length)
        val identity = QuillpadInlineImageIdentity(spanStart, spanEnd, preview.reference)
        if (
            spanStart >= spanEnd ||
            imagePreviewItems.any { span ->
                editable.getSpanStart(span) == identity.syntaxStart &&
                    editable.getSpanEnd(span) == identity.syntaxEnd &&
                    span.reference == identity.reference
            }
        ) {
            recycleBitmap(preview.bitmap)
            return
        }
        val previewGap = dp(8)
        val span =
            QuillpadInlineImageLineHeightSpan(
                reference = preview.reference,
                bitmap = preview.bitmap,
                widthPx = preview.widthPx,
                heightPx = preview.heightPx,
                reservedHeightPx = preview.heightPx + previewGap * 2,
                previewGapPx = previewGap,
                lineSpacingMultiplier = imagePreviewLineSpacingMultiplier,
                syntaxStart = spanStart,
                syntaxEnd = spanEnd,
                syntaxLineStart = preview.syntaxLineStart,
                syntaxLineEnd = preview.syntaxLineEnd,
            )
        span.diagnosticBaseline = captureImageLayoutBaseline(span)
        span.hiddenForSelection = span.shouldHideForSelection(editable, hasFocus() && previewTouchReference == null)
        logImageLayout("layoutBefore", span, span.diagnosticBaseline)
        span.attachTo(editable, spanStart, spanEnd)
        logImageLayout("spanApply", span, requestLayoutCalled = true)
        imagePreviewItems = (imagePreviewItems + span).sortedBy(editable::getSpanStart)
        imagePreviewAppliedFolder = folder
        imagePreviewAppliedWidth = availableWidth
        imagePreviewAppliedLineSpacingMultiplier = imagePreviewLineSpacingMultiplier
        invalidateShiftedTextBlocksFrom(spanStart)
        requestLayout()
        invalidate()
        scheduleImagePreviewPreDraw("apply", listOf(span))
    }

    private fun removeInlineImagePreviewSpans(spansToRemove: List<QuillpadInlineImageLineHeightSpan>) {
        if (spansToRemove.isEmpty()) return
        removeImagePreviewPreDrawListener()
        val editable = text
        val spans = spansToRemove.distinct()
        val displayInvalidationStart =
            spans.mapNotNull { span -> editable?.getSpanStart(span)?.takeIf { it >= 0 } }.minOrNull()
                ?: spans.minOfOrNull { it.syntaxStart }
        spans.forEach { span ->
            logImageLayout("layoutBefore reason=remove", span, captureImageLayoutBaseline(span))
            logImageLayout("spanRemove", span, requestLayoutCalled = true)
            if (editable != null) span.detachFrom(editable)
            recycleBitmap(span.bitmap)
        }
        imagePreviewItems = imagePreviewItems.filterNot(spans::contains)
        if (imagePreviewItems.isEmpty()) {
            imagePreviewAppliedFolder = ""
            imagePreviewAppliedWidth = -1
            imagePreviewAppliedLineSpacingMultiplier = -1f
        }
        displayInvalidationStart?.let(::invalidateShiftedTextBlocksFrom)
        requestLayout()
        invalidate()
        scheduleImagePreviewPreDraw("remove", spans)
    }

    private fun clearInlineImagePreviewSpans() {
        val editable = text
        val textSpans =
            editable?.getSpans(0, editable.length, QuillpadInlineImageLineHeightSpan::class.java).orEmpty().toList()
        val spans = (textSpans + imagePreviewItems).distinct()
        removeInlineImagePreviewSpans(spans)
        imagePreviewAppliedFolder = ""
        imagePreviewAppliedWidth = -1
        imagePreviewAppliedLineSpacingMultiplier = -1f
    }

    private fun invalidateShiftedTextBlocksFrom(offset: Int) {
        val editable = text ?: return
        val start = offset.coerceIn(0, editable.length)
        if (start >= editable.length) return
        // A LineHeightSpan moves every following DynamicLayout block, while TextView only dirties
        // the span's own block. A transient appearance span invalidates the shifted display tail.
        editable.setSpan(
            QuillpadTextDisplayInvalidationSpan,
            start,
            editable.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        editable.removeSpan(QuillpadTextDisplayInvalidationSpan)
    }

    private fun findInlineImageMatches(source: String): List<QuillpadInlineImageMatch> {
        val result = mutableListOf<QuillpadInlineImageMatch>()
        var lineStart = 0
        while (lineStart <= source.length && result.size < INLINE_IMAGE_PREVIEW_MAX_COUNT) {
            val newline = source.indexOf('\n', lineStart)
            val lineEnd = if (newline >= 0) newline else source.length
            val line = source.substring(lineStart, lineEnd)
            val obsidianMatch = NoteFormatUtils.obsidianImageReferenceRegex.find(line)
            val markdownMatch = NoteFormatUtils.localMarkdownImageReferenceRegex.find(line)
            val match = obsidianMatch ?: markdownMatch
            val reference =
                match?.groupValues?.getOrNull(1)?.trim()?.let { value ->
                    if (obsidianMatch != null) value else value.trim('"', '\'')
                }
            if (!reference.isNullOrBlank() && lineEnd > lineStart) {
                result +=
                    QuillpadInlineImageMatch(
                        syntaxStart = lineStart + match!!.range.first,
                        syntaxEnd = lineStart + match.range.last + 1,
                        syntaxLineStart = lineStart,
                        syntaxLineEnd = lineEnd,
                        reference = reference,
                    )
            }
            if (newline < 0) break
            lineStart = newline + 1
        }
        return result
    }

    private fun imageLayoutDiagnosticsEnabled(): Boolean =
        (BuildConfig.KARDLEAF_DEV_VARIANT || BuildConfig.DEBUG) && KardLeafLog.isEnabled(BETA_IMAGE_LAYOUT_TAG)

    private inline fun logImageDebug(message: () -> String) {
        if (imageLayoutDiagnosticsEnabled()) KardLeafLog.d(BETA_IMAGE_LAYOUT_TAG, message())
    }

    private inline fun logImageWarning(message: () -> String) {
        if (imageLayoutDiagnosticsEnabled()) KardLeafLog.w(BETA_IMAGE_LAYOUT_TAG, message())
    }

    private fun logImageScan(
        match: QuillpadInlineImageMatch,
        source: String,
        token: Int,
        documentKey: String,
    ) {
        if (!imageLayoutDiagnosticsEnabled()) return
        val textLayout = layout
        val firstLayoutLine = textLayout?.getLineForOffset(match.syntaxStart.coerceIn(0, source.length)) ?: -1
        val lastLayoutLine =
            textLayout?.getLineForOffset((match.syntaxEnd - 1).coerceIn(0, source.lastIndex.coerceAtLeast(0))) ?: -1
        logImageDebug {
            "scan documentKeyHash=${documentKey.hashCode()} contentGeneration=$token contentLen=${source.length} " +
                "syntaxStart=${match.syntaxStart} syntaxEnd=${match.syntaxEnd} " +
                "syntaxLineStart=${match.syntaxLineStart} syntaxLineEnd=${match.syntaxLineEnd} " +
                "firstLayoutLine=$firstLayoutLine lastLayoutLine=$lastLayoutLine imageRefHash=${match.reference.hashCode()}"
        }
    }

    private fun logImageLoad(
        event: String,
        match: QuillpadInlineImageMatch,
        token: Int,
        documentKey: String,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        elapsedMs: Long,
    ) {
        logImageDebug {
            "$event documentKeyHash=${documentKey.hashCode()} contentGeneration=$token " +
                "imageRefHash=${match.reference.hashCode()} sourceWidth=$sourceWidth sourceHeight=$sourceHeight " +
                "targetWidth=$targetWidth targetHeight=$targetHeight decodeElapsedMs=$elapsedMs " +
                "generationMatched=${token == imagePreviewToken.get()} documentMatched=${documentKey == imagePreviewDocumentKey}"
        }
    }

    private fun captureImageLayoutBaseline(span: QuillpadInlineImageLineHeightSpan): QuillpadImageLayoutBaseline? {
        if (!imageLayoutDiagnosticsEnabled()) return null
        val source = text?.toString().orEmpty()
        val textLayout = layout ?: return null
        return QuillpadImageLayoutBaseline(
            contentLength = source.length,
            contentHash = source.hashCode(),
            measuredHeight = measuredHeight,
            layoutHeight = textLayout.height,
            metrics = captureImageTextMetrics(span, textLayout),
        )
    }

    private fun captureImageTextMetrics(
        span: QuillpadInlineImageLineHeightSpan,
        textLayout: android.text.Layout,
    ): List<QuillpadImageTextMetric> {
        val editable = text ?: return emptyList()
        val contentLength = editable.length
        if (contentLength <= 0) return emptyList()
        val syntaxStart = editable.getSpanStart(span).takeIf { it >= 0 } ?: span.syntaxStart
        val syntaxEnd = editable.getSpanEnd(span).takeIf { it >= 0 } ?: span.syntaxEnd
        val syntaxLineStart = if (syntaxStart <= 0) 0 else editable.lastIndexOf('\n', syntaxStart - 1) + 1
        val syntaxLineEnd = editable.indexOf('\n', syntaxEnd).let { if (it < 0) contentLength else it }
        return listOf(
            (syntaxLineStart - 1).coerceAtLeast(0),
            syntaxStart,
            syntaxEnd,
            (syntaxLineEnd + 1).coerceAtMost(contentLength),
        ).distinct().map { rawOffset ->
            val offset = rawOffset.coerceIn(0, contentLength)
            val line = textLayout.getLineForOffset(offset)
            QuillpadImageTextMetric(
                offset = offset,
                line = line,
                primaryHorizontal = textLayout.getPrimaryHorizontal(offset),
                lineTop = textLayout.getLineTop(line),
                lineBottom = textLayout.getLineBottom(line),
            )
        }
    }

    private fun imageGeometry(
        span: QuillpadInlineImageLineHeightSpan,
        textLayout: android.text.Layout,
    ): QuillpadImageGeometry? {
        val editable = text ?: return null
        if (editable.isEmpty()) return null
        val syntaxStart = editable.getSpanStart(span).takeIf { it >= 0 } ?: span.syntaxStart
        val syntaxEnd = editable.getSpanEnd(span).takeIf { it >= 0 } ?: span.syntaxEnd
        val firstOffset = syntaxStart.coerceIn(0, editable.length - 1)
        val lastOffset = (syntaxEnd - 1).coerceIn(firstOffset, editable.length - 1)
        val firstLine = textLayout.getLineForOffset(firstOffset)
        val lastLine = textLayout.getLineForOffset(lastOffset)
        val spanApplied = editable.getSpanStart(span) >= 0
        val reservedHeight = if (spanApplied && !span.hiddenForSelection) span.reservedHeightPx else 0
        val lineBottom = textLayout.getLineBottom(lastLine)
        val syntaxTextBottom = lineBottom - reservedHeight
        val imageTop = syntaxTextBottom + span.previewGapPx
        val imageBottom = imageTop + span.heightPx
        return QuillpadImageGeometry(
            firstLine = firstLine,
            lastLine = lastLine,
            lineCount = textLayout.lineCount,
            syntaxTextTop = textLayout.getLineTop(firstLine),
            syntaxTextBottom = syntaxTextBottom,
            imageTop = imageTop,
            imageBottom = imageBottom,
            nextLineTop = if (lastLine + 1 < textLayout.lineCount) textLayout.getLineTop(lastLine + 1) else -1,
            reservedAreaBottom = if (reservedHeight > 0) lineBottom else syntaxTextBottom,
            spanApplied = spanApplied,
        )
    }

    private fun logImageLayout(
        event: String,
        span: QuillpadInlineImageLineHeightSpan,
        baseline: QuillpadImageLayoutBaseline? = null,
        requestLayoutCalled: Boolean = false,
    ) {
        if (!imageLayoutDiagnosticsEnabled()) return
        val textLayout = layout ?: return
        val geometry = imageGeometry(span, textLayout) ?: return
        val measured = baseline?.measuredHeight ?: measuredHeight
        val layoutHeight = baseline?.layoutHeight ?: textLayout.height
        val editable = text
        val spanStart = editable?.getSpanStart(span)?.takeIf { it >= 0 } ?: span.syntaxStart
        val spanEnd = editable?.getSpanEnd(span)?.takeIf { it >= 0 } ?: span.syntaxEnd
        logImageDebug {
            "$event documentKeyHash=${imagePreviewDocumentKey.hashCode()} contentGeneration=${imagePreviewToken.get()} " +
                "imageRefHash=${span.reference.hashCode()} spanStart=$spanStart spanEnd=$spanEnd " +
                "firstLine=${geometry.firstLine} lastLine=${geometry.lastLine} lineCount=${geometry.lineCount} " +
                "measuredHeight=$measured layoutHeight=$layoutHeight reservedHeight=${span.reservedHeightPx} " +
                "imageWidth=${span.widthPx} imageHeight=${span.heightPx} syntaxTextTop=${geometry.syntaxTextTop} " +
                "syntaxTextBottom=${geometry.syntaxTextBottom} imageTop=${geometry.imageTop} imageBottom=${geometry.imageBottom} " +
                "nextLineTop=${geometry.nextLineTop} requestLayoutCalled=$requestLayoutCalled spanApplied=${geometry.spanApplied} " +
                "hiddenForSelection=${span.hiddenForSelection} contentLen=${editable?.length ?: 0} " +
                "contentHash=${editable?.toString()?.hashCode() ?: 0}"
        }
        if (event.startsWith("layoutBefore") || event.startsWith("layoutAfter")) {
            val metrics = baseline?.metrics ?: captureImageTextMetrics(span, textLayout)
            metrics.forEach { metric ->
                logImageDebug {
                    "textMetric phase=${event.substringBefore(' ')} imageRefHash=${span.reference.hashCode()} " +
                        "offset=${metric.offset} line=${metric.line} primaryHorizontal=${metric.primaryHorizontal} " +
                        "lineTop=${metric.lineTop} lineBottom=${metric.lineBottom}"
                }
            }
        }
    }

    private fun scheduleImagePreviewPreDraw(
        reason: String,
        items: List<QuillpadInlineImageLineHeightSpan>,
    ) {
        removeImagePreviewPreDrawListener()
        if (!imageLayoutDiagnosticsEnabled() || items.isEmpty()) return
        val observer = viewTreeObserver
        if (!observer.isAlive) return
        val listener =
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (observer.isAlive) observer.removeOnPreDrawListener(this)
                    if (imagePreviewPreDrawListener === this) imagePreviewPreDrawListener = null
                    items.forEach { span ->
                        logImageLayout("layoutAfter reason=$reason", span, requestLayoutCalled = true)
                        if (reason != "remove") logImageOverlapCheck(span)
                    }
                    logImageSelectionChecks()
                    return true
                }
            }
        imagePreviewPreDrawListener = listener
        observer.addOnPreDrawListener(listener)
    }

    private fun removeImagePreviewPreDrawListener() {
        imagePreviewPreDrawListener?.let { listener ->
            if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(listener)
        }
        imagePreviewPreDrawListener = null
    }

    private fun logImageOverlapCheck(span: QuillpadInlineImageLineHeightSpan) {
        if (!imageLayoutDiagnosticsEnabled()) return
        val textLayout = layout ?: return
        val geometry = imageGeometry(span, textLayout) ?: return
        val baseline = span.diagnosticBaseline ?: return
        if (!geometry.spanApplied || span.hiddenForSelection) {
            logImageDebug {
                "overlapCheck imageRefHash=${span.reference.hashCode()} imageBelowSyntax=true imageInsideReservedArea=true " +
                    "nextTextBelowImage=true layoutHeightIncreased=true horizontalMetricsStable=true contentUnchanged=true " +
                    "result=SKIPPED_HIDDEN"
            }
            return
        }
        val imageBelowSyntax = geometry.imageTop >= geometry.syntaxTextBottom + span.previewGapPx
        val imageInsideReservedArea =
            geometry.imageTop >= geometry.syntaxTextBottom && geometry.imageBottom <= geometry.reservedAreaBottom
        val nextTextBelowImage =
            if (geometry.nextLineTop >= 0) {
                geometry.nextLineTop >= geometry.imageBottom + span.previewGapPx
            } else {
                textLayout.height >= geometry.imageBottom + totalPaddingBottom
            }
        val layoutHeightIncreased = textLayout.height >= baseline.layoutHeight + span.reservedHeightPx - 2
        val currentMetrics = captureImageTextMetrics(span, textLayout).associateBy { it.offset }
        val horizontalMetricsStable =
            baseline.metrics.all { before ->
                currentMetrics[before.offset]?.let { after -> abs(before.primaryHorizontal - after.primaryHorizontal) <= 0.5f } == true
            }
        val source = text?.toString().orEmpty()
        val contentUnchanged = source.length == baseline.contentLength && source.hashCode() == baseline.contentHash
        val passed =
            imageBelowSyntax &&
                imageInsideReservedArea &&
                nextTextBelowImage &&
                layoutHeightIncreased &&
                horizontalMetricsStable &&
                contentUnchanged
        logImageDebug {
            "overlapCheck imageRefHash=${span.reference.hashCode()} imageBelowSyntax=$imageBelowSyntax " +
                "imageInsideReservedArea=$imageInsideReservedArea nextTextBelowImage=$nextTextBelowImage " +
                "layoutHeightIncreased=$layoutHeightIncreased horizontalMetricsStable=$horizontalMetricsStable " +
                "contentUnchanged=$contentUnchanged result=${if (passed) "PASS" else "FAIL"}"
        }
        if (!passed) {
            val reasons =
                buildList {
                    if (!imageBelowSyntax) add("imageAboveSyntaxBottom")
                    if (!imageInsideReservedArea) add("imageOutsideReservedArea")
                    if (!nextTextBelowImage) add("nextTextOverlapsImage")
                    if (!layoutHeightIncreased) add("layoutHeightNotIncreased")
                    if (!horizontalMetricsStable) add("horizontalMetricsChanged")
                    if (!contentUnchanged) add("contentChanged")
                }
            logImageWarning { "overlapDetected reason=${reasons.joinToString("+")} imageRefHash=${span.reference.hashCode()}" }
        }
    }

    private fun logImageSelectionChecks() {
        if (!imageLayoutDiagnosticsEnabled() || imagePreviewItems.isEmpty()) return
        val textLayout = layout ?: return
        val contentLength = text?.length ?: return
        val start = selectionStart
        val end = selectionEnd
        if (start < 0 || end < 0) return
        val cursorOffset = end.coerceIn(0, contentLength)
        val cursorLine = textLayout.getLineForOffset(cursorOffset)
        val cursorTop = textLayout.getLineTop(cursorLine)
        val cursorBottom = textLayout.getLineBottom(cursorLine)
        val cursorHorizontal = textLayout.getPrimaryHorizontal(cursorOffset)
        imagePreviewItems.forEach { span ->
            val bounds = if (span.hiddenForSelection) null else previewBounds(span, textLayout)
            val intersects = bounds != null && cursorBottom > bounds.top && cursorTop < bounds.bottom
            logImageDebug {
                "selectionCheck documentKeyHash=${imagePreviewDocumentKey.hashCode()} " +
                    "contentGeneration=${imagePreviewToken.get()} imageRefHash=${span.reference.hashCode()} " +
                    "selectionStart=$start selectionEnd=$end selectionLine=$cursorLine cursorTop=$cursorTop " +
                    "cursorBottom=$cursorBottom cursorHorizontal=$cursorHorizontal imageTop=${bounds?.top ?: -1f} " +
                    "imageBottom=${bounds?.bottom ?: -1f} cursorIntersectsImage=$intersects"
            }
        }
    }

    private fun previewBounds(
        item: QuillpadInlineImageLineHeightSpan,
        textLayout: android.text.Layout,
    ): RectF? {
        if (item.hiddenForSelection) return null
        val editable = text ?: return null
        val spanEnd = editable.getSpanEnd(item)
        if (spanEnd <= 0 || editable.isEmpty()) return null
        val line = textLayout.getLineForOffset((spanEnd - 1).coerceIn(0, editable.length - 1))
        val reservedAreaBottom = textLayout.getLineBottom(line).toFloat()
        val top = reservedAreaBottom - item.reservedHeightPx + item.previewGapPx
        val bottom = top + item.heightPx
        val left = ((textLayout.width - item.widthPx) / 2f).coerceAtLeast(0f)
        return RectF(left, top, left + item.widthPx, bottom)
    }

    private fun findPreviewAt(
        x: Float,
        y: Float,
    ): QuillpadInlineImageLineHeightSpan? {
        val textLayout = layout ?: return null
        val localX = x - totalPaddingLeft + scrollX
        val localY = y - totalPaddingTop + scrollY
        return imagePreviewItems.firstOrNull { item -> previewBounds(item, textLayout)?.contains(localX, localY) == true }
    }

    private fun recycleBitmap(bitmap: Bitmap) {
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}

internal fun quillpadNextLinePrefix(line: String): String? {
    val checklist = Regex("^((\\s*)[-+*] *\\[[ xX]] +).*").find(line)
    if (checklist != null) return "${checklist.groupValues[2]}- [ ] "
    val bullet = Regex("^((\\s*)([-+*] +)).*").find(line)
    if (bullet != null) return bullet.groupValues[2] + bullet.groupValues[3]
    val numbered = Regex("^((\\s*)([1-9][0-9]*)[.] +).*").find(line)
    if (numbered != null) return numbered.groupValues[2] + ((numbered.groupValues[3].toIntOrNull() ?: 0) + 1) + ". "
    return Regex("^(\\s+).+").find(line)?.groupValues?.get(1)
}

internal fun quillpadShouldEndList(line: String): Boolean =
    Regex("^\\s*(?:[-+*]\\s+(?:\\[[ xX]]\\s+)?|\\d+\\.\\s+)$").matches(line)

internal class KardLeafQuillpadEditorView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : FrameLayout(context, attrs), KardLeafEditorKernelView {
        private val scrollView = NestedScrollView(context)
        private val editorColumn = LinearLayout(context)
        private val titleEditText = KernelExtendedEditText(context, "title")
        private val contentEditText = KernelExtendedEditText(context, "content")

        private var programmaticChange = false
        private var continuingList = false
        private var titleChangedCallback: (() -> Unit)? = null
        private var contentChangedCallback: (() -> Unit)? = null
        private var selectionChangedCallback: ((Int, Int) -> Unit)? = null
        private var undoRedoChangedCallback: (() -> Unit)? = null
        private var userInteractionCallback: (() -> Unit)? = null
        private var scrollChangedCallback: (() -> Unit)? = null
        private var loadedTitle = ""
        private var loadedContent = ""
        private var openSession: EditorOpenSession? = null
        private var frameCommittedCallback: ((Long) -> Unit)? = null
        private var userPerfOpenStartRealtimeMs: Long? = null
        private var userPerfSizeTier = "unknown"
        private var textGenerationSequence = 0L
        private var currentTextGeneration: TextGeneration? = null
        private var measuredGenerationSequence = -1L
        private var laidOutGenerationSequence = -1L
        private var preDrawGenerationSequence = -1L
        private var committedGenerationSequence = -1L
        private var pendingPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        private var initialViewportAnchor: EditorViewportAnchor? = null
        private var appliedConfig: QuillpadEditorConfig? = null
        private val paragraphs = ParagraphSpacing()
        private var pendingReflow = false
        private var androidViewUpdateCount = 0
        private var configureCount = 0
        private var configureAppliedCount = 0
        private var bindCount = 0
        private var fullTextSnapshotCount = 0
        private var measureCount = 0
        private var layoutCount = 0
        private var revealScheduledCount = 0
        private var revealExecutedCount = 0
        private var imeVisibleOrAnimating = false
        private var imeBottom = 0
        private var imeFrameTracing = false
        private var lastImeFrameNanos = 0L
        private var imeAnimationSequence = 0L
        private var imeAnimationStartNanos = 0L
        private var imeAnimationFrameCount = 0
        private var imeAnimationProgressCount = 0
        private var imeAnimationSlowFrameCount = 0
        private var composeImeTraceActive = false
        private var composeImeTraceSequence = 0L
        private var composeImeFirstVisibleNanos = 0L
        private var composeImeLastProgressNanos = 0L
        private var composeImeLastBottom = 0
        private var composeImeProgressCount = 0
        private var composeImeFrameCount = 0
        private var composeImeLastFrameNanos = 0L
        private var composeImeSlowFrameOver24Count = 0
        private var composeImeSlowFrameOver32Count = 0
        private var composeImeMaxFrameGapMs = 0f
        private var composeImeMaxProgressGapMs = 0f
        private var composeImeScrollEventCount = 0
        private var composeImeScrollStartNanos = 0L
        private var composeImeScrollLastNanos = 0L
        private var composeImeScrollStartY = 0
        private var composeImeScrollEndY = 0
        private var composeImeMaxScrollStepPx = 0
        private var composeImeMaxScrollGapMs = 0f
        private var lastRootSize = ""
        private var lastScrollSize = ""
        private var lastSelectionStart = -1
        private var lastSelectionEnd = -1

        private val imeFrameCallback =
            object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (!imeFrameTracing) return
                    imeAnimationFrameCount++
                    val elapsedFromStartMs =
                        if (imeAnimationStartNanos == 0L) -1f else (frameTimeNanos - imeAnimationStartNanos) / 1_000_000f
                    if (lastImeFrameNanos != 0L) {
                        val durationMs = (frameTimeNanos - lastImeFrameNanos) / 1_000_000f
                        val slowFrame = durationMs > 32f
                        if (slowFrame) imeAnimationSlowFrameCount++
                        logIme(
                            "imeFrame sequence=$imeAnimationSequence index=$imeAnimationFrameCount " +
                                "elapsedFromStartMs=$elapsedFromStartMs durationMs=$durationMs slowFrame=$slowFrame " +
                                "slowFrameCount=$imeAnimationSlowFrameCount",
                        )
                    } else {
                        logIme(
                            "imeFrame sequence=$imeAnimationSequence index=$imeAnimationFrameCount " +
                                "elapsedFromStartMs=$elapsedFromStartMs durationMs=-1 slowFrame=false slowFrameCount=0",
                        )
                    }
                    lastImeFrameNanos = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }

        private val composeImeFrameCallback =
            object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (!composeImeTraceActive) return
                    composeImeFrameCount++
                    if (composeImeLastFrameNanos != 0L) {
                        val frameGapMs = (frameTimeNanos - composeImeLastFrameNanos) / 1_000_000f
                        composeImeMaxFrameGapMs = maxOf(composeImeMaxFrameGapMs, frameGapMs)
                        if (frameGapMs > 24f) composeImeSlowFrameOver24Count++
                        if (frameGapMs > 32f) composeImeSlowFrameOver32Count++
                        if (frameGapMs > 24f) {
                            logIme(
                                "imeVisualSlowFrame sequence=$composeImeTraceSequence " +
                                    "frameIndex=$composeImeFrameCount gapMs=$frameGapMs " +
                                    "over24Count=$composeImeSlowFrameOver24Count over32Count=$composeImeSlowFrameOver32Count",
                            )
                        }
                    }
                    composeImeLastFrameNanos = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }

        private val composeImeFinishRunnable = Runnable { finishComposeImeTraceIfStable() }

        override var boundDocumentKey: String? = null
            private set

        private val titleWatcher =
            object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    if (!programmaticChange) titleChangedCallback?.invoke()
                }
            }

        private val contentWatcher =
            object : TextWatcher {
                private var changedText = ""

                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) {
                    changedText = s?.subSequence(start, start + count)?.toString().orEmpty()
                    if (!programmaticChange && !continuingList) {
                        val kind = when {
                            before == 0 && count > 0 -> "insert"
                            before > 0 && count == 0 -> "delete"
                            before > 0 && count > 0 -> "replace"
                            else -> "other"
                        }
                        logBetaDiagnostic("textChanged kind=$kind start=$start before=$before inserted=$count")
                    }
                }

                override fun afterTextChanged(s: Editable?) {
                    if (programmaticChange || continuingList) return
                    if (changedText.endsWith('\n')) continueMarkdownLine(s ?: return)
                    // minLines can keep the view bounds unchanged while the caret moves down.
                    if (imeBottom > 0 && contentEditText.hasFocus()) {
                        contentEditText.doOnPreDraw {
                            if (imeBottom > 0 && !contentEditText.hasSelection()) {
                                requestCursorRectangle("CONTENT_EDIT")
                            }
                        }
                    }
                    contentChangedCallback?.invoke()
                }
            }

        init {
            setBackgroundColor(AndroidColor.TRANSPARENT)
            clipToPadding = false
            titleEditText.diagnostic = ::recordEditTextDiagnostic
            contentEditText.diagnostic = ::recordEditTextDiagnostic

            scrollView.apply {
                isFillViewport = true
                clipToPadding = false
                isVerticalScrollBarEnabled = false
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                    if (scrollY != oldScrollY) {
                        recordComposeImeScroll(scrollY, oldScrollY)
                        logIme("scrollYChanged before=$oldScrollY after=$scrollY")
                    }
                    scrollChangedCallback?.invoke()
                }
            }
            editorColumn.apply {
                orientation = LinearLayout.VERTICAL
                clipToPadding = false
                setPadding(0, dp(6), 0, dp(24))
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            }
            titleEditText.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setBackgroundColor(AndroidColor.TRANSPARENT)
                setPadding(dp(BODY_INSET_DP), 0, dp(BODY_INSET_DP), dp(8))
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                addTextChangedListener(titleWatcher)
            }
            contentEditText.apply {
                gravity = Gravity.TOP or Gravity.START
                setBackgroundColor(AndroidColor.TRANSPARENT)
                setPadding(0, 0, 0, 0)
                minHeight = 0
                minLines = 12
                setSingleLine(false)
                setHorizontallyScrolling(false)
                isVerticalScrollBarEnabled = false
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                enableUndoRedo()
                doOnTextChanged { text, start, _, count ->
                    if (text is Spannable) paragraphs.changed(text, start, count)
                }
                addTextChangedListener(contentWatcher)
                setOnCanUndoRedoListener { _, _ -> undoRedoChangedCallback?.invoke() }
                onSelectionChangedListener = { start, end ->
                    updateInlineImagePreviewSelection()
                    val activeOffset =
                        when {
                            start != lastSelectionStart && end == lastSelectionEnd -> start
                            end != lastSelectionEnd && start == lastSelectionStart -> end
                            else -> end
                        }
                    lastSelectionStart = start
                    lastSelectionEnd = end
                    if (!programmaticChange) {
                        if (start != end) {
                            requestCursorRectangle(
                                source = "SELECTION_CHANGED",
                                offset = activeOffset,
                                edgePaddingPx = dp(8),
                            )
                        }
                        selectionChangedCallback?.invoke(start, end)
                    }
                }
            }
            contentEditText.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (imeBottom > 0) requestCursorRectangle("CONTENT_LAYOUT")
            }
            val interactionListener =
                View.OnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                        userInteractionCallback?.invoke()
                    }
                    false
                }
            titleEditText.setOnTouchListener(interactionListener)
            contentEditText.setOnTouchListener(interactionListener)
            scrollView.setOnTouchListener(interactionListener)
            editorColumn.addView(titleEditText)
            editorColumn.addView(contentEditText)
            scrollView.addView(editorColumn)
            addView(scrollView)

            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                val size = "${right - left}x${bottom - top}"
                if (size != lastRootSize) {
                    lastRootSize = size
                    logIme("rootSizeChanged size=$size")
                }
            }
            scrollView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                val size = "${right - left}x${bottom - top}"
                if (size != lastScrollSize) {
                    lastScrollSize = size
                    logIme("scrollViewSizeChanged size=$size scrollY=${scrollView.scrollY}")
                }
            }
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val bottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                val wasVisible = imeVisibleOrAnimating
                imeBottom = bottom
                imeVisibleOrAnimating = bottom > 0 || imeVisibleOrAnimating
                if (!wasVisible && bottom > 0) logIme("imeFirstVisible imeBottom=$bottom")
                logIme("imeInsetProgress source=apply imeBottom=$bottom")
                insets
            }
            ViewCompat.setWindowInsetsAnimationCallback(
                this,
                object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                            imeAnimationSequence++
                            imeAnimationStartNanos = SystemClock.elapsedRealtimeNanos()
                            imeAnimationFrameCount = 0
                            imeAnimationProgressCount = 0
                            imeAnimationSlowFrameCount = 0
                            imeVisibleOrAnimating = true
                            imeFrameTracing = true
                            lastImeFrameNanos = 0L
                            Choreographer.getInstance().postFrameCallback(imeFrameCallback)
                            logIme(
                                "imeAnimationStart sequence=$imeAnimationSequence imeBottom=$imeBottom",
                            )
                        }
                    }

                    override fun onProgress(
                        insets: WindowInsetsCompat,
                        runningAnimations: MutableList<WindowInsetsAnimationCompat>,
                    ): WindowInsetsCompat {
                        if (runningAnimations.any { it.typeMask and WindowInsetsCompat.Type.ime() != 0 }) {
                            imeAnimationProgressCount++
                            imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                            logIme(
                                "imeInsetProgress source=animation sequence=$imeAnimationSequence " +
                                    "progressIndex=$imeAnimationProgressCount imeBottom=$imeBottom",
                            )
                        }
                        return insets
                    }

                    override fun onEnd(animation: WindowInsetsAnimationCompat) {
                        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
                            imeVisibleOrAnimating = imeBottom > 0
                            imeFrameTracing = false
                            Choreographer.getInstance().removeFrameCallback(imeFrameCallback)
                            val animationDurationMs =
                                if (imeAnimationStartNanos == 0L) -1f else
                                    (SystemClock.elapsedRealtimeNanos() - imeAnimationStartNanos) / 1_000_000f
                            logIme(
                                "imeStable sequence=$imeAnimationSequence imeBottom=$imeBottom " +
                                    "visible=$imeVisibleOrAnimating durationMs=$animationDurationMs " +
                                    "progressCount=$imeAnimationProgressCount frameCount=$imeAnimationFrameCount " +
                                    "slowFrameCount=$imeAnimationSlowFrameCount",
                            )
                        }
                    }
                },
            )
            logBetaDiagnostic("init")
        }

        fun configureUserPerf(
            session: EditorOpenSession?,
            openStartRealtimeMs: Long?,
            sizeTier: String,
            onFrameCommitted: (Long) -> Unit,
        ) {
            openSession = session
            frameCommittedCallback = onFrameCommitted
            userPerfOpenStartRealtimeMs = openStartRealtimeMs
            userPerfSizeTier = sizeTier
        }

        fun recordAndroidViewUpdate() {
            androidViewUpdateCount++
            logIme("androidViewUpdate")
        }

        fun updateComposeImeBottom(bottom: Int) {
            recordComposeImeBottom(bottom)
            if (imeBottom == bottom && scrollView.paddingBottom == bottom) return
            imeBottom = bottom
            imeVisibleOrAnimating = bottom > 0
            scrollView.setPadding(
                scrollView.paddingLeft,
                scrollView.paddingTop,
                scrollView.paddingRight,
                bottom,
            )
            if (bottom <= 0 || !contentEditText.hasFocus()) return
            requestCursorRectangle("RECTANGLE_REQUEST")
        }

        private fun recordComposeImeBottom(bottom: Int) {
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            val previousBottom = composeImeLastBottom
            if (bottom <= 0) {
                if (previousBottom > 0 && composeImeTraceActive) finishComposeImeTrace("hide")
                composeImeLastBottom = 0
                return
            }
            if (previousBottom <= 0) {
                composeImeTraceActive = true
                composeImeTraceSequence++
                composeImeFirstVisibleNanos = nowNanos
                composeImeLastProgressNanos = 0L
                composeImeProgressCount = 0
                composeImeFrameCount = 0
                composeImeLastFrameNanos = 0L
                composeImeSlowFrameOver24Count = 0
                composeImeSlowFrameOver32Count = 0
                composeImeMaxFrameGapMs = 0f
                composeImeMaxProgressGapMs = 0f
                composeImeScrollEventCount = 0
                composeImeScrollStartNanos = 0L
                composeImeScrollLastNanos = 0L
                composeImeScrollStartY = scrollView.scrollY
                composeImeScrollEndY = scrollView.scrollY
                composeImeMaxScrollStepPx = 0
                composeImeMaxScrollGapMs = 0f
                lastImeFrameNanos = 0L
                Choreographer.getInstance().postFrameCallback(composeImeFrameCallback)
                logIme(
                    "imeVisualStart source=compose sequence=$composeImeTraceSequence " +
                        "firstBottom=$bottom initialScrollY=${scrollView.scrollY}",
                )
            }
            if (composeImeTraceActive && bottom != previousBottom) {
                composeImeProgressCount++
                val progressGapMs =
                    if (composeImeLastProgressNanos == 0L) 0f
                    else (nowNanos - composeImeLastProgressNanos) / 1_000_000f
                composeImeMaxProgressGapMs = maxOf(composeImeMaxProgressGapMs, progressGapMs)
                composeImeLastProgressNanos = nowNanos
                logIme(
                    "imeVisualProgress source=compose sequence=$composeImeTraceSequence " +
                        "index=$composeImeProgressCount bottom=$bottom progressGapMs=$progressGapMs",
                )
            }
            composeImeLastBottom = bottom
            removeCallbacks(composeImeFinishRunnable)
            postDelayed(composeImeFinishRunnable, 180L)
        }

        private fun recordComposeImeScroll(
            scrollY: Int,
            oldScrollY: Int,
        ) {
            if (!composeImeTraceActive) return
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            composeImeScrollEventCount++
            if (composeImeScrollStartNanos == 0L) {
                composeImeScrollStartNanos = nowNanos
                composeImeScrollStartY = oldScrollY
            } else {
                val gapMs = (nowNanos - composeImeScrollLastNanos) / 1_000_000f
                composeImeMaxScrollGapMs = maxOf(composeImeMaxScrollGapMs, gapMs)
            }
            composeImeScrollLastNanos = nowNanos
            composeImeScrollEndY = scrollY
            composeImeMaxScrollStepPx = maxOf(composeImeMaxScrollStepPx, kotlin.math.abs(scrollY - oldScrollY))
            logIme(
                "cursorRevealStep source=compose-ime sequence=$composeImeTraceSequence " +
                    "index=$composeImeScrollEventCount before=$oldScrollY after=$scrollY",
            )
        }

        private fun finishComposeImeTraceIfStable() {
            if (!composeImeTraceActive) return
            val remainingNanos = 180_000_000L - (SystemClock.elapsedRealtimeNanos() - composeImeLastProgressNanos)
            if (remainingNanos > 0) {
                postDelayed(composeImeFinishRunnable, (remainingNanos / 1_000_000L).coerceAtLeast(16L))
                return
            }
            finishComposeImeTrace("show")
        }

        private fun finishComposeImeTrace(direction: String) {
            if (!composeImeTraceActive) return
            composeImeTraceActive = false
            removeCallbacks(composeImeFinishRunnable)
            Choreographer.getInstance().removeFrameCallback(composeImeFrameCallback)
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            val animationMs =
                if (composeImeLastProgressNanos == 0L) 0f
                else (composeImeLastProgressNanos - composeImeFirstVisibleNanos) / 1_000_000f
            val settledMs = (nowNanos - composeImeFirstVisibleNanos) / 1_000_000f
            val frameQuality =
                when {
                    composeImeFrameCount < 2 -> "insufficient_frames"
                    composeImeSlowFrameOver32Count > 0 -> "stutter_over_32ms"
                    composeImeSlowFrameOver24Count > 0 -> "frame_gap_over_24ms"
                    else -> "smooth_under_24ms"
                }
            val cursorQuality =
                when {
                    composeImeScrollEventCount == 0 -> "no_cursor_scroll"
                    composeImeMaxScrollGapMs > 32f -> "scroll_update_gap_over_32ms"
                    else -> "scroll_updates_continuous"
                }
            logIme(
                "imeVisualComplete source=compose direction=$direction sequence=$composeImeTraceSequence " +
                    "finalBottom=$composeImeLastBottom animationMs=$animationMs settledMs=$settledMs " +
                    "progressCount=$composeImeProgressCount maxProgressGapMs=$composeImeMaxProgressGapMs " +
                    "frameCount=$composeImeFrameCount maxFrameGapMs=$composeImeMaxFrameGapMs " +
                    "slowFrameOver24=$composeImeSlowFrameOver24Count slowFrameOver32=$composeImeSlowFrameOver32Count " +
                    "frameQuality=$frameQuality cursorScrollEvents=$composeImeScrollEventCount " +
                    "cursorScrollStartY=$composeImeScrollStartY cursorScrollEndY=$composeImeScrollEndY " +
                    "cursorScrollDeltaPx=${composeImeScrollEndY - composeImeScrollStartY} " +
                    "cursorScrollDurationMs=" +
                    (if (composeImeScrollStartNanos == 0L) "0 " else
                        "${(composeImeScrollLastNanos - composeImeScrollStartNanos) / 1_000_000f} ") +
                    "maxScrollStepPx=$composeImeMaxScrollStepPx maxScrollGapMs=$composeImeMaxScrollGapMs " +
                    "cursorQuality=$cursorQuality",
            )
        }

        internal fun debugCounters(): QuillpadDebugCounters =
            QuillpadDebugCounters(
                androidViewUpdates = androidViewUpdateCount,
                configureCalls = configureCount,
                configureApplied = configureAppliedCount,
                bindCalls = bindCount,
                fullTextSnapshots = fullTextSnapshotCount,
                revealScheduled = revealScheduledCount,
                revealExecuted = revealExecutedCount,
            )

        private fun recordEditTextDiagnostic(event: String) {
            when {
                event.startsWith("editTextMeasure role=content") -> {
                    measureCount++
                    currentTextGeneration?.let { generation ->
                        if (contentLength() == generation.contentLength && measuredGenerationSequence != generation.sequence) {
                            measuredGenerationSequence = generation.sequence
                            logUserStage("newTextMeasureDone", generation)
                            logBetaDiagnostic("textMeasure")
                        }
                    }
                }
                event.startsWith("editTextLayout role=content") -> {
                    layoutCount++
                    if (com.kangle.kardleaf.BuildConfig.DEBUG && android.util.Log.isLoggable("KLTypography", android.util.Log.DEBUG)) {
                        traceLayout()
                    }
                    currentTextGeneration?.let { generation ->
                        if (
                            contentLength() == generation.contentLength &&
                            measuredGenerationSequence == generation.sequence &&
                            laidOutGenerationSequence != generation.sequence
                        ) {
                            laidOutGenerationSequence = generation.sequence
                            logUserStage("newTextLayoutDone", generation)
                            logBetaDiagnostic("textLayout")
                        }
                    }
                }
            }
            logIme(event)
        }

        private fun traceLayout() {
            val style = appliedConfig?.typography ?: return
            val edit = contentEditText
            val layout = edit.layout ?: return
            val top = scrollView.scrollY - edit.top - edit.totalPaddingTop
            val start = layout.getLineForVertical(top)
            val end = layout.getLineForVertical(top + scrollView.height)
            val bounds = (start..minOf(end, start + 39)).joinToString { line ->
                val left = layout.getLineLeft(line)
                val right = layout.getLineRight(line)
                val flag = if (left < 0 || right > layout.width) "!" else ""
                "$flag$line[${layout.getLineStart(line)},${layout.getLineEnd(line)})=$left..$right"
            }
            android.util.Log.d("KLTypography", "Beta #$layoutCount t=${SystemClock.uptimeMillis()} " +
                "view=${edit.width} body=${layout.width} padding=${edit.totalPaddingLeft},${edit.totalPaddingRight} " +
                "scroll=${edit.scrollX},${scrollView.scrollY} font=${style.familyKind} size=${style.config.sizeSp}sp/${edit.textSize}px " +
                "scale=${style.fontScale} height=${edit.lineSpacingMultiplier} add=${edit.lineSpacingExtra} " +
                "paragraph=${style.config.paragraphDp}dp em=${edit.letterSpacing} fm=${edit.paint.fontMetricsInt} lines=$bounds")
        }

        private fun logBetaDiagnostic(
            event: String,
            spanType: String = "QuillpadInlineImageLineHeightSpan",
            spanCount: Int = contentEditText.inlineImageSpanCount(),
        ) {
            if (!KardLeafLog.isEnabled(BETA_EDITOR_DIAGNOSTIC)) return
            val text = contentEditText.text?.toString().orEmpty()
            val generation = currentTextGeneration
            val config = appliedConfig
            val layout = contentEditText.layout
            KardLeafLog.d(
                BETA_EDITOR_DIAGNOSTIC,
                "event=$event editor=${System.identityHashCode(this)} " +
                    "documentGeneration=${openSession?.contentGeneration ?: -1} " +
                    "textGeneration=${generation?.sessionId ?: -1}.${generation?.sequence ?: -1} " +
                    "textLen=${text.length} textHash=${text.hashCode()} " +
                    "fontSizeSp=${config?.typography?.config?.sizeSp ?: -1f} font=${config?.typography?.familyKind ?: "unknown"} " +
                    "lineHeightMultiplier=${contentEditText.lineSpacingMultiplier} lineSpacingExtraPx=${contentEditText.lineSpacingExtra} " +
                    "letterSpacingSp=${config?.typography?.config?.letterSp ?: -1f} letterSpacingEm=${contentEditText.letterSpacing} " +
                    "textScaleX=${contentEditText.paint.textScaleX} includeFontPadding=${contentEditText.includeFontPadding} " +
                    "breakStrategy=${contentEditText.breakStrategy} hyphenationFrequency=${contentEditText.hyphenationFrequency} " +
                    "viewWidth=${contentEditText.width} measuredHeight=${contentEditText.measuredHeight} " +
                    "lineCount=${layout?.lineCount ?: -1} layoutHeight=${layout?.height ?: -1} " +
                    "spanType=$spanType spanCount=$spanCount",
            )
        }

        private fun logIme(event: String) {
            val selection =
                if (contentEditText.selectionStart >= 0) {
                    "${contentEditText.selectionStart}:${contentEditText.selectionEnd}"
                } else {
                    "-1:-1"
                }
            KardLeafLog.d(
                QUILLPAD_IME_TAG,
                "$event contentLen=${contentLength()} selection=$selection measureCount=$measureCount layoutCount=$layoutCount " +
                    "updateCount=$androidViewUpdateCount configureCount=$configureCount bindCount=$bindCount " +
                    "scrollY=${scrollView.scrollY} imeBottom=$imeBottom " +
                    (openSession?.trace(contentLength()) ?: "sessionId=-1 documentKey=${boundDocumentKey?.hashCode()} thread=${Thread.currentThread().name}"),
            )
        }

        private fun logUserStage(
            stage: String,
            generation: TextGeneration,
        ) {
            val session = openSession
            val sessionTrace =
                session?.trace(generation.contentLength)
                    ?: "sessionId=${generation.sessionId} documentKey=${generation.documentKey.hashCode()} elapsed=-1ms"
            KardLeafLog.d(
                QUILLPAD_PERF_TAG,
                "editorOpen $stage ${generation.trace} $sessionTrace",
            )
        }

        fun configure(
            titleHint: String,
            contentHint: String,
            textColor: Int,
            hintColor: Int,
            titleTextSizeSp: Float,
            typography: ResolvedTypography,
            showTitle: Boolean,
            currentFolder: String = "",
            inlineImagePreviewEnabled: Boolean = true,
            readOnly: Boolean,
            onTitleChanged: () -> Unit,
            onContentChanged: () -> Unit,
            onSelectionChanged: (Int, Int) -> Unit,
            onUndoRedoChanged: () -> Unit,
            onUserInteraction: () -> Unit,
            onFastScrollSourceScrolled: () -> Unit,
            onInlineImageClicked: (String) -> Unit = {},
        ) {
            configureCount++
            titleChangedCallback = onTitleChanged
            contentChangedCallback = onContentChanged
            selectionChangedCallback = onSelectionChanged
            undoRedoChangedCallback = onUndoRedoChanged
            userInteractionCallback = onUserInteraction
            scrollChangedCallback = onFastScrollSourceScrolled
            contentEditText.configureInlineImagePreview(
                enabled = inlineImagePreviewEnabled && !readOnly,
                currentFolder = currentFolder,
                lineSpacingMultiplier = typography.config.height,
                onClick = onInlineImageClicked,
            )
            val config =
                QuillpadEditorConfig(
                    titleHint = titleHint,
                    contentHint = contentHint,
                    textColor = textColor,
                    hintColor = hintColor,
                    titleTextSizeSp = titleTextSizeSp,
                    typography = typography,
                    showTitle = showTitle,
                    currentFolder = currentFolder,
                    inlineImagePreviewEnabled = inlineImagePreviewEnabled,
                    readOnly = readOnly,
                )
            if (appliedConfig == config) {
                logIme("configure skipped=same")
                return
            }
            val typographyChanged = appliedConfig?.typography != typography
            if (typographyChanged && appliedConfig != null) preserveReadingPosition()
            appliedConfig = config
            configureAppliedCount++
            logIme("configure applied=true")
            titleEditText.apply {
                hint = titleHint
                setTextColor(textColor)
                setHintTextColor(hintColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, titleTextSizeSp)
                visibility = if (showTitle) View.VISIBLE else View.GONE
                isFocusable = !readOnly
                isFocusableInTouchMode = !readOnly
                isCursorVisible = !readOnly
                showSoftInputOnFocus = !readOnly
            }
            contentEditText.apply {
                hint = contentHint
                setTextColor(textColor)
                setHintTextColor(hintColor)
                if (typographyChanged) {
                    applyTypography(typography)
                    paragraphs.configure(text, typography)
                }
                isFocusable = !readOnly
                isFocusableInTouchMode = !readOnly
                isCursorVisible = !readOnly
                showSoftInputOnFocus = !readOnly
            }
            if (typographyChanged) logBetaDiagnostic("typographyChanged")
        }

        fun bindDocument(
            documentKey: String,
            initialTitle: String,
            initialContent: String,
            preferredSnapshot: KardLeafEditorSnapshot,
        ) {
            bindCount++
            logIme("bindDocument start incomingKey=${documentKey.hashCode()} incomingLen=${initialContent.length}")
            contentEditText.bindInlineImagePreviewDocument(documentKey)
            val differentDocument = boundDocumentKey != documentKey
            val incomingChanged = loadedTitle != initialTitle || loadedContent != initialContent
            if (!differentDocument && !incomingChanged) {
                logIme("bindDocument skipped=same")
                return
            }
            logBetaDiagnostic(
                "bindDocument keyHash=${documentKey.hashCode()} incomingLen=${initialContent.length} " +
                    "incomingHash=${initialContent.hashCode()}",
            )
            if (boundDocumentKey == null) {
                boundDocumentKey = documentKey
                setInitialSnapshot(preferredSnapshot.title, preferredSnapshot.content, preferredSnapshot.selection)
                loadedTitle = initialTitle
                loadedContent = initialContent
                return
            }
            if (differentDocument) {
                boundDocumentKey = documentKey
                setInitialSnapshot(preferredSnapshot.title, preferredSnapshot.content, preferredSnapshot.selection)
                loadedTitle = initialTitle
                loadedContent = initialContent
                return
            }
            fullTextSnapshotCount++
            logIme("fullTextSnapshot reason=incomingChanged")
            val currentTitle = getTitleString()
            val currentContent = getContentString()
            val safeToReload = currentTitle == loadedTitle && currentContent == loadedContent
            val missingInitialText =
                (currentTitle.isEmpty() && initialTitle.isNotEmpty()) ||
                    (currentContent.isEmpty() && initialContent.isNotEmpty())
            if (safeToReload || missingInitialText) {
                setInitialSnapshot(initialTitle, initialContent, getContentSelection())
            }
            boundDocumentKey = documentKey
            loadedTitle = initialTitle
            loadedContent = initialContent
        }

        fun setInitialViewportAnchor(anchor: EditorViewportAnchor?) {
            initialViewportAnchor = anchor
        }

        private fun setInitialSnapshot(
            title: String,
            content: String,
            selection: TextRange,
        ) {
            val sessionId = openSession?.sessionId ?: 0L
            val generation = TextGeneration(++textGenerationSequence, sessionId, boundDocumentKey.orEmpty(), content.length)
            currentTextGeneration = generation
            measuredGenerationSequence = -1L
            laidOutGenerationSequence = -1L
            preDrawGenerationSequence = -1L
            committedGenerationSequence = -1L
            logUserStage("setTextStart", generation)
            val startedAt = SystemClock.elapsedRealtimeNanos()
            programmaticChange = true
            try {
                titleEditText.withoutTextWatchers { setText(title) }
                contentEditText.withoutTextWatchers { setText(content) }
                paragraphs.changed(contentEditText.text, 0, content.length)
                val start = selection.start.coerceIn(0, content.length)
                val end = selection.end.coerceIn(0, content.length)
                contentEditText.setSelection(start, end)
                contentEditText.clearHistory()
            } finally {
                programmaticChange = false
            }
            contentEditText.refreshInlineImagePreview()
            val durationUs = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000
            KardLeafLog.d(
                QUILLPAD_PERF_TAG,
                "editorOpen setTextDone durationUs=$durationUs ${generation.trace} " +
                    (openSession?.trace(content.length) ?: "sessionId=$sessionId documentKey=${boundDocumentKey?.hashCode()} elapsed=-1ms"),
            )
            logBetaDiagnostic("setInitialSnapshot")
            scheduleCurrentTextPreDraw(generation)
        }

        private fun scheduleCurrentTextPreDraw(generation: TextGeneration) {
            pendingPreDrawListener?.let { listener ->
                if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(listener)
            }
            val listener =
                object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (
                            currentTextGeneration != generation ||
                            measuredGenerationSequence != generation.sequence ||
                            laidOutGenerationSequence != generation.sequence ||
                            contentLength() != generation.contentLength
                        ) {
                            return true
                        }
                        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
                        pendingPreDrawListener = null
                        preDrawGenerationSequence = generation.sequence
                        restoreInitialViewportAnchor()
                        logUserStage("newTextPreDraw", generation)
                        registerCurrentFrameCommit(generation)
                        return true
                    }
                }
            pendingPreDrawListener = listener
            viewTreeObserver.addOnPreDrawListener(listener)
            requestLayout()
            invalidate()
        }

        private fun restoreInitialViewportAnchor() {
            val anchor = initialViewportAnchor ?: return
            val layout = contentEditText.layout ?: return
            val before = scrollView.scrollY
            val max = maxScrollY()
            val target =
                when (anchor.edge) {
                    EditorViewportEdge.START -> 0
                    EditorViewportEdge.END -> max
                    EditorViewportEdge.CENTER -> {
                        val offset = anchor.offset.coerceIn(0, contentLength())
                        val line = layout.getLineForOffset(offset)
                        val anchorY = contentEditText.top + contentEditText.totalPaddingTop + layout.getLineTop(line)
                        (anchorY - scrollView.height * anchor.viewportFraction.coerceIn(0f, 1f)).roundToInt()
                            .coerceIn(0, max)
                    }
                }
            scrollView.scrollTo(0, target)
            initialViewportAnchor = null
            logIme(
                "initialViewportRestored offset=${anchor.offset} edge=${anchor.edge} " +
                    "viewportFraction=${anchor.viewportFraction} layoutReady=true scrollBefore=$before " +
                    "scrollTarget=$target scrollAfter=${scrollView.scrollY} maxScrollY=$max " +
                    "editorHeight=${contentEditText.height} viewportHeight=${scrollView.height} " +
                    "focused=${contentEditText.hasFocus()} imeVisible=$imeVisibleOrAnimating",
            )
        }

        private fun registerCurrentFrameCommit(generation: TextGeneration) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                viewTreeObserver.registerFrameCommitCallback { markCurrentFrameCommitted(generation, "frameCommitCallback") }
            } else {
                Choreographer.getInstance().postFrameCallback {
                    postOnAnimation { markCurrentFrameCommitted(generation, "twoFrameFallback") }
                }
            }
        }

        private fun markCurrentFrameCommitted(
            generation: TextGeneration,
            source: String,
        ) {
            if (
                currentTextGeneration != generation ||
                preDrawGenerationSequence != generation.sequence ||
                committedGenerationSequence == generation.sequence ||
                contentLength() != generation.contentLength
            ) {
                return
            }
            committedGenerationSequence = generation.sequence
            logUserStage("frameCommitted source=$source", generation)
            val session = openSession
            KardLeafLog.d(
                QUILLPAD_PERF_TAG,
                "kernel bodyFirstVisible stage=frameCommitted source=$source ${generation.trace} " +
                    (session?.trace(generation.contentLength) ?: "sessionId=${generation.sessionId} elapsed=-1ms"),
            )
            KardLeafLog.d(
                USER_PERF_TAG,
                "editorOpen bodyRendered stage=frameCommitted engine=QUILLPAD mode=quillpadStyle ${generation.trace} " +
                    (session?.trace(generation.contentLength) ?: "sessionId=${generation.sessionId} elapsed=-1ms"),
            )
            if (session != null && generation.sessionId == session.sessionId) frameCommittedCallback?.invoke(session.sessionId)
        }

        private fun continueMarkdownLine(editable: Editable) {
            val cursor = contentEditText.selectionStart
            if (cursor <= 0) return
            val previousLineEnd = cursor - 1
            val previousLineStart = editable.lastIndexOf('\n', previousLineEnd - 1).let { if (it < 0) 0 else it + 1 }
            val previousLine = editable.substring(previousLineStart, previousLineEnd)
            val prefix = quillpadNextLinePrefix(previousLine) ?: return
            continuingList = true
            try {
                if (quillpadShouldEndList(previousLine)) {
                    editable.delete(previousLineStart, cursor)
                } else {
                    editable.insert(cursor, prefix)
                }
            } finally {
                continuingList = false
            }
        }

        private inline fun withProgrammaticContentChange(block: () -> Unit) {
            val wasProgrammatic = programmaticChange
            programmaticChange = true
            try {
                block()
            } finally {
                programmaticChange = wasProgrammatic
            }
        }

        private fun requestCursorRectangle(
            source: String,
            offset: Int = contentEditText.selectionEnd,
            edgePaddingPx: Int = 0,
        ) {
            val startedAt = SystemClock.elapsedRealtimeNanos()
            if (!contentEditText.hasFocus()) {
                logIme("requestRectangleOnScreen skipped=focus source=$source")
                return
            }
            val layout = contentEditText.layout ?: run {
                logIme("cursorRevealSkipped reason=layout source=$source")
                return
            }
            val safeOffset = offset.coerceIn(0, contentLength())
            val line = layout.getLineForOffset(safeOffset)
            revealScheduledCount++
            val rect =
                Rect(
                    0,
                    contentEditText.totalPaddingTop + layout.getLineTop(line),
                    contentEditText.width,
                    contentEditText.totalPaddingTop + layout.getLineBottom(line),
                )
            val before = scrollView.scrollY
            val cursorTop = contentEditText.top + rect.top
            val cursorBottom = contentEditText.top + rect.bottom
            val visibleTop = scrollView.scrollY
            val visibleBottom = visibleTop + scrollView.height - imeBottom - edgePaddingPx
            val maxScrollY = maxScrollY()
            val targetScrollY =
                when {
                    cursorBottom > visibleBottom -> visibleTop + cursorBottom - visibleBottom
                    cursorTop < visibleTop -> cursorTop
                    else -> visibleTop
                }.coerceIn(0, maxScrollY)
            if (targetScrollY != visibleTop) {
                scrollView.scrollTo(0, targetScrollY)
                revealExecutedCount++
            }
            logIme(
                "requestRectangleOnScreen source=$source requested=${targetScrollY != visibleTop} scrollBefore=$before " +
                    "scrollAfter=${scrollView.scrollY} cursorTop=${rect.top} cursorBottom=${rect.bottom} " +
                    "line=$line lineCount=${layout.lineCount} visibleTop=$visibleTop visibleBottom=$visibleBottom " +
                    "maxScrollY=$maxScrollY imeSequence=$imeAnimationSequence " +
                    "imeAnimating=$imeFrameTracing durationUs=${(SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000}",
            )
        }

        override fun getTitleString(): String = titleEditText.text?.toString().orEmpty()

        override fun getContentString(): String = contentEditText.text?.toString().orEmpty()

        override fun contentLength(): Int = contentEditText.length()

        override fun getContentSelection(): TextRange {
            val length = contentLength()
            return TextRange(
                contentEditText.selectionStart.coerceIn(0, length),
                contentEditText.selectionEnd.coerceIn(0, length),
            )
        }

        override fun getFastScrollMetrics(): EditorFastScrollMetrics {
            val max = maxScrollY()
            if (scrollView.height <= 0 || max <= 0) return EditorFastScrollMetrics()
            return EditorFastScrollMetrics(
                canScroll = true,
                ratio = (scrollView.scrollY.toFloat() / max).coerceIn(0f, 1f),
                thumbFraction = (scrollView.height.toFloat() / (scrollView.height + max)).coerceIn(0f, 1f),
            )
        }

        override fun fastScrollToRatio(ratio: Float) {
            val max = maxScrollY()
            scrollView.scrollTo(0, (ratio.coerceIn(0f, 1f) * max).roundToInt())
        }

        override fun shouldReserveContentTouchForEditing(
            windowX: Float,
            windowY: Float,
            radiusPx: Float,
        ): Boolean {
            val location = IntArray(2)
            contentEditText.getLocationInWindow(location)
            val localX = windowX - location[0]
            val localY = windowY - location[1]
            if (localX !in -radiusPx..(contentEditText.width + radiusPx) ||
                localY !in -radiusPx..(contentEditText.height + radiusPx)
            ) {
                return false
            }
            val selection = getContentSelection()
            if (selection.start != selection.end) return true
            val layout = contentEditText.layout ?: return true
            val line = layout.getLineForOffset(selection.end)
            val cursorX = location[0] + contentEditText.totalPaddingLeft + layout.getPrimaryHorizontal(selection.end)
            val cursorY =
                location[1] + contentEditText.totalPaddingTop +
                    (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
            return abs(windowX - cursorX) <= radiusPx && abs(windowY - cursorY) <= radiusPx
        }

        override fun insertAtContentCursor(
            prefix: String,
            suffix: String,
        ) {
            val selection = getContentSelection()
            val start = minOf(selection.start, selection.end)
            val end = maxOf(selection.start, selection.end)
            val selected = contentEditText.text?.substring(start, end).orEmpty()
            contentEditText.text?.replace(start, end, prefix + selected + suffix)
            contentEditText.setSelection(start + prefix.length + selected.length)
        }

        override fun replaceContentSelection(insertion: String) {
            val selection = getContentSelection()
            val start = minOf(selection.start, selection.end)
            val end = maxOf(selection.start, selection.end)
            val replacedLength = end - start
            withProgrammaticContentChange {
                contentEditText.text?.replace(start, end, insertion)
            }
            contentEditText.setSelection(start + insertion.length)
            logBetaDiagnostic(
                "replaceSelection start=$start before=$replacedLength inserted=${insertion.length}",
            )
        }

        override fun replaceContent(
            newText: String,
            selection: TextRange?,
        ) {
            val previousLength = contentEditText.length()
            withProgrammaticContentChange {
                contentEditText.text?.replace(0, contentEditText.length(), newText)
            }
            val target = selection ?: TextRange(newText.length)
            setContentSelection(target.start, target.end)
            logBetaDiagnostic(
                "batchReplace start=0 before=$previousLength inserted=${newText.length}",
            )
        }

        override fun setContentSelection(
            start: Int,
            end: Int,
        ) {
            val length = contentLength()
            contentEditText.setSelection(start.coerceIn(0, length), end.coerceIn(0, length))
        }

        override fun focusContent() {
            logIme("requestFocusStart role=content")
            if (!contentEditText.requestFocus()) {
                logIme("requestFocusDone role=content focused=false")
                return
            }
            logIme("requestFocusDone role=content focused=true")
            contentEditText.post {
                val shown =
                    context.getSystemService<InputMethodManager>()
                        ?.showSoftInput(contentEditText, InputMethodManager.SHOW_IMPLICIT) == true
                logIme("showSoftInput requested=true accepted=$shown")
                requestCursorRectangle("RECTANGLE_REQUEST_FOCUS")
            }
        }

        override fun scrollContentOffsetToVisible(offset: Int) {
            contentEditText.post {
                val layout = contentEditText.layout ?: return@post
                val line = layout.getLineForOffset(offset.coerceIn(0, contentLength()))
                val target = contentEditText.top + layout.getLineTop(line) - height / 4
                scrollView.smoothScrollTo(0, target.coerceAtLeast(0))
            }
        }

        override fun scrollToProgress(progress: Float) = fastScrollToRatio(progress)

        override fun highlightContentSearch(
            query: String,
            currentStart: Int,
            useRegex: Boolean,
            matchCase: Boolean,
        ): Int {
            clearContentSearchHighlights()
            if (query.isEmpty()) return 0
            val editable = contentEditText.text ?: return 0
            val result = buildNoteSearchMatches(editable.toString(), query, useRegex, matchCase)
            if (result.errorMessage != null) return 0

            result.matches.forEach { match ->
                val isCurrent = match.start == currentStart
                val span = QuillpadSearchHighlightSpan(
                    if (isCurrent) SEARCH_CURRENT_HIGHLIGHT_COLOR else SEARCH_HIGHLIGHT_COLOR,
                )
                editable.setSpan(
                    span,
                    match.start,
                    match.end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            if (result.matches.isNotEmpty()) {
                logBetaDiagnostic(
                    "spanAdd type=QuillpadSearchHighlightSpan",
                    "QuillpadSearchHighlightSpan",
                    result.matches.size,
                )
            }
            contentEditText.invalidate()
            return result.matches.size
        }

        override fun clearContentSearchHighlights() {
            val editable = contentEditText.text ?: return
            val spans = editable.getSpans(0, editable.length, QuillpadSearchHighlightSpan::class.java)
            spans.forEach(editable::removeSpan)
            if (spans.isNotEmpty()) {
                logBetaDiagnostic(
                    "spanRemove type=QuillpadSearchHighlightSpan removed=${spans.size}",
                    "QuillpadSearchHighlightSpan",
                    0,
                )
            }
            contentEditText.invalidate()
        }

        override fun undoContent() = contentEditText.undo()

        override fun redoContent() = contentEditText.redo()

        override fun canUndoContent(): Boolean = contentEditText.canUndo()

        override fun canRedoContent(): Boolean = contentEditText.canRedo()

        override fun clearContentHistory() = contentEditText.clearHistory()

        override fun refreshContentInlineImagePreviews() = contentEditText.refreshInlineImagePreview()

        override fun executeCommand(
            command: String,
            args: List<Any>,
        ): Boolean {
            when (command) {
                "toggleHeading" -> contentEditText.setHeadingLevel((args.firstOrNull() as? Number)?.toInt() ?: 1)
                "toggleBold" -> contentEditText.insertMarkdown(MarkdownSpan.BOLD)
                "toggleItalic" -> contentEditText.insertMarkdown(MarkdownSpan.ITALICS)
                "toggleUnderline" -> contentEditText.insertUnderline()
                "toggleStrike" -> contentEditText.insertMarkdown(MarkdownSpan.STRIKETHROUGH)
                "toggleHighlight" -> contentEditText.insertMarkdown(MarkdownSpan.HIGHLIGHT)
                "toggleCode" -> contentEditText.insertMarkdown(MarkdownSpan.CODE)
                "toggleBlockquote" -> contentEditText.insertMarkdown(MarkdownSpan.QUOTE)
                "insertHorizontalRule" -> contentEditText.insertDivider()
                "insertCodeBlock" -> contentEditText.insertCodeBlock()
                "toggleUnorderedList" -> contentEditText.toggleBulletCurrentLine()
                "toggleOrderedList" -> contentEditText.toggleOrderedCurrentLine()
                "toggleCheckList" -> contentEditText.toggleChecklistCurrentLine()
                "indent" -> contentEditText.indentCurrentLine()
                "outdent" -> contentEditText.outdentCurrentLine()
                "selectRange" ->
                    setContentSelection(
                        (args.getOrNull(0) as? Number)?.toInt() ?: return false,
                        (args.getOrNull(1) as? Number)?.toInt() ?: return false,
                    )
                else -> return false
            }
            return true
        }

        override fun dispose(clearText: Boolean) {
            titleChangedCallback = null
            contentChangedCallback = null
            selectionChangedCallback = null
            undoRedoChangedCallback = null
            userInteractionCallback = null
            scrollChangedCallback = null
            frameCommittedCallback = null
            imeFrameTracing = false
            Choreographer.getInstance().removeFrameCallback(imeFrameCallback)
            composeImeTraceActive = false
            Choreographer.getInstance().removeFrameCallback(composeImeFrameCallback)
            removeCallbacks(composeImeFinishRunnable)
            pendingPreDrawListener?.let { listener ->
                if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(listener)
            }
            pendingPreDrawListener = null
            contentEditText.onSelectionChangedListener = null
            contentEditText.releaseInlineImagePreview()
            if (clearText) {
                programmaticChange = true
                titleEditText.text?.clear()
                contentEditText.text?.clear()
                programmaticChange = false
            }
        }

        private fun hasEditorFocus(): Boolean = titleEditText.hasFocus() || contentEditText.hasFocus()

        private fun maxScrollY(): Int =
            ((scrollView.getChildAt(0)?.height ?: 0) + scrollView.paddingBottom - scrollView.height).coerceAtLeast(0)

        private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

        private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

        fun observePreviewHeight(onHeight: (Int) -> Unit) {
            contentEditText.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val layout = contentEditText.layout ?: return@addOnLayoutChangeListener
                onHeight(contentEditText.top + contentEditText.totalPaddingTop +
                    layout.getLineTop(minOf(5, layout.lineCount)))
            }
        }

        private fun preserveReadingPosition() {
            val layout = contentEditText.layout ?: return
            val scroll = scrollView.scrollY
            if (scroll <= 0 || pendingReflow || initialViewportAnchor != null) return
            val generation = currentTextGeneration
            val line = layout.getLineForVertical(scroll - contentEditText.top - contentEditText.totalPaddingTop)
            val offset = layout.getLineStart(line)
            val delta = scroll - layout.getLineTop(line)
            val atEnd = scroll == maxScrollY()
            pendingReflow = true
            doOnNextLayout {
                pendingReflow = false
                val updated = contentEditText.layout ?: return@doOnNextLayout
                if (generation != currentTextGeneration || initialViewportAnchor != null) return@doOnNextLayout
                val target = if (atEnd) maxScrollY() else updated.getLineTop(updated.getLineForOffset(offset.coerceAtMost(contentLength()))) + delta
                scrollView.scrollTo(0, target.coerceIn(0, maxScrollY()))
            }
        }

    }

@Composable
internal fun KardLeafQuillpadEditor(
    initialTitle: String,
    initialContent: String,
    documentKey: String,
    controller: KardLeafEditorController,
    onTitleChanged: () -> Unit,
    onContentChanged: () -> Unit,
    onUndoRedoChanged: () -> Unit,
    onUserInteraction: () -> Unit = {},
    onSearchSelectionChanged: () -> Unit = {},
    onFastScrollSourceScrolled: () -> Unit = {},
    onInlineImageClicked: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    titleHint: String = "",
    contentHint: String = "",
    textColor: Color,
    hintColor: Color,
    titleTextSize: TextUnit = 22.sp,
    typography: ResolvedTypography,
    active: Boolean = true,
    requestFocusToken: Int = 0,
    onFocusRequestHandled: (Int) -> Unit = {},
    initialSelection: TextRange? = null,
    initialViewportAnchor: EditorViewportAnchor? = null,
    showTitle: Boolean = true,
    currentFolder: String = "",
    inlineImagePreviewEnabled: Boolean = true,
    readOnly: Boolean = false,
    imeBottomPx: Int = 0,
    openSession: EditorOpenSession? = null,
    onFrameCommitted: (Long) -> Unit = {},
    userPerfOpenStartRealtimeMs: Long? = null,
    userPerfSizeTier: String = "unknown",
    onPreviewHeight: ((Int) -> Unit)? = null,
) {
    controller.acceptInitialSnapshot(documentKey, initialTitle, initialContent, initialSelection)
    val currentOnTitleChanged = rememberUpdatedState(onTitleChanged)
    val currentOnContentChanged = rememberUpdatedState(onContentChanged)
    val currentOnSearchSelectionChanged = rememberUpdatedState(onSearchSelectionChanged)
    val currentOnUndoRedoChanged = rememberUpdatedState(onUndoRedoChanged)
    val currentOnUserInteraction = rememberUpdatedState(onUserInteraction)
    val currentOnFastScrollSourceScrolled = rememberUpdatedState(onFastScrollSourceScrolled)
    val currentOnInlineImageClicked = rememberUpdatedState(onInlineImageClicked)
    val currentOnFrameCommitted = rememberUpdatedState(onFrameCommitted)
    val currentOnFocusRequestHandled = rememberUpdatedState(onFocusRequestHandled)
    val viewRef = remember { AtomicReference<KardLeafQuillpadEditorView?>(null) }
    val handledFocusToken = remember { AtomicInteger(-1) }

    DisposableEffect(controller) {
        onDispose { viewRef.getAndSet(null)?.let { controller.detach(it) } }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            val start = SystemClock.elapsedRealtime()
            KardLeafQuillpadEditorView(context).also { view ->
                viewRef.set(view)
                onPreviewHeight?.let(view::observePreviewHeight)
                view.setInitialViewportAnchor(initialViewportAnchor)
                KardLeafLog.d(
                    QUILLPAD_PERF_TAG,
                    "editorOpen androidViewCreated durationMs=${SystemClock.elapsedRealtime() - start} " +
                        (openSession?.trace(initialContent.length) ?: "sessionId=-1 documentKey=${documentKey.hashCode()}"),
                )
            }
        },
        update = { view ->
            viewRef.set(view)
            view.visibility = if (active) View.VISIBLE else View.INVISIBLE
            view.isEnabled = active
            view.importantForAccessibility =
                if (active) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (!active) view.clearFocus()
            val titleSize = if (titleTextSize == TextUnit.Unspecified) 22f else titleTextSize.value
            view.configureUserPerf(
                session = openSession,
                openStartRealtimeMs = userPerfOpenStartRealtimeMs,
                sizeTier = userPerfSizeTier,
                onFrameCommitted = { currentOnFrameCommitted.value(it) },
            )
            view.updateComposeImeBottom(imeBottomPx)
            view.recordAndroidViewUpdate()
            view.configure(
                titleHint = titleHint,
                contentHint = contentHint,
                textColor = textColor.toArgb(),
                hintColor = hintColor.toArgb(),
                titleTextSizeSp = titleSize,
                typography = typography,
                showTitle = showTitle,
                currentFolder = currentFolder,
                inlineImagePreviewEnabled = inlineImagePreviewEnabled,
                readOnly = readOnly,
                onTitleChanged = { currentOnTitleChanged.value() },
                onContentChanged = { currentOnContentChanged.value() },
                onSelectionChanged = { start, end ->
                    controller.updateCachedSelection(start, end)
                    currentOnSearchSelectionChanged.value()
                },
                onUndoRedoChanged = { currentOnUndoRedoChanged.value() },
                onUserInteraction = { currentOnUserInteraction.value() },
                onFastScrollSourceScrolled = { currentOnFastScrollSourceScrolled.value() },
                onInlineImageClicked = { reference -> currentOnInlineImageClicked.value(reference) },
            )
            view.bindDocument(documentKey, initialTitle, initialContent, controller.getCachedSnapshot())
            if (controller.editorView !== view) controller.attach(view, documentKey, initialTitle, initialContent)
            if (handledFocusToken.getAndSet(requestFocusToken) != requestFocusToken && requestFocusToken > 0) {
                view.post {
                    view.focusContent()
                    currentOnFocusRequestHandled.value(requestFocusToken)
                }
            }
        },
    )
}
