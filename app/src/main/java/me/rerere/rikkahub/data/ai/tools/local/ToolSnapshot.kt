package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File

/** 大输出的统一快照：全文落盘，默认只回紧凑摘要，按行区间可逐段取回全文。 */
internal object ToolSnapshot {
    private const val SUMMARY_MAX_CHARS = 12_000
    private const val DEFAULT_RANGE_LINES = 200
    private const val MAX_RANGE_LINES = 1_000
    private const val MAX_RANGE_CHARS = 24_000

    fun dir(context: Context): File =
        File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }

    fun save(file: File, text: String) {
        file.writeText(text)
    }

    /** 默认摘要：元信息 + 关键行 + 末尾若干行 + 用法。单遍流式扫描，摘要本身不撑爆对话。 */
    fun summary(
        file: File,
        keyLines: (String) -> Boolean,
        tailLines: Int = 100,
        keyLineLimit: Int = 100,
        /** 高优关键行（如崩溃栈），优先占用关键行预算，避免被厂商 E/ 噪音挤掉。 */
        priorityLines: (String) -> Boolean = { false },
    ): String {
        val sb = StringBuilder()
        val priority = ArrayList<Pair<Int, String>>()
        val keys = ArrayList<Pair<Int, String>>()
        val tail = ArrayDeque<Pair<Int, String>>()
        var total = 0
        runCatching {
            file.useLines { seq ->
                for (line in seq) {
                    total++
                    if (priority.size < keyLineLimit && priorityLines(line)) {
                        priority.add(total to line)
                    } else if (priority.size + keys.size < keyLineLimit && keyLines(line)) {
                        keys.add(total to line)
                    }
                    if (tailLines > 0) {
                        if (tail.size >= tailLines) tail.removeFirst()
                        tail.addLast(total to line)
                    }
                }
            }
        }
        sb.appendLine("[snapshot: ${file.absolutePath}]")
        sb.appendLine("[lines: $total, chars: ${file.length()}]")
        sb.appendLine("[usage] call this tool with from_line / to_line to read any range (default $DEFAULT_RANGE_LINES lines); repeat until L$total to see the full text. Do NOT cat the snapshot directly.")
        sb.appendLine()

        var budget = SUMMARY_MAX_CHARS
        // 合并后按行号排序：priority 优先占预算，但最终展示仍按原文顺序，便于模型按行区间定位
        val allKeys = (priority + keys).sortedBy { it.first }
        if (allKeys.isNotEmpty()) {
            sb.appendLine("[key lines]")
            for ((idx, line) in allKeys) {
                if (budget <= 0) {
                    sb.appendLine("[... key lines truncated; read ranges for the rest]")
                    break
                }
                val entry = "L$idx: ${line.take(500)}"
                if (entry.length + 1 > budget) {
                    sb.appendLine("[... key lines truncated; read ranges for the rest]")
                    break
                }
                sb.appendLine(entry)
                budget -= entry.length + 1
            }
            sb.appendLine()
        }
        if (tail.isNotEmpty()) {
            sb.appendLine("[last ${tail.size} lines]")
            for ((idx, line) in tail) {
                if (budget <= 0) {
                    sb.appendLine("[... tail truncated]")
                    break
                }
                val entry = "L$idx: ${line.take(500)}"
                if (entry.length + 1 > budget) {
                    sb.appendLine("[... tail truncated]")
                    break
                }
                sb.appendLine(entry)
                budget -= entry.length + 1
            }
        }
        return sb.toString()
    }

    /** 按行区间返回原样内容并带行号，流式读取，末尾附下一段起点。 */
    fun range(file: File, fromLine: Int, toLine: Int?): String {
        val total = runCatching { file.useLines { it.count() } }.getOrDefault(0)
        if (total == 0) return "[snapshot is empty]"
        val from = fromLine.coerceIn(1, total)
        val requestedTo = (toLine ?: (from + DEFAULT_RANGE_LINES - 1)).coerceAtLeast(from)
        val hardTo = (from + MAX_RANGE_LINES - 1).coerceAtMost(requestedTo).coerceAtMost(total)
        val out = StringBuilder()
        var lastLine = from - 1
        var cappedByChars = false
        runCatching {
            file.useLines { seq ->
                var idx = 0
                for (line in seq) {
                    idx++
                    if (idx < from) continue
                    if (idx > hardTo) break
                    val entry = "L$idx: $line\n"
                    // 单行超长时也要至少收一行，否则 end=from-1 会让模型拿 [more] 无限循环
                    if (out.isNotEmpty() && out.length + entry.length > MAX_RANGE_CHARS) {
                        cappedByChars = true
                        break
                    }
                    out.append(entry.take(MAX_RANGE_CHARS - out.length))
                    lastLine = idx
                }
            }
        }
        val end = if (cappedByChars) lastLine.coerceAtLeast(from) else hardTo
        return buildString {
            appendLine("[range L$from-L$end of $total: ${file.absolutePath}]")
            append(out)
            if (end < total) appendLine("[more: pass from_line=${end + 1}]")
            else appendLine("[end of snapshot]")
        }
    }
}
