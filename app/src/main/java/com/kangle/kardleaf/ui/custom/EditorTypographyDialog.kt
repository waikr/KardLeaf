package com.kangle.kardleaf.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.ui.editor.codemirror.CodeMirrorWebViewScrollController
import com.kangle.kardleaf.ui.editor.codemirror.KardLeafCodeMirrorEditor
import com.kangle.kardleaf.ui.editor.native.KardLeafEditorController
import com.kangle.kardleaf.ui.editor.quillpad.KardLeafQuillpadEditor
import com.kangle.kardleaf.ui.editor.typography.*
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun EditorTypographyPage(
    prefs: PrefsManager,
    english: Boolean,
    onChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(prefs.editorTypography()) }
    var files by remember { mutableStateOf(emptyList<EditorFonts.Entry>()) }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<EditorFonts.Entry?>(null) }
    var named by rememberSaveable {
        mutableStateOf(draft.family.takeUnless { name ->
            name.startsWith(EditorFonts.PREFIX) || EditorBuiltinFontFamilies.any { it.value == name }
        }.orEmpty())
    }
    fun tr(zh: String, en: String) = settingsText(english, zh, en)
    fun notify(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    fun commit(config: EditorTypography) {
        draft = config
        prefs.saveEditorTypography(config)
        onChanged()
    }
    fun select(name: String) = commit(draft.copy(family = name))
    suspend fun refresh() {
        files = withContext(Dispatchers.IO) { EditorFonts.entries(context) }
    }
    LaunchedEffect(Unit) { refresh() }
    val style = rememberTypography(draft) { missing ->
        if (draft.family == missing) {
            select("system")
            notify(tr("字体丢失或不可用，已恢复系统默认字体", "Font unavailable. Using the system font."))
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                val result = withContext(Dispatchers.IO) { EditorFonts.importFile(context, uri) }
                select(result.entry.family)
                if (result.duplicate) notify(tr("字体已存在，已切换到该字体", "Already imported. Font selected."))
                refresh()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                select("system")
                val reason = when ((error as? EditorFonts.ImportFailure)?.problem) {
                    EditorFonts.Problem.FORMAT -> tr("请选择 TTF 或 OTF 文件", "Choose a TTF or OTF file")
                    EditorFonts.Problem.SIZE -> tr("字体超过 64 MB", "Font exceeds 64 MB")
                    EditorFonts.Problem.INVALID -> tr("字体损坏或不兼容", "Invalid or unsupported font")
                    else -> tr("无法读取或保存字体", "Unable to read or save the font")
                }
                notify(reason + tr("，已恢复系统默认字体", ". Using the system font."))
            } finally {
                busy = false
            }
        }
    }

    var expanded by rememberSaveable { mutableStateOf(false) }
    val selected = EditorBuiltinFontFamilies.find { it.value == draft.family }?.let { editorFontLabel(it, english) }
        ?: files.find { it.family == draft.family }?.name
        ?: if (draft.family.startsWith(EditorFonts.PREFIX)) tr("已导入", "Imported") else draft.family

    BoxWithConstraints(modifier.fillMaxSize().imePadding()) {
        val previewLimit = maxHeight * .5f
        Column(Modifier.fillMaxSize()) {
            TypographyPreview(prefs, english, style, Modifier.heightIn(max = previewLimit))
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("字体", "Font"), style = MaterialTheme.typography.titleSmall)
                    Text(selected, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.End)
                    Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                }
                if (expanded) {
                    EditorBuiltinFontFamilies.forEach { font ->
                        SettingsChoiceRow(Icons.Outlined.FontDownload, editorFontLabel(font, english),
                            editorFontSubtitle(font, english), draft.family == font.value) { select(font.value); expanded = false }
                    }
                    if (files.isNotEmpty()) SettingsSectionTitle(tr("已导入", "Imported"))
                    files.forEach { font ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                SettingsChoiceRow(Icons.Outlined.FontDownload, font.name, "",
                                    draft.family == font.family) { select(font.family); expanded = false }
                            }
                            IconButton(onClick = { deleting = font }) {
                                Icon(Icons.Outlined.Delete, tr("删除", "Delete") + " " + font.name)
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = { picker.launch(arrayOf("*/*")) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) tr("正在导入…", "Importing…") else tr("导入字体 · TTF / OTF", "Import font · TTF / OTF")) }
                    OutlinedTextField(
                        value = named,
                        onValueChange = { named = it },
                        label = { Text(tr("自定义字体族", "Custom font family")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        trailingIcon = {
                            IconButton(enabled = named.isNotBlank() && !named.trim().startsWith(EditorFonts.PREFIX),
                                onClick = { select(named.trim()) }) {
                                Icon(Icons.Outlined.Check, tr("应用字体族", "Apply family"))
                            }
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                }
                TypeSetting.entries.forEach { item ->
                    TypographySlider(item, item.get(draft), english,
                        update = { draft = item.set(draft, it) },
                        save = { commit(draft) })
                }
                TextButton(
                    onClick = { named = ""; commit(EditorTypography()) },
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) { Text(tr("恢复全部排版默认值", "Reset all typography")) }
            }
        }
    }
    deleting?.let { font ->
        AlertDialog(onDismissRequest = { deleting = null },
            title = { Text(tr("删除已导入的字体？", "Delete imported font?")) },
            text = { Text(font.name) },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(tr("取消", "Cancel")) } },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    scope.launch {
                        val success = withContext(Dispatchers.IO) { EditorFonts.delete(context, font.family) }
                        if (!success) notify(tr("删除失败", "Could not delete font"))
                        else if (draft.family == font.family) select("system")
                        refresh()
                    }
                }) { Text(tr("删除", "Delete")) }
            },
        )
    }
}

@Composable
private fun TypographyPreview(
    prefs: PrefsManager, english: Boolean, style: ResolvedTypography, modifier: Modifier,
) {
    val web = remember(prefs) { prefs.getEditorKernel() == PrefsManager.EditorKernel.CODEMIRROR_LIVE_PREVIEW }
    val controller = remember { KardLeafEditorController() }
    val sample = settingsText(english,
        "清晨，推开窗。\n阳光落在书页上，风吹过树梢。\n今天想记下的事\n读完第 12 章。\nKardLeaf · 08:30",
        "Morning light\nA breeze turns the pages of my book.\nA note for today\nRead chapter 12.\nKardLeaf · 08:30")
    val colors = MaterialTheme.colorScheme
    val config = style.config
    val estimate = 6f + 5 * (style.cssSize * config.height + config.lineDp) + 4 * config.paragraphDp
    var measured by remember { mutableFloatStateOf(0f) }
    val height = measured.takeIf { it > 0f } ?: estimate
    Box(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(height.dp)) {
        if (web) {
            val scroll = remember { CodeMirrorWebViewScrollController() }
            val live = remember(prefs) { prefs.isCodeMirrorLivePreviewEnabled() }
            var ready by remember { mutableStateOf(false) }
            var width by remember { mutableIntStateOf(0) }
            LaunchedEffect(ready, style, width) {
                if (ready) {
                    withFrameNanos { }
                    scroll.measurePreviewHeight { measured = 6f + it }
                }
            }
            KardLeafCodeMirrorEditor(
                initialTitle = "", initialContent = sample, documentKey = "typography-preview",
                controller = controller, scrollController = scroll,
                onTitleChanged = {}, onContentChanged = {}, onUserInteraction = {},
                titleHint = "", textColor = colors.onBackground, hintColor = colors.onSurfaceVariant,
                titleTextSize = MaterialTheme.typography.titleLarge.fontSize, typography = style,
                isDark = colors.background.luminance() < .5f, showTitle = false,
                livePreviewEnabled = live, interactive = false,
                modifier = Modifier.onSizeChanged { width = it.width },
                onInitialSurfaceReady = { ready = true },
            )
        } else {
            KardLeafQuillpadEditor(
                initialTitle = "", initialContent = sample, documentKey = "typography-preview",
                controller = controller, onTitleChanged = {}, onContentChanged = {}, onUndoRedoChanged = {},
                textColor = colors.onBackground, hintColor = colors.onSurfaceVariant, typography = style,
                showTitle = false, readOnly = true, inlineImagePreviewEnabled = false,
                modifier = Modifier.fillMaxSize(), onPreviewHeight = { measured = it / style.density },
            )
        }
        // Only the outer five-line viewport should scroll on a short screen.
        Box(Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent() }
        })
    }
}

@Composable
private fun TypographySlider(
    item: TypeSetting, value: Float, english: Boolean,
    update: (Float) -> Unit, save: () -> Unit,
) {
    fun tr(zh: String, en: String) = settingsText(english, zh, en)
    val title = when (item) {
        TypeSetting.SIZE -> tr("字号", "Font size")
        TypeSetting.HEIGHT -> tr("行高", "Line height")
        TypeSetting.LETTER -> tr("字间距", "Letter spacing")
        TypeSetting.LINE -> tr("行间距", "Extra line spacing")
        TypeSetting.PARAGRAPH -> tr("段落间距", "Paragraph spacing")
    }
    val display = when (item) {
        TypeSetting.HEIGHT -> "${(value * 100).roundToInt()}%"
        TypeSetting.SIZE, TypeSetting.LETTER -> String.format(Locale.ROOT, "%.1f sp", value)
        else -> String.format(Locale.ROOT, "%.1f dp", value)
    }
    fun change(next: Float) {
        update(next)
        save()
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text(display, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = value > item.min, onClick = { change(value - item.step) }) {
            Icon(Icons.Outlined.Remove, tr("减小", "Decrease ") + title)
        }
        Slider(
            value = value, onValueChange = update, onValueChangeFinished = save,
            valueRange = item.min..item.max, steps = item.ticks - 1,
            modifier = Modifier.weight(1f),
        )
        IconButton(enabled = value < item.max, onClick = { change(value + item.step) }) {
            Icon(Icons.Outlined.Add, tr("增大", "Increase ") + title)
        }
        IconButton(enabled = value != item.default, onClick = { change(item.default) }) {
            Icon(Icons.Outlined.Restore, tr("重置", "Reset ") + title)
        }
    }
}
