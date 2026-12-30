package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.localtools.ShellExecutor
import me.rerere.rikkahub.data.localtools.shellQuote
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** 读取 Android 日志（logcat，需要 root/Shizuku）。全文落盘快照，默认给摘要，按行区间可取回全文。 */
internal fun buildLogcatTool(executor: ShellExecutor, snapshotDir: () -> File): Tool {
    // 最近一次生成的快照：模型传 from_line / to_line 时直接续读同一份，行号稳定。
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
        name = "logcat",
        description = "读取 Android 日志（需 root/Shizuku）。全文存快照，默认返回摘要；传 from_line/to_line 按行区间读全文，重复直到覆盖总行数。Params: lines(可选行数，不传=全部缓冲), level(可选最低级别 V/D/I/W/E，默认 V), filter(可选关键字/tag/包名，等价于 grep -i), from_line, to_line, snapshot(可选旧快照路径)。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("lines", buildJsonObject { put("type", "number"); put("description", "拉取行数（不传=全部缓冲）") })
                    put("level", buildJsonObject { put("type", "string"); put("description", "最低优先级 V/D/I/W/E（默认 V）") })
                    put("filter", buildJsonObject { put("type", "string"); put("description", "过滤关键字/tag/包名，等价于 grep -i") })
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

            // 只要指定了行区间，就续读现有快照，不重新拉日志（行号才不会漂）
            if (fromLine != null || (toLine != null && snapshot != null)) {
                val text = readRange(snapshot, fromLine, toLine)
                    ?: return@execute listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "没有可用快照，请先不带 from_line 调用一次 logcat")
                    }.toString()))
                return@execute listOf(UIMessagePart.Text(text))
            }

            val lines = num("lines")?.coerceAtLeast(10)
            val level = p["level"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.uppercase()?.takeIf { it in setOf("V", "D", "I", "W", "E") }
            val filter = p["filter"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val dir = snapshotDir()
            val fullFile = File(dir, "logcat_${System.currentTimeMillis()}.txt")
            // -t 必须放在 *:level 之前：logcat 把 -t 后面的参数当过滤 spec，
            // 若写成 `*:E -t 20` 会得到 0 行（实测）。
            // 直接重定向到文件：绕开 ShellExecutor 的 2MB stdout 捕获上限，日志再大也一字不丢。
            val cmd = buildString {
                append("logcat -b all -d -v brief")
                if (lines != null) append(" -t ").append(lines)
                if (level != null) append(" *:").append(level)
                append(" > ").append(fullFile.absolutePath.shellQuote()).append(" 2>&1")
            }
            val r = executor.execute(cmd, timeoutMillis = 60_000, mode = executor.preferredMode())

            var file = fullFile
            if (filter != null) {
                val fFile = File(dir, "logcat_filtered_${System.currentTimeMillis()}.txt")
                val needle = filter.lowercase()
                // 流式写出，避免宽泛关键字（如单字母）把几十万行一次性 join 进堆内存
                runCatching {
                    fullFile.useLines { seq ->
                        fFile.printWriter().use { w ->
                            seq.filter { it.contains(needle, ignoreCase = true) }.forEach(w::println)
                        }
                    }
                }
                file = fFile
            }
            lastSnapshot.set(file)

            if (r.exitCode != 0 && !file.exists()) {
                return@execute listOf(UIMessagePart.Text(buildJsonObject {
                    put("exit_code", r.exitCode)
                    put("error", "logcat 执行失败")
                    put("stderr", r.output)
                }.toString()))
            }

            // 两级关键行：崩溃/异常栈进独立高优预算，普通 E/ 噪音单独限额，互不挤占
            val priorityRe = Regex("""\bFATAL\b|\bException\b|\bANR\b|\bAndroidRuntime\b|\):\s*at\s+""", RegexOption.IGNORE_CASE)
            val minorRe = Regex("""^[EF]/""")
            val body = ToolSnapshot.summary(
                file,
                keyLines = { minorRe.containsMatchIn(it) && !priorityRe.containsMatchIn(it) },
                priorityLines = { priorityRe.containsMatchIn(it) },
            )
            listOf(UIMessagePart.Text(buildJsonObject {
                put("exit_code", r.exitCode)
                put("level", level)
                put("filter", filter)
                put("output", body)
            }.toString()))
        }
    )
}
