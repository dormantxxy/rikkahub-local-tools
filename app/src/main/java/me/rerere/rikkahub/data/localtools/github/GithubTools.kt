package me.rerere.rikkahub.data.localtools.github

import me.rerere.rikkahub.utils.replaceLoneSurrogates

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * GitHub 内置本地工具：资源型 11 工具 + action 枚举，全部强类型。
 *
 * 无审批；破坏性操作用 confirm 参数自确认；repo 必填（归一化），写操作 branch 必填；
 * 输出紧凑单行 ≤8KB，尾部 next: 提示不计截断预算。
 */
object GithubTools {

    val catalog: List<GithubToolInfo> = listOf(
        GithubToolInfo("gh_whoami", listOf("-"), "查看当前登录账号与 Token 权限范围", false),
        GithubToolInfo("gh_repos", listOf("-"), "列出账号或组织的仓库清单", false),
        GithubToolInfo("gh_branch", listOf("list", "create", "delete"), "列出分支与 tag、新建分支、删除分支或 tag", true),
        GithubToolInfo("gh_commits", listOf("list", "get", "compare"), "提交历史、单次提交改动、两个分支/提交的整体对比", false),
        GithubToolInfo("gh_file", listOf("read", "write", "delete", "copy"), "读取（支持分段续读）、写入、删除、跨仓库搬运单个文件", true),
        GithubToolInfo("gh_issues", listOf("list", "get", "create", "update", "comment", "close"), "Issue 浏览、查看、创建、编辑（含重开/标签）、评论、关闭", true),
        GithubToolInfo("gh_pulls", listOf("list", "get", "create", "update", "merge", "close"), "Pull Request 浏览、查看（含 CI 结论）、创建、编辑、合并、关闭", true),
        GithubToolInfo("gh_actions", listOf("list", "get", "errors", "dispatch", "cancel", "rerun", "download_artifact"), "Actions 构建列表、状态与步骤、错误提取、触发、取消、重跑、产物下载", true),
        GithubToolInfo("gh_releases", listOf("list", "get", "create", "update", "delete", "upload", "download"), "发布版本管理：创建/修改/删除/上传资产/下载资产", true),
        GithubToolInfo("gh_search", listOf("-"), "搜索代码、仓库和 Issue", false),
        GithubToolInfo("gh_push", listOf("-"), "一次提交多个文件（base_sha 校验防覆盖）", true),
    )

    fun createTools(tokenProvider: () -> String, workDirProvider: () -> String): List<Tool> {
        if (tokenProvider().isBlank()) return emptyList()
        val client = GithubClient(tokenProvider, workDirProvider)
        // 每轮工具集独立的轮询预算：同一 run 本轮最多内建等待 3 次
        val waitBudget = java.util.concurrent.ConcurrentHashMap<String, Int>()
        return listOf(
            tool("gh_whoami", WHOAMI_DESC, buildJsonObject { }, emptyList(), client) { _, c ->
                val resp = c.call("GET", c.path("user"))
                if (!resp.ok) return@tool resp.body
                val u = resp.json
                "登录账号: ${u.str("login")} (id=${u.str("id")})；name=${u.str("name").ifBlank { "-" }}"
            },
            tool(
                "gh_repos", REPOS_DESC,
                buildJsonObject {
                    putString("owner", "可选。指定组织或用户名；不传则列出 Token 所属账号的仓库")
                    putString("page", "可选，页码，默认 1")
                },
                emptyList(), client,
            ) { a, c ->
                val page = a.str("page").ifBlank { "1" }
                val owner = a.str("owner")
                val path = if (owner.isBlank()) {
                    c.path("user", "repos")
                } else {
                    c.path("orgs", owner, "repos")
                }
                val resp = c.call("GET", path, mapOf("per_page" to "30", "page" to page, "sort" to "updated"))
                if (resp.status == 404 && owner.isNotBlank()) {
                    // 组织不存在时回退到用户仓库列表
                    val retry = c.call("GET", c.path("users", owner, "repos"), mapOf("per_page" to "30", "page" to page))
                    if (retry.ok) return@tool renderRepos(retry, page, c)
                    return@tool resp.body
                }
                if (!resp.ok) return@tool resp.body
                renderRepos(resp, page, c)
            },
            tool(
                "gh_branch", BRANCH_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putEnum("action", listOf("list", "create", "delete"), "list=列出分支与 tag；create=新建分支；delete=删除分支或 tag")
                    putString("name", "action=create|delete 时的分支或 tag 名（tag 用 tags/ 前缀，如 tags/v1.0）")
                    putString("from_sha", "action=create 时基于的 commit sha；缺省用默认分支最新提交")
                    putString("ref", "action=delete 时的完整 ref（heads/xxx 或 tags/xxx）；不传则由 name 推断")
                    putString("confirm", "action=delete 时必填，格式 owner@ref（如 myorg/repo@heads/dev）")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                when (a.str("action")) {
                    "list" -> {
                        val resp = c.call("GET", c.path("repos", repo, "branches"), mapOf("per_page" to "100"))
                        if (!resp.ok) return@tool resp.body
                        val branches = resp.json.arr().mapNotNull { it.obj()?.str("name") to (it.obj()?.obj("commit")?.str("sha") ?: "") }.map { (n, sh) -> "$n(${sh.ifBlank { "-" }})" }
                        val tags = c.call("GET", c.path("repos", repo, "tags"), mapOf("per_page" to "100"))
                        val tagList = if (tags.ok) tags.json.arr().mapNotNull { it.obj()?.str("name") } else emptyList()
                        "repo=$repo 分支(${branches.size}): ${branches.joinToString(", ").take(1500)}；tag: ${tagList.joinToString(", ").take(500).ifBlank { "无" }}"
                    }
                    "create" -> {
                        val name = a.str("name").ifBlank { return@tool "action=create 需要 name" }
                        val from = a.str("from_sha")
                        val sha = if (from.isNotBlank()) from else {
                            val info = c.call("GET", c.path("repos", repo))
                            if (!info.ok) return@tool info.body
                            val defBranch = info.json.obj()?.str("default_branch") ?: "main"
                            val head = c.call("GET", c.path("repos", repo, "git", "ref", "heads", defBranch))
                            if (!head.ok) return@tool head.body
                            head.json.obj()?.obj("object")?.str("sha") ?: return@tool "无法获取默认分支 sha"
                        }
                        val resp = c.call("POST", c.path("repos", repo, "git", "refs"), body = buildJsonObject {
                            put("ref", "refs/heads/$name")
                            put("sha", sha)
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已创建分支 $name (基于 ${sha.take(8)})"
                    }
                    "delete" -> {
                        val ref = a.str("ref").ifBlank {
                            val name = a.str("name").ifBlank { return@tool "action=delete 需要 ref 或 name" }
                            if (name.startsWith("heads/") || name.startsWith("tags/")) name else "heads/$name"
                        }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$ref") {
                            return@tool "删除是破坏性操作：必须传 confirm=\"$repo@$ref\"，收到 \"$confirm\"，未执行"
                        }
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
                    putString("repo", "必填，owner/name")
                    putEnum("action", listOf("list", "get", "compare"), "list=提交历史；get=单次提交改动；compare=两分支/提交整体对比")
                    putString("branch", "action=list 时的分支，缺省用仓库默认分支")
                    putString("path", "action=list|compare 时按路径过滤")
                    putString("sha", "action=get 时的提交 sha")
                    putString("base", "action=compare 时的基准分支/提交")
                    putString("head", "action=compare 时的目标分支/提交")
                    putString("page", "action=list 分页")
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
                            val sha = o.str("sha").take(8)
                            val msg = o.obj("commit")?.str("message")?.lineSequence()?.first().orEmpty()
                            val author = o.obj("commit")?.obj("author")?.str("name").orEmpty()
                            "$sha · $author · $msg"
                        }
                        val next = c.nextPage(resp.headers)
                        buildString {
                            append("repo=$repo 提交(${items.size}):\n")
                            append(items.joinToString("\n").take(6000))
                            append("\nnext: page=${if (next != null) next else "已是最后一页"}")
                        }
                    }
                    "get" -> {
                        val sha = a.str("sha").ifBlank { return@tool "action=get 需要 sha" }
                        val resp = c.call("GET", c.path("repos", repo, "commits", sha))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val msg = o.obj("commit")?.str("message").orEmpty()
                        val files = o.arr("files").mapNotNull { f ->
                            val fo = f.obj() ?: return@mapNotNull null
                            "${fo.str("filename")} (+${fo.str("additions")}/-${fo.str("deletions")})"
                        }
                        "repo=$repo commit=${o.str("sha").take(8)}\n${msg.take(400)}\n变更(${files.size}): ${files.joinToString(", ").take(2000)}"
                    }
                    "compare" -> {
                        val base = a.str("base").ifBlank { return@tool "action=compare 需要 base 和 head" }
                        val head = a.str("head").ifBlank { return@tool "action=compare 需要 base 和 head" }
                        val resp = c.call("GET", c.path("repos", repo, "compare", "$base...$head"))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val files = o.arr("files").mapNotNull { f -> f.obj()?.str("filename") }
                        val wanted = a.str("path")
                        val stat = "repo=$repo ${base}...${head}: ahead=${o.str("ahead_by")} behind=${o.str("behind_by")} " +
                            "files_changed=${files.size} commits=${o.arr("commits").size}"
                        val patchPart = if (wanted.isNotBlank()) {
                            val f = o.arr("files").firstOrNull { it.obj()?.str("filename") == wanted }?.obj()
                            "单文件 $wanted patch:\n" + (f?.str("patch")?.take(5000) ?: "未在对比结果中（可能二进制或超出 300 文件限制）")
                        } else {
                            "变更文件(前 80): ${files.take(80).joinToString(", ").take(3500)}"
                        }
                        val full = buildString {
                            appendLine(stat)
                            appendLine("变更文件(${files.size}): ${files.joinToString(", ")}")
                            o.arr("files").forEach { f ->
                                val fo = f.obj() ?: return@forEach
                                appendLine("--- ${fo.str("filename")} (+${fo.str("additions")}/-${fo.str("deletions")}) status=${fo.str("status")}")
                                appendLine(fo.str("patch").ifBlank { "(无 patch，二进制或过大)" })
                            }
                        }
                        val cache = c.writeCache("compare-${repo.replace('/', '-')}.txt", full)
                        "$stat\n$patchPart\nnext: 完整 patch 已落盘 $cache；用 gh_commits(action=compare, path=...) 看单文件"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_file", FILE_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putEnum("action", listOf("read", "write", "delete", "copy"), "read=读；write=写；delete=删；copy=跨仓库搬运")
                    putString("path", "read|write|delete 的文件路径")
                    putString("branch", "写操作必填（防误提交默认分支）；读操作缺省用默认分支")
                    putString("offset", "action=read 起始行（从 0 计）")
                    putString("limit", "action=read 行数，默认 200，上限 2000")
                    putString("content", "action=write 的文件全文（与 content_from_workspace 二选一）")
                    putString("content_from_workspace", "action=write 时从工作区读取的本地文件路径（与 content 二选一）")
                    putString("message", "action=write|delete 的提交说明")
                    putString("sha", "action=write 可选的乐观锁；冲突时会返回远端最新 sha")
                    putString("src_repo", "action=copy 源仓库")
                    putString("src_ref", "action=copy 源分支")
                    putString("src_path", "action=copy 源路径")
                    putString("dst_repo", "action=copy 目标仓库 owner/name")
                    putString("dst_ref", "action=copy 目标分支")
                    putString("dst_path", "action=copy 目标路径")
                    putString("confirm", "action=delete 时必填，格式 owner@path")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val action = a.str("action")
                when (action) {
                    "read" -> {
                        val path = a.str("path").ifBlank { return@tool "action=read 需要 path" }
                        val ref = a.str("branch")
                        val q = mutableMapOf<String, String>()
                        if (ref.isNotBlank()) q["ref"] = ref
                        val resp = c.call("GET", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), q)
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        if (o.str("type") != "file") return@tool "路径不是文件（type=${o.str("type")}）"
                        val b64 = o.str("content").replace("\n", "")
                        if (b64.isBlank()) return@tool "文件过大(${o.str("size")} 字节，Contents API 不内联)；sha=${o.str("sha")}；可用 gh_push 或 gh_file(action=write, content_from_workspace=...) 处理"
                        val bytes = runCatching { Base64.getMimeDecoder().decode(b64) }.getOrElse { return@tool "内容解码失败" }
                        val text = bytes.toString(Charsets.UTF_8)
                        if (text.contains('\u0000')) return@tool "二进制文件 size=${o.str("size")} sha=${o.str("sha")}，未内联"
                        val allLines = text.lines()
                        val offset = a.str("offset").toIntOrNull()?.coerceAtLeast(0) ?: 0
                        val limit = (a.str("limit").toIntOrNull() ?: 200).coerceIn(1, 2000)
                        val shown = mutableListOf<String>()
                        var usedChars = 0
                        var idx = offset
                        while (idx < allLines.size && shown.size < limit && usedChars < 7000) {
                            val lineText = "${idx + 1}| ${allLines[idx]}"
                            if (usedChars + lineText.length > 7000) break
                            shown.add(lineText)
                            usedChars += lineText.length + 1
                            idx++
                        }
                        val nextOffset = idx
                        val hasMore = nextOffset < allLines.size
                        buildString {
                            append("repo=$repo path=$path lines=${allLines.size} sha=${o.str("sha")}\n")
                            append(shown.joinToString("\n"))
                            append("\nnext: " + if (hasMore) "gh_file(action=read, offset=$nextOffset) 续读（本页显示到第 $nextOffset 行）" else "已到文件末尾")
                        }
                    }
                    "write" -> {
                        val path = a.str("path").ifBlank { return@tool "action=write 需要 path" }
                        val branch = a.str("branch").ifBlank { return@tool "写操作必须显式指定 branch（防误提交默认分支）" }
                        val message = a.str("message").ifBlank { return@tool "action=write 需要 message" }
                        val content = when {
                            a.str("content").isNotBlank() -> a.str("content")
                            a.str("content_from_workspace").isNotBlank() -> {
                                val f = resolveWorkspaceFile(c, a.str("content_from_workspace"))
                                    ?: return@tool "工作区文件不存在: ${a.str("content_from_workspace")}"
                                if (f.length() > 1024 * 1024) return@tool "文件超过 1MB（Contents API 限制），请用 gh_push"
                                f.readText()
                            }
                            else -> return@tool "action=write 需要 content 或 content_from_workspace（二选一）"
                        }
                        if (content.contains('\u0000')) return@tool "内容是二进制，Contents API 不支持；请用 gh_push"
                        val ref = a.str("branch")
                        val explicitSha = a.str("sha")
                        val sha = if (explicitSha.isNotBlank()) {
                            explicitSha
                        } else {
                            val existing = c.call("GET", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), mapOf("ref" to ref))
                            when {
                                existing.ok -> existing.json.obj()?.str("sha")
                                existing.status == 404 -> null
                                else -> return@tool existing.body
                            }
                        }
                        val resp = c.call("PUT", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), body = buildJsonObject {
                            put("message", message)
                            put("content", Base64.getEncoder().encodeToString(content.toByteArray()))
                            put("branch", branch)
                            sha?.let { put("sha", it) }
                        })
                        if (!resp.ok) {
                            val latest = c.call("GET", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), mapOf("ref" to branch))
                            val remoteSha = if (latest.ok) latest.json.obj()?.str("sha").orEmpty() else ""
                            return@tool resp.body + (if (remoteSha.isNotBlank()) "\nnext: 远端最新 sha=$remoteSha，请重新 gh_file(action=read) 后再写" else "")
                        }
                        val commit = resp.json.obj()?.obj("commit")?.str("sha").orEmpty()
                        "repo=$repo@$branch 已写入 $path commit=${commit.take(8)}"
                    }
                    "delete" -> {
                        val path = a.str("path").ifBlank { return@tool "action=delete 需要 path" }
                        val branch = a.str("branch").ifBlank { return@tool "写操作必须显式指定 branch" }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$path") {
                            return@tool "删除是破坏性操作：必须传 confirm=\"$repo@$path\"，收到 \"$confirm\"，未执行"
                        }
                        val existing = c.call("GET", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), mapOf("ref" to branch))
                        if (!existing.ok) return@tool existing.body
                        val sha = existing.json.obj()?.str("sha") ?: return@tool "无法获取文件 sha"
                        val resp = c.call("DELETE", c.path("repos", repo, "contents", *path.split('/').toTypedArray()), body = buildJsonObject {
                            put("message", a.str("message").ifBlank { "delete $path" })
                            put("sha", sha)
                            put("branch", branch)
                        })
                        if (!resp.ok) return@tool resp.body
                        val commit = resp.json.obj()?.obj("commit")?.str("sha").orEmpty()
                        "repo=$repo@$branch 已删除 $path commit=${commit.take(8)}"
                    }
                    "copy" -> {
                        val srcRepo = c.parseRepo(a.str("src_repo"))
                        val srcRef = a.str("src_ref")
                        val srcPath = a.str("src_path").ifBlank { return@tool "action=copy 需要 src_repo/src_ref/src_path 与目标信息" }
                        val dstRepo = c.parseRepo(a.str("dst_repo"))
                        val dstRef = a.str("dst_ref").ifBlank { return@tool "action=copy 需要 dst_ref（目标分支）" }
                        val dstPath = a.str("dst_path").ifBlank { srcPath }
                        val q = mutableMapOf<String, String>()
                        if (srcRef.isNotBlank()) q["ref"] = srcRef
                        val src = c.call("GET", c.path("repos", srcRepo, "contents", *srcPath.split('/').toTypedArray()), q)
                        if (!src.ok) return@tool src.body
                        val so = src.json.obj() ?: return@tool "源响应解析失败"
                        val b64 = so.str("content").replace("\n", "")
                        if (b64.isBlank()) return@tool "源文件过大(${so.str("size")})，单文件搬运上限 1MB；请用 gh_push 多文件提交"
                        val text = String(Base64.getMimeDecoder().decode(b64), Charsets.UTF_8)
                        if (text.contains('\u0000')) return@tool "源文件是二进制，单文件搬运不支持；请下载后用 gh_push 上传"
                        val dstSha = c.call("GET", c.path("repos", dstRepo, "contents", *dstPath.split('/').toTypedArray()), mapOf("ref" to dstRef))
                        val sha = if (dstSha.ok) dstSha.json.obj()?.str("sha") else null
                        val resp = c.call("PUT", c.path("repos", dstRepo, "contents", *dstPath.split('/').toTypedArray()), body = buildJsonObject {
                            put("message", a.str("message").ifBlank { "copy $srcPath from $srcRepo" })
                            put("content", Base64.getEncoder().encodeToString(text.toByteArray()))
                            put("branch", dstRef)
                            sha?.let { put("sha", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        val commit = resp.json.obj()?.obj("commit")?.str("sha").orEmpty()
                        "$srcRepo($srcPath) → $dstRepo@$dstRef($dstPath) 已写入 commit=${commit.take(8)}"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_issues", ISSUES_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putEnum("action", listOf("list", "get", "create", "update", "comment", "close"), "list/get/create/update(含重开与标签)/comment/close")
                    putString("number", "get|update|comment|close 时的 Issue 编号")
                    putString("state", "list 时 open|closed|all，默认 open；update 时 open 可重开")
                    putString("title", "create|update 的标题")
                    putString("body", "create|update 的正文")
                    putString("labels", "逗号分隔的标签（update 时为替换语义）")
                    putString("assignees", "逗号分隔的负责人")
                    putString("comment", "action=comment 的评论内容")
                    putString("page", "list 分页")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val action = a.str("action")
                fun issueBody(extra: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null) = buildJsonObject {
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
                        val q = mapOf(
                            "state" to a.str("state").ifBlank { "open" },
                            "per_page" to "20",
                            "page" to a.str("page").ifBlank { "1" },
                        )
                        val resp = c.call("GET", c.path("repos", repo, "issues"), q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().filter { it.obj()?.obj("pull_request") == null }.mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "#${o.str("number")} [${o.str("state")}] ${o.str("title").take(80)} (labels: ${o.arr("labels").mapNotNull { it.obj()?.str("name") }.joinToString(",")})"
                        }
                        val next = c.nextPage(resp.headers)
                        "repo=$repo Issues(${items.size}):\n${items.joinToString("\n").take(5500)}\nnext: ${if (next != null) "page=$next" else "已是最后一页"}"
                    }
                    "get" -> {
                        val number = a.str("number").ifBlank { return@tool "action=get 需要 number" }
                        val resp = c.call("GET", c.path("repos", repo, "issues", number))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val comments = c.call("GET", c.path("repos", repo, "issues", number, "comments"), mapOf("per_page" to "5"))
                        val last = if (comments.ok) comments.json.arr().mapNotNull { it.obj() }.joinToString("\n") { cm ->
                            "[${cm.obj("user")?.str("login").orEmpty()}] ${cm.str("body").take(200)}"
                        } else ""
                        buildString {
                            append("#${o.str("number")} [${o.str("state")}] ${o.str("title")}\n")
                            append("labels: ${o.arr("labels").mapNotNull { it.obj()?.str("name") }.joinToString(",")}\n")
                            append((o.str("body").take(2500)).ifBlank { "(无正文)" })
                            if (last.isNotBlank()) append("\n最近评论:\n$last")
                        }
                    }
                    "create" -> {
                        val title = a.str("title").ifBlank { return@tool "action=create 需要 title" }
                        val resp = c.call("POST", c.path("repos", repo, "issues"), body = issueBody())
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已创建 Issue #${resp.json.obj()?.str("number")}；next: 用 gh_issues(action=get) 查看详情"
                    }
                    "update" -> {
                        val number = a.str("number").ifBlank { return@tool "action=update 需要 number" }
                        val resp = c.call("PATCH", c.path("repos", repo, "issues", number), body = issueBody { a.str("state").takeIf { it.isNotBlank() }?.let { put("state", it) } })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo Issue #$number 已更新 state=${resp.json.obj()?.str("state")}"
                    }
                    "comment" -> {
                        val number = a.str("number").ifBlank { return@tool "action=comment 需要 number" }
                        val body = a.str("comment").ifBlank { a.str("body").ifBlank { return@tool "action=comment 需要 comment" } }
                        val resp = c.call("POST", c.path("repos", repo, "issues", number, "comments"), body = buildJsonObject { put("body", body) })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo Issue #$number 已评论"
                    }
                    "close" -> {
                        val number = a.str("number").ifBlank { return@tool "action=close 需要 number" }
                        val resp = c.call("PATCH", c.path("repos", repo, "issues", number), body = buildJsonObject {
                            put("state", "closed")
                            a.str("state").takeIf { it == "not_planned" || it == "completed" }?.let { put("state_reason", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo Issue #$number 已关闭"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_pulls", PULLS_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putEnum("action", listOf("list", "get", "create", "update", "merge", "close"), "list/get/create/update/merge/close")
                    putString("number", "get|update|merge|close 时的 PR 编号")
                    putString("state", "list 时 open|closed|all，默认 open；update 时 open 重开")
                    putString("title", "create|update 标题")
                    putString("body", "create|update 正文")
                    putString("head", "create 的源分支（owner:branch 或本仓分支名）")
                    putString("base", "create|update 的目标分支")
                    putString("head_sha", "merge 时必须显式传入当前 head sha（防误合并）")
                    putString("merge_method", "merge|squash|rebase，默认 merge")
                    putString("confirm", "merge|close 时必填，格式 owner@number（如 myorg/repo@12）")
                    putString("page", "list 分页")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val action = a.str("action")
                when (action) {
                    "list" -> {
                        val q = mapOf("state" to a.str("state").ifBlank { "open" }, "per_page" to "20", "page" to a.str("page").ifBlank { "1" })
                        val resp = c.call("GET", c.path("repos", repo, "pulls"), q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "#${o.str("number")} ${o.str("title").take(70)} (${o.obj("head")?.obj("repo")?.str("full_name") ?: ""}:${o.obj("head")?.str("ref") ?: ""} → ${o.obj("base")?.str("ref") ?: ""})"
                        }
                        val next = c.nextPage(resp.headers)
                        "repo=$repo PRs(${items.size}):\n${items.joinToString("\n").take(5500)}\nnext: ${if (next != null) "page=$next" else "已是最后一页"}"
                    }
                    "get" -> {
                        val number = a.str("number").ifBlank { return@tool "action=get 需要 number" }
                        val resp = c.call("GET", c.path("repos", repo, "pulls", number))
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        val files = c.call("GET", c.path("repos", repo, "pulls", number, "files"), mapOf("per_page" to "30"))
                        val fileList = if (files.ok) files.json.arr().mapNotNull { f ->
                            f.obj()?.let { "${it.str("filename")} (+${it.str("additions")}/-${it.str("deletions")})" }
                        } else emptyList()
                        buildString {
                            append("#${o.str("number")} [${o.str("state")}] ${o.str("title")}\n")
                            append("head=${o.obj("head")?.str("sha")?.take(8)} mergeable=${o.str("mergeable_state")}\n")
                            append((o.str("body").take(1500)).ifBlank { "(无描述)" })
                            append("\n变更(${fileList.size}): ${fileList.joinToString(", ").take(2000)}")
                            append("\nnext: 合并前请用 gh_actions(action=list, branch=...) 确认 CI 已通过")
                        }
                    }
                    "create" -> {
                        val title = a.str("title").ifBlank { return@tool "action=create 需要 title" }
                        val head = a.str("head").ifBlank { return@tool "action=create 需要 head（源分支）" }
                        val base = a.str("base").ifBlank { return@tool "action=create 需要 base（目标分支）" }
                        val resp = c.call("POST", c.path("repos", repo, "pulls"), body = buildJsonObject {
                            put("title", title)
                            put("head", head)
                            put("base", base)
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已创建 PR #${resp.json.obj()?.str("number")} (${head} → $base)"
                    }
                    "update" -> {
                        val number = a.str("number").ifBlank { return@tool "action=update 需要 number" }
                        val resp = c.call("PATCH", c.path("repos", repo, "pulls", number), body = buildJsonObject {
                            a.str("title").takeIf { it.isNotBlank() }?.let { put("title", it) }
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                            a.str("state").takeIf { it.isNotBlank() }?.let { put("state", it) }
                            a.str("base").takeIf { it.isNotBlank() }?.let { put("base", it) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo PR #$number 已更新 state=${resp.json.obj()?.str("state")}"
                    }
                    "merge" -> {
                        val number = a.str("number").ifBlank { return@tool "action=merge 需要 number" }
                        val headSha = a.str("head_sha").ifBlank { return@tool "action=merge 必须显式传 head_sha（从 gh_pulls(action=get) 获取），防止误合并" }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$number") {
                            return@tool "合并是破坏性操作：必须传 confirm=\"$repo@$number\"，收到 \"$confirm\"，未执行"
                        }
                        val resp = c.call("PUT", c.path("repos", repo, "pulls", number, "merge"), body = buildJsonObject {
                            put("sha", headSha)
                            put("merge_method", a.str("merge_method").ifBlank { "merge" })
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo PR #$number 已合并 (${headSha.take(8)})"
                    }
                    "close" -> {
                        val number = a.str("number").ifBlank { return@tool "action=close 需要 number" }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$number") {
                            return@tool "关闭是破坏性操作：必须传 confirm=\"$repo@$number\"，收到 \"$confirm\"，未执行"
                        }
                        val resp = c.call("PATCH", c.path("repos", repo, "pulls", number), body = buildJsonObject { put("state", "closed") })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo PR #$number 已关闭"
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_actions", ACTIONS_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putEnum(
                        "action",
                        listOf("list", "get", "errors", "dispatch", "cancel", "rerun", "download_artifact"),
                        "list=构建列表；get=单次构建(job/step/artifacts，支持 wait_seconds)；errors=提取编译错误；dispatch=触发；cancel=取消；rerun=重跑；download_artifact=下载产物",
                    )
                    putString("run_id", "get|errors|cancel|rerun|download_artifact 的构建 id")
                    putString("branch", "list 时按分支过滤")
                    putString("workflow", "dispatch 时的 workflow 文件名，如 build.yml")
                    putString("ref", "dispatch 的目标分支/tag")
                    putString("wait_seconds", "action=get 时内建等待（≤120 秒，5 秒轮询）；禁止循环调用本工具")
                    putString("artifact_id", "download_artifact 的产物 id（从 get 的 artifacts 里拿）")
                    putString("confirm", "dispatch|cancel 时必填，格式 owner@对象（如 myorg/repo@build.yml 或 myorg/repo@123）")
                    putString("page", "list 分页")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val action = a.str("action")
                when (action) {
                    "list" -> {
                        val q = mutableMapOf("per_page" to "20", "page" to a.str("page").ifBlank { "1" })
                        a.str("branch").takeIf { it.isNotBlank() }?.let { q["branch"] = it }
                        val resp = c.call("GET", c.path("repos", repo, "actions", "runs"), q)
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr("workflow_runs").mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "#${o.str("run_number")} id=${o.str("id")} [${o.str("status")}/${o.str("conclusion") ?: "-"}] ${o.str("head_branch")} ${o.str("head_sha").take(8)} ${o.str("display_title").take(40)}"
                        }
                        val next = c.nextPage(resp.headers)
                        "repo=$repo Runs(${items.size}):\n${items.joinToString("\n").take(5500)}\nnext: ${if (next != null) "page=$next" else "已是最后一页"}；用 gh_actions(action=get, run_id=...) 看详情"
                    }
                    "get" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "action=get 需要 run_id" }
                        val wait = (a.str("wait_seconds").toIntOrNull() ?: 0).coerceIn(0, 120)
                        val budgetKey = "$repo/$runId"
                        if (wait > 0) {
                            val used = waitBudget.merge(budgetKey, 1, Int::plus) ?: 1
                            if (used > 3) {
                                return@tool "本轮等待预算已用完（run_id=$runId 已等待 3 次）。请先告知用户构建仍在进行，不要继续轮询"
                            }
                        }
                        var resp = c.call("GET", c.path("repos", repo, "actions", "runs", runId))
                        if (!resp.ok) return@tool resp.body
                        var o = resp.json.obj() ?: return@tool "响应解析失败"
                        var waited = 0
                        while (o.str("status") != "completed" && waited < wait) {
                            delay(5000)
                            waited += 5
                            resp = c.call("GET", c.path("repos", repo, "actions", "runs", runId))
                            if (!resp.ok) return@tool resp.body
                            o = resp.json.obj() ?: return@tool "响应解析失败"
                        }
                        val jobs = c.call("GET", c.path("repos", repo, "actions", "runs", runId, "jobs"))
                        val jobLines = if (jobs.ok) jobs.json.arr("jobs").mapNotNull { j ->
                            val jo = j.obj() ?: return@mapNotNull null
                            val failedStep = jo.arr("steps").mapNotNull { s -> s.obj() }.firstOrNull { it.str("conclusion") == "failure" }
                            val stepInfo = failedStep?.let { "，失败步骤: ${it.str("name")}(#${it.str("number")})" } ?: ""
                            "job=${jo.str("id")} [${jo.str("status")}/${jo.str("conclusion") ?: "-"}] ${jo.str("name")}$stepInfo"
                        } else emptyList()
                        val artifacts = c.call("GET", c.path("repos", repo, "actions", "runs", runId, "artifacts"), mapOf("per_page" to "30"))
                        val artifactLines = if (artifacts.ok) artifacts.json.arr("artifacts").mapNotNull { art ->
                            art.obj()?.let { "artifact id=${it.str("id")} name=${it.str("name")} size=${it.str("size_in_bytes")}" }
                        } else emptyList()
                        buildString {
                            append("repo=$repo run=$runId [${o.str("status")}/${o.str("conclusion") ?: "-"}] commit=${o.str("head_sha").take(8)}")
                            if (waited > 0) append(" (已等待 ${waited}s)")
                            append("\n")
                            if (jobLines.isNotEmpty()) append(jobLines.joinToString("\n").take(2500))
                            if (artifactLines.isNotEmpty()) append("\n产物:\n" + artifactLines.joinToString("\n"))
                            val concl = o.str("conclusion")
                            append("\nnext: " + when {
                                concl == "failure" -> "gh_actions(action=errors, run_id=$runId) 提取错误"
                                concl == "success" && artifactLines.isNotEmpty() -> "gh_actions(action=download_artifact, run_id=$runId, artifact_id=...)"
                                concl == "success" -> "构建成功；如需发布用 gh_releases(action=upload)"
                                o.str("status") != "completed" -> "仍在运行；可 gh_actions(action=get, run_id=$runId, wait_seconds=60) 继续等待"
                                else -> "结论=$concl"
                            })
                        }
                    }
                    "errors" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "action=errors 需要 run_id" }
                        val jobs = c.call("GET", c.path("repos", repo, "actions", "runs", runId, "jobs"))
                        if (!jobs.ok) return@tool jobs.body
                        val failedJobs = jobs.json.arr("jobs").mapNotNull { j -> j.obj() }.filter { it.str("conclusion") == "failure" }
                        if (failedJobs.isEmpty()) return@tool "没有失败的 job；请确认构建结论后重试"
                        val outputs = failedJobs.take(3).map { jo ->
                            val jobId = jo.str("id")
                            val logResp = c.call("GET", c.path("repos", repo, "actions", "jobs", jobId, "logs"))
                            val log = if (logResp.ok) logResp.body else ""
                            val errors = c.extractErrors(log)
                            val cache = c.writeCache("job-$jobId.log", log)
                            "job=$jobId ${jo.str("name")}\n" + errors.joinToString("\n").take(4000) + "\nnext: 完整日志已落盘 $cache（用 manage_files 读取）"
                        }
                        outputs.joinToString("\n---\n")
                    }
                    "dispatch" -> {
                        val workflow = a.str("workflow").ifBlank { return@tool "action=dispatch 需要 workflow 文件名（如 build.yml）" }
                        val ref = a.str("ref").ifBlank { return@tool "action=dispatch 需要 ref（分支或 tag）" }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$workflow") {
                            return@tool "触发构建是写操作：必须传 confirm=\"$repo@$workflow\"，收到 \"$confirm\"，未执行"
                        }
                        val resp = c.call("POST", c.path("repos", repo, "actions", "workflows", workflow, "dispatches"), body = buildJsonObject {
                            put("ref", ref)
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已触发 $workflow@$ref；next: gh_actions(action=get, run_id=<最新 run>, wait_seconds=60, ...) 等待结果（run 通常 5-15 秒后出现，用 action=list 按 branch=$ref 找）"
                    }
                    "cancel" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "action=cancel 需要 run_id" }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$runId") {
                            return@tool "取消是破坏性操作：必须传 confirm=\"$repo@$runId\"，收到 \"$confirm\"，未执行"
                        }
                        val resp = c.call("POST", c.path("repos", repo, "actions", "runs", runId, "cancel"))
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo run=$runId 已请求取消"
                    }
                    "rerun" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "action=rerun 需要 run_id" }
                        val resp = c.call("POST", c.path("repos", repo, "actions", "runs", runId, "rerun"))
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo run=$runId 已请求重跑；next: gh_actions(action=get, run_id=$runId, wait_seconds=60)"
                    }
                    "download_artifact" -> {
                        val runId = a.str("run_id").ifBlank { return@tool "action=download_artifact 需要 run_id" }
                        val artifactId = a.str("artifact_id").ifBlank {
                            return@tool "action=download_artifact 需要 artifact_id（从 gh_actions(action=get) 的产物列表获取）"
                        }
                        val artifacts = c.call("GET", c.path("repos", repo, "actions", "artifacts"), mapOf("per_page" to "100"))
                        val match = if (artifacts.ok) artifacts.json.arr("artifacts").mapNotNull { it.obj() }
                            .firstOrNull { it.str("id") == artifactId } else null
                        if (match == null) {
                            return@tool "artifact_id=$artifactId 不属于本仓库或不存在；请用 gh_actions(action=get, run_id=$runId) 查看产物列表"
                        }
                        val url = "https://api.github.com" + c.path("repos", repo, "actions", "artifacts", artifactId, "zip")
                        c.download(url, "artifact-" + match.str("name").ifBlank { artifactId } + ".zip")
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_releases", RELEASES_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putEnum("action", listOf("list", "get", "create", "update", "delete", "upload", "download"), "发布版本管理")
                    putString("tag", "get|create|upload|download 时的 tag 名")
                    putString("release_id", "update|delete 时的 release id（从 list/get 获取）")
                    putString("name", "create|update 的发布名；upload 的资产名")
                    putString("body", "create|update 的说明")
                    putString("draft", "create|update 的草稿状态（true/false）")
                    putString("prerelease", "create|update 的预发布状态（true/false）")
                    putString("target_commitish", "create 时的目标 commit/分支")
                    putString("file_path", "upload 的工作区文件路径（如 APK），必须是 RikkaHub 工作区或 /storage/emulated/0/RikkaHub/ 内的文件")
                    putString("asset_name", "upload 的资产文件名")
                    putString("confirm", "delete 时必填，格式 owner@release_id")
                    putString("page", "list 分页")
                },
                listOf("repo", "action"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val action = a.str("action")
                fun assetsOf(o: JsonObject?) = o?.arr("assets")?.mapNotNull { aso ->
                    aso.obj()?.let { "asset id=${it.str("id")} name=${it.str("name")} size=${it.str("size")}" }
                }.orEmpty()
                when (action) {
                    "list" -> {
                        val resp = c.call("GET", c.path("repos", repo, "releases"), mapOf("per_page" to "20", "page" to a.str("page").ifBlank { "1" }))
                        if (!resp.ok) return@tool resp.body
                        val items = resp.json.arr().mapNotNull { e ->
                            val o = e.obj() ?: return@mapNotNull null
                            "id=${o.str("id")} tag=${o.str("tag_name")} name=${o.str("name")} assets=${o.arr("assets").size} draft=${o.str("draft")} prerelease=${o.str("prerelease")}"
                        }
                        val next = c.nextPage(resp.headers)
                        "repo=$repo Releases(${items.size}):\n${items.joinToString("\n").take(5500)}\nnext: ${if (next != null) "page=$next" else "已是最后一页"}"
                    }
                    "get" -> {
                        val tag = a.str("tag")
                        val resp = if (tag.isNotBlank()) {
                            c.call("GET", c.path("repos", repo, "releases", "tags", tag))
                        } else {
                            c.call("GET", c.path("repos", repo, "releases", "latest"))
                        }
                        if (!resp.ok) return@tool resp.body
                        val o = resp.json.obj() ?: return@tool "响应解析失败"
                        buildString {
                            append("id=${o.str("id")} tag=${o.str("tag_name")} name=${o.str("name")} upload_url 可用\n")
                            append((o.str("body").take(3000)).ifBlank { "(无说明)" })
                            val assets = assetsOf(o)
                            if (assets.isNotEmpty()) append("\n资产:\n" + assets.joinToString("\n"))
                        }
                    }
                    "create" -> {
                        val tag = a.str("tag").ifBlank { return@tool "action=create 需要 tag" }
                        val resp = c.call("POST", c.path("repos", repo, "releases"), body = buildJsonObject {
                            put("tag_name", tag)
                            a.str("name").takeIf { it.isNotBlank() }?.let { put("name", it) }
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                            a.str("target_commitish").takeIf { it.isNotBlank() }?.let { put("target_commitish", it) }
                            a.str("draft").takeIf { it.isNotBlank() }?.let { put("draft", it.toBoolean()) }
                            a.str("prerelease").takeIf { it.isNotBlank() }?.let { put("prerelease", it.toBoolean()) }
                        })
                        if (!resp.ok && resp.body.contains("already_exists")) {
                            return@tool "tag $tag 已存在(422)；请用 gh_releases(action=update, release_id=...) 或先删旧 tag"
                        }
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo 已创建发布 tag=$tag id=${resp.json.obj()?.str("id")}；next: gh_releases(action=upload, tag=$tag, file_path=..., asset_name=...) 上传资产"
                    }
                    "update" -> {
                        val releaseId = a.str("release_id").ifBlank { return@tool "action=update 需要 release_id（从 list/get 获取）" }
                        if (a.str("tag").isNotBlank()) {
                            return@tool "不允许通过 update 修改 tag_name（会创建新 tag 并残留旧 tag）；如需换 tag 请删除后重建"
                        }
                        val resp = c.call("PATCH", c.path("repos", repo, "releases", releaseId), body = buildJsonObject {
                            a.str("name").takeIf { it.isNotBlank() }?.let { put("name", it) }
                            a.str("body").takeIf { it.isNotBlank() }?.let { put("body", it) }
                            a.str("draft").takeIf { it.isNotBlank() }?.let { put("draft", it.toBoolean()) }
                            a.str("prerelease").takeIf { it.isNotBlank() }?.let { put("prerelease", it.toBoolean()) }
                        })
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo release=$releaseId 已更新"
                    }
                    "delete" -> {
                        val releaseId = a.str("release_id").ifBlank { return@tool "action=delete 需要 release_id" }
                        val confirm = a.str("confirm")
                        if (confirm != "$repo@$releaseId") {
                            return@tool "删除是破坏性操作：必须传 confirm=\"$repo@$releaseId\"，收到 \"$confirm\"，未执行"
                        }
                        val resp = c.call("DELETE", c.path("repos", repo, "releases", releaseId))
                        if (!resp.ok) return@tool resp.body
                        "repo=$repo release=$releaseId 已删除；注意：tag 仍存在，需用 gh_branch(action=delete, name=tags/<tag>) 删除"
                    }
                    "upload" -> {
                        val tag = a.str("tag").ifBlank { return@tool "action=upload 需要 tag" }
                        val filePath = a.str("file_path").ifBlank { return@tool "action=upload 需要 file_path（工作区文件路径）" }
                        val file = resolveWorkspaceFile(client = c, path = filePath)
                            ?: return@tool "本地文件不存在，或不在 RikkaHub 工作区/公共目录内（只允许上传这些目录里的文件）: $filePath"
                        val filePath2 = file.absolutePath
                        val assetName = a.str("asset_name").ifBlank { a.str("name").ifBlank { file.name.ifBlank { return@tool "action=upload 需要 asset_name" } } }
                        val rel = c.call("GET", c.path("repos", repo, "releases", "tags", tag))
                        if (!rel.ok) return@tool rel.body
                        val uploadUrl = rel.json.obj()?.str("upload_url")?.substringBefore('{')
                            ?: return@tool "未获取到 upload_url"
                        val contentType = when (File(assetName).extension.lowercase()) {
                            "apk" -> "application/vnd.android.package-archive"
                            "zip" -> "application/zip"
                            "txt", "md" -> "text/plain"
                            else -> "application/octet-stream"
                        }
                        val result = c.uploadAsset(uploadUrl, filePath2, assetName, contentType)
                        "repo=$repo tag=$tag 上传结果: $result"
                    }
                    "download" -> {
                        val tag = a.str("tag").ifBlank { return@tool "action=download 需要 tag" }
                        val assetName = a.str("asset_name").ifBlank { return@tool "action=download 需要 asset_name" }
                        val rel = c.call("GET", c.path("repos", repo, "releases", "tags", tag))
                        if (!rel.ok) return@tool rel.body
                        val asset = rel.json.arr("assets").firstOrNull { it.obj()?.str("name") == assetName }?.obj()
                            ?: return@tool "资产 $assetName 不存在；可用: ${assetsOf(rel.json.obj()).joinToString("; ").take(800)}"
                        val url = "https://api.github.com" + c.path("repos", repo, "releases", "assets", asset.str("id"))
                        c.download(url, assetName)
                    }
                    else -> UNKNOWN_ACTION
                }
            },
            tool(
                "gh_search", SEARCH_DESC,
                buildJsonObject {
                    putString("type", "必填，code|repos|issues")
                    putString("q", "搜索关键词；code 搜索会自动限定 repo（传 repo 参数时）")
                    putString("repo", "type=code 时限定仓库 owner/name")
                    putString("page", "分页")
                },
                listOf("type", "q"), client,
            ) { a, c ->
                val type = a.str("type")
                val q0 = a.str("q").ifBlank { return@tool "需要 q" }
                val repo = a.str("repo")
                val q = when (type) {
                    "code" -> if (repo.isNotBlank()) "$q0 repo:${c.parseRepo(repo)}" else q0
                    else -> q0
                }
                val path = when (type) {
                    "code" -> c.path("search", "code")
                    "repos" -> c.path("search", "repositories")
                    "issues" -> c.path("search", "issues")
                    else -> return@tool "type 必须是 code|repos|issues"
                }
                val resp = c.call("GET", path, mapOf("q" to q, "per_page" to "20", "page" to a.str("page").ifBlank { "1" }))
                if (!resp.ok) return@tool resp.body
                val o = resp.json.obj() ?: return@tool "响应解析失败"
                val total = o.str("total_count")
                val items = o.arr("items").mapNotNull { e ->
                    val i = e.obj() ?: return@mapNotNull null
                    when (type) {
                        "code" -> "${i.obj("repository")?.str("full_name")}:${i.str("path")} (sha=${i.str("sha").take(8)})"
                        "repos" -> "${i.str("full_name")} ★${i.str("stargazers_count")} ${i.str("description").take(60)}"
                        else -> "${i.obj("repository")?.str("full_name") ?: ""} #${i.str("number")} [${i.str("state")}] ${i.str("title").take(70)}"
                    }
                }
                "搜索 \"$q\" 共 $total 条(显示 ${items.size}):\n${items.joinToString("\n").take(5500)}"
            },
            tool(
                "gh_push", PUSH_DESC,
                buildJsonObject {
                    putString("repo", "必填，owner/name")
                    putString("branch", "必填，目标分支")
                    putString("base_sha", "必填，当前分支 head sha（从 gh_branch(action=list) 或 gh_file 获取），不匹配时拒绝提交")
                    putString("message", "必填，提交说明")
                    put("files", buildJsonObject {
                        put("type", "array")
                        put("description", "文件数组，每项 {path: 仓库内相对路径, content} 或 {path, content_from_workspace}（二选一，后者从工作区读文件，适合大文件）")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("path", buildJsonObject { put("type", "string") })
                                put("content", buildJsonObject { put("type", "string") })
                                put("content_from_workspace", buildJsonObject { put("type", "string") })
                            })
                            putJsonArray("required") { add("path") }
                        })
                    })
                },
                listOf("repo", "branch", "base_sha", "message", "files"), client,
            ) { a, c ->
                val repo = c.parseRepo(a.str("repo"))
                val branch = a.str("branch").ifBlank { return@tool "branch 必填" }
                val baseSha = a.str("base_sha").ifBlank { return@tool "base_sha 必填（防覆盖校验）" }
                val message = a.str("message").ifBlank { return@tool "message 必填" }
                val files = a.jsonObject?.get("files")?.jsonArray ?: return@tool "files 必须是数组 [{path, content} 或 {path, content_from_workspace}]"
                if (files.isEmpty()) return@tool "files 为空"
                val head = c.call("GET", c.path("repos", repo, "git", "ref", "heads", branch))
                if (!head.ok) return@tool head.body
                val remoteSha = head.json.obj()?.obj("object")?.str("sha").orEmpty()
                if (remoteSha != baseSha) {
                    return@tool "base_sha 不匹配：远端 head=$remoteSha，你提交的 base_sha=$baseSha，未提交。请重新读取最新状态后再试"
                }
                val resolvedFiles = mutableListOf<Pair<String, String>>()
                for (f in files) {
                    val fo = f.jsonObject ?: return@tool "files 每项必须是对象 {path, content} 或 {path, content_from_workspace}"
                    val path = when (val el = fo["path"]) {
                        is kotlinx.serialization.json.JsonPrimitive ->
                            if (el.isString) el.content else return@tool "文件 path 必须是字符串"
                        else -> return@tool "files 每项需要字符串 path"
                    }
                    if (path.isBlank() || path.contains("..") || path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
                        return@tool "文件路径非法：$path（需为仓库内相对路径）"
                    }
                    val inline = when (val el = fo["content"]) {
                        null, kotlinx.serialization.json.JsonNull -> null
                        is kotlinx.serialization.json.JsonPrimitive ->
                            if (el.isString) el.content else return@tool "文件 $path 的 content 必须是字符串"
                        else -> return@tool "文件 $path 的 content 必须是字符串"
                    }
                    val wsPath = when (val el = fo["content_from_workspace"]) {
                        null, kotlinx.serialization.json.JsonNull -> null
                        is kotlinx.serialization.json.JsonPrimitive ->
                            if (el.isString) el.content else return@tool "文件 $path 的 content_from_workspace 必须是字符串"
                        else -> return@tool "文件 $path 的 content_from_workspace 必须是字符串"
                    }
                    if ((inline == null) == (wsPath == null)) {
                        return@tool "文件 $path 的 content 与 content_from_workspace 必须二选一"
                    }
                    val content = if (inline != null) {
                        inline
                    } else {
                        val wf = resolveWorkspaceFile(c, wsPath!!)
                            ?: return@tool "工作区文件不存在: $wsPath"
                        if (wf.length() > 10L * 1024 * 1024) return@tool "工作区文件 $wsPath 超过 10MB 限制，未提交"
                        val bytes = wf.readBytes()
                        if (bytes.size > 10 * 1024 * 1024) return@tool "工作区文件 $wsPath 超过 10MB 限制，未提交"
                        if (bytes.contains(0.toByte())) return@tool "工作区文件 $wsPath 是二进制，gh_push 只支持 UTF-8 文本"
                        val decoder = Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                            .getOrElse { return@tool "工作区文件 $wsPath 不是合法 UTF-8 文本" }
                    }
                    if (content.toByteArray().size > 10 * 1024 * 1024) return@tool "文件 $path 超过单文件 10MB 限制，未提交"
                    resolvedFiles.add(path to content)
                }
                if (resolvedFiles.isEmpty()) return@tool "files 里没有有效文件"
                val blobShas = mutableListOf<Pair<String, String>>()
                for ((path, content) in resolvedFiles) {
                    val blob = c.call("POST", c.path("repos", repo, "git", "blobs"), body = buildJsonObject {
                        put("content", Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8)))
                        put("encoding", "base64")
                    })
                    if (!blob.ok) return@tool "blob 创建失败: $path ${blob.body.take(120)}"
                    val blobSha = blob.json.obj()?.str("sha") ?: return@tool "blob 创建失败: $path"
                    blobShas.add(path to blobSha)
                }
                if (blobShas.isEmpty()) return@tool "files 里没有有效文件（path/content 缺失或路径非法）"
                val treeItems = buildJsonArray {
                    blobShas.forEach { (p, sha) ->
                        add(buildJsonObject {
                            put("path", p)
                            put("mode", "100644")
                            put("type", "blob")
                            put("sha", sha)
                        })
                    }
                }
                val baseTree = c.call("GET", c.path("repos", repo, "git", "trees", baseSha))
                if (!baseTree.ok) return@tool baseTree.body
                val baseTreeSha = baseTree.json.obj()?.str("sha") ?: baseSha
                val newTree = c.call("POST", c.path("repos", repo, "git", "trees"), body = buildJsonObject {
                    put("base_tree", baseTreeSha)
                    put("tree", treeItems)
                })
                if (!newTree.ok) return@tool newTree.body
                val treeSha = newTree.json.obj()?.str("sha") ?: return@tool "tree 创建失败"
                val commit = c.call("POST", c.path("repos", repo, "git", "commits"), body = buildJsonObject {
                    put("message", message)
                    put("tree", treeSha)
                    putJsonArray("parents") { add(baseSha) }
                })
                if (!commit.ok) return@tool commit.body
                val newSha = commit.json.obj()?.str("sha") ?: return@tool "commit 创建失败"
                val update = c.call("PATCH", c.path("repos", repo, "git", "refs", "heads", branch), body = buildJsonObject {
                    put("sha", newSha)
                    put("force", false)
                })
                if (!update.ok) return@tool update.body
                "repo=$repo@$branch 已提交 ${blobShas.size} 个文件 commit=${newSha.take(8)}；next: 触发构建用 gh_actions(action=dispatch)"
            },
        )
    }

    // ===== 内部辅助 =====

    private const val UNKNOWN_ACTION = "未知 action；见工具描述里的 action 枚举"
    private const val WHOAMI_DESC =
        "查看当前登录的 GitHub 账号。无需参数。"
    private const val REPOS_DESC =
        "列出账号或组织的仓库（名称、可见性、默认分支），用于确定后续操作的 repo 参数。"
    private const val BRANCH_DESC =
        "分支与 tag 管理：list 列出全部分支与 tag（含 head sha，可直接用作 gh_push 的 base_sha）；create 新建分支；delete 删除分支或 tag（需 confirm）。"
    private const val COMMITS_DESC =
        "提交历史（list）、单次提交的变更文件（get）、两个分支/提交的整体对比（compare，含完整 patch 落盘与单文件 path 过滤）。"
    private const val FILE_DESC =
        "仓库单文件操作：read（支持 offset/limit 按行续读，返回 sha 与 next_offset）、write（乐观锁，冲突返回远端 sha）、delete（需 confirm）、copy（跨仓库搬运，上限 1MB）。"
    private const val ISSUES_DESC =
        "Issue 全套：list/get/create/update（支持重开、labels、assignees）/comment/close。"
    private const val PULLS_DESC =
        "Pull Request 全套：list/get（含 head sha、mergeable_state、变更文件）/create/update/merge（需 head_sha 与 confirm）/close。"
    private const val ACTIONS_DESC =
        "GitHub Actions：list 构建列表；get 单次构建的 job/失败步骤/artifacts（wait_seconds 内建等待，禁止循环调用）；errors 提取编译错误并落盘完整日志；dispatch 触发（confirm）；cancel（confirm）；rerun；download_artifact 下载产物到工作区。"
    private const val RELEASES_DESC =
        "Release 管理：list/get/create/update/delete（confirm，提示 tag 仍存在）/upload（工作区文件上传为资产，支持 APK）/download（资产下载到工作区并返回 sha256）。"
    private const val SEARCH_DESC =
        "GitHub 搜索：code（自动限定 repo）/repos/issues，返回前 20 条摘要。"
    private const val PUSH_DESC =
        "一次提交多个文件到指定分支：base_sha 必须与远端 head 一致（防覆盖），冲突时返回远端最新 head 与提示；files 项支持 content 或 content_from_workspace（从工作区读，适合大文件），一次提交只有一个 commit。"


    private fun resolveWorkspaceFile(client: GithubClient, path: String): File? {
        val root = File(client.workDir()).canonicalFile
        val p = File(path)
        val f = if (p.isAbsolute) p else File(root, path)
        val canon = runCatching { f.canonicalFile }.getOrElse { return null }
        if (!canon.isFile) return null
        val trusted = canon.absolutePath.startsWith(root.absolutePath + File.separator) ||
            canon.absolutePath.startsWith("/storage/emulated/0/RikkaHub/")
        return if (trusted) canon else null
    }

    private fun renderRepos(resp: GithubResponse, page: String, client: GithubClient): String {
        val items = resp.json.arr().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            "${o.str("full_name")} [${o.str("private").let { if (it == "true") "私有" else "公开" }}] 默认分支=${o.str("default_branch")}"
        }
        val next = client.nextPage(resp.headers)
        return "仓库(${items.size}):\n${items.joinToString("\n").take(5500)}\nnext: ${if (next != null) "page=$next" else "已是最后一页"}"
    }

    /** 统一构建工具：参数校验失败返回单行中文；输出 compact + next 保留 + 限流提醒。 */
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
                val missing = required.filter { parsed.get(it)?.let { e -> e is kotlinx.serialization.json.JsonNull } ?: true }
                val result = try {
                    if (missing.isNotEmpty()) {
                        "$name 缺少必填参数: ${missing.joinToString(", ")}"
                    } else {
                        finish(client, handler(parsed, client), name)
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

    private fun finish(client: GithubClient, raw: String, name: String): String {
        val lines = raw.lines()
        val next = lines.filter { it.trimStart().startsWith("next:") }.joinToString("\n")
        val body = lines.filterNot { it.trimStart().startsWith("next:") }.joinToString("\n")
        val out = client.compact(body.ifBlank { "(无输出)" })
        return (if (next.isNotEmpty()) "$out\n$next" else out).replaceLoneSurrogates()
    }
}

// ===== JSON 读取扩展（容错） =====

internal fun JsonElement?.str(key: String): String = runCatching {
    this?.jsonObject?.get(key)?.jsonPrimitive?.content.orEmpty()
}.getOrDefault("")

internal fun JsonElement?.arr(key: String? = null): List<JsonElement> = runCatching {
    if (key != null) this?.jsonObject?.get(key)?.jsonArray?.toList() ?: emptyList()
    else this?.jsonArray?.toList() ?: emptyList()
}.getOrDefault(emptyList())

internal fun JsonElement?.obj(key: String? = null): JsonObject? = runCatching {
    if (key != null) this?.jsonObject?.get(key)?.jsonObject
    else this?.jsonObject
}.getOrNull()

private fun kotlinx.serialization.json.JsonObjectBuilder.putString(key: String, description: String) {
    put(key, buildJsonObject {
        put("type", "string")
        put("description", description)
    })
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putEnum(key: String, values: List<String>, description: String) {
    put(key, buildJsonObject {
        put("type", "string")
        put("description", description)
        putJsonArray("enum") { values.forEach { add(it) } }
    })
}
