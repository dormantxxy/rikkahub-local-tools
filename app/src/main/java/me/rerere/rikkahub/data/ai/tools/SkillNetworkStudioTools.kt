package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.skills.ExpertSkillMarketMeta
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillValidator
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal const val MAX_SKILL_PACKAGE_BYTES = 20L * 1024 * 1024
private const val MAX_SKILL_MD_TEXT_BYTES = 512 * 1024
private const val MAX_GH_FILES = 200
private const val MAX_GH_SINGLE_FILE = 5L * 1024 * 1024
private const val MAX_CONTENT_FILES = 100

/** zip 打包与读取的纯内存工具（限大小、防路径穿越、输出根目录直接含 SKILL.md） */
internal object StudioZip {
    private val META_FILE = ".market.json"
    private const val MAX_ZIP_ENTRIES = 2000

    fun normalizeRelativePath(raw: String): String? {
        var p = raw.trim().replace('\\', '/')
        while (p.startsWith("./")) p = p.removePrefix("./")
        if (p.isEmpty() || p.startsWith("/")) return null
        val segs = p.split('/')
        if (segs.any { it == ".." || it.isEmpty() }) return null
        p = segs.joinToString("/")
        return p.ifEmpty { null }
    }

    fun packFiles(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((rawPath, bytes) in files) {
                val path = normalizeRelativePath(rawPath) ?: continue
                if (path == META_FILE) continue
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** 读取 zip 内普通文件；流式边读边检查条目数/总大小，过滤 .git/.staging/垃圾目录 */
    fun readZipEntries(zipBytes: ByteArray): Result<Map<String, ByteArray>> = runCatching {
        val result = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val rawName = entry.name.replace('\\', '/')
                if (entry.isDirectory) { zip.closeEntry(); continue }
                val clean = normalizeRelativePath(rawName)
                if (clean == null || clean.startsWith("__MACOSX/") || clean.endsWith(".DS_Store")) {
                    zip.closeEntry(); continue
                }
                val segs = clean.split('/')
                if (segs.any { it.startsWith(".staging") || it == ".git" }) {
                    zip.closeEntry(); continue
                }
                if (result.size >= MAX_ZIP_ENTRIES) throw IOException("zip 条目过多（超过 $MAX_ZIP_ENTRIES）")
                val entrySize = entry.size
                if (entrySize in 1..MAX_SKILL_PACKAGE_BYTES && total + entrySize > 40L * 1024 * 1024) {
                    throw IOException("zip 解压总内容超过 40MB")
                }
                val out = ByteArrayOutputStream()
                val tmp = ByteArray(16 * 1024)
                while (true) {
                    val r = zip.read(tmp)
                    if (r < 0) break
                    out.write(tmp, 0, r)
                    total += r
                    if (total > 40L * 1024 * 1024) throw IOException("zip 解压内容过大（超过 40MB）")
                    if (out.size() > MAX_SKILL_PACKAGE_BYTES) throw IOException("单个文件过大：$clean")
                }
                result[clean] = out.toByteArray()
                zip.closeEntry()
            }
        }
        result
    }

    /**
     * 把任意来源的 zip 规整为「SKILL.md 在根目录」的标准技能 zip。
     * 支持显式 subpath 按目录路径后缀匹配（兼容 GitHub zip 的顶层 repo-branch/ 包裹目录）；多个候选时返回真实候选目录列表。
     */
    fun buildNormalizedSkillZip(
        zipBytes: ByteArray,
        subpath: String?,
    ): Result<ByteArray> = runCatching {
        val all = readZipEntries(zipBytes).getOrThrow()
        if (all.isEmpty()) throw IOException("压缩包为空或不含有效文件")

        // 收集所有含 SKILL.md 的目录前缀（"" 表示 zip 根目录）
        val skillDirs = all.keys.filter { it == "SKILL.md" || it.endsWith("/SKILL.md") }
            .map { if (it == "SKILL.md") "" else it.substringBeforeLast('/') }
            .distinct()
            .sortedBy { it.count { c -> c == '/' } }

        if (skillDirs.isEmpty()) throw IOException("压缩包里找不到 SKILL.md 文件")

        val explicit = subpath?.trim().orEmpty().trim('/').let { it.removePrefix("./").trim('/') }
        val chosenDir: String = if (explicit.isNotEmpty()) {
            // 后缀分段匹配：支持顶层包裹目录（如 repo-main/skills/foo 匹配 skills/foo）
            val matches = skillDirs.filter { dir ->
                dir == explicit || dir.endsWith("/$explicit")
            }
            when {
                matches.size == 1 -> matches.first()
                matches.isEmpty() -> throw IOException(
                    "压缩包内找不到目录「$explicit」。包内可安装技能目录：" +
                        skillDirs.take(10).map { it.ifEmpty { "(根目录)" } }.joinToString("、")
                )
                else -> throw IOException(
                    "「$explicit」匹配到多个技能目录：${matches.joinToString("、")}，请传更完整的 subpath"
                )
            }
        } else {
            val minDepth = skillDirs.minOf { it.count { c -> c == '/' } }
            val top = skillDirs.filter { it.count { c -> c == '/' } == minDepth }
            if (top.size > 1) {
                throw IOException("压缩包里有多个技能目录：${top.map { it.ifEmpty { "(根目录)" } }.joinToString("、")}，请用 subpath 参数指定要安装的那一个")
            }
            top.first()
        }

        val prefix = if (chosenDir.isEmpty()) "" else "$chosenDir/"
        val selected = LinkedHashMap<String, ByteArray>()
        for ((k, v) in all) {
            if (k.startsWith(prefix)) {
                val rel = k.removePrefix(prefix)
                if (rel.isNotEmpty() && rel != META_FILE) selected[rel] = v
            }
        }
        val mdBytes = selected["SKILL.md"] ?: throw IOException("所选目录下没有 SKILL.md 文件")
        val md = decodeUtf8Strict(mdBytes) ?: throw IOException("SKILL.md 不是合法 UTF-8 文本")
        SkillValidator.validate(md).getOrThrow()
        packFiles(selected)
    }

    fun decodeUtf8Strict(bytes: ByteArray): String? = runCatching {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    fun sha256Hex16(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
}

internal fun buildSkillNetworkStudioTools(
    skillManager: SkillManager,
    httpClient: OkHttpClient,
    settingsStore: SettingsStore,
    workDirProvider: () -> String?,
): List<Tool> {
    val downloader = SkillUrlDownloader(httpClient)
    return listOf(
        installSkillFromUrlTool(downloader, skillManager, settingsStore),
        installSkillFromPathTool(skillManager, settingsStore, workDirProvider),
        createSkillFromContentTool(skillManager, settingsStore),
    )
}

/** 给安装工具复用的「安装 zip + 可选 assign_to 绑定」收尾逻辑 */
internal suspend fun installSkillZipWithAssign(
    skillManager: SkillManager,
    settingsStore: SettingsStore,
    zipBytes: ByteArray,
    meta: ExpertSkillMarketMeta,
    assignTo: List<String>?,
    extraResult: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
): List<me.rerere.ai.ui.UIMessagePart> {
    val targetIds: List<kotlin.uuid.Uuid>? = if (!assignTo.isNullOrEmpty()) {
        settingsStore.awaitLoaded()
        val (ids, errParts) = StudioCommon.resolveAssignTargets(settingsStore.settingsFlow.value, assignTo)
        if (ids == null) return errParts ?: StudioCommon.fail("ASSIGN_TARGET_INVALID", "assign_to 目标无效")
        ids
    } else null

    val result = withContext(Dispatchers.IO) { skillManager.installExpertSkill(zipBytes, meta) }
    if (result.isFailure && result.exceptionOrNull() is CancellationException) throw CancellationException("已取消")
    val installedName = result.getOrElse { err ->
        return StudioCommon.fail("INSTALL_FAILED", "安装技能失败：${err.message ?: err.javaClass.simpleName}")
    }
    var assignedNames: List<String> = emptyList()
    var assignWarning: String? = null
    if (!targetIds.isNullOrEmpty()) {
        try {
            settingsStore.update { s ->
                val (next, names) = StudioCommon.assignSkillToExperts(s, targetIds, installedName)
                assignedNames = names
                next
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            assignWarning = "技能已安装成功，但写入专家勾选异常：${e.message}；可用 update_expert 补充勾选"
        }
    }
    return StudioCommon.ok {
        put("installed_name", installedName)
        putJsonArray("assigned_experts") { assignedNames.forEach { add(it) } }
        if (assignWarning != null) put("assign_warning", assignWarning)
        extraResult()
        put("note", "已加入专家技能已安装列表（与技能市场手动安装效果一致）")
    }
}

private fun installSkillFromUrlTool(
    downloader: SkillUrlDownloader,
    skillManager: SkillManager,
    settingsStore: SettingsStore,
): Tool = StudioCommon.studioTool(
    name = "install_skill_from_url",
    description = "从网络链接安装技能到专家技能库（支持 zip 压缩包直链、GitHub 目录链接 github.com/.../tree/...、GitHub blob 文件链接或直接指向 SKILL.md 的链接）。GitHub 目录会连同其中的脚本和附属文件一起完整安装；GitHub 单个 SKILL.md 链接默认也自动带上同目录附属文件（可用 include_siblings=false 关闭）。",
    required = listOf("url"),
    props = {
        put("url", StudioCommon.prop("string", "技能包 zip 链接、GitHub 目录链接，或 SKILL.md / GitHub blob 链接"))
        put("subpath", StudioCommon.prop("string", "可选：压缩包内或仓库中的技能子目录（如 skills/my-skill），多技能目录时指定"))
        put("ref", StudioCommon.prop("string", "可选：GitHub 分支/tag/commit（分支名含斜杠难识别时建议显式指定；与 URL 路径前缀不一致时需同时传 subpath）"))
        put("include_siblings", StudioCommon.prop("boolean", "仅对单个 SKILL.md 链接有效：是否自动带上同目录其它文件，默认 true"))
        put("display_name", StudioCommon.prop("string", "可选：安装列表里显示的友好名称"))
        put("description", StudioCommon.prop("string", "可选：安装列表显示的一句话简介"))
        put("domain", StudioCommon.prop("string", "可选：领域标签"))
        put("assign_to", StudioCommon.propStringArray("可选：安装后自动把该技能勾选给这些专家（填专家名称数组）"))
    },
) { args ->
    val (urlRaw, uErr) = StudioCommon.stringField(args, "url"); if (uErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", uErr)
    var url = urlRaw.orEmpty().trim()
    if (url.isEmpty()) return@studioTool StudioCommon.fail("FIELD_INVALID", "url 不能为空")
    val (subpath, spErr) = StudioCommon.stringField(args, "subpath"); if (spErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", spErr)
    val (ref, rErr) = StudioCommon.stringField(args, "ref"); if (rErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", rErr)
    val (includeSiblings, incErr) = StudioCommon.boolField(args, "include_siblings", default = true); if (incErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", incErr)
    val (displayName, dnErr) = StudioCommon.stringField(args, "display_name"); if (dnErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dnErr)
    val (desc, dErr) = StudioCommon.stringField(args, "description"); if (dErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dErr)
    val (domain, dmErr) = StudioCommon.stringField(args, "domain"); if (dmErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dmErr)
    val (assignTo, aErr) = StudioCommon.stringArrayField(args, "assign_to"); if (aErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", aErr)

    try {
        val uri = URI(url)
        val segs = uri.path.orEmpty().trim('/').split('/').filter { it.isNotEmpty() }
        val isGithubTree = uri.host?.equals("github.com", ignoreCase = true) == true && segs.getOrNull(2) == "tree"

        // GitHub blob 链接转换成 raw 文件链接后走单文件流程
        if (uri.host?.equals("github.com", ignoreCase = true) == true && segs.getOrNull(2) == "blob") {
            if (segs.size < 4) return@studioTool StudioCommon.fail("URL_INVALID", "GitHub blob 链接格式不完整")
            url = "https://raw.githubusercontent.com/${segs[0]}/${segs[1]}/${segs.drop(3).joinToString("/")}"
        }

        if (isGithubTree) {
            val gh = downloader.parseGithubUrl(url, ref, subpath)
            val zipBytes = downloader.downloadGithubDirAsZip(gh)
            val normBytes = StudioZip.buildNormalizedSkillZip(zipBytes, null).getOrElse { e ->
                return@studioTool StudioCommon.fail("ZIP_INVALID", "下载的技能目录不符合规范：${e.message}")
            }
            val entries = StudioZip.readZipEntries(normBytes).getOrDefault(emptyMap())
            val mdText = entries["SKILL.md"]?.let { StudioZip.decodeUtf8Strict(it) }.orEmpty()
            val meta = ExpertSkillMarketMeta(
                id = "web:" + StudioZip.sha256Hex16("github:${gh.owner}/${gh.repo}/${gh.subpath}"),
                name = displayName?.trim().orEmpty(),
                description = desc?.trim()?.takeIf { it.isNotEmpty() } ?: StudioZip.extractFrontmatterDescription(mdText).orEmpty(),
                domain = domain?.trim().orEmpty(),
            )
            return@studioTool installSkillZipWithAssign(skillManager, settingsStore, normBytes, meta, assignTo)
        }

        val dl = downloader.downloadBytes(url, MAX_SKILL_PACKAGE_BYTES)
        val b0 = if (dl.bytes.isNotEmpty()) dl.bytes[0].toInt() and 0xFF else -1
        val b1 = if (dl.bytes.size > 1) dl.bytes[1].toInt() and 0xFF else -1
        val isZip = (b0 == 0x50 && b1 == 0x4B) || dl.contentType?.contains("zip", ignoreCase = true) == true
        if (isZip) {
            val normBytes = StudioZip.buildNormalizedSkillZip(dl.bytes, subpath).getOrElse { e ->
                return@studioTool StudioCommon.fail("ZIP_INVALID", "技能压缩包不符合规范：${e.message}")
            }
            val normEntries = StudioZip.readZipEntries(normBytes).getOrDefault(emptyMap())
            val mdText = normEntries["SKILL.md"]?.let { StudioZip.decodeUtf8Strict(it) }.orEmpty()
            val meta = ExpertSkillMarketMeta(
                id = "web:" + StudioZip.sha256Hex16(url),
                name = displayName?.trim().orEmpty(),
                description = desc?.trim()?.takeIf { it.isNotEmpty() } ?: StudioZip.extractFrontmatterDescription(mdText).orEmpty(),
                domain = domain?.trim().orEmpty(),
            )
            return@studioTool installSkillZipWithAssign(skillManager, settingsStore, normBytes, meta, assignTo)
        }

        if (dl.bytes.size > MAX_SKILL_MD_TEXT_BYTES) return@studioTool StudioCommon.fail("TEXT_TOO_LARGE", "SKILL.md 内容过大（超过 512KB）")
        val text = StudioZip.decodeUtf8Strict(dl.bytes) ?: return@studioTool StudioCommon.fail("BAD_ENCODING", "下载内容不是合法 UTF-8 文本，也不是 zip 压缩包")

        if (includeSiblings) {
            val rawParsed = downloader.tryParseRawGithubSkillUrl(url)
            if (rawParsed != null) {
                try {
                    val zipBytes = downloader.downloadGithubDirAsZip(rawParsed)
                    val normBytes = StudioZip.buildNormalizedSkillZip(zipBytes, null).getOrThrow()
                    val meta = ExpertSkillMarketMeta(
                        id = "web:" + StudioZip.sha256Hex16("dir:${rawParsed.owner}/${rawParsed.repo}/${rawParsed.subpath}"),
                        name = displayName?.trim().orEmpty(),
                        description = desc?.trim().orEmpty(),
                        domain = domain?.trim().orEmpty(),
                    )
                    return@studioTool installSkillZipWithAssign(skillManager, settingsStore, normBytes, meta, assignTo)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // 目录抓取失败回退为只装 SKILL.md 文本
                }
            }
        }

        val name = SkillValidator.validate(text).getOrElse { err ->
            return@studioTool StudioCommon.fail("INVALID_SKILL_MD", "链接内容不是合法的 SKILL.md：${err.message}。若链接指向网页而非原文，请改用 GitHub 目录或 raw 原文链接")
        }
        val zipBytes = StudioZip.packFiles(mapOf("SKILL.md" to text.toByteArray(Charsets.UTF_8)))
        val meta = ExpertSkillMarketMeta(
            id = "web:" + StudioZip.sha256Hex16(url),
            name = displayName?.trim().orEmpty(),
            description = desc?.trim().orEmpty(),
            domain = domain?.trim().orEmpty(),
        )
        val installRes = installSkillZipWithAssign(skillManager, settingsStore, zipBytes, meta, assignTo)
        val first = installRes.firstOrNull() as? me.rerere.ai.ui.UIMessagePart.Text
        if (first != null && first.text.contains("\"ok\":true")) {
            listOf(me.rerere.ai.ui.UIMessagePart.Text(first.text.dropLast(1) + ",\"note\":\"已安装 SKILL.md（$name）；仅安装了文本本身，若依赖同目录脚本请用 GitHub 目录链接\"}"))
        } else installRes
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        StudioCommon.fail("URL_INSTALL_ERROR", "从链接安装失败：${e.message ?: e.javaClass.simpleName}", "确认链接可公开访问；若是仓库子目录请用 GitHub 目录链接或显式指定 subpath/ref")
    }
}

private fun StudioZip.extractFrontmatterDescription(md: String): String? =
    me.rerere.rikkahub.data.skills.SkillFrontmatterParser.parse(md)["description"]?.takeIf { it.isNotBlank() }

private class StudioPathException(val code: String, val reason: String) : IOException(reason)

private fun installSkillFromPathTool(
    skillManager: SkillManager,
    settingsStore: SettingsStore,
    workDirProvider: () -> String?,
): Tool = StudioCommon.studioTool(
    name = "install_skill_from_path",
    description = "安装当前工作区中已下载/准备好的技能包（zip 文件）或技能目录（含 SKILL.md 的文件夹）到专家技能库。适合先用终端/下载工具把网络技能包下载到工作区后调用；安装效果与技能市场手动安装一致。",
    required = listOf("path"),
    props = {
        put("path", StudioCommon.prop("string", "工作区内相对路径（如 downloads/foo.zip、skills/foo/）或工作区内的绝对路径"))
        put("subpath", StudioCommon.prop("string", "可选：zip 内部或目录内部具体技能子目录（一个包内有多个技能或嵌套多层目录时指定）"))
        put("display_name", StudioCommon.prop("string", "可选：安装列表显示名称"))
        put("description", StudioCommon.prop("string", "可选：简介"))
        put("assign_to", StudioCommon.propStringArray("可选：安装后自动勾选给这些专家（填专家名称数组）"))
    },
) { args ->
    val (pathRaw, pErr) = StudioCommon.stringField(args, "path"); if (pErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", pErr)
    val pathStr = pathRaw.orEmpty().trim()
    if (pathStr.isEmpty()) return@studioTool StudioCommon.fail("FIELD_INVALID", "path 不能为空")
    val (subpath, spErr) = StudioCommon.stringField(args, "subpath"); if (spErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", spErr)
    val (displayName, dnErr) = StudioCommon.stringField(args, "display_name"); if (dnErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dnErr)
    val (desc, dErr) = StudioCommon.stringField(args, "description"); if (dErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dErr)
    val (assignTo, aErr) = StudioCommon.stringArrayField(args, "assign_to"); if (aErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", aErr)

    val workDirRaw = workDirProvider()?.takeIf { it.isNotBlank() }
        ?: return@studioTool StudioCommon.fail("NO_WORKSPACE", "当前会话未启用宿主工作区目录（Rootfs/SSH 容器路径不支持直接读取）；请改用 install_skill_from_url 或 create_skill_from_content")
    val workRoot = File(workDirRaw).canonicalFile

    try {
        val zipBytes: Pair<ByteArray, ExpertSkillMarketMeta> = withContext(Dispatchers.IO) {
            val candidate = if (pathStr.startsWith("/")) File(pathStr) else File(workRoot, pathStr)
            val canonical = candidate.canonicalFile
            val rootPrefix = workRoot.path + File.separator
            if (canonical != workRoot && !canonical.path.startsWith(rootPrefix)) {
                throw StudioPathException("PATH_OUTSIDE_WORKSPACE", "path 必须在当前工作区目录内（${workRoot.absolutePath}）")
            }
            if (!canonical.exists()) {
                throw StudioPathException("PATH_NOT_FOUND", "文件或目录不存在：${canonical.absolutePath}")
            }
            val packed: ByteArray = if (canonical.isFile) {
                if (canonical.length() > MAX_SKILL_PACKAGE_BYTES) {
                    throw StudioPathException("ZIP_TOO_LARGE", "压缩包超过 20MB 限制")
                }
                StudioZip.buildNormalizedSkillZip(canonical.readBytes(), subpath).getOrElse { e ->
                    throw StudioPathException("ZIP_INVALID", "压缩包不符合技能格式：${e.message}")
                }
            } else {
                val subDir = if (!subpath.isNullOrBlank()) File(canonical, subpath.trim()) else canonical
                val subCanonical = subDir.canonicalFile
                if (!subCanonical.path.startsWith(rootPrefix) || !subCanonical.isDirectory) {
                    throw StudioPathException("PATH_INVALID", "指定的子目录不存在或超出工作区范围")
                }
                val files = LinkedHashMap<String, ByteArray>()
                var total = 0L
                val walk = subCanonical.walkTopDown()
                for (f in walk) {
                    if (!f.isFile) continue
                    val fc = f.canonicalFile
                    if (!fc.path.startsWith(subCanonical.path + File.separator)) continue // 跳过目录外符号链接
                    val rel = fc.path.removePrefix(subCanonical.path + File.separator).replace(File.separatorChar, '/')
                    if (rel.startsWith("__MACOSX/") || rel.endsWith(".DS_Store") || rel == ".market.json") continue
                    if (rel.split('/').any { it.startsWith(".staging") || it == ".git" }) continue
                    if (files.size >= 2000) throw IOException("目录文件数超过 2000，请只打包技能子目录")
                    val size = f.length()
                    if (total + size > MAX_SKILL_PACKAGE_BYTES) throw IOException("目录文件总大小超过 20MB")
                    val bytes = f.readBytes()
                    total += bytes.size
                    files[rel] = bytes
                }
                StudioZip.buildNormalizedSkillZip(StudioZip.packFiles(files), null).getOrElse { e ->
                    throw StudioPathException("DIR_INVALID", "目录不是一个有效技能：${e.message}")
                }
            }
            val meta = ExpertSkillMarketMeta(
                id = "local:" + StudioZip.sha256Hex16(canonical.absolutePath),
                name = displayName?.trim().orEmpty(),
                description = desc?.trim().orEmpty(),
                domain = "",
            )
            Pair(packed, meta)
        }
        installSkillZipWithAssign(skillManager, settingsStore, zipBytes.first, zipBytes.second, assignTo)
    } catch (e: StudioPathException) {
        StudioCommon.fail(e.code, e.reason)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        StudioCommon.fail("INSTALL_PATH_ERROR", "从路径安装失败：${e.message ?: e.javaClass.simpleName}")
    }
}

private fun createSkillFromContentTool(
    skillManager: SkillManager,
    settingsStore: SettingsStore,
): Tool = StudioCommon.studioTool(
    name = "create_skill_from_content",
    description = "直接把 SKILL.md 完整文本（以及可选的附属文本文件）安装为专家技能，进入已安装列表；同名技能会被覆盖更新。适合你已经读到 SKILL.md 内容或自己编写了技能时使用。",
    required = listOf("skill_md"),
    props = {
        put("skill_md", StudioCommon.prop("string", "完整 SKILL.md 文本（需含 frontmatter 的 name 与 description）"))
        put("files", StudioCommon.propFiles("可选：附属文本文件列表，每项 {path, content}；不要重复放 SKILL.md"))
        put("display_name", StudioCommon.prop("string", "可选：安装列表显示名称"))
        put("description", StudioCommon.prop("string", "可选：简介"))
        put("domain", StudioCommon.prop("string", "可选：领域标签"))
        put("assign_to", StudioCommon.propStringArray("可选：安装后自动勾选给这些专家（填专家名称数组）"))
    },
) { args ->
    val (skillMd, mErr) = StudioCommon.stringField(args, "skill_md"); if (mErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", mErr)
    val md = skillMd.orEmpty()
    if (md.isBlank()) return@studioTool StudioCommon.fail("FIELD_INVALID", "skill_md 不能为空")
    val skillName = SkillValidator.validate(md).getOrElse { err ->
        return@studioTool StudioCommon.fail("INVALID_SKILL_MD", "SKILL.md 校验未通过：${err.message}")
    }
    val (displayName, dnErr) = StudioCommon.stringField(args, "display_name"); if (dnErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dnErr)
    val (desc, dErr) = StudioCommon.stringField(args, "description"); if (dErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dErr)
    val (domain, dmErr) = StudioCommon.stringField(args, "domain"); if (dmErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dmErr)
    val (assignTo, aErr) = StudioCommon.stringArrayField(args, "assign_to"); if (aErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", aErr)

    val filesMap = LinkedHashMap<String, ByteArray>()
    filesMap["SKILL.md"] = md.toByteArray(Charsets.UTF_8)
    val filesEl = args["files"]
    if (filesEl != null && filesEl !is kotlinx.serialization.json.JsonNull) {
        val arr = filesEl as? kotlinx.serialization.json.JsonArray ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "files 必须是数组")
        if (arr.size > MAX_CONTENT_FILES) return@studioTool StudioCommon.fail("FIELD_INVALID", "附属文件最多 $MAX_CONTENT_FILES 个")
        var totalBytes = md.length
        for (item in arr) {
            val obj = item as? kotlinx.serialization.json.JsonObject ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "files 每项必须是 {path, content} 对象")
            val p = (obj["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "files 每项需要字符串 path")
            val c = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "文件 $p 缺少字符串 content")
            val cleanPath = StudioZip.normalizeRelativePath(p) ?: return@studioTool StudioCommon.fail("INVALID_PATH", "非法文件路径: $p")
            if (cleanPath == "SKILL.md" || cleanPath == ".market.json") return@studioTool StudioCommon.fail("CONFLICTING_FILES", "files 中不能包含 SKILL.md 或 .market.json：$cleanPath")
            if (cleanPath in filesMap) return@studioTool StudioCommon.fail("CONFLICTING_FILES", "附属文件路径重复: $cleanPath")
            val b = c.toByteArray(Charsets.UTF_8)
            totalBytes += b.size
            if (totalBytes > 10L * 1024 * 1024) return@studioTool StudioCommon.fail("PACKAGE_TOO_LARGE", "文本内容总量超过 10MB 限制")
            filesMap[cleanPath] = b
        }
    }
    val zipBytes = StudioZip.packFiles(filesMap)
    val meta = ExpertSkillMarketMeta(
        id = "local:" + skillName,
        name = displayName?.trim().orEmpty(),
        description = desc?.trim().orEmpty(),
        domain = domain?.trim().orEmpty(),
    )
    installSkillZipWithAssign(skillManager, settingsStore, zipBytes, meta, assignTo)
}

/** 防 SSRF 的通用 HTTP 下载器与 GitHub 目录抓取器（一律不带 Authorization，避免泄露用户 token） */
internal class SkillUrlDownloader(httpClient: OkHttpClient) {
    /**
     * 自定义 Dns：在 OkHttp 真正建立连接时做一次解析+内网拦截，把验证过的 InetAddress 直接交给连接使用，
     * 消除「先 getAllByName 校验、OkHttp 再解析一次」的 DNS Rebinding TOCTOU 窗口。
     */
    private val validatedDns = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname.equals("localhost", ignoreCase = true) || hostname.endsWith(".local", ignoreCase = true)) {
                throw java.net.UnknownHostException("拒绝访问本地主机名: $hostname")
            }
            val addrs = InetAddress.getAllByName(hostname)
            val clean = addrs.filterNot { isPrivateOrLocalAddress(it) }
            if (clean.isEmpty() || clean.size != addrs.size) {
                throw java.net.UnknownHostException("域名解析到内网/受限地址，已被安全策略拦截: $hostname")
            }
            return clean
        }
    }

    private val client: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .followRedirects(false)
        .dns(validatedDns)
        .build()

    private val apiClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .dns(validatedDns)
        .build()

    data class GithubDirRef(
        val owner: String,
        val repo: String,
        val subpath: String,
        val refSha: String,
    )

    data class DownloadResult(val bytes: ByteArray, val contentType: String?)

    private sealed interface FetchOutcome {
        data class Redirect(val location: String) : FetchOutcome
        data class Ok(val result: DownloadResult) : FetchOutcome
    }

    private fun isPrivateOrLocalAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return true
        val raw = addr.address
        if (raw.size == 4) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            if (b0 == 0) return true // 0.0.0.0/8
            if (b0 == 100 && b1 in 64..127) return true // CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true // benchmarking 198.18/15
        }
        if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xFF
            if (b0 == 0xFC || b0 == 0xFD) return true // IPv6 ULA
        }
        return false
    }

    private fun checkUrlSyntax(url: String) {
        val uri = runCatching { URI(url) }.getOrNull() ?: throw IOException("非法 URL: $url")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") throw IOException("只允许 http/https 链接")
        if (uri.userInfo != null) throw IOException("URL 不允许携带用户名密码")
        if (uri.host.isNullOrBlank()) throw IOException("URL 缺少主机名")
    }

    suspend fun downloadBytes(url: String, maxBytes: Long): DownloadResult {
        var current = url
        var redirectsLeft = 3
        while (true) {
            checkUrlSyntax(current)
            val outcome = withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(current)
                    .header("User-Agent", "RikkaHub")
                    .header("Accept", "*/*")
                    .build()
                val call = client.newCall(request)
                val job = currentCoroutineContext()[kotlinx.coroutines.Job]
                val handle = job?.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
                try {
                    call.execute().use { resp ->
                        val code = resp.code
                        if (code in listOf(301, 302, 303, 307, 308)) {
                            val loc = resp.header("Location") ?: throw IOException("重定向缺少 Location")
                            return@withContext FetchOutcome.Redirect(loc)
                        }
                        if (code !in 200..299) throw IOException("HTTP $code")
                        val body = resp.body ?: throw IOException("空响应体")
                        val cl = body.contentLength()
                        if (cl > maxBytes) throw IOException("下载文件超过大小限制（${maxBytes / 1024 / 1024}MB）")
                        val ct = resp.header("Content-Type").orEmpty()
                        val out = ByteArrayOutputStream()
                        body.byteStream().use { input ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (!currentCoroutineContext().isActive) throw CancellationException("下载已取消")
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() > maxBytes) throw IOException("下载文件超过大小限制（${maxBytes / 1024 / 1024}MB）")
                            }
                        }
                        return@withContext FetchOutcome.Ok(DownloadResult(out.toByteArray(), ct.ifBlank { null }))
                    }
                } finally {
                    handle?.dispose()
                }
            }
            when (outcome) {
                is FetchOutcome.Redirect -> {
                    if (redirectsLeft <= 0) throw IOException("重定向次数过多（超过 3 次）")
                    current = URI(current).resolve(outcome.location).toString()
                    redirectsLeft--
                }
                is FetchOutcome.Ok -> return outcome.result
            }
        }
    }

    /** 请求 GitHub 官方 API（JSON），带协程取消钩子 */
    private suspend fun apiGetJson(url: String): Pair<Int, String> {
        checkUrlSyntax(url)
        return withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "RikkaHub")
                .header("Accept", "application/vnd.github+json")
                .build()
            val call = apiClient.newCall(request)
            val job = currentCoroutineContext()[kotlinx.coroutines.Job]
            val handle = job?.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
            try {
                call.execute().use { resp ->
                    resp.code to resp.body?.string().orEmpty()
                }
            } finally {
                handle?.dispose()
            }
        }
    }

    private suspend fun commitShaOf(owner: String, repo: String, ref: String): String? {
        val url = "https://api.github.com/repos/$owner/$repo/commits/${encodeRef(ref)}"
        val (code, body) = apiGetJson(url)
        if (code != 200) return null
        val obj = runCatching { StudioCommon.json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject }.getOrNull()
            ?: return null
        return (obj["sha"] as? JsonPrimitive)?.contentOrNull
    }

    private fun encodeRef(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    suspend fun parseGithubUrl(url: String, explicitRef: String?, explicitSubpath: String?): GithubDirRef {
        val uri = URI(url)
        val segs = uri.path.orEmpty().trim('/').split('/').filter { it.isNotEmpty() }
        require(segs.size >= 3) { "不是有效的 GitHub 链接：$url" }
        val owner = segs[0]
        val repo = segs[1].removeSuffix(".git")
        val kind = segs.getOrNull(2) ?: ""
        require(kind == "tree") { "请提供 GitHub 目录链接（形如 https://github.com/owner/repo/tree/分支/子目录）；当前链接第 3 段是 $kind" }
        val rest = segs.drop(3)
        val expSub = explicitSubpath?.trim().orEmpty().trim('/')
        val expRef = explicitRef?.trim().orEmpty()

        if (expRef.isNotEmpty()) {
            val sha = commitShaOf(owner, repo, expRef) ?: throw IOException("找不到分支/commit：$expRef")
            val restStr = rest.joinToString("/")
            val sub = when {
                expSub.isNotEmpty() -> expSub
                restStr == expRef -> ""
                restStr.startsWith("$expRef/") -> restStr.removePrefix("$expRef/")
                else -> throw IOException("URL 中的路径（$restStr）与显式 ref（$expRef）对不上；请同时用 subpath 参数指定技能目录")
            }
            return GithubDirRef(owner, repo, sub, sha)
        }

        for (k in rest.size downTo 1) {
            val candidateRef = rest.take(k).joinToString("/")
            val sha = commitShaOf(owner, repo, candidateRef)
            if (sha != null) {
                val sub = if (expSub.isNotEmpty()) expSub else rest.drop(k).joinToString("/")
                return GithubDirRef(owner, repo, sub, sha)
            }
        }
        throw IOException("无法从链接识别分支名（${rest.joinToString("/")}），请用 ref 参数显式指定分支或 commit")
    }

    suspend fun tryParseRawGithubSkillUrl(url: String): GithubDirRef? {
        return try {
            val uri = URI(url)
            val host = uri.host.orEmpty()
            val rawSegs = uri.path.orEmpty().trim('/').split('/').filter { it.isNotEmpty() }
            val owner: String
            val repo: String
            val afterRepo: List<String>
            when {
                host.equals("raw.githubusercontent.com", ignoreCase = true) && rawSegs.size >= 4 && rawSegs.last() == "SKILL.md" -> {
                    owner = rawSegs[0]
                    repo = rawSegs[1]
                    afterRepo = rawSegs.drop(2)
                }
                host.equals("github.com", ignoreCase = true) && rawSegs.size >= 5 &&
                    (rawSegs[2] == "blob" || rawSegs[2] == "raw") && rawSegs.last() == "SKILL.md" -> {
                    owner = rawSegs[0]
                    repo = rawSegs[1]
                    afterRepo = rawSegs.drop(3)
                }
                else -> return null
            }
            for (k in (afterRepo.size - 1) downTo 1) {
                val candidateRef = afterRepo.take(k).joinToString("/")
                val sha = commitShaOf(owner, repo, candidateRef) ?: continue
                val dir = afterRepo.drop(k).dropLast(1).joinToString("/")
                return GithubDirRef(owner, repo, dir, sha)
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }

    suspend fun downloadGithubDirAsZip(gh: GithubDirRef): ByteArray = withContext(Dispatchers.IO) {
        val prefix = if (gh.subpath.isNotEmpty()) gh.subpath.trim('/') + "/" else ""
        data class GhBlob(val fullPath: String, val relPath: String, val size: Long)

        // 1. 优先 git trees API（一次请求只耗 1 次 API 配额）
        val treeUrl = "https://api.github.com/repos/${gh.owner}/${gh.repo}/git/trees/${gh.refSha}?recursive=1"
        val (treeCode, treeBody) = apiGetJson(treeUrl)
        var blobs: List<GhBlob> = emptyList()
        var truncated = false
        if (treeCode == 200) {
            val obj = runCatching { StudioCommon.json.parseToJsonElement(treeBody) as? kotlinx.serialization.json.JsonObject }.getOrNull()
            val arr = obj?.get("tree") as? kotlinx.serialization.json.JsonArray
            if (arr != null) {
                truncated = (obj?.get("truncated") as? JsonPrimitive)?.contentOrNull == "true"
                blobs = arr.mapNotNull { el ->
                    val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                    if ((o["type"] as? JsonPrimitive)?.contentOrNull != "blob") return@mapNotNull null
                    val full = (o["path"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    if (prefix.isNotEmpty() && !full.startsWith(prefix)) return@mapNotNull null
                    val size = (o["size"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
                    val rel = if (prefix.isNotEmpty()) full.removePrefix(prefix) else full
                    GhBlob(full, rel, size)
                }
            }
        }

        // 2. trees 不可用或 truncated 时，用 contents API 只递归目标子目录
        if (treeCode != 200 || truncated || (blobs.isEmpty() && prefix.isNotEmpty())) {
            val collected = mutableListOf<GhBlob>()
            val queue = ArrayDeque<String>()
            queue.add(gh.subpath.trim('/'))
            var dirsVisited = 0
            while (queue.isNotEmpty()) {
                if (++dirsVisited > 30) throw IOException("目录结构层级过多，请把目标技能打包成 zip 后用 zip 链接安装")
                val sub = queue.removeFirst()
                val url = "https://api.github.com/repos/${gh.owner}/${gh.repo}/contents/${encodePath(sub)}?ref=${gh.refSha}"
                val (code, body) = apiGetJson(url)
                if (code != 200) throw IOException("读取 GitHub 目录失败（HTTP $code）：$sub")
                val arr = StudioCommon.json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonArray
                    ?: throw IOException("路径不是目录：$sub（若是单个文件请直接提供 raw 链接）")
                for (el in arr) {
                    val o = el as? kotlinx.serialization.json.JsonObject ?: continue
                    val t = (o["type"] as? JsonPrimitive)?.contentOrNull
                    val p = (o["path"] as? JsonPrimitive)?.contentOrNull ?: continue
                    if (t == "dir") queue.add(p)
                    else if (t == "file") {
                        val sz = (o["size"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
                        val rel = if (prefix.isNotEmpty()) p.removePrefix(prefix) else p
                        collected.add(GhBlob(p, rel, sz))
                        if (collected.size > MAX_GH_FILES) throw IOException("目录文件过多（超过 $MAX_GH_FILES 个），建议打包 zip 下载安装")
                    }
                }
            }
            blobs = collected
        }

        blobs = blobs.filter { b ->
            val segs = b.relPath.split('/')
            segs.none { it.startsWith(".staging") || it == ".git" } && !b.relPath.startsWith("__MACOSX/")
        }
        if (blobs.isEmpty()) throw IOException("目录下没有找到文件（请确认 subpath 指向含 SKILL.md 的目录）：${gh.subpath}")
        if (!blobs.any { it.relPath == "SKILL.md" }) {
            throw IOException("目录「${gh.subpath}」下没有 SKILL.md。若是包含多个技能的父目录，请用 subpath 精确到含 SKILL.md 的那个技能目录（例如 skills/xxx）")
        }
        if (blobs.size > MAX_GH_FILES) throw IOException("目录文件过多（${blobs.size} 个，超过 $MAX_GH_FILES），建议打包 zip 后安装")
        val preSum = blobs.sumOf { it.size }
        if (preSum > MAX_SKILL_PACKAGE_BYTES) throw IOException("目录总大小预估 ${preSum / 1024 / 1024}MB 超过 20MB 上限，请只安装子目录")

        // 3. 用 raw URL 并发下载（不占 API 配额），AtomicLong 边下边累加总字节防 OOM
        val totalDownloaded = AtomicLong(0L)
        val sem = Semaphore(4)
        val results: List<Pair<String, ByteArray>> = coroutineScope {
            blobs.map { blob ->
                async {
                    val bytes = sem.withPermit {
                        downloadBytes(
                            "https://raw.githubusercontent.com/${gh.owner}/${gh.repo}/${gh.refSha}/${encodePath(blob.fullPath)}",
                            MAX_GH_SINGLE_FILE,
                        ).bytes
                    }
                    val after = totalDownloaded.addAndGet(bytes.size.toLong())
                    if (after > MAX_SKILL_PACKAGE_BYTES) throw IOException("下载文件合计超过 20MB")
                    blob.relPath to bytes
                }
            }.awaitAll()
        }
        val map = LinkedHashMap<String, ByteArray>()
        for ((rel, bytes) in results.sortedBy { it.first }) map[rel] = bytes
        StudioZip.packFiles(map)
    }
}
