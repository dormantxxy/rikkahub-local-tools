package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

private val EXPERT_TAG_ESCAPE = Regex("""(?i)<(?=\s*/?\s*expert_result)""")

/** 专家子代理运行结果：text 为给主模型的正文，status 为机器可读状态（ok / timeout / step_limit / awaiting_approval / paused / error / removed） */
data class ExpertRunOutcome(val text: String, val status: String)

/**
 * 生成严格单射且跨轮稳定的专家派发标签（零 UUID）：
 * 重名（忽略大小写）组按全量列表顺序加 #1/#2 后缀，再与所有已占用标签查重直到不撞车（防止本名含 #1 的专家碰撞）；空名给唯一合成名。
 */
fun dispatchLabels(allExperts: List<Expert>): Map<Uuid, String> {
    val used = mutableSetOf<String>()
    val result = LinkedHashMap<Uuid, String>()
    val groups = allExperts.groupBy { it.name.trim().lowercase() }
    for (e in allExperts) {
        val rawName = e.name.trim()
        val group = groups[rawName.lowercase()].orEmpty()
        var candidate = when {
            rawName.isEmpty() -> "未命名专家"
            group.size > 1 -> "$rawName #${group.indexOfFirst { it.id == e.id } + 1}"
            else -> rawName
        }
        var suffix = 2
        while (candidate.lowercase() in used) {
            candidate = if (group.size > 1 || rawName.isEmpty()) "$candidate~$suffix" else "${rawName} #$suffix"
            suffix++
        }
        used += candidate.lowercase()
        result[e.id] = candidate
    }
    return result
}

private fun escapeXmlAttr(s: String): String =
    s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

fun buildExpertDispatchTool(
    experts: List<Expert>,
    teams: List<me.rerere.rikkahub.data.model.ExpertTeam> = emptyList(),
    labels: Map<Uuid, String> = dispatchLabels(experts),
    isExpertAvailable: (Uuid) -> Boolean = { true },
    removedExpertsBlock: () -> String = { "" },
    runExpert: suspend (toolCallId: String, expert: Expert, task: String) -> ExpertRunOutcome,
): Tool {
    fun labelOf(e: Expert): String = labels[e.id]?.takeIf { it.isNotBlank() } ?: e.name.trim().ifBlank { "专家" }
    fun textJson(content: String) = listOf(UIMessagePart.Text(content))

    suspend fun handle(toolCallId: String, args: JsonElement): List<UIMessagePart> {
        val obj = args as? JsonObject
            ?: return textJson(buildJsonObject { put("ok", false); put("error", "参数必须是 JSON 对象") }.toString())
        val raw = ((obj["expert"] ?: obj["expert_id"]) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val message = ((obj["message"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
        val availableExperts = experts.filter { isExpertAvailable(it.id) }
        val availableByLabel = availableExperts.associateBy { labelOf(it).lowercase() }
        val allByLabel = experts.associateBy { labelOf(it).lowercase() }

        val expert: Expert? = when {
            raw.isEmpty() -> null
            availableByLabel.containsKey(raw.lowercase()) -> availableByLabel[raw.lowercase()]
            allByLabel.containsKey(raw.lowercase()) -> allByLabel[raw.lowercase()]
            else -> {
                val sameName = availableExperts.filter { it.name.trim().isNotBlank() && it.name.trim().equals(raw, ignoreCase = true) }
                when {
                    sameName.size == 1 -> sameName.first()
                    sameName.size > 1 -> {
                        val candidates = sameName.map { labelOf(it) }
                        return textJson(buildJsonObject {
                            put("ok", false)
                            put("error", "有 ${sameName.size} 个同名专家，请改用清单中带序号的名字")
                            putJsonArray("candidates") { candidates.forEach { add(it) } }
                        }.toString())
                    }
                    else -> experts.firstOrNull { it.id.toString() == raw }
                }
            }
        }

        if (expert == null) {
            val team = teams.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.id.toString() == raw }
            if (team != null) {
                val members = team.expertIds.mapNotNull { id -> availableExperts.firstOrNull { it.id == id } }.map { labelOf(it) }
                return textJson(buildJsonObject {
                    put("ok", false)
                    put("error", "「$raw」是专家团名称，不是单个专家。请改派团内一位具体成员")
                    putJsonArray("members") { members.forEach { add(it) } }
                }.toString())
            }
            val availNames = availableExperts.map { labelOf(it) }.distinct()
            return textJson(buildJsonObject {
                put("ok", false)
                put(
                    "error",
                    if (raw.isEmpty()) "expert 参数不能为空，请填可用专家清单中的名字"
                    else "没有名为「$raw」的专家。可用专家：${availNames.joinToString("、")}。请照抄一个名字重发，或直接回答用户",
                )
            }.toString())
        }

        if (!isExpertAvailable(expert.id)) {
            return textJson(buildJsonObject {
                put("status", "removed")
                put("error", "专家 ${expert.name} 已被用户移除，禁止重试。请改派其他可用专家，或直接回答用户。")
            }.toString())
        }

        if (message.isBlank()) {
            return textJson(buildJsonObject { put("ok", false); put("error", "message 不能为空：写清目标、必要背景与文件路径、约束与预期产出") }.toString())
        }

        val outcome = runExpert(toolCallId, expert, message)
        val cleanText = outcome.text.trim().replaceLoneSurrogates()
        if (outcome.status == "removed" || cleanText.startsWith("专家已被用户移除")) {
            return textJson(buildJsonObject {
                put("status", "removed")
                put("error", cleanText.ifBlank { "专家已被用户移除" })
            }.toString())
        }
        val status = when (outcome.status) {
            "ok", "timeout", "step_limit", "awaiting_approval", "paused", "error" -> outcome.status
            else -> "ok"
        }
        val text = EXPERT_TAG_ESCAPE.replace(cleanText) { "&lt;" + it.value.substring(1) }
        return listOf(
            UIMessagePart.Text(
                "<expert_result name=\"" + escapeXmlAttr(labelOf(expert)) + "\" status=\"" + status + "\">\n" +
                    text.ifBlank { "（专家没有返回文本结果）" } + "\n</expert_result>",
            ),
        )
    }

    return Tool(
        name = "send_message",
        description = """
            把子任务派发给清单里的一位专家，等待其在独立上下文中完成后返回最终结果。
            expert：原样照抄可用专家清单里的专家名字（含可能的 # 序号后缀），不要填团名或自编名字。
            message：完整、自包含的任务说明（目标、必要背景与文件路径、约束、期望产出），专家看不到当前对话历史。
        """.trimIndent(),
        parallelizable = true,
        execute = { args -> handle(Uuid.random().toString(), args) },
        executeWithId = { toolCallId, args -> handle(toolCallId, args) },
        systemPrompt = { _, _ -> removedExpertsBlock() },
        parameters = {
            val availableLabels = experts.filter { isExpertAvailable(it.id) }.map { labelOf(it) }.distinct()
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("expert", buildJsonObject {
                        put("type", "string")
                        val hint = if (availableLabels.isEmpty()) {
                            "目标专家的名字，与可用专家清单中的名字完全一致"
                        } else {
                            "目标专家的名字（可选：${availableLabels.take(20).joinToString("、")}）"
                        }
                        put("description", hint)
                        if (availableLabels.isNotEmpty()) {
                            putJsonArray("enum") { availableLabels.forEach { add(it) } }
                        }
                    })
                    put("message", buildJsonObject {
                        put("type", "string")
                        put("description", "完整自包含的子任务说明（专家看不到当前对话历史）")
                    })
                },
                required = listOf("expert", "message"),
            )
        },
    )
}
