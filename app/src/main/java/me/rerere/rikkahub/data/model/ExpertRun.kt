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
