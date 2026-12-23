package dev.aigw.core.provider.muse

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.GeneratedImage
import dev.aigw.core.provider.ImageGenerationRequest
import dev.aigw.core.provider.ImageGenerationResult
import dev.aigw.core.provider.MediaCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.newapi.CheckinCookie
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.bodySnippet
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.stringOrNull
import java.nio.charset.StandardCharsets

/**
 * Muse（muse.ai）—— 经由用户自建的 muse2api 服务接入。
 *
 * muse2api 把 muse.ai 网页反代成 OpenAI 兼容 HTTP 接口，凭证是「服务地址 + API Key」
 * （`Authorization: Bearer <MUSE2API_KEY>`）。对话走 `/v1/chat/completions`（流式 SSE），
 * 生图走 `/v1/images/generations`。
 */
class MuseProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "Muse"
    override val authKind: AuthKind = AuthKind.NONE
    override val supportsImageGeneration: Boolean = true

    // 服务地址由用户自填的自建 muse2api 决定，没有固定域名可列。
    override fun hosts(): List<String> = emptyList()

    /**
     * 凭证支持两种写法：
     * - JSON：`{"baseUrl":"http://1.2.3.4:18610","apiKey":"m2a_…"}`
     * - 文本：地址与 Key 用空白或 `|` 分隔（可分行）：`http://1.2.3.4:18610 m2a_…`
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        var baseUrl = ""
        var apiKey = ""
        if (text.startsWith("{")) {
            val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
            val cookies = obj.stringOrNull("museCookies").orEmpty()
            if (cookies.isNotEmpty()) {
                // 应用内登录（WebView 抓到的 muse.ai cookie）：推到 muse2api 的账号池，
                // 本地的 Muse 账号仍是「服务地址 + API Key」这一条。
                val b = normalizeBaseUrl(obj.stringOrNull("baseUrl").orEmpty())
                val k = obj.stringOrNull("apiKey").orEmpty()
                if (b.isEmpty() || k.isEmpty()) throw IllegalStateException("缺少 muse2api 服务地址或 API Key")
                pushCookies(b, k, cookies)
                return accountOf(b, k)
            }
            baseUrl = obj.stringOrNull("baseUrl")
                ?: obj.stringOrNull("base_url")
                ?: obj.stringOrNull("url")
                ?: ""
            apiKey = obj.stringOrNull("apiKey")
                ?: obj.stringOrNull("api_key")
                ?: obj.stringOrNull("key")
                ?: ""
        } else {
            for (token in text.split(Regex("[\\s|]+"))) {
                val t = token.trim()
                if (t.isEmpty()) continue
                if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) {
                    baseUrl = t
                } else if (apiKey.isEmpty()) {
                    apiKey = t
                }
            }
        }
        baseUrl = normalizeBaseUrl(baseUrl)
        apiKey = apiKey.trim()
        if (baseUrl.isEmpty() || apiKey.isEmpty()) return null

        return accountOf(baseUrl, apiKey)
    }

    /** 从服务地址与 API Key 构造本供应商的账号（uid 由两者哈希派生）。 */
    private fun accountOf(baseUrl: String, apiKey: String): ProviderAccount {
        val uid = "muse-" + (baseUrl + "|" + apiKey).hashCode().toUInt().toString(16).padStart(8, '0')
        val host = runCatching { java.net.URI(baseUrl).host }.getOrNull().orEmpty()
        val nickname = if (host.isEmpty()) displayName else "Muse@$host"
        return ProviderAccount(id, uid, nickname, secretOf(baseUrl, apiKey))
    }

    /**
     * 把应用内登录抓到的 muse.ai cookie 推到自建 muse2api 的账号池。
     *
     * muse2api 的「账号」就是 muse.ai 的网页登录态（核心是 HttpOnly 的 hatch_sess），
     * 所以登录的产物落在服务端的账号池，本地的 Muse 账号仍是「服务地址 + API Key」这一条。
     */
    private fun pushCookies(baseUrl: String, apiKey: String, cookieString: String) {
        val cookies = CheckinCookie.parse(cookieString)
        if (cookies.isEmpty()) throw IllegalStateException("没有读到 muse.ai 的登录 cookie")
        if (!cookies.containsKey("hatch_sess")) {
            throw IllegalStateException("muse.ai 还没登录成功（缺少 hatch_sess cookie）")
        }
        val body = JsonObject().apply {
            addProperty("cookie_header", CheckinCookie.format(cookies))
            addProperty("label", "muse.ai")
        }.toString()
        val conn = try {
            HttpSupport.open(
                url = "$baseUrl/admin/accounts",
                method = "POST",
                headers = mapOf(
                    "Authorization" to "Bearer $apiKey",
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
                body = body,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = 30_000,
            )
        } catch (e: Exception) {
            throw IllegalStateException("连不上 muse2api：${e.message ?: "未知错误"}")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            throw IllegalStateException("连不上 muse2api：${e.message ?: "未知错误"}")
        }
        if (status !in 200..299) {
            val errBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            throw IllegalStateException(extractMessage(errBody).ifEmpty { "muse2api 返回 HTTP $status" })
        }
        val text = runCatching { conn.inputStream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("muse2api 返回的不是合法 JSON")
        val missing = StringBuilder()
        obj.arrayOrNull("essential_missing")?.let { arr ->
            for (element in arr) {
                val name = runCatching { element.asString }.getOrNull().orEmpty()
                if (name.isNotEmpty()) {
                    if (missing.isNotEmpty()) missing.append("、")
                    missing.append(name)
                }
            }
        }
        if (missing.isNotEmpty()) throw IllegalStateException("muse2api 提示缺少核心 cookie：$missing")
        val count = obj.get("count")?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
        if (count <= 0) throw IllegalStateException("muse2api 没有接收账号：${text.take(200)}")
    }

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        return ProviderModelCatalogView(MODELS, fromFallback = true, error = "")
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim().substringAfter('/').ifEmpty { requested.trim() }
        return model.ifEmpty { "muse-spark" }
    }

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val (baseUrl, apiKey) = credentials(account)
            ?: return FailedChatCall(401, "凭证无法解析（需要服务地址与 API Key）")
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))

        val conn = try {
            openConnection("$baseUrl$PATH_CHAT", apiKey, openAiBody)
        } catch (e: Exception) {
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        if (status !in 200..299) {
            val body = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, body)
        }

        val contentType = conn.contentType.orEmpty()
        val stream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            if (streaming) return StreamingChatCall(status, stream) { conn.disconnect() }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(stream, model)
            } finally {
                conn.disconnect()
            }
            if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                return emptyUpstreamFailure(status, contentType, aggregated)
            }
            return AggregatedChatCall(status, aggregated)
        }

        val text = runCatching { stream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        if (text.isBlank()) return emptyUpstreamFailure(status, contentType, text)
        if (streaming) {
            return StreamingChatCall(
                status,
                OpenAiSseAggregator.completionAsSse(text).byteInputStream(StandardCharsets.UTF_8),
            )
        }
        return AggregatedChatCall(status, text)
    }

    override fun generateImage(
        account: ProviderAccount,
        request: ImageGenerationRequest,
    ): MediaCall<ImageGenerationResult> {
        val (baseUrl, apiKey) = credentials(account)
            ?: return MediaCall.Failure(401, "凭证无法解析（需要服务地址与 API Key）")
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) return MediaCall.Failure(400, "提示词为空")
        val model = request.model.trim().substringAfter('/').ifEmpty { request.model.trim() }.ifEmpty { "muse-image" }

        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("prompt", prompt)
            if (request.n > 1) addProperty("n", request.n)
            if (request.size.isNotBlank()) addProperty("size", request.size)
            // 统一取 base64：服务端生成的 url 指向其内网地址，手机端不一定能直连
            addProperty("response_format", "b64_json")
        }.toString()

        val conn = try {
            openConnection("$baseUrl$PATH_IMAGES", apiKey, body)
        } catch (e: Exception) {
            return MediaCall.Failure(0, e.message ?: "连接失败")
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return MediaCall.Failure(0, e.message ?: "连接失败")
        }
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return MediaCall.Failure(status, errorBody)
        }
        val text = runCatching { conn.inputStream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        if (text.isBlank()) return MediaCall.Failure(status, "上游返回空响应（HTTP $status）")

        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return MediaCall.Failure(502, "上游返回的不是合法 JSON")
        val data = obj.arrayOrNull("data") ?: return MediaCall.Failure(502, "上游未返回图片数组")
        val images = data.mapNotNull { element ->
            val row = runCatching { element.asJsonObject }.getOrNull() ?: return@mapNotNull null
            val url = row.stringOrNull("url").orEmpty()
            val b64 = row.stringOrNull("b64_json").orEmpty()
            val revised = row.stringOrNull("revised_prompt").orEmpty()
            if (url.isEmpty() && b64.isEmpty()) return@mapNotNull null
            GeneratedImage(b64Json = b64, url = url, revisedPrompt = revised)
        }
        if (images.isEmpty()) return MediaCall.Failure(502, "上游未返回可用图片")
        return MediaCall.Success(ImageGenerationResult(images))
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val message = extractMessage(body).ifEmpty { "上游 HTTP $status" + bodySnippet(body) }
        val kind = when {
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message)
    }

    // ------------------------------------------------------------------ 内部

    private fun credentials(account: ProviderAccount): Pair<String, String>? {
        val obj = runCatching { JsonParser.parseString(account.secret).asJsonObject }.getOrNull() ?: return null
        val baseUrl = normalizeBaseUrl(obj.stringOrNull("baseUrl").orEmpty())
        val apiKey = obj.stringOrNull("apiKey").orEmpty()
        if (baseUrl.isEmpty() || apiKey.isEmpty()) return null
        return Pair(baseUrl, apiKey)
    }

    private fun secretOf(baseUrl: String, apiKey: String): String =
        JsonObject().apply {
            addProperty("baseUrl", baseUrl)
            addProperty("apiKey", apiKey)
        }.toString()

    private fun openConnection(url: String, apiKey: String, body: String) = HttpSupport.open(
        url = url,
        method = "POST",
        headers = mapOf(
            "Authorization" to "Bearer $apiKey",
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream, application/json",
        ),
        body = body,
        connectTimeoutMs = CONNECT_TIMEOUT_MS,
        readTimeoutMs = READ_TIMEOUT_MS,
    )

    private fun emptyUpstreamFailure(status: Int, contentType: String, raw: String): ChatCall =
        StreamFailureChatCall(
            status,
            UpstreamError(
                ErrorKind.CLIENT,
                "上游返回了空响应（HTTP $status，Content-Type: ${contentType.ifEmpty { "—" }}" +
                    if (raw.isBlank()) "）" else "，片段：${raw.trim().take(120)}）",
            ),
        )

    private fun extractMessage(body: String): String {
        if (body.isEmpty()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        obj.objOrNull("error")?.let { error ->
            error.get("message")?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        for (key in listOf("message", "msg", "detail")) {
            obj.get(key)?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    companion object {
        const val ID = "muse"
        private const val PATH_CHAT = "/v1/chat/completions"
        private const val PATH_IMAGES = "/v1/images/generations"

        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 300_000

        private val MODELS: List<ProviderModel> = listOf(
            ProviderModel(id = "muse-spark", name = "Muse Spark（对话）"),
            ProviderModel(id = "muse-image", name = "Muse Image（生图）", extra = mapOf("canImage" to "1")),
            ProviderModel(id = "muse-image-2.0", name = "Muse Image 2（生图）", extra = mapOf("canImage" to "1")),
        )

        /**
         * 把用户填的地址规范成根地址：去掉尾斜杠与可能贴进来的端点 / `/v1` 段。
         */
        fun normalizeBaseUrl(raw: String): String {
            var base = raw.trim().trimEnd('/')
            if (base.isEmpty()) return ""
            for (suffix in listOf("/chat/completions", "/images/generations", "/models", "/v1")) {
                if (base.length > suffix.length && base.endsWith(suffix, ignoreCase = true)) {
                    base = base.substring(0, base.length - suffix.length).trimEnd('/')
                }
            }
            return base
        }
    }
}
