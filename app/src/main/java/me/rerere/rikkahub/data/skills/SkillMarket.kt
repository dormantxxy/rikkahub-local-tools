package me.rerere.rikkahub.data.skills

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 腾讯 SkillHub 技能市场（https://skillhub.cn/skills?sortBy=stars）只读客户端。
 *
 * 公开免登录 REST 接口（参数与前端 skill-hub.js 核对过）：
 * - GET /api/skills：分页列表（page / pageSize / sortBy / order / keyword / category / source / labels）
 * - GET /api/v1/showcase/trending：飙升榜（官网在该榜前端按筛选条件过滤后分页）
 * - GET /api/v1/skills/{slug}?namespace={handle}：详情与安全报告
 * - GET /api/v1/skills/{slug}/overview?namespace={handle}：官方自定义概述（有 hasOverview 时用）
 * - GET /api/v1/skills/{slug}/files?namespace={handle}&version=...：文件列表
 * - GET /api/v1/skills/{slug}/file?path=...&namespace={handle}&version=...：读取单个文件文本
 * - GET /api/v1/skills/{slug}/versions?namespace={handle}：历史版本列表（含 changelog / securityReports）
 * - GET /api/v1/download?slug={slug}&namespace={handle}&version=...：下载技能 zip 包
 *
 * 注意：不同作者可上传同名 slug，所以 Item.id 统一用复合标识「handle/slug」（无 handle 时退回 slug），
 * detail/files/fileContent/download 内部拆出 handle 传给 namespace 参数，避免同名 409 或下错包。
 */
class SkillMarket(client: OkHttpClient) {
    private val apiClient: OkHttpClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val downloadClient: OkHttpClient = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    data class Localized(val en: String? = null, val zh: String? = null) {
        fun text(): String = zh?.takeIf { it.isNotBlank() } ?: en.orEmpty()
    }

    /** 排序方式（label 为 UI 展示中文名，api 为接口 sortBy 值） */
    enum class Sort(val api: String, val label: String) {
        POPULAR("stars", "收藏榜"),
        PAID("paid", "Pay Skill"),
        TRENDING("trending", "飙升榜"),
        NEWEST("updated_at", "最近上新"),
    }

    data class Item(
        val id: String = "",
        val slug: String = "",
        val handle: String = "",
        val iconUrl: String = "",
        val name: Localized = Localized(),
        val description: Localized = Localized(),
        val domain: String = "",
        val author: String = "",
        val version: String = "",
        val tags: List<String> = emptyList(),
        val downloads: Int = 0,
        val stars: Int = 0,
        val releaseDate: String = "",
        val sourceUrl: String = "",
        val sourceLabel: String = "",
        val requiresApiKey: Boolean = false,
        val isPaid: Boolean = false,
        val hasPackage: Boolean = true,
    ) {
        val isCurated: Boolean get() = false
        val isEnterprise: Boolean get() = false
        val supportsMobile: Boolean get() = false
    }

    data class Page(
        val items: List<Item> = emptyList(),
        val total: Int = 0,
        val nextCursor: String? = null,
    )

    data class Category(val id: String = "", val count: Int = 0, val label: String = "")

    data class SecurityTag(val status: String, val label: String)

    data class Detail(
        val id: String = "",
        val name: Localized = Localized(),
        val description: Localized = Localized(),
        val domain: String = "",
        val author: String = "",
        val version: String = "",
        val tags: List<String> = emptyList(),
        val packageSize: Long = 0,
        val hasPackage: Boolean = true,
        val downloads: Int = 0,
        val stars: Int = 0,
        val releaseDate: String = "",
        val sourceUrl: String = "",
        val skillMd: String = "",
        val iconUrl: String = "",
        val sourceLabel: String = "",
        val requiresApiKey: Boolean = false,
        val isPaid: Boolean = false,
        val securityTags: List<SecurityTag> = emptyList(),
    )

    data class VersionInfo(
        val version: String,
        val createdAt: Long,
        val changelog: String,
        val securityTags: List<SecurityTag>,
    )

    data class FileEntry(val path: String, val size: Long)

    data class DimScore(val label: String, val score: Float)
    data class EvaluationResult(
        val totalScore: Float,       // 5 分制，保留 1 位小数
        val ratingLabel: String,     // 优秀 / 良好 / 及格 / 待改进
        val summary: String,         // 面向用户的通俗评语
        val dimensions: List<DimScore>,
    )


    /** 固化的分类列表直接返回（不发网络请求） */
    fun fixedCategories(): List<Category> =
        FIXED_CATEGORIES.map { (key, label) -> Category(id = key, count = 0, label = label) }

    suspend fun categories(): List<Category> = fixedCategories()

    /** 分页参数：cursor 为页码字符串（首次 null 视为第 1 页）；飙升榜用 offset 游标 */
    suspend fun search(
        query: String = "",
        category: String? = null,
        cursor: String? = null,
        sort: Sort = Sort.POPULAR,
        source: String = "all",
        apiKey: String = "all",
        limit: Int = 24,
    ): Page = withContext(Dispatchers.IO) {
        val safeLimit = limit.coerceIn(1, 50)
        val labels = buildList {
            when (apiKey) {
                "required" -> add("requires_api_key:true")
                "none" -> add("requires_api_key:false")
            }
            if (sort == Sort.PAID) add("pricing_type:paid")
        }

        if (sort == Sort.TRENDING) {
            val root = getJson("/api/v1/showcase/trending")
            val arr = root["skills"]?.jsonArray ?: root.jsonObjectOrNull("data")?.get("skills")?.jsonArray ?: jsonEmptyArray()
            val kw = query.trim().lowercase()
            val filtered = arr.mapNotNull { it as? JsonObject }.filter { o ->
                val handle = o.namespaceHandle()
                val name = o.str("name")
                val descEn = o.str("description")
                val descZh = o.str("description_zh")
                val owner = o.str("ownerName")
                val labelsObj = o.obj("labels")
                if (kw.isNotBlank() && !listOf(name, descEn, descZh, owner, o.str("slug"), handle).joinToString(" ").lowercase().contains(kw)) return@filter false
                if (!category.isNullOrBlank() && category != "pay-skill" && o.str("category") != category) return@filter false
                if (category == "pay-skill" && !isPaidLabels(labelsObj)) return@filter false
                val srcField = o.str("source")
                if (source != "all") {
                    val dispSrc = if (srcField == "clawhub" && o.str("claim_state") == "claimed") "community" else srcField
                    if (dispSrc != source) return@filter false
                }
                val rk = labelsObj?.str("requires_api_key") == "true"
                if (apiKey == "required" && !rk) return@filter false
                if (apiKey == "none" && rk) return@filter false
                true
            }
            val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val slice = filtered.drop(offset).take(safeLimit).map { parseItem(it.jsonObject) }
            val nextCursor = if (offset + slice.size < filtered.size) (offset + slice.size).toString() else null
            return@withContext Page(items = slice, total = filtered.size, nextCursor = nextCursor)
        }

        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val queryParams = linkedMapOf(
            "page" to page.toString(),
            "pageSize" to safeLimit.toString(),
            "sortBy" to (if (sort == Sort.PAID) "stars" else sort.api),
            "order" to "desc",
        )
        if (query.isNotBlank()) queryParams["keyword"] = query.trim()
        if (!category.isNullOrBlank()) queryParams["category"] = category
        if (source != "all" && source.isNotBlank()) queryParams["source"] = source
        if (labels.isNotEmpty()) queryParams["labels"] = labels.joinToString(",")

        val root = getJson("/api/skills" + queryString(queryParams))
        val dataObj = root.obj("data")
        val itemsArr = dataObj?.get("skills")?.jsonArray ?: jsonEmptyArray()
        val total = dataObj?.get("total")?.jsonPrimitive?.intOrNull ?: itemsArr.size
        val items = itemsArr.mapNotNull { (it as? JsonObject)?.let(::parseItem) }
        val nextCursor = if (page * safeLimit < total && items.isNotEmpty()) (page + 1).toString() else null
        Page(items = items, total = total, nextCursor = nextCursor)
    }

    /** 详情：version 为 null 时取最新版；概述内容遵循官网「自定义概述优先，否则剥 frontmatter 的 SKILL.md / README.md」 */
    suspend fun detail(id: String, version: String? = null): Detail = withContext(Dispatchers.IO) {
        val (handle, slug) = splitId(id)
        val params = linkedMapOf<String, String>()
        if (handle.isNotBlank()) params["namespace"] = handle
        val detRoot = getJson("/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}" + queryString(params))
        val skillObj = detRoot.obj("skill") ?: JsonObject(emptyMap())
        val latestVer = detRoot.obj("latestVersion")?.str("version")?.ifBlank { null }
            ?: skillObj.str("version")
        val selectedVersion = version?.takeIf { it.isNotBlank() } ?: latestVer

        val nameStr = skillObj.str("displayName").ifBlank { skillObj.str("name") }.ifBlank { slug }
        val descEn = skillObj.str("description").ifBlank { skillObj.str("summary") }
        val descZh = skillObj.str("description_zh").ifBlank { skillObj.str("summary_zh") }
        val category = skillObj.str("category")
        val iconUrl = skillObj.str("iconUrl")
        val sourceRaw = skillObj.str("source").ifBlank { "community" }
        val ownerHandle = detRoot.obj("namespace")?.str("handle")?.ifBlank { null } ?: handle

        // 概述正文：有自定义概述且查最新版时先拉自定义概述，失败或无则拉 SKILL.md / README.md
        val md = runCatching { fetchOverviewMarkdown(handle, slug, selectedVersion, isLatest = version.isNullOrBlank()) }.getOrDefault("")

        Detail(
            id = if (ownerHandle.isNotBlank()) "$ownerHandle/$slug" else slug,
            name = Localized(zh = nameStr, en = nameStr),
            description = Localized(zh = descZh, en = descEn),
            domain = category,
            author = detRoot.obj("owner")?.str("displayName")?.ifBlank { skillObj.str("ownerName") } ?: skillObj.str("ownerName"),
            version = selectedVersion,
            packageSize = 0,
            hasPackage = true,
            downloads = skillObj.obj("stats")?.get("downloads")?.jsonPrimitive?.intOrNull
                ?: skillObj.get("downloads")?.jsonPrimitive?.intOrNull ?: 0,
            stars = skillObj.obj("stats")?.get("stars")?.jsonPrimitive?.intOrNull
                ?: skillObj.get("stars")?.jsonPrimitive?.intOrNull ?: 0,
            releaseDate = formatDate(
                skillObj.get("updatedAt")?.jsonPrimitive?.longOrNull
                    ?: skillObj.get("updated_at")?.jsonPrimitive?.longOrNull ?: 0L,
            ),
            sourceUrl = "",
            skillMd = md,
            iconUrl = iconUrl,
            sourceLabel = sourceLabelFor(sourceRaw, false),
            requiresApiKey = false,
            isPaid = false,
            securityTags = parseSecurityTags(detRoot.obj("securityReports")),
        )
    }

    private suspend fun fetchOverviewMarkdown(handle: String, slug: String, version: String, isLatest: Boolean): String {
        val nsParam = if (handle.isNotBlank()) mapOf("namespace" to handle) else emptyMap()
        if (isLatest) {
            runCatching {
                val ov = getJson("/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/overview" + queryString(nsParam))
                val hasOv = ov.get("hasOverview")?.jsonPrimitive?.let { it.booleanOrNull ?: (it.contentOrNull == "true") } ?: false
                if (hasOv) {
                    val direct = ov.str("content")
                    if (direct.isNotBlank()) return direct
                    val url = ov.str("url")
                    if (url.isNotBlank() && url.startsWith("https://")) {
                        val fetched = executeForString(Request.Builder().url(url).header("User-Agent", "RikkaHub").build())
                        if (fetched.isNotBlank()) return fetched
                    }
                }
            }
        }
        // 与官网一致：根目录优先 skill.md / readme.md / skills.md
        val fParams = linkedMapOf<String, String>()
        if (handle.isNotBlank()) fParams["namespace"] = handle
        if (version.isNotBlank()) fParams["version"] = version
        val targetPath = runCatching {
            val filesRoot = getJson("/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/files" + queryString(fParams))
            val paths = filesRoot.get("files")?.jsonArray.orEmpty().mapNotNull {
                (it as? JsonObject)?.str("path")?.takeIf { p -> p.isNotBlank() }
            }
            findDocFile(paths) ?: "SKILL.md"
        }.getOrDefault("SKILL.md")

        fParams["path"] = targetPath
        return runCatching {
            executeForString(Request.Builder().url("$BASE/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/file" + queryString(fParams)).header("User-Agent", "RikkaHub").build())
        }.getOrDefault("")
    }

    suspend fun versions(id: String): List<VersionInfo> = withContext(Dispatchers.IO) {
        val (handle, slug) = splitId(id)
        val params = if (handle.isNotBlank()) mapOf("namespace" to handle) else emptyMap()
        val root = getJson("/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/versions" + queryString(params))
        root.get("versions")?.jsonArray.orEmpty().mapNotNull { raw ->
            val o = raw as? JsonObject ?: return@mapNotNull null
            val ver = o.str("version")
            if (ver.isBlank()) return@mapNotNull null
            VersionInfo(
                version = ver,
                createdAt = o.get("createdAt")?.jsonPrimitive?.longOrNull ?: 0L,
                changelog = o.str("changelog"),
                securityTags = parseSecurityTags(o.obj("securityReports")),
            )
        }
    }

    suspend fun files(id: String, version: String? = null): List<FileEntry> = withContext(Dispatchers.IO) {
        val (handle, slug) = splitId(id)
        val params = linkedMapOf<String, String>()
        if (handle.isNotBlank()) params["namespace"] = handle
        if (!version.isNullOrBlank()) params["version"] = version
        val root = getJson("/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/files" + queryString(params))
        root.get("files")?.jsonArray.orEmpty().mapNotNull { raw ->
            val o = raw as? JsonObject ?: return@mapNotNull null
            val p = o.str("path")
            if (p.isBlank()) return@mapNotNull null
            FileEntry(path = p, size = o.get("size")?.jsonPrimitive?.longOrNull ?: 0L)
        }
    }

    suspend fun fileContent(id: String, path: String, version: String? = null): String = withContext(Dispatchers.IO) {
        val (handle, slug) = splitId(id)
        val params = linkedMapOf<String, String>("path" to path)
        if (handle.isNotBlank()) params["namespace"] = handle
        if (!version.isNullOrBlank()) params["version"] = version
        executeForString(Request.Builder().url("$BASE/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/file" + queryString(params)).header("User-Agent", "RikkaHub").build())
    }

    /** 评测报告（TRACE 五维评分）：总分与各维度分算法与官网 calcTotalScore / calcDimensionScore 完全一致；未评测返回 null */
    suspend fun evaluation(id: String): EvaluationResult? = withContext(Dispatchers.IO) {
        val (handle, slug) = splitId(id)
        val params = if (handle.isNotBlank()) mapOf("namespace" to handle) else emptyMap()
        val root = try {
            getJson("/api/v1/skills/${URLEncoder.encode(slug, "UTF-8")}/evaluation" + queryString(params))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return@withContext null
        }
        val dimsObj = root.obj("dimensions") ?: return@withContext null
        val keys = listOf(
            "trust" to "可信任度",
            "reliability" to "可靠性",
            "adaptability" to "适用性",
            "convention" to "规范性",
            "effectiveness" to "有效性",
        )
        val dimScores = keys.map { (key, labelZh) ->
            val dimObj = dimsObj.obj(key)
            val itemsObj = dimObj?.obj("items")
            val scores = itemsObj?.values?.mapNotNull { el ->
                (el as? JsonObject)?.get("score")?.jsonPrimitive?.contentOrNull?.toFloatOrNull()
            }.orEmpty()
            val avg = if (scores.isNotEmpty()) scores.sum() / scores.size else 0f
            DimScore(label = labelZh, score = avg)
        }
        val rawAvg = dimScores.sumOf { it.score.toDouble() } / keys.size
        val roundedTotal = kotlin.math.round(rawAvg * 10.0) / 10.0
        val totalF = roundedTotal.toFloat()
        val rating = when {
            roundedTotal >= 4.0 -> "优秀"
            roundedTotal >= 3.0 -> "良好"
            roundedTotal >= 2.0 -> "及格"
            else -> "待改进"
        }
        val summary = root.str("userSummary").ifBlank { root.str("summary") }
        EvaluationResult(
            totalScore = totalF,
            ratingLabel = rating,
            summary = summary,
            dimensions = dimScores.map { it.copy(score = (kotlin.math.round(it.score * 10.0) / 10.0).toFloat()) },
        )
    }

    /** 下载指定版本（version 为空为最新版）技能 zip 字节 */
    suspend fun download(
        id: String,
        version: String? = null,
        onProgress: suspend (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): ByteArray = withContext(Dispatchers.IO) {
        val (handle, slug) = splitId(id)
        val params = linkedMapOf("slug" to slug)
        if (handle.isNotBlank()) params["namespace"] = handle
        if (!version.isNullOrBlank()) params["version"] = version
        val url = "$BASE/api/v1/download" + queryString(params)
        val request = Request.Builder().url(url).header("User-Agent", "RikkaHub").build()
        try {
            retryNetwork {
                val call = downloadClient.newCall(request)
                val job = currentCoroutineContext()[Job]
                val handleReg = job?.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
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
                            if (downloaded - lastNotified >= 256L * 1024 || (total > 0 && downloaded >= total)) {
                                lastNotified = downloaded
                                onProgress(downloaded, total)
                            }
                        }
                        if (downloaded != lastNotified) onProgress(downloaded, total)
                        out.toByteArray()
                    }
                } finally {
                    handleReg?.dispose()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!currentCoroutineContext().isActive) throw CancellationException("已取消")
            throw IllegalStateException(friendlyMessage(e))
        }
    }

    private suspend fun getJson(pathWithQuery: String): JsonObject {
        val body = try {
            executeForString(Request.Builder().url("$BASE$pathWithQuery").header("Accept", "application/json").header("User-Agent", "RikkaHub").build())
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
        val code = root["code"]?.jsonPrimitive?.intOrNull
        if (code != null && code != 0) {
            val msg = root["message"]?.jsonPrimitive?.contentOrNull ?: "请求失败"
            throw IllegalStateException(msg)
        }
        return root
    }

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
            409 -> "存在多个同名技能，请从列表重新选择"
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
        const val BASE = "https://api.skillhub.cn"
        private const val MAX_DOWNLOAD_BYTES = 20L * 1024 * 1024

        /** 写死在 UI 的 13 个分类（key 传给接口 category，label 直接中文展示） */
        val FIXED_CATEGORIES: List<Pair<String, String>> = listOf(
            "pay-skill" to "Pay Skill",
            "office-efficiency" to "办公效率",
            "content-creation" to "内容创作",
            "dev-programming" to "开发编程",
            "data-analysis" to "数据分析",
            "design-media" to "设计多媒体",
            "ai-agent" to "AI Agent",
            "knowledge-management" to "知识管理",
            "business-ops" to "商业运营",
            "education" to "教育学习",
            "professional" to "行业专业",
            "it-ops-security" to "IT 运维与安全",
            "life-service" to "生活服务",
        )

        private val CAT_LABEL_MAP = FIXED_CATEGORIES.toMap()

        fun categoryLabel(id: String): String = CAT_LABEL_MAP[id] ?: id

        fun domainLabel(domain: String): String {
            if (domain.isBlank()) return domain
            return CAT_LABEL_MAP[domain] ?: domain
        }

        internal fun stripFrontmatter(text: String): String =
            text.replace(Regex("^\\s*---\\s*\\n[\\s\\S]*?\\n---\\s*\\n?"), "").trimStart()

        internal fun findDocFile(paths: List<String>): String? {
            val priorities = listOf("skill.md", "readme.md", "skills.md")
            for (target in priorities) {
                val hit = paths.firstOrNull { !it.contains("/") && it.lowercase() == target }
                if (hit != null) return hit
            }
            return null
        }

        internal fun splitId(id: String): Pair<String, String> {
            val idx = id.lastIndexOf('/')
            return if (idx > 0 && idx < id.length - 1) {
                id.substring(0, idx) to id.substring(idx + 1)
            } else {
                "" to id
            }
        }

        internal fun sourceLabelFor(source: String, claimed: Boolean): String = when (source) {
            "clawhub" -> if (claimed) "ClawHub · 已认领" else "ClawHub"
            else -> "SkillHub"
        }

        internal fun isPaidLabels(labels: JsonObject?): Boolean {
            if (labels == null) return false
            val pt = labels.str("pricing_type")
            if (pt == "paid" || pt == "alipay") return true
            if (labels.str("billingType") == "per_call" || labels.str("model") == "pay_per_call") return true
            return false
        }

        internal fun formatDate(ms: Long): String {
            if (ms <= 0L) return ""
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).apply { timeZone = TimeZone.getTimeZone("UTC") }
            return sdf.format(Date(ms))
        }

        private fun queryString(params: Map<String, String>): String {
            if (params.isEmpty()) return ""
            return params.entries.joinToString("&", prefix = "?") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8").replace("+", "%20")}=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
            }
        }
    }

    private fun parseItem(o: JsonObject): Item {
        val slug = o.str("slug")
        val handle = o.namespaceHandle()
        val nameStr = o.str("name").ifBlank { slug }
        val descEn = o.str("description")
        val descZh = o.str("description_zh")
        val labelsObj = o.obj("labels")
        val sourceRaw = o.str("source")
        val claimed = o.str("claim_state") == "claimed"
        val updated = o.get("updated_at")?.jsonPrimitive?.longOrNull ?: 0L
        return Item(
            id = if (handle.isNotBlank()) "$handle/$slug" else slug,
            slug = slug,
            handle = handle,
            iconUrl = o.str("iconUrl"),
            name = Localized(zh = nameStr, en = nameStr),
            description = Localized(zh = descZh, en = descEn),
            domain = o.str("category"),
            author = o.str("ownerName").ifBlank { handle },
            version = o.str("version"),
            downloads = o.get("downloads")?.jsonPrimitive?.intOrNull ?: 0,
            stars = o.get("stars")?.jsonPrimitive?.intOrNull ?: 0,
            releaseDate = formatDate(updated),
            sourceLabel = sourceLabelFor(sourceRaw, claimed),
            requiresApiKey = labelsObj?.str("requires_api_key") == "true",
            isPaid = isPaidLabels(labelsObj),
            hasPackage = true,
        )
    }

    private fun parseSecurityTags(reports: JsonObject?): List<SecurityTag> {
        if (reports == null) return emptyList()
        val out = ArrayList<SecurityTag>()
        reports["keen"]?.let { el -> (el as? JsonObject)?.let { addSecurityTag(out, "Keen", it) } }
        reports["sanbu"]?.let { el -> (el as? JsonObject)?.let { addSecurityTag(out, "Sanbu", it) } }
        return out
    }

    private fun addSecurityTag(out: ArrayList<SecurityTag>, engine: String, obj: JsonObject) {
        val text = obj.str("statusText")
        if (text.isNotBlank()) out.add(SecurityTag(status = obj.str("status"), label = text))
    }

}

private fun jsonEmptyArray() = kotlinx.serialization.json.JsonArray(emptyList())
private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.jsonObjectOrNull(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
private fun JsonObject.namespaceHandle(): String = this.obj("namespace")?.str("handle")?.ifBlank { null } ?: ""
