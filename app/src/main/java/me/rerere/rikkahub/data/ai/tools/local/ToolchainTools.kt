package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.localtools.ExtensionInstaller
import me.rerere.rikkahub.data.localtools.MobiCodeCatalog
import me.rerere.rikkahub.data.localtools.ToolchainExecutor

/** 工具链增强：查看环境信息 / 检查命令是否可用。 */
internal fun buildEnvInfoTool(
    context: Context,
    executor: ToolchainExecutor,
    installer: ExtensionInstaller,
    defaultDir: String? = null,
): Tool = Tool(
    name = "env_info",
    description = "检查工具链环境与命令可用性。" +
        "用 {\"check\":[\"git\",\"apktool\"]} 确认命令是否存在（可一次查多个，最常用）；" +
        "用 {\"query\":\"apk\"} 模糊搜索命令名；都不传则只返回统计。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("check", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "要检查的命令名，如 [\"git\",\"apktool\"]。返回每个命令的 extension / system / false。")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "模糊搜索命令名，如 \"apk\"。仅在不知道确切名字时使用。")
                })
            },
        )
    },
    execute = {
        val p = it.jsonObject
        // 只扫一次目录：check 的归属判断和总数统计共用这一份结果
        val prefixCommands = installer.prefixManager.commandNames()
        // 系统命令目录：这些是 Android 自带的，永远可用，不受扩展影响
        val systemDirs = listOf("/system/bin", "/system/xbin", "/vendor/bin", "/system/sbin")

        // 返回三态：extension（扩展命令，走工具链环境）/ system（系统命令，始终可用）/ false（未安装）
        fun probe(name: String): String? = when {
            name in prefixCommands -> "extension"
            systemDirs.any { java.io.File(it, name).exists() } -> "system"
            else -> null
        }

        // 兼容三种传法：["git"]、["git","npm"]、以及模型常犯的 "git"（字符串）
        // 都解析成列表，避免模型传字符串时静默降级成统计分支
        val checkRaw = p["check"]?.let { el ->
            runCatching { el.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull } }.getOrNull()
                ?: runCatching { listOfNotNull(el.jsonPrimitive.contentOrNull) }.getOrNull()
        }?.map { it.trim() }?.filter { it.isNotBlank() }?.distinct()

        val query = p["query"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }

        val payload = buildJsonObject {
            when {
                !checkRaw.isNullOrEmpty() -> {
                    // 永不拒绝：超过上限只截断并标注，不报错，模型照样拿到结果
                    val names = checkRaw.take(50)
                    // 显式命名参数，避免与 lambda 的 it 混淆
                    for (name in names) {
                        val source = probe(name)
                        if (source != null) put(name, source) else put(name, false)
                    }
                    if (checkRaw.size > names.size) {
                        put("ignored", checkRaw.size - names.size)
                    }
                    // 告诉模型还有多少命令，避免它以为"只有查到的这几个"
                    put("total_commands", prefixCommands.size)
                    put("note", "extension=扩展命令(走工具链环境), system=系统命令(始终可用), false=未安装")
                }
                query != null -> {
                    val hits = prefixCommands.filter { it.contains(query, ignoreCase = true) }.sorted()
                    put("query", query)
                    put("matches", hits.size)
                    put("commands", buildJsonArray { hits.take(100).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    if (hits.size > 100) put("truncated", "${hits.size} 条命中，只显示前 100")
                    put("total_commands", prefixCommands.size)
                }
                else -> {
                    // 不返回任何命令名：强制模型带 check/query 来查，语义最干净
                    put("prefix", executor.currentEnv(projectRoot = defaultDir).prefix)
                    put("mode", "isolated-termux-prefix")
                    put("extension_count", installer.installed.value.size)
                    put("has_privilege", executor.hasPrivilege())
                    put("total_commands", prefixCommands.size)
                    put("hint", "用 {\"check\":[\"git\"]} 检查命令是否存在，或用 {\"query\":\"apk\"} 搜索命令名")
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/** 工具链增强：搜索扩展商店的 Termux 包。 */
internal fun buildPkgSearchTool(context: Context, installer: ExtensionInstaller): Tool = Tool(
    name = "pkg_search",
    description = "搜索扩展商店的 Termux 软件包（约 3000+ 个，来自在线索引）。Params: query(required), limit(optional default 20).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject { put("type", "string"); put("description", "搜索关键词（包名/描述）") })
                put("limit", buildJsonObject { put("type", "number"); put("description", "返回数量（默认 20，最大 100）") })
            },
            required = listOf("query"),
        )
    },
    execute = {
        val p = it.jsonObject
        val query = p["query"]?.jsonPrimitive?.contentOrNull ?: error("query is required")
        val limit = (p["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 20).coerceIn(1, 100)
        val all = MobiCodeCatalog.ensureTermuxIndex(context)
        val q = query.lowercase().trim()
        val results = all.filter { e ->
            e.name.contains(q, true) || e.description.contains(q, true) ||
                e.id.contains(q, true) || e.category.contains(q, true)
        }.take(limit)
        val payload = buildJsonObject {
            put("query", query)
            put("total", all.size)
            put("results", buildJsonArray {
                results.forEach { e ->
                    add(buildJsonObject {
                        put("id", e.id)
                        put("name", e.name)
                        put("version", e.version)
                        put("size", e.downloadSize)
                        put("category", e.category)
                        put("description", e.description)
                        put("depends", e.depends.size)
                        // 带上安装状态，否则模型搜到已装的包还会再 pkg_install 一次
                        put("installed", installer.isInstalled(e.id))
                    })
                }
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/** 工具链增强：安装扩展（自动依赖）。 */
internal fun buildPkgInstallTool(context: Context, installer: ExtensionInstaller): Tool = Tool(
    name = "pkg_install",
    description = "安装扩展商店中的 Termux 软件包（自动安装依赖）。Params: id(required, 包 id 或名称).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string"); put("description", "扩展 id（如 termux.python）或名称（如 python）") })
            },
            required = listOf("id"),
        )
    },
    execute = {
        val p = it.jsonObject
        val id = p["id"]?.jsonPrimitive?.contentOrNull ?: error("id is required")
        val all = MobiCodeCatalog.ensureTermuxIndex(context)
        val entry = all.firstOrNull { it.id == id || it.name.equals(id, ignoreCase = true) || it.id == "termux." + id.lowercase() }
            ?: error("未找到扩展：$id")
        if (installer.isInstalled(entry.id)) {
            listOf(UIMessagePart.Text("已安装：${entry.name} ${entry.version}"))
        } else {
            val result = installer.install(entry)
            result.fold(
                // depends 只是直接依赖，实际会递归安装传递依赖，这里不再报一个偏小的数字
                onSuccess = { rec -> listOf(UIMessagePart.Text("安装成功：${rec.name} ${rec.version}，依赖已一并安装")) },
                onFailure = { e -> listOf(UIMessagePart.Text("安装失败：${e.message ?: "未知错误"}")) },
            )
        }
    }
)

/** 工具链增强：卸载扩展（精确清理 prefix，恢复被覆盖的旧文件）。 */
internal fun buildPkgUninstallTool(installer: ExtensionInstaller): Tool = Tool(
    name = "pkg_uninstall",
    description = "卸载已安装的扩展，精确清理统一 prefix 中属于该包的文件/软链，恢复被覆盖的旧文件。Params: id(required, 包 id 或名称).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string"); put("description", "扩展 id（如 termux.python）或名称（如 python）") })
            },
            required = listOf("id"),
        )
    },
    execute = {
        val p = it.jsonObject
        val id = p["id"]?.jsonPrimitive?.contentOrNull ?: error("id is required")
        val rec = installer.installed.value.entries.firstOrNull { (key, value) ->
            key == id || value.name.equals(id, ignoreCase = true) || key == "termux." + id.lowercase()
        }
        if (rec == null) {
            listOf(UIMessagePart.Text("未安装：$id"))
        } else {
            val result = installer.uninstall(rec.key)
            result.fold(
                onSuccess = { listOf(UIMessagePart.Text("已卸载：${rec.value.name}")) },
                onFailure = { e -> listOf(UIMessagePart.Text("卸载失败：${e.message ?: "未知错误"}")) },
            )
        }
    }
)
