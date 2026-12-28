package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

/** 专家运行中的一步：思考 / 回复文本 / 工具调用 */
@Serializable
data class ExpertRunStep(
    /** reasoning | text | tool */
    val type: String = "",
    /** 思考或回复文本（reasoning / text） */
    val text: String = "",
    val toolName: String = "",
    val toolCallId: String = "",
    /** 工具入参 JSON 文本 */
    val input: String = "",
    /** 工具输出文本 */
    val output: String = "",
    /** 工具状态：pending | running | done | error */
    val status: String = "",
    val startedAt: Long = 0L,
    val finishedAt: Long? = null,
)

/** 一次专家运行的完整记录，主键就是主对话里 send_message 的 toolCallId */
@Serializable
data class ExpertRun(
    val id: String,
    val conversationId: String = "",
    val expertId: String = "",
    val expertName: String = "",
    val expertIcon: String = "",
    val modelName: String = "",
    /** running | completed | failed | timeout | cancelled | removed_by_user | interrupted | awaiting_approval | step_limit | paused */
    val status: String = "running",
    val steps: List<ExpertRunStep> = emptyList(),
    val error: String = "",
    val createdAt: Long = 0L,
    val finishedAt: Long? = null,
) {
    val isRunning: Boolean get() = status == "running"
}

/** 存在 [me.rerere.ai.ui.UIMessagePart.Tool.metadata] 里的专家运行详情 key；只供本地界面展示，Provider 发给模型时不读它 */
internal const val EXPERT_RUN_METADATA_KEY = "expertRun"

private val expertRunPayloadJson = kotlinx.serialization.json.Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** 编码成一整段 JSON 字符串：主会话加载消息时只读字符串本身，不解析里面的步骤对象，点开详情才解码 */
internal fun encodeExpertRunPayload(run: ExpertRun): String =
    expertRunPayloadJson.encodeToString(ExpertRun.serializer(), run)

internal fun decodeExpertRunPayload(raw: String?): ExpertRun? {
    if (raw.isNullOrBlank()) return null
    return runCatching { expertRunPayloadJson.decodeFromString(ExpertRun.serializer(), raw) }.getOrNull()
}
