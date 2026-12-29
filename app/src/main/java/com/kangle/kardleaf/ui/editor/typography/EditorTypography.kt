package com.kangle.kardleaf.ui.editor.typography

import kotlin.math.roundToInt

internal enum class TypeSetting(
    val key: String, val min: Float, val max: Float, val step: Float, val default: Float,
) {
    SIZE("editor_font_size_sp", 12f, 30f, .1f, 16f),
    HEIGHT("editor_line_height_multiplier", 1f, 2.5f, .01f, 1.55f),
    LETTER("editor_letter_spacing_sp", -1f, 3f, .1f, 0f),
    LINE("editor_line_spacing_dp", 0f, 32f, .5f, 0f),
    PARAGRAPH("editor_paragraph_spacing_dp", 0f, 32f, .5f, 8f);

    val ticks = ((max - min) / step).roundToInt()

    fun normalize(raw: Float): Float {
        if (!raw.isFinite()) return default
        val scale = (1f / step).roundToInt()
        return (raw.coerceIn(min, max) * scale).roundToInt().toFloat() / scale
    }

    fun get(config: EditorTypography): Float = when (this) {
        SIZE -> config.sizeSp
        HEIGHT -> config.height
        LETTER -> config.letterSp
        LINE -> config.lineDp
        PARAGRAPH -> config.paragraphDp
    }

    fun set(config: EditorTypography, raw: Float): EditorTypography {
        val value = normalize(raw)
        return when (this) {
            SIZE -> config.copy(sizeSp = value)
            HEIGHT -> config.copy(height = value)
            LETTER -> config.copy(letterSp = value)
            LINE -> config.copy(lineDp = value)
            PARAGRAPH -> config.copy(paragraphDp = value)
        }
    }
}

internal data class EditorTypography(
    val family: String = "system",
    val sizeSp: Float = TypeSetting.SIZE.default,
    val height: Float = TypeSetting.HEIGHT.default,
    val letterSp: Float = TypeSetting.LETTER.default,
    val lineDp: Float = TypeSetting.LINE.default,
    val paragraphDp: Float = TypeSetting.PARAGRAPH.default,
) {
    companion object {
        const val FAMILY_KEY = "editor_font_family"
        fun from(values: Map<String, *>): EditorTypography {
            val family = (values[FAMILY_KEY] as? String)?.trim().orEmpty().ifBlank { "system" }
            return TypeSetting.entries.fold(EditorTypography(family)) { config, setting ->
                val raw = values[setting.key]
                setting.set(config, (raw as? Number)?.toFloat() ?: (raw as? String)?.toFloatOrNull() ?: setting.default)
            }
        }
    }
}
