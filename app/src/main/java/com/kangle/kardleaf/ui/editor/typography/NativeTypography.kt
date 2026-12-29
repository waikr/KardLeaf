/*
 * Editor property application adapted from Markor's DocumentEditAndViewFragment.java.
 * Maintained 2017-2025 by Gregor Santner <gsantner AT mailbox DOT org>.
 * Apache License 2.0 (see LICENSE). Modified for KardLeaf spacing and font handling.
 */
package com.kangle.kardleaf.ui.editor.typography

import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.text.NoCopySpan
import android.text.Spannable
import android.text.Spanned
import android.text.style.LineHeightSpan
import android.text.style.UpdateLayout
import android.util.TypedValue
import android.widget.TextView
import kotlin.math.roundToInt

internal const val BODY_INSET_DP = 16

internal fun TextView.applyTypography(style: ResolvedTypography) {
    val config = style.config
    val gutter = (BODY_INSET_DP * style.density).roundToInt()
    if (paddingLeft != gutter || paddingRight != gutter) setPadding(gutter, paddingTop, gutter, paddingBottom)
    includeFontPadding = true
    if (Build.VERSION.SDK_INT >= 28) setFallbackLineSpacing(true)
    setLineSpacing(config.lineDp * style.density, config.height)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, config.sizeSp)
    typeface = style.face
    letterSpacing = style.letterPx / textSize

    // TextView.onDraw clips at compoundPadding, even when the parent allows overflow.
    // Reuse existing gutters for ink outside the advance box. TextView keeps the
    // clip allowance separately from Paint. Clear the effect to avoid a second paint pass.
    if (shadowRadius != gutter.toFloat()) {
        setShadowLayer(gutter.toFloat(), 0f, 0f, Color.TRANSPARENT)
        paint.clearShadowLayer()
    }
}

// Persistent UpdateLayout spans reflow even when they merely move after an edit.
// Signal a height change only while adding, removing or resizing the affected area.
internal fun Spannable.refreshLineHeights(start: Int, end: Int) {
    val reflow = object : UpdateLayout {}
    setSpan(reflow, start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    removeSpan(reflow)
}

// LineHeightSpan is a WrapTogetherSpan. Group short lines to limit span count,
// but don't make a keypress remeasure a whole group of long paragraphs.
internal class ParagraphSpacing {
    private var extra = 0

    private inner class Gap : LineHeightSpan, NoCopySpan {
        override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, v: Int, fm: Paint.FontMetricsInt) {
            if (end > start && text[end - 1] == '\n' && text is Spanned &&
                text.getSpanStart(this) < end && text.getSpanEnd(this) >= end
            ) {
                fm.descent += extra
                fm.bottom += extra
            }
        }
    }

    fun configure(text: Spannable, style: ResolvedTypography) {
        // StaticLayout applies its multiplier after chooseHeight.
        val next = (style.config.paragraphDp * style.density / style.config.height).roundToInt()
        if (next == extra) return
        val wasEnabled = extra != 0
        extra = next
        if (!wasEnabled) {
            changed(text, 0, text.length)
        } else if (text.isNotEmpty()) {
            if (next == 0) {
                for (gap in text.getSpans(0, text.length, Gap::class.java)) text.removeSpan(gap)
            }
            text.refreshLineHeights(0, text.length)
        }
    }

    fun changed(text: Spannable, start: Int, count: Int) {
        if (extra == 0 || count == 0) return
        val end = start + count
        var first = start
        while (first < end && text[first] != '\n') first++
        if (first == end) return

        // Paragraph endpoints follow deletion/merging automatically. Only a new
        // hard break can require more coverage. Skip ordinary typing altogether.
        var from = if (first == 0) 0 else text.lastIndexOf('\n', first - 1) + 1
        val lastBreakEnd = text.lastIndexOf('\n', end - 1) + 1
        var limit = lastBreakEnd
        val affected = text.getSpans(from, limit, Gap::class.java)
        val covered = affected.size == 1 && text.getSpanStart(affected[0]) <= from &&
            text.getSpanEnd(affected[0]) >= limit
        for (span in affected) {
            val left = text.getSpanStart(span)
            val right = text.getSpanEnd(span)
            from = minOf(from, left)
            limit = maxOf(limit, right)
            text.removeSpan(span)
        }
        var breaks = 0
        var previousEnd = from
        for (i in from until limit) {
            if (text[i] != '\n') continue
            if (breaks > 0 && (breaks == 16 || i + 1 - from > 512)) {
                text.setSpan(Gap(), from, previousEnd, Spannable.SPAN_PARAGRAPH)
                from = previousEnd
                breaks = 0
            }
            previousEnd = i + 1
            breaks++
        }
        if (breaks > 0) text.setSpan(Gap(), from, previousEnd, Spannable.SPAN_PARAGRAPH)
        if (!covered) text.refreshLineHeights(first, lastBreakEnd)
    }
}
