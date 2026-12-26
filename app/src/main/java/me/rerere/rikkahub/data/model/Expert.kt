package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import kotlin.uuid.Uuid

/**
 * 专家：可被当前对话召唤的子代理。
 *
 * 编排者（当前对话的主模型）通过 `send_message` 把子任务派发过来，专家在自己的上下文里跑完，
 * 只把最终结果回传给编排者，中间的工具调用不进入主对话。
 *
 * 模型、工具、技能留空时继承会话助手的配置；[maxSteps] 是这个子代理最多请求模型的次数。
 */
@Serializable
data class Expert(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    /** hugeicons 图标 key，见 ExpertIconOption；空则用默认图标 */
    val icon: String = "",
    /** 一句话说明专长，编排者据此决定把任务派给谁 */
    val description: String = "",
    val systemPrompt: String = "",
    /** null 表示跟随会话模型 */
    val chatModelId: Uuid? = null,
    val temperature: Float? = null,
    /** 专家自己的深度思考级别 */
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    /** null 表示继承会话助手的工具 */
    val localTools: List<LocalToolOption>? = null,
    /**
     * 专家自己的技能集合；不配置就是没有技能，不继承会话助手的。
     *
     * 可空是为了兼容早期版本写入的 `"enabledSkills": null`，null 按空集合处理。
     */
    val enabledSkills: Set<String>? = null,
    val maxSteps: Int = 24,
)

/**
 * 专家团：一组专家的集合。召唤时把团里全部专家加入当前对话的可用专家。
 */
@Serializable
data class ExpertTeam(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val icon: String = "",
    val description: String = "",
    val expertIds: List<Uuid> = emptyList(),
)
