package me.rerere.rikkahub.data.localtools.github

import kotlinx.serialization.json.JsonElement
import okhttp3.Headers

/** repo 参数归一化失败（含区分诊断，直接回传给模型）。 */
class GithubRepoException(message: String) : IllegalArgumentException(message)

/** 一次 GitHub REST 响应的统一封装；失败也返回响应对象，body 为单行中文诊断。 */
data class GithubResponse(
    val status: Int,
    val headers: Headers,
    val body: String,
    val json: JsonElement? = null,
) {
    val ok: Boolean get() = status in 200..299
}

/** 工具目录中的一项，供设置页 GitHub 卡片展开区显示（单一来源）。 */
data class GithubToolInfo(
    val name: String,
    val actions: List<String>,
    val description: String,
    val write: Boolean,
)
