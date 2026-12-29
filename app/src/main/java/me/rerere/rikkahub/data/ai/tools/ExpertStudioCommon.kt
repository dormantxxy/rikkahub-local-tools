package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.BuiltinExperts
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

/**
 * 「模型建专家」技能与编辑工具的共享解析、定位、校验助手。
 *
 * 约定：
 * - 工具统一返回紧凑 JSON 文本（UIMessagePart.Text）；
 * - Schema 不用 nullable 联合 type（Gemini 兼容性差）；「不传 / 传值 / 重置默认」用显式布尔复位参数表达；
 * - 超长/类型错误直接返回失败码，不静默截断假装成功。
 */
internal object StudioCommon {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    const val DEFAULT_ICON = "users"

    val REASONING_LEVELS = listOf("off", "auto", "low", "medium", "high", "xhigh", "max")

    /** 与 LocalToolOption 的 @SerialName 对应（不用反射枚举子类，避免 R8 裁剪反射元数据） */
    val LOCAL_TOOL_IDS = listOf(
        "app_manager", "ask_user", "calendar", "chart_display", "clipboard", "cli", "file_tree",
        "files", "github", "javascript_engine", "logcat", "phone_use", "screen_time", "screenshot",
        "search_code", "shell", "time_info", "toolchain", "tts", "ui_automation", "web_fetch",
    )

    private val LOCAL_TOOL_MAP: Map<String, LocalToolOption> = mapOf(
        "javascript_engine" to LocalToolOption.JavascriptEngine,
        "time_info" to LocalToolOption.TimeInfo,
        "clipboard" to LocalToolOption.Clipboard,
        "tts" to LocalToolOption.Tts,
        "ask_user" to LocalToolOption.AskUser,
        "screen_time" to LocalToolOption.ScreenTime,
        "calendar" to LocalToolOption.Calendar,
        "chart_display" to LocalToolOption.ChartDisplay,
        "phone_use" to LocalToolOption.PhoneUse,
        "shell" to LocalToolOption.Shell,
        "files" to LocalToolOption.Files,
        "web_fetch" to LocalToolOption.WebFetch,
        "search_code" to LocalToolOption.SearchCode,
        "file_tree" to LocalToolOption.FileTree,
        "cli" to LocalToolOption.Cli,
        "toolchain" to LocalToolOption.Toolchain,
        "ui_automation" to LocalToolOption.UiAutomation,
        "screenshot" to LocalToolOption.Screenshot,
        "logcat" to LocalToolOption.Logcat,
        "app_manager" to LocalToolOption.AppManager,
        "github" to LocalToolOption.Github,
    )
    private val LOCAL_TOOL_ID_BY_OPTION: Map<LocalToolOption, String> =
        LOCAL_TOOL_MAP.entries.associate { (k, v) -> v to k }

    fun text(content: String): List<UIMessagePart> = listOf(UIMessagePart.Text(content))

    fun ok(body: JsonObjectBuilder.() -> Unit = {}): List<UIMessagePart> =
        text(buildJsonObject { put("ok", true); body() }.toString())

    private val UUID_IN_TEXT = Regex(
        """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
    )

    /** 报错兜底脱敏：任何动态拼接漏网的 UUID 都不发给模型 */
    private fun scrubUuid(text: String): String =
        UUID_IN_TEXT.replace(text, "指定项")

    fun fail(
        code: String,
        message: String,
        next: String? = null,
        extra: JsonObjectBuilder.() -> Unit = {},
    ): List<UIMessagePart> = text(buildJsonObject {
        put("ok", false)
        put("code", code)
        put("error", scrubUuid(message))
        if (next != null) put("next", scrubUuid(next))
        extra()
    }.toString())

    fun prop(type: String, description: String? = null) = buildJsonObject {
        put("type", type)
        if (description != null) put("description", description)
    }

    fun propStringArray(description: String? = null) = buildJsonObject {
        put("type", "array")
        put("items", buildJsonObject { put("type", "string") })
        if (description != null) put("description", description)
    }

    fun propFiles(description: String) = buildJsonObject {
        put("type", "array")
        put("items", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("path", prop("string", "技能目录内的相对文件路径，如 scripts/run.py"))
                put("content", prop("string", "UTF-8 文本内容"))
            })
            put("required", JsonArray(listOf(JsonPrimitive("path"), JsonPrimitive("content"))))
        })
        put("description", description)
    }

    /** 统一构造 Tool 的小工厂 */
    /** 34 个内置专家/团头像 key 与中文名（与 UI 的 EXPERT_ICON_OPTIONS 一一对应） */
    val EXPERT_ICON_KEYS: List<Pair<String, String>> = listOf(
        "code" to "代码", "source" to "源码", "folder-code" to "工程", "bug" to "调试",
        "test" to "测试", "flash" to "性能", "globe" to "网络", "analytics" to "分析",
        "chart" to "图表", "chart-analysis" to "数据", "table" to "表格", "target" to "目标",
        "flow" to "流程", "structure" to "结构", "puzzle" to "方案", "palette" to "设计",
        "pencil" to "写作", "translate" to "翻译", "megaphone" to "运营", "scale" to "法务",
        "calculator" to "财务", "graduate" to "学习", "book" to "阅读", "briefcase" to "求职",
        "presentation" to "演示", "shield" to "安全", "note" to "记录", "clipboard" to "纪要",
        "terminal" to "终端", "command" to "脚本", "computer" to "设备", "layers" to "分层",
        "idea" to "创意", "users" to "团队",
    )

    /** 头像入参规范化：支持 http(s) 网络头像 URL、内置头像 key 或中文名；返回 Pair(规范化值, 错误提示) */
    fun normalizeIconInput(raw: String?, defaultKey: String = "users"): Pair<String, String?> {
        if (raw == null) return defaultKey to null
        val s = raw.trim()
        if (s.isEmpty()) return defaultKey to null
        if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            if (s.length > 500 || s.any { it.isWhitespace() || it == '"' || it == '<' || it == '>' }) {
                return "" to "icon 图片链接格式不正确（应为不含空白的 http(s) URL）"
            }
            return s to null
        }
        val hit = EXPERT_ICON_KEYS.firstOrNull { it.first.equals(s, ignoreCase = true) || it.second == s }
        if (hit != null) return hit.first to null
        val sample = EXPERT_ICON_KEYS.take(10).joinToString("、") { "${it.first}(${it.second})" }
        return "" to "未知内置头像「${s.take(20)}」。可传内置头像 key（如 $sample，完整 34 个见 list_expert_studio kind=options）或直接传 https 图片链接"
    }

    fun studioTool(
        name: String,
        description: String,
        required: List<String> = emptyList(),
        parallelizable: Boolean = false,
        props: JsonObjectBuilder.() -> Unit,
        execute: suspend (JsonObject) -> List<UIMessagePart>,
    ): Tool = Tool(
        name = name,
        description = description,
        parallelizable = parallelizable,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject(props),
                required = if (required.isEmpty()) null else required,
            )
        },
        execute = { args ->
            val obj = args as? JsonObject
            if (obj == null) fail("INVALID_ARGS", "参数必须是 JSON 对象")
            else execute(obj)
        },
    )

    /** 读取字符串字段；非字符串类型返回错误描述 */
    fun stringField(args: JsonObject, key: String): Pair<String?, String?> {
        val el = args[key] ?: return null to null
        if (el is JsonNull) return null to null
        if (el !is JsonPrimitive || !el.isString) return null to "$key 必须是字符串"
        return el.content to null
    }

    fun boolField(args: JsonObject, key: String, default: Boolean = false): Pair<Boolean, String?> {
        val el = args[key] ?: return default to null
        if (el is JsonNull) return default to null
        if (el !is JsonPrimitive || el.isString) return false to "$key 必须是布尔值（true 或 false）"
        val b = el.booleanOrNull ?: return false to "$key 必须是布尔值（true 或 false）"
        return b to null
    }

    fun intField(args: JsonObject, key: String, default: Int): Pair<Int, String?> {
        val el = args[key] ?: return default to null
        if (el is JsonNull) return default to null
        if (el !is JsonPrimitive || el.isString) return default to "$key 必须是整数"
        val v = el.intOrNull ?: return default to "$key 必须是整数"
        return v to null
    }

    fun stringArrayField(args: JsonObject, key: String): Pair<List<String>?, String?> {
        val el = args[key] ?: return null to null
        if (el is JsonNull) return null to null
        val arr = el as? JsonArray ?: return null to "$key 必须是字符串数组"
        val result = ArrayList<String>(arr.size)
        for (item in arr) {
            val p = item as? JsonPrimitive
            if (p == null || !p.isString) return null to "$key 的元素必须全部是字符串"
            result.add(p.content)
        }
        return result to null
    }

    /** 清理落单代理字符，防止下发模型或写库时出现半个 emoji */
    fun clean(s: String): String = s.replaceLoneSurrogates()

    fun sanitizeResult(raw: String, openTag: String): String {
        val cleaned = clean(raw).trim()
        return cleaned.replace("<$openTag", "&lt;$openTag")
    }

    /** 可空数字字段：未传或 null 返回 null；显式数字返回 Float */
    fun nullableFloatField(args: JsonObject, key: String): Pair<Float?, String?> {
        val el = args[key] ?: return null to null
        if (el is JsonNull) return null to null
        if (el !is JsonPrimitive || el.isString) return null to "$key 必须是数字"
        val v = el.content.toFloatOrNull() ?: return null to "$key 必须是数字"
        if (!v.isFinite()) return null to "$key 必须是有限数值"
        return v to null
    }

    fun parseReasoning(raw: String): ReasoningLevel? = runCatching {
        json.decodeFromJsonElement(ReasoningLevel.serializer(), JsonPrimitive(raw.trim().lowercase()))
    }.getOrNull()

    fun parseLocalTool(raw: String): LocalToolOption? = LOCAL_TOOL_MAP[raw.trim()]

    fun parseLocalTools(ids: List<String>): Pair<List<LocalToolOption>?, String?> {
        val result = LinkedHashSet<LocalToolOption>()
        val unknown = mutableListOf<String>()
        for (raw in ids) {
            val option = parseLocalTool(raw)
            if (option == null) unknown.add(raw) else result.add(option)
        }
        if (unknown.isNotEmpty()) {
            return null to "未知的 local_tools: ${unknown.joinToString("、")}；可选值: ${LOCAL_TOOL_IDS.joinToString(", ")}"
        }
        return result.toList() to null
    }

    /** 按模型显示名或接口 modelId 解析聊天模型（模型侧不接触模型 UUID） */
    fun parseChatModel(settings: Settings, raw: String?): Pair<Uuid?, String?> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to null
        val chatModels = settings.providers.flatMap { p -> p.models.filter { it.type == ModelType.CHAT } }
        // 兼容内部旧调用传入 UUID 的情况，但绝不把 UUID 回显进错误文案
        val asUuid = runCatching { Uuid.parse(trimmed) }.getOrNull()
        if (asUuid != null) {
            val m = chatModels.firstOrNull { it.id == asUuid }
                ?: return null to "指定的模型已不在当前配置中，请用模型名称指定（可用 list_expert_studio 的 kind=options 查看可选模型名称）"
            return m.id to null
        }
        val matches = chatModels.filter {
            it.displayName.equals(trimmed, ignoreCase = true) || it.modelId.equals(trimmed, ignoreCase = true)
        }
        if (matches.isEmpty()) {
            return null to "找不到名为「$trimmed」的聊天模型（可用 list_expert_studio 的 kind=options 查看可选模型的 chat_model 名称）"
        }
        if (matches.distinctBy { it.id }.size > 1) {
            val opts = matches.distinctBy { it.id }.take(8).joinToString("、") { m ->
                val providerName = settings.providers.firstOrNull { pr -> pr.models.any { it.id == m.id } }?.name.orEmpty()
                if (providerName.isBlank()) m.displayName.ifBlank { m.modelId } else "$providerName 下的 ${m.displayName.ifBlank { m.modelId }}"
            }
            return null to "名称「$trimmed」匹配到多个不同模型（$opts），请换一个更明确的模型名称（可用 list_expert_studio 的 kind=options 查看）"
        }
        return matches.first().id to null
    }

    fun modelDisplayName(settings: Settings, modelId: Uuid?): String {
        if (modelId == null) return ""
        val m = settings.providers.firstNotNullOfOrNull { pr -> pr.models.firstOrNull { it.id == modelId } } ?: return ""
        return m.displayName.ifBlank { m.modelId }
    }

    fun findExpert(settings: Settings, nameRaw: String?): Pair<Expert?, List<UIMessagePart>?> {
        val nameTrim = nameRaw?.trim().orEmpty()
        if (nameTrim.isEmpty()) {
            return null to fail("TARGET_REQUIRED", "需要传 name（专家名称）指定目标专家", "不确定专家名时可先调用 list_expert_studio 查看")
        }
        // 兼容内部旧消息里传 UUID 的情况，但报错不回显 UUID
        val asUuid = runCatching { Uuid.parse(nameTrim) }.getOrNull()
        if (asUuid != null) {
            val expert = settings.experts.firstOrNull { it.id == asUuid }
            return expert to (if (expert != null) null else fail("EXPERT_NOT_FOUND", "指定专家已不在列表中", "请改用专家名称并调用 list_expert_studio 查看现有专家"))
        }
        val matches = settings.experts.filter { it.name.trim().equals(nameTrim, ignoreCase = true) }
        return when {
            matches.isEmpty() -> null to fail(
                "EXPERT_NOT_FOUND",
                "找不到名为「$nameTrim」的专家",
                "确认专家名称，或调用 list_expert_studio 查看现有专家名称",
            ) {
                val candidates = settings.experts.map { it.name }.take(12)
                putJsonArray("existing_names_sample") { candidates.forEach { n -> add(n) } }
            }
            matches.size > 1 -> null to fail(
                "AMBIGUOUS_NAME",
                "有 ${matches.size} 个同名专家「$nameTrim」，按名字无法唯一确定要改哪一个",
                "为避免改错专家，请先在设置里给同名专家改成不同名字后再操作（或新建一个不重复的名字）",
            ) {
                putJsonArray("candidates") {
                    matches.take(10).forEach { m ->
                        add(buildJsonObject { put("name", m.name); put("description", m.description.take(60)) })
                    }
                }
            }
            else -> matches.first() to null
        }
    }

    fun findTeam(settings: Settings, nameRaw: String?): Pair<ExpertTeam?, List<UIMessagePart>?> {
        val nameTrim = nameRaw?.trim().orEmpty()
        if (nameTrim.isEmpty()) {
            return null to fail("TARGET_REQUIRED", "需要传 name（专家团名称）指定目标专家团")
        }
        val asUuid = runCatching { Uuid.parse(nameTrim) }.getOrNull()
        if (asUuid != null) {
            val team = settings.expertTeams.firstOrNull { it.id == asUuid }
            return team to (if (team != null) null else fail("TEAM_NOT_FOUND", "指定专家团已不在列表中", "请改用团名称并调用 list_expert_studio 查看"))
        }
        val matches = settings.expertTeams.filter { it.name.trim().equals(nameTrim, ignoreCase = true) }
        return when {
            matches.isEmpty() -> null to fail("TEAM_NOT_FOUND", "找不到名为「$nameTrim」的专家团", "确认团名称，或调用 list_expert_studio 查看现有专家团")
            matches.size > 1 -> null to fail("AMBIGUOUS_NAME", "有多个同名团「$nameTrim」，请先在设置里重命名其中一个后再操作")
            else -> matches.first() to null
        }
    }

    fun findUnknownSkillNames(skillManager: SkillManager, names: List<String>): List<String> {
        if (names.isEmpty()) return emptyList()
        val installed = skillManager.listExpertSkills().map { it.name }.toSet()
        val trimmed = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return trimmed.filter { it !in installed }
    }

    fun resolveAssignTargets(settings: Settings, targets: List<String>): Pair<List<Uuid>?, List<UIMessagePart>?> {
        val uuids = LinkedHashSet<Uuid>()
        for (t in targets.map { it.trim() }.filter { it.isNotEmpty() }) {
            val (expert, error) = findExpert(settings, t)
            if (expert == null) return null to (error ?: fail("ASSIGN_TARGET_INVALID", "assign_to 指定的专家名称无效"))
            uuids.add(expert.id)
        }
        return uuids.toList() to null
    }

    fun assignSkillToExperts(settings: Settings, targetIds: List<Uuid>, skillName: String): Pair<Settings, List<String>> {
        val idSet = targetIds.toSet()
        val changed = mutableListOf<String>()
        val updated = settings.experts.map { e ->
            if (e.id !in idSet) return@map e
            val current = e.enabledSkills.orEmpty()
            if (skillName in current) e else {
                changed.add(e.name)
                e.copy(enabledSkills = current + skillName)
            }
        }
        return settings.copy(experts = updated) to changed
    }

    fun chatModelOptionsJson(settings: Settings): List<JsonObject> =
        settings.providers.flatMap { provider ->
            provider.models.filter { it.type == ModelType.CHAT }.map { m ->
                buildJsonObject {
                    put("chat_model", m.displayName.ifBlank { m.modelId })
                    put("model_name", m.modelId)
                    put("provider", provider.name)
                }
            }
        }

    private val builtinExpertIds by lazy { BuiltinExperts.experts.map { it.id }.toSet() }

    fun isBuiltinExpert(e: Expert): Boolean = e.id in builtinExpertIds

    fun localToolOptionId(option: LocalToolOption): String =
        LOCAL_TOOL_ID_BY_OPTION[option] ?: option.toString()

    fun reasoningId(level: ReasoningLevel): String = runCatching {
        json.encodeToJsonElement(ReasoningLevel.serializer(), level).jsonPrimitive.content
    }.getOrDefault("auto")

    fun expertSummary(settings: Settings, e: Expert) = buildJsonObject {
        put("name", e.name)
        put("description", e.description.take(80))
        put("icon", e.icon)
        put("reasoning_level", reasoningId(e.reasoningLevel))
        put("chat_model", modelDisplayName(settings, e.chatModelId))
        put("local_tools_inherit", e.localTools == null)
        putJsonArray("local_tools") { e.localTools?.forEach { t -> add(localToolOptionId(t)) } }
        putJsonArray("enabled_skills") { e.enabledSkills.orEmpty().forEach { add(it) } }
        put("is_builtin", isBuiltinExpert(e))
    }
}
