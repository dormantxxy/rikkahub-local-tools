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

    fun fail(
        code: String,
        message: String,
        next: String? = null,
        extra: JsonObjectBuilder.() -> Unit = {},
    ): List<UIMessagePart> = text(buildJsonObject {
        put("ok", false)
        put("code", code)
        put("error", message)
        if (next != null) put("next", next)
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

    fun parseChatModelId(settings: Settings, raw: String?): Pair<Uuid?, String?> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to null
        val uuid = runCatching { Uuid.parse(trimmed) }.getOrNull()
            ?: return null to "chat_model_id 不是合法的 UUID: $trimmed"
        val exists = settings.providers.any { provider -> provider.models.any { it.id == uuid && it.type == ModelType.CHAT } }
        if (!exists) return null to "chat_model_id 不在可用模型列表中: $trimmed（可用 list_expert_studio 的 kind=options 查看可选模型）"
        return uuid to null
    }

    fun findExpert(settings: Settings, expertIdRaw: String?, nameRaw: String?): Pair<Expert?, List<UIMessagePart>?> {
        val idTrim = expertIdRaw?.trim().orEmpty()
        val nameTrim = nameRaw?.trim().orEmpty()
        if (idTrim.isEmpty() && nameTrim.isEmpty()) {
            return null to fail("TARGET_REQUIRED", "需要传 expert_id 或 name 指定目标专家", "不确定 id 时可先调用 list_expert_studio")
        }
        if (idTrim.isNotEmpty()) {
            val uuid = runCatching { Uuid.parse(idTrim) }.getOrNull()
                ?: return null to fail("INVALID_ID", "expert_id 不是合法 UUID: $idTrim")
            val expert = settings.experts.firstOrNull { it.id == uuid }
                ?: return null to fail("EXPERT_NOT_FOUND", "找不到专家 id: $idTrim", "可先调用 list_expert_studio 查看现有专家")
            if (nameTrim.isNotEmpty() && !expert.name.trim().equals(nameTrim, ignoreCase = true)) {
                return null to fail("TARGET_MISMATCH", "expert_id 对应的是「${expert.name}」，与传入的 name「$nameTrim」不一致")
            }
            return expert to null
        }
        val matches = settings.experts.filter { it.name.trim().equals(nameTrim, ignoreCase = true) }
        return when {
            matches.isEmpty() -> null to fail(
                "EXPERT_NOT_FOUND",
                "找不到名为「$nameTrim」的专家",
                "确认专家名称，或调用 list_expert_studio 查看",
            ) {
                val candidates = settings.experts.map { it.name }.take(12)
                putJsonArray("existing_names_sample") { candidates.forEach { n -> add(n) } }
            }
            matches.size > 1 -> null to fail("AMBIGUOUS_NAME", "有 ${matches.size} 个同名专家「$nameTrim」，请传 expert_id 精确指定", "从 candidates 里选一个 expert_id") {
                putJsonArray("candidates") {
                    matches.take(10).forEach { m ->
                        add(buildJsonObject { put("expert_id", m.id.toString()); put("name", m.name) })
                    }
                }
            }
            else -> matches.first() to null
        }
    }

    fun findTeam(settings: Settings, teamIdRaw: String?, nameRaw: String?): Pair<ExpertTeam?, List<UIMessagePart>?> {
        val idTrim = teamIdRaw?.trim().orEmpty()
        val nameTrim = nameRaw?.trim().orEmpty()
        if (idTrim.isEmpty() && nameTrim.isEmpty()) {
            return null to fail("TARGET_REQUIRED", "需要传 team_id 或 name 指定目标团")
        }
        if (idTrim.isNotEmpty()) {
            val uuid = runCatching { Uuid.parse(idTrim) }.getOrNull()
                ?: return null to fail("INVALID_ID", "team_id 不是合法 UUID: $idTrim")
            val team = settings.expertTeams.firstOrNull { it.id == uuid }
                ?: return null to fail("TEAM_NOT_FOUND", "找不到团 id: $idTrim", "可先调用 list_expert_studio 查看现有专家团")
            if (nameTrim.isNotEmpty() && !team.name.trim().equals(nameTrim, ignoreCase = true)) {
                return null to fail("TARGET_MISMATCH", "team_id 对应的是团「${team.name}」，与传入的 name「$nameTrim」不一致")
            }
            return team to null
        }
        val matches = settings.expertTeams.filter { it.name.trim().equals(nameTrim, ignoreCase = true) }
        return when {
            matches.isEmpty() -> null to fail("TEAM_NOT_FOUND", "找不到名为「$nameTrim」的专家团")
            matches.size > 1 -> null to fail("AMBIGUOUS_NAME", "有多个同名团「$nameTrim」，请传 team_id 指定")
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
            val uuid = runCatching { Uuid.parse(t) }.getOrNull()
            if (uuid != null) {
                val e = settings.experts.firstOrNull { it.id == uuid }
                    ?: return null to fail("ASSIGN_TARGET_NOT_FOUND", "assign_to 中的专家 id 不存在: $t")
                uuids.add(e.id)
            } else {
                val (expert, error) = findExpert(settings, null, t)
                if (expert == null) return null to (error ?: fail("ASSIGN_TARGET_INVALID", "assign_to 目标无效: $t"))
                uuids.add(expert.id)
            }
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
                    put("chat_model_id", m.id.toString())
                    put("model", m.displayName.ifBlank { m.modelId })
                    put("model_id", m.modelId)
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

    fun expertSummary(e: Expert) = buildJsonObject {
        put("expert_id", e.id.toString())
        put("name", e.name)
        put("description", e.description.take(80))
        put("icon", e.icon)
        put("reasoning_level", reasoningId(e.reasoningLevel))
        put("chat_model_id", e.chatModelId?.toString() ?: "")
        put("local_tools_inherit", e.localTools == null)
        putJsonArray("local_tools") { e.localTools?.forEach { t -> add(localToolOptionId(t)) } }
        putJsonArray("enabled_skills") { e.enabledSkills.orEmpty().forEach { add(it) } }
        put("is_builtin", isBuiltinExpert(e))
    }
}
