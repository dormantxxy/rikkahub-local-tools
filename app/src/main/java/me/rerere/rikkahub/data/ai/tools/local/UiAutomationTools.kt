package me.rerere.rikkahub.data.ai.tools.local

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.localtools.ShellExecutor
import me.rerere.rikkahub.data.localtools.shellQuote
import org.koin.java.KoinJavaComponent.getKoin
import java.util.concurrent.atomic.AtomicReference

/** 点击屏幕坐标（需 root/Shizuku）。 */
internal fun buildTapTool(executor: ShellExecutor): Tool = Tool(
    name = "tap",
    description = "点击 Android 屏幕坐标（需 root/Shizuku）。Params: x, y。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("x", buildJsonObject { put("type", "number"); put("description", "x 坐标") })
                put("y", buildJsonObject { put("type", "number"); put("description", "y 坐标") })
            },
            required = listOf("x", "y"),
        )
    },
    execute = {
        val p = it.jsonObject
        val x = p["x"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: error("x is required")
        val y = p["y"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: error("y is required")
        val r = executor.execute("input tap $x $y 2>&1", timeoutMillis = 15_000, mode = executor.preferredMode())
        listOf(UIMessagePart.Text(buildJsonObject { put("exit_code", r.exitCode); put("output", r.output) }.toString()))
    }
)

/** 滑动屏幕（需 root/Shizuku）。 */
internal fun buildSwipeTool(executor: ShellExecutor): Tool = Tool(
    name = "swipe",
    description = "滑动 Android 屏幕（需 root/Shizuku）。Params: x1, y1, x2, y2, duration(ms, 默认 300)。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("x1", buildJsonObject { put("type", "number"); put("description", "起点 x") })
                put("y1", buildJsonObject { put("type", "number"); put("description", "起点 y") })
                put("x2", buildJsonObject { put("type", "number"); put("description", "终点 x") })
                put("y2", buildJsonObject { put("type", "number"); put("description", "终点 y") })
                put("duration", buildJsonObject { put("type", "number"); put("description", "时长 ms（默认 300）") })
            },
            required = listOf("x1", "y1", "x2", "y2"),
        )
    },
    execute = {
        val p = it.jsonObject
        fun n(k: String): Int = p[k]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: error("$k is required")
        val duration = p["duration"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 300
        // input swipe 偶发抛 SecurityException: Injecting to another application requires
        // INJECT_EVENTS permission（tap/text/keyevent 不受影响），同一条命令重试即成功。
        // 检测到该错误自动重试 2 次，避免模型拿到一次偶发失败就放弃。
        var r = executor.execute("input swipe ${n("x1")} ${n("y1")} ${n("x2")} ${n("y2")} $duration 2>&1", timeoutMillis = 20_000, mode = executor.preferredMode())
        var attempts = 1
        while (attempts < 3 && r.exitCode != 0 && r.output.contains("INJECT_EVENTS")) {
            kotlinx.coroutines.delay(150)
            r = executor.execute("input swipe ${n("x1")} ${n("y1")} ${n("x2")} ${n("y2")} $duration 2>&1", timeoutMillis = 20_000, mode = executor.preferredMode())
            attempts++
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("exit_code", r.exitCode)
            put("output", r.output)
            if (attempts > 1) put("attempts", attempts)
        }.toString()))
    }
)

/** 输入文本（需 root/Shizuku）。ASCII 走 input text；含非 ASCII（中文等）走剪贴板+粘贴。 */
internal fun buildInputTextTool(context: Context, executor: ShellExecutor): Tool = Tool(
    name = "input_text",
    description = "向当前焦点输入文本（需 root/Shizuku）。支持中文等非 ASCII 字符（通过剪贴板粘贴）。Params: text。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject { put("type", "string"); put("description", "要输入的文本") })
            },
            required = listOf("text"),
        )
    },
    execute = {
        val p = it.jsonObject
        val text = p["text"]?.jsonPrimitive?.contentOrNull ?: error("text is required")
        val r = if (text.all { c -> c.code in 1..127 }) {
            // ASCII 原样走 input text（空格转 %s）
            val escaped = text.replace(" ", "%s")
            executor.execute("input text ${escaped.shellQuote()} 2>&1", timeoutMillis = 20_000, mode = executor.preferredMode())
        } else {
            // Android 的 `input text` 对非 ASCII 会抛 NPE（实测中文/café 均失败）。
            // 改用系统剪贴板 + KEYCODE_PASTE(279)：先把文本放进剪贴板，再发粘贴键，
            // 当前焦点输入框支持粘贴即可输入中文。
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("input_text", text))
            }
            executor.execute("input keyevent 279 2>&1", timeoutMillis = 20_000, mode = executor.preferredMode())
        }
        listOf(UIMessagePart.Text(buildJsonObject { put("exit_code", r.exitCode); put("output", r.output) }.toString()))
    }
)

private const val UI_DUMP_INLINE_CHARS = 12_000
private const val UI_DUMP_MAX_ELEMENTS = 150
private const val UI_DUMP_MAX_LABEL = 80
private val UI_DUMP_NODE = Regex("""<node\s+([^>]*?)/?>""")
private val UI_DUMP_ATTR = Regex("""([a-zA-Z-]+)="([^"]*)"""")
private val UI_DUMP_BOUNDS = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")

private val XML_NUM_ENTITY = Regex("""&#(x?[0-9a-fA-F]+);""")
private val XML_NAMED_ENTITIES = mapOf(
    "quot" to "\"", "apos" to "'", "lt" to "<", "gt" to ">", "amp" to "&"
)

private fun unescapeXml(s: String): String {
    val named = XML_NAMED_ENTITIES.entries.fold(s) { acc, (k, v) -> acc.replace("&$k;", v) }
    return XML_NUM_ENTITY.replace(named) { m ->
        val raw = m.groupValues[1]
        val code = if (raw.startsWith("x")) raw.substring(1).toIntOrNull(16) else raw.toIntOrNull()
        code?.let { runCatching { Character.toChars(it).concatToString() }.getOrNull() } ?: m.value
    }
}

/**
 * 官方 phone_use observe 同款紧凑格式：一屏元素列表
 * `[index] Class "label" #id clickable @(x,y)`，坐标直接用屏幕像素，与 tap/swipe 一致。
 * 省略无文字/无 id/无交互属性的容器节点；截断时明确提示，避免模型误判"屏幕没控件"。
 * 纯正则解析，不依赖 javax.xml（Android 编译链路不可用）。
 */
private fun compactUiDump(xml: String): String {
    val sb = StringBuilder()
    var idx = 0
    for (m in UI_DUMP_NODE.findAll(xml)) {
        val a = HashMap<String, String>()
        for (am in UI_DUMP_ATTR.findAll(m.groupValues[1])) {
            a[am.groupValues[1]] = unescapeXml(am.groupValues[2])
        }
        val text = a["text"].orEmpty().trim()
        val desc = a["content-desc"].orEmpty().trim()
        val label = (text.ifEmpty { desc }).take(UI_DUMP_MAX_LABEL)
        val rid = a["resource-id"].orEmpty().substringAfterLast('/')
        val cls = a["class"].orEmpty().substringAfterLast('.').ifEmpty { "View" }
        val flags = buildList {
            if (a["clickable"] == "true") add("clickable")
            if (a["editable"] == "true") add("editable")
            if (a["scrollable"] == "true") add("scrollable")
            if (a["checked"] == "true") add("checked")
            if (a["focused"] == "true") add("focused")
            if (a["selected"] == "true") add("selected")
        }
        if (label.isEmpty() && rid.isEmpty() && flags.isEmpty()) continue
        val bm = UI_DUMP_BOUNDS.find(a["bounds"].orEmpty())
        val pos = if (bm != null) {
            val l = bm.groupValues[1].toInt(); val t = bm.groupValues[2].toInt()
            val r = bm.groupValues[3].toInt(); val b = bm.groupValues[4].toInt()
            " @(${(l + r) / 2},${(t + b) / 2})"
        } else ""
        sb.append('[').append(idx).append("] ").append(cls)
        if (label.isNotEmpty()) sb.append(" \"").append(label.replace("\"", "'")).append('"')
        else if (rid.isNotEmpty()) sb.append(" #").append(rid)
        if (flags.isNotEmpty()) sb.append(' ').append(flags.joinToString(" "))
        sb.append(pos).appendLine()
        idx++
        if (idx >= UI_DUMP_MAX_ELEMENTS) {
            sb.appendLine("[truncated: more elements omitted; scroll or take a screenshot]")
            break
        }
    }
    return sb.toString().trimEnd().ifEmpty { "[no interactive/labeled elements found]" }
}

/** 获取当前界面控件树（需 root/Shizuku）。官方 observe 同款紧凑元素列表，默认直出，超限可按行区间看全。 */
internal fun buildUiDumpTool(context: Context, executor: ShellExecutor): Tool {
    val lastSnapshot = AtomicReference<File?>(null)

    fun readRange(snapshot: String?, fromLine: Int?, toLine: Int?): String? {
        // 显式指定 snapshot 时必须严格校验：不存在就报 error，不能静默回退到最近快照
        val f = if (snapshot != null) {
            File(snapshot).takeIf(File::isFile) ?: return null
        } else {
            lastSnapshot.get()?.takeIf(File::isFile) ?: return null
        }
        return ToolSnapshot.range(f, fromLine ?: 1, toLine)
    }

    return Tool(
        name = "ui_dump",
        description = "列出当前屏幕的可交互/有文字元素（需 root/Shizuku）。格式 `[index] Class \"label\" #id flags @(x,y)`，坐标为屏幕像素，与 tap/swipe 一致；省略无文字/无id/无交互属性的容器节点，超 150 个会截断。过大时给摘要，传 from_line/to_line 按行区间读全文。Params: from_line, to_line, snapshot(可选旧快照路径)。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("from_line", buildJsonObject { put("type", "number"); put("description", "从快照第几行开始读（1 起）") })
                    put("to_line", buildJsonObject { put("type", "number"); put("description", "读到第几行（默认 from_line+199）") })
                    put("snapshot", buildJsonObject { put("type", "string"); put("description", "指定快照路径，默认最近一次") })
                }
            )
        },
        execute = execute@ {
            val p = it.jsonObject
            fun num(k: String): Int? = p[k]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val fromLine = num("from_line")
            val toLine = num("to_line")
            val snapshot = p["snapshot"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

            if (fromLine != null || (toLine != null && snapshot != null)) {
                val text = readRange(snapshot, fromLine, toLine)
                    ?: return@execute listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "没有可用快照，请先不带 from_line 调用一次 ui_dump")
                    }.toString()))
                return@execute listOf(UIMessagePart.Text(text))
            }

            // 界面有动画/视频时 uiautomator dump 会报 "could not get idle state"，
            // 稍等重试通常就能成功。重试 2 次后再判定失败，避免把可恢复的忙碌误报成"界面没控件"。
            var r = executor.execute(
                "uiautomator dump /data/local/tmp/ui_dump.xml >/dev/null 2>&1; cat /data/local/tmp/ui_dump.xml 2>/dev/null",
                timeoutMillis = 60_000,
                mode = executor.preferredMode(),
            )
            var attempts = 1
            while (attempts < 3 && r.output.isBlank()) {
                kotlinx.coroutines.delay(300)
                r = executor.execute(
                    "uiautomator dump /data/local/tmp/ui_dump.xml >/dev/null 2>&1; cat /data/local/tmp/ui_dump.xml 2>/dev/null",
                    timeoutMillis = 60_000,
                    mode = executor.preferredMode(),
                )
                attempts++
            }
            // 失败时必须明确报错：返回空串 + exit_code=0 会让模型误判"界面没有控件"
            if (r.output.isBlank()) {
                return@execute listOf(UIMessagePart.Text(buildJsonObject {
                    put("error", "获取控件树失败")
                    put("reason", "界面未进入空闲状态，可能有动画或视频正在播放")
                    put("suggestion", "等界面静止后重试")
                    put("attempts", attempts)
                    // 这里不报 exit_code：dump 失败但后续 cat 成功时它是 0，与 error 并存会让模型困惑
                }.toString()))
            }

            val slim = compactUiDump(r.output)
            val file = File(ToolSnapshot.dir(context), "ui_dump_${System.currentTimeMillis()}.txt")
            ToolSnapshot.save(file, slim)
            lastSnapshot.set(file)

            // 紧凑列表通常 2-3KB，直接返回全文，省去多一轮；超大才给摘要
            val text = if (slim.length <= UI_DUMP_INLINE_CHARS) {
                slim
            } else {
                ToolSnapshot.summary(file, keyLines = { it.startsWith('[') }, tailLines = 60)
            }
            listOf(UIMessagePart.Text(text))
        }
    )
}

/** 截屏（需 root/Shizuku）。 */
internal fun buildScreenshotTool(context: Context, executor: ShellExecutor): Tool = Tool(
    name = "screenshot",
    description = "截屏（需 root/Shizuku）。返回图片本身，可直接查看屏幕内容。",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val mode = executor.preferredMode()
        val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
        val out = File(dir, "screen_${System.currentTimeMillis()}.png")
        val r = executor.execute(
            "screencap -p ${out.absolutePath.shellQuote()} 2>&1",
            timeoutMillis = 60_000,
            mode = mode,
        )
        val text = buildJsonObject {
            put("mode", mode.name.lowercase())
            put("exit_code", r.exitCode)
            put("path", out.absolutePath)
            put("exists", out.exists())
            put("size", if (out.exists()) out.length() else 0)
            if (r.output.isNotBlank()) put("output", r.output.take(2_000))
        }.toString()
        // 截图是二进制文件，只回路径模型看不到内容；转成聊天图片部件回传。
        val bytes = runCatching { if (out.exists() && out.length() > 0) out.readBytes() else null }.getOrNull()
        // 原图已经复制进 upload 目录，这份临时 PNG 没用了必须删掉：
        // 每张约 1.5MB，不删会无限堆积。文件由 root 的 screencap 生成，
        // App 自己 delete() 删不掉（属主是 root），只能借 shell 权限删。
        runCatching {
            if (!out.delete()) {
                executor.execute(
                    "rm -f ${out.absolutePath.shellQuote()} 2>/dev/null",
                    timeoutMillis = 5_000,
                    mode = mode,
                )
            }
        }
        if (bytes == null) {
            listOf(UIMessagePart.Text(text))
        } else {
            val filesManager = runCatching { getKoin().get<FilesManager>() }.getOrNull()
            val uris = filesManager?.createChatFilesByByteArrays(listOf(bytes), displayName = out.name)
            if (uris.isNullOrEmpty()) {
                listOf(UIMessagePart.Text(text))
            } else {
                listOf(UIMessagePart.Image(url = uris.first().toString()), UIMessagePart.Text(text))
            }
        }
    }
)
