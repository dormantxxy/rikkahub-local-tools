package me.rerere.rikkahub.data.ai.tools.local

import java.io.File

/**
 * manage_files 的批量操作支持：用 glob 匹配一组文件，对每个文件执行同一动作。
 *
 * 设计约束：
 * - 单个文件失败不中断整体，逐条收集结果（否则一个文件匹配数不对，整批都白做）。
 * - 必须限制文件数：glob 写成 `**` 之类会命中整棵树，误操作代价太大。
 * - 默认跳过 .git / node_modules / build 等目录，避免改到构建产物和依赖。
 */
internal object BatchFileTools {

    /** 默认最多处理文件数。 */
    const val DEFAULT_MAX_FILES = 200

    /** 硬上限：即使模型传了更大的值也不超过这个数。 */
    const val HARD_MAX_FILES = 2000

    data class ItemResult(
        val path: String,
        val ok: Boolean,
        val detail: String,
    )

    /** 默认跳过的目录名（构建产物、依赖、VCS 元数据）。 */
    private val SKIP_DIRS = setOf(
        ".git", "node_modules", "build", ".gradle", ".kotlin", ".idea", ".cxx", "__pycache__", ".tool_outputs",
    )

    // glob -> 正则。匹配「相对根目录的路径」。
    //   `**` 跨目录（`**` 加斜杠加 `*.kt` 命中任意层级）
    //   `*`  不跨目录（`*.kt` 只命中根目录下的）
    //   `?`  单个非分隔符字符
    fun globToPathRegex(glob: String): Regex {
        val sb = StringBuilder()
        var i = 0
        while (i < glob.length) {
            val ch = glob[i]
            when {
                ch == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                    sb.append(".*")
                    i += 2
                    // `**/` 里的斜杠已被 `.*` 覆盖，跳过避免多要求一级目录
                    if (i < glob.length && glob[i] == '/') i++
                }
                ch == '*' -> { sb.append("[^/]*"); i++ }
                ch == '?' -> { sb.append("[^/]"); i++ }
                ch in ".()+{}^$|\\[]" -> { sb.append('\\').append(ch); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        return Regex("^$sb$", RegexOption.IGNORE_CASE)
    }

    /**
     * 按 glob 收集文件。root 必须是目录。
     * 返回最多 maxFiles 个文件；调用方传 maxFiles + 1 可判断是否被截断。
     */
    fun collectFiles(
        root: File,
        glob: String,
        maxFiles: Int,
        includeIgnored: Boolean,
    ): List<File> {
        val regex = globToPathRegex(glob)
        val limit = maxFiles.coerceIn(1, HARD_MAX_FILES)
        return root.walkTopDown()
            .onEnter { dir ->
                // 根目录本身必须进入，否则一个文件都遍历不到
                dir == root || includeIgnored || dir.name !in SKIP_DIRS
            }
            .filter { it.isFile }
            .filter { file ->
                val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
                regex.matches(rel)
            }
            .take(limit)
            .toList()
    }
}
