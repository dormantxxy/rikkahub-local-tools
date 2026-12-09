package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 纯 Kotlin 文件编辑辅助：不依赖 shell、不经过工具链。
 * 所有编辑都要求精确匹配；匹配数量不符合就拒绝写入，避免误改。
 */
internal object FileEditTools {

    data class EditPatch(
        val action: String,
        val old: String? = null,
        val new: String? = null,
        val anchor: String? = null,
        val start: String? = null,
        val end: String? = null,
        val expectedCount: Int = 1,
    )

    data class EditResult(
        val changed: Boolean,
        val matched: Int,
        val beforeLength: Int,
        val afterLength: Int,
        val message: String,
    )

    fun isEditAction(action: String): Boolean = when (action) {
        "replace", "insert_before", "insert_after", "delete_between", "patch" -> true
        else -> false
    }

    private fun decode(value: String?, base64: String?): String? {
        if (!base64.isNullOrEmpty()) {
            return String(Base64.getDecoder().decode(base64), Charsets.UTF_8)
        }
        return value
    }

    private fun countOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (true) {
            val found = text.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }

    /**
     * 执行编辑。path 必须已由调用方解析为绝对路径。
     * patches 为 patch 动作的多段编辑；其它动作传单段即可。
     */
    fun edit(
        path: File,
        action: String,
        patches: List<EditPatch>,
        backupPath: File? = null,
        dryRun: Boolean = false,
    ): EditResult {
        if (!path.isFile) error("file not found: ${path.absolutePath}")
        val before = path.readText(Charsets.UTF_8)
        val beforeLen = before.length

        var text = before
        var totalMatched = 0

        for (p in patches) {
            when (p.action) {
                "replace" -> {
                    val old = p.old ?: error("replace requires old")
                    val new = p.new ?: error("replace requires new")
                    val cnt = countOccurrences(text, old)
                    if (cnt != p.expectedCount) {
                        error("replace matched $cnt occurrences, expected ${p.expectedCount}")
                    }
                    text = text.replace(old, new)
                    totalMatched += cnt
                }

                "insert_before", "insert_after" -> {
                    val anchor = p.anchor ?: error("$action requires anchor")
                    val insert = p.new ?: error("$action requires new")
                    val cnt = countOccurrences(text, anchor)
                    if (cnt != p.expectedCount) {
                        error("$action anchor matched $cnt occurrences, expected ${p.expectedCount}")
                    }
                    // insert_after 语义：在锚点「所在行之后」插入，必须另起一行。
                    // 之前直接 anchor + insert 会把内容拼到锚点行尾（实测 AA\nBB\nCC 插 INS 得到 BBINS），
                    // 与 insert_before 的行为不对称。统一 trim 掉内容首尾换行后，
                    // 按「插入内容 + 一个换行 + 锚点」或「锚点 + 一个换行 + 插入内容」拼接，
                    // 保证不粘连、也不产生多余空行（insert_before 原行为保持不变）。
                    text = if (p.action == "insert_before") {
                        text.replace(anchor, insert.trim('\n') + "\n" + anchor)
                    } else {
                        text.replace(anchor, anchor + "\n" + insert.trim('\n'))
                    }
                    totalMatched += cnt
                }

                "delete_between" -> {
                    val a = p.start ?: error("delete_between requires start")
                    val b = p.end ?: error("delete_between requires end")
                    val cntA = countOccurrences(text, a)
                    val cntB = countOccurrences(text, b)
                    if (cntA != p.expectedCount) error("start matched $cntA occurrences, expected ${p.expectedCount}")
                    if (cntB != p.expectedCount) error("end matched $cntB occurrences, expected ${p.expectedCount}")
                    val i = text.indexOf(a)
                    val j = text.indexOf(b, i + a.length)
                    if (i < 0 || j < 0) error("start/end order invalid")
                    val removed = text.substring(i, j + b.length)
                    text = text.replace(removed, "")
                    totalMatched += 1
                }

                else -> error("unknown edit action: ${p.action}")
            }
        }

        val changed = text != before
        if (!dryRun && changed) {
            if (backupPath != null) {
                backupPath.parentFile?.mkdirs()
                path.copyTo(backupPath, overwrite = true)
            }
            path.writeText(text, Charsets.UTF_8)
        }

        return EditResult(
            changed = changed,
            matched = totalMatched,
            beforeLength = beforeLen,
            afterLength = text.length,
            message = if (dryRun) "dry_run" else if (changed) "ok" else "no_change",
        )
    }

    fun patchFromJsonArray(arr: JsonArray): List<EditPatch> {
        return arr.map { el ->
            val o = el.jsonObject
            EditPatch(
                action = o["action"]?.jsonPrimitive?.content ?: "replace",
                old = decode(
                    o["old"]?.jsonPrimitive?.content,
                    o["old_base64"]?.jsonPrimitive?.content
                ),
                new = decode(
                    o["new"]?.jsonPrimitive?.content,
                    o["new_base64"]?.jsonPrimitive?.content
                ),
                anchor = decode(
                    o["anchor"]?.jsonPrimitive?.content,
                    o["anchor_base64"]?.jsonPrimitive?.content
                ),
                start = decode(
                    o["start"]?.jsonPrimitive?.content,
                    o["start_base64"]?.jsonPrimitive?.content
                ),
                end = decode(
                    o["end"]?.jsonPrimitive?.content,
                    o["end_base64"]?.jsonPrimitive?.content
                ),
                expectedCount = o["expected_count"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1,
            )
        }
    }
}
