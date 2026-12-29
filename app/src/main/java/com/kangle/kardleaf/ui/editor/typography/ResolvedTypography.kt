package com.kangle.kardleaf.ui.editor.typography

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.kangle.kardleaf.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class ResolvedTypography(
    val config: EditorTypography,
    val face: Typeface,
    val density: Float,
    val sizePx: Float,
    val letterPx: Float,
    val fontScale: Float,
) {
    val cssSize get() = sizePx / density
    val cssLetter get() = letterPx / density
    val imported get() = config.family.startsWith(EditorFonts.PREFIX)
    val fontUrl get() = if (imported) EditorFonts.ORIGIN + config.family.removePrefix(EditorFonts.PREFIX) else ""
    val familyKind get() = if (imported) "import" else when (config.family) {
        "system", "sans-serif", "serif", "monospace" -> config.family
        else -> "named"
    }

    fun webStyle(): JSONObject = JSONObject()
        .put("fontFamily", if (imported) "system" else config.family)
        .put("fontUrl", fontUrl)
        .put("lineHeight", config.height)
        .put("letterSpacing", cssLetter)
        .put("lineSpacing", config.lineDp)
        .put("paragraphSpacing", config.paragraphDp)
        .put("diagnostics", BuildConfig.DEBUG && android.util.Log.isLoggable("KLTypography", android.util.Log.DEBUG))
}

internal fun EditorTypography.resolve(context: Context, face: Typeface): ResolvedTypography {
    val metrics = context.resources.displayMetrics
    fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
    return ResolvedTypography(this, face, metrics.density, px(sizeSp), px(letterSp), context.resources.configuration.fontScale)
}

@Composable
internal fun rememberTypography(config: EditorTypography, onMissing: (String) -> Unit = {}): ResolvedTypography {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val family = config.family
    val missing by rememberUpdatedState(onMissing)
    val face = if (family.startsWith(EditorFonts.PREFIX)) {
        androidx.compose.runtime.key(family) {
            val loaded by produceState<Typeface?>(null, family) {
                value = withContext(Dispatchers.IO) { EditorFonts.load(context, family) }
                if (value == null) missing(family)
            }
            loaded
        }
    } else remember(family) { EditorFonts.load(context, family) }
    return remember(config, face, configuration.fontScale, configuration.densityDpi) {
        if (face == null) config.copy(family = "system").resolve(context, Typeface.DEFAULT)
        else config.resolve(context, face)
    }
}
