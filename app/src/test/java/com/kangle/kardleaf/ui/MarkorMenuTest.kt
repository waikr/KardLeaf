package com.kangle.kardleaf.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkorMenuTest {
    private val task = "任务/任务清单.md"

    @Test
    fun offerOnlyTheApplicableSingleNoteConversion() {
        for (parent in listOf("", "工作/项目/", ".hidden-生活/资料/")) {
            val path = "${parent}日记.md"
            assertEquals(MarkorRequest(path, MarkorAction.Encrypt), noteConversion(path, task))
            assertEquals(MarkorRequest("$path.jenc", MarkorAction.Decrypt), noteConversion("$path.jenc", task))
        }
        assertNull(noteConversion(task, task))
        assertNull(noteConversion(".KardLeaf/encrypted/日记.md.jenc", task))
        assertNull(noteConversion(".KardLeaf/encrypted/待转换.md", task))
        assertNull(noteConversion(".encrypted-财务/账单.md.jenc", task))
        assertNull(noteConversion("工作/.encrypted-项目/子分类/记录.txt.jenc", task))
        assertNull(noteConversion("工作/.encrypted-项目/待转换.md", task))
    }
}
