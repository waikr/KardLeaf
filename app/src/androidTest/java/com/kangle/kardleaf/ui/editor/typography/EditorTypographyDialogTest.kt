package com.kangle.kardleaf.ui.editor.typography

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.ui.EditorTypographyPage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorTypographyDialogTest {
    @get:Rule val rule = createComposeRule()

    @Test fun largeTextStepSwitchAndReset() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getSharedPreferences(name: String, mode: Int) =
                baseContext.getSharedPreferences("type-test-$name", mode)
        }
        val prefs = PrefsManager(context)
        prefs.saveEditorTypography(EditorTypography())
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    EditorTypographyPage(prefs, english = true, onChanged = {})
                }
            }
        }
        rule.onNodeWithText("Font").performClick()
        rule.onNodeWithText("Serif").performScrollTo().performClick()
        rule.runOnIdle { assertEquals("serif", PrefsManager(context).editorTypography().family) }
        rule.onNodeWithContentDescription("Increase Font size").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(16.1f, prefs.editorTypography().sizeSp) }
        rule.onNodeWithContentDescription("Reset Font size").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(16f, prefs.editorTypography().sizeSp) }
        rule.onNodeWithContentDescription("Increase Extra line spacing").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(.5f, prefs.editorTypography().lineDp) }
        rule.onNodeWithText("Reset all typography").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(EditorTypography(), PrefsManager(context).editorTypography()) }
    }
}
