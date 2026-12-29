package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.skills.ExpertSkillMarketMeta
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillValidator
import java.io.IOException

internal fun buildSkillMaintenanceStudioTools(
    skillManager: SkillManager,
    settingsStore: SettingsStore,
): List<Tool> = listOf(
    readExpertSkillTool(skillManager),
    editExpertSkillTool(skillManager, settingsStore),
    uninstallExpertSkillTool(skillManager, settingsStore),
)

/**
 * 流式按行读取文本并支持字符预算分页：
 * - 不整篇 split，避免超大文本生成上百万对象导致 OOM；
 * - 绝不丢弃半行后半截内容：若遇到超长单行，返回 next_offset（当前行）+ next_char_offset（行内字符偏移）供精确续读。
 */
private fun sliceSkillText(text: String, startLine: Int, startChar: Int, maxLines: Int, charBudget: Int = 24000): SlicePage {
    val reader = text.reader().buffered()
    val sb = StringBuilder()
    var lineIdx = 0
    var usedChars = 0
    var hasMore = false
    var nextLine = startLine
    var nextChar = startChar
    var linesCollected = 0

    reader.use { r ->
        while (true) {
            val line = r.readLine() ?: break
            val curLine = lineIdx++
            if (curLine < startLine) continue

            var pos = if (curLine == startLine) startChar else 0
            if (pos > line.length) pos = line.length

            val hasCollected = linesCollected > 0
            val separatorChars = if (hasCollected) 1 else 0
            val remainingInLine = line.length - pos

            if (hasCollected && usedChars + separatorChars + remainingInLine > charBudget) {
                nextLine = curLine
                nextChar = pos
                hasMore = true
                return SlicePage(sb.toString(), nextLine, nextChar, true, approxTotalLines(text))
            }
            val budgetLeft = (charBudget - usedChars - separatorChars).coerceAtLeast(0)
            if (remainingInLine > budgetLeft) {
                val safeLen = safeSurrogatePrefix(line, pos, budgetLeft)
                if (hasCollected) sb.append('\n')
                sb.append(line, pos, pos + safeLen)
                nextLine = curLine
                nextChar = pos + safeLen
                val probe = r.readLine()
                hasMore = (nextChar < line.length) || (probe != null)
                // 注意：若上面 probe 读到了下一行，而 nextChar < line.length 本行未读完时下一页也从本行读，不会用 probe
                return SlicePage(sb.toString(), nextLine, nextChar, hasMore, approxTotalLines(text))
            }

            if (hasCollected) sb.append('\n')
            sb.append(line, pos, line.length)
            usedChars += separatorChars + remainingInLine
            linesCollected++
            nextLine = curLine + 1
            nextChar = 0

            if (linesCollected >= maxLines) {
                hasMore = r.readLine() != null
                return SlicePage(sb.toString(), nextLine, nextChar, hasMore, approxTotalLines(text))
            }
        }
    }
    val endLine = if (nextChar == 0) lineIdx else nextLine
    return SlicePage(sb.toString(), endLine, nextChar, false, approxTotalLines(text))
}

private fun approxTotalLines(text: String): Int = text.count { it == '\n' } + 1

private data class SlicePage(
    val content: String,
    val nextLine: Int,
    val nextChar: Int,
    val hasMore: Boolean,
    val totalLinesApprox: Int,
)

private fun safeSurrogatePrefix(s: String, start: Int, count: Int): Int {
    if (count <= 0) return 0
    val end = start + count
    if (end < s.length && s[end - 1].isHighSurrogate() && s[end].isLowSurrogate()) return count - 1
    return count
}

private fun readExpertSkillTool(skillManager: SkillManager): Tool =
    StudioCommon.studioTool(
        name = "read_expert_skill",
        description = "读取已安装的专家技能内容：默认读 SKILL.md，也可读技能目录里的附属文本文件。按行分页并用 next_offset / next_char_offset 精确续读，不丢内容。",
        parallelizable = true,
        props = {
            put("name", StudioCommon.prop("string", "已安装技能的名称（目录名）"))
            put("path", StudioCommon.prop("string", "可选：技能目录内的相对文件路径，默认 SKILL.md"))
            put("offset", StudioCommon.prop("integer", "起始行下标（从 0 开始），默认 0"))
            put("char_offset", StudioCommon.prop("integer", "可选：起始行内的字符偏移（用于超长单行续读），默认 0"))
            put("limit", StudioCommon.prop("integer", "每次最多读取行数，默认 300，范围 1~1000"))
        },
    ) { args ->
        val (nameRaw, nErr) = StudioCommon.stringField(args, "name"); if (nErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", nErr)
        val name = nameRaw.orEmpty().trim()
        if (name.isEmpty()) return@studioTool StudioCommon.fail("FIELD_INVALID", "name 不能为空")
        val (pathRaw, pErr) = StudioCommon.stringField(args, "path"); if (pErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", pErr)
        val path = pathRaw?.trim().orEmpty().ifBlank { "SKILL.md" }
        val (offset, oErr) = StudioCommon.intField(args, "offset", 0); if (oErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", oErr)
        val (charOffset, coErr) = StudioCommon.intField(args, "char_offset", 0); if (coErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", coErr)
        val (limitRaw, lErr) = StudioCommon.intField(args, "limit", 300); if (lErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", lErr)
        val start = offset.coerceAtLeast(0)
        val startChar = charOffset.coerceAtLeast(0)

        val bytes = withContext(Dispatchers.IO) { skillManager.readExpertSkillFileBytes(name, path) }
            ?: return@studioTool StudioCommon.fail("SKILL_FILE_NOT_FOUND", "找不到文件：技能「$name」内路径「$path」（或路径不合法/文件过大）")
        val text = withContext(Dispatchers.IO) { StudioZip.decodeUtf8Strict(bytes) }
            ?: return@studioTool StudioCommon.fail("BINARY_FILE", "该文件是二进制或非 UTF-8 编码，不支持文本预览")
        val page = withContext(Dispatchers.IO) { sliceSkillText(text, start, startChar, limitRaw.coerceIn(1, 1000)) }
        StudioCommon.ok {
            put("name", name)
            put("path", path)
            put("total_lines_approx", page.totalLinesApprox)
            put("next_offset", page.nextLine)
            put("next_char_offset", page.nextChar)
            put("has_more", page.hasMore)
            put("content", StudioCommon.clean(page.content))
        }
    }

private fun editExpertSkillTool(skillManager: SkillManager, settingsStore: SettingsStore): Tool =
    StudioCommon.studioTool(
        name = "edit_expert_skill",
        description = "修改已安装的专家技能：替换 SKILL.md、增改附属文本文件、删除附属文件、或改名（自动把所有勾选了该技能的专家同步改为新名）。未改动的附属文件会完整保留（读取原目录失败时拒绝覆盖）。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "要修改的现有技能名称"))
            put("skill_md", StudioCommon.prop("string", "可选：新的完整 SKILL.md 文本（若同时传了 new_name，frontmatter 里的 name 必须与 new_name 一致）"))
            put("files", StudioCommon.propFiles("可选：要新增或覆盖的附属文本文件 {path, content}（不要在此传 SKILL.md）"))
            put("remove_paths", StudioCommon.propStringArray("可选：要删除的附属文件相对路径（不能删 SKILL.md）"))
            put("new_name", StudioCommon.prop("string", "可选：新技能名（改名自动同步专家勾选）"))
            put("display_name", StudioCommon.prop("string", "可选：修改安装列表显示的中文/友好名称"))
        },
    ) { args ->
        val (nameRaw, nErr) = StudioCommon.stringField(args, "name"); if (nErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", nErr)
        val oldName = nameRaw.orEmpty().trim()
        val (installedNames, existingInfo, originalFiles) = withContext(Dispatchers.IO) {
            val names = skillManager.listExpertSkills().map { it.name }
            val info = skillManager.listExpertSkillInfos().firstOrNull { it.name == oldName }
            val files = if (oldName in names) skillManager.readExpertSkillDirectory(oldName) else null
            Triple(names, info, files)
        }
        if (oldName !in installedNames || originalFiles == null) {
            return@studioTool StudioCommon.fail("SKILL_NOT_FOUND", "未安装名为「$oldName」的专家技能") {
                putJsonArray("installed_names") { installedNames.take(30).forEach { add(it) } }
            }
        }

        val (skillMdNew, mErr) = StudioCommon.stringField(args, "skill_md"); if (mErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", mErr)
        val (removePaths, rErr) = StudioCommon.stringArrayField(args, "remove_paths"); if (rErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", rErr)
        val (newNameRaw, nnErr) = StudioCommon.stringField(args, "new_name"); if (nnErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", nnErr)
        val newName = newNameRaw?.trim()?.takeIf { it.isNotEmpty() } ?: oldName
        val (displayName, dnErr) = StudioCommon.stringField(args, "display_name"); if (dnErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", dnErr)

        val filesEl = args["files"]?.takeIf { it !is JsonNull }
        if (skillMdNew == null && removePaths == null && filesEl == null && newName == oldName && displayName == null) {
            return@studioTool StudioCommon.fail("NO_FIELDS_TO_UPDATE", "没有需要修改的内容")
        }
        if (newName != oldName && newName in installedNames) {
            return@studioTool StudioCommon.fail("SKILL_NAME_CONFLICT", "目标技能名「$newName」已被其它已安装技能使用，请换名字")
        }

        val merged = LinkedHashMap<String, ByteArray>()
        merged.putAll(originalFiles)
        if (merged["SKILL.md"] == null) return@studioTool StudioCommon.fail("SKILL_CORRUPT", "原技能目录里找不到 SKILL.md")

        val removeSet = LinkedHashSet<String>()
        for (p in removePaths.orEmpty()) {
            val cp = StudioZip.normalizeRelativePath(p) ?: return@studioTool StudioCommon.fail("INVALID_PATH", "非法删除路径: $p")
            if (cp == "SKILL.md") return@studioTool StudioCommon.fail("FIELD_INVALID", "不能删除 SKILL.md（如需整体卸载请用 uninstall_expert_skill）")
            removeSet.add(cp)
        }
        for (r in removeSet) merged.remove(r)

        if (filesEl != null) {
            val arr = filesEl as? JsonArray ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "files 必须是数组")
            if (arr.size > 100) return@studioTool StudioCommon.fail("FIELD_INVALID", "单次附属文件修改最多 100 个")
            var addBytes = 0L
            for (item in arr) {
                val obj = item as? JsonObject ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "files 每项必须是 {path, content} 对象")
                val p = (obj["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "files 每项需要字符串 path")
                val c = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@studioTool StudioCommon.fail("INVALID_PARAM", "文件 $p 缺少字符串 content")
                val cp = StudioZip.normalizeRelativePath(p) ?: return@studioTool StudioCommon.fail("INVALID_PATH", "非法文件路径: $p")
                if (cp == "SKILL.md" || cp == ".market.json") return@studioTool StudioCommon.fail("CONFLICTING_FILES", "files 中不能包含 SKILL.md（请用 skill_md 参数）或 .market.json：$cp")
                if (cp in removeSet) return@studioTool StudioCommon.fail("CONFLICTING_FILES", "路径 $cp 同时出现在 files 与 remove_paths 中")
                val bytes = c.toByteArray(Charsets.UTF_8)
                addBytes += bytes.size
                if (addBytes > 10L * 1024 * 1024) return@studioTool StudioCommon.fail("PACKAGE_TOO_LARGE", "新增附属内容超过 10MB 限制")
                merged[cp] = bytes
            }
        }

        var mdText = skillMdNew ?: StudioZip.decodeUtf8Strict(merged["SKILL.md"]!!)
            ?: return@studioTool StudioCommon.fail("BAD_ENCODING", "原 SKILL.md 不是合法 UTF-8 文本")
        if (skillMdNew == null && newName != oldName) {
            // 用 YAML 解析 + 重建 frontmatter，避免引号键或特殊字符产生重复 name
            mdText = rebuildFrontmatterWithName(mdText, newName)
                ?: return@studioTool StudioCommon.fail("RENAME_AUTO_FAILED", "无法自动替换原 SKILL.md 的 frontmatter name，请显式传入新的完整 skill_md（name 设为 $newName）")
        }
        val validated = SkillValidator.validate(mdText).getOrElse { err ->
            return@studioTool StudioCommon.fail("INVALID_SKILL_MD", "修改后的 SKILL.md 校验失败：${err.message}")
        }
        if (validated != newName) {
            return@studioTool StudioCommon.fail("SKILL_NAME_MISMATCH", "SKILL.md 里 frontmatter 的 name 是「$validated」，与期望名称「$newName」不一致")
        }
        merged["SKILL.md"] = mdText.toByteArray(Charsets.UTF_8)

        // 市场来源 id 仅在不改名时保留；改名改用 local 前缀防市场卡片「已安装」错配
        val metaId = if (newName == oldName) {
            existingInfo?.marketId?.takeIf { it.isNotBlank() } ?: ("local:" + newName)
        } else "local:" + newName
        val metaName = when {
            displayName != null -> displayName.trim()
            newName != oldName -> if (existingInfo?.displayName == oldName) "" else existingInfo?.displayName.orEmpty()
            else -> existingInfo?.let { it.displayName.takeIf { n -> n.isNotBlank() && n != it.name } ?: "" } ?: ""
        }
        val fmDesc = SkillFrontmatterParser.parse(mdText)["description"].orEmpty()
        val metaDesc = fmDesc.ifBlank { existingInfo?.description.orEmpty() }
        val meta = ExpertSkillMarketMeta(id = metaId, name = metaName, description = metaDesc, domain = existingInfo?.domain.orEmpty())

        val zipBytes = withContext(Dispatchers.IO) { StudioZip.packFiles(merged) }
        try {
            val installRes = withContext(Dispatchers.IO) { skillManager.installExpertSkill(zipBytes, meta) }
            if (installRes.isFailure && installRes.exceptionOrNull() is CancellationException) throw CancellationException("已取消")
            val installedName = installRes.getOrElse { err ->
                return@studioTool StudioCommon.fail("INSTALL_FAILED", "写入修改后的技能失败：${err.message}")
            }
            if (installedName != newName) {
                if (newName != oldName) runCatching { withContext(Dispatchers.IO) { skillManager.uninstallExpertSkill(installedName) } }
                return@studioTool StudioCommon.fail("INSTALL_NAME_UNEXPECTED", "技能安装返回的目录名 $installedName 与预期 $newName 不一致")
            }

            val updatedExperts = mutableListOf<String>()
            var oldDirRemoved: Boolean? = null
            if (newName != oldName) {
                try {
                    settingsStore.update { s ->
                        val experts = s.experts.map { e ->
                            val cur = e.enabledSkills.orEmpty()
                            if (oldName in cur) {
                                updatedExperts.add(e.name)
                                e.copy(enabledSkills = (cur - oldName + newName).toSet())
                            } else e
                        }
                        s.copy(experts = experts)
                    }
                    oldDirRemoved = withContext(Dispatchers.IO) { skillManager.uninstallExpertSkill(oldName) }
                } catch (e: CancellationException) {
                    // 设置更新阶段取消：旧目录与勾选仍在，回滚新目录避免双份
                    runCatching { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { skillManager.uninstallExpertSkill(newName) } }
                    throw e
                } catch (e: Throwable) {
                    runCatching { withContext(Dispatchers.IO) { skillManager.uninstallExpertSkill(newName) } }
                    return@studioTool StudioCommon.fail("RENAME_ABORTED", "更新专家勾选时出错，已回滚新目录：${e.message}（原技能保持可用）")
                }
            }

            StudioCommon.ok {
                put("name", newName)
                put("previous_name", oldName)
                put("renamed", newName != oldName)
                put("file_count", merged.size)
                putJsonArray("updated_experts") { updatedExperts.forEach { add(it) } }
                if (newName != oldName && oldDirRemoved == false) {
                    put("warning", "新技能已生效且专家勾选已更新，但旧目录未完全删除（残留目录名 $oldName），可用 uninstall_expert_skill(name=\"$oldName\") 清理")
                } else {
                    put("note", if (newName != oldName) "技能已改名、专家勾选已同步、旧目录已删除" else "技能内容已更新，与技能市场安装后效果一致")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            StudioCommon.fail("EDIT_FAILED", "编辑技能异常：${e.message ?: e.javaClass.simpleName}")
        }
    }

private fun rebuildFrontmatterWithName(md: String, newName: String): String? {
    return runCatching {
        val parsed = SkillFrontmatterParser.parse(md)
        val map = parsed.toMap().toMutableMap()
        if (map["name"] == null && !md.startsWith("---")) return@runCatching null
        map["name"] = newName
        SkillFrontmatterParser.compose(map, SkillFrontmatterParser.extractBody(md))
    }.getOrNull()
}

private fun uninstallExpertSkillTool(skillManager: SkillManager, settingsStore: SettingsStore): Tool =
    StudioCommon.studioTool(
        name = "uninstall_expert_skill",
        description = "卸载指定的专家技能（从已安装列表移除）；确认磁盘删除成功后，若卸载后没有同名技能继续可用，同步清理所有专家勾选列表里残留的这个技能名。",
        required = listOf("name"),
        props = {
            put("name", StudioCommon.prop("string", "要卸载的专家技能名称"))
        },
    ) { args ->
        val (nameRaw, nErr) = StudioCommon.stringField(args, "name"); if (nErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", nErr)
        val name = nameRaw.orEmpty().trim()
        val installedNames = withContext(Dispatchers.IO) { skillManager.listExpertSkills() }.map { it.name }
        if (name !in installedNames) {
            return@studioTool StudioCommon.fail("SKILL_NOT_FOUND", "未安装名为「$name」的专家技能（未做任何删除）") {
                putJsonArray("installed_names") { installedNames.take(30).forEach { add(it) } }
            }
        }
        try {
            val removed = withContext(Dispatchers.IO) { skillManager.uninstallExpertSkill(name) }
            if (!removed) {
                return@studioTool StudioCommon.fail("UNINSTALL_FAILED", "技能目录删除未成功（文件可能被占用或权限受限），未清理专家勾选，原技能保留")
            }
            val stillAvailable = withContext(Dispatchers.IO) {
                skillManager.listExpertSkills().any { it.name == name } || skillManager.listSkills().any { it.name == name }
            }
            val cleanedExperts = mutableListOf<String>()
            if (!stillAvailable) {
                settingsStore.update { s ->
                    val experts = s.experts.map { e ->
                        val cur = e.enabledSkills.orEmpty()
                        if (name in cur) {
                            cleanedExperts.add(e.name)
                            e.copy(enabledSkills = cur - name)
                        } else e
                    }
                    s.copy(experts = experts)
                }
            }
            StudioCommon.ok {
                put("uninstalled", true)
                put("name", name)
                putJsonArray("cleaned_experts") { cleanedExperts.forEach { add(it) } }
                if (stillAvailable) put("note", "已删除专家技能目录中的同名技能；因仍有同名主会话技能可用，相关专家勾选已保留")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            StudioCommon.fail("UNINSTALL_FAILED", "卸载技能失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
