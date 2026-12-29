package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.data.skills.SkillManager
import kotlin.uuid.Uuid

private const val MAX_EXPERT_NAME = 80
private const val MAX_TEAM_MEMBERS = 20

internal fun buildExpertManageTools(
    settingsStore: SettingsStore,
    skillManager: SkillManager,
): List<Tool> = listOf(
    listExpertStudioTool(settingsStore, skillManager),
    createExpertStudioTool(settingsStore, skillManager),
    updateExpertStudioTool(settingsStore, skillManager),
    deleteExpertStudioTool(settingsStore),
    saveExpertTeamTool(settingsStore),
    deleteExpertTeamTool(settingsStore),
)

/** 团摘要只给名字与成员名称列表，不暴露任何 UUID 字段 */
private fun teamSummary(settings: Settings, t: ExpertTeam) = buildJsonObject {
    put("name", t.name)
    put("description", t.description.take(80))
    val byId = settings.experts.associateBy { it.id }
    put("member_count", t.expertIds.size)
    putJsonArray("member_names") {
        t.expertIds.mapNotNull { byId[it]?.name }.forEach { add(it) }
    }
}

private fun listExpertStudioTool(settingsStore: SettingsStore, skillManager: SkillManager): Tool =
    StudioCommon.studioTool(
        name = "list_expert_studio",
        description = "查看现有专家、专家团、已安装专家技能列表。传 name（专家名或团名）返回该专家或团的完整详情；kind=options 返回可选模型/工具/思考级别清单。全程按名称定位，不需要任何编号。",
        parallelizable = true,
        props = {
            put("name", StudioCommon.prop("string", "可选：专家名称或专家团名称，传了则返回该专家或团的完整详情（含完整 system_prompt / lead_prompt）"))
            put("kind", StudioCommon.prop("string", "all（默认）/ expert / team / skill / options；返回对应类型列表；与 name 同用时用于区分同名的专家和团"))
            put("query", StudioCommon.prop("string", "按名称或简介过滤关键词"))
            put("offset", StudioCommon.prop("integer", "分页起始下标，默认 0"))
            put("limit", StudioCommon.prop("integer", "分页条数，默认 30，范围 1~100"))
        },
    ) { args ->
        val (nameRaw, n1) = StudioCommon.stringField(args, "name"); if (n1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", n1)
        val (kindRaw, k1) = StudioCommon.stringField(args, "kind"); if (k1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", k1)
        val (query, q1) = StudioCommon.stringField(args, "query"); if (q1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", q1)
        val (offset, o1) = StudioCommon.intField(args, "offset", 0); if (o1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", o1)
        val (limitRaw, l1) = StudioCommon.intField(args, "limit", 30); if (l1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", l1)
        val kind = kindRaw?.ifBlank { "all" } ?: "all"
        if (kind !in setOf("all", "expert", "team", "skill", "options")) {
            return@studioTool StudioCommon.fail("INVALID_PARAM", "kind 只能是 all / expert / team / skill / options")
        }
        val limit = limitRaw.coerceIn(1, 100)
        val off = offset.coerceAtLeast(0)
        val settings = settingsStore.awaitLoaded()
        val q = query.orEmpty().trim()
        val targetName = nameRaw?.trim().orEmpty()

        if (targetName.isNotEmpty()) {
            val wantExpert = kind == "expert"
            val wantTeam = kind == "team"
            if (!wantTeam) {
                val expertMatches = settings.experts.filter { it.name.trim().equals(targetName, ignoreCase = true) }
                if (expertMatches.isNotEmpty()) {
                    val (expert, err) = StudioCommon.findExpert(settings, targetName)
                    if (expert == null) return@studioTool (err ?: StudioCommon.fail("EXPERT_NOT_FOUND", "专家不存在"))
                    return@studioTool StudioCommon.ok {
                        put("mode", "expert_detail")
                        put("expert", buildJsonObject {
                            put("name", expert.name)
                            put("description", expert.description)
                            put("system_prompt", expert.systemPrompt)
                            put("icon", expert.icon)
                            put("temperature_inherit", expert.temperature == null)
                            if (expert.temperature != null) put("temperature", expert.temperature.toDouble())
                            put("reasoning_level", StudioCommon.reasoningId(expert.reasoningLevel))
                            put("chat_model", StudioCommon.modelDisplayName(settings, expert.chatModelId))
                            put("local_tools_inherit", expert.localTools == null)
                            putJsonArray("local_tools") { expert.localTools?.forEach { t -> add(StudioCommon.localToolOptionId(t)) } }
                            putJsonArray("enabled_skills") { expert.enabledSkills.orEmpty().forEach { add(it) } }
                            put("is_builtin", StudioCommon.isBuiltinExpert(expert))
                        })
                    }
                }
                if (wantExpert) {
                    val (e, err) = StudioCommon.findExpert(settings, targetName)
                    return@studioTool (err ?: StudioCommon.fail("EXPERT_NOT_FOUND", "专家不存在", "确认专家名称，或调用 list_expert_studio 查看"))
                }
            }
            val (team, err) = StudioCommon.findTeam(settings, targetName)
            if (team == null) {
                return@studioTool (err ?: StudioCommon.fail("TEAM_NOT_FOUND", "找不到该名称的专家或团", "可用 list_expert_studio 不传 name 查看列表"))
            }
            val byId = settings.experts.associateBy { it.id }
            return@studioTool StudioCommon.ok {
                put("mode", "team_detail")
                put("team", buildJsonObject {
                    put("name", team.name)
                    put("description", team.description)
                    put("icon", team.icon)
                    put("lead_prompt", team.leadPrompt)
                    put("member_count", team.expertIds.size)
                    putJsonArray("member_names") {
                        team.expertIds.forEach { id -> byId[id]?.name?.let { add(it) } }
                    }
                })
            }
        }

        if (kind == "options") {
            return@studioTool StudioCommon.ok {
                put("mode", "options")
                putJsonArray("reasoning_levels") { StudioCommon.REASONING_LEVELS.forEach { add(it) } }
                putJsonArray("local_tools") { StudioCommon.LOCAL_TOOL_IDS.forEach { add(it) } }
                put("local_tools_note", "local_tools 设为具体列表后专家按该列表使用本地工具（不再继承助手本地工具），但仍继承助手的 MCP 服务与联网搜索设置；github 工具需应用内已配置 GitHub Token")
                putJsonArray("icon_options") {
                    StudioCommon.EXPERT_ICON_KEYS.forEach { (key, label) ->
                        add(buildJsonObject { put("key", key); put("label", label) })
                    }
                }
                put("icon_url_note", "头像 icon 参数支持内置头像 key 或中文名，也可直接传 http(s) 图片 URL")
                val models = StudioCommon.chatModelOptionsJson(settings)
                put("chat_models_total", models.size)
                putJsonArray("chat_models") { models.take(150).forEach { m -> add(m) } }
            }
        }
        val installedInfos = withContext(Dispatchers.IO) { skillManager.listExpertSkillInfos() }
        if (kind == "skill") {
            val filtered = installedInfos.filter {
                q.isEmpty() || it.name.contains(q, ignoreCase = true) || it.displayName.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true)
            }
            return@studioTool StudioCommon.ok {
                put("mode", "skill")
                put("total", filtered.size)
                putJsonArray("skills") {
                    filtered.drop(off).take(limit).forEach { info ->
                        add(buildJsonObject {
                            put("name", info.name)
                            put("display_name", info.displayName)
                            put("description", info.description.take(160))
                            put("market_id", info.marketId ?: "")
                            val holders = settings.experts.filter { info.name in it.enabledSkills.orEmpty() }.map { it.name }
                            putJsonArray("assigned_to_experts") { holders.forEach { h -> add(h) } }
                        })
                    }
                }
            }
        }

        val experts = settings.experts.filter {
            kind in setOf("all", "expert") &&
                (q.isEmpty() || it.name.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true))
        }
        val teams = settings.expertTeams.filter {
            kind in setOf("all", "team") &&
                (q.isEmpty() || it.name.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true))
        }
        StudioCommon.ok {
            put("mode", "list")
            put("total_experts", experts.size)
            put("total_teams", teams.size)
            put("offset", off)
            put("limit", limit)
            putJsonArray("experts") { experts.drop(off).take(limit).forEach { e -> add(StudioCommon.expertSummary(settings, e)) } }
            putJsonArray("teams") { teams.drop(off).take(limit).forEach { t -> add(teamSummary(settings, t)) } }
            if (kind == "all") {
                put("installed_skills_total", installedInfos.size)
                putJsonArray("installed_skill_names") { installedInfos.take(40).forEach { add(it.name) } }
            }
            putJsonArray("meta_local_tools") { StudioCommon.LOCAL_TOOL_IDS.forEach { add(it) } }
        }
    }

private fun createExpertStudioTool(settingsStore: SettingsStore, skillManager: SkillManager): Tool =
    StudioCommon.studioTool(
        name = "create_expert",
        description = "新建一个专家并加入专家列表（等同手动新建）。可一次指定提示词、模型名称（chat_model）、本地工具和已安装技能（enabled_skills）。同名（忽略大小写）已存在时不会重复创建；要改已有专家用 update_expert。创建后只加入列表，不会自动参与当前对话。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "专家名称（必填，1~80 字）"))
            put("description", StudioCommon.prop("string", "一句话介绍这位专家做什么"))
            put("system_prompt", StudioCommon.prop("string", "专家的系统提示词（兼容参数名 systemPrompt）"))
            put("systemPrompt", StudioCommon.prop("string", "system_prompt 的兼容别名"))
            put("icon", StudioCommon.prop("string", "可选头像：1）内置头像名 key（如 code 代码、shield 安全、pencil 写作、book 阅读、palette 设计、chart 数据、globe 网络、users 团队 等，也可直接填中文名如「安全」；完整 34 个可用 list_expert_studio(kind=options) 查 icon_options）；2）网络头像图片链接（https:// 或 http:// 开头的图片 URL，圆形显示）。"))
            put("temperature", StudioCommon.prop("number", "温度 0~2，不传或 null 继承会话助手"))
            put("reasoning_level", StudioCommon.prop("string", "思考级别：off/auto/low/medium/high/xhigh/max，默认 auto"))
            put("chat_model", StudioCommon.prop("string", "可选：专家使用的模型名称（填 list_expert_studio(kind=options) 返回的 chat_model 名称），不传或空串跟随会话模型"))
            put("local_tools", StudioCommon.propStringArray("可选：专家本地工具名称列表（如 shell、files、web_fetch、github）。设为列表即按此使用本地工具；不传继承助手"))
            put("enabled_skills", StudioCommon.propStringArray("可选：给专家勾选的已安装技能名列表（技能名来自 list_expert_studio 或安装技能返回的 name）"))
        },
    ) { args ->
        val (nameRaw, n1) = StudioCommon.stringField(args, "name"); if (n1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", n1)
        val name = nameRaw.orEmpty().trim()
        if (name.isEmpty() || name.length > MAX_EXPERT_NAME) {
            return@studioTool StudioCommon.fail("FIELD_INVALID", "name 长度需在 1~$MAX_EXPERT_NAME 字符之间")
        }
        val (desc, d1) = StudioCommon.stringField(args, "description"); if (d1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", d1)
        val description = desc.orEmpty().trim()
        if (description.length > 500) return@studioTool StudioCommon.fail("FIELD_INVALID", "description 不能超过 500 字")
        val (promptSnake, sp1) = StudioCommon.stringField(args, "system_prompt"); if (sp1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", sp1)
        val (promptCamel, sp2) = StudioCommon.stringField(args, "systemPrompt"); if (sp2 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", sp2)
        if (promptSnake != null && promptCamel != null && promptSnake != promptCamel) {
            return@studioTool StudioCommon.fail("CONFLICTING_PARAMS", "system_prompt 与 systemPrompt 同时传但内容不一致")
        }
        val systemPrompt = (promptSnake ?: promptCamel).orEmpty()
        if (systemPrompt.length > 8000) return@studioTool StudioCommon.fail("FIELD_INVALID", "system_prompt 不能超过 8000 字")
        val (iconRaw, i1) = StudioCommon.stringField(args, "icon"); if (i1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", i1)
        val (normIcon, iconErr) = StudioCommon.normalizeIconInput(iconRaw, StudioCommon.DEFAULT_ICON)
        if (iconErr != null) return@studioTool StudioCommon.fail("FIELD_INVALID", iconErr)
        val icon = normIcon

        val (temp, tpErr) = StudioCommon.nullableFloatField(args, "temperature"); if (tpErr != null) return@studioTool StudioCommon.fail("FIELD_INVALID", tpErr)
        if (temp != null && (temp < 0f || temp > 2f)) return@studioTool StudioCommon.fail("FIELD_INVALID", "temperature 需在 0~2 之间")

        val (rlRaw, r1) = StudioCommon.stringField(args, "reasoning_level"); if (r1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", r1)
        val reasoning: ReasoningLevel = if (rlRaw.isNullOrBlank()) ReasoningLevel.AUTO else {
            StudioCommon.parseReasoning(rlRaw) ?: return@studioTool StudioCommon.fail("FIELD_INVALID", "未知 reasoning_level: $rlRaw，可选 ${StudioCommon.REASONING_LEVELS.joinToString(",")}")
        }
        settingsStore.awaitLoaded()
        val (cmRaw, cmStrErr) = StudioCommon.stringField(args, "chat_model"); if (cmStrErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", cmStrErr)
        val cmInput = cmRaw ?: StudioCommon.stringField(args, "chat_model_id").first // 内部兼容旧参数名，不进 schema
        val (chatModelId, cmErr) = StudioCommon.parseChatModel(settingsStore.settingsFlow.value, cmInput)
        if (cmErr != null) return@studioTool StudioCommon.fail("FIELD_INVALID", cmErr)

        val (localIds, lt1) = StudioCommon.stringArrayField(args, "local_tools"); if (lt1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", lt1)
        val localTools = if (localIds == null) null else {
            val (opts, err) = StudioCommon.parseLocalTools(localIds)
            if (opts == null) return@studioTool StudioCommon.fail("FIELD_INVALID", err.orEmpty())
            opts
        }
        val (skillNames, sk1) = StudioCommon.stringArrayField(args, "enabled_skills"); if (sk1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", sk1)
        val skills = skillNames.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val unknownSkills = StudioCommon.findUnknownSkillNames(skillManager, skills)
        if (unknownSkills.isNotEmpty()) {
            val installed = skillManager.listExpertSkills().map { it.name }.take(30)
            return@studioTool StudioCommon.fail("SKILL_NOT_INSTALLED", "以下技能尚未安装：${unknownSkills.joinToString("、")}。请先用技能安装工具安装，或先去掉这些技能。", "已安装技能示例见 installed_skills") {
                putJsonArray("installed_skills") { installed.forEach { add(it) } }
            }
        }

        var existed = false
        settingsStore.update { s ->
            val dup = s.experts.firstOrNull { it.name.isNotBlank() && it.name.equals(name, ignoreCase = true) }
            if (dup != null) {
                existed = true
                s
            } else {
                val e = Expert(
                    id = Uuid.random(),
                    name = name,
                    icon = icon,
                    description = description,
                    systemPrompt = systemPrompt,
                    chatModelId = chatModelId,
                    temperature = temp,
                    reasoningLevel = reasoning,
                    localTools = localTools,
                    enabledSkills = skills.toSet(),
                )
                s.copy(experts = s.experts + e)
            }
        }
        if (existed) {
            return@studioTool StudioCommon.ok {
                put("created", false)
                put("name", name)
                put("next", "同名专家已存在未修改；如需修改请调用 update_expert（传 name 定位）")
            }
        }
        StudioCommon.ok {
            put("created", true)
            put("name", name)
            putJsonArray("enabled_skills") { skills.forEach { add(it) } }
            put("next", "专家已加入列表；如需它参与当前对话，提醒用户在召唤面板勾选")
        }
    }

private fun updateExpertStudioTool(settingsStore: SettingsStore, skillManager: SkillManager): Tool =
    StudioCommon.studioTool(
        name = "update_expert",
        description = "修改已存在的专家（按 name 定位）。只修改传了具体值的字段，传 null 一律视为不修改（字符串传空串清空，恢复默认用 reset_* 参数）；reset_temperature / inherit_chat_model / inherit_local_tools 为 true 时恢复默认（跟随助手）。enabled_skills 为全量替换，add_skills/remove_skills 为增量调整。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "要修改的专家名称（按专家名定位）"))
            put("new_name", StudioCommon.prop("string", "可选：把专家改名为 new_name"))
            put("description", StudioCommon.prop("string", "可选：一句话介绍（传空串清空；传 null 或不传不修改）"))
            put("system_prompt", StudioCommon.prop("string", "可选：系统提示词（传空串恢复默认角色说明；传 null 或不传不修改）"))
            put("icon", StudioCommon.prop("string", "可选头像：1）内置头像名 key（如 code 代码、shield 安全、pencil 写作、book 阅读、palette 设计、chart 数据、globe 网络、users 团队 等，也可直接填中文名如「安全」；完整 34 个可用 list_expert_studio(kind=options) 查 icon_options）；2）网络头像图片链接（https:// 或 http:// 开头的图片 URL，圆形显示）。"))
            put("temperature", StudioCommon.prop("number", "可选：温度 0~2（恢复继承用 reset_temperature=true）"))
            put("reset_temperature", StudioCommon.prop("boolean", "设为 true 恢复继承助手温度"))
            put("reasoning_level", StudioCommon.prop("string", "可选：off/auto/low/medium/high/xhigh/max"))
            put("chat_model", StudioCommon.prop("string", "可选：模型名称（恢复跟随会话模型用 inherit_chat_model=true）"))
            put("inherit_chat_model", StudioCommon.prop("boolean", "设为 true 恢复跟随会话模型"))
            put("local_tools", StudioCommon.propStringArray("可选：本地工具名称列表（恢复继承用 inherit_local_tools=true；传 [] 表示关闭本地工具）"))
            put("inherit_local_tools", StudioCommon.prop("boolean", "设为 true 恢复继承助手本地工具"))
            put("enabled_skills", StudioCommon.propStringArray("可选：全量替换专家勾选的技能（须全部已安装；传 [] 清空）"))
            put("add_skills", StudioCommon.propStringArray("可选：增量添加技能（须已安装；与 enabled_skills 不可同用）"))
            put("remove_skills", StudioCommon.propStringArray("可选：增量移除技能（与 enabled_skills 不可同用）"))
        },
    ) { args ->
        val (nameRaw, n1) = StudioCommon.stringField(args, "name"); if (n1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", n1)
        val lookupName = nameRaw ?: StudioCommon.stringField(args, "expert_id").first // 内部兼容旧参数名，不进 schema
        settingsStore.awaitLoaded()
        val (target, lookupErr) = StudioCommon.findExpert(settingsStore.settingsFlow.value, lookupName)
        if (target == null) return@studioTool (lookupErr ?: StudioCommon.fail("EXPERT_NOT_FOUND", "专家不存在"))
        val current = target

        val (newName, nn1) = StudioCommon.stringField(args, "new_name"); if (nn1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", nn1)
        val nnTrim = newName?.trim()
        if (nnTrim != null && (nnTrim.isEmpty() || nnTrim.length > MAX_EXPERT_NAME)) {
            return@studioTool StudioCommon.fail("FIELD_INVALID", "new_name 长度需在 1~$MAX_EXPERT_NAME 之间")
        }
        val settingsNow = settingsStore.settingsFlow.value
        if (!nnTrim.isNullOrEmpty() && settingsNow.experts.any { it.id != current.id && it.name.equals(nnTrim, ignoreCase = true) }) {
            return@studioTool StudioCommon.fail("NAME_CONFLICT", "已存在名为「$nnTrim」的专家")
        }

        val (desc, d1) = StudioCommon.stringField(args, "description"); if (d1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", d1)
        if (desc != null && desc.length > 500) return@studioTool StudioCommon.fail("FIELD_INVALID", "description 不能超过 500 字")
        val (sp, s1) = StudioCommon.stringField(args, "system_prompt"); if (s1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", s1)
        if (sp != null && sp.length > 8000) return@studioTool StudioCommon.fail("FIELD_INVALID", "system_prompt 不能超过 8000 字")
        val (icon, ic1) = StudioCommon.stringField(args, "icon"); if (ic1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", ic1)
        val (normIcon, iconErr) = StudioCommon.normalizeIconInput(icon)
        if (iconErr != null) return@studioTool StudioCommon.fail("FIELD_INVALID", iconErr)
        val (rlRaw, r1) = StudioCommon.stringField(args, "reasoning_level"); if (r1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", r1)
        val newReasoning: ReasoningLevel? = if (rlRaw.isNullOrBlank()) null else {
            StudioCommon.parseReasoning(rlRaw) ?: return@studioTool StudioCommon.fail("FIELD_INVALID", "未知 reasoning_level: $rlRaw")
        }

        val (resetTemp, rt1) = StudioCommon.boolField(args, "reset_temperature"); if (rt1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", rt1)
        val (temp, tp1) = StudioCommon.nullableFloatField(args, "temperature"); if (tp1 != null) return@studioTool StudioCommon.fail("FIELD_INVALID", tp1)
        if (resetTemp && temp != null) return@studioTool StudioCommon.fail("CONFLICTING_PARAMS", "reset_temperature=true 时不要同时传 temperature")
        if (temp != null && (temp < 0f || temp > 2f)) return@studioTool StudioCommon.fail("FIELD_INVALID", "temperature 需在 0~2 之间")

        val (inhModel, im1) = StudioCommon.boolField(args, "inherit_chat_model"); if (im1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", im1)
        val (cmRaw, cm1) = StudioCommon.stringField(args, "chat_model"); if (cm1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", cm1)
        val cmInput = cmRaw ?: StudioCommon.stringField(args, "chat_model_id").first
        if (inhModel && !cmInput.isNullOrBlank()) return@studioTool StudioCommon.fail("CONFLICTING_PARAMS", "inherit_chat_model=true 时不要同时传 chat_model")
        val (cmUuid, cmErr) = if (inhModel || cmInput.isNullOrBlank()) {
            null to null
        } else {
            StudioCommon.parseChatModel(settingsNow, cmInput)
        }
        if (cmErr != null) return@studioTool StudioCommon.fail("FIELD_INVALID", cmErr)

        val (inhLocal, il1) = StudioCommon.boolField(args, "inherit_local_tools"); if (il1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", il1)
        val (localIds, lt1) = StudioCommon.stringArrayField(args, "local_tools"); if (lt1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", lt1)
        if (inhLocal && localIds != null) return@studioTool StudioCommon.fail("CONFLICTING_PARAMS", "inherit_local_tools=true 时不要同时传 local_tools")
        val localToolsValue: List<me.rerere.rikkahub.data.ai.tools.local.LocalToolOption>? = if (inhLocal) {
            null
        } else if (localIds != null) {
            val (opts, err) = StudioCommon.parseLocalTools(localIds)
            if (opts == null) return@studioTool StudioCommon.fail("FIELD_INVALID", err.orEmpty())
            opts
        } else null

        val (skillsParam, sk1) = StudioCommon.stringArrayField(args, "enabled_skills"); if (sk1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", sk1)
        val (addParam, ad1) = StudioCommon.stringArrayField(args, "add_skills"); if (ad1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", ad1)
        val (removeParam, rm1) = StudioCommon.stringArrayField(args, "remove_skills"); if (rm1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", rm1)
        if (skillsParam != null && (addParam != null || removeParam != null)) {
            return@studioTool StudioCommon.fail("CONFLICTING_PARAMS", "enabled_skills（全量）不能与 add_skills/remove_skills 同时使用")
        }
        val skillsToCheck = (if (skillsParam != null) skillsParam else addParam.orEmpty())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val unknown = StudioCommon.findUnknownSkillNames(skillManager, skillsToCheck)
        if (unknown.isNotEmpty()) {
            return@studioTool StudioCommon.fail("SKILL_NOT_INSTALLED", "以下技能尚未安装：${unknown.joinToString("、")}，本次未做任何修改")
        }

        // 统一 null 语义：null = 未提供不修改；空串 = 清空字符串；[] = 清空数组；布尔 reset = 恢复继承
        val changeDesc = desc != null
        val changePrompt = sp != null
        val changeIcon = icon != null
        val changeTemp = resetTemp || temp != null
        val changeModel = inhModel || cmUuid != null
        val changeLocal = inhLocal || localToolsValue != null
        val changeSkillsAll = skillsParam != null
        val changeAdd = !addParam.isNullOrEmpty()
        val changeRemove = !removeParam.isNullOrEmpty()

        val hasAnyChange = listOf(
            !nnTrim.isNullOrEmpty(), changeDesc, changePrompt, changeIcon,
            newReasoning != null, changeTemp, changeModel, changeLocal,
            changeSkillsAll, changeAdd, changeRemove,
        ).any { it }
        if (!hasAnyChange) return@studioTool StudioCommon.fail("NO_FIELDS_TO_UPDATE", "没有需要修改的字段", "只传要改的字段即可；不需要改的字段不要传 null")

        val warnings = mutableListOf<String>()
        settingsStore.update { s ->
            val updated = s.experts.map { e ->
                if (e.id != current.id) return@map e
                var next = e
                if (!nnTrim.isNullOrEmpty()) next = next.copy(name = nnTrim)
                if (changeDesc) next = next.copy(description = desc.orEmpty().trim())
                if (changePrompt) next = next.copy(systemPrompt = sp.orEmpty())
                if (changeIcon) next = next.copy(icon = normIcon)
                if (newReasoning != null) next = next.copy(reasoningLevel = newReasoning)
                if (resetTemp) next = next.copy(temperature = null)
                else if (temp != null) next = next.copy(temperature = temp)
                if (inhModel) next = next.copy(chatModelId = null)
                else if (cmUuid != null) next = next.copy(chatModelId = cmUuid)
                if (inhLocal) next = next.copy(localTools = null)
                else if (localToolsValue != null) next = next.copy(localTools = localToolsValue)
                when {
                    changeSkillsAll -> next = next.copy(enabledSkills = skillsParam.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.toSet())
                    changeAdd || changeRemove -> {
                        val cur = next.enabledSkills.orEmpty()
                        val rm = removeParam.orEmpty().map { it.trim() }.toSet()
                        val ad = addParam.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
                        next = next.copy(enabledSkills = ((cur - rm) + ad).toSet())
                    }
                }
                next
            }
            s.copy(experts = updated)
        }
        val latestSettings = settingsStore.settingsFlow.value
        val final = latestSettings.experts.firstOrNull { it.id == current.id } ?: target
        if (changeLocal && !inhLocal && !localToolsValue.isNullOrEmpty()) {
            warnings.add("该专家已按指定 local_tools 使用本地工具，不再继承助手本地工具（但仍继承 MCP 与联网搜索）")
        }
        if (changePrompt && sp.isNullOrBlank()) {
            warnings.add("system_prompt 已置空，专家将使用默认角色说明")
        }
        StudioCommon.ok {
            put("name", final.name)
            put("expert", StudioCommon.expertSummary(latestSettings, final))
            putJsonArray("warnings") { warnings.forEach { add(it) } }
        }
    }

private fun deleteExpertStudioTool(settingsStore: SettingsStore): Tool =
    StudioCommon.studioTool(
        name = "delete_expert",
        description = "删除指定专家（按 name 定位），并把它从所有专家团里移除。正在进行的本次专家任务不会被强制打断，下一轮对话自然不再使用它。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "要删除的专家名称（按专家名定位）"))
        },
    ) { args ->
        val (nameRaw, n1) = StudioCommon.stringField(args, "name"); if (n1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", n1)
        val lookupName = nameRaw ?: StudioCommon.stringField(args, "expert_id").first
        settingsStore.awaitLoaded()
        val (target, err) = StudioCommon.findExpert(settingsStore.settingsFlow.value, lookupName)
        if (target == null) return@studioTool (err ?: StudioCommon.fail("EXPERT_NOT_FOUND", "专家不存在"))
        val cleanedTeams = mutableListOf<String>()
        settingsStore.update { s ->
            val teams = s.expertTeams.map { t ->
                if (target.id in t.expertIds) {
                    cleanedTeams.add(t.name)
                    t.copy(expertIds = t.expertIds.filterNot { it == target.id })
                } else t
            }
            s.copy(experts = s.experts.filterNot { it.id == target.id }, expertTeams = teams)
        }
        StudioCommon.ok {
            put("name", target.name)
            put("is_builtin", StudioCommon.isBuiltinExpert(target))
            putJsonArray("cleaned_teams") { cleanedTeams.forEach { add(it) } }
            put("note", if (StudioCommon.isBuiltinExpert(target)) "这是内置专家，删除后不会自动恢复；如需还原可在设置页使用恢复内置专家。若正在当前对话召唤列表中，下一轮自动失效" else "若该专家正在当前对话的召唤列表中，下一轮将自动不再使用它")
        }
    }

private fun saveExpertTeamTool(settingsStore: SettingsStore): Tool =
    StudioCommon.studioTool(
        name = "save_expert_team",
        description = "新建或更新专家团（按 name 定位：同名团已存在则更新该团，不存在则新建）。成员用 member_names 传专家名称数组（省略保留原成员，传数组替换成员，最多 20 人）。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "团名称（定位用：同名已存在则更新，不存在则新建）"))
            put("new_name", StudioCommon.prop("string", "可选：更新时把团改名为 new_name"))
            put("description", StudioCommon.prop("string", "团的简介"))
            put("lead_prompt", StudioCommon.prop("string", "主理人提示词/团队流程（兼容参数名 leadPrompt）"))
            put("leadPrompt", StudioCommon.prop("string", "lead_prompt 兼容别名"))
            put("icon", StudioCommon.prop("string", "可选头像：1）内置头像名 key（如 code 代码、shield 安全、pencil 写作、book 阅读、palette 设计、chart 数据、globe 网络、users 团队 等，也可直接填中文名如「安全」；完整 34 个可用 list_expert_studio(kind=options) 查 icon_options）；2）网络头像图片链接（https:// 或 http:// 开头的图片 URL，圆形显示）。"))
            put("member_names", StudioCommon.propStringArray("成员专家名称列表，每项为专家名称（最多 $MAX_TEAM_MEMBERS 个）；省略表示保留原成员"))
        },
    ) { args ->
        val (nameRaw, n1) = StudioCommon.stringField(args, "name"); if (n1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", n1)
        val (newNameRaw, nn1) = StudioCommon.stringField(args, "new_name"); if (nn1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", nn1)
        val (desc, d1) = StudioCommon.stringField(args, "description"); if (d1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", d1)
        val (lp, l1) = StudioCommon.stringField(args, "lead_prompt"); if (l1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", l1)
        val (lpCamel, l2) = StudioCommon.stringField(args, "leadPrompt"); if (l2 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", l2)
        val (icon, ic1) = StudioCommon.stringField(args, "icon"); if (ic1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", ic1)
        if (lp != null && lpCamel != null && lp != lpCamel) return@studioTool StudioCommon.fail("CONFLICTING_PARAMS", "lead_prompt 与 leadPrompt 内容不一致")
        val leadPrompt = lp ?: lpCamel
        val (normTeamIcon, teamIconErr) = StudioCommon.normalizeIconInput(icon, "users")
        if (teamIconErr != null) return@studioTool StudioCommon.fail("FIELD_INVALID", teamIconErr)

        settingsStore.awaitLoaded()
        val settings = settingsStore.settingsFlow.value

        // 优先读新参数 member_names；内部兼容旧消息里的 members 字段
        val hasMemberParam = args.containsKey("member_names") || args.containsKey("members")
        val memberIds: List<Uuid>? = if (hasMemberParam) {
            val key = if (args.containsKey("member_names")) "member_names" else "members"
            val (mArr, mErr) = StudioCommon.stringArrayField(args, key)
            if (mArr == null) return@studioTool StudioCommon.fail("INVALID_PARAM", mErr ?: "member_names 格式错误")
            val clean = mArr.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.size > MAX_TEAM_MEMBERS) return@studioTool StudioCommon.fail("FIELD_INVALID", "成员最多 $MAX_TEAM_MEMBERS 个")
            val resolved = LinkedHashSet<Uuid>()
            for (item in clean) {
                val (e, err) = StudioCommon.findExpert(settings, item)
                if (e == null) {
                    return@studioTool (err ?: StudioCommon.fail("MEMBER_NOT_FOUND", "找不到该成员专家"))
                }
                resolved.add(e.id)
            }
            resolved.toList()
        } else null

        val lookupName = nameRaw?.trim().orEmpty()
        val existingTeam = if (lookupName.isNotEmpty()) {
            StudioCommon.findTeam(settings, lookupName).first
        } else null

        if (existingTeam != null) {
            val newName = newNameRaw?.trim()
            if (!newName.isNullOrEmpty() && newName.length > MAX_EXPERT_NAME) return@studioTool StudioCommon.fail("FIELD_INVALID", "团名不能超过 $MAX_EXPERT_NAME 字")
            if (!newName.isNullOrEmpty() && settings.expertTeams.any { it.id != existingTeam.id && it.name.equals(newName, ignoreCase = true) }) {
                return@studioTool StudioCommon.fail("NAME_CONFLICT", "已存在同名团「$newName」")
            }
            settingsStore.update { s ->
                s.copy(expertTeams = s.expertTeams.map { t ->
                    if (t.id != existingTeam.id) return@map t
                    t.copy(
                        name = if (!newName.isNullOrEmpty()) newName else t.name,
                        description = if (desc != null) desc.trim() else t.description,
                        leadPrompt = leadPrompt ?: t.leadPrompt,
                        icon = if (icon != null) normTeamIcon else t.icon,
                        expertIds = memberIds ?: t.expertIds,
                    )
                })
            }
            val finalTeam = settingsStore.settingsFlow.value.expertTeams.firstOrNull { it.id == existingTeam.id } ?: existingTeam
            return@studioTool StudioCommon.ok {
                put("created", false)
                put("team", teamSummary(settingsStore.settingsFlow.value, finalTeam))
            }
        }

        // 兼容旧消息里只传 team_id 更新团的情况（不进 schema，不回显 id）
        val legacyTeamIdRaw = StudioCommon.stringField(args, "team_id").first?.trim().orEmpty()
        if (legacyTeamIdRaw.isNotEmpty()) {
            val uuid = runCatching { Uuid.parse(legacyTeamIdRaw) }.getOrNull()
            val legacyTeam = uuid?.let { u -> settings.expertTeams.firstOrNull { it.id == u } }
            if (legacyTeam != null) {
                val newName = newNameRaw?.trim() ?: nameRaw?.trim()
                if (!newName.isNullOrEmpty() && newName.length > MAX_EXPERT_NAME) return@studioTool StudioCommon.fail("FIELD_INVALID", "团名不能超过 $MAX_EXPERT_NAME 字")
                settingsStore.update { s ->
                    s.copy(expertTeams = s.expertTeams.map { t ->
                        if (t.id != legacyTeam.id) return@map t
                        t.copy(
                            name = if (!newName.isNullOrEmpty()) newName else t.name,
                            description = if (desc != null) desc.trim() else t.description,
                            leadPrompt = leadPrompt ?: t.leadPrompt,
                            icon = if (icon != null) normTeamIcon else t.icon,
                            expertIds = memberIds ?: t.expertIds,
                        )
                    })
                }
                val finalTeam = settingsStore.settingsFlow.value.expertTeams.firstOrNull { it.id == legacyTeam.id } ?: legacyTeam
                return@studioTool StudioCommon.ok {
                    put("created", false)
                    put("team", teamSummary(settingsStore.settingsFlow.value, finalTeam))
                }
            }
        }

        val newName = lookupName
        if (newName.isEmpty() || newName.length > MAX_EXPERT_NAME) return@studioTool StudioCommon.fail("FIELD_INVALID", "新建团时 name 必填（1~$MAX_EXPERT_NAME 字）")
        val created = ExpertTeam(
            id = Uuid.random(),
            name = newName,
            icon = normTeamIcon,
            description = desc?.trim().orEmpty(),
            expertIds = memberIds.orEmpty(),
            leadPrompt = leadPrompt.orEmpty(),
        )
        settingsStore.update { s -> s.copy(expertTeams = s.expertTeams + created) }
        StudioCommon.ok {
            put("created", true)
            put("team", teamSummary(settingsStore.settingsFlow.value, created))
            if (memberIds.isNullOrEmpty()) put("warning", "该团当前没有成员，用户无法直接召唤，建议添加成员")
            put("next", "专家团已加入列表；用户勾选后才参与当前对话")
        }
    }

private fun deleteExpertTeamTool(settingsStore: SettingsStore): Tool =
    StudioCommon.studioTool(
        name = "delete_expert_team",
        description = "删除指定专家团（按 name 定位），团内专家成员保留不会被删除。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "要删除的专家团名称（按团名定位）"))
        },
    ) { args ->
        val (nameRaw, n1) = StudioCommon.stringField(args, "name"); if (n1 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", n1)
        val lookupName = nameRaw ?: StudioCommon.stringField(args, "team_id").first
        settingsStore.awaitLoaded()
        val (team, err) = StudioCommon.findTeam(settingsStore.settingsFlow.value, lookupName)
        if (team == null) return@studioTool (err ?: StudioCommon.fail("TEAM_NOT_FOUND", "团不存在"))
        settingsStore.update { s -> s.copy(expertTeams = s.expertTeams.filterNot { it.id == team.id }) }
        StudioCommon.ok {
            put("name", team.name)
            put("removed_member_count", team.expertIds.size)
            put("note", "团成员专家均已保留")
        }
    }
