package me.rerere.rikkahub.data.localtools.github

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * GitHub REST v3 客户端，供内置本地工具使用。
 *
 * 无审批、无脱敏（用户明确不需要）；token 只进 Authorization 头。
 * 单一 OkHttpClient 复用连接池；所有失败转为单行中文文本，不向模型抛异常。
 */
class GithubClient(
    private val tokenProvider: () -> String,
    private val workDirProvider: () -> String,
) {
    companion object {
        private const val API = "https://api.github.com"
        private const val ACCEPT = "application/vnd.github+json"
        private const val API_VERSION = "2022-11-28"
        private const val MAX_OUTPUT_CHARS = 7000
        private val REPO_REGEX = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")

        private val HTTP = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        private val JSON = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }

        private val EMPTY_HEADERS: Headers = Headers.Builder().build()

        /** 已失效(401)的 token 集合，跨 GithubClient 实例共享；UI 据此显示「已失效」徽标。 */
        private val invalidTokens: MutableSet<String> =
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

        private fun tokenKey(token: String): String =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(32)

        fun isTokenInvalid(token: String): Boolean = invalidTokens.contains(tokenKey(token))
        fun markTokenInvalid(token: String) {
            if (token.isNotBlank()) invalidTokens.add(tokenKey(token))
        }
        fun clearTokenInvalid(token: String) {
            invalidTokens.remove(tokenKey(token))
        }

        /** 仅针对日志/diff 的错误关键词行提取。 */
        private val ERROR_LINE = Regex(
            "e: file:|^e: |Unresolved reference|FAILURE:|Compilation error|Execution failed for task|finished with non-zero exit value|BUILD FAILED|FAILURE: Build failed|##\\[error\\]",
        )
    }

    fun token(): String = tokenProvider().trim()
    fun workDir(): String = workDirProvider()

    /** 归一化 repo：接受 owner/name、owner/name.git、github.com/owner/name 与完整 URL。 */
    fun parseRepo(input: String): String {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty()) throw GithubRepoException("repo 必填，格式 owner/name（例如 dormantxxy/rikkahub-local-tools）")
        if (s.contains("://") || s.startsWith("github.com/")) {
            val idx = s.indexOf("github.com/")
            if (idx >= 0) s = s.substring(idx + "github.com/".length)
            if (s.contains("/tree/") || s.contains("/blob/")) {
                throw GithubRepoException(
                    "repo=\"$input\" 含 URL 路径段；请只填仓库 owner/name，分支放到 branch 参数",
                )
            }
        }
        s = s.removeSuffix(".git")
        if (!s.contains('/') && (s == "main" || s == "master" || s.startsWith("feature/") || s.startsWith("release/"))) {
            throw GithubRepoException("repo=\"$input\" 看起来是分支名；请写 repo=owner/name、branch=$input")
        }
        if (!s.matches(REPO_REGEX) || s.split('/').any { it == "." || it == ".." }) {
            throw GithubRepoException("repo 格式错误：需 owner/name（收到 \"$input\"），示例 repo=dormantxxy/rikkahub-local-tools")
        }
        return s
    }

    /** 编码路径段：每段按 / 拆分后逐段编码（owner/name 必须是两个独立路径段），拒绝 .. 与控制字符。 */
    fun path(vararg segments: String): String {
        val encoded = segments.flatMap { seg ->
            require(seg.none { it.code < 0x20 }) { "非法路径段: $seg" }
            seg.split('/').filter { it.isNotEmpty() }
                // 只拦截「..」作为独立路径段（真正的目录穿越），不拦截含 .. 的合法串（如 compare 的 base...head）
                .map { part ->
                    if (part == "..") throw IllegalArgumentException("非法路径段: $seg")
                    URLEncoder.encode(part, "UTF-8").replace("+", "%20")
                }
        }
        return "/" + encoded.joinToString("/")
    }

    /** 执行 REST 请求。所有错误转为单行中文 body 返回；不抛异常。 */
    suspend fun call(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JsonElement? = null,
    ): GithubResponse {
        val token = token()
        if (isTokenInvalid(token)) {
            return GithubResponse(401, EMPTY_HEADERS, "Token 无效或已过期(401)，未执行任何操作；请到 设置 → 扩展管理 → 技能 → GitHub 更新 Token")
        }
        if (token.isEmpty()) {
            return GithubResponse(401, EMPTY_HEADERS, "未配置 GitHub Token，未执行任何操作")
        }
        val m = method.uppercase()
        val canRetryRead = m == "GET" || m == "HEAD"
        val fullPath = if (path.startsWith("/")) path else "/$path"
        val url = runCatching {
            API.toHttpUrl().newBuilder()
                .addEncodedPathSegments(fullPath.trimStart('/'))
                .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }
                .build()
        }.getOrElse { return GithubResponse(400, EMPTY_HEADERS, "请求路径非法: ${it.message}") }

        // POST/PUT/PATCH/DELETE 即使无业务参数也必须给一个 body，否则 OkHttp 对 POST 抛「must have a request body」；
        // DELETE 允许无 body，但传空 JSON 也合法。这里非 GET/HEAD 且 body 为空时补 "{}"。
        val bodyText = body?.toString() ?: "{}"
        val needsBody = m in setOf("POST", "PUT", "PATCH", "DELETE")
        val requestBody = if (needsBody) bodyText.toRequestBody("application/json; charset=utf-8".toMediaType()) else null
        val request = Request.Builder()
            .url(url)
            .header("Accept", ACCEPT)
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("Authorization", "Bearer $token")
            .method(m, requestBody)
            .build()

        var attempt = 0
        while (true) {
            val resp = callOnce(request, canRetryRead, token)
            if (resp.status == 401) return resp
            if ((resp.status == 429 || resp.status in 500..599) && canRetryRead && attempt == 0) {
                delay(retryDelay(resp.headers))
                attempt++
                continue
            }
            if (resp.status == 0 && canRetryRead && attempt == 0) {
                delay(300)
                attempt++
                continue
            }
            return resp
        }
    }

    /** 单次请求；协程取消时立即 cancel OkHttp 调用，不占着线程等超时。 */
    private suspend fun callOnce(
        request: Request,
        canRetryRead: Boolean,
        token: String,
    ): GithubResponse = suspendCancellableCoroutine { cont ->
        val call = HTTP.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                val msg = when {
                    canRetryRead && e is SocketTimeoutException -> "请求超时(GET)，可安全重试"
                    canRetryRead -> "网络错误(GET)，可安全重试: ${e.javaClass.simpleName}"
                    e is SocketTimeoutException -> "写入请求超时，结果未知：服务端可能已生效，请先核对（不要直接重试）"
                    else -> "写入请求网络错误，结果未知：服务端可能已生效，请先核对（不要直接重试）"
                }
                cont.resumeWith(Result.success(GithubResponse(0, EMPTY_HEADERS, msg)))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        val raw = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                        val parsed = runCatching { JSON.parseToJsonElement(raw) }.getOrNull()
                        if (resp.code == 401) {
                            markTokenInvalid(token)
                            cont.resumeWith(Result.success(
                                GithubResponse(401, resp.headers, "Token 无效或已过期(401)，本轮已停止调用 GitHub；请更新 Token 后重开对话")
                            ))
                        } else if (!resp.isSuccessful) {
                            cont.resumeWith(Result.success(
                                GithubResponse(resp.code, resp.headers, describeError(resp.code, resp.headers, parsed, request.method))
                            ))
                        } else {
                            cont.resumeWith(Result.success(GithubResponse(resp.code, resp.headers, raw, parsed)))
                        }
                    }
                } catch (e: Throwable) {
                    if (!cont.isCancelled) cont.resumeWith(Result.failure(e))
                }
            }
        })
    }

    private fun describeError(code: Int, headers: okhttp3.Headers, parsed: JsonElement?, method: String): String {
        val apiMessage = runCatching { parsed?.jsonObject?.get("message")?.jsonPrimitive?.content?.trim() }.getOrNull().orEmpty()
        return when (code) {
            403 -> {
                val secondary = apiMessage.contains("secondary rate limit", true) || headers["x-github-ratelimit-limit-second"] != null
                if (secondary) {
                    "触发二级限流(403)，请稍后再试，本轮不要重复调用"
                } else {
                    "无权限或 SSO 未授权(403)：${apiMessage.ifBlank { "检查 token scopes 与仓库访问权限" }}"
                }
            }
            404 -> "不可见(404)：仓库/分支/文件不存在，或当前 token 无权限（私有仓需 repo scope）。可用 gh_repos 查看可见仓库"
            409, 422 -> "${code} 冲突：${apiMessage.ifBlank { "资源状态已变化，请读取最新值后重试" }}"
            429 -> "主限流耗尽(429)，重置时间 ${resetTime(headers)}，本轮不要重试"
            else -> "${code} 失败(${method})：${apiMessage.take(160).ifBlank { "请求未成功" }}"
        }
    }

    private suspend fun retryDelay(headers: okhttp3.Headers): Long {
        val after = headers["retry-after"]?.toLongOrNull()
        if (after != null) return (after.coerceIn(1, 30) * 1000L)
        val reset = headers["x-ratelimit-reset"]?.toLongOrNull() ?: return 500L
        val remainMs = reset * 1000L - System.currentTimeMillis()
        return remainMs.coerceIn(200L, 30_000L)
    }

    private fun resetTime(headers: okhttp3.Headers): String {
        val reset = headers["x-ratelimit-reset"]?.toLongOrNull() ?: return "见响应头"
        val date = java.util.Date(reset * 1000L)
        return java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(date)
    }

    /** 读取 Link header 中的下一页号；无则 null。 */
    fun nextPage(headers: okhttp3.Headers): Int? {
        val link = headers["link"] ?: return null
        val m = Regex("[?&]page=(\\d+)[^>]*>;\\s*rel=\"next\"").find(link) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    /** 限流低余量提醒（追加在输出尾部，不计截断预算）。 */
    fun rateLimitNote(headers: okhttp3.Headers): String {
        val remaining = headers["x-ratelimit-remaining"]?.toIntOrNull() ?: return ""
        val limit = headers["x-ratelimit-limit"]?.toIntOrNull() ?: 5000
        return when {
            remaining <= 10 -> " [限流告警: 剩余 $remaining/$limit，约 ${resetTime(headers)} 重置]"
            remaining < limit / 10 -> " [限流提醒: 剩余 $remaining/$limit]"
            else -> ""
        }
    }

    /** 硬截断到 8KB，并附截断标记。 */
    fun compact(text: String, limit: Int = MAX_OUTPUT_CHARS): String {
        if (text.length <= limit) return text
        var end = limit
        if (end > 0 && text[end - 1].isHighSurrogate() && end < text.length && text[end].isLowSurrogate()) end--
        return text.substring(0, end).replaceLoneSurrogates() +
            "\n[truncated=true, 显示前 $limit 字符；请用 page/offset/path 缩小范围]"
    }

    /** 从构建日志/文本中提取关键错误行（≤40 条）与行号。 */
    fun extractErrors(text: String, maxLines: Int = 40): List<String> {
        val lines = text.lineSequence().mapIndexed { i, s -> (i + 1) to s.trimEnd() }.toList()
        val hits = lines.filter { (_, s) -> ERROR_LINE.containsMatchIn(s) }.take(maxLines)
        if (hits.isNotEmpty()) return hits.map { (n, s) -> "L$n: $s" }
        return lines.takeLast(maxLines).map { (n, s) -> "L$n: $s" }
    }

    /** 写缓存文件（唯一命名 + 原子写），返回绝对路径。 */
    fun writeCache(name: String, content: String): String {
        val dir = File(workDirProvider(), ".rikka/gh-cache")
        dir.mkdirs()
        val safeName = name.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(80)
        val unique = "${System.currentTimeMillis()}-${(0..9999).random()}-$safeName"
        val target = File(dir, unique)
        val tmp = File(dir, "$unique.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target.absolutePath
    }

    /**
     * 下载 release asset / artifact（流式，OkHttp 默认跨 host 重定向剥离 Authorization）。
     * destDir 为空时落 .rikka/gh-cache（加唯一前缀）；指定 destDir 时保留原始文件名直接落盘（同名覆盖）。
     */
    suspend fun download(
        url: String,
        fileName: String,
        maxBytes: Long = 500L * 1024 * 1024,
        destDir: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val token = token()
        if (token.isEmpty() || isTokenInvalid(token)) return@withContext "Token 无效或未配置，未执行下载"
        val fullUrl = if (url.startsWith("http")) url else API + (if (url.startsWith("/")) url else "/$url")
        val request = Request.Builder()
            .url(fullUrl)
            .header("Accept", "application/octet-stream")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val safe = fileName.substringAfterLast('/').replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "download.bin" }
        val out = if (destDir.isNullOrBlank()) {
            val dir = File(workDirProvider(), ".rikka/gh-cache")
            dir.mkdirs()
            File(dir, "${System.currentTimeMillis()}-${(0..9999).random()}-$safe")
        } else {
            val dir = try {
                resolveSafeDir(destDir)
            } catch (e: IllegalArgumentException) {
                return@withContext e.message ?: "dest_dir 非法"
            }
            dir.mkdirs()
            File(dir, safe)
        }
        try {
            HTTP.newCall(request).execute().use { resp ->
                if (resp.code == 401) {
                    markTokenInvalid(token)
                    return@withContext "Token 无效或已过期(401)，未执行下载"
                }
                if (!resp.isSuccessful) return@withContext describeError(resp.code, resp.headers, null, "GET")
                val body = resp.body ?: return@withContext "下载响应为空"
                val tmp = File(out.parentFile, out.name + ".part")
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var aborted = false
                body.byteStream().use { input -> tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) { aborted = true; break }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                    }
                } }
                if (aborted) {
                    tmp.delete()
                    return@withContext "下载超过上限 ${maxBytes / 1024 / 1024}MB，已中止"
                }
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                "已下载 path=${out.absolutePath} size=$total sha256=$sha"
            }
        } catch (e: java.io.IOException) {
            "下载失败: ${e.javaClass.simpleName}"
        }
    }

    /** 读取原始字节（Git Blob / raw 内容 / job 日志文本等），二进制安全，自动处理 302。 */
    suspend fun fetchBytes(
        path: String,
        query: Map<String, String> = emptyMap(),
        accept: String = "application/vnd.github.raw",
        maxBytes: Long = 100L * 1024 * 1024,
    ): Triple<Int, ByteArray?, String> = withContext(Dispatchers.IO) {
        val token = token()
        if (token.isEmpty() || isTokenInvalid(token)) return@withContext Triple(401, null, "Token 无效或未配置")
        val fullPath = if (path.startsWith("/")) path else "/$path"
        val url = runCatching {
            API.toHttpUrl().newBuilder()
                .addEncodedPathSegments(fullPath.trimStart('/'))
                .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }
                .build()
        }.getOrElse { return@withContext Triple(400, null, "请求路径非法") }
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        try {
            HTTP.newCall(request).execute().use { resp ->
                if (resp.code == 401) markTokenInvalid(token)
                if (!resp.isSuccessful) {
                    val raw = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                    val parsed = runCatching { JSON.parseToJsonElement(raw) }.getOrNull()
                    return@withContext Triple(resp.code, null, describeError(resp.code, resp.headers, parsed, "GET"))
                }
                val body = resp.body ?: return@withContext Triple(resp.code, null, "响应为空")
                val out = java.io.ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) return@withContext Triple(413, null, "内容超过大小上限 ${maxBytes / 1024 / 1024}MB")
                        out.write(buf, 0, n)
                    }
                }
                Triple(resp.code, out.toByteArray(), "")
            }
        } catch (e: java.io.IOException) {
            Triple(0, null, "网络错误: ${e.javaClass.simpleName}")
        }
    }

    /** 将 URL/zip 文件解压到目标目录（纯 Kotlin，防 Zip Slip），返回解压出的文件列表。 */
    fun unzipFile(zipFile: File, targetDir: File, maxFiles: Int = 100): List<File> {
        val root = targetDir.canonicalFile
        root.mkdirs()
        val result = mutableListOf<File>()
        java.util.zip.ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null && result.size < maxFiles) {
                val name = entry.name.replace('\\', '/')
                val outFile = File(root, name).canonicalFile
                require(outFile.path.startsWith(root.path + File.separator) || outFile.path == root.path) {
                    "zip 内含非法路径: $name"
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out -> zis.copyTo(out) }
                    result.add(outFile)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return result
    }

    /** 解析允许读写的目录：工作目录内或 /storage/emulated/0/RikkaHub/ 内。 */
    fun resolveSafeDir(dirStr: String): File {
        val root = File(workDirProvider()).canonicalFile
        val f = File(dirStr)
        val target = (if (f.isAbsolute) f else File(root, dirStr)).canonicalFile
        if (!isPathAllowed(target, root)) {
            throw IllegalArgumentException("目录不在允许范围内（限工作目录 $root 或 /storage/emulated/0/RikkaHub/ 内）: $dirStr")
        }
        return target
    }

    /** 解析允许读取的本地文件（供 gh_cache 读取日志/落盘文本）。 */
    fun resolveReadableFile(pathStr: String): File? {
        val root = File(workDirProvider()).canonicalFile
        val f = File(pathStr)
        val target = (if (f.isAbsolute) f else File(root, pathStr)).canonicalFile
        if (!isPathAllowed(target, root) || !target.isFile) return null
        return target
    }

    private fun isPathAllowed(canon: File, root: File): Boolean {
        val p = canon.path
        return p == root.path || p.startsWith(root.path + File.separator) ||
            p.startsWith("/storage/emulated/0/RikkaHub/")
    }

    /** 上传本机文件为 release asset（流式，避免大文件进内存）。 */
    suspend fun uploadAsset(uploadUrl: String, filePath: String, name: String, contentType: String): String {
        val token = token()
        if (token.isEmpty() || isTokenInvalid(token)) return "Token 无效或未配置，未执行上传"
        val file = File(filePath)
        if (!file.isFile || file.length() == 0L) return "本地文件不存在或为空: $filePath"
        if (file.length() > 2L * 1024 * 1024 * 1024) return "文件超过 GitHub release 资产 2GB 上限"
        val url = uploadUrl.substringBefore('{')
        val media = contentType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val target = runCatching {
            url.toHttpUrl().newBuilder().addQueryParameter("name", name).build().toString()
        }.getOrElse { url + "?name=" + URLEncoder.encode(name, "UTF-8") }
        val request = Request.Builder()
            .url(target)
            .header("Accept", ACCEPT)
            .header("Authorization", "Bearer $token")
            .post(file.asRequestBody(media))
            .build()
        return try {
            HTTP.newCall(request).execute().use { resp ->
                val raw = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                val parsed = runCatching { JSON.parseToJsonElement(raw) }.getOrNull()
                if (resp.code == 422 && raw.contains("already_exists", true)) {
                    return "资产名 \"$name\" 已存在(422)；请先删除旧资产或换名"
                }
                if (!resp.isSuccessful) return describeError(resp.code, resp.headers, parsed, "POST")
                val id = runCatching { parsed?.jsonObject?.get("id")?.jsonPrimitive?.content }.getOrNull().orEmpty()
                val size = runCatching { parsed?.jsonObject?.get("size")?.jsonPrimitive?.content }.getOrNull().orEmpty()
                "已上传 name=$name id=$id size=$size"
            }
        } catch (e: java.io.IOException) {
            "上传失败(结果未知，请先核对资产列表): ${e.javaClass.simpleName}"
        }
    }

}

