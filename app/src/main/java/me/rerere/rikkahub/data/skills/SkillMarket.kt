package me.rerere.rikkahub.data.skills

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * CherryIN Skills 市场（https://skills.cherryin.ai）的只读客户端。
 *
 * 用的是站点的 tRPC 接口：
 * - skill.catalogPage：搜索/分类分页（GET /api/trpc/skill.catalogPage?input={"json":{...}}）
 * - skill.catalogCategories：分类列表
 * - skill.getById：技能详情（含 SKILL.md 原文）
 * - /api/skills/<id>/download：技能包 zip
 */
class SkillMarket(private val client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Serializable
    data class Localized(val en: String? = null, val zh: String? = null) {
        fun text(): String = zh?.takeIf { it.isNotBlank() } ?: en.orEmpty()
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
    )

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
        val packageName: String = "",
        val packageSize: Long = 0,
        val hasPackage: Boolean = false,
        val downloads: Int = 0,
        val skillMd: String = "",
    )

    /** 搜索 / 分页；[query] 为空时就是按分类浏览 */
    suspend fun search(
        query: String = "",
        category: String? = null,
        cursor: String? = null,
        limit: Int = 30,
    ): Page = withContext(Dispatchers.IO) {
        val input = buildString {
            append("{\"json\":{\"limit\":").append(limit)
            append(",\"locale\":\"zh\"")
            if (query.isNotBlank()) append(",\"q\":\"").append(query.escapeJson()).append("\"")
            if (!category.isNullOrBlank()) append(",\"category\":\"").append(category.escapeJson()).append("\"")
            if (!cursor.isNullOrBlank()) append(",\"cursor\":\"").append(cursor.escapeJson()).append("\"")
            append("}}")
        }
        val element = trpc("skill.catalogPage", input)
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
        val element = trpc("skill.getById", "{\"json\":{\"id\":\"${id.escapeJson()}\"}}")
        json.decodeFromJsonElement<Detail>(element)
    }

    /** 下载技能包（zip 字节），限制最大 20MB 防止异常响应把内存打爆 */
    suspend fun download(id: String): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$BASE/api/skills/${id}/download")
            .header("User-Agent", "RikkaHub")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("下载失败：HTTP ${response.code}")
            val body = response.body ?: error("下载失败：空响应")
            if (body.contentLength() > MAX_DOWNLOAD_BYTES) error("技能包过大（超过 20MB）")
            val source = body.source()
            source.request(MAX_DOWNLOAD_BYTES + 1)
            if (source.buffer.size > MAX_DOWNLOAD_BYTES) error("技能包过大（超过 20MB）")
            body.bytes()
        }
    }

    private fun trpc(procedure: String, inputJson: String): JsonElement {
        // 空格按 %20 编码，不依赖服务端把 + 当空格解析
        val encoded = URLEncoder.encode(inputJson, "UTF-8").replace("+", "%20")
        val url = "$BASE/api/trpc/$procedure?input=$encoded"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "RikkaHub")
            .build()
        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("请求失败：HTTP ${response.code}")
            response.body?.string() ?: error("请求失败：空响应")
        }
        val root = json.parseToJsonElement(body).jsonObject
        val result = root["result"]?.jsonObject ?: error("响应格式不对")
        val data = result["data"]?.jsonObject ?: error("响应格式不对")
        return data["json"] ?: error("响应格式不对")
    }

    private fun String.escapeJson(): String = buildString(length) {
        this@escapeJson.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }

    companion object {
        const val BASE = "https://skills.cherryin.ai"
        private const val MAX_DOWNLOAD_BYTES = 20L * 1024 * 1024
    }
}
