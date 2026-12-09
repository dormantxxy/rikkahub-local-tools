package me.rerere.rikkahub.data.localtools

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tukaani.xz.XZInputStream

@Serializable
data class InstalledRecord(
    val id: String,
    val version: String,
    /** 旧版 payload 目录；统一 prefix 后为空，仅用于迁移旧数据。 */
    val payloadDir: String = "",
    val installedAt: Long = 0L,
    val downloadBytes: Long = 0L,
    /** 显示名（远程安装的包不在内置目录时需要它重建列表项）。 */
    val name: String = "",
    val publisher: String = "",
    val description: String = "",
    val category: String = "",
    val downloadUrl: String = "",
    /** mcext 或 deb */
    val format: String = "mcext",
    /** 是否有可执行命令（false 表示只是库/运行时/插件包）。 */
    val hasCommands: Boolean = true,
    /** 安装时的依赖列表（Termux deb），卸载时用于级联清理。 */
    val depends: List<String> = emptyList(),
    /** 统一 prefix：本包写入的文件/软链/目录相对路径。 */
    val prefixFiles: List<String> = emptyList(),
    val prefixLinks: List<String> = emptyList(),
    val prefixDirs: List<String> = emptyList(),
    val backups: List<PrefixBackup> = emptyList(),
    /**
     * 安装时保存的扩展环境变量。统一 prefix 后主要由 ToolchainEnvironment 全局生成。
     */
    val envVars: Map<String, String> = emptyMap(),
)

@Serializable
data class InstalledManifest(
    val records: List<InstalledRecord> = emptyList(),
)

/** 安装阶段（用于实时进度）。 */
enum class InstallPhase { DOWNLOADING, EXTRACTING, INSTALLING }

/** 一次进度更新。 */
data class InstallUpdate(
    val phase: InstallPhase,
    val downloaded: Long = 0,
    val total: Long = 0,
    val extracted: Int = 0,
    val entries: Int = 0,
    /** 解压阶段：当前正在解压的文件名（与工作区 rootfs 安装一致的实时体验）。 */
    val currentEntry: String? = null,
    /** 依赖安装提示（如 "安装依赖 libssl（2/5）"）。 */
    val dependencyNote: String? = null,
)

/**
 * 在线扩展安装器。
 *
 * 支持两种包格式：
 * - .mcext（ZIP，MobiCode 工具链）：下载 -> sha256 校验 -> 解压 payload/ -> 登记
 * - .deb（Termux 软件包）：下载 -> sha256 校验 -> 解析 ar/data.tar.xz -> 解压到 payload/ -> 登记
 *
 * 下载全部走国内镜像站（GitHub 镜像 / 清华、中科大 Termux 镜像），官方地址兜底。
 * 通过 [install] 的 onUpdate 回调实时报告 下载/解压/安装 进度；Termux 包会自动安装依赖。
 */
class ExtensionInstaller(
    private val context: Context,
    private val shellExecutor: ShellExecutor,
    val prefixManager: TermuxPrefixManager = TermuxPrefixManager(context),
) {
    companion object {
        private const val EXT_DIR = "extensions"
        private const val MANIFEST = "installed.json"
        private const val USER_AGENT = "RikkaHub-MobiCode-Toolchain/1.0"

        private val GITHUB_MIRRORS = listOf(
            "https://gh-proxy.com/",       // 实测最快（~1.8MB/s）
            "https://ghproxy.net/",
            "https://ghfast.top/",
        )

        /** Termux 官方仓库的国内镜像（下载走这里，索引内置在 APK 中）。 */
        private val TERMUX_MIRRORS = listOf(
            "https://mirrors.ustc.edu.cn/termux/apt/termux-main/",      // 实测最快
            "https://mirror.nju.edu.cn/termux/apt/termux-main/",
            "https://mirror.sjtu.edu.cn/termux/apt/termux-main/",
            "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/",
            "https://mirrors.bfsu.edu.cn/termux/apt/termux-main/",
        )
    }

    /**
     * 安装串行化。同一扩展被并发安装时（例如模型连续调用 pkg_install）会共用
     * installWorkRoot/ext_<id> 这个临时目录与同一个 archive，互相覆盖导致解压损坏。
     * 安装本身是重操作，串行没有明显损失。
     */
    private val installMutex = Mutex()
    /** 预下载按包 id 加锁：不同主包依赖同一个包时，不能同时写同一个 archive。 */
    private val downloadLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; isLenient = true }
    private val extRoot: File get() = File(context.filesDir, EXT_DIR)
    private val manifestFile: File get() = File(extRoot, MANIFEST)

    /**
     * 扩展安装临时工作目录。必须在 app 私有 cache（ext4/fuse 私有分区），
     * 不能用 appTempFolder（外部共享存储 /storage/emulated/0，FUSE 不支持符号链接）：
     * deb 包里的软链（python3->python3.14、coreutils 的 cat->coreutils 等）
     * 若在外部存储解压会全部创建失败，导致命令缺失。实测私有 cache 可正常创建软链。
     */
    private val installWorkRoot: File get() = File(context.cacheDir, "toolchain-install")

    private val _installed = MutableStateFlow<Map<String, InstalledRecord>>(emptyMap())
    val installed: StateFlow<Map<String, InstalledRecord>> = _installed.asStateFlow()

    init {
        _installed.value = loadManifest()
        migrateLegacyEnvVars()
        // 存量自愈：owners 里有归属但清单丢失的"黑户"包（git/less/pypy 曾中招），
        // 重建最小记录恢复卸载/商店识别；再清理会拦截系统库的无版本 .so 软链。
        runCatching { reconcileOrphanOwners() }
        runCatching { prefixManager.removeSystemShadowedLinks() }
    }

    fun isInstalled(id: String): Boolean = _installed.value.containsKey(id)
    fun payloadDirOf(id: String): String? = _installed.value[id]?.payloadDir

    /** 取消安装时清掉某个包的临时工作目录（下载/解压中间产物）。 */
    fun cleanWorkDir(id: String) {
        runCatching { File(installWorkRoot, "ext_$id").deleteRecursively() }
    }

    @Synchronized fun refresh() { _installed.value = loadManifest() }

    /**
     * 迁移旧版：旧记录有 payloadDir 但没有 prefix 清单。
     * 把旧 payload 合并进统一 prefix，写清单，然后删除旧 payload（不留双份）。
     */
    private fun migrateLegacyEnvVars() {
        val map = _installed.value.toMutableMap()
        var changed = false
        for ((id, rec) in map) {
            if (rec.prefixFiles.isEmpty() && rec.prefixLinks.isEmpty() && rec.payloadDir.isNotBlank()) {
                val payload = File(rec.payloadDir)
                if (payload.isDirectory) {
                    runCatching {
                        val merged = prefixManager.mergePayload(id, rec.version, payload)
                        prefixManager.rewriteTermuxPathsInFiles(merged.files, merged.links)
                        map[id] = rec.copy(
                            payloadDir = "",
                            prefixFiles = merged.files,
                            prefixLinks = merged.links,
                            prefixDirs = merged.dirs,
                            backups = merged.backups,
                            envVars = emptyMap(),
                        )
                        changed = true
                        runCatching { payload.deleteRecursively() }
                        // 清理空的旧版本目录
                        runCatching { payload.parentFile?.deleteRecursively() }
                    }
                }
            }
        }
        prefixManager.cleanBrokenLinks()
        if (changed) {
            writeManifest(map)
            _installed.value = map
        }
    }

    private fun loadManifest(): Map<String, InstalledRecord> = runCatching {
        if (!manifestFile.exists()) return emptyMap()
        val data = json.decodeFromString(InstalledManifest.serializer(), manifestFile.readText())
        // 兼容旧记录（payloadDir）和新记录（prefix 清单）
        data.records.filter {
            (it.prefixFiles.isNotEmpty() || it.prefixLinks.isNotEmpty()) ||
            (it.payloadDir.isNotBlank() && (File(it.payloadDir, "bin").exists() || File(it.payloadDir, "lib").exists()))
        }.associateBy { it.id }
    }.getOrElse { emptyMap() }

    /**
     * 对账自愈：owners.json 有归属、但 installed.json 没有记录的包。
     * 历史原因（清单写入丢失/进程被杀）会让包变成"黑户"：文件在 prefix 里，
     * 但卸载/商店"已安装"识别全失效。这里从 owner 条目重建最小安装记录。
     */
    private fun reconcileOrphanOwners() {
        val installed = _installed.value
        val orphans = prefixManager.owners().values.map { it.owner }.distinct().filter { it !in installed }
        if (orphans.isEmpty()) return
        val all = prefixManager.owners()
        val map = installed.toMutableMap()
        for (id in orphans) {
            val entries = all.filterValues { it.owner == id }
            if (entries.isEmpty()) continue
            val files = entries.filterValues { it.kind == PrefixEntryKind.FILE }.keys.toList()
            val links = entries.filterValues { it.kind == PrefixEntryKind.LINK }.keys.toList()
            val dirs = entries.filterValues { it.kind == PrefixEntryKind.DIR }.keys.toList()
            map[id] = InstalledRecord(
                id = id,
                version = entries.values.firstOrNull()?.version.orEmpty(),
                installedAt = 0L,
                name = id.removePrefix("termux."),
                publisher = "Termux",
                format = "deb",
                hasCommands = files.any { it.startsWith("bin/") } || links.any { it.startsWith("bin/") },
                prefixFiles = files,
                prefixLinks = links,
                prefixDirs = dirs,
            )
        }
        writeManifest(map)
        _installed.value = map
    }

    /**
     * 写入一条安装记录。
     *
     * installed.json 是「读当前 map → 改 → 整体写回」，并发安装时两个协程会各自基于
     * 旧快照写回，后写的把先写的记录覆盖掉（实测并发装 git 和 python 时丢过记录）。
     * 这里在同一把锁内完成 读-改-写，并按 atomic rename 落盘。
     */
    @Synchronized
    private fun putRecord(record: InstalledRecord) {
        val map = _installed.value.toMutableMap()
        map[record.id] = record
        // 写入失败必须报错：静默吞掉会让包变成"黑户"（文件在 prefix、卸载/商店都不认）
        if (!writeManifest(map)) throw IllegalStateException("installed.json 写入失败：${record.id}")
        _installed.value = map
    }

    /** 删除一条安装记录，同样在锁内读-改-写。 */
    @Synchronized
    private fun removeRecord(id: String) {
        val map = _installed.value.toMutableMap()
        map.remove(id)
        writeManifest(map)
        _installed.value = map
    }

    private fun writeManifest(map: Map<String, InstalledRecord>): Boolean = runCatching {
        extRoot.mkdirs()
        val tmp = File(extRoot, "$MANIFEST.tmp")
        tmp.writeText(json.encodeToString(InstalledManifest.serializer(), InstalledManifest(map.values.toList())))
        // rename 直接原子覆盖旧文件；先 delete 再 rename 的两步窗口里进程被杀会丢整个清单
        tmp.renameTo(manifestFile)
    }.getOrDefault(false)

    /**
     * 预下载：只把包体（含依赖）下载到临时目录，不做解压/登记。
     * 多个 prepare() 可以并发跑（下载阶段不持 installMutex），供商店队列实现
     * 「并行下载、串行安装」。install() 检测到已下载的 archive 会跳过下载。
     */
    suspend fun prepare(
        entry: ToolchainExtension,
        onUpdate: (InstallUpdate) -> Unit = {},
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(entry.downloadUrl.isNotBlank()) { "扩展 ${entry.name} 缺少下载地址" }
            if (entry.format.equals("deb", ignoreCase = true)) {
                MobiCodeCatalog.ensureTermuxIndex(context)
            }
            val entries = buildList {
                resolveDependencies(entry).forEach { add(it) }
                add(entry)
            }
            entries.forEachIndexed { index, e ->
                if (isInstalled(e.id)) return@forEachIndexed
                val lock = downloadLocks.getOrPut(e.id) { Mutex() }
                lock.withLock {
                    val workDir = File(installWorkRoot, "ext_${e.id}").apply { mkdirs() }
                    val archive = File(workDir, if (e.format.equals("deb", true)) "archive.deb" else "archive.mcext")
                    // 已经下载过（别的任务依赖同一个包）就跳过，避免覆盖
                    if (archive.exists() && archive.length() > 0) return@withLock
                    onUpdate(InstallUpdate(
                        InstallPhase.DOWNLOADING,
                        downloaded = 0,
                        total = e.downloadSize,
                        dependencyNote = "并行下载 ${index + 1}/${entries.size} ${e.name}",
                    ))
                    downloadWithMirrors(e.downloadUrl, archive, e.sha256) { d, t ->
                        onUpdate(InstallUpdate(InstallPhase.DOWNLOADING, downloaded = d, total = t))
                    }
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    /** 安装扩展（含自动依赖安装）。 */
    suspend fun install(
        entry: ToolchainExtension,
        onUpdate: (InstallUpdate) -> Unit = {},
    ): Result<InstalledRecord> = withContext(Dispatchers.IO) {
        // 串行化安装：同一扩展被并发安装时共用 ext_<id> 临时目录与 archive，会互相覆盖。
        installMutex.withLock {
            try {
                require(entry.downloadUrl.isNotBlank()) { "扩展 ${entry.name} 缺少下载地址" }

                // 0) 确保 Termux 索引已加载（依赖解析需要）
                if (entry.format.equals("deb", ignoreCase = true)) {
                    MobiCodeCatalog.ensureTermuxIndex(context)
                }

                // 1) 先安装依赖（Termux deb）
                val dependencies = resolveDependencies(entry)
                dependencies.forEachIndexed { index, dep ->
                    if (isInstalled(dep.id)) return@forEachIndexed
                    onUpdate(InstallUpdate(InstallPhase.INSTALLING, dependencyNote = "安装依赖 ${dep.name}（${index + 1}/${dependencies.size}）"))
                    installSingle(dep, onUpdate).getOrThrow()
                }

                // 2) 安装自身
                Result.success(installSingle(entry, onUpdate).getOrThrow())
            } catch (e: CancellationException) {
                File(installWorkRoot, "ext_${entry.id}").deleteRecursively()
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    /** 递归收集依赖（BFS，已安装的跳过）。 */
    private fun resolveDependencies(entry: ToolchainExtension): List<ToolchainExtension> {
        if (entry.format != "deb" || entry.depends.isEmpty()) return emptyList()
        val result = LinkedHashMap<String, ToolchainExtension>()
        val queue = ArrayDeque<String>()
        entry.depends.forEach { queue.add(it) }
        // git/curl/openssl 类需要 ca-certificates 提供 HTTPS 证书
        if (entry.id == "termux.git" || entry.depends.any { it.contains("curl", true) || it.contains("openssl", true) || it == "git" }) {
            queue.add("ca-certificates")
        }
        // Termux 把 pip 拆成了独立包（python-pip），装 python 不会自动带 pip，
        // 结果 `pip` / `python3 -m pip` 全都不可用（实测）。这里一并装上。
        if (entry.id == "termux.python") {
            queue.add("python-pip")
        }
        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            if (name.isBlank()) continue
            val dep = MobiCodeCatalog.findTermuxPackage(context, name) ?: continue
            if (dep.id == entry.id) continue
            if (_installed.value.containsKey(dep.id)) continue
            if (result.containsKey(dep.id)) continue
            result[dep.id] = dep
            dep.depends.forEach { queue.add(it) }
        }
        return result.values.toList()
    }

    /** 版本目录名安全化：Termux 版本号可能含 epoch 冒号（如 1:3.6.5），冒号会破坏 LD_LIBRARY_PATH。 */
    private fun safeVersionDirName(version: String): String = version.replace(":", "_")

    private suspend fun installSingle(
        entry: ToolchainExtension,
        onUpdate: (InstallUpdate) -> Unit,
    ): Result<InstalledRecord> = try {
        extRoot.mkdirs()
        val workDir = File(installWorkRoot, "ext_${entry.id}")
        workDir.mkdirs()
        val isDeb = entry.format.equals("deb", ignoreCase = true)
        val archiveName = if (isDeb) "archive.deb" else "archive.mcext"
        val archive = File(workDir, archiveName)
        // 临时 payload：安装后删除，不留双份
        val payloadDir = File(workDir, "payload")
        var merged: TermuxPrefixManager.MergeResult? = null

        try {
            // 1) 下载
            val preDownloaded = archive.exists() && archive.length() > 0 &&
                (entry.sha256.isBlank() || sha256Of(archive).equals(entry.sha256.trim(), true))
            if (!preDownloaded) {
                downloadWithMirrors(entry.downloadUrl, archive, entry.sha256) { d, t ->
                    onUpdate(InstallUpdate(InstallPhase.DOWNLOADING, downloaded = d, total = t))
                }
            } else {
                onUpdate(InstallUpdate(InstallPhase.DOWNLOADING, downloaded = archive.length(), total = archive.length()))
            }

            // 2) 解压到临时 payload
            payloadDir.deleteRecursively()
            payloadDir.mkdirs()
            val count = if (isDeb) {
                extractDebPayload(archive, payloadDir) { done, total, current ->
                    onUpdate(InstallUpdate(InstallPhase.EXTRACTING, extracted = done, entries = total, currentEntry = current))
                }
            } else {
                extractMcextPayload(archive, payloadDir) { done, total, current ->
                    onUpdate(InstallUpdate(InstallPhase.EXTRACTING, extracted = done, entries = total, currentEntry = current))
                }
            }
            if (count <= 0) error("扩展包内未找到可安装内容")

            // 3) 赋可执行权限（临时 payload 上）
            onUpdate(InstallUpdate(InstallPhase.INSTALLING))
            runCatching {
                shellExecutor.execute(
                    "chmod -R 0755 ${payloadDir.absolutePath.shellQuote()} 2>/dev/null; find ${payloadDir.absolutePath.shellQuote()} -type f -exec chmod 0755 {} + 2>/dev/null",
                    timeoutMillis = 120_000,
                    mode = shellExecutor.preferredMode(),
                )
            }

            // 4) 合并到统一 prefix（唯一生效副本）
            merged = prefixManager.mergePayload(entry.id, entry.version, payloadDir)
            // 5) 只重写本次写入文件的 termux prefix（不改全 prefix）
            prefixManager.rewriteTermuxPathsInFiles(merged!!.files, merged!!.links)
            prefixManager.cleanBrokenLinks()

            val depends = entry.depends.map { dep -> dep.substringBefore('(').trim() }
                .mapNotNull { name -> MobiCodeCatalog.findTermuxPackage(context, name)?.id }

            val record = InstalledRecord(
                id = entry.id,
                version = entry.version,
                payloadDir = "", // 不再保留 payload
                installedAt = System.currentTimeMillis(),
                downloadBytes = entry.downloadSize,
                name = entry.name,
                publisher = entry.publisher,
                description = entry.description,
                category = entry.category,
                downloadUrl = entry.downloadUrl,
                format = if (isDeb) "deb" else "mcext",
                hasCommands = merged!!.files.any { it.startsWith("bin/") } || merged!!.links.any { it.startsWith("bin/") },
                depends = depends,
                prefixFiles = merged!!.files,
                prefixLinks = merged!!.links,
                prefixDirs = merged!!.dirs,
                backups = merged!!.backups,
                envVars = emptyMap(),
            )
            putRecord(record)
            Result.success(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 合并失败：回滚本次写入 prefix 的内容
            merged?.let { m ->
                prefixManager.removePackage(entry.id, m.files, m.links, m.dirs, m.backups)
            }
            Result.failure(e)
        } finally {
            archive.delete()
            payloadDir.deleteRecursively()
            workDir.deleteRecursively()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun uninstall(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val rec = _installed.value[id] ?: return@runCatching
            // 按 owner 清单精确删除 prefix 中属于本包的内容（恢复被覆盖的旧文件）
            prefixManager.removePackage(id, rec.prefixFiles, rec.prefixLinks, rec.prefixDirs, rec.backups)
            prefixManager.cleanBrokenLinks()
            // 旧版 payload 目录（若存在）也清掉
            if (rec.payloadDir.isNotBlank()) runCatching { File(rec.payloadDir).deleteRecursively() }
            runCatching { File(extRoot, id).deleteRecursively() }
            removeRecord(id)
        }
    }

    // ======================== 下载（镜像站优先） ========================

    private fun mirrorCandidates(urlStr: String): List<String> {
        val fallback = when {
            urlStr.contains("github.com", ignoreCase = true) ->
                // 实测直连 GitHub 重定向到 CDN (release-assets.githubusercontent.com) ~3.9MB/s 最快，
                // 镜像反而较慢 (~0.1-0.3MB/s)，所以原始 URL 优先
                listOf(urlStr) + GITHUB_MIRRORS.map { it + urlStr }
            urlStr.contains("packages.termux.dev", ignoreCase = true) -> {
                val path = urlStr.substringAfter("packages.termux.dev/apt/termux-main/", "")
                if (path.isBlank()) listOf(urlStr)
                else TERMUX_MIRRORS.map { it + path } + urlStr
            }
            else -> listOf(urlStr)
        }
        // 用户在商店长按安装选定的路线全局生效；auto 时保持上面的多候选顺序。
        return DownloadRoute.candidates(context, urlStr, fallback)
    }

    private suspend fun downloadWithMirrors(
        urlStr: String,
        dest: File,
        expectedSha: String,
        onProgress: (Long, Long) -> Unit,
    ) {
        val candidates = mirrorCandidates(urlStr)
        var lastError: Throwable? = null
        for (candidate in candidates) {
            try {
                downloadOne(candidate, dest, onProgress)
                val sha = sha256Of(dest)
                if (expectedSha.isBlank() || sha.equals(expectedSha.trim(), ignoreCase = true)) return
                lastError = IllegalStateException("sha256 校验失败：$candidate")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("下载失败：$urlStr")
    }

    private suspend fun downloadOne(urlStr: String, dest: File, onProgress: (Long, Long) -> Unit) {
        val url = URL(urlStr)
        var conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.requestMethod = "GET"
        var code = conn.responseCode
        var redirects = 0
        while (code in 300..399 && redirects < 6) {
            val loc = conn.getHeaderField("Location") ?: break
            conn.disconnect()
            conn = (URL(loc).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000; readTimeout = 60_000; instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT); requestMethod = "GET"
            }
            code = conn.responseCode
            redirects++
        }
        if (code !in 200..299) { conn.disconnect(); error("下载失败 HTTP $code：$urlStr") }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: -1L
        var downloaded = 0L
        var lastReported = 0L
        conn.inputStream.use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val n = input.read(buf); if (n < 0) break
                    output.write(buf, 0, n); downloaded += n
                    // 每 512KB 报告一次，避免高频刷新 UI（与 RootfsInstaller 一致）
                    if (downloaded - lastReported >= 512 * 1024 || downloaded == total) {
                        lastReported = downloaded
                        onProgress(downloaded, total)
                    }
                }
                if (lastReported != downloaded || downloaded == 0L) onProgress(downloaded, total)
            }
        }
        conn.disconnect()
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ======================== mcext（ZIP）解压 ========================

    private suspend fun extractMcextPayload(archive: File, payloadDir: File, onProgress: (Int, Int, String?) -> Unit): Int {
        var count = 0
        ZipFile(archive).use { zf ->
            val all = zf.entries().toList()
            val payloadEntries = all.filter { e ->
                val n = e.name.replace('\\', '/')
                n.startsWith("payload/") && n.removePrefix("payload/").isNotEmpty()
            }
            val total = payloadEntries.size
            for (e in payloadEntries) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val name = e.name.replace('\\', '/')
                val rel = name.removePrefix("payload/")
                if (rel.contains("..")) continue
                val outFile = File(payloadDir, rel)
                if (e.isDirectory) { outFile.mkdirs(); continue }
                outFile.parentFile?.mkdirs()
                zf.getInputStream(e).use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output, 128 * 1024) }
                }
                count++
                if (count % 10 == 0 || count == total) onProgress(count, total, rel)
            }
            if (total == 0) onProgress(0, 0, null)
        }
        return count
    }

    // ======================== deb（ar + data.tar.xz）解压 ========================

    /** Termux deb 内 payload 的实际前缀（usr + opt：pypy 等包装在 opt/ 下，丢弃会让 bin 软链断链）。 */
    private val debPayloadPrefixes = listOf(
        "data/data/com.termux/files/usr/",
        "./data/data/com.termux/files/usr/",
        "data/data/com.termux/files/opt/",
        "data/data/com.termux/files/home/",
    )

    private suspend fun extractDebPayload(archive: File, payloadDir: File, onProgress: (Int, Int, String?) -> Unit): Int {
        // 1) 解析 ar 格式，找到 data.tar.* 和 control.tar.*
        var controlTarBytes: ByteArray? = null
        val dataTarBytes = run {
            val bytes = archive.readBytes()
            require(bytes.size > 8 && bytes.copyOfRange(0, 8).toString(Charsets.US_ASCII) == "!<arch>\n") {
                "不是有效的 deb 包"
            }
            var offset = 8
            var found: ByteArray? = null
            while (offset + 60 <= bytes.size) {
                val name = bytes.copyOfRange(offset, offset + 16).toString(Charsets.US_ASCII).trim()
                val size = bytes.copyOfRange(offset + 48, offset + 58).toString(Charsets.US_ASCII).trim().toIntOrNull() ?: 0
                val dataStart = offset + 60
                val slice = bytes.copyOfRange(dataStart, minOf(dataStart + size, bytes.size))
                if (name.startsWith("control.tar")) controlTarBytes = slice
                if (name.startsWith("data.tar")) { found = slice; break }
                offset = dataStart + size
                if (offset % 2 == 1) offset++
            }
            found ?: error("deb 包内未找到 data.tar")
        }

        // 2) 解压 data.tar（xz/gz）
        val tarStream: InputStream = when {
            archive.name.endsWith(".deb") -> {
                // 判断压缩格式：xz magic 0xFD 37 7A 58 5A 00 / gzip 1F 8B
                when {
                    dataTarBytes.size > 6 && dataTarBytes[0] == 0xFD.toByte() && dataTarBytes[1] == 0x37.toByte() ->
                        XZInputStream(dataTarBytes.inputStream())
                    dataTarBytes.size > 2 && dataTarBytes[0] == 0x1F.toByte() && dataTarBytes[1] == 0x8B.toByte() ->
                        GZIPInputStream(dataTarBytes.inputStream())
                    else -> dataTarBytes.inputStream()
                }
            }
            else -> dataTarBytes.inputStream()
        }

        // 3) 解析 tar 并映射到 payload
        var count = 0
        tarStream.use { input ->
            val reader = TarReader(input)
            var totalEntries = 0
            var lastReported = 0
            var currentName: String? = null
            while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val header = reader.nextHeader() ?: break
                val path = normalizeTarPath(header.name)
                val mapped = mapDebPath(path) ?: continue
                // tar 里的路径可能含 ..（构造包/恶意包），必须挡在 payload 目录之外，
                // 否则能写到任意位置。mcext 的 ZIP 分支已有同样的检查，deb 这里漏了。
                if (mapped.split('/').any { it == ".." }) continue
                val outFile = File(payloadDir, mapped)
                when (header.type) {
                    TarEntryType.DIRECTORY -> outFile.mkdirs()
                    TarEntryType.SYMLINK -> {
                        outFile.parentFile?.mkdirs()
                        outFile.delete()
                        runCatching { java.nio.file.Files.createSymbolicLink(outFile.toPath(), File(header.linkName).toPath()) }
                    }
                    TarEntryType.FILE -> {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { output -> reader.copyEntryData(output, header.size) }
                        outFile.setExecutable(true, false)
                        count++
                    }
                    TarEntryType.HARDLINK -> {
                        // 硬链接条目之前被当成 OTHER 跳过，包内会缺文件。
                        // 目标必须已解出且同在 payload 目录内，否则跳过（不跨界链接）。
                        val targetRel = mapDebPath(normalizeTarPath(header.linkName))
                        val target = targetRel?.let { File(payloadDir, it) }
                        if (target != null && target.exists() && !java.nio.file.Files.isSymbolicLink(target.toPath())) {
                            outFile.parentFile?.mkdirs()
                            runCatching { java.nio.file.Files.createLink(outFile.toPath(), target.toPath()) }
                            count++
                        }
                        // 硬链接条目标准 size=0，但畸形包可能带数据；无论链接成败都要消费掉，
                        // 否则 tar 流错位、后面所有条目全乱
                        reader.skipEntryData(header.size)
                    }
                    else -> reader.skipEntryData(header.size)
                }
                totalEntries++
                if (count % 10 == 0 || count == totalEntries) onProgress(count, totalEntries, mapped)
            }
        }
        // 4) 处理 maintainer script 里的 update-alternatives --install（白名单，不执行任意脚本）
        //    Termux 的 vim/ex/nano 等包靠 postinst 创建 bin/<name> 链接，跳过会导致命令缺失。
        controlTarBytes?.let { applyAlternativesFromControl(it, payloadDir) }

        return count
    }

    /** 解析 control.tar 的 postinst，只提取 update-alternatives --install 并创建软链。 */
    private fun applyAlternativesFromControl(controlTarBytes: ByteArray, payload: File) {
        // control.tar 可能是 xz 或 gzip 压缩，按 magic 分流；都不匹配按未压缩处理
        val raw = when {
            controlTarBytes.size > 6 && controlTarBytes[0] == 0xFD.toByte() && controlTarBytes[1] == 0x37.toByte() ->
                runCatching { org.tukaani.xz.XZInputStream(controlTarBytes.inputStream()).use { it.readBytes() } }.getOrNull()
            controlTarBytes.size > 2 && controlTarBytes[0] == 0x1F.toByte() && controlTarBytes[1] == 0x8B.toByte() ->
                runCatching { java.util.zip.GZIPInputStream(controlTarBytes.inputStream()).use { it.readBytes() } }.getOrNull()
            else -> controlTarBytes
        }
        raw ?: return
        val postinstText = runCatching {
            val tarStream = java.io.ByteArrayInputStream(raw)
            // 用现有 TarReader 遍历，找 ./postinst 或 postinst
            var found: String? = null
            val reader = TarReader(tarStream)
            while (true) {
                val h = reader.nextHeader() ?: break
                if ((h.name == "./postinst" || h.name == "postinst") && h.type == TarEntryType.FILE) {
                    val buf = java.io.ByteArrayOutputStream()
                    reader.copyEntryData(buf, h.size)
                    found = buf.toString(Charsets.UTF_8.name()); break
                }
                reader.skipEntryData(h.size)
            }
            found
        }.getOrNull() ?: return

        val prefix = "/data/data/com.termux/files/usr"
        // 逐行解析 update-alternatives --install "link" "name" "target"
        val q = '"'
        // 合并反斜杠续行：update-alternatives \ 换行 --install ...
        val flat = postinstText.replace("\\" + "\n", " ")
        flat.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("update-alternatives")) return@forEach
            val idx = line.indexOf("--install")
            if (idx < 0) return@forEach
            val rest = line.substring(idx + "--install".length).trim()
            fun nextQuoted(s: String): Pair<String, String>? {
                val a = s.indexOf(q)
                if (a < 0) return null
                val b = s.indexOf(q, a + 1)
                if (b < 0) return null
                return s.substring(a + 1, b) to s.substring(b + 1).trim()
            }
            val (linkAbs, r1) = nextQuoted(rest) ?: return@forEach
            val (_, r2) = nextQuoted(r1) ?: return@forEach
            val (targetAbs, _) = nextQuoted(r2) ?: return@forEach
            runCatching {
                if (!linkAbs.startsWith(prefix) || !targetAbs.startsWith(prefix)) return@runCatching
                val linkRel = linkAbs.removePrefix(prefix).trimStart('/')
                val targetRel = targetAbs.removePrefix(prefix).trimStart('/')
                val linkFile = File(payload, linkRel)
                val targetFile = File(payload, targetRel)
                if (!targetFile.exists()) return@runCatching
                if (linkFile.exists() || java.nio.file.Files.isSymbolicLink(linkFile.toPath())) return@runCatching
                linkFile.parentFile?.mkdirs()
                val relTarget = runCatching { linkFile.parentFile.toPath().relativize(targetFile.toPath()) }
                    .getOrDefault(targetFile.toPath())
                java.nio.file.Files.createSymbolicLink(linkFile.toPath(), relTarget)
            }
        }
    }

    private fun normalizeTarPath(path: String): String =
        path.replace('\\', '/').trim().removePrefix("./").split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")

    /** 把 deb 内 Termux 路径映射到 payload 相对路径。 */
    private fun mapDebPath(path: String): String? {
        for (prefix in debPayloadPrefixes) {
            val normalizedPrefix = prefix.removePrefix("./")
            if (path.startsWith(normalizedPrefix)) {
                return path.removePrefix(normalizedPrefix)
            }
        }
        return null
    }

    // ======================== Tar 解析 ========================

    private enum class TarEntryType { FILE, DIRECTORY, SYMLINK, HARDLINK, OTHER }

    private data class TarHeader(
        val name: String,
        val size: Long,
        val type: TarEntryType,
        val linkName: String,
        val mode: Int,
    )

    private class TarReader(private val input: InputStream) {
        private var pendingLongName: String? = null
        private var pendingLongLink: String? = null

        fun nextHeader(): TarHeader? {
            while (true) {
                val block = ByteArray(512)
                val read = readFully(block)
                if (read == 0) return null
                if (read < 512) return null
                if (block.all { it == 0.toByte() }) return null

                val name = block.string(0, 100)
                val prefix = block.string(345, 155)
                val fullName = listOf(prefix, name).filter { it.isNotBlank() }.joinToString("/")
                val typeChar = block[156].toInt().toChar()
                val size = block.octal(124, 12)
                val link = block.string(157, 100)
                val mode = block.octal(100, 8).toInt()

                when (typeChar) {
                    'L' -> { // GNU long name
                        pendingLongName = input.readExactly(size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                        input.skipFully(((size + 511) / 512) * 512 - size)
                        continue
                    }
                    'K' -> { // GNU long link
                        pendingLongLink = input.readExactly(size).toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                        input.skipFully(((size + 511) / 512) * 512 - size)
                        continue
                    }
                    'x' -> { // PAX header: 简单跳过（名称以常规字段为准）
                        input.skipFully(((size + 511) / 512) * 512)
                        continue
                    }
                }

                val finalName = pendingLongName ?: fullName
                val finalLink = pendingLongLink ?: link
                pendingLongName = null
                pendingLongLink = null
                val type = when (typeChar) {
                    '5' -> TarEntryType.DIRECTORY
                    '2' -> TarEntryType.SYMLINK
                    '1' -> TarEntryType.HARDLINK
                    '0', '\u0000' -> TarEntryType.FILE
                    else -> TarEntryType.OTHER
                }
                return TarHeader(finalName, size, type, finalLink, mode)
            }
        }

        fun copyEntryData(output: java.io.OutputStream, size: Long) {
            var remaining = size
            val buf = ByteArray(64 * 1024)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) error("tar 数据意外结束")
                output.write(buf, 0, n)
                remaining -= n
            }
            skipPadding(size)
        }

        fun skipEntryData(size: Long) {
            input.skipFully(size)
            skipPadding(size)
        }

        private fun skipPadding(size: Long) {
            val pad = ((size + 511) / 512) * 512 - size
            if (pad > 0) input.skipFully(pad)
        }

        private fun readFully(buffer: ByteArray): Int {
            var offset = 0
            while (offset < buffer.size) {
                val n = input.read(buffer, offset, buffer.size - offset)
                if (n < 0) break
                offset += n
            }
            return offset
        }

        private fun InputStream.readExactly(size: Long): ByteArray {
            require(size <= Int.MAX_VALUE) { "tar 条目过大" }
            val data = ByteArray(size.toInt())
            val read = readFully(data)
            require(read == data.size) { "tar 数据意外结束" }
            return data
        }

        private fun InputStream.skipFully(size: Long) {
            var remaining = size
            while (remaining > 0) {
                val skipped = skip(remaining)
                if (skipped > 0) remaining -= skipped
                else if (read() >= 0) remaining--
                else return
            }
        }

        private fun ByteArray.string(offset: Int, length: Int): String {
            val end = (offset until minOf(offset + length, size)).firstOrNull { this[it] == 0.toByte() } ?: minOf(offset + length, size)
            return copyOfRange(offset, end).toString(Charsets.UTF_8).trim()
        }

        private fun ByteArray.octal(offset: Int, length: Int): Long {
            val text = string(offset, length).trim().trimEnd('\u0000')
            return if (text.isBlank()) 0L else text.toLongOrNull(8) ?: 0L
        }
    }

    // ======================== 环境变量 ========================

    /**
     * 让 Termux deb 包在本环境（payload 被搬到别处、没有 /data/data/com.termux prefix）可用。
     *
     * Termux 的所有脚本/配置都假设自己活在 /data/data/com.termux/files/usr 下，
     * 实测全环境有 135 个 shebang + 600 处体内硬编码受影响（*-config、.pc、git 子命令、npm 等）。
     * 这里在安装时对每个扩展 payload 做「前缀自愈」：
     *  - shebang 解释器：统一走 /system/bin（sh/bash）或 /system/bin/env <interp>（python/node/perl…），
     *    以便通过聚合 PATH 找到；不再依赖本机不存在的 termux bash。
     *  - 文件体内所有 /data/data/com.termux/files/usr → 本扩展 payload 目录，
     *    让 curl-config / pcre2-config / *.pc 等输出的 -I/-L 路径指向真实位置。
     *  - 跳过二进制（含 NUL）、大文件、软链（软链本身无 shebang，改其目标即可）。
     */
    private fun fixTermuxWrappers(payload: File) {
        val termuxPrefix = "/data/data/com.termux/files/usr"
        val termuxBin = "$termuxPrefix/bin/"
        val payloadPath = payload.absolutePath
        val maxScanBytes = 2_000_000L
        payload.walkTopDown().filter { it.isFile }.forEach { file ->
            runCatching {
                if (java.nio.file.Files.isSymbolicLink(file.toPath())) return@runCatching
                val len = file.length()
                if (len == 0L || len > maxScanBytes) return@runCatching
                // 先探测前 512 字节：含 NUL 视为二进制，跳过；不含 termux 前缀也跳过
                val headBytes = file.inputStream().use { ins ->
                    val buf = ByteArray(512)
                    val n = ins.read(buf)
                    if (n <= 0) return@runCatching
                    buf.copyOf(n)
                }
                if (headBytes.any { it == 0.toByte() }) return@runCatching

                val text = runCatching { file.readText() }.getOrNull() ?: return@runCatching
                if (!text.contains(termuxPrefix)) return@runCatching

                var result = text
                // 1) shebang 解释器重写（仅第一行）
                if (result.startsWith("#!")) {
                    val nl = result.indexOf('\n').let { if (it < 0) result.length else it }
                    val firstLine = result.substring(0, nl)
                    val t = firstLine.trim()
                    val newFirst = when {
                        t.startsWith("#!${termuxBin}sh") || t.startsWith("#!${termuxBin}bash") -> {
                            val after = t.removePrefix("#!$termuxBin")
                            val args = after.substringAfter(' ', "").let { if (it.isEmpty()) "" else " $it" }
                            "#!/system/bin/sh$args"
                        }
                        t.startsWith("#!${termuxBin}env ") ->
                            "#!/system/bin/env " + t.removePrefix("#!${termuxBin}env ")
                        t.startsWith("#!$termuxBin") -> {
                            val after = t.removePrefix("#!$termuxBin")
                            val interp = after.substringBefore(' ')
                            val args = after.substringAfter(' ', "").let { if (it.isEmpty()) "" else " $it" }
                            "#!/system/bin/env $interp$args"
                        }
                        else -> firstLine
                    }
                    if (newFirst != firstLine) {
                        result = newFirst + result.substring(nl)
                    }
                }
                // 2) 体内所有 termux 前缀替换为 payload 路径
                result = result.replace(termuxPrefix, payloadPath)

                if (result != text) {
                    file.writeText(result)
                }
            }
        }
    }


    /**
     * 重建 Termux deb 包解压后断掉的软链。
     *
     * deb 里的软链常写成绝对路径 /data/data/com.termux/files/usr/libexec/vim/vim，
     * 解压时映射到 payload 目标不存在，就成了断链（实测 vim 的 bin/vim 整个丢失，
     * rvim/rview 指向不存在的 vim）。这里对每个断链：若目标名能在本 payload 内
     * 唯一找到可执行文件，就把它重建成指向该文件的相对软链。
     */
    private fun fixBrokenSymlinks(payload: File) {
        val payloadPath = payload.toPath()
        // Termux deb 的 postinst（如 vim 的 update-alternatives）会创建 bin/<name> 链接，
        // 我们只解压 payload 不跑 postinst，导致这些命令缺失。
        // 兜底：bin/<name> 不存在时，若 libexec/<name>/<name> 存在，补一条相对软链。
        val binDir = File(payload, "bin")
        if (binDir.isDirectory) {
            File(payload, "libexec").takeIf { it.isDirectory }?.listFiles()
                ?.filter { it.isDirectory }?.forEach { sub ->
                    val exe = File(sub, sub.name)
                    val wanted = File(binDir, sub.name)
                    if (exe.isFile && !wanted.exists() && !java.nio.file.Files.isSymbolicLink(wanted.toPath())) {
                        runCatching {
                            java.nio.file.Files.createSymbolicLink(
                                wanted.toPath(),
                                File("..", "libexec/${sub.name}/${sub.name}").toPath()
                            )
                        }
                    }
                }
        }
        // 预建 filename -> 唯一文件路径
        val byName = HashMap<String, MutableList<File>>()
        payload.walkTopDown().filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.forEach { f ->
            byName.getOrPut(f.name) { mutableListOf() }.add(f)
        }
        payload.walkTopDown().filter { java.nio.file.Files.isSymbolicLink(it.toPath()) }.forEach { link ->
            runCatching {
                val target = java.nio.file.Files.readSymbolicLink(link.toPath())
                val resolved = if (target.isAbsolute) target.toFile() else link.parentFile.toPath().resolve(target).toFile()
                if (resolved.exists()) return@runCatching  // 没断
                // 断链：用目标文件名找唯一候选
                val name = target.fileName?.toString() ?: return@runCatching
                val candidates = byName[name] ?: return@runCatching
                val pick = candidates.firstOrNull { it.canExecute() } ?: candidates.singleOrNull() ?: return@runCatching
                // 重建为相对软链
                java.nio.file.Files.deleteIfExists(link.toPath())
                val relTo = runCatching { link.parentFile.toPath().relativize(pick.toPath()) }.getOrNull()
                    ?: pick.toPath()
                java.nio.file.Files.createSymbolicLink(link.toPath(), relTo)
                runCatching { link.setExecutable(true) }
            }
        }
    }

    /**
     * 照搬 MobiCode Studio 的 ExtensionEnvironmentGroup.variables 构建逻辑，
     * 在安装时计算并保存每个扩展的环境变量（运行时不再扫描文件）。
     */
    private fun buildExtensionEnvVars(payload: File): Map<String, String> {
        val vars = LinkedHashMap<String, String>()

        // PATH = payload/bin + JVM bin 目录（Termux openjdk 的可执行文件在 lib/jvm/*/bin 下）
        val pathDirs = mutableListOf<File>()
        val binDir = File(payload, "bin")
        if (binDir.isDirectory) pathDirs += binDir
        // Termux openjdk 包：payload/lib/jvm/java-21-openjdk/bin/java
        listOf("lib/jvm", "jvm").forEach { rel ->
            File(payload, rel).takeIf { it.isDirectory }
                ?.listFiles()?.filter { it.isDirectory }?.forEach { jvmHome ->
                    File(jvmHome, "bin").takeIf { it.isDirectory }?.let { pathDirs += it }
                }
        }
        if (pathDirs.isNotEmpty()) vars["PATH"] = pathDirs.distinctBy { it.absolutePath }.joinToString(":") { it.absolutePath }

        // LD_LIBRARY_PATH / LIBRARY_PATH = libraryDirectoriesOf(payload)
        val libDirs = libraryDirectoriesOf(payload)
        if (libDirs.isNotEmpty()) {
            vars["LD_LIBRARY_PATH"] = libDirs.joinToString(":") { it.absolutePath }
            val linkerDirs = (libDirs + androidSystemLibraryDirectories())
                .filter { it.isDirectory }
                .distinctBy { it.absolutePath }
            vars["LIBRARY_PATH"] = linkerDirs.joinToString(":") { it.absolutePath }
        }

        // CPATH = includeDirectoriesOf(payload)
        val includeDirs = includeDirectoriesOf(payload)
        if (includeDirs.isNotEmpty()) vars["CPATH"] = includeDirs.joinToString(":") { it.absolutePath }

        // Termux git 等包需要 GIT_EXEC_PATH 才能找到 git-remote-* helper
        val gitExec = File(payload, "libexec/git-core")
        if (gitExec.isDirectory) vars["GIT_EXEC_PATH"] = gitExec.absolutePath

        // MOBICODE_SYSROOT = sysrootOf(payload)
        val sysroot = listOf("sysroot", "ndk/sysroot")
            .map { File(payload, it) }
            .firstOrNull { it.isDirectory }
        if (sysroot != null) vars["MOBICODE_SYSROOT"] = sysroot.absolutePath

        // PYTHONPATH：pip / 纯 python 包把 site-packages 放在 lib/python3.X/site-packages，
        // 不加这个 import 会失败（实测 pip 报 ModuleNotFoundError: No module named 'pip'）。
        val pySitePackages = File(payload, "lib").takeIf { it.isDirectory }
            ?.listFiles()?.filter { it.isDirectory && it.name.startsWith("python3") }
            ?.map { File(it, "site-packages") }?.filter { it.isDirectory }
            ?: emptyList()
        if (pySitePackages.isNotEmpty()) {
            vars["PYTHONPATH"] = pySitePackages.joinToString(":") { it.absolutePath }
        }

        // PERL5LIB：perl 的 @INC 是编译进二进制的硬编码 termux 路径（文本替换改不了），
        // 必须靠 PERL5LIB 环境变量覆盖，否则 Can't locate strict.pm（实测）。
        val perlLib = File(payload, "lib/perl5").takeIf { it.isDirectory }
        if (perlLib != null) {
            val perlDirs = mutableListOf<File>()
            perlLib.listFiles()?.filter { it.isDirectory }?.forEach { ver ->
                perlDirs += ver
                File(ver, "aarch64-android").takeIf { it.isDirectory }?.let { perlDirs += it }
            }
            if (perlDirs.isNotEmpty()) {
                vars["PERL5LIB"] = perlDirs.joinToString(":") { it.absolutePath }
            }
        }

        // EXTENSION_CONFIG_VARIABLES（照搬 MobiCode）
        listOf(
            "etc/tls/openssl.cnf" to "OPENSSL_CONF",
            "etc/tls/cert.pem" to "SSL_CERT_FILE",
            "lib/ossl-modules" to "OPENSSL_MODULES",
            "lib/node_modules" to "NODE_PATH",
        ).forEach { (rel, key) ->
            val f = File(payload, rel)
            if (f.exists()) vars[key] = f.absolutePath
        }

        return vars
    }

    private fun libraryDirectoriesOf(payload: File): List<File> {
        val dirs = mutableListOf<File>()
        listOf(
            "lib",
            "sysroot/usr/lib/aarch64-linux-android",
            "sysroot/usr/lib/arm64-v8a",
            "ndk/sysroot/usr/lib/aarch64-linux-android",
            "ndk/sysroot/usr/lib/arm64-v8a",
            "lib/rustlib/aarch64-linux-android/lib",
        ).forEach { rel -> File(payload, rel).takeIf { it.isDirectory }?.let { dirs += it } }
        File(payload, "lib/clang").takeIf { it.isDirectory }
            ?.listFiles()?.filter { it.isDirectory }?.forEach { dirs += it }
        return dirs
    }

    private fun includeDirectoriesOf(payload: File): List<File> {
        val dirs = mutableListOf<File>()
        listOf(
            "include",
            "include/c++/v1",
            "sysroot/usr/include",
            "sysroot/usr/include/aarch64-linux-android",
            "ndk/sysroot/usr/include",
            "ndk/sysroot/usr/include/aarch64-linux-android",
        ).forEach { rel -> File(payload, rel).takeIf { it.isDirectory }?.let { dirs += it } }
        File(payload, "lib/clang").takeIf { it.isDirectory }
            ?.listFiles()?.filter { it.isDirectory }?.forEach { clangDir ->
                File(clangDir, "include").takeIf { it.isDirectory }?.let { dirs += it }
            }
        return dirs
    }

    private fun androidSystemLibraryDirectories(): List<File> =
        listOf(File("/system/lib64"), File("/system/lib")).filter { it.isDirectory }
}
