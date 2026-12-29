package me.rerere.rikkahub.data.skills

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File

class SkillManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
) {
    companion object {
        private const val TAG = "SkillManager"
        private const val MARKET_META_FILE = ".market.json"

        /** 技能包解压后的总大小上限，防止异常压缩包撑爆存储 */
        private const val MAX_UNZIPPED_BYTES = 50L * 1024 * 1024
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val builtinLock = Any()

    @Volatile
    private var builtinExtracted = false

    fun getSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getBuiltinSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.BUILTIN_SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 专家专用技能目录：只放从技能市场安装的技能，和主会话的技能目录分开 */
    fun getExpertSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.EXPERT_SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private val _expertSkillsVersion = MutableStateFlow(0)

    /** 专家技能安装/卸载后自增，界面据此刷新列表 */
    val expertSkillsVersion: StateFlow<Int> = _expertSkillsVersion

    /** 专家可选的技能：技能市场安装的全部技能（所有专家共用一份） */
    fun listExpertSkills(): List<SkillMetadata> = listSkillsIn(getExpertSkillsDir(), builtin = false)

    /** 专家技能列表（带市场里的中文名与描述，用于界面显示） */
    fun listExpertSkillInfos(): List<ExpertSkillInfo> = listExpertSkills().map { meta ->
        val market = readMarketMeta(meta.skillDir)
        ExpertSkillInfo(
            name = meta.name,
            displayName = market?.name?.takeIf { it.isNotBlank() } ?: meta.name,
            description = market?.description?.takeIf { it.isNotBlank() } ?: meta.description,
            marketId = market?.id,
            domain = market?.domain.orEmpty(),
            iconUrl = market?.iconUrl.orEmpty(),
        )
    }

    /** 读专家技能的 SKILL.md 原文（编辑专家时查看技能是做什么的） */
    fun readExpertSkillMd(name: String): String {
        val dir = SkillPaths.resolveSkillDir(getExpertSkillsDir(), name) ?: return ""
        val file = dir.resolve("SKILL.md")
        return if (file.isFile) runCatching { file.readText() }.getOrDefault("") else ""
    }

    /** 读取专家技能目录内的所有文件（不含 .market.json 元数据），相对路径统一用正斜杠；供模型编辑技能时重打包 */
    /** 读取专家技能目录内的所有文件（不含 .market.json 元数据）。读取失败或超限时抛异常（fail-closed），绝不返回残缺 Map 导致上层覆盖丢文件 */
    fun readExpertSkillDirectory(name: String): Map<String, ByteArray> {
        val dir = SkillPaths.resolveSkillDir(getExpertSkillsDir(), name)
            ?: throw java.io.IOException("技能目录名不合法：$name")
        if (!dir.isDirectory) throw java.io.IOException("技能目录不存在：$name")
        val rootCanonical = dir.canonicalFile
        val result = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        val walk = dir.walkTopDown()
        for (f in walk) {
            if (!f.isFile) continue
            val canonical = f.canonicalFile
            val rootPath = rootCanonical.path + File.separator
            if (!canonical.path.startsWith(rootPath)) continue // 跳过指向目录外的符号链接
            val rel = canonical.path.substring(rootPath.length).replace(File.separatorChar, '/')
            if (rel == MARKET_META_FILE) continue
            if (rel.startsWith("__MACOSX/") || rel.endsWith("/.DS_Store")) continue
            if (result.size >= 2000) throw java.io.IOException("技能目录文件数超过 2000，无法安全重打包")
            val size = f.length()
            if (totalBytes + size > 40L * 1024 * 1024) throw java.io.IOException("技能目录总大小超过 40MB，无法安全重打包")
            val bytes = f.readBytes()
            totalBytes += bytes.size
            result[rel] = bytes
        }
        return result
    }

    /** 安全读取专家技能目录中的单个文件字节（防路径穿越，拒绝超过 20MB 的文件） */
    fun readExpertSkillFileBytes(name: String, relativePath: String): ByteArray? {
        val dir = SkillPaths.resolveSkillDir(getExpertSkillsDir(), name) ?: return null
        val file = SkillPaths.resolveSkillFile(dir, relativePath) ?: return null
        if (!file.isFile) return null
        val rootPath = dir.canonicalFile.path + File.separator
        if (!file.canonicalFile.path.startsWith(rootPath)) return null
        if (file.length() > 20L * 1024 * 1024) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    fun readExpertSkillMarketMeta(name: String): ExpertSkillMarketMeta? {
        val dir = SkillPaths.resolveSkillDir(getExpertSkillsDir(), name) ?: return null
        return readMarketMeta(dir)
    }

    private fun readMarketMeta(skillDir: File): ExpertSkillMarketMeta? = runCatching {
        val file = skillDir.resolve(MARKET_META_FILE)
        if (!file.exists()) return@runCatching null
        json.decodeFromString<ExpertSkillMarketMeta>(file.readText())
    }.getOrNull()

    /**
     * 安装技能市场下载的技能包（zip）到专家技能目录。
     *
     * zip 里可能是根目录直接放 SKILL.md，也可能包了一层目录；两种都认。
     * 技能目录名取 SKILL.md frontmatter 的 name，并把市场里的中文名写进 `.market.json` 供界面显示。
     */
    suspend fun installExpertSkill(zipBytes: ByteArray, meta: ExpertSkillMarketMeta): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val root = getExpertSkillsDir()
                val stamp = java.util.UUID.randomUUID().toString()
                val temp = root.resolve(".install-$stamp.tmp")
                val staging = root.resolve(".staging-$stamp.tmp")
                temp.mkdirs()
                try {
                    unzipSafely(zipBytes, temp)
                    // 找 SKILL.md：根目录直接有，或包了一层子目录（跳过 __MACOSX 等垃圾目录）
                    val candidates = temp.listFiles().orEmpty()
                        .filter { it.isDirectory && it.name != "__MACOSX" && !it.name.startsWith(".") }
                    val skillDir = when {
                        temp.resolve("SKILL.md").isFile -> temp
                        else -> candidates.firstOrNull { it.resolve("SKILL.md").isFile }
                            ?: error("技能包里没有找到 SKILL.md")
                    }
                    val skillMd = skillDir.resolve("SKILL.md").readText()
                    val name = SkillValidator.validate(skillMd).getOrThrow()

                    val target = SkillPaths.resolveSkillDir(root, name) ?: error("技能名不合法：$name")
                    skillDir.copyRecursively(staging, overwrite = true)
                    staging.resolve(MARKET_META_FILE).writeText(json.encodeToString(meta))
                    // 替换旧版本
                    if (target.exists()) {
                        val backup = root.resolve(".backup-$stamp.tmp")
                        target.renameTo(backup)
                        if (staging.renameTo(target)) {
                            backup.deleteRecursively()
                        } else {
                            backup.renameTo(target)
                            error("安装失败：无法写入技能目录")
                        }
                    } else if (!staging.renameTo(target)) {
                        error("安装失败：无法写入技能目录")
                    }
                    _expertSkillsVersion.update { it + 1 }
                    name
                } finally {
                    temp.deleteRecursively()
                    // 安装失败时清理半成品，成功时 staging 已被 rename 走
                    staging.deleteRecursively()
                }
            }
        }

    /** 卸载专家技能（只删专家技能目录里的，不影响主会话技能） */
    suspend fun uninstallExpertSkill(name: String): Boolean = withContext(Dispatchers.IO) {
        val dir = SkillPaths.resolveSkillDir(getExpertSkillsDir(), name) ?: return@withContext false
        val removed = dir.deleteRecursively()
        if (removed) _expertSkillsVersion.update { it + 1 }
        removed
    }

    private fun unzipSafely(bytes: ByteArray, targetDir: File) {
        var totalBytes = 0L
        java.util.zip.ZipInputStream(bytes.inputStream().buffered()).use { zip ->
            val canonicalRoot = targetDir.canonicalFile
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.replace('\\', '/')
                // 跳过 macOS 打包产生的垃圾条目
                if (name.startsWith("__MACOSX/") || name.substringAfterLast('/') == ".DS_Store") continue
                if (name.startsWith("/") || name.contains("..")) continue
                val out = File(canonicalRoot, name).canonicalFile
                if (!out.path.startsWith(canonicalRoot.path + File.separator) && out != canonicalRoot) continue
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            totalBytes += read
                            // 解压后总量限制，防止异常压缩包把存储撑爆
                            if (totalBytes > MAX_UNZIPPED_BYTES) error("技能包解压后过大（超过 50MB）")
                            output.write(buffer, 0, read)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    /**
     * 确保内置技能已从 assets 解压到 [getBuiltinSkillsDir]，每个进程只检查一次。
     */
    fun ensureBuiltinSkillsExtracted() {
        if (builtinExtracted) return
        synchronized(builtinLock) {
            if (builtinExtracted) return
            runCatching {
                BuiltinSkills.extractIfNeeded(context, getBuiltinSkillsDir())
            }.onFailure {
                Log.w(TAG, "ensureBuiltinSkillsExtracted: Failed to extract builtin skills", it)
            }
            builtinExtracted = true
        }
    }

    /**
     * 列出所有可用技能：用户技能 + 内置技能，同名时用户技能覆盖内置技能。
     */
    fun listSkills(): List<SkillMetadata> = mergeWithBuiltinSkills(
        local = listSkillsIn(getSkillsDir(), builtin = false),
        builtin = listBuiltinSkills(),
    )

    fun findSkill(name: String): SkillMetadata? = listSkills().firstOrNull { it.name == name }

    private fun listBuiltinSkills(): List<SkillMetadata> {
        ensureBuiltinSkillsExtracted()
        return listSkillsIn(getBuiltinSkillsDir(), builtin = true)
    }

    private fun listSkillsIn(root: File, builtin: Boolean): List<SkillMetadata> =
        skillDirsIn(root).mapNotNull { parseSkillDir(it, builtin).getOrNull() }

    /**
     * 列出用户技能目录下无法识别为技能的目录，如空目录、缺少 SKILL.md 或 frontmatter 不完整。
     * 这些目录不会出现在 [listSkills] 中，单独列出来让用户清理。
     */
    fun listInvalidSkillDirs(): List<InvalidSkillDir> = skillDirsIn(getSkillsDir())
        .mapNotNull { dir ->
            val reason = when (val error = parseSkillDir(dir, builtin = false).exceptionOrNull()) {
                null -> return@mapNotNull null
                is InvalidSkillException -> error.reason
                else -> InvalidSkillReason.ReadFailed
            }
            InvalidSkillDir(dirName = dir.name, reason = reason)
        }
        .sortedBy { it.dirName }

    suspend fun deleteInvalidSkillDir(dirName: String): Boolean = withContext(Dispatchers.IO) {
        val dir = SkillPaths.resolveSkillDir(getSkillsDir(), dirName) ?: return@withContext false
        if (!dir.isDirectory) return@withContext false
        // 列表展示期间目录可能已在工作区里补全成有效技能，删除前再确认一次
        if (parseSkillDir(dir, builtin = false).isSuccess) return@withContext false
        dir.deleteRecursively()
    }

    // 跳过隐藏目录，如原子写入残留的 .<name>.staging.N.tmp
    private fun skillDirsIn(root: File): List<File> =
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()

    fun saveSkill(name: String, content: String): SkillMetadata? {
        // 通过原子写入(staging + rename)落盘，避免直接 mkdirs 失败时
        // writeText 抛出 FileNotFoundException 导致崩溃
        if (!saveSkillFileBytesAtomically(name, mapOf("SKILL.md" to content.toByteArray()))) {
            return null
        }
        val skillDir = resolveSkillDir(name) ?: return null
        return parseSkillDir(skillDir, builtin = false).getOrNull()
    }

    suspend fun deleteSkill(skill: SkillMetadata): Boolean = withContext(Dispatchers.IO) {
        if (skill.builtin) return@withContext false
        val name = skill.name
        // 按技能实际所在的目录删除：在工作区里直接创建、复制或改过 name 的技能，
        // 目录名可能和 frontmatter 的 name 不一致，按 name 拼路径会找不到目录
        val skillDir = SkillPaths.resolveSkillDir(getSkillsDir(), skill.skillDir.name) ?: return@withContext false
        // 目录不存在时 deleteRecursively 也返回 true，需提前拦截，避免误清理启用状态
        if (!skillDir.exists()) return@withContext false
        val deleted = skillDir.deleteRecursively()
        // 还有同名技能（被覆盖的内置技能或另一个同名用户技能）会继续生效，保留启用状态
        if (deleted && listSkills().none { it.name == name }) {
            settingsStore.update { settings ->
                settings.copy(
                    assistants = settings.assistants.map { assistant ->
                        if (assistant.enabledSkills.contains(name)) {
                            assistant.copy(enabledSkills = assistant.enabledSkills - name)
                        } else {
                            assistant
                        }
                    }
                )
            }
        }
        deleted
    }

    /**
     * 清理所有助手 enabledSkills 中已不存在于磁盘的技能名。
     *
     * 当用户在 App 外直接删除 /skills/ 目录下的技能时，不会走 [deleteSkill] 的清理逻辑，
     * 导致 enabledSkills 残留"幽灵"技能名，使扩展入口角标计数偏大。
     */
    suspend fun pruneOrphanedEnabledSkills(): List<SkillMetadata> = withContext(Dispatchers.IO) {
        val skills = listSkills()
        val existing = skills.mapTo(HashSet()) { it.name }
        settingsStore.update { settings ->
            var changed = false
            val newAssistants = settings.assistants.map { assistant ->
                val pruned = assistant.enabledSkills.filterTo(LinkedHashSet()) { it in existing }
                if (pruned.size != assistant.enabledSkills.size) {
                    changed = true
                    assistant.copy(enabledSkills = pruned)
                } else {
                    assistant
                }
            }
            if (changed) settings.copy(assistants = newAssistants) else settings
        }
        skills
    }

    fun saveSkillFile(skillName: String, relativePath: String, content: String): Boolean {
        val skillDir = resolveSkillDir(skillName) ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        val parent = target.parentFile ?: return false
        // 先写同目录临时文件再 rename 覆盖，避免写到一半失败时损坏原文件；
        // IO 异常（如 mkdirs 失败导致 FileNotFoundException）转为返回 false，不向调用方抛出
        val tempFile = parent.resolve(".${target.name}.tmp")
        return try {
            if (!parent.exists() && !parent.mkdirs()) return false
            tempFile.writeText(content)
            tempFile.renameTo(target)
        } catch (e: Exception) {
            Log.w(TAG, "saveSkillFile: Failed to save $skillName/$relativePath", e)
            false
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun saveSkillFileBytesAtomically(skillName: String, files: Map<String, ByteArray>): Boolean {
        val skillMd = files["SKILL.md"] ?: return false
        // 目录名必须和 SKILL.md 的 name 一致，否则之后按名字找不到目录
        if (SkillValidator.validate(skillMd.toString(Charsets.UTF_8)).getOrNull() != skillName) {
            Log.w(TAG, "saveSkillFilesAtomically: Invalid SKILL.md for $skillName")
            return false
        }
        val skillsDir = getSkillsDir()
        val targetDir = resolveSkillDir(skillName) ?: return false
        val stagingDir = createTempSkillDir(skillsDir, skillName, "staging") ?: return false
        var backupDir: File? = null

        try {
            for ((relativePath, content) in files) {
                val target = SkillPaths.resolveSkillFile(stagingDir, relativePath) ?: return false
                target.parentFile?.mkdirs()
                target.writeBytes(content)
            }

            if (!stagingDir.resolve("SKILL.md").exists()) return false

            if (targetDir.exists()) {
                backupDir = createTempSkillDir(skillsDir, skillName, "backup") ?: return false
                if (!targetDir.renameTo(backupDir)) return false
            }

            if (!stagingDir.renameTo(targetDir)) {
                if (backupDir != null && !targetDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                return false
            }

            backupDir?.deleteRecursively()
            return true
        } catch (e: Exception) {
            Log.w(TAG, "saveSkillFilesAtomically: Failed to save $skillName", e)
            if (backupDir != null && !targetDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            return false
        } finally {
            if (stagingDir.exists()) {
                stagingDir.deleteRecursively()
            }
            if (backupDir?.exists() == true && targetDir.exists()) {
                backupDir.deleteRecursively()
            }
        }
    }

    fun deleteSkillFile(skillName: String, relativePath: String): Boolean {
        val skillDir = resolveSkillDir(skillName) ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        return target.delete()
    }

    private fun resolveSkillDir(skillName: String): File? {
        return SkillPaths.resolveSkillDir(getSkillsDir(), skillName)
    }

    private fun createTempSkillDir(skillsRoot: File, skillName: String, suffix: String): File? {
        repeat(100) { attempt ->
            val candidate = skillsRoot.resolve(".$skillName.$suffix.$attempt.tmp")
            if (!candidate.exists() && candidate.mkdirs()) {
                return candidate
            }
        }
        return null
    }

    /** 解析技能目录；无法识别时为 [InvalidSkillException]，读文件失败时为 IO 异常 */
    private fun parseSkillDir(skillDir: File, builtin: Boolean): Result<SkillMetadata> = runCatching {
        val skillFile = skillDir.resolve("SKILL.md")
        if (!skillFile.isFile) throw InvalidSkillException(InvalidSkillReason.MissingSkillMd)
        val frontmatter = SkillFrontmatterParser.parse(skillFile.readText())
        val name = frontmatter["name"]?.takeIf { it.isNotBlank() }
            ?: throw InvalidSkillException(InvalidSkillReason.MissingName)
        val description = frontmatter["description"]?.takeIf { it.isNotBlank() }
            ?: throw InvalidSkillException(InvalidSkillReason.MissingDescription)
        SkillMetadata(
            name = name,
            description = description,
            compatibility = frontmatter["compatibility"],
            skillDir = skillDir,
            builtin = builtin,
        )
    }
}

/** 用户技能目录下无法识别为技能的目录 */
data class InvalidSkillDir(
    val dirName: String,
    val reason: InvalidSkillReason,
)

enum class InvalidSkillReason {
    MissingSkillMd,
    MissingName,
    MissingDescription,
    ReadFailed,
}

private class InvalidSkillException(val reason: InvalidSkillReason) : Exception(reason.name)

data class SkillMetadata(
    val name: String,
    val description: String,
    val compatibility: String? = null,
    val skillDir: File,
    /** 内置技能，来自 assets 解压，只读 */
    val builtin: Boolean = false,
) {
    val skillFile: File get() = skillDir.resolve("SKILL.md")
}

/** 技能市场元数据，安装时写进技能目录的 `.market.json`，界面用它显示中文名 */
@Serializable
data class ExpertSkillMarketMeta(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val domain: String = "",
    val version: String = "",
    val iconUrl: String = "",
)

/** 专家技能列表项（带市场里的中文名） */
data class ExpertSkillInfo(
    val name: String,
    val displayName: String,
    val description: String,
    val marketId: String?,
    val domain: String,
    val iconUrl: String = "",
)
