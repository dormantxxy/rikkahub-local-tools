package me.rerere.rikkahub.data.localtools

import android.content.Context
import java.io.File

/** 统一 prefix 环境下的一体化工具链配置。 */
data class ToolchainEnv(
    val prefix: String,
    val path: String,
    val ldLibraryPath: String,
    val home: String,
    val tmp: String,
    val workDir: String,
    val binDirs: List<String>,
    val libDirs: List<String>,
    val envVars: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean get() = binDirs.isEmpty() && libDirs.isEmpty()
}

object ToolchainEnvironment {
    const val HOST_PATH =
        "/sbin:/system/bin:/system/xbin:/system/sbin:/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin"

    /**
     * Android platform stub 库：这些是 NDK 编译用的桩库，sdk 里本来就不该出现在运行时
     * LD_LIBRARY_PATH 里。它们与 /system/lib64 同名，会拦截系统二进制（如 screencap
     * 依赖 libjnigraphics → libandroid）的库解析，报 CANNOT LINK（实测）。
     * termux.libandroid.stub 这类包把它们当实体文件装进 prefix/lib，过去的
     * removeSystemShadowedLinks() 只清软链、漏了实体文件，所以改用「干净库目录」隔离。
     */
    private val PLATFORM_STUB_LIBS = setOf(
        "libandroid.so", "libbinder_ndk.so", "libOpenSLES.so", "libmediandk.so",
        "libEGL.so", "libGLESv2.so", "libGLESv3.so", "libvulkan.so",
    )

    /**
     * 构造一个「干净的运行时库目录」：把 prefix/lib 下所有库软链到这里，
     * 但排除 [PLATFORM_STUB_LIBS] 以及 owner 属于 *stub 包* 的库。
     * 原库文件保持不动 —— termux 的 curl 依赖 prefix 的 libcurl.so（系统版符号不足），
     * 直接删同名库会破坏它（实测）。LD_LIBRARY_PATH 指向本目录即可兼得：
     * 系统二进制不再被 stub 污染，termux 程序仍能找到真实库。
     */
    fun runtimeLibDir(prefix: File, installer: ExtensionInstaller): File {
        val lib = File(prefix, "lib")
        val rt = File(prefix, ".runtime-lib")
        if (!lib.isDirectory) return lib

        val excluded = PLATFORM_STUB_LIBS.toMutableSet()
        runCatching {
            installer.prefixManager.owners().entries.forEach { (rel, owner) ->
                if (rel.startsWith("lib/") && owner.owner.contains("stub", ignoreCase = true)) {
                    excluded += rel.substringAfterLast('/')
                }
            }
        }
        val libs = lib.listFiles()?.filter { f ->
            (f.name.endsWith(".so") || f.name.contains(".so.")) && f.name !in excluded
        } ?: emptyList()

        // 软链数量一致就复用，避免每次 build() 都重建（装/卸载扩展后数量变化会自动重建）
        if (rt.isDirectory && (rt.listFiles()?.size ?: -1) == libs.size) return rt
        runCatching {
            rt.listFiles()?.forEach { runCatching { it.delete() } }
        }
        rt.mkdirs()
        libs.forEach { src ->
            runCatching {
                java.nio.file.Files.createSymbolicLink(File(rt, src.name).toPath(), src.toPath())
            }
        }
        return rt
    }

    fun workDir(context: Context): File =
        File(context.filesDir, "RikkaHub").apply { mkdirs() }

    /**
     * Termux 包的第二种可执行文件布局：不放在 bin/，而是放在 lib/xxx/bin 或 opt/xxx/bin。
     *
     * 典型：openjdk-21 的 29 个工具全在 lib/jvm/java-21-openjdk/bin，只有 java 被提升到 bin/；
     * pypy3 的 pypy、pypy3.11、python3.11 只在 opt/pypy3/bin。这些目录不在 PATH 里时，
     * javac/jar/keytool/jshell 等命令全部不可见（实测）。
     *
     * 只扫描固定层级（lib/<name>/bin、opt/<name>/bin、lib/<a>/<b>/bin），不做深递归，
     * 避免把 node_modules/.bin 之类塞进 PATH，也保证 PATH 长度可控。
     */
    fun extraBinDirs(prefix: File): List<File> {
        val roots = listOf("lib", "opt").map { File(prefix, it) }.filter { it.isDirectory }
        val found = LinkedHashSet<File>()
        // node_modules 下是 npm 的内部脚本目录，不是用户命令，排除
        fun File.isUsableBin(): Boolean = isDirectory && parentFile?.name != "node_modules"
        roots.forEach { root ->
            root.listFiles()?.forEach { first ->
                if (!first.isDirectory || first.name == "node_modules") return@forEach
                File(first, "bin").takeIf { it.isUsableBin() }?.let { found += it }
                // lib/jvm/java-21-openjdk/bin 这种二级布局
                first.listFiles()?.forEach { second ->
                    if (!second.isDirectory || second.name == "node_modules") return@forEach
                    File(second, "bin").takeIf { it.isUsableBin() }?.let { found += it }
                }
            }
        }
        return found.toList()
    }

    fun baseEnvVars(context: Context, projectRoot: String? = null): Map<String, String> {
        val base = workDir(context)
        val home = File(base, ".home").apply { mkdirs() }
        val tmp = File(base, ".tmp").apply { mkdirs() }
        fun sub(name: String): String = File(tmp, name).apply { mkdirs() }.absolutePath
        val gitConfig = File(base, ".mobicode/gitconfig").apply {
            parentFile?.mkdirs()
            if (!exists()) {
                runCatching {
                    writeText("[init]\n    defaultBranch = main\n[core]\n    autocrlf = false\n[safe]\n    directory = *\n")
                }
            }
        }
        return linkedMapOf(
            "HOME" to home.absolutePath,
            "TMPDIR" to tmp.absolutePath,
            // JVM 只认 java.io.tmpdir 属性，不读 TMPDIR 环境变量。
            // Termux 版 JDK 把该属性硬编码成 /data/data/com.termux/files/usr/tmp/，
            // 而本项目跑在 me.rerere.rikkahub 的前缀下，那个路径不存在 —— 于是
            // apktool b 直接 java.io.IOException: No such file or directory 崩掉，
            // kotlinc / d2j-dex2jar 每次刷 jansi 加载失败的噪音（实测）。
            // JAVA_TOOL_OPTIONS 会被 JVM 自动读取并前置到命令行参数，一处覆盖全部 JVM 工具。
            "JAVA_TOOL_OPTIONS" to "-Djava.io.tmpdir=${tmp.absolutePath}",
            "GOTMPDIR" to sub("go-tmp"),
            "GOCACHE" to sub("go-cache"),
            "GOMODCACHE" to sub("go-mod-cache"),
            "CARGO_HOME" to sub("cargo-home"),
            "MOBICODE_PROJECT_ROOT" to (projectRoot ?: base.absolutePath),
            "MOBICODE_EXEC_DIR" to (projectRoot ?: base.absolutePath),
            "GIT_CONFIG_NOSYSTEM" to "1",
            "GIT_CONFIG_GLOBAL" to gitConfig.absolutePath,
        )
    }

    /**
     * 统一 prefix 环境：所有变量只基于 $PREFIX，不再遍历每个扩展 payload。
     * PATH/LD_LIBRARY_PATH 短且稳定，模型侧 token 更少。
     */
    fun build(
        context: Context,
        installer: ExtensionInstaller,
        projectRoot: String? = null,
    ): ToolchainEnv {
        val pm = installer.prefixManager
        val prefix = pm.prefix
        val prefixPath = prefix.absolutePath
        val base = workDir(context)
        val home = File(base, ".home").apply { mkdirs() }
        val tmp = File(base, ".tmp").apply { mkdirs() }

        val binDir = pm.binDir.absolutePath
        val libDir = pm.libDir.absolutePath
        // Android platform stub 库（libandroid/libbinder_ndk 等）会拦截系统二进制的库解析，
        // 用过滤后的运行时库目录作为 LD_LIBRARY_PATH，原库文件不动（curl 依赖 prefix 的 libcurl.so）。
        val runtimeLib = runtimeLibDir(prefix, installer).absolutePath

        // bin/ 之外的工具目录（lib/jvm/*/bin、opt/*/bin 等），必须在 bin/ 之后，保证同名命令以 bin/ 为准
        val extraBins = extraBinDirs(prefix).map { it.absolutePath }

        val envVars = LinkedHashMap<String, String>()
        envVars.putAll(baseEnvVars(context, projectRoot))
        envVars["PREFIX"] = prefixPath
        envVars["PATH"] = (listOf(binDir) + extraBins + HOST_PATH).joinToString(":")
        envVars["LD_LIBRARY_PATH"] = runtimeLib
        envVars["LIBRARY_PATH"] = libDir

        // Python site-packages（统一 prefix 下只有少数几个）
        val pySites = File(libDir).listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("python3") }
            ?.map { File(it, "site-packages") }?.filter { it.isDirectory }
            ?: emptyList()
        if (pySites.isNotEmpty()) envVars["PYTHONPATH"] = pySites.joinToString(":") { it.absolutePath }

        // Perl @INC
        val perlRoot = File(libDir, "perl5")
        val perlDirs = mutableListOf<File>()
        perlRoot.listFiles()?.filter { it.isDirectory }?.forEach { ver ->
            perlDirs += ver
            File(ver, "aarch64-android").takeIf { it.isDirectory }?.let { perlDirs += it }
        }
        if (perlDirs.isNotEmpty()) envVars["PERL5LIB"] = perlDirs.joinToString(":") { it.absolutePath }

        // Node
        val nodeModules = File(libDir, "node_modules")
        if (nodeModules.isDirectory) envVars["NODE_PATH"] = nodeModules.absolutePath

        // Git
        val gitExec = File(prefix, "libexec/git-core")
        if (gitExec.isDirectory) {
            envVars["GIT_EXEC_PATH"] = gitExec.absolutePath
        }
        envVars["GIT_TEMPLATE_DIR"] = File(base, ".tmp/git-templates").apply { mkdirs() }.absolutePath

        // CA 证书：优先 prefix 内 etc/tls/cert.pem
        val caCert = File(prefix, "etc/tls/cert.pem").takeIf { it.isFile }
        if (caCert != null) {
            envVars["SSL_CERT_FILE"] = caCert.absolutePath
            envVars["CURL_CA_BUNDLE"] = caCert.absolutePath
            envVars["GIT_SSL_CAINFO"] = caCert.absolutePath
        }

        return ToolchainEnv(
            prefix = prefixPath,
            path = envVars["PATH"] ?: HOST_PATH,
            ldLibraryPath = runtimeLib,
            home = home.absolutePath,
            tmp = tmp.absolutePath,
            workDir = base.absolutePath,
            binDirs = listOf(binDir) + extraBins,
            libDirs = listOf(libDir),
            envVars = envVars,
        )
    }
}
