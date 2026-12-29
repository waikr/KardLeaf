package com.kangle.kardleaf.ui.editor.typography

import org.junit.Assert.assertEquals
import org.junit.Test

class EditorTypographyTest {
    @Test fun defaultsAndLegacyKeys() {
        assertEquals(EditorTypography(), EditorTypography.from(emptyMap<String, Any>()))
        val legacy = EditorTypography.from(mapOf(
            "editor_font_size_sp" to 19.98f,
            "editor_font_family" to " Noto Sans ",
            "editor_line_height_multiplier" to 1.51f,
            "editor_letter_spacing_sp" to -.8f,
            "editor_paragraph_spacing_dp" to 16f,
        ))
        assertEquals(EditorTypography("Noto Sans", 20f, 1.51f, -.8f, 0f, 16f), legacy)
    }

    @Test fun everyStepIsStableAndIndependent() {
        TypeSetting.entries.forEach { item ->
            for (index in 0..item.ticks) {
                val expected = item.min + index * item.step
                val updated = item.set(EditorTypography(), expected)
                assertEquals(expected, item.get(updated), .0001f)
                assertEquals(updated, item.set(updated, item.get(updated)))
                assertEquals(EditorTypography(), item.set(updated, item.default))
            }
            assertEquals(item.default, item.normalize(Float.NaN))
            assertEquals(item.default, item.normalize(Float.POSITIVE_INFINITY))
            assertEquals(item.max, item.normalize(9999f))
            assertEquals(item.min, item.normalize(-9999f))
        }
    }

    @Test fun invalidStoredTypeCannotPoisonOtherSettings() {
        assertEquals(EditorTypography(lineDp = 6.5f), EditorTypography.from(mapOf(
            "editor_font_family" to false, "editor_line_height_multiplier" to Float.NaN,
            "editor_font_size_sp" to "bad", "editor_line_spacing_dp" to "6.5",
        )))
    }
}
