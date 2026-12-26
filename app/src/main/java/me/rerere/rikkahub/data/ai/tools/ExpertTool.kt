package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.utils.replaceLoneSurrogates

/** 任何 <expert_result ...> / </expert_result> 形态的标签前缀都转义，防正文提前闭合或伪造块 */
private val EXPERT_TAG_ESCAPE = Regex("(?i)<(?=\\s*/?\\s*expert_result)")

/** 派发给专家的结果正文上限，超出部分截断：主对话只需要结论，不需要专家的整段过程 */
private const val MAX_EXPERT_RESULT_CHARS = 12_000

/**
 * 编排者把子任务派发给专家用的工具。
 *
 * [runExpert] 负责真正跑子代理并返回最终文本；专家在自己的上下文里执行，工具调用不会写进主对话，
 * 主对话只留下这一条工具结果，避免长任务把上下文撑爆。
 *
 * 标记了 [Tool.parallelizable]：同一步里多个 send_message 会被 AgentLoop 并发执行（最多 3 个同时跑），
 * 并通过 [Tool.executeWithId] 拿到 toolCallId，给专家运行记录（expert_runs）当主键。
 */
fun buildExpertDispatchTool(
    experts: List<Expert>,
    runExpert: suspend (toolCallId: String, expert: Expert, task: String) -> String,
): Tool {
    suspend fun handle(toolCallId: String, args: JsonElement): List<UIMessagePart> {
        val obj = args.jsonObject
        val expertId = obj["expert_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val message = obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val expert = experts.firstOrNull { it.id.toString() == expertId }
            // 模型偶尔会把 name 当 id 传过来，按名字兜底匹配一次
            ?: experts.firstOrNull { it.name.isNotBlank() && it.name.equals(expertId, ignoreCase = true) }
        return when {
            expert == null -> listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "未知的 expert_id：$expertId")
                        put("available_experts", experts.joinToString { "${it.id}(${it.name})" })
                    }.toString()
                )
            )

            message.isBlank() -> listOf(
                UIMessagePart.Text(buildJsonObject { put("error", "message 不能为空") }.toString())
            )

            else -> {
                val raw = runExpert(toolCallId, expert, message).trim()
                val truncated = if (raw.length > MAX_EXPERT_RESULT_CHARS) {
                    raw.take(MAX_EXPERT_RESULT_CHARS).replaceLoneSurrogates() + "\n…（结果过长，已截断）"
                } else {
                    raw.replaceLoneSurrogates()
                }
                // 正文里任何标签形态都转义，防止提前闭合标签或伪造新的 <expert_result> 块
                val text = EXPERT_TAG_ESCAPE.replace(truncated) { "&lt;" + it.value.substring(1) }
                listOf(
                    UIMessagePart.Text(
                        buildString {
                            append("<expert_result expert_id=\"")
                            append(expert.id)
                            append("\" name=\"")
                            append(
                                expert.name
                                    .replace("&", "&amp;")
                                    .replace("\"", "&quot;")
                                    .replace("<", "&lt;")
                                    .replace(">", "&gt;")
                            )
                            append("\">\n")
                            append(text.ifBlank { "（专家没有返回文本结果）" })
                            append("\n</expert_result>")
                        }
                    )
                )
            }
        }
    }

    return Tool(
        name = "send_message",
        description = """
            把子任务派发给指定专家，等待它在独立上下文中完成后返回结果。
            专家看不到当前对话的历史，因此 message 要写成完整、自包含的任务说明。
            expert_id 必须是「可用专家」列表里列出的 id（写名字也可以）。
            互不依赖的任务可以在同一步里一次发出多个 send_message 调用并行派发。
        """.trimIndent(),
        parallelizable = true,
        execute = { args -> handle(kotlin.uuid.Uuid.random().toString(), args) },
        executeWithId = { toolCallId, args -> handle(toolCallId, args) },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("expert_id", buildJsonObject {
                        put("type", "string")
                        put("description", "目标专家的 id")
                    })
                    put("message", buildJsonObject {
                        put("type", "string")
                        put("description", "派发给专家的完整任务说明（专家看不到当前对话）")
                    })
                },
                required = listOf("expert_id", "message"),
            )
        },
    )
}
