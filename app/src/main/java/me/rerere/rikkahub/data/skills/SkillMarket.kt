package me.rerere.rikkahub.data.skills

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * CherryIN Skills 市场（https://skills.cherryin.ai）的只读客户端。
 *
 * 用的是站点的 tRPC 接口（参数从站点前端 JS 里核对过）：
 * - skill.catalogPage：搜索/分类分页（sort=popular/newest/name_asc，mobileSupport=supported，tag=企业版）
 * - skill.catalogCategories：分类列表
 * - skill.getById：技能详情（含 SKILL.md 原文）
 * - /api/skills/<id>/download：技能包 zip
 *
 * 网络策略：全局 OkHttpClient 的 readTimeout 是 10 分钟（给模型长连接用），接口挂住时界面会
 * 长时间无响应，所以这里用 newBuilder() 派生带短超时的独立客户端；请求支持协程取消
 * （切搜索词/离开页面立刻取消旧请求），超时/断网/5xx 自动重试一次，错误统一转成中文提示。
 */
class SkillMarket(client: OkHttpClient) {
    /** 市场接口用：连不上 10 秒、15 秒没数据判超时、整次请求最多 20 秒 */
    private val apiClient: OkHttpClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 技能包下载用：20 秒没读到新数据才判超时，不限制总时长（20MB 慢网也能下完） */
    private val downloadClient: OkHttpClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        // 接口里有的字段会显式返回 null（如 description.zh），按默认值处理而不是反序列化失败
        coerceInputValues = true
    }

    @Serializable
    data class Localized(val en: String? = null, val zh: String? = null) {
        fun text(): String = zh?.takeIf { it.isNotBlank() } ?: en.orEmpty()
    }

    /** 排序方式（站点参数值） */
    enum class Sort(val api: String, val label: String) {
        POPULAR("popular", "最热"),
        NEWEST("newest", "最新"),
        NAME("name_asc", "名称"),
    }

    @Serializable
    data class Item(
        val id: String = "",
        val name: Localized = Localized(),
        val description: Localized = Localized(),
        val domain: String = "",
        val author: String = "",
        val version: String = "",
        val tags: List<String> = emptyList(),
        val mobileSupport: String = "",
        val packageName: String = "",
        val packageSize: Long = 0,
        val hasPackage: Boolean = false,
        val downloads: Int = 0,
        val releaseDate: String = "",
        val sourceUrl: String = "",
    ) {
        val isEnterprise: Boolean get() = "企业版" in tags
        val supportsMobile: Boolean get() = mobileSupport == "supported"
        val isCurated: Boolean get() = !SKILLHUB_SOURCE.matches(sourceUrl)
    }

    @Serializable
    data class Page(
        val items: List<Item> = emptyList(),
        val total: Int = 0,
        val nextCursor: String? = null,
    )

    @Serializable
    data class Category(val id: String = "", val count: Int = 0)

    @Serializable
    data class Detail(
        val id: String = "",
        val name: Localized = Localized(),
        val description: Localized = Localized(),
        val domain: String = "",
        val author: String = "",
        val version: String = "",
        val tags: List<String> = emptyList(),
        val mobileSupport: String = "",
        val packageName: String = "",
        val packageSize: Long = 0,
        val hasPackage: Boolean = false,
        val downloads: Int = 0,
        val releaseDate: String = "",
        val sourceUrl: String = "",
        val skillMd: String = "",
    ) {
        val isEnterprise: Boolean get() = "企业版" in tags
        val supportsMobile: Boolean get() = mobileSupport == "supported"
        val isCurated: Boolean get() = !SKILLHUB_SOURCE.matches(sourceUrl)
    }

    /** 搜索 / 分页；[query] 为空时就是按分类浏览。q 会同时匹配技能名称、作者和标签 */
    suspend fun search(
        query: String = "",
        category: String? = null,
        cursor: String? = null,
        sort: Sort = Sort.POPULAR,
        mobileOnly: Boolean = false,
        enterpriseOnly: Boolean = false,
        limit: Int = 30,
    ): Page = withContext(Dispatchers.IO) {
        val input = buildJsonObject {
            put("limit", limit)
            put("locale", "zh")
            put("sort", sort.api)
            if (query.isNotBlank()) put("q", query)
            if (!category.isNullOrBlank()) put("category", category)
            if (!cursor.isNullOrBlank()) put("cursor", cursor)
            if (mobileOnly) put("mobileSupport", "supported")
            if (enterpriseOnly) put("tag", ENTERPRISE_TAG)
        }
        val element = trpc("skill.catalogPage", buildJsonObject { put("json", input) }.toString())
        json.decodeFromJsonElement<Page>(element)
    }

    suspend fun categories(): List<Category> = withContext(Dispatchers.IO) {
        val element = trpc("skill.catalogCategories", "{\"json\":{}}")
        val array = element.jsonObject["categories"]?.jsonArray ?: return@withContext emptyList()
        array.mapNotNull { raw ->
            val obj = raw as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val count = obj["count"]?.jsonPrimitive?.intOrNull ?: 0
            Category(id = id, count = count)
        }
    }

    suspend fun detail(id: String): Detail = withContext(Dispatchers.IO) {
        val input = buildJsonObject {
            put("json", buildJsonObject { put("id", id) })
        }
        val element = trpc("skill.getById", input.toString())
        json.decodeFromJsonElement<Detail>(element)
    }

    /** 下载技能包（zip 字节），限制最大 20MB；[onProgress] 回报已下载/总字节数（未知时 total 为 -1） */
    suspend fun download(
        id: String,
        onProgress: suspend (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): ByteArray = withContext(Dispatchers.IO) {
        val url = "$BASE/api/skills/${id}/download"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "RikkaHub")
            .build()
        try {
            retryNetwork {
                val call = downloadClient.newCall(request)
                // 协程取消（离开页面/取消安装）时立刻中断下载
                val job = currentCoroutineContext()[Job]
                val handle = job?.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw HttpStatusException(response.code)
                        val body = response.body ?: error("下载失败：空响应")
                        val contentLength = body.contentLength()
                        if (contentLength > MAX_DOWNLOAD_BYTES) error("技能包过大（超过 20MB）")
                        val total = if (contentLength > 0) contentLength else -1L
                        val out = ByteArrayOutputStream(contentLength.coerceIn(0L, 1L shl 20).toInt())
                        val buffer = okio.Buffer()
                        var downloaded = 0L
                        var lastNotified = 0L
                        val source = body.source()
                        onProgress(0L, total)
                        while (true) {
                            val read = source.read(buffer, 16L * 1024)
                            if (read == -1L) break
                            downloaded += read
                            if (downloaded > MAX_DOWNLOAD_BYTES) error("技能包过大（超过 20MB）")
                            out.write(buffer.readByteArray())
                            // 每 256KB 才回报一次进度，避免 20MB 的包触发上千次主线程状态更新
                            if (downloaded - lastNotified >= 256L * 1024 || (total > 0 && downloaded >= total)) {
                                lastNotified = downloaded
                                onProgress(downloaded, total)
                            }
                        }
                        if (downloaded != lastNotified) onProgress(downloaded, total)
                        out.toByteArray()
                    }
                } finally {
                    handle?.dispose()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!currentCoroutineContext().isActive) throw CancellationException("已取消")
            throw IllegalStateException(friendlyMessage(e))
        }
    }

    private suspend fun trpc(procedure: String, inputJson: String): JsonElement {
        // 空格按 %20 编码，不依赖服务端把 + 当空格解析
        val encoded = URLEncoder.encode(inputJson, "UTF-8").replace("+", "%20")
        val url = "$BASE/api/trpc/$procedure?input=$encoded"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "RikkaHub")
            .build()
        val body = try {
            executeForString(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!currentCoroutineContext().isActive) throw CancellationException("已取消")
            throw IllegalStateException(friendlyMessage(e))
        }
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Throwable) {
            throw IllegalStateException("响应格式不对")
        }
        val result = root["result"]?.jsonObject ?: error("响应格式不对")
        val data = result["data"]?.jsonObject ?: error("响应格式不对")
        return data["json"] ?: error("响应格式不对")
    }

    /** 发 GET 取响应文本；协程取消时立刻 cancel 掉 OkHttp 调用，不占着连接等超时 */
    private suspend fun executeForString(request: Request): String {
        return retryNetwork {
            val call = apiClient.newCall(request)
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isCancelled) return
                        cont.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { resp ->
                                if (!resp.isSuccessful) {
                                    cont.resumeWith(Result.failure(HttpStatusException(resp.code)))
                                } else {
                                    cont.resumeWith(Result.success(resp.body?.string().orEmpty()))
                                }
                            }
                        } catch (e: Throwable) {
                            if (!cont.isCancelled) cont.resumeWith(Result.failure(e))
                        }
                    }
                })
            }
        }
    }

    /** 超时/断网/5xx 自动重试一次（间隔 600ms）；取消不重试，4xx 不重试 */
    private suspend fun <T> retryNetwork(block: suspend () -> T): T {
        var last: Throwable? = null
        for (attempt in 0..1) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
                if (attempt == 0 && isRetryable(e)) {
                    delay(600)
                    continue
                }
                throw e
            }
        }
        throw last ?: IOException("请求失败")
    }

    private fun isRetryable(e: Throwable): Boolean = when (e) {
        is HttpStatusException -> e.code >= 500 || e.code == 429
        is IOException -> true
        else -> false
    }

    private fun friendlyMessage(e: Throwable): String = when (e) {
        is HttpStatusException -> when (e.code) {
            401, 403 -> "服务拒绝访问（HTTP ${e.code}）"
            404 -> "资源不存在（HTTP 404）"
            429 -> "请求过于频繁（HTTP 429），请稍后重试"
            in 500..599 -> "服务暂时不可用（HTTP ${e.code}），请稍后重试"
            else -> "请求失败（HTTP ${e.code}）"
        }
        is SocketTimeoutException -> "请求超时，请检查网络后重试"
        is InterruptedIOException -> "请求超时，请检查网络后重试"
        is UnknownHostException -> "网络不可用，请检查网络连接"
        is ConnectException -> "无法连接服务器，请检查网络"
        else -> e.message?.takeIf { it.isNotBlank() } ?: "请求失败，请稍后重试"
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    companion object {
        const val BASE = "https://skills.cherryin.ai"
        const val ENTERPRISE_TAG = "企业版"
        private const val MAX_DOWNLOAD_BYTES = 20L * 1024 * 1024

        /** skillhub.cn 上托管的第三方来源（站点会给它「第三方」徽章，其余显示「精选」） */
        private val SKILLHUB_SOURCE = Regex(
            "^https://skillhub\\.cn/skills/[a-z0-9_-]+/[a-z0-9_-]+/?$",
            RegexOption.IGNORE_CASE,
        )

        /** 站点前端的分类中文名（先查专属映射，再查通用 domain 表） */
        private val CATEGORY_ZH = mapOf(
            "Productivity" to "办公效率",
            "Developer Tools" to "开发编程",
            "Data & Analytics" to "数据分析",
            "Design" to "设计多媒体",
            "Documentation" to "知识管理与文档",
        )

        private val DOMAIN_ZH = mapOf(
            "AI & Agents" to "AI 与智能体",
            "Product & Planning" to "产品与规划",
            "Web Development" to "Web 开发",
            "Communication" to "通讯协作",
            "Automation" to "自动化",
            "Other" to "其他",
            "Internal" to "内部测试",
        )

        /** 分类 / domain 的中文显示名：skillhub: 前缀直接取后面的中文，其余查站点映射 */
        fun categoryLabel(id: String): String {
            if (id.startsWith("skillhub:")) {
                return id.removePrefix("skillhub:").ifBlank { id }
            }
            return CATEGORY_ZH[id] ?: DOMAIN_ZH[id] ?: id
        }

        fun domainLabel(domain: String): String = categoryLabel(domain)
    }
}
