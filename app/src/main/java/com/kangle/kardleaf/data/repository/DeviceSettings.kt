package com.kangle.kardleaf.data.repository

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.documentfile.provider.DocumentFile
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

internal data class DevicePreview(
    val device: String,
    val filename: String,
    val changes: Map<String, () -> Unit>,
)

// Only portable, explicitly typed preferences belong here. Never serialize the preference store.
internal class DeviceSettings() {
    private val values = JsonObject()
    private val readers = linkedMapOf<String, (String) -> () -> Unit>()
    private val labels = mutableMapOf<String, String>()

    fun <T> option(key: String, label: String, current: T, save: (T) -> Unit, parse: (String) -> T) {
        values.addProperty(key, current.toString())
        labels[key] = label
        readers[key] = { raw ->
            val parsed = parse(raw)
            val applyChange: () -> Unit = { save(parsed) }
            applyChange
        }
    }

    private inline fun <reified T : Enum<T>> choice(key: String, label: String, current: T, noinline save: (T) -> Unit) =
        option(key, label, current, save) { enumValueOf<T>(it) }

    private fun toggle(key: String, label: String, current: Boolean, save: (Boolean) -> Unit) =
        option(key, label, current, save) { it.toBooleanStrict() }

    constructor(prefs: PrefsManager) : this() {
        with(prefs) {
            choice("theme", "主题风格", getAppThemeStyle(), ::saveAppThemeStyle)
            choice("mode", "深浅模式", getAppThemeMode(), ::saveAppThemeMode)
            choice("color", "主题色", getThemeColor(), ::saveThemeColor)
            choice("background", "背景色", getThemeBackgroundColor(), ::saveThemeBackgroundColor)
            choice("modern", "现代主题配色", getModernThemeColorStyle(), ::saveModernThemeColorStyle)
            choice("icons", "功能图标", getCleanListFeatureIconStyle(), ::saveCleanListFeatureIconStyle)
            option("customColor", "自定义主题色", getCustomThemeColorArgb(), ::saveCustomThemeColorArgb, String::toInt)
            option("customBackground", "自定义背景色", getCustomThemeBackgroundColorArgb(), ::saveCustomThemeBackgroundColorArgb, String::toInt)
            option("language", "应用语言", getAppLanguage(), ::saveAppLanguage) { require(it in listOf("zh", "en")); it }
            choice("view", "首页布局", getViewMode(), ::saveViewMode)
            choice("density", "卡片密度", getCardDensity(), ::saveCardDensity)
            choice("actions", "首页操作样式", getHomeActionStyle(), ::saveHomeActionStyle)
            choice("sort", "排序方式", getSortOrder(), ::saveSortOrder)
            choice("direction", "排序方向", getSortDirection(), ::saveSortDirection)
            choice("editor", "编辑器内核", getEditorKernel(), ::saveEditorKernel)
            choice("preview", "预览主题", getPreviewTheme(), ::savePreviewTheme)
            choice("mindMap", "思维导图主题", getMindMapTheme(), ::saveMindMapTheme)
            toggle("livePreview", "实时预览", isCodeMirrorLivePreviewEnabled(), ::saveCodeMirrorLivePreviewEnabled)
            toggle("images", "图片预览", isEditingImagePreviewEnabled(), ::saveEditingImagePreviewEnabled)
            toggle("toolbar", "底栏常驻", isEditorBottomToolbarAlwaysVisible(), ::saveEditorBottomToolbarAlwaysVisible)
            toggle("panels", "笔记侧栏", isNoteSidePanelsEnabled(), ::saveNoteSidePanelsEnabled)
            toggle("tasks", "显示 Markdown 任务", isShowMarkdownTasksInTaskListEnabled(), ::saveShowMarkdownTasksInTaskList)
        }
    }

    fun snapshot(context: Context): Pair<String, String> {
        val local = context.getSharedPreferences("device_settings", Context.MODE_PRIVATE)
        val id = local.getString("id", null) ?: UUID.randomUUID().toString().also {
            local.edit().putString("id", it).apply()
        }
        val name = runCatching { Settings.Global.getString(context.contentResolver, "device_name") }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
        val json = JsonObject().apply {
            addProperty("version", 1)
            addProperty("device", name.take(80))
            add("settings", values)
        }
        return "settings-$id.json" to json.toString()
    }

    fun preview(name: String, raw: String): DevicePreview {
        val json = JsonParser.parseString(raw).asJsonObject
        require(json["version"].asInt == 1)
        val source = json.getAsJsonObject("settings")
        val changes = linkedMapOf<String, () -> Unit>()
        for ((key, reader) in readers) {
            val value = source[key]?.asString ?: continue
            if (value != values[key].asString) changes[labels.getValue(key)] = reader(value)
        }
        val device = json["device"].asString.trim().take(80)
        require(device.isNotBlank())
        return DevicePreview(device, name, changes)
    }

    fun previews(context: Context, uri: Uri): List<DevicePreview> {
        val root = checkNotNull(DocumentFile.fromTreeUri(context, uri))
        check(root.isDirectory && root.canRead() && root.canWrite())
        val folder = root.listFiles().firstOrNull { it.name.equals(".KardLeaf", true) } ?: return emptyList()
        return folder.listFiles().mapNotNull { file ->
            val name = file.name ?: return@mapNotNull null
            if (!name.startsWith("settings-") || !name.endsWith(".json")) return@mapNotNull null
            runCatching {
                val bytes = ByteArray(65537)
                var used = 0
                checkNotNull(context.contentResolver.openInputStream(file.uri)).use { stream ->
                    while (used < bytes.size) {
                        val count = stream.read(bytes, used, bytes.size - used)
                        if (count < 0) break
                        used += count
                    }
                }
                require(used < bytes.size)
                preview(name, String(bytes, 0, used, Charsets.UTF_8))
            }.getOrNull()
        }.sortedBy { it.device }
    }
}
