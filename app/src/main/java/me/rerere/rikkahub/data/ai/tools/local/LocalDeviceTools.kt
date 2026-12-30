package me.rerere.rikkahub.data.ai.tools.local

import android.util.Base64
import java.io.File
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.localtools.ExtensionInstaller
import me.rerere.rikkahub.data.localtools.ShellExecutor
import me.rerere.rikkahub.data.localtools.ShellResult
import me.rerere.rikkahub.data.localtools.ToolchainExecutor
import me.rerere.rikkahub.data.localtools.shellQuote


/**
 * 判断脚本文件里是否调用扩展命令（用于 `sh x.sh` 类分流的递归判定）。
 * 按行拆分后同样走「分隔符拆分 → 首词提取」的词法；找不到脚本或不可读时保守返回 false
 * （走系统环境，系统命令不受影响，扩展命令报 not found 是可接受的兜底）。
 * 注：相对路径由调用方按 cwd 解析。
 */
private fun scriptHasExtensionCommand(scriptPath: String, extensionCommands: Set<String>): Boolean {
    if (extensionCommands.isEmpty()) return false
    val f = java.io.File(scriptPath)
    if (!f.isFile) return false
    val text = runCatching { f.readText() }.getOrNull() ?: return false
    val wrappers = setOf("do", "then", "else", "elif", "if", "while", "until", "env", "xargs", "exec", "time")
    return text.split(Regex("""[;&|\n]+""")).any { line ->
        val words = line.trim().split(Regex("""\s+"""))
            .filter { w -> w.isNotBlank() && !w.contains('=') && w !in wrappers }
        val w0 = words.firstOrNull() ?: return@any false
        val name = w0.trimStart('$', '(').substringAfterLast('/')
        name in extensionCommands
    }
}

/**
 * 已装扩展提供的全部命令名（含扩展自带的库工具）。
 * 每次执行现算：扩展可能刚装好或刚卸载，缓存会给出过期结果。
 */
private fun rememberExtensionCommands(installer: ExtensionInstaller?): Set<String> {
    if (installer == null) return emptySet()
    // 统一 prefix：所有命令都在 $PREFIX/bin
    return installer.prefixManager.commandNames()
}

/**
 * 设备级工具的路径归一化：
 * - 省略或空白 → 由调用方回退到 defaultDir；
 * - 相对路径 → 按 defaultDir 解析（进程 cwd 不可预期）；
 * - 模型沿 Rootfs 习惯写出的 /workspace、/skills、/upload、/builtin_skills 前缀 →
 *   映射到当前设备级工作目录，避免踩坑浪费一轮纠错。
 * 宿主机上不存在这些 Rootfs 挂载，映射不会误伤真实路径。
 */
private val ROOTFS_PREFIXES = listOf("/workspace", "/skills", "/upload", "/builtin_skills")

internal fun resolveHostPath(raw: String?, defaultDir: String): String? {
    val s = raw?.replace('\\', '/')?.takeIf { it.isNotBlank() } ?: return null
    var p = s
    for (prefix in ROOTFS_PREFIXES) {
        if (p == prefix || p.startsWith(prefix + "/")) {
            p = defaultDir.trimEnd('/') + p.removePrefix(prefix)
            break
        }
    }
    return if (p.startsWith("/")) p else java.io.File(defaultDir, p).path
}

// 精确的危险命令判断：避免 rm -rf /data/... 这类安全路径被误判
private val DANGEROUS_PATTERNS = listOf(
    Regex("""rm\s+-rf\s+/(\s|$|;|&|\|)"""),
    Regex("""rm\s+-rf\s+/\*"""),
    Regex("""rm\s+-rf\s+/(system|data|vendor|product|sdcard|storage)(\s|$|;|&|\|)"""),
    Regex("""\bmkfs(\s|$)"""),
    Regex("""\bdd\s+if="""),
    Regex(""">\s*/dev/block"""),
    Regex("""\breboot(\s|$)"""),
    Regex("""\bshutdown(\s|$)"""),
    Regex("""\bpm\s+uninstall(\s|$)"""),
    Regex("""\bfastboot(\s|$)"""),
    Regex("""\bmv\s+/\*"""),
)
private fun isDangerous(text: String): Boolean = DANGEROUS_PATTERNS.any { it.containsMatchIn(text.lowercase()) }

/**
 * manage_files 的写入目标是否落在当前工作区之外，供 needsApproval 判定是否弹审批。
 * 与 execute 里的路径解析保持一致：相对路径按 defaultDir 解析，绝对路径原样。
 * 只读动作（list/read/search/info/exists）恒 false；copy/move 只看写入目标 dst，
 * 源 path 在工作区外不触发（从外部读文件是合法的）。
 */
private fun manageFilesWritesOutside(
    args: kotlinx.serialization.json.JsonObject,
    defaultDir: String,
): Boolean {
    val action = args["action"]?.jsonPrimitive?.contentOrNull ?: return false
    val writeActions = setOf(
        "write", "delete", "mkdir", "copy", "move",
        "replace", "insert_before", "insert_after", "delete_between", "patch",
    )
    if (action !in writeActions) return false
    val root = runCatching { java.io.File(defaultDir).canonicalPath }.getOrNull() ?: return false
    fun outside(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val resolved = resolveHostPath(raw, defaultDir) ?: return false
        val canon = runCatching { java.io.File(resolved).canonicalPath }.getOrNull() ?: return false
        return canon != root && !canon.startsWith(root + java.io.File.separator)
    }
    if (action == "copy" || action == "move") {
        return outside(args["dst"]?.jsonPrimitive?.contentOrNull)
    }
    return outside(args["path"]?.jsonPrimitive?.contentOrNull) ||
        outside(args["backup_path"]?.jsonPrimitive?.contentOrNull)
}

/** 设备 Shell：root(su) 优先，否则普通权限。命令首词命中扩展 bin 时自动切工具链环境。 */
internal fun buildRunShellTool(
    executor: ShellExecutor,
    defaultDir: String,
    toolchainExecutor: ToolchainExecutor? = null,
    installer: ExtensionInstaller? = null,
): Tool = Tool(
    name = "run_shell",
    description = "在 Android 设备上执行**系统自带**命令（需 root/Shizuku）。" +
        "适用：pm、am、dumpsys、settings、wm、screencap、input、uiautomator、getprop、ls、cat 等 /system/bin 下的命令。 " +
        "**扩展安装的命令（git / python / node / apktool / kotlinc / curl / sqlite3 等）请改用 run_cli**，" +
        "那里有完整的工具链环境（PATH / JAVA_TOOL_OPTIONS / PYTHONPATH / NODE_PATH / SSL_CERT_FILE），" +
        "在 run_shell 里跑会缺少这些变量。 " +
        "默认 cwd 为当前工作区。参数：command、cwd(可选)、timeout_seconds(可选)。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject { put("type", "string"); put("description", "Shell command to run") })
                put("cwd", buildJsonObject { put("type", "string"); put("description", "Working directory (optional)") })
                put("timeout_seconds", buildJsonObject { put("type", "number"); put("description", "Timeout seconds (optional, default 60)") })
            },
            required = listOf("command"),
        )
    },
    needsApproval = { isDangerous(it.toString()) },
    execute = {
        val p = it.jsonObject
        val cmd = p["command"]?.jsonPrimitive?.contentOrNull ?: error("command is required")
        // cwd 可能是相对路径（模型常写 src 或 ./src）。进程当前目录不可预期（root 下是 /），
        // 必须按工作区根目录解析，否则 cd 到错误位置甚至直接失败。
        val cwd = resolveHostPath(p["cwd"]?.jsonPrimitive?.contentOrNull, defaultDir) ?: defaultDir
        val timeoutMs = (p["timeout_seconds"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.times(1000) ?: 60_000.0)
            .toLong().coerceIn(1_000L, 600_000L)
        val mode = executor.preferredMode()
        // 自动分流：命令里出现任一已装扩展的 bin 命令，就用聚合工具链环境执行。
        // 不能只看第一个词：`cd /x && git status` 的首词是 cd，会让 git 落到系统环境，
        // 而扩展二进制缺 LD_LIBRARY_PATH 会直接 CANNOT LINK（实测 libpcre2-8.so not found）。
        // 系统命令（pm/am/dumpsys）不在扩展 bin 里，仍然走系统环境，不受污染。
        val extensionCommands = rememberExtensionCommands(installer)
        // 只看每条子命令的「命令词」，不能看所有 token：`echo git`、`pm list packages | grep git`
        // 只是参数里出现扩展命令名，若整条被判进工具链环境，系统程序会被扩展的 LD_LIBRARY_PATH 污染。
        // 命令词 = 跳过 VAR=value 赋值与 shell 包装词（do/then/xargs/env…）后的第一个词，
        // 这样 `for f in *; do rg $f; done`、`xargs git` 也能正确识别。
        val shellWrappers = setOf(
            "do", "then", "else", "elif", "if", "while", "until",
            "time", "env", "nohup", "xargs", "command", "exec", "nice", "stdbuf", "sudo",
        )
        val useToolchain = toolchainExecutor != null && extensionCommands.isNotEmpty() &&
            cmd.split(Regex("""[;&|\n]+"""))
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any { sub ->
                    val words = sub.split(Regex("""\s+"""))
                        .filter { w -> w.isNotBlank() && !w.contains('=') && w !in shellWrappers }
                    val commandWord = words.firstOrNull()
                        ?.trimStart('$', '(')
                        ?.substringAfterLast('/')
                        ?: ""
                    when {
                        // sh/bash/. /source 执行脚本：脚本内容也要参与分流判定。
                        // 否则 `sh x.sh`（sh 不在扩展命令里）落到系统环境，脚本里的
                        // git/node 等全部 not found（实测 exit 127）。
                        commandWord == "sh" || commandWord == "bash" || commandWord == "source" || commandWord == "." -> {
                            val scriptRaw = words.getOrNull(1)?.trim('"', '\'') ?: ""
                            when {
                                // sh -c 'inline'：内联命令按同样规则判定一层
                                scriptRaw == "-c" -> {
                                    val inline = words.drop(2).joinToString(" ").trim('"', '\'')
                                    inline.split(Regex("""[;&|\n]+""")).map { it.trim() }.filter { it.isNotEmpty() }.any { sub2 ->
                                        val w2 = sub2.split(Regex("""\s+"""))
                                            .filter { it.isNotBlank() && !it.contains('=') && it !in shellWrappers }
                                        (w2.firstOrNull()?.trimStart('$', '(')?.substringAfterLast('/') ?: "") in extensionCommands
                                    }
                                }
                                scriptRaw.isEmpty() -> false
                                else -> {
                                    // 相对脚本按本条命令的 cwd 解析（进程 cwd 不可预期）
                                    val scriptPath = if (scriptRaw.startsWith("/")) scriptRaw
                                    else java.io.File(cwd, scriptRaw).path
                                    scriptHasExtensionCommand(scriptPath, extensionCommands)
                                }
                            }
                        }
                        else -> commandWord in extensionCommands
                    }
                }
        val r = if (useToolchain) {
            val tr = toolchainExecutor.run(cmd, cwd = cwd, timeoutMillis = timeoutMs)
            ShellResult(tr.exitCode, tr.stdout, tr.stderr, tr.timedOut)
        } else {
            executor.execute(cmd, cwd = cwd, timeoutMillis = timeoutMs, mode = mode)
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("mode", if (useToolchain) "toolchain" else mode.name.lowercase())
            put("exit_code", r.exitCode); put("timed_out", r.timedOut)
            // 不在这里截断：完整输出由 ChatToolFactory.truncateOutput 统一处理
            // （超 32KB 存文件 + 4KB 预览），在这里先砍会让存盘的是残本。
            put("stdout", r.stdout)
            put("stderr", r.stderr)
            // 命令不存在时给出下一步：否则模型会把"没装"和"分流环境不对"搞混
            if (r.exitCode == 127 || r.stderr.contains("not found", ignoreCase = true) ||
                r.stderr.contains("inaccessible or not found", ignoreCase = true)
            ) {
                put("hint", "命令未找到。若是扩展命令，先用 env_info {\"check\":[\"<name>\"]} 确认是否已安装。")
            }
        }.toString()))
    }
)

/** 文件管理（list/read/write/delete/mkdir/copy/move/exists/search/info）。 */
internal fun buildManageFilesTool(
    executor: ShellExecutor,
    defaultDir: String,
    fileWriteApproval: Boolean = false,
): Tool = Tool(
    name = "manage_files",
    description = "Manage files on the Android device. Default working area is the current workspace; omitted or relative paths resolve inside it. Actions: list, read, write, delete, mkdir, copy, move, exists, search, info, replace, insert_before, insert_after, delete_between, patch. Edit actions use pure Kotlin exact replacement (no shell/toolchain). Params: action(required), path, dst, content, old, new, anchor, start, end, patches, expected_count, backup_path, dry_run, glob, max_files, include_ignored. BATCH: pass glob (e.g. \"**/*.kt\") to apply the action to every matching file under path. Supports replace/patch/insert_before/insert_after/delete_between/delete/copy/move. One file failing does not abort the rest. max_files default 200 (hard cap 2000).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject { put("type", "string"); put("description", "list|read|write|delete|mkdir|copy|move|exists|search|info|replace|insert_before|insert_after|delete_between|patch") })
                put("path", buildJsonObject { put("type", "string"); put("description", "Target path") })
                put("dst", buildJsonObject { put("type", "string"); put("description", "Destination (copy/move/backup_path)") })
                put("content", buildJsonObject { put("type", "string"); put("description", "Text content (write) / search pattern") })
                put("old", buildJsonObject { put("type", "string"); put("description", "Exact text to replace") })
                put("new", buildJsonObject { put("type", "string"); put("description", "Replacement / inserted text") })
                put("anchor", buildJsonObject { put("type", "string"); put("description", "Unique anchor text for insert_before/after") })
                put("start", buildJsonObject { put("type", "string"); put("description", "Start marker for delete_between") })
                put("end", buildJsonObject { put("type", "string"); put("description", "End marker for delete_between") })
                put("patches", buildJsonObject { put("type", "array"); put("description", "Array of edit patches for patch action") })
                put("expected_count", buildJsonObject { put("type", "number"); put("description", "Expected match count, default 1") })
                put("glob", buildJsonObject {
                    put("type", "string")
                    put("description", "Batch mode: glob matching files relative to path (e.g. \"**/*.kt\", \"src/*.xml\"). Requires path to be a directory.")
                })
                put("max_files", buildJsonObject {
                    put("type", "number")
                    put("description", "Batch mode: max files to process (default 200, hard cap 2000)")
                })
                put("include_ignored", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Batch mode: also descend into .git/node_modules/build/.gradle (default false)")
                })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { args ->
        // 文件写入审批独立于设备命令审批：
        // 关闭 → 所有目录自由读写，完全不拦截（与设备命令审批关闭时一致）；
        // 打开 → 写到当前工作区之外，或危险文件动作，需要审批。
        fileWriteApproval &&
            (isDangerous(args.toString()) || manageFilesWritesOutside(args.jsonObject, defaultDir))
    },
    execute = execute@ {
        val p = it.jsonObject
        val action = p["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        // ShellExecutor 的 root 进程初始目录是 /。文件工具的相对路径必须从默认工作区解析，
        // 否则像 write { path: "a.txt" } 会错误写到 /a.txt 并因只读而失败。
        fun resolveWorkspacePath(raw: String): String =
            resolveHostPath(raw, defaultDir) ?: defaultDir
        // cp/mv（toybox）不拒绝「目标在源目录内部」：cp -rf a a/b/inner 会无限递归
        // （实测产生 1009 层嵌套目录；目录里若有大文件会成倍复制）。这里先挡住。
        fun ensureNotNested(srcPath: String, dstPath: String, verb: String) {
            val srcCanon = runCatching { java.io.File(srcPath).canonicalPath }.getOrNull() ?: return
            val dstCanon = runCatching { java.io.File(dstPath).canonicalPath }.getOrNull() ?: return
            if (dstCanon == srcCanon || dstCanon.startsWith(srcCanon + java.io.File.separator)) {
                error("不能把路径${verb}到它自己的子目录里（会无限递归）")
            }
        }
        // 写入边界由 needsApproval 接管（fileWriteApproval 开关）；审批关闭时所有目录自由读写。
        val path = resolveHostPath(p["path"]?.jsonPrimitive?.contentOrNull, defaultDir)
        val dst = resolveHostPath(p["dst"]?.jsonPrimitive?.contentOrNull, defaultDir)
        val content = p["content"]?.jsonPrimitive?.contentOrNull

        // 批量模式参数（glob 非空即启用批量）
        val glob = p["glob"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val maxFiles = (p["max_files"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: BatchFileTools.DEFAULT_MAX_FILES).coerceIn(1, BatchFileTools.HARD_MAX_FILES)
        val includeIgnored = p["include_ignored"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: false

        // 精确编辑动作：纯 Kotlin 实现，不走 shell / 工具链，避免 PATH 与转义问题。
        if (FileEditTools.isEditAction(action)) {
            val expected = p["expected_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
            val dry = p["dry_run"]?.jsonPrimitive?.contentOrNull?.equals("true", true) == true
            val backupRaw = p["backup_path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val backup = backupRaw?.let { java.io.File(resolveWorkspacePath(it)) }

            fun str(key: String): String? = p[key]?.jsonPrimitive?.contentOrNull
            val patches = if (action == "patch") {
                val arr = p["patches"]?.jsonArray ?: error("patches is required for patch")
                FileEditTools.patchFromJsonArray(arr)
            } else {
                listOf(
                    FileEditTools.EditPatch(
                        action = action,
                        old = str("old"),
                        new = str("new"),
                        anchor = str("anchor"),
                        start = str("start"),
                        end = str("end"),
                        expectedCount = expected,
                    )
                )
            }
            // 批量编辑：path 作根目录，glob 选文件，逐文件执行，单文件失败不中断
            if (glob != null) {
                val root = java.io.File(path ?: defaultDir)
                require(root.isDirectory) { "batch edit requires path to be a directory: ${root.absolutePath}" }
                val files = BatchFileTools.collectFiles(root, glob, maxFiles + 1, includeIgnored)
                val truncated = files.size > maxFiles
                val targets = files.take(maxFiles)
                val results = targets.map { file ->
                    runCatching { FileEditTools.edit(file, action, patches, backup, dry) }
                        .fold(
                            onSuccess = { r ->
                                BatchFileTools.ItemResult(
                                    path = file.absolutePath,
                                    ok = r.changed,
                                    detail = "${r.message} matched=${r.matched} ${r.beforeLength}->${r.afterLength}",
                                )
                            },
                            onFailure = { e ->
                                BatchFileTools.ItemResult(
                                    path = file.absolutePath,
                                    ok = false,
                                    detail = e.message ?: e.javaClass.simpleName,
                                )
                            },
                        )
                }
                val okCount = results.count { it.ok }
                return@execute listOf(UIMessagePart.Text(buildJsonObject {
                    put("action", action)
                    put("mode", "kotlin-batch")
                    put("glob", glob)
                    put("root", root.absolutePath)
                    put("scanned", targets.size)
                    put("changed_files", okCount)
                    put("failed_files", results.size - okCount)
                    if (truncated) put("truncated", "more than $maxFiles files matched; narrow the glob or raise max_files")
                    put("results", buildJsonArray {
                        results.forEach { r ->
                            add(buildJsonObject {
                                put("path", r.path)
                                put("ok", r.ok)
                                put("detail", r.detail)
                            })
                        }
                    })
                }.toString()))
            }

            val target = java.io.File(path ?: error("path is required for edit action"))
            val result = FileEditTools.edit(target, action, patches, backup, dry)
            return@execute listOf(UIMessagePart.Text(buildJsonObject {
                put("action", action)
                put("mode", "kotlin")
                put("path", target.absolutePath)
                put("changed", result.changed)
                put("matched", result.matched)
                put("before_length", result.beforeLength)
                put("after_length", result.afterLength)
                put("message", result.message)
            }.toString()))
        }

        val mode = executor.preferredMode()

        // 批量 delete / copy / move：glob 展开后逐个执行（单文件失败不中断）
        if (glob != null && (action == "delete" || action == "copy" || action == "move")) {
            val root = java.io.File(path ?: defaultDir)
            require(root.isDirectory) { "batch $action requires path to be a directory: ${root.absolutePath}" }
            val dstDir = if (action == "delete") null
                else java.io.File(dst ?: defaultDir)
            val files = BatchFileTools.collectFiles(root, glob, maxFiles + 1, includeIgnored)
            val truncated = files.size > maxFiles
            val targets = files.take(maxFiles)
            val results = targets.map { file ->
                runCatching {
                    if (action == "delete") {
                        if (!file.delete()) error("delete failed")
                        BatchFileTools.ItemResult(file.absolutePath, true, "deleted")
                    } else {
                        val rel = file.relativeTo(root).path
                        val out = java.io.File(dstDir!!, rel)
                        val srcCanon = file.canonicalPath
                        val dstCanon = runCatching { out.canonicalPath }.getOrNull() ?: out.absolutePath
                        if (dstCanon == srcCanon || dstCanon.startsWith(srcCanon + java.io.File.separator)) {
                            error("destination inside source")
                        }
                        out.parentFile?.mkdirs()
                        if (action == "copy") {
                            file.copyTo(out, overwrite = true)
                        } else {
                            if (!file.renameTo(out)) {
                                file.copyTo(out, overwrite = true)
                                if (!file.delete()) error("copied but source delete failed")
                            }
                        }
                        BatchFileTools.ItemResult(file.absolutePath, true, "-> ${out.absolutePath}")
                    }
                }.getOrElse { e ->
                    BatchFileTools.ItemResult(
                        path = file.absolutePath,
                        ok = false,
                        detail = e.message ?: e.javaClass.simpleName,
                    )
                }
            }
            val okCount = results.count { it.ok }
            return@execute listOf(UIMessagePart.Text(buildJsonObject {
                put("action", action)
                put("mode", "kotlin-batch")
                put("glob", glob)
                put("root", root.absolutePath)
                dstDir?.let { put("dst", it.absolutePath) }
                put("scanned", targets.size)
                put("succeeded", okCount)
                put("failed", results.size - okCount)
                if (truncated) put("truncated", "more than $maxFiles files matched; narrow the glob or raise max_files")
                put("results", buildJsonArray {
                    results.forEach { r ->
                        add(buildJsonObject {
                            put("path", r.path)
                            put("ok", r.ok)
                            put("detail", r.detail)
                        })
                    }
                })
            }.toString()))
        }

        if (action == "search") {
            // search 用纯 Kotlin 实现（不依赖系统 grep）
            val pattern = content ?: error("content/pattern required for search")
            val searchPath = path ?: defaultDir
            val output = searchFiles(searchPath, pattern, include = null, maxResults = 200, caseSensitive = false)
            listOf(UIMessagePart.Text(buildJsonObject {
                put("action", action); put("mode", "kotlin"); put("exit_code", 0); put("output", output)
            }.toString()))
        } else if (action == "write") {
            // 内容一律走 stdin：su -c / sh -c 的单个参数上限只有 128KB，
            // 把 base64 拼进命令行写大文件必然 Argument list too long。
            // 命令本身保持常量长度，与文件大小无关。
            val pth = path ?: error("path is required for write")
            val bytes = (content ?: "").toByteArray(Charsets.UTF_8)
            val parent = pth.substringBeforeLast('/', "")
            val mkdir = if (parent.isNotBlank()) "mkdir -p ${parent.shellQuote()}; " else ""
            val cmd = "${mkdir}base64 -d > ${pth.shellQuote()} 2>/dev/null && echo WROTE_OK || { echo WRITE_FAILED; false; }"
            val r = executor.execute(
                cmd,
                timeoutMillis = 120_000,
                mode = mode,
                stdin = Base64.encodeToString(bytes, Base64.NO_WRAP).toByteArray(Charsets.UTF_8),
            )
            listOf(UIMessagePart.Text(buildJsonObject {
                put("action", action); put("mode", mode.name.lowercase()); put("exit_code", r.exitCode)
                put("output", r.output)
            }.toString()))
        } else {
        val cmd: String = when (action) {
            "list" -> "ls -la ${(path ?: defaultDir).shellQuote()} 2>&1"
            "read" -> {
                val pth = path ?: defaultDir
                val q = pth.shellQuote()
                // 目录/不存在必须以非零退出：否则 exit_code=0，模型会把「Is a directory」
                // 这类错误输出当成文件正文。
                // 不在 shell 里砍输出：完整内容读出后由 ChatToolFactory.truncateOutput 统一处理
                // （超 32KB 存文件 + 4KB 预览），这里先 head 会让存盘的是残本。
                // 超 8MB 直接拒绝并给替代读法（对齐官方 workspace_read_file 的 MAX_READ_FILE_BYTES）。
                "if [ -d $q ]; then echo '[error] path is a directory'; exit 1; fi; " +
                    "if [ ! -e $q ]; then echo '[error] file not found'; exit 1; fi; " +
                    "sz=\$(wc -c < $q 2>/dev/null || echo 0); " +
                    "if [ \"\$sz\" -gt 8388608 ] 2>/dev/null; then " +
                    "echo \"[error] File is too large to read (\$sz bytes, max 8MB). Use shell commands like head, tail, or grep to read parts of it.\"; exit 1; fi; " +
                    "cat $q 2>&1"
            }
            "delete" -> "rm -rf ${(path ?: error("path is required for delete")).shellQuote()} 2>&1 && echo DELETED || { echo DELETE_FAILED; false; }"
            "copy" -> {
                val src = path ?: error("path required")
                val d = dst ?: error("dst required")
                ensureNotNested(src, d, "复制")
                "cp -rf ${src.shellQuote()} ${d.shellQuote()} 2>&1 && echo COPIED || { echo COPY_FAILED; false; }"
            }
            "mkdir" -> "mkdir -p ${(path ?: defaultDir).shellQuote()} 2>&1 && echo MKDIR_OK || { echo MKDIR_FAILED; false; }"
            "move" -> {
                val src = path ?: error("path required")
                val d = dst ?: error("dst required")
                ensureNotNested(src, d, "移动")
                "mv -f ${src.shellQuote()} ${d.shellQuote()} 2>&1 && echo MOVED || { echo MOVE_FAILED; false; }"
            }
            "exists" -> "test -e ${(path ?: defaultDir).shellQuote()} && echo YES || echo NO"
            "info" -> "ls -ld ${(path ?: defaultDir).shellQuote()} 2>&1 && true || { echo INFO_FAILED; false; }"
            else -> error("unknown action: $action")
        }
        val r = executor.execute(cmd, timeoutMillis = 120_000, mode = mode)
        listOf(UIMessagePart.Text(buildJsonObject {
            put("action", action); put("mode", mode.name.lowercase()); put("exit_code", r.exitCode); put("output", r.output)
        }.toString()))
        }
    }
)
