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

/** 获取当前界面控件树（需 root/Shizuku）。 */
internal fun buildUiDumpTool(executor: ShellExecutor): Tool = Tool(
    name = "ui_dump",
    description = "获取当前 Android 界面的 UI 控件树 XML（需 root/Shizuku）。",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        // 界面有动画/视频时 uiautomator dump 会报 "could not get idle state"，
        // 稍等重试通常就能成功。重试 2 次后再判定失败，避免把可恢复的忙碌误报成"界面没控件"。
        var r = executor.execute(
            "uiautomator dump /data/local/tmp/ui_dump.xml >/dev/null 2>&1; cat /data/local/tmp/ui_dump.xml 2>/dev/null | head -c 200000",
            timeoutMillis = 60_000,
            mode = executor.preferredMode(),
        )
        var attempts = 1
        while (attempts < 3 && r.output.isBlank()) {
            kotlinx.coroutines.delay(300)
            r = executor.execute(
                "uiautomator dump /data/local/tmp/ui_dump.xml >/dev/null 2>&1; cat /data/local/tmp/ui_dump.xml 2>/dev/null | head -c 200000",
                timeoutMillis = 60_000,
                mode = executor.preferredMode(),
            )
            attempts++
        }
        // 失败时必须明确报错：返回空串 + exit_code=0 会让模型误判"界面没有控件"
        val text = if (r.output.isBlank()) {
            buildJsonObject {
                put("error", "获取控件树失败")
                put("reason", "界面未进入空闲状态，可能有动画或视频正在播放")
                put("suggestion", "等界面静止后重试")
                put("attempts", attempts)
                // 这里不报 exit_code：dump 失败但后续 cat 成功时它是 0，与 error 并存会让模型困惑
            }.toString()
        } else r.output.take(200_000)
        listOf(UIMessagePart.Text(text))
    }
)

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
