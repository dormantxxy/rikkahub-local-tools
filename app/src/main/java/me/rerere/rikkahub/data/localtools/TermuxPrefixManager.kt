package me.rerere.rikkahub.data.localtools

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** prefix 条目类型：卸载/恢复时不能混淆文件和软链。 */
@Serializable
enum class PrefixEntryKind { FILE, LINK, DIR }

@Serializable
data class PrefixOwner(
    val owner: String,
    val kind: PrefixEntryKind,
    val version: String = "",
)

@Serializable
data class OwnersManifest(
    val entries: Map<String, PrefixOwner> = emptyMap(),
)

@Serializable
data class PrefixBackup(
    val path: String,
    val backupPath: String,
    val kind: PrefixEntryKind,
    val linkTarget: String? = null,
    val previousOwner: String? = null,
)

/**
 * RikkaHub 私有 Termux-like 统一 prefix。
 *
 * 所有 Termux deb 扩展最终只存在于 [prefix] 一份，不保留 payload 双份。
 * 每个包通过 prefixFiles/prefixLinks/prefixDirs 记录自己写入了什么；
 * owners.json 记录每个路径当前归属；覆盖时备份旧文件，卸载时精确恢复/删除。
 */
class TermuxPrefixManager(
    private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /** 私有 prefix 根：不碰真实 Termux 的 /data/data/com.termux。 */
    val prefixRoot: File get() = File(context.filesDir, "termux-prefix")
    val prefix: File get() = File(prefixRoot, "usr")
    val binDir: File get() = File(prefix, "bin")
    val libDir: File get() = File(prefix, "lib")
    val libexecDir: File get() = File(prefix, "libexec")
    val shareDir: File get() = File(prefix, "share")
    val etcDir: File get() = File(prefix, "etc")
    val includeDir: File get() = File(prefix, "include")

    private val ownersFile: File get() = File(prefixRoot, "owners.json")
    private val backupsDir: File get() = File(prefixRoot, ".backups")

    @Volatile
    private var ownersCache: MutableMap<String, PrefixOwner>? = null

    init {
        prefix.mkdirs()
        listOf(binDir, libDir, libexecDir, shareDir, etcDir, includeDir).forEach { it.mkdirs() }
    }

    // ============ owners ============

    @Synchronized
    fun owners(): MutableMap<String, PrefixOwner> {
        ownersCache?.let { return it }
        val loaded = runCatching {
            if (!ownersFile.exists()) emptyMap()
            else json.decodeFromString(OwnersManifest.serializer(), ownersFile.readText()).entries
        }.getOrElse { emptyMap() }
        val map = LinkedHashMap(loaded)
        ownersCache = map
        return map
    }

    @Synchronized
    fun saveOwners(map: Map<String, PrefixOwner>) {
        runCatching {
            prefixRoot.mkdirs()
            val tmp = File(prefixRoot, "owners.json.tmp")
            tmp.writeText(json.encodeToString(OwnersManifest.serializer(), OwnersManifest(map)))
            // rename 直接原子覆盖旧文件；先 delete 再 rename 的两步窗口里进程被杀会丢整个 owners 清单
            tmp.renameTo(ownersFile)
        }
        ownersCache = LinkedHashMap(map)
    }

    fun ownerOf(rel: String): PrefixOwner? = owners()[rel]

    // ============ 路径工具 ============

    fun termuxToRel(path: String): String? {
        val p = "/data/data/com.termux/files/usr/"
        return when {
            path.startsWith(p) -> path.removePrefix(p).trimStart('/').takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    fun resolve(rel: String): File = File(prefix, rel)

    private fun safeRel(rel: String): String? {
        val r = rel.replace('\\', '/').trim().trimStart('/')
        if (r.isEmpty() || r.split('/').any { it == ".." || it == "." }) return null
        return r
    }

    private fun parentDirsOf(rel: String): List<String> {
        val parts = rel.split('/')
        if (parts.size <= 1) return emptyList()
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (i in 0 until parts.size - 1) {
            if (i > 0) cur.append('/')
            cur.append(parts[i])
            out += cur.toString()
        }
        return out
    }

    // ============ 安装合并 ============

    /**
     * 把临时 payload 合并进 prefix。
     * 返回本次写入的清单，供 InstalledRecord 保存。
     */
    data class MergeResult(
        val files: List<String>,
        val links: List<String>,
        val dirs: List<String>,
        val backups: List<PrefixBackup>,
    )

    fun mergePayload(id: String, version: String, payload: File): MergeResult {
        val files = LinkedHashSet<String>()
        val links = LinkedHashSet<String>()
        val dirs = LinkedHashSet<String>()
        val backups = mutableListOf<PrefixBackup>()

        val owners = owners()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())

        payload.walkTopDown().forEach { src ->
            val rel = src.relativeTo(payload).path.replace('\\', '/')
            if (rel == "." || rel.isEmpty()) return@forEach
            val safe = safeRel(rel) ?: return@forEach

            if (src.isDirectory) {
                val target = resolve(safe)
                if (!target.exists()) {
                    target.mkdirs()
                    dirs += safe
                    // 目录也必须登记 owner，否则 removePackage 的目录删除永远不生效，
                    // 卸载后会留下空目录（实测 libexec/coreutils、libexec/awk 空壳残留）
                    owners[safe] = PrefixOwner(id, PrefixEntryKind.DIR, version)
                }
                return@forEach
            }

            // 先记录父目录（不记录 prefix 根已存在的标准目录）
            parentDirsOf(safe).forEach { d ->
                val dir = resolve(d)
                if (!dir.exists()) {
                    dir.mkdirs()
                    dirs += d
                    owners[d] = PrefixOwner(id, PrefixEntryKind.DIR, version)
                }
            }

            val target = resolve(safe)
            when {
                java.nio.file.Files.isSymbolicLink(src.toPath()) -> {
                    val raw = java.nio.file.Files.readSymbolicLink(src.toPath()).toString()
                    val mapped = mapLinkTarget(raw)
                    if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        backupExisting(id, stamp, safe, owners, backups)
                    }
                    runCatching {
                        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                            java.nio.file.Files.deleteIfExists(target.toPath())
                        }
                        java.nio.file.Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(mapped))
                        runCatching { target.setExecutable(true, false) }
                    }
                    links += safe
                    owners[safe] = PrefixOwner(id, PrefixEntryKind.LINK, version)
                }

                src.isFile -> {
                    if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        backupExisting(id, stamp, safe, owners, backups)
                    }
                    runCatching {
                        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                            java.nio.file.Files.deleteIfExists(target.toPath())
                        }
                        src.copyTo(target, overwrite = true)
                        // Termux 包的可执行位在 data.tar 里，但我们解压时没保留；
                        // 统一 prefix 下所有普通文件必须有执行位，否则 bin/libexec 下的命令
                        // 和 lib 下的 .so 都可能无法加载/执行（实测）。
                        target.setExecutable(true, false)
                    }
                    files += safe
                    owners[safe] = PrefixOwner(id, PrefixEntryKind.FILE, version)
                }
            }
        }

        // 自动补全动态库 SONAME 软链：Termux 包常只带 libxxx.so.X.Y.Z，
        // 但可执行文件依赖 libxxx.so.X；缺链会导致 CANNOT LINK（实测 libz/libreadline/libncurses）。
        ensureSoNameLinks(id, version, owners, links)

        saveOwners(owners)
        return MergeResult(files.toList(), links.toList(), dirs.toList(), backups)
    }

    /**
     * 为 lib 下的版本化 .so 自动生成短 SONAME 软链。
     * 例：libz.so.1.4 -> libz.so.1；libreadline.so.8.3 -> libreadline.so.8。
     * 只处理当前包写入的 .so，避免把别的包的库抢成 owner。
     */
    private fun ensureSoNameLinks(id: String, version: String, owners: MutableMap<String, PrefixOwner>, links: MutableSet<String>) {
        val libRel = "lib"
        val libDir = resolve(libRel)
        if (!libDir.isDirectory) return
        val writtenVersioned = filesOfPackageInLib(owners, id, libRel)
        for (name in writtenVersioned) {
            // 只处理 libxxx.so.X.Y[.Z] 形式
            val m = Regex("""^(.+\.so\.\d+(?:\.\d+)*)$""").matchEntire(name) ?: continue
            val full = m.groupValues[1]
            val parts = full.split(".")
            val soName = buildString {
                append(parts[0])
                for (i in 1 until parts.size) {
                    if (parts[i].all { it.isDigit() }) {
                        append('.').append(parts[i])
                        break
                    } else append('.').append(parts[i])
                }
            }
            if (soName == full) continue

            // 生成两种短链：libxxx.so.X 和 libxxx.so
            // 前者给常规动态依赖，后者给 node 等期望无版本 SONAME 的程序。
            val baseName = full.substringBefore(".so.") + ".so"
            // 无版本链（libxxx.so）若与系统库同名，会拦截系统二进制的库解析
            //（实测 screencap 的 libunwindstack 被 termux liblzma.so 挡住，报
            //  Xzs_Construct CANNOT LINK）。termux 二进制的 DT_NEEDED 是版本化
            //  SONAME（liblzma.so.5），不依赖无版本链（那是 Debian 的开发用链）。
            val candidates = listOf(soName, baseName).distinct().filter { cand ->
                !File("/system/lib64/$cand").exists()
            }
            for (candidate in candidates) {
                if (candidate == full) continue
                val linkRel = "$libRel/$candidate"
                val linkFile = resolve(linkRel)
                if (linkFile.exists() || java.nio.file.Files.isSymbolicLink(linkFile.toPath())) continue
                runCatching {
                    java.nio.file.Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(full))
                }
                links += linkRel
                owners[linkRel] = PrefixOwner(id, PrefixEntryKind.LINK, version)
            }
        }
    }

    private fun filesOfPackageInLib(owners: Map<String, PrefixOwner>, id: String, libRel: String): List<String> {
        return owners.entries
            .filter { it.value.owner == id && it.key.startsWith(libRel + "/") && it.value.kind == PrefixEntryKind.FILE }
            .map { it.key.removePrefix(libRel + "/") }
            .filter { it.contains(".so.") }
    }

    private fun mapLinkTarget(raw: String): String {
        val termuxPrefix = "/data/data/com.termux/files/usr"
        return when {
            raw.startsWith(termuxPrefix) -> prefix.absolutePath + raw.removePrefix(termuxPrefix)
            raw.startsWith("/") -> raw // 系统绝对路径保持
            else -> raw // 相对软链保持
        }
    }

    private fun backupExisting(
        id: String,
        stamp: String,
        rel: String,
        owners: MutableMap<String, PrefixOwner>,
        backups: MutableList<PrefixBackup>,
    ) {
        val target = resolve(rel)
        if (!target.exists() && !java.nio.file.Files.isSymbolicLink(target.toPath())) return
        val prev = owners[rel]
        val kind = when {
            java.nio.file.Files.isSymbolicLink(target.toPath()) -> PrefixEntryKind.LINK
            target.isDirectory -> PrefixEntryKind.DIR
            else -> PrefixEntryKind.FILE
        }
        val linkTarget = if (kind == PrefixEntryKind.LINK) {
            runCatching { java.nio.file.Files.readSymbolicLink(target.toPath()).toString() }.getOrNull()
        } else null

        val backupFile = File(File(File(backupsDir, id), stamp), rel)
        backupFile.parentFile?.mkdirs()
        runCatching {
            if (kind == PrefixEntryKind.LINK) {
                java.nio.file.Files.createSymbolicLink(
                    backupFile.toPath(),
                    java.nio.file.Paths.get(linkTarget ?: "")
                )
            } else if (kind == PrefixEntryKind.FILE) {
                target.copyTo(backupFile, overwrite = true)
            }
        }
        backups += PrefixBackup(
            path = rel,
            backupPath = backupFile.absolutePath,
            kind = kind,
            linkTarget = linkTarget,
            previousOwner = prev?.owner,
        )
    }

    // ============ 文本前缀重写 ============

    /**
     * 只重写本次写入 prefix 的文本文件：termux prefix → 私有 prefix。
     */
    fun rewriteTermuxPathsInFiles(files: List<String>, links: List<String>) {
        val termux = "/data/data/com.termux/files/usr"
        val mine = prefix.absolutePath
        (files + links).forEach { rel ->
            try {
                val f = resolve(rel)
                if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath()) || f.length() > 2_000_000L) return@forEach
                val head = f.inputStream().use { ins ->
                    val buf = ByteArray(256)
                    val n = ins.read(buf)
                    if (n <= 0) return@forEach
                    buf.copyOf(n)
                }
                if (head.any { it == 0.toByte() }) return@forEach
                val text = f.readText()
                if (!text.contains(termux)) return@forEach
                f.writeText(text.replace(termux, mine))
            } catch (_: Throwable) {
            }
        }
    }

    // ============ 卸载 ============

    /**
     * 按清单精确卸载一个包在 prefix 中的内容。
     */
    fun removePackage(id: String, files: List<String>, links: List<String>, dirs: List<String>, backups: List<PrefixBackup>) {
        val owners = owners()

        // 1) 软链先删
        links.sortedByDescending { it.length }.forEach { rel ->
            if (owners[rel]?.owner == id) {
                runCatching { java.nio.file.Files.deleteIfExists(resolve(rel).toPath()) }
                owners.remove(rel)
            }
        }

        // 2) 普通文件：owner 是自己则恢复备份或删除
        files.sortedByDescending { it.length }.forEach { rel ->
            if (owners[rel]?.owner != id) return@forEach
            val backup = backups.firstOrNull { it.path == rel }
            try {
                var restored = false
                if (backup != null) {
                    val b = File(backup.backupPath)
                    if (b.exists() || java.nio.file.Files.isSymbolicLink(b.toPath())) {
                        val target = resolve(rel)
                        target.parentFile?.mkdirs()
                        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                            java.nio.file.Files.deleteIfExists(target.toPath())
                        }
                        if (backup.kind == PrefixEntryKind.LINK && backup.linkTarget != null) {
                            java.nio.file.Files.createSymbolicLink(target.toPath(), java.nio.file.Paths.get(backup.linkTarget))
                        } else if (backup.kind == PrefixEntryKind.FILE) {
                            b.copyTo(target, overwrite = true)
                        }
                        val prev = backup.previousOwner
                        if (prev != null) owners[rel] = PrefixOwner(prev, backup.kind)
                        else owners.remove(rel)
                        restored = true
                    }
                }
                if (!restored) {
                    java.nio.file.Files.deleteIfExists(resolve(rel).toPath())
                    owners.remove(rel)
                }
            } catch (_: Throwable) {
            }
        }

        // 3) 空目录从深到浅删，绝不递归
        dirs.sortedByDescending { it.length }.forEach { rel ->
            if (owners[rel]?.owner != id) return@forEach
            val d = resolve(rel)
            runCatching { if (d.isDirectory && (d.list()?.isEmpty() == true)) d.delete() }
            owners.remove(rel)
        }

        saveOwners(owners)
        runCatching { File(backupsDir, id).deleteRecursively() }
    }

    // ============ 维护 ============

    /** 清理 owner 清单里存在、但目标已断的软链。 */
    fun cleanBrokenLinks() {
        val owners = owners()
        val changed = owners.filter { (rel, owner) ->
            owner.kind == PrefixEntryKind.LINK && !resolve(rel).exists()
        }.keys
        if (changed.isEmpty()) return
        changed.forEach { owners.remove(it) }
        saveOwners(owners)
    }

    /**
     * 清理 lib 下与系统库同名的无版本 .so 软链（存量自愈）。
     * 这类链会拦截系统二进制的库解析（实测 screencap/libunwindstack 被 termux
     * liblzma.so 挡住报 Xzs_Construct CANNOT LINK）。termux 二进制的 DT_NEEDED
     * 是版本化 SONAME（liblzma.so.5），不依赖无版本链（Debian 的开发用链）。
     * @return 被删除的相对路径列表
     */
    fun removeSystemShadowedLinks(): List<String> {
        val owners = owners()
        val regex = Regex("""^lib/[^/]+\.so$""")
        val shadowed = owners.entries.filter { (rel, o) ->
            o.kind == PrefixEntryKind.LINK && regex.containsMatchIn(rel) &&
                File("/system/lib64/${rel.substringAfterLast('/')}").exists()
        }.map { it.key }
        if (shadowed.isEmpty()) return emptyList()
        shadowed.forEach { rel ->
            runCatching { java.nio.file.Files.deleteIfExists(resolve(rel).toPath()) }
            owners.remove(rel)
        }
        saveOwners(owners)
        return shadowed
    }

    /**
     * 扫描 prefix/bin 下所有命令名（含软链别名）。
     *
     * 用 list() 只读目录项、不做 stat：实测 445 条时 0.512ms vs listFiles+逐项
     * isFile/isSymbolicLink 的 2.552ms（快 5 倍），两者返回的集合完全一致。
     * prefix/bin 下不会有子目录，即使有也只是被当成命令名分流到工具链环境，无害。
     *
     * 每次都现算，不缓存：扩展可能刚装好或刚卸载，缓存会给出过期结果。
     */
    fun commandNames(): Set<String> = runCatching {
        binDir.list()?.toSet() ?: emptySet()
    }.getOrDefault(emptySet())
}
