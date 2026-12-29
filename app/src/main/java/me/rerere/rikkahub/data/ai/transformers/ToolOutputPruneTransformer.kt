package me.rerere.rikkahub.data.ai.transformers

import java.util.Locale
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * 发送前把较早的大块工具输出换成一行占位，降低长对话每轮重发历史的令牌开销。
 *
 * 只改发给模型的副本：数据库和界面里的原文不动，工具调用和结果仍然成对（只替换 output 的内容）。
 * 当前这一轮（最后一条真实用户消息之后）的工具输出一律保留，模型接着干活时还要用；
 * 小输出也一律不动（占位和原文差不多长，裁了反而丢信息）。
 *
 * 截断点用滞回确定，和 limitContext 的思路一致：这一轮之前的大输出不超过 [PRUNE_THRESHOLD] 条时不动，
 * 超过后一次裁掉若干条，让保留数落回 [PRUNE_KEEP, PRUNE_THRESHOLD) 区间；
 * 之后连续多次工具调用里截断点不变，请求前缀保持稳定，能命中提示词缓存。
 */
object ToolOutputPruneTransformer {
    /** 这一轮之前的大输出超过这么多条才开始裁剪 */
    const val PRUNE_THRESHOLD = 24

    /** 裁剪后保留最近这么多条大输出原文（阈值和步幅之差） */
    const val PRUNE_KEEP = 12

    /** 小于这个字符数的输出不裁 */
    const val MIN_PRUNE_CHARS = 1000

    private const val INPUT_PREVIEW_CHARS = 120
    private val EXIT_CODE_REGEX = Regex("\"exit_code\"\\s*:\\s*(-?\\d+)")

    /**
     * 把 [messages] 里较早的大块工具输出换成一行占位；没超过阈值时原样返回。
     * 调用方负责判断设置里的开关（压缩摘要请求不裁剪，保留原文）。
     */
    internal fun prune(messages: List<UIMessage>): List<UIMessage> {
        // 当前这一轮从最后一条真实用户消息开始；合成的提醒/注入消息、压缩检查点都不算
        val turnStart = messages.indexOfLast {
            it.role == MessageRole.USER && !it.isSynthetic && !it.isContextCheckpoint
        }
        if (turnStart < 0) return messages

        // 按出现顺序列出这一轮之前所有已执行的大输出工具（索引：消息下标、part 下标）
        val candidates = mutableListOf<Pair<Int, Int>>()
        for (messageIndex in 0 until turnStart) {
            messages[messageIndex].parts.forEachIndexed { partIndex, part ->
                if (part is UIMessagePart.Tool && part.isExecuted && part.isLargeOutput()) {
                    candidates += messageIndex to partIndex
                }
            }
        }
        val total = candidates.size
        if (total <= PRUNE_THRESHOLD) return messages

        val stride = PRUNE_THRESHOLD - PRUNE_KEEP
        // 滞回：每越过一级台阶裁掉 stride 条，台阶之内截断点不动
        val pruneCount = (((total - PRUNE_THRESHOLD) / stride + 1) * stride)
            .coerceAtMost(total - PRUNE_KEEP)

        val stubbed = HashMap<Int, MutableMap<Int, UIMessagePart>>()
        for (index in 0 until pruneCount) {
            val (messageIndex, partIndex) = candidates[index]
            val tool = messages[messageIndex].parts[partIndex] as UIMessagePart.Tool
            stubbed.getOrPut(messageIndex) { mutableMapOf() }[partIndex] =
                tool.copy(output = listOf(UIMessagePart.Text(omittedToolOutputNote(tool))))
        }
        return messages.mapIndexed { messageIndex, message ->
            val parts = stubbed[messageIndex] ?: return@mapIndexed message
            message.copy(parts = message.parts.mapIndexed { partIndex, part -> parts[partIndex] ?: part })
        }
    }

    private fun UIMessagePart.Tool.isLargeOutput(): Boolean {
        // 专家派发结果可能很长且后续仍需引用，保持完整不替换为占位行
        if (toolName == "send_message") return false
        if (output.any { it is UIMessagePart.Image }) return true
        val chars = output.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length }
        return chars >= MIN_PRUNE_CHARS
    }

    private fun omittedToolOutputNote(tool: UIMessagePart.Tool): String {
        val text = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val images = tool.output.count { it is UIMessagePart.Image }
        // run_shell / run_cli 这类 JSON 输出带上退出码，模型能看出成功还是失败。
        // 只在前 200 个字符里找，避免为了一条占位把整段大输出解析一遍。
        val exitCode = EXIT_CODE_REGEX.find(text.take(200))?.groupValues?.get(1)?.toIntOrNull()
        val preview = tool.input.replace(Regex("\\s+"), " ").trim().let {
            if (it.length > INPUT_PREVIEW_CHARS) it.take(INPUT_PREVIEW_CHARS) + "…" else it
        }
        return buildString {
            append("[Tool output omitted to save context: ")
            append(tool.toolName)
            if (preview.isNotEmpty()) {
                append(' ')
                append(preview)
            }
            append(" — ")
            append(formatToolOutputSize(text.length))
            if (images > 0) {
                append(", ")
                append(images)
                append(" image(s)")
            }
            if (exitCode != null) {
                append(", exit=")
                append(exitCode)
            }
            append("; re-run the tool if you need the full output]")
        }
    }

    private fun formatToolOutputSize(chars: Int): String {
        if (chars < 1024) return "$chars B"
        return String.format(Locale.ROOT, "%.1f KB", chars / 1024.0)
    }
}
