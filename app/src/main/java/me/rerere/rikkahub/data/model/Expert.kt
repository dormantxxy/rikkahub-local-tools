package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.local.LenientNullableLocalToolOptionListSerializer
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import kotlin.uuid.Uuid

/**
 * 专家：可被当前对话召唤的子代理。
 *
 * 编排者（当前对话的主模型）通过 `send_message` 把子任务派发过来，专家在自己的上下文里跑完，
 * 只把最终结果回传给编排者，中间的工具调用不进入主对话。
 *
 * 模型、工具、技能留空时继承会话助手的配置；执行步数与主对话一致，不单独限制。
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
    /** null 表示继承会话助手的工具；未知类型（其他分支新增的工具）反序列化时丢弃，避免启动失败 */
    @Serializable(with = LenientNullableLocalToolOptionListSerializer::class)
    val localTools: List<LocalToolOption>? = null,
    /**
     * 专家自己的技能集合；不配置就是没有技能，不继承会话助手的。
     *
     * 可空是为了兼容早期版本写入的 `"enabledSkills": null`，null 按空集合处理。
     */
    val enabledSkills: Set<String>? = null,
)

/**
 * 专家实际使用的系统提示词：自己写了就用，没写给一个最小角色说明。
 *
 * 子代理与单专家直接对话共用；不要拿主对话助手的提示词，里面是编排者的规则。
 */
fun Expert.resolvedSystemPrompt(): String = systemPrompt.ifBlank {
    buildString {
        append("你是「").append(name.ifBlank { "专家" }).append("」")
        if (description.isNotBlank()) append("：").append(description)
        append("。你由编排者派发子任务，看不到主对话历史，只负责本次 message 交代的这一件事。").append("\n")
        append("- 直接交付完整可用的结果：不寒暄、不复述任务、不反问提问（无人回答）。").append("\n")
        append("- 信息不足时按最合理的假设完成，并在结果末尾用一行「假设：…」标注。").append("\n")
        append("- 缺少无法假设的关键输入（凭据、未提供的私有文件等）时，用一行「无法完成：缺 …；已确认 …；建议 …」说明卡点，交给编排者接手，不编造结果。")
    }
}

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
    /**
     * 主理人提示词（团队流程）：身份 + 工作流路由 + 阶段流转 + 质量关卡。
     * 召唤该团时注入系统提示词，主对话模型按它调度团内成员；空则用默认的团队规则。
     */
    val leadPrompt: String = "",
)
