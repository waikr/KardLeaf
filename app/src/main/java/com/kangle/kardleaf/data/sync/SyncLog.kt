package com.kangle.kardleaf.data.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class SyncNotice(val text: String, val running: Boolean, val sequence: Long, val started: Long?, val status: String)

// Only fixed operation names and counts leave the engine. No paths, response bodies or exception text.
internal object SyncLog {
    private val messages = ArrayDeque<String>(4000)
    private val steps = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    private val current = MutableStateFlow<SyncNotice?>(null)
    val notice = current.asStateFlow()
    private var sequence = 0L

    private var lastStep: String? = null
    private var lastNotice = 0L

    @Synchronized fun emit(text: String, running: Boolean, snackbar: Boolean, progress: Boolean = false, started: Long? = null, status: String = "同步中", summary: String? = text) {
        val now = monotonicMs()
        val message = if (started == null) text else "$text · ${now - started}ms"
        if (messages.size >= 4000) messages.removeLast()
        val time = clock.format(Date())
        messages.addFirst("$time  $message")
        if (summary != null) {
            val operation = summary.substringBeforeLast(' ')
            if (progress && operation == lastStep) steps.removeFirst()
            lastStep = operation
            if (steps.size >= 4000) steps.removeLast()
            steps.addFirst("${time.take(8)}  $summary")
        }
        if (progress && now - lastNotice < 120) return
        if (snackbar) {
            lastNotice = now
            current.value = SyncNotice(if (running) text else message, running, ++sequence, started, status)
        }
    }
    fun dismiss(item: SyncNotice) { current.compareAndSet(item, null) }
    @Synchronized fun snapshot(detailed: Boolean = false) = (if (detailed) messages else steps).toList()
    @Synchronized fun clear() { messages.clear(); steps.clear(); lastStep = null }
}

internal fun syncError(error: Throwable): String = when (error) {
    is SyncFailures -> "已完成 ${error.completed} 项，${error.failed} 项失败 · ${syncError(error.cause!!)}"
    is S3HttpException -> if (error.status == 412) "远端版本已变化，请重新预览" else "S3 请求失败（HTTP ${error.status}）"
    is DavException -> if (error.status == 412) "远端版本已变化，请重新预览" else "WebDAV 请求失败（HTTP ${error.status}）"
    is SavePending -> "正在保存笔记，稍后重新同步"
    is SecurityException -> "请检查笔记库授权"
    is java.io.IOException -> "网络或文件读写失败，请检查连接和存储空间"
    is IllegalArgumentException, is IllegalStateException -> when (error.message) {
        "请填写 WebDAV 账号和密码", "WebDAV 地址无效",
        "WebDAV 地址不能包含账号、密码或查询参数", "连接信息加密失败", "云同步设置保存失败",
        "S3 Endpoint 无效", "Endpoint 应为 HTTP 或 HTTPS 服务地址，不含路径、账号或查询参数",
        "分类加解密尚未完成，请完成转换后再同步",
        "请填写有效 Region", "Bucket 名称无效", "阿里云 OSS 需要关闭 Force Path Style",
        "首次同步不能用空目录删除云端文件，请检查同步方向", "更换服务地址需要重新输入密钥",
        "请同时输入 Access Key ID 和 Secret Access Key", "请检查间隔、并发数或文件大小", "请检查路径规则",
        "路径规则中的方括号无效", "笔记库已切换，请重新预览", "笔记库尚未准备完成",
        "请检查笔记库目录和读写授权", "目标目录已有不同内容，请选择空目录",
        "笔记库目录相同或嵌套，请检查选择", "笔记库登记或同步选择已变化", "请先保存云同步设置",
        "笔记库名称无效", "笔记库重名，请先改名", "连接信息无法解密，请重新填写", "首次同步状态保存失败",
        "文件内容已变化，请重新预览", "冲突文件已变化，请重新预览", "同步记录升级校验失败",
        "文件内容未确认", "校验时读取不完整", "无法确认移动文件内容", "无法创建同步临时目录",
        "文件或设置已变化，请重新预览", "文件已变化，请重新预览", "本地文件已变化，请重新预览",
        "同一路径的文件和目录冲突，请先改名", "请先关闭编辑器或任务页面，再接收同步文件",
        "同步文件已保存，历史或备注缓存待修复；原缓存已保留", "同步文件已保存，本地缓存刷新失败；下次同步将重试",
        "同步文件已保存，任务缓存需要在任务页处理", "历史或备注有冲突，请指定保留哪一端",
        "目录中仍有文件，已保留目录", "远端目录非空，已保留", "WebDAV 目录读取不完整",
        "S3 复制失败，已保留原文件", "同步记录写入失败", "同步记录不完整" -> error.message!!
        else -> "设置或文件状态异常，请检查后重新预览"
    }
    else -> "同步未完成，请检查配置和两端文件"
}
