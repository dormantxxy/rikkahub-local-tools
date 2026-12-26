package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import kotlin.uuid.Uuid

private const val DEFAULT_EXPERT_ICON = "users"

/**
 * 「AI 生成专家」开启时才注册的两个工具：模型按用户要求创建专家 / 专家团，效果和手动新建一样。
 *
 * 只写进设置里的专家 / 专家团列表，不自动选中：用户在召唤面板里勾选后才进入当前对话、暴露给模型。
 * 未开启时不调用本函数，任何相关工具与提示都不会出现在请求里。
 */
internal fun buildExpertCreatorTools(settingsStore: SettingsStore): List<Tool> {
    fun errorText(message: String): List<UIMessagePart> =
        listOf(UIMessagePart.Text(buildJsonObject { put("error", message) }.toString()))

    fun resultText(message: String): List<UIMessagePart> =
        listOf(UIMessagePart.Text(message))

    val createExpert = Tool(
        name = "create_expert",
        description = """
            新建一个专家并加入专家列表（等同用户手动新建）。用户要求生成/创建专家时调用，可以连续调用任意多次。
            name 为专家名称；description 是简短介绍；systemPrompt 写该专家的角色、做事方式与输出要求；
            icon 可选（传英文图标标识，不传用默认图标）。
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("name", buildJsonObject {
                        put("type", "string")
                        put("description", "专家名称（必填）")
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("description", "一句话介绍这位专家做什么")
                    })
                    put("systemPrompt", buildJsonObject {
                        put("type", "string")
                        put("description", "专家的系统提示词：角色、工作方式、输出要求")
                    })
                    put("icon", buildJsonObject {
                        put("type", "string")
                        put("description", "可选图标标识，不传用默认图标")
                    })
                },
                required = listOf("name"),
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (name.isBlank()) {
                errorText("name 不能为空")
            } else {
                val description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val systemPrompt = obj["systemPrompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val icon = obj["icon"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    .ifBlank { DEFAULT_EXPERT_ICON }
                val expert = Expert(
                    id = Uuid.random(),
                    name = name,
                    icon = icon,
                    description = description,
                    systemPrompt = systemPrompt,
                )
                settingsStore.update { it.copy(experts = it.experts + expert) }
                resultText("已创建专家「$name」（expert_id=${expert.id}），已加入专家列表，未自动选中。")
            }
        },
    )

    val createExpertTeam = Tool(
        name = "create_expert_team",
        description = """
            新建一个专家团并加入专家团列表（等同用户手动新建）。用户要求生成/创建专家团时调用，可以连续调用任意多次。
            name 为团名；description 是简介；leadPrompt 是主理人的工作流程/团队规则；
            members 至少一位成员，每位成员可传已有专家的 expert_id，或直接给 name/description/systemPrompt（会自动新建为专家）、icon 可选。
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("name", buildJsonObject {
                        put("type", "string")
                        put("description", "专家团名称（必填）")
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("description", "一句话介绍这个团做什么")
                    })
                    put("leadPrompt", buildJsonObject {
                        put("type", "string")
                        put("description", "主理人提示词：分工、流程、质检退回规则")
                    })
                    put("members", buildJsonObject {
                        put("type", "array")
                        put("description", "成员列表，至少一位")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("expert_id", buildJsonObject {
                                    put("type", "string")
                                    put("description", "已有专家的 id（传了就复用，其它字段可省）")
                                })
                                put("name", buildJsonObject { put("type", "string") })
                                put("description", buildJsonObject { put("type", "string") })
                                put("systemPrompt", buildJsonObject { put("type", "string") })
                                put("icon", buildJsonObject { put("type", "string") })
                            })
                        })
                    })
                },
                required = listOf("name", "members"),
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val members = obj["members"] as? JsonArray ?: JsonArray(emptyList())
            if (name.isBlank()) {
                errorText("name 不能为空")
            } else if (members.isEmpty()) {
                errorText("members 不能为空，至少给一位成员")
            } else {
                val description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val leadPrompt = obj["leadPrompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val currentSettings = settingsStore.settingsFlow.value
                val memberIds = mutableListOf<Uuid>()
                val newExperts = mutableListOf<Expert>()
                val memberNames = mutableListOf<String>()

                for (raw in members) {
                    val memberObj = raw as? JsonObject ?: continue
                    val expertId = memberObj["expert_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val memberName = memberObj["name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val existing = when {
                        expertId.isNotBlank() -> currentSettings.experts.firstOrNull { it.id.toString() == expertId }
                            ?: currentSettings.experts.firstOrNull {
                                it.name.isNotBlank() && it.name.equals(expertId, ignoreCase = true)
                            }

                        memberName.isNotBlank() -> currentSettings.experts.firstOrNull {
                            it.name.isNotBlank() && it.name.equals(memberName, ignoreCase = true)
                        }

                        else -> null
                    }
                    if (existing != null) {
                        if (existing.id !in memberIds) {
                            memberIds += existing.id
                            memberNames += existing.name.ifBlank { "未命名专家" }
                        }
                        continue
                    }
                    if (memberName.isBlank()) continue
                    val member = Expert(
                        id = Uuid.random(),
                        name = memberName,
                        icon = memberObj["icon"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                            .ifBlank { DEFAULT_EXPERT_ICON },
                        description = memberObj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
                        systemPrompt = memberObj["systemPrompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
                    )
                    newExperts += member
                    memberIds += member.id
                    memberNames += member.name
                }
                if (memberIds.isEmpty()) {
                    errorText("members 里没有可用的成员（缺少 name 或 expert_id）")
                } else {
                    val team = ExpertTeam(
                        id = Uuid.random(),
                        icon = newExperts.firstOrNull()?.icon ?: DEFAULT_EXPERT_ICON,
                        name = name,
                        description = description,
                        leadPrompt = leadPrompt,
                        expertIds = memberIds,
                    )
                    settingsStore.update { settings ->
                        settings.copy(
                            experts = settings.experts + newExperts,
                            expertTeams = settings.expertTeams + team,
                        )
                    }
                    resultText(
                        "已创建专家团「$name」（team_id=${team.id}，成员：${memberNames.joinToString("、")}），" +
                            "已加入专家团列表，未自动选中。"
                    )
                }
            }
        },
    )

    return listOf(createExpert, createExpertTeam)
}
