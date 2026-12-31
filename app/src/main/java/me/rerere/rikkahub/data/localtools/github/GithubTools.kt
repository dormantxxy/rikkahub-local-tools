package me.rerere.rikkahub.data.localtools.github

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * GitHub 内置本地工具：纯 Kotlin + GitHub REST API，不依赖 shell / git / curl / python。
 * 写操作防误触：branch 必填、删除/合并/触发需 confirm；输出默认 ≤7KB 并支持按需分段读取。
 */
object GithubTools {

    val catalog: List<GithubToolInfo> = listOf(
        GithubToolInfo("gh_whoami", listOf("-"), "查看当前登录账号与 Token 权限", false),
        GithubToolInfo("gh_repos", listOf("-"), "列出账号或组织的仓库", false),
        GithubToolInfo("gh_repo", listOf("create", "get", "update", "delete", "fork", "transfer"), "建仓/查仓/改仓/删仓（confirm）/fork/转移", true),
        GithubToolInfo("gh_branch", listOf("list", "create", "delete", "create_tag"), "分支与 tag 列表、新建、删除、打 tag", true),
        GithubToolInfo("gh_commits", listOf("list", "get", "compare"), "提交历史、提交改动、版本对比", false),
        GithubToolInfo("gh_file", listOf("read", "write", "delete", "copy"), "读文件/列目录（支持行段、大文件）、写、删、跨仓复制", true),
        GithubToolInfo("gh_tree", listOf("-"), "递归列出仓库目录树（支持路径过滤）", false),
        GithubToolInfo("gh_issues", listOf("list", "get", "create", "update", "comment", "close"), "Issue 列表、详情、创建、编辑、评论、关闭", true),
        GithubToolInfo("gh_pulls", listOf("list", "get", "create", "update", "merge", "close", "review", "comment", "files"), "PR 全流程与评审、评论、文件列表", true),
        GithubToolInfo("gh_actions", listOf("workflows", "list", "get", "errors", "logs", "dispatch", "cancel", "rerun", "rerun_failed", "download_artifact"), "Actions 全流程：workflow 列表、运行状态、日志、触发、重跑、产物", true),
        GithubToolInfo("gh_releases", listOf("list", "get", "create", "update", "delete", "upload", "download", "delete_asset"), "Release 管理、资产上传/替换/下载到指定目录", true),
        GithubToolInfo("gh_search", listOf("-"), "搜索代码、仓库和 Issue", false),
        GithubToolInfo("gh_push", listOf("-"), "一次提交多文件/二进制/删除（base_sha 防覆盖）", true),
        GithubToolInfo("gh_cache", listOf("-"), "按行段读取已落盘的日志、diff、大文件缓存", false),
        GithubToolInfo("gh_rate_limit", listOf("-"), "查看 GitHub API 限流余量与重置时间", false),
    )

    fun createTools(tokenProvider: () -> String, workDirProvider: () -> String): List<Tool> {
        if (tokenProvider().isBlank()) return emptyList()
        val client = GithubClient(tokenProvider, workDirProvider)
        val waitBudget = ConcurrentHashMap<String, Int>()
        return listOf(
            tool("gh_whoami", WHOAMI_DESC, buildJsonObject { }, emptyList(), client) { _, c ->
                val resp = c.call("GET", c.path("user"))
                if (!resp.ok) return@tool resp.body
                val scopes = resp.headers["x-oauth-scopes"].orEmpty()
                val u = resp.json
                "账号=${u.str("login")} id=${u.str("id")} 权限范围=${scopes.ifBlank { "fine-grained/未返回" }}"
            },
            tool(
                "gh_repos", REPOS_DESC,
                buildJsonObject {
                    putString("owner", "用户名/组织；缺省当前账号")
                    putString("page", "页码")
                },
                emptyList(), client,
            ) { a, c ->
                val page = a.str("page").ifBlank { "1" }
                val owner = a.str("owner")
                val path = if (owner.isBlank()) c.path("user", "repos") else c.path("orgs", owner, "repos")
                val resp = c.call("GET", path, mapOf("per_page" to "30", "page" to page, "sort" to "updated"))
                if (resp.status == 404 && owner.isNotBlank()) {
                    val retry = c.call("GET", c.path("users", owner, "repos"), mapOf("per_page" to "30", "page" to page))
                    if (retry.ok) return@tool renderRepos(retry, c)
                    return@tool resp.body
                }
                if (!resp.ok) return@tool resp.body
                renderRepos(resp, c)
            },
            tool(
                "gh_repo", REPO_DESC,
                buildJsonObject {
                    putEnum("action", listOf("create", "get", "update", "delete", "fork", "transfer"), "")
                    putString("repo", "owner/name；create 时不用，其余必填")
                    putString("name", "create 的仓库名；fork 时可另起名")
                    putString("owner", "create 到组织时填组织名；缺省建到当前账号")
                    putString("description", "仓库描述")
                    putString("private", "公开/私有：public|private 或 true/false；create 缺省 public，update 用于改可见性")
                    putString("auto_init", "create 时初始化 README，默认 true")
                    putString("gitignore_template", "如 Android、Kotlin")
                    putString("license_template", "如 mit、apache-2.0")
                    putString("archived", "update 时 true/false 归档")
                    putString("default_branch", "update 时改默认分支")
                    putString("new_owner", "transfer 的目标账号/组织")
                    putString("confirm", "delete 传 repo；transfer 传 repo@new_owner")
                },
                listOf("action"), client,
            ) { a, c ->
                val action = a.str("action")
                val repoRaw = a.str("repo").trim().trimEnd('/').removeSuffix(".git")
                // create 时仓库还不存在，不能走 parseRepo 的存在性/格式报错口径，只在真正需要 owner/name 的分支解析
                when (action) {
                    "create" -> {
                        val name = a.str("name").ifBlank { repoRaw.substringAfterLast('/') }
                        if (name.isBlank()) return@tool "create 需要 name（仓库名）"
                        if (!name.matches(Regex("[A-Za-z0-9._-]+"))) return@tool "仓库名只能含字母数字和 . _ -：$name"
                        val org = a.str("owner")
                        val body = buildJsonObject {
                            put("name", name)
                            a.str("description").takeIf { it.isNotBlank() }?.let { put("description", it) }
                            parseVisibility(a.str("private"))?.let { put("private", it) }
                            put("auto_init", a.str("auto_init").ifBlank { "true" }.toBoolean())
                            a.str("gitignore_template").takeIf { it.isNotBlank() }?.let { put("gitignore_template", it) }
                            a.str("license_template").takeIf { it.isNotBlank() }?.let { put("license_template", it) }
                        }
                        val path = if (org.isBlank()) c.path("user", "repos") else c.path("orgs", org, "repos")
                        val resp = c.call("POST", path, body = body)
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        "已创建 ${o.str("full_name")} [${if (o.str("private") == "true") "私有" else "公开"}] 默认分支=${o.str("default_branch")} ${o.str("html_url")}"
                    }
                    "get" -> {
                        val repo = c.parseRepo(repoRaw)
                        val resp = c.call("GET", c.path("repos", repo))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        buildString {
                            append("${o.str("full_name")} [${if (o.str("private") == "true") "私有" else "公开"}]")
                            if (o.str("archived") == "true") append(" [已归档]")
                            append("\n默认分支=${o.str("default_branch")} 大小=${o.str("size")}KB stars=${o.str("stargazers_count")} forks=${o.str("forks_count")}")
                            append("\n语言=${o.str("language").ifBlank { "-" }} 创建=${o.str("created_at")} 推送=${o.str("pushed_at")}")
                            append("\n远程=${o.str("clone_url")}")
                            append("\n说明=" + o.str("description").ifBlank { "(无)" })
                        }
                    }
                    "update" -> {
                        val repo = c.parseRepo(repoRaw)
                        val body = buildJsonObject {
                            a.str("name").takeIf { it.isNotBlank() }?.let { put("name", it) }
                            a.str("description").takeIf { it.isNotBlank() }?.let { put("description", it) }
                            parseVisibility(a.str("private"))?.let { put("private", it) }
                            a.str("archived").takeIf { it.isNotBlank() }?.let { put("archived", it.toBoolean()) }
                            a.str("default_branch").takeIf { it.isNotBlank() }?.let { put("default_branch", it) }
                        }
                        if (body.isEmpty()) return@tool "update 无可改字段（name/description/private/archived/default_branch）"
                        val resp = c.call("PATCH", c.path("repos", repo), body = body)
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        "已更新 ${o.str("full_name")} 默认分支=${o.str("default_branch")} 归档=${o.str("archived")}"
                    }
                    "delete" -> {
                        val repo = c.parseRepo(repoRaw)
                        if (a.str("confirm") != repo) return@tool "删除仓库不可恢复，需传 confirm=\"$repo\"，未执行"
                        val resp = c.call("DELETE", c.path("repos", repo))
                        if (!resp.ok) return@tool resp.body
                        "已删除仓库 $repo"
                    }
                    "fork" -> {
                        val repo = c.parseRepo(repoRaw)
                        val body = buildJsonObject {
                            a.str("owner").takeIf { it.isNotBlank() }?.let { put("organization", it) }
                            a.str("name").takeIf { it.isNotBlank() }?.let { put("name", it) }
                        }
                        val resp = c.call("POST", c.path("repos", repo, "forks"), body = body)
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        "已发起 fork → ${o.str("full_name")}（GitHub 异步创建，稍后用 gh_repo(get) 确认）"
                    }
                    "transfer" -> {
                        val repo = c.parseRepo(repoRaw)
                        val newOwner = a.str("new_owner").ifBlank { return@tool "transfer 需要 new_owner" }
                        if (a.str("confirm") != "$repo@$newOwner") return@tool "需传 confirm=\"$repo@$newOwner\"，未执行"
                        val resp = c.call("POST", c.path("repos", repo, "transfer"), body = buildJsonObject { put("new_owner", newOwner) })
                        if (!resp.ok) return@tool resp.body
                        "已转移 $repo → $newOwner（GitHub 处理需几秒，之后用新路径访问）"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_branch", BRANCH_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("list", "create", "delete", "create_tag"), "")
                    putString("name", "分支名或 tag 名")
                    putString("from_sha", "起始 commit sha；缺省默认分支 head")
                    putString("ref", "delete 完整 ref（如 tags/v1 或 heads/dev）")
                    putString("confirm", "删除时传 repo@ref")
                    putString("page", "页码")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                when (a.str("action")) {
                    "list" -> {
                        val page = a.str("page").ifBlank { "1" }
                        val resp = c.call("GET", c.path("repos", repo, "branches"), mapOf("per_page" to "100", "page" to page))
                        if (!resp.ok) return@tool resp.body
                        val branches = resp.json.arr().mapNotNull {
                            val o = it.obj() ?: return@mapNotNull null
                            "${o.str("name")}(${o.obj("commit")?.str("sha")?.take(8).orEmpty()})"
                        }
                        val tags = c.call("GET", c.path("repos", repo, "tags"), mapOf("per_page" to "100"))
                        val tagList = if (tags.ok) tags.json.arr().mapNotNull {
                            val o = it.obj() ?: return@mapNotNull null
                            "${o.str("name")}(${o.obj("commit")?.str("sha")?.take(8).orEmpty()})"
                        } else emptyList()
                        "repo=$repo 分支(${branches.size}): ${branches.joinToString(", ")}\ntag(${tagList.size}): ${tagList.joinToString(", ").ifBlank { "无" }}"
                    }
                    "create", "create_tag" -> {
                        val isTag = a.str("action") == "create_tag" || a.str("name").startsWith("tags/")
                        val rawName = a.str("name").removePrefix("heads/").removePrefix("tags/")
                        if (rawName.isBlank()) return@tool "需要 name"
                        val refName = (if (isTag) "tags/" else "heads/") + rawName
                        val from = a.str("from_sha")
                        val sha = if (from.isNotBlank()) {
                            // 支持：分支名(如 main / release/x)、完整 40 位 sha、短 sha；统一解析为可用的对象 sha
                            when {
                                from.matches(Regex("[0-9a-fA-F]{40}")) -> from
                                else -> {
                                    val asBranch = c.call("GET", c.path("repos", repo, "git", "ref", "heads", from))
                                    when {
                                        asBranch.ok -> asBranch.json.obj()?.obj("object")?.str("sha").orEmpty()
                                        from.matches(Regex("[0-9a-fA-F]{7,39}")) -> {
                                            val commit = c.call("GET", c.path("repos", repo, "git", "commits", from))
                                            if (commit.ok) commit.json.obj()?.str("sha").orEmpty()
                                            else from
                                        }
                                        else -> from
                                    }
                                }
                            }
                        } else {
                            val info = c.call("GET", c.path("repos", repo))
                            if (!info.ok) return@tool info.body
                            val defBranch = info.json.obj()?.str("default_branch") ?: "main"
                            val head = c.call("GET", c.path("repos", repo, "git", "ref", "heads", defBranch))
                            if (!head.ok) return@tool head.body
                            head.json.obj()?.obj("object")?.str("sha") ?: return@tool "无法获取默认分支 sha"
                        }
                        if (sha.isBlank()) return@tool "无法解析 from_sha=\"$from\" 为分支或提交"
                        val resp = c.call("POST", c.path("repos", repo, "git", "refs"), body = buildJsonObject {
                            put("ref", "refs/$refName")
                            put("sha", sha)
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已创建 ${if (isTag) "tag" else "分支"} $rawName (${sha.take(8)})"
                    }
                    "delete" -> {
                        val ref = a.str("ref").ifBlank {
                            val name = a.str("name").ifBlank { return@tool "需要 ref 或 name" }
                            when {
                                name.startsWith("refs/") -> name.removePrefix("refs/")
                                name.startsWith("heads/") || name.startsWith("tags/") -> name
                                else -> "heads/$name"
                            }
                        }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$ref") return@tool "需传 confirm=\"$repo@$ref\"，未执行"
                        val resp = c.call("DELETE", c.path("repos", repo, "git", "refs", ref))
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已删除 $ref"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_commits", COMMITS_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("list", "get", "compare"), "")
                    putString("branch", "分支；缺省默认分支")
                    putString("path", "按路径过滤；compare 时取单文件 patch")
                    putString("sha", "commit sha")
                    putString("base", "compare 基准")
                    putString("head", "compare 目标")
                    putString("page", "页码")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                when (a.str("action")) {
                    "list" -> {
                        val q = mutableMapOf("per_page" to "20", "page" to a.str("page").ifBlank { "1" })
                        a.str("branch").takeIf { it.isNotBlank() }?.let { q["sha"] = it }
                        a.str("path").takeIf { it.isNotBlank() }?.let { q["path"] = it }
                        val resp = c.call("GET", c.path("repos", repo, "commits"), q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            val msg = o.obj("commit")?.str("message")?.lineSequence()?.first().orEmpty().take(90)
                            "${o.str("sha").take(8)} ${o.obj("commit")?.obj("author")?.str("name").orEmpty()} $msg"
                        }
                        val next = c.nextPage(resp.headers)
                        "repo=$repo 提交:\n${items.joinToString("\n")}\nnext: " + if (next != null) "page=$next" else "无更多页"
                    }
                    "get" -> {
                        val sha = a.str("sha").ifBlank { return@tool "需要 sha" }
                        val resp = c.call("GET", c.path("repos", repo, "commits", sha))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val msg = o.obj("commit")?.str("message").orEmpty().take(600)
                        val files = o.arr("files").mapNotNull { f ->
                            val fo = f.obj() ?: return@mapNotNull null
                            "${fo.str("status")} ${fo.str("filename")} (+${fo.str("additions")}/-${fo.str("deletions")})"
                        }
                        "commit=${o.str("sha").take(8)}\n$msg\n文件(${files.size}): ${files.joinToString("; ").take(3500)}"
                    }
                    "compare" -> {
                        val base = a.str("base").ifBlank { return@tool "需要 base 和 head" }
                        val head = a.str("head").ifBlank { return@tool "需要 base 和 head" }
                        val resp = c.call("GET", c.path("repos", repo, "compare", "$base...$head"))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val wanted = a.str("path")
                        val stat = "${base}...${head} ahead=${o.str("ahead_by")} behind=${o.str("behind_by")} commits=${o.arr("commits").size} files=${o.arr("files").size}"
                        if (wanted.isNotBlank()) {
                            val f = o.arr("files").firstOrNull { it.obj()?.str("filename") == wanted }?.obj()
                            return@tool "$stat\n--- $wanted\n" + (f?.str("patch")?.ifBlank { "(无 patch)" } ?: "未找到该文件")
                        }
                        val files = o.arr("files").mapNotNull { it.obj()?.str("filename") }
                        val full = buildString {
                            appendLine(stat)
                            o.arr("files").forEach { f ->
                                val fo = f.obj() ?: return@forEach
                                appendLine("--- ${fo.str("filename")} status=${fo.str("status")}")
                                appendLine(fo.str("patch").ifBlank { "(二进制或过大)" })
                            }
                        }
                        val cache = c.writeCache("compare.txt", full)
                        "$stat\n文件: ${files.take(60).joinToString(", ")}\nnext: 完整 diff 已存 ${File(cache).name}，用 gh_cache(path=\"${File(cache).name}\") 读取"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_file", FILE_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("read", "write", "delete", "copy"), "")
                    putString("path", "仓库内文件或目录路径")
                    putString("branch", "分支；写操作必填，读缺省默认分支")
                    putString("offset", "read 起始行（0 起）")
                    putString("limit", "read 最大行数，默认 200")
                    putString("max_chars", "read 最大字符数，默认 6000")
                    putString("content", "write 文本内容")
                    putString("content_base64", "write 的 base64 内容（二进制用）")
                    putString("content_from_workspace", "write 读取的本机文件路径（支持二进制，≤20MB）")
                    putString("message", "提交说明")
                    putString("sha", "write 文件 sha（缺省自动查）")
                    putString("src_repo", "copy 源仓库")
                    putString("src_ref", "copy 源分支")
                    putString("src_path", "copy 源路径")
                    putString("dst_repo", "copy 目标仓库")
                    putString("dst_ref", "copy 目标分支")
                    putString("dst_path", "copy 目标路径")
                    putString("confirm", "delete 时传 repo@path")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                when (a.str("action")) {
                    "read" -> {
                        val path = a.str("path").trim('/')
                        val q = mutableMapOf<String, String>()
                        a.str("branch").takeIf { it.isNotBlank() }?.let { q["ref"] = it }
                        val segs = if (path.isBlank()) arrayOf("repos", repo, "contents") else arrayOf("repos", repo, "contents") + path.split('/')
                        val apiPath = c.path(*segs)
                        val meta = c.call("GET", apiPath, q)
                        if (!meta.ok) return@tool meta.body
                        if (meta.json is kotlinx.serialization.json.JsonArray || meta.json.arr().isNotEmpty()) {
                            val entries = meta.json.arr().mapNotNull { it.obj() }.map { o ->
                                val kind = if (o.str("type") == "dir") "d" else "f"
                                "$kind ${o.str("name")} ${o.str("size")}"
                            }
                            return@tool "目录 $repo/$path (${entries.size} 项):\n" + entries.joinToString("\n").take(5500)
                        }
                        val o = meta.json.obj() ?: return@tool "响应解析失败"
                        if (o.str("type") == "dir") {
                            val entries = c.call("GET", apiPath, q).json.arr().mapNotNull { it.obj() }
                                .map { "${if (it.str("type") == "dir") "d" else "f"} ${it.str("name")} ${it.str("size")}" }
                            return@tool "目录 $repo/$path (${entries.size} 项):\n" + entries.joinToString("\n")
                        }
                        if (o.str("type") != "file") return@tool "不是普通文件 type=${o.str("type")}"
                        val sha = o.str("sha")
                        val inlineB64 = o.str("content").replace("\n", "")
                        val bytes: ByteArray = if (inlineB64.isNotBlank()) {
                            runCatching { Base64.getMimeDecoder().decode(inlineB64) }.getOrNull() ?: ByteArray(0)
                        } else {
                            val (_, raw, err) = c.fetchBytes(apiPath, q, accept = "application/vnd.github.raw", maxBytes = 100L * 1024 * 1024)
                            raw ?: return@tool "读取文件内容失败: $err"
                        }
                        if (bytes.isEmpty()) return@tool "空文件 size=0 sha=$sha"
                        if (bytes.contains(0.toByte())) {
                            val dir = File(c.workDir(), ".rikka/gh-cache").apply { mkdirs() }
                            val out = File(dir, "bin-${sha.take(8)}-${File(path).name}")
                            out.writeBytes(bytes)
                            return@tool "二进制文件 size=${bytes.size} sha=$sha，已保存 ${out.absolutePath}"
                        }
                        val text = String(bytes, Charsets.UTF_8)
                        val offset = (a.str("offset").toIntOrNull() ?: 0).coerceAtLeast(0)
                        renderLines(text, offset, a.str("limit").toIntOrNull(), a.str("max_chars").toIntOrNull(), "repo=$repo path=$path sha=$sha")
                    }
                    "write" -> {
                        val path = a.str("path").ifBlank { return@tool "需要 path" }
                        val branch = a.str("branch").ifBlank { return@tool "写操作必须指定 branch" }
                        val message = a.str("message").ifBlank { return@tool "需要 message" }
                        val bytes: ByteArray = when {
                            a.str("content_base64").isNotBlank() -> runCatching {
                                Base64.getMimeDecoder().decode(a.str("content_base64").replace("\n", ""))
                            }.getOrElse { return@tool "content_base64 解码失败" }
                            a.str("content").isNotBlank() || a.jsonObject?.containsKey("content") == true -> a.str("content").toByteArray(Charsets.UTF_8)
                            a.str("content_from_workspace").isNotBlank() -> {
                                val f = resolveWorkspaceFile(c, a.str("content_from_workspace"))
                                    ?: return@tool "本地文件不存在或不在允许目录内: ${a.str("content_from_workspace")}"
                                if (f.length() > 20L * 1024 * 1024) return@tool "文件超过 20MB，请改用 gh_releases(upload) 发 Release 资产"
                                f.readBytes()
                            }
                            else -> return@tool "需要 content / content_base64 / content_from_workspace 之一"
                        }
                        if (bytes.size > 25L * 1024 * 1024) return@tool "内容超过 25MB，请用 Release 资产"
                        val explicitSha = a.str("sha")
                        val sha = if (explicitSha.isNotBlank()) explicitSha else {
                            val existing = c.call("GET", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), mapOf("ref" to branch))
                            when {
                                existing.ok -> existing.json.obj()?.str("sha")
                                existing.status == 404 -> null
                                else -> return@tool existing.body
                            }
                        }
                        val resp = c.call("PUT", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), body = buildJsonObject {
                            put("message", message)
                            put("content", Base64.getEncoder().encodeToString(bytes))
                            put("branch", branch)
                            sha?.let { put("sha", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        val commit = resp.json.obj()?.obj("commit")?.str("sha").orEmpty()
                        "已写入 $repo@$branch:$path (${bytes.size}B) commit=${commit.take(8)}"
                    }
                    "delete" -> {
                        val path = a.str("path").ifBlank { return@tool "需要 path" }
                        val branch = a.str("branch").ifBlank { return@tool "写操作必须指定 branch" }
                        if (a.str("confirm") != "$repo@$path") return@tool "需传 confirm=\"$repo@$path\"，未执行"
                        val existing = c.call("GET", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), mapOf("ref" to branch))
                        if (!existing.ok) return@tool existing.body
                        val sha = existing.json.obj()?.str("sha") ?: return@tool "无法获取文件 sha"
                        val resp = c.call("DELETE", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), body = buildJsonObject {
                            put("message", a.str("message").ifBlank { "delete $path" })
                            put("sha", sha)
                            put("branch", branch)
                        })
                        if (!resp.ok) return@tool resp.body
                        "已删除 $repo@$branch:$path commit=${resp.json.obj()?.obj("commit")?.str("sha").orEmpty().take(8)}"
                    }
                    "copy" -> {
                        val srcRepo = a.str("src_repo")
                        val srcRef = a.str("src_ref")
                        val srcPath = a.str("src_path")
                        if (srcRepo.isBlank()) return@tool "copy 需要 src_repo（源仓库 owner/name）"
                        if (srcPath.isBlank()) return@tool "copy 需要 src_path（源文件路径）"
                        val dstRepo = a.str("dst_repo")
                        val dstRef = a.str("dst_ref")
                        if (dstRepo.isBlank()) return@tool "copy 需要 dst_repo（目标仓库 owner/name）"
                        if (dstRef.isBlank()) return@tool "copy 需要 dst_ref（目标分支）"
                        val srcRepoN = c.parseRepo(srcRepo)
                        val dstRepoN = c.parseRepo(dstRepo)
                        val dstPath = a.str("dst_path").ifBlank { srcPath }
                        val q = mutableMapOf<String, String>()
                        if (srcRef.isNotBlank()) q["ref"] = srcRef
                        val (_, bytes, err) = c.fetchBytes(c.path("repos", srcRepoN, "contents", *srcPath.split('/').toTypedArray()), q, accept = "application/vnd.github.raw")
                        if (bytes == null) return@tool "读取源文件失败: $err"
                        if (bytes.size > 20L * 1024 * 1024) return@tool "源文件超过 20MB"
                        val dstSha = c.call("GET", c.path("repos", dstRepoN, "contents", *dstPath.split('/').toTypedArray()), mapOf("ref" to dstRef))
                        val sha = if (dstSha.ok) dstSha.json.obj()?.str("sha") else null
                        val resp = c.call("PUT", c.path("repos", dstRepoN, "contents", *dstPath.split('/').toTypedArray()), body = buildJsonObject {
                            put("message", a.str("message").ifBlank { "copy $srcPath from $srcRepoN" })
                            put("content", Base64.getEncoder().encodeToString(bytes))
                            put("branch", dstRef)
                            sha?.let { put("sha", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "已复制 $srcRepoN:$srcPath → $dstRepoN@$dstRef:$dstPath commit=${resp.json.obj()?.obj("commit")?.str("sha").orEmpty().take(8)}"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_tree", TREE_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putString("ref", "分支/tag/sha；缺省默认分支")
                    putString("path", "路径前缀过滤，如 app/src")
                    putString("type", "blob|tree；缺省全部")
                },
                listOf("repo"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val ref = a.str("ref").ifBlank {
                    val info = c.call("GET", c.path("repos", repo))
                    if (!info.ok) return@tool info.body
                    info.json.obj()?.str("default_branch") ?: "main"
                }
                val resp = c.call("GET", c.path("repos", repo, "git", "trees", ref), mapOf("recursive" to "1"))
                if (!resp.ok) return@tool resp.body
                val prefix = a.str("path").trim('/')
                val typeFilter = a.str("type")
                val entries = resp.json.arr("tree").mapNotNull { it.obj() }.filter { o ->
                    val p = o.str("path")
                    (prefix.isBlank() || p == prefix || p.startsWith("$prefix/")) &&
                        (typeFilter.isBlank() || o.str("type") == typeFilter)
                }
                val lines = entries.map { o ->
                    if (o.str("type") == "tree") "d ${o.str("path")}/" else "f ${o.str("path")} ${o.str("size")}"
                }
                val truncated = resp.json.obj()?.str("truncated") == "true"
                "tree $repo@$ref 共 ${entries.size} 项${if (truncated) "（GitHub 截断，建议加 path 前缀）" else ""}:\n" +
                    lines.joinToString("\n")
            },
            tool(
                "gh_issues", ISSUES_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("list", "get", "create", "update", "comment", "close"), "")
                    putString("number", "Issue 编号")
                    putString("state", "默认 open；update 传 open 可重开")
                    putString("title", "标题")
                    putString("body", "正文")
                    putString("labels", "逗号分隔标签")
                    putString("assignees", "逗号分隔负责人")
                    putString("comment", "评论内容")
                    putString("page", "页码")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val action = a.str("action")
                fun issueBody(extra: (JsonObjectBuilder.() -> Unit)? = null) = buildJsonObject {
                    a.str("title").takeIf { it.isNotBlank() }?.let { put("title", it) }
                    a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                    a.str("labels").takeIf { it.isNotBlank() }?.let {
                        putJsonArray("labels") { it.split(',').map(String::trim).filter(String::isNotEmpty).forEach { l -> add(l) } }
                    }
                    a.str("assignees").takeIf { it.isNotBlank() }?.let {
                        putJsonArray("assignees") { it.split(',').map(String::trim).filter(String::isNotEmpty).forEach { u -> add(u) } }
                    }
                    extra?.invoke(this)
                }
                when (action) {
                    "list" -> {
                        val q = mapOf("state" to a.str("state").ifBlank { "open" }, "per_page" to "20", "page" to a.str("page").ifBlank { "1" })
                        val resp = c.call("GET", c.path("repos", repo, "issues"), q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().filter { it.obj()?.obj("pull_request") == null }.mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "#${o.str("number")} [${o.str("state")}] ${o.str("title").take(80)}"
                        }
                        "Issues(${items.size}):\n${items.joinToString("\n")}\nnext: " + (c.nextPage(resp.headers)?.let { "page=$it" } ?: "无更多页")
                    }
                    "get" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val resp = c.call("GET", c.path("repos", repo, "issues", number))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val comments = c.call("GET", c.path("repos", repo, "issues", number, "comments"), mapOf("per_page" to "5"))
                        val last = if (comments.ok) comments.json.arr().mapNotNull { it.obj() }.joinToString("\n") { cm ->
                            "[${cm.obj("user")?.str("login").orEmpty()}] ${cm.str("body").take(200)}"
                        } else ""
                        buildString {
                            append("#${o.str("number")} [${o.str("state")}] ${o.str("title")}\n")
                            append((o.str("body").take(2500)).ifBlank { "(无正文)" })
                            if (last.isNotBlank()) append("\n评论:\n$last")
                        }
                    }
                    "create" -> {
                        val title = a.str("title").ifBlank { return@tool "需要 title" }
                        val resp = c.call("POST", c.path("repos", repo, "issues"), body = issueBody())
                        if (!resp.ok) return@tool resp.body
                        "已创建 Issue #${resp.json.obj()?.str("number")}"
                    }
                    "update" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val resp = c.call("PATCH", c.path("repos", repo, "issues", number), body = issueBody {
                            a.str("state").takeIf { it.isNotBlank() }?.let { put("state", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "Issue #$number 已更新 state=${resp.json.obj()?.str("state")}"
                    }
                    "comment" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val body = a.str("comment").ifBlank { a.str("body") }
                        if (body.isBlank()) return@tool "需要 comment"
                        val resp = c.call("POST", c.path("repos", repo, "issues", number, "comments"), body = buildJsonObject { put("body", body) })
                        if (!resp.ok) return@tool resp.body
                        "Issue #$number 已评论"
                    }
                    "close" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val resp = c.call("PATCH", c.path("repos", repo, "issues", number), body = buildJsonObject { put("state", "closed") })
                        if (!resp.ok) return@tool resp.body
                        "Issue #$number 已关闭"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_pulls", PULLS_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("list", "get", "create", "update", "merge", "close", "review", "comment", "files"), "")
                    putString("number", "PR 编号")
                    putString("state", "默认 open")
                    putString("title", "标题")
                    putString("body", "正文或评论/评审内容")
                    putString("head", "源分支")
                    putString("base", "目标分支")
                    putString("head_sha", "merge 时的 head sha")
                    putString("merge_method", "merge|squash|rebase")
                    putString("event", "APPROVE|REQUEST_CHANGES|COMMENT")
                    putString("confirm", "merge/close 传 repo@number")
                    putString("page", "页码")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                when (a.str("action")) {
                    "list" -> {
                        val q = mapOf("state" to a.str("state").ifBlank { "open" }, "per_page" to "20", "page" to a.str("page").ifBlank { "1" })
                        val resp = c.call("GET", c.path("repos", repo, "pulls"), q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "#${o.str("number")} [${o.str("state")}] ${o.str("title").take(70)} (${o.obj("head")?.str("ref")}→${o.obj("base")?.str("ref")})"
                        }
                        "PRs(${items.size}):\n${items.joinToString("\n")}\nnext: " + (c.nextPage(resp.headers)?.let { "page=$it" } ?: "无更多页")
                    }
                    "get" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val resp = c.call("GET", c.path("repos", repo, "pulls", number))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        "PR #${o.str("number")} [${o.str("state")}] ${o.str("title")}\nhead=${o.obj("head")?.str("sha")} mergeable=${o.str("mergeable_state")}\n" +
                            (o.str("body").take(2500)).ifBlank { "(无描述)" }
                    }
                    "files" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val resp = c.call("GET", c.path("repos", repo, "pulls", number, "files"), mapOf("per_page" to "100"))
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().mapNotNull { it.obj() }
                            .map { "${it.str("status")} ${it.str("filename")} (+${it.str("additions")}/-${it.str("deletions")})" }
                        "PR #$number 文件(${items.size}):\n${items.joinToString("\n")}"
                    }
                    "create" -> {
                        val title = a.str("title").ifBlank { return@tool "需要 title" }
                        val head = a.str("head").ifBlank { return@tool "需要 head" }
                        val base = a.str("base").ifBlank { return@tool "需要 base" }
                        val resp = c.call("POST", c.path("repos", repo, "pulls"), body = buildJsonObject {
                            put("title", title); put("head", head); put("base", base)
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "已创建 PR #${resp.json.obj()?.str("number")}"
                    }
                    "update" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val resp = c.call("PATCH", c.path("repos", repo, "pulls", number), body = buildJsonObject {
                            a.str("title").takeIf { it.isNotBlank() }?.let { put("title", it) }
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                            a.str("state").takeIf { it.isNotBlank() }?.let { put("state", it) }
                            a.str("base").takeIf { it.isNotBlank() }?.let { put("base", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "PR #$number 已更新 state=${resp.json.obj()?.str("state")}"
                    }
                    "review" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val event = a.str("event").uppercase().ifBlank { "COMMENT" }
                        val resp = c.call("POST", c.path("repos", repo, "pulls", number, "reviews"), body = buildJsonObject {
                            put("event", event)
                            put("body", a.str("body"))
                        })
                        if (!resp.ok) return@tool resp.body
                        "PR #$number 评审已提交 ($event)"
                    }
                    "comment" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val body = a.str("body").ifBlank { return@tool "需要 body" }
                        val resp = c.call("POST", c.path("repos", repo, "issues", number, "comments"), body = buildJsonObject { put("body", body) })
                        if (!resp.ok) return@tool resp.body
                        "PR #$number 已评论"
                    }
                    "merge" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        val headSha = a.str("head_sha").ifBlank { return@tool "需传 head_sha（gh_pulls(get) 可查）" }
                        if (a.str("confirm") != "$repo@$number") return@tool "需传 confirm=\"$repo@$number\"，未执行"
                        val resp = c.call("PUT", c.path("repos", repo, "pulls", number, "merge"), body = buildJsonObject {
                            put("sha", headSha)
                            put("merge_method", a.str("merge_method").ifBlank { "merge" })
                        })
                        if (!resp.ok) return@tool resp.body
                        "PR #$number 已合并"
                    }
                    "close" -> {
                        val number = a.str("number").ifBlank { return@tool "需要 number" }
                        if (a.str("confirm") != "$repo@$number") return@tool "需传 confirm=\"$repo@$number\"，未执行"
                        val resp = c.call("PATCH", c.path("repos", repo, "pulls", number), body = buildJsonObject { put("state", "closed") })
                        if (!resp.ok) return@tool resp.body
                        "PR #$number 已关闭"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_actions", ACTIONS_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("workflows", "list", "get", "errors", "logs", "dispatch", "cancel", "rerun", "rerun_failed", "download_artifact"), "")
                    putString("run_id", "workflow run id")
                    putString("job_id", "job id（logs 时指定单个 job）")
                    putString("branch", "分支过滤")
                    putString("workflow", "workflow 文件名或 id（list 过滤 / dispatch 目标）")
                    putString("ref", "dispatch 分支/tag")
                    putString("wait_seconds", "get 内建等待秒数 ≤120")
                    putString("artifact_id", "产物 id")
                    putString("dest_dir", "下载保存目录（工作区相对路径或 RikkaHub 绝对路径）")
                    putString("extract", "download_artifact 是否解压到 dest_dir，默认 true")
                    putString("confirm", "dispatch/cancel 传 repo@workflow 或 repo@run_id")
                    putString("page", "页码")
                    put("inputs", buildJsonObject {
                        put("type", "object")
                        put("description", "dispatch 附加输入键值")
                        put("properties", buildJsonObject { })
                    })
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                when (a.str("action")) {
                    "workflows" -> {
                        val resp = c.call("GET", c.path("repos", repo, "actions", "workflows"), mapOf("per_page" to "100"))
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr("workflows").mapNotNull { it.obj() }
                            .map { "id=${it.str("id")} ${it.str("path")} [${it.str("state")}]" }
                        "workflows(${items.size}):\n${items.joinToString("\n")}"
                    }
                    "list" -> {
                        val wf = a.str("workflow")
                        val apiPath = if (wf.isNotBlank()) c.path("repos", repo, "actions", "workflows", wf, "runs") else c.path("repos", repo, "actions", "runs")
                        val q = mutableMapOf("per_page" to "15", "page" to a.str("page").ifBlank { "1" })
                        a.str("branch").takeIf { it.isNotBlank() }?.let { q["branch"] = it }
                        val resp = c.call("GET", apiPath, q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr("workflow_runs").mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "id=${o.str("id")} #${o.str("run_number")} [${o.str("status")}/${o.str("conclusion").ifBlank { "-" }}] ${o.str("head_branch")} ${o.str("head_sha").take(7)}"
                        }
                        "Runs(${items.size}):\n${items.joinToString("\n")}\nnext: " + (c.nextPage(resp.headers)?.let { "page=$it" } ?: "无更多页")
                    }
                    "get" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "需要 run_id" }
                        val wait = (a.str("wait_seconds").toIntOrNull() ?: 0).coerceIn(0, 120)
                        if (wait > 0) {
                            val used = waitBudget.merge("$repo/$runId", 1, Int::plus) ?: 1
                            if (used > 3) return@tool "本轮已等待 3 次，构建仍在进行，请稍后再查"
                        }
                        var o = c.call("GET", c.path("repos", repo, "actions", "runs", runId)).json.obj() ?: return@tool "run 查询失败"
                        var waited = 0
                        while (o.str("status") != "completed" && waited < wait) {
                            delay(5000); waited += 5
                            o = c.call("GET", c.path("repos", repo, "actions", "runs", runId)).json.obj() ?: return@tool "run 查询失败"
                        }
                        val jobs = c.call("GET", c.path("repos", repo, "actions", "runs", runId, "jobs"), mapOf("per_page" to "50"))
                        val jobLines = if (jobs.ok) jobs.json.arr("jobs").mapNotNull { j ->
                            val jo = j.obj() ?: return@mapNotNull null
                            val failStep = jo.arr("steps").mapNotNull { s -> s.obj() }.firstOrNull { it.str("conclusion") == "failure" }
                            "job=${jo.str("id")} [${jo.str("status")}/${jo.str("conclusion").ifBlank { "-" }}] ${jo.str("name")}" +
                                (failStep?.let { " 失败:${it.str("name")}" } ?: "")
                        } else emptyList()
                        val artifacts = c.call("GET", c.path("repos", repo, "actions", "runs", runId, "artifacts"), mapOf("per_page" to "30"))
                        val artLines = if (artifacts.ok) artifacts.json.arr("artifacts").mapNotNull { ar ->
                            ar.obj()?.let { "artifact id=${it.str("id")} ${it.str("name")} ${it.str("size_in_bytes")}B" }
                        } else emptyList()
                        buildString {
                            append("run=$runId [${o.str("status")}/${o.str("conclusion").ifBlank { "-" }}] ${o.str("head_branch")} ${o.str("head_sha").take(8)}")
                            if (waited > 0) append(" (已等 ${waited}s)")
                            append("\n")
                            if (jobLines.isNotEmpty()) append(jobLines.joinToString("\n").take(2500))
                            if (artLines.isNotEmpty()) append("\n产物:\n" + artLines.joinToString("\n"))
                            val concl = o.str("conclusion")
                            append("\nnext: " + when {
                                concl == "failure" -> "gh_actions(errors, run_id=$runId) 看错误"
                                concl == "success" && artLines.isNotEmpty() -> "gh_actions(download_artifact, run_id=$runId, artifact_id=..., dest_dir=...) 下载"
                                o.str("status") != "completed" -> "仍在运行，可 wait_seconds=60 继续等"
                                else -> "结论=$concl"
                            })
                        }
                    }
                    "errors", "logs" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "需要 run_id" }
                        val jobs = c.call("GET", c.path("repos", repo, "actions", "runs", runId, "jobs"), mapOf("per_page" to "50"))
                        if (!jobs.ok) return@tool jobs.body
                        val filterJobId = a.str("job_id")
                        val targets = jobs.json.arr("jobs").mapNotNull { it.obj() }.filter { jo ->
                            if (filterJobId.isNotBlank()) jo.str("id") == filterJobId
                            else if (a.str("action") == "errors") jo.str("conclusion") == "failure"
                            else true
                        }
                        if (targets.isEmpty()) return@tool if (a.str("action") == "errors") "没有失败的 job" else "没有匹配的 job"
                        val saved = mutableListOf<String>()
                        val previews = mutableListOf<String>()
                        targets.take(if (a.str("action") == "errors") 3 else 10).forEach { jo ->
                            val jobId = jo.str("id")
                            val (_, bytes, err) = c.fetchBytes(c.path("repos", repo, "actions", "jobs", jobId, "logs"), accept = "application/vnd.github+json", maxBytes = 50L * 1024 * 1024)
                            if (bytes == null) {
                                saved.add("job=$jobId 日志获取失败: $err")
                            } else {
                                val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").replace("\u0000", "")
                                    .replace(Regex("\u001B\\[[0-9;]*[A-Za-z]"), "")
                                val clean = text.lines().joinToString("\n") { line ->
                                    line.replace(Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d+Z\\s?"), "")
                                }
                                val fileName = "job-$jobId.log"
                                val savedPath = c.writeCache(fileName, clean)
                                saved.add("job=$jobId ${jo.str("name")} 共 ${clean.lines().size} 行 -> $savedPath")
                                if (a.str("action") == "errors") {
                                    previews.add("job=$jobId ${jo.str("name")}\n" + c.extractErrors(clean, 30).joinToString("\n").take(2200))
                                }
                            }
                        }
                        if (a.str("action") == "errors") {
                            (listOf(previews.joinToString("\n---\n")) + saved).joinToString("\n") + "\nnext: 用 gh_cache(path=上面的路径, offset=0) 或 grep=关键词 读取完整日志"
                        } else {
                            saved.joinToString("\n") + "\nnext: 用 gh_cache(path=上面的路径, offset=0) 分段读取"
                        }
                    }
                    "dispatch" -> {
                        val workflow = a.str("workflow").ifBlank { return@tool "需要 workflow（如 build.yml）" }
                        val ref = a.str("ref").ifBlank { return@tool "需要 ref" }
                        if (a.str("confirm") != "$repo@$workflow") return@tool "需传 confirm=\"$repo@$workflow\"，未执行"
                        val inputs = a.jsonObject?.get("inputs")?.obj()
                        val body = buildJsonObject {
                            put("ref", ref)
                            if (inputs != null && !inputs.isEmpty()) put("inputs", inputs)
                        }
                        val resp = c.call("POST", c.path("repos", repo, "actions", "workflows", workflow, "dispatches"), body = body)
                        if (!resp.ok) return@tool resp.body
                        "已触发 $workflow@$ref；5-15 秒后用 gh_actions(list, branch=$ref) 查最新 run_id"
                    }
                    "cancel" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "需要 run_id" }
                        if (a.str("confirm") != "$repo@$runId") return@tool "需传 confirm=\"$repo@$runId\"，未执行"
                        val resp = c.call("POST", c.path("repos", repo, "actions", "runs", runId, "cancel"))
                        if (!resp.ok) return@tool resp.body
                        "已请求取消 run=$runId"
                    }
                    "rerun", "rerun_failed" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "需要 run_id" }
                        val suffix = if (a.str("action") == "rerun_failed") "rerun-failed-jobs" else "rerun"
                        val resp = c.call("POST", c.path("repos", repo, "actions", "runs", runId, suffix))
                        if (!resp.ok) return@tool resp.body
                        "已请求重跑 run=$runId ($suffix)"
                    }
                    "download_artifact" -> {
                        val artifactId = a.str("artifact_id").ifBlank { return@tool "需要 artifact_id" }
                        val destDirStr = a.str("dest_dir")
                        val targetDir = if (destDirStr.isBlank()) File(c.workDir(), ".rikka/gh-cache/artifact-$artifactId")
                                        else runCatching { c.resolveSafeDir(destDirStr) }.getOrElse { return@tool it.message.orEmpty() }
                        val zipFile = File(targetDir.parentFile ?: c.resolveSafeDir(c.workDir()), "artifact-$artifactId.zip")
                        val url = c.path("repos", repo, "actions", "artifacts", artifactId, "zip")
                        val dl = c.download(url, zipFile.name, destDir = zipFile.parentFile.absolutePath)
                        if (!dl.startsWith("已下载")) return@tool dl
                        val actualZip = File(dl.substringAfter("path=").substringBefore(" size="))
                        val doExtract = a.str("extract").ifBlank { "true" } != "false"
                        if (!doExtract) return@tool "$dl\n已保存 zip（extract=false 未解压）"
                        val files = runCatching { c.unzipFile(actualZip, targetDir) }.getOrElse { return@tool "解压失败: ${it.message}" }
                        actualZip.delete()
                        val listing = files.map { f -> "${f.relativeTo(targetDir).path} (${f.length()}B)" }
                        "已下载并解压到 ${targetDir.absolutePath}（${files.size} 个文件）:\n${listing.joinToString("\n").take(4000)}"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_releases", RELEASES_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putEnum("action", listOf("list", "get", "create", "update", "delete", "upload", "download", "delete_asset"), "")
                    putString("tag", "tag 名；download/get 缺省 latest")
                    putString("release_id", "release id")
                    putString("name", "发布名")
                    putString("body", "说明")
                    putString("draft", "true/false")
                    putString("prerelease", "true/false")
                    putString("target_commitish", "目标分支/sha")
                    putString("file_path", "upload 的本地文件路径")
                    putString("asset_name", "资产文件名或过滤子串")
                    putString("dest_dir", "download 保存目录（直接保留原文件名）")
                    putString("asset_id", "delete_asset 的资产 id")
                    putString("replace", "upload 同名资产先删再传，默认 true")
                    putString("confirm", "delete 传 repo@release_id；delete_asset 传 repo@asset_id")
                    putString("page", "页码")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                fun assetsOf(o: JsonObject?) = o?.arr("assets")?.mapNotNull { aso ->
                    aso.obj()?.let { "id=${it.str("id")} ${it.str("name")} (${it.str("size")}B)" }
                }.orEmpty()
                when (a.str("action")) {
                    "list" -> {
                        val resp = c.call("GET", c.path("repos", repo, "releases"), mapOf("per_page" to "20", "page" to a.str("page").ifBlank { "1" }))
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().mapNotNull { it.obj() }
                            .map { "id=${it.str("id")} tag=${it.str("tag_name")} ${if (it.str("draft") == "true") "draft " else ""}${if (it.str("prerelease") == "true") "pre" else "rel"} assets=${it.arr("assets").size}" }
                        "Releases(${items.size}):\n${items.joinToString("\n")}\nnext: " + (c.nextPage(resp.headers)?.let { "page=$it" } ?: "无更多页")
                    }
                    "get" -> {
                        val tag = a.str("tag")
                        val resp = if (tag.isBlank() || tag.equals("latest", ignoreCase = true))
                            c.call("GET", c.path("repos", repo, "releases", "latest"))
                        else
                            c.call("GET", c.path("repos", repo, "releases", "tags", tag))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        buildString {
                            append("id=${o.str("id")} tag=${o.str("tag_name")} name=${o.str("name")}\n")
                            append((o.str("body").take(2000)).ifBlank { "(无说明)" })
                            val assets = assetsOf(o)
                            if (assets.isNotEmpty()) append("\n资产:\n" + assets.joinToString("\n"))
                        }
                    }
                    "create" -> {
                        val tag = a.str("tag").ifBlank { return@tool "需要 tag" }
                        val resp = c.call("POST", c.path("repos", repo, "releases"), body = buildJsonObject {
                            put("tag_name", tag)
                            a.str("name").takeIf { it.isNotBlank() }?.let { put("name", it) }
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                            a.str("target_commitish").takeIf { it.isNotBlank() }?.let { put("target_commitish", it) }
                            a.str("draft").takeIf { it.isNotBlank() }?.let { put("draft", it.toBoolean()) }
                            a.str("prerelease").takeIf { it.isNotBlank() }?.let { put("prerelease", it.toBoolean()) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "已创建 tag=$tag id=${resp.json.obj()?.str("id")}；用 gh_releases(upload, tag=$tag, file_path=...) 上传"
                    }
                    "update" -> {
                        val releaseId = a.str("release_id").ifBlank { return@tool "需要 release_id" }
                        val resp = c.call("PATCH", c.path("repos", repo, "releases", releaseId), body = buildJsonObject {
                            a.str("name").takeIf { it.isNotBlank() }?.let { put("name", it) }
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                            a.str("draft").takeIf { it.isNotBlank() }?.let { put("draft", it.toBoolean()) }
                            a.str("prerelease").takeIf { it.isNotBlank() }?.let { put("prerelease", it.toBoolean()) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "release $releaseId 已更新"
                    }
                    "delete" -> {
                        val releaseId = a.str("release_id").ifBlank { return@tool "需要 release_id" }
                        if (a.str("confirm") != "$repo@$releaseId") return@tool "需传 confirm=\"$repo@$releaseId\"，未执行"
                        val resp = c.call("DELETE", c.path("repos", repo, "releases", releaseId))
                        if (!resp.ok) return@tool resp.body
                        "已删除 release $releaseId（tag 保留，删 tag 用 gh_branch(delete, ref=tags/<tag>)）"
                    }
                    "upload" -> {
                        val tag = a.str("tag").ifBlank { return@tool "需要 tag" }
                        val filePath = a.str("file_path").ifBlank { return@tool "需要 file_path" }
                        val file = resolveWorkspaceFile(c, filePath) ?: return@tool "本地文件不存在或不在允许目录内: $filePath"
                        val assetName = a.str("asset_name").ifBlank { a.str("name").ifBlank { file.name } }
                        val rel = c.call("GET", c.path("repos", repo, "releases", "tags", tag))
                        if (!rel.ok) return@tool rel.body
                        val uploadUrl = rel.json.obj()?.str("upload_url")?.substringBefore('{') ?: return@tool "无 upload_url"
                        val contentType = when (File(assetName).extension.lowercase()) {
                            "apk" -> "application/vnd.android.package-archive"
                            "zip" -> "application/zip"
                            "txt", "md" -> "text/plain"
                            else -> "application/octet-stream"
                        }
                        val replace = a.str("replace").ifBlank { "true" } != "false"
                        if (replace) {
                            val existing = rel.json.arr("assets").mapNotNull { it.obj() }.firstOrNull { it.str("name") == assetName }
                            val oldId = existing?.str("id").orEmpty()
                            if (oldId.isNotBlank()) {
                                val del = c.call("DELETE", c.path("repos", repo, "releases", "assets", oldId))
                                if (!del.ok) return@tool "删除同名旧资产失败: ${del.body}"
                            }
                        }
                        c.uploadAsset(uploadUrl, file.absolutePath, assetName, contentType)
                    }
                    "download" -> {
                        val tag = a.str("tag")
                        val rel = if (tag.isBlank() || tag == "latest") c.call("GET", c.path("repos", repo, "releases", "latest"))
                                  else c.call("GET", c.path("repos", repo, "releases", "tags", tag))
                        if (!rel.ok) return@tool rel.body
                        val allAssets = rel.json.arr("assets").mapNotNull { it.obj() }
                        val filter = a.str("asset_name")
                        val selected = if (filter.isBlank()) allAssets.filter { it.str("name").contains("arm64-v8a", ignoreCase = true) }.ifEmpty { allAssets }
                                       else allAssets.filter { it.str("name").contains(filter, ignoreCase = true) }
                        if (selected.isEmpty()) return@tool "未找到匹配资产 \"$filter\"；可用:\n" + assetsOf(rel.json.obj()).joinToString("\n")
                        val dest = a.str("dest_dir").ifBlank { null }
                        selected.take(10).map { asset ->
                            val url = c.path("repos", repo, "releases", "assets", asset.str("id"))
                            c.download(url, asset.str("name"), destDir = dest)
                        }.joinToString("\n")
                    }
                    "delete_asset" -> {
                        val assetId = a.str("asset_id").ifBlank { return@tool "需要 asset_id" }
                        if (a.str("confirm") != "$repo@$assetId") return@tool "需传 confirm=\"$repo@$assetId\"，未执行"
                        val resp = c.call("DELETE", c.path("repos", repo, "releases", "assets", assetId))
                        if (!resp.ok) return@tool resp.body
                        "已删除资产 $assetId"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_search", SEARCH_DESC,
                buildJsonObject {
                    putString("type", "code|repos|issues")
                    putString("q", "关键词")
                    putString("repo", "code 搜索限定仓库")
                    putString("page", "页码")
                },
                listOf("type", "q"), client,
            ) { a, c ->
                val type = a.str("type")
                val q0 = a.str("q").ifBlank { return@tool "需要 q" }
                val repo = a.str("repo")
                val q = if (type == "code" && repo.isNotBlank()) "$q0 repo:${c.parseRepo(repo)}" else q0
                val path = when (type) {
                    "code" -> c.path("search", "code")
                    "repos" -> c.path("search", "repositories")
                    "issues" -> c.path("search", "issues")
                    else -> return@tool "type 必须是 code|repos|issues"
                }
                val resp = c.call("GET", path, mapOf("q" to q, "per_page" to "20", "page" to a.str("page").ifBlank { "1" }))
                if (!resp.ok) return@tool resp.body
                val o = resp.json.obj() ?: return@tool "响应解析失败"
                val items = o.arr("items").mapNotNull { e ->
                    val i = e.obj() ?: return@mapNotNull null
                    when (type) {
                        "code" -> "${i.obj("repository")?.str("full_name")}:${i.str("path")}"
                        "repos" -> "${i.str("full_name")} ★${i.str("stargazers_count")} ${i.str("description").take(60)}"
                        else -> "#${i.str("number")} [${i.str("state")}] ${i.str("title").take(70)}"
                    }
                }
                "搜索 \"$q\" 共 ${o.str("total_count")} 条:\n${items.joinToString("\n")}"
            },
            tool(
                "gh_push", PUSH_DESC,
                buildJsonObject {
                    putString("repo", "owner/name")
                    putString("branch", "目标分支")
                    putString("base_sha", "当前分支 head sha（防覆盖校验）")
                    putString("message", "提交说明")
                    put("files", buildJsonObject {
                        put("type", "array")
                        put("description", "{path, content|content_base64|content_from_workspace|delete:true} 数组")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("path", buildJsonObject { put("type", "string") })
                                put("content", buildJsonObject { put("type", "string") })
                                put("content_base64", buildJsonObject { put("type", "string") })
                                put("content_from_workspace", buildJsonObject { put("type", "string") })
                                put("delete", buildJsonObject { put("type", "boolean") })
                            })
                            putJsonArray("required") { add("path") }
                        })
                    })
                    putString("root_dir", "批量上传本地目录（与 files 二选一）")
                    putString("target_prefix", "root_dir 内文件映射到仓库的路径前缀")
                    putString("include", "root_dir 批量上传的后缀过滤（逗号分隔，如 .apk,.txt）")
                },
                listOf("repo", "branch", "base_sha", "message"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val branch = a.str("branch").ifBlank { return@tool "branch 必填" }
                val baseSha = a.str("base_sha").ifBlank { return@tool "base_sha 必填" }
                val message = a.str("message").ifBlank { return@tool "message 必填" }
                val head = c.call("GET", c.path("repos", repo, "git", "ref", "heads", branch))
                if (!head.ok) return@tool head.body
                val remoteSha = head.json.obj()?.obj("object")?.str("sha").orEmpty()
                if (!remoteSha.startsWith(baseSha)) {
                    return@tool "base_sha 不匹配：远端 head=$remoteSha，传入=$baseSha，未提交（请重新读取最新分支 head 值后重试）"
                }
                // 用远端完整 sha 取 tree（GitHub git/commits 接口只接受完整 40 位 sha，不接受短 sha）
                val commitInfo = c.call("GET", c.path("repos", repo, "git", "commits", remoteSha))
                val baseTreeSha = commitInfo.json.obj()?.obj("tree")?.str("sha").orEmpty()
                if (baseTreeSha.isBlank()) return@tool "无法获取 base_tree"

                data class Pending(val path: String, val bytes: ByteArray?, val delete: Boolean)
                val pending = mutableListOf<Pending>()
                val rootDirArg = a.str("root_dir")
                if (rootDirArg.isNotBlank()) {
                    val dir = c.resolveSafeDir(rootDirArg)
                    if (!dir.isDirectory) return@tool "root_dir 不是目录: $rootDirArg"
                    val prefix = a.str("target_prefix").trim('/')
                    val exts = a.str("include").split(',').map { it.trim().removePrefix(".") }.filter { it.isNotEmpty() }
                    val all = dir.walkTopDown().filter { it.isFile && !it.path.contains("/.git/") && !it.path.contains("/.tool_outputs/") }.toList()
                        .filter { f -> exts.isEmpty() || exts.any { ext -> f.name.endsWith(".$ext", ignoreCase = true) } }
                    if (all.isEmpty()) return@tool "root_dir 内没有匹配文件（include=${a.str("include")}）"
                    if (all.size > 200) return@tool "批量文件数 ${all.size} 超过 200 上限，请缩小目录或用 include 过滤"
                    for (f in all) {
                        if (f.length() > 50L * 1024 * 1024) return@tool "文件 ${f.name} 超过 50MB 上限"
                        val rel = f.relativeTo(dir).invariantSeparatorsPath
                        val repoPath = if (prefix.isBlank()) rel else "$prefix/$rel"
                        pending.add(Pending(repoPath, f.readBytes(), false))
                    }
                } else {
                    val files = a.jsonObject?.get("files")?.jsonArray ?: return@tool "需传 files 数组或 root_dir"
                    if (files.isEmpty()) return@tool "files 为空"
                    for (f in files) {
                        val fo = f.obj() ?: return@tool "files 每项必须是对象"
                        val path = fo.str("path")
                        if (path.isBlank() || path.contains("..") || path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
                            return@tool "非法仓库路径: $path"
                        }
                        val isDelete = runCatching { fo["delete"]?.jsonPrimitive?.content == "true" }.getOrDefault(false)
                        if (isDelete) {
                            pending.add(Pending(path, null, true))
                            continue
                        }
                        val inline = fo.str("content").let { s ->
                            if (fo.containsKey("content") && fo["content"] !is JsonNull) s else null
                        }
                        val b64 = fo.str("content_base64").let { s ->
                            if (fo.containsKey("content_base64") && fo["content_base64"] !is JsonNull) s else null
                        }
                        val wsPath = fo.str("content_from_workspace").takeIf { it.isNotBlank() }
                        val bytes: ByteArray = when {
                            b64 != null -> runCatching { Base64.getMimeDecoder().decode(b64.replace("\n", "")) }.getOrElse { return@tool "$path content_base64 解码失败" }
                            inline != null -> inline.toByteArray(Charsets.UTF_8)
                            wsPath != null -> {
                                val wf = resolveWorkspaceFile(c, wsPath) ?: return@tool "工作区文件不存在: $wsPath"
                                if (wf.length() > 50L * 1024 * 1024) return@tool "文件 $wsPath 超过 50MB 上限"
                                wf.readBytes()
                            }
                            else -> return@tool "文件 $path 缺少 content / content_base64 / content_from_workspace / delete"
                        }
                        if (bytes.size > 50L * 1024 * 1024) return@tool "文件 $path 超过 50MB 上限"
                        pending.add(Pending(path, bytes, false))
                    }
                }
                val treeItems = ArrayList<JsonElement>()
                var uploaded = 0
                var deleted = 0
                for (p in pending) {
                    if (p.delete) {
                        deleted++
                        treeItems.add(buildJsonObject {
                            put("path", p.path)
                            put("mode", "100644")
                            put("type", "blob")
                            put("sha", JsonNull)
                        })
                    } else {
                        val data = p.bytes!!
                        val blob = c.call("POST", c.path("repos", repo, "git", "blobs"), body = buildJsonObject {
                            put("content", Base64.getEncoder().encodeToString(data))
                            put("encoding", "base64")
                        })
                        if (!blob.ok) return@tool "blob 上传失败(${p.path}): ${blob.body}"
                        val bSha = blob.json.obj()?.str("sha") ?: return@tool "blob sha 缺失(${p.path})"
                        uploaded++
                        treeItems.add(buildJsonObject {
                            put("path", p.path)
                            put("mode", "100644")
                            put("type", "blob")
                            put("sha", bSha)
                        })
                    }
                }
                val newTree = c.call("POST", c.path("repos", repo, "git", "trees"), body = buildJsonObject {
                    put("base_tree", baseTreeSha)
                    put("tree", JsonArray(treeItems))
                })
                if (!newTree.ok) return@tool "tree 创建失败: ${newTree.body}"
                val treeSha = newTree.json.obj()?.str("sha") ?: return@tool "tree sha 缺失"
                val commit = c.call("POST", c.path("repos", repo, "git", "commits"), body = buildJsonObject {
                    put("message", message)
                    put("tree", treeSha)
                    putJsonArray("parents") { add(remoteSha) }
                })
                if (!commit.ok) return@tool commit.body
                val newSha = commit.json.obj()?.str("sha") ?: return@tool "commit sha 缺失"
                val update = c.call("PATCH", c.path("repos", repo, "git", "refs", "heads", branch), body = buildJsonObject {
                    put("sha", newSha)
                    put("force", false)
                })
                if (!update.ok) return@tool update.body
                "已提交到 $repo@$branch：写入 $uploaded 个文件、删除 $deleted 个，commit=${newSha.take(8)}"
            },
            tool(
                "gh_cache", CACHE_DESC,
                buildJsonObject {
                    putString("path", "缓存文件名（如 job-123.log）或完整路径")
                    putString("offset", "起始行（0 起，默认 0）")
                    putString("limit", "行数，默认 150")
                    putString("max_chars", "最大字符数，默认 6000")
                    putString("grep", "只看包含关键词的行（大小写不敏感）")
                },
                listOf("path"), client,
            ) { a, c ->
                val rawPath = a.str("path").ifBlank { return@tool "需要 path" }
                val direct = c.resolveReadableFile(rawPath)
                val cacheDir = File(c.workDir(), ".rikka/gh-cache").canonicalFile
                val file: File = when {
                    direct != null -> direct
                    else -> {
                        val candidate = File(cacheDir, rawPath).canonicalFile
                        when {
                            candidate.path.startsWith(cacheDir.path + File.separator) && candidate.isFile -> candidate
                            else -> {
                                val matches = cacheDir.listFiles { f -> f.isFile && f.name.contains(rawPath) }
                                    ?.sortedByDescending { it.lastModified() }.orEmpty()
                                matches.firstOrNull() ?: return@tool "找不到缓存文件 \"$rawPath\"（目录 $cacheDir 内也未匹配到）"
                            }
                        }
                    }
                }
                if (file.length() > 20L * 1024 * 1024) return@tool "文件超过 20MB，不支持直接读取"
                val text = runCatching { file.readText(Charsets.UTF_8) }.getOrElse { return@tool "文件读取失败（可能是二进制）" }
                val grep = a.str("grep")
                val content = if (grep.isNotBlank()) {
                    val matched = text.lines().filter { it.contains(grep, ignoreCase = true) }
                    "（过滤 \"$grep\" 命中 ${matched.size} 行）\n" + matched.joinToString("\n")
                } else text
                renderLines(content, (a.str("offset").toIntOrNull() ?: 0).coerceAtLeast(0), a.str("limit").toIntOrNull(), a.str("max_chars").toIntOrNull(), "file=${file.name}")
            },
            tool("gh_rate_limit", RATE_LIMIT_DESC, buildJsonObject { }, emptyList(), client) { _, c ->
                val resp = c.call("GET", c.path("rate_limit"))
                if (!resp.ok) return@tool resp.body
                val resources = resp.json.obj("resources") ?: return@tool "响应解析失败"
                val lines = resources.entries.mapNotNull { (k, v) ->
                    val o = v.obj() ?: return@mapNotNull null
                    val resetSec = (o.str("reset").toLongOrNull() ?: 0L) * 1000L
                    val remainMin = ((resetSec - System.currentTimeMillis()) / 60000L).coerceAtLeast(0)
                    "$k: 剩余 ${o.str("remaining")}/${o.str("limit")}（${remainMin}分钟后重置）"
                }
                lines.joinToString("\n")
            },
        )
    }

    // ===== 内部辅助 =====

    private const val UNKNOWN_ACTION = "未知 action；见工具 action 枚举"
    private const val WHOAMI_DESC = "查看当前 GitHub 账号与 Token 权限范围"
    private const val REPOS_DESC = "列出仓库（名称、可见性、默认分支）"
    private const val REPO_DESC = "仓库管理：create 建仓（可指定 private=true 私有 / 默认公开、description、owner 建到组织、auto_init、gitignore/license 模板）；get 详情；update 改公开私有(public/private)、描述、归档、默认分支、改名；delete（confirm=owner/name）；fork；transfer（confirm=owner/name@新owner）"
    private const val BRANCH_DESC = "分支/tag：list 列出（含 sha）；create/create_tag 新建；delete 删除（需 confirm）"
    private const val COMMITS_DESC = "提交：list 历史；get 单次改动；compare 两分支对比"
    private const val FILE_DESC = "仓库文件/目录：read 读文件（offset/limit 分段，支持目录列表与大文件）或列目录；write 写文本/二进制；delete（confirm）；copy 跨仓复制"
    private const val TREE_DESC = "递归列出仓库目录树（path 前缀过滤、type 过滤），用于探索仓库结构"
    private const val ISSUES_DESC = "Issue：list/get/create/update（含重开）/comment/close"
    private const val PULLS_DESC = "PR：list/get/create/update/merge（head_sha+confirm）/close/review/comment/files"
    private const val ACTIONS_DESC = "Actions：workflows 列表；list（可用 workflow 过滤）；get 详情/等待；errors 错误摘要；logs 下载完整日志（配 gh_cache 读）；dispatch/cancel（confirm）；rerun/rerun_failed；download_artifact（自动解压）"
    private const val RELEASES_DESC = "Release：list/get/create/update/delete（confirm）；upload（默认同名替换）；download（tag 缺省 latest，asset_name 过滤，dest_dir 直达目标目录）"
    private const val SEARCH_DESC = "搜索 code/repos/issues"
    private const val PUSH_DESC = "一次提交多文件：支持文本、二进制（content_base64/content_from_workspace）、删除（delete:true）和本地目录批量上传（root_dir）；base_sha 必须等于分支 head"
    private const val CACHE_DESC = "按 offset/limit 分段读取工具落盘的日志/diff 等缓存文件（支持 grep 过滤）"
    private const val RATE_LIMIT_DESC = "查看 GitHub API 各接口限流余量与重置倒计时"

    /** 统一按行分段渲染：offset 从 0 起，单行过长按字符截断并提示，避免超长行卡死。 */
    private fun renderLines(text: String, offset: Int, limitArg: Int?, maxCharsArg: Int?, header: String): String {
        val allLines = text.split('\n')
        val limit = (limitArg ?: 200).coerceIn(1, 2000)
        val maxChars = (maxCharsArg ?: 6000).coerceIn(500, 24000)
        if (offset >= allLines.size) return "$header 共 ${allLines.size} 行\nnext: offset 超出范围（0 到 ${allLines.size - 1}）"
        val sb = StringBuilder()
        sb.append(header).append(" lines=${allLines.size} offset=$offset\n")
        var used = sb.length
        var idx = offset
        var count = 0
        while (idx < allLines.size && count < limit && used < maxChars) {
            val raw = allLines[idx].trimEnd('\r')
            val prefix = "${idx + 1}| "
            val budget = maxChars - used - prefix.length
            val linePart = if (raw.length + prefix.length <= budget) raw else raw.take(budget.coerceAtLeast(1)) + "…[行截断]"
            sb.append(prefix).append(linePart).append('\n')
            used += prefix.length + linePart.length + 1
            idx++
            count++
        }
        if (idx < allLines.size) sb.append("next: 还有 ${allLines.size - idx} 行，续读传 offset=$idx")
        else sb.append("已到末尾（共 ${allLines.size} 行）")
        return sb.toString()
    }

    private fun resolveWorkspaceFile(client: GithubClient, path: String): File? {
        val root = File(client.workDir()).canonicalFile
        val p = File(path)
        val f = if (p.isAbsolute) p else File(root, path)
        val canon = runCatching { f.canonicalFile }.getOrElse { return null }
        if (!canon.isFile) return null
        val allowed = canon.absolutePath.startsWith(root.absolutePath + File.separator) ||
            canon.absolutePath.startsWith("/storage/emulated/0/RikkaHub/") ||
            canon.absolutePath == root.absolutePath
        return if (allowed) canon else null
    }

    /** 可见性解析：public/false/0 → false；private/true/1 → true；空或无法识别返回 null（不改动）。 */
    private fun parseVisibility(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "public", "false", "0", "no", "公开" -> false
        "private", "true", "1", "yes", "私有" -> true
        else -> null
    }

    private fun renderRepos(resp: GithubResponse, client: GithubClient): String {
        val items = resp.json.arr().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            "${o.str("full_name")} [${if (o.str("private") == "true") "私有" else "公开"}] ${o.str("default_branch")}"
        }
        return "仓库(${items.size}):\n${items.joinToString("\n")}\nnext: " + (client.nextPage(resp.headers)?.let { "page=$it" } ?: "无更多页")
    }

    private fun tool(
        name: String,
        description: String,
        properties: JsonObject,
        required: List<String>,
        client: GithubClient,
        handler: suspend (JsonObject, GithubClient) -> String,
    ): Tool = Tool(
        name = name,
        description = description,
        parameters = { InputSchema.Obj(properties = properties, required = required) },
        needsApproval = { false },
        execute = { args ->
            withContext(Dispatchers.IO) {
                val parsed = runCatching { args.jsonObject }.getOrElse {
                    return@withContext listOf(UIMessagePart.Text("$name 参数必须是 JSON 对象"))
                }
                val missing = required.filter { parsed[it] == null || parsed[it] is JsonNull }
                val result = try {
                    if (missing.isNotEmpty()) {
                        "$name 缺少必填参数: ${missing.joinToString(", ")}"
                    } else {
                        finish(client, handler(parsed, client))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: GithubRepoException) {
                    e.message ?: "repo 参数错误"
                } catch (e: Throwable) {
                    "[$name] ${e.javaClass.simpleName}: ${e.message.orEmpty().take(200)}"
                }
                listOf(UIMessagePart.Text(result))
            }
        },
    )

    private fun finish(client: GithubClient, raw: String): String {
        val lines = raw.lines()
        val next = lines.filter { it.trimStart().startsWith("next:") }.joinToString("\n")
        val body = lines.filterNot { it.trimStart().startsWith("next:") }.joinToString("\n").trimEnd()
        val out = client.compact(body.ifBlank { "(无输出)" })
        return (if (next.isNotEmpty()) "$out\n$next" else out).replaceLoneSurrogates()
    }
}

internal fun JsonElement?.str(key: String): String {
    if (this == null) return ""
    val el = runCatching { this.jsonObject?.get(key) }.getOrNull() ?: return ""
    if (el is JsonNull) return ""
    val content = runCatching { el.jsonPrimitive.content }.getOrNull() ?: return ""
    return if (content == "null") "" else content
}

internal fun JsonElement?.arr(key: String? = null): List<JsonElement> = runCatching {
    if (key != null) this?.jsonObject?.get(key)?.jsonArray?.toList() ?: emptyList()
    else this?.jsonArray?.toList() ?: emptyList()
}.getOrDefault(emptyList())

internal fun JsonElement?.obj(key: String? = null): JsonObject? = runCatching {
    if (key != null) this?.jsonObject?.get(key)?.jsonObject
    else this?.jsonObject
}.getOrNull()

private fun JsonObjectBuilder.putString(key: String, description: String) {
    put(key, buildJsonObject {
        put("type", "string")
        if (description.isNotBlank()) put("description", description)
    })
}

private fun JsonObjectBuilder.putEnum(key: String, values: List<String>, description: String) {
    put(key, buildJsonObject {
        put("type", "string")
        if (description.isNotBlank()) put("description", description)
        putJsonArray("enum") { values.forEach { add(it) } }
    })
}
