package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import kotlin.uuid.Uuid

private const val DEFAULT_EXPERT_ICON = "users"
private const val MAX_NAME_LENGTH = 80

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

/**
 * 「AI 生成专家」开启时才注册的两个工具：模型按用户要求创建专家 / 专家团，效果和手动新建一样。
 *
 * 只写进设置里的专家 / 专家团列表，不自动选中：用户在召唤面板里勾选后才进入当前对话、暴露给模型。
 * 未开启时不会调用本函数，任何相关工具与提示都不会出现在请求里。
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
            icon 可选（传英文图标标识，不传用默认图标）。同名专家已存在时不会重复创建，直接返回已有的。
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
            val obj = args as? JsonObject
            if (obj == null) {
                errorText("参数必须是 JSON 对象")
            } else {
                val name = obj.str("name").take(MAX_NAME_LENGTH)
                if (name.isBlank()) {
                    errorText("name 不能为空")
                } else {
                    settingsStore.awaitLoaded()
                    val description = obj.str("description").take(500)
                    val systemPrompt = obj.str("systemPrompt").take(8000)
                    val icon = obj.str("icon").ifBlank { DEFAULT_EXPERT_ICON }
                    var created: Expert? = null
                    var existing: Expert? = null
                    settingsStore.update { settings ->
                        val dup = settings.experts.firstOrNull {
                            it.name.isNotBlank() && it.name.equals(name, ignoreCase = true)
                        }
                        if (dup != null) {
                            existing = dup
                            settings
                        } else {
                            val expert = Expert(
                                id = Uuid.random(),
                                name = name,
                                icon = icon,
                                description = description,
                                systemPrompt = systemPrompt,
                            )
                            created = expert
                            settings.copy(experts = settings.experts + expert)
                        }
                    }
                    val made = created
                    if (made != null) {
                        resultText("已创建专家「$name」（expert_id=${made.id}），已加入专家列表，未自动选中。")
                    } else if (existing != null) {
                        resultText("专家「$name」已存在（expert_id=${existing?.id}），没有重复创建。")
                    } else {
                        errorText("设置数据还没准备好，稍后再试一次")
                    }
                }
            }
        },
    )

    val createExpertTeam = Tool(
        name = "create_expert_team",
        description = """
            新建一个专家团并加入专家团列表（等同用户手动新建）。用户要求生成/创建专家团时调用，可以连续调用任意多次。
            name 为团名；description 是简介；leadPrompt 是主理人的工作流程/团队规则；
            members 至少一位成员，每位成员可传已有专家的 expert_id（或已有专家名），或直接给 name/description/systemPrompt（会自动新建为专家）、icon 可选。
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
            val obj = args as? JsonObject
            val name = obj?.str("name")?.take(MAX_NAME_LENGTH).orEmpty()
            val members = obj?.get("members") as? JsonArray ?: JsonArray(emptyList())
            if (obj == null) {
                errorText("参数必须是 JSON 对象")
            } else if (name.isBlank()) {
                errorText("name 不能为空")
            } else if (members.isEmpty()) {
                errorText("members 不能为空，至少给一位成员")
            } else {
                val description = obj.str("description").take(500)
                val leadPrompt = obj.str("leadPrompt").take(8000)
                settingsStore.awaitLoaded()
                val currentSettings = settingsStore.settingsFlow.value
                val memberIds = mutableListOf<Uuid>()
                val newExperts = mutableListOf<Expert>()
                val memberNames = mutableListOf<String>()

                if (members.size > 20) {
                    errorText("members 超过 20 位，最多支持 20 位成员，请分批创建")
                } else {
                for (raw in members.take(20)) {
                    val memberObj = raw as? JsonObject ?: continue
                    val expertId = memberObj.str("expert_id")
                    val memberName = memberObj.str("name").take(MAX_NAME_LENGTH)
                    // 查找范围包含本次调用里刚新建的成员，避免同一批同名成员造出重复专家
                    val pool = currentSettings.experts + newExperts
                    val existing = when {
                        expertId.isNotBlank() -> pool.firstOrNull { it.id.toString() == expertId }
                            ?: pool.firstOrNull { it.name.isNotBlank() && it.name.equals(expertId, ignoreCase = true) }

                        memberName.isNotBlank() -> pool.firstOrNull {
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
                        icon = memberObj.str("icon").ifBlank { DEFAULT_EXPERT_ICON },
                        description = memberObj.str("description").take(500),
                        systemPrompt = memberObj.str("systemPrompt").take(8000),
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
                            experts = (settings.experts + newExperts).distinctBy { it.id },
                            expertTeams = (settings.expertTeams + team).distinctBy { it.id },
                        )
                    }
                    resultText(
                        "已创建专家团「$name」（team_id=${team.id}，成员：${memberNames.joinToString("、")}），" +
                            "已加入专家团列表，未自动选中。"
                    )
                }
            }
            }
        },
    )

    return listOf(createExpert, createExpertTeam)
}
