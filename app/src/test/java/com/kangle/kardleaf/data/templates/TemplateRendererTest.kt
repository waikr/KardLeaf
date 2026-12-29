package com.kangle.kardleaf.data.templates

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplateRendererTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun date(value: String) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
        timeZone = utc
    }.parse(value)!!

    @Test
    fun rendersCoreVariablesWithDefaults() {
        assertEquals(
            "会议 2021-01-01 09:05",
            TemplateRenderer.render(
                "{{title}} {{date}} {{time}}",
                title = "会议",
                date = date("2021-01-01 09:05:06"),
                locale = Locale.US,
                timeZone = utc,
            ),
        )
    }

    @Test
    fun rendersCustomDateAndTimeFormats() {
        assertEquals(
            "2021年01月01日 09:05:06",
            TemplateRenderer.render(
                "{{date:YYYY年MM月DD日}} {{time:HH:mm:ss}}",
                title = "",
                date = date("2021-01-01 09:05:06"),
                locale = Locale.US,
                timeZone = utc,
            ),
        )
    }

    @Test
    fun keepsMonthAndMinuteTokensDistinct() {
        assertEquals(
            "07 08",
            TemplateRenderer.render(
                "{{date:MM}} {{time:mm}}",
                title = "",
                date = date("2021-07-01 09:08:06"),
                locale = Locale.US,
                timeZone = utc,
            ),
        )
    }

    @Test
    fun usesCalendarYearAcrossNewYear() {
        assertEquals(
            "2021-01-01",
            TemplateRenderer.render(
                "{{date:YYYY-MM-DD}}",
                title = "",
                date = date("2021-01-01 00:00:00"),
                locale = Locale.US,
                timeZone = utc,
            ),
        )
    }

    @Test
    fun leavesUnknownVariablesUntouched() {
        assertEquals("{{unknown}}", TemplateRenderer.render("{{unknown}}", "", date = date("2021-01-01 00:00:00")))
    }

    @Test
    fun stripsYamlFrontMatterBeforeRendering() {
        val template = "---\ntags:\n  - meeting\n---\n# {{title}}\n{{date:YYYY-MM-DD}}"
        assertEquals(
            "# 会议\n2021-01-01",
            TemplateRenderer.render(
                TemplateRenderer.stripYamlFrontMatter(template),
                title = "会议",
                date = date("2021-01-01 00:00:00"),
                locale = Locale.US,
                timeZone = utc,
            ),
        )
    }

    @Test
    fun malformedConfigFallsBackWithoutThrowing() {
        val decoded = TemplateConfigCodec.decode("not json")
        assertEquals(TemplateSettings(), decoded.settings)
        assertTrue(decoded.message!!.contains("格式错误"))

        val encoded = TemplateConfigCodec.encode(TemplateSettings(folder = "我的模板"), "{\"future\":true}")
        assertTrue(encoded.contains("\"future\""))
        assertTrue(encoded.contains("我的模板"))
    }
}
