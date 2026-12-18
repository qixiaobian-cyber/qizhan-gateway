package dev.aigw.core.provider.duckai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.GeneratedImage
import dev.aigw.core.provider.ImageGenerationRequest
import dev.aigw.core.provider.ImageGenerationResult
import dev.aigw.core.provider.MediaCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.stringOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * DuckDuckGo AI 对话（`duck.ai`）。
 *
 * 无官方 API，走网页自己的 duckchat 接口：
 *  - `models` 列出模型，并说明每个模型支持哪些工具（图像生成是工具，不是独立模型）
 *  - `status` 拿一次性挑战（`x-vqd-hash-1`）
 *  - 挑战要在真实浏览器 DOM 里求解，见 [DuckAiChallenge]
 *  - `chat` 拿 SSE，逐条 `{"message":"..."}` 增量
 *
 * 上游对机房 IP 会直接回 418 `ERR_BN_LIMIT`（按 IP 封），住宅网络下才稳定。
 */
class DuckAiProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "Duck.ai"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("duck.ai", "duckduckgo.com")

    private val modelCache = AtomicReference<CachedModels?>(null)

    private class CachedModels(val models: List<ProviderModel>, val at: Long)

    private fun authHeaders(secret: JsonObject): Map<String, String> = buildMap {
        put("Accept-Language", "en-US,en;q=0.9")
        put("User-Agent", USER_AGENT)
        put("Origin", "https://duck.ai")
        put("Referer", "https://duck.ai/")
        put("Sec-Fetch-Site", "same-origin")
        put("Sec-Fetch-Mode", "cors")
        put("Sec-Fetch-Dest", "empty")
        secret.stringOrNull("cookie")?.takeIf { it.isNotEmpty() }?.let { put("Cookie", it) }
    }

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply {
            addProperty("key", "public")
            if (text.contains("=") && !text.startsWith("{")) addProperty("cookie", text)
        }
        val uid = if (secret.has("cookie")) "duckai" else "duckai-anon"
        val nickname = if (secret.has("cookie")) "Duck.ai（已登录）" else "Duck.ai（匿名）"
        return ProviderAccount(id, uid, nickname, secret.toString())
    }

    private fun secretOf(account: ProviderAccount?): JsonObject =
        account?.let { runCatching { JsonParser.parseString(it.secret).asJsonObject }.getOrNull() }
            ?: JsonObject()

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        // 没有账号不算「失败」：登录前本就不该有模型（与其它内置供应商一致）。
        if (account == null) return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        val cached = modelCache.get()
        val now = nowMillis()
        if (cached != null && now - cached.at < MODEL_CACHE_TTL_MS) {
            return ProviderModelCatalogView(cached.models, fromFallback = false, error = "")
        }
        val remote = runCatching { fetchModels(secretOf(account)) }.getOrNull()
        if (remote != null && remote.isNotEmpty()) {
            val models = remote.map { (id, name, image) ->
                ProviderModel(id = id, name = name, extra = if (image) IMAGE_CAPABLE else emptyMap())
            }
            modelCache.set(CachedModels(models, now))
            return ProviderModelCatalogView(models, fromFallback = false, error = "")
        }
        if (cached != null) {
            return ProviderModelCatalogView(cached.models, fromFallback = true, error = "目录拉取失败")
        }
        return ProviderModelCatalogView(
            MODELS.map { (id, name, image) ->
                ProviderModel(id = id, name = name, extra = if (image) IMAGE_CAPABLE else emptyMap())
            },
            fromFallback = true,
            error = "",
        )
    }

    override fun invalidateModelCache() {
        modelCache.set(null)
    }

    private fun fetchModels(secret: JsonObject): List<Triple<String, String, Boolean>> {
        val headers = authHeaders(secret) + mapOf("Accept" to "*/*")
        val conn = HttpSupport.open(
            "$BASE$API_PREFIX/models", "GET", headers,
            connectTimeoutMs = 12_000, readTimeoutMs = 15_000,
        )
        return try {
            if (conn.responseCode !in 200..299) return emptyList()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JsonParser.parseString(text).asJsonObject.getAsJsonArray("models")
                ?: return emptyList()
            arr.mapNotNull { element ->
                val obj = runCatching { element.asJsonObject }.getOrNull() ?: return@mapNotNull null
                val id = obj.stringOrNull("id").orEmpty()
                if (id.isEmpty()) return@mapNotNull null
                val tiers = obj.getAsJsonArray("accessTier")
                val usable = tiers?.any { t -> t.asString in listOf("free", "plus", "pro") } ?: true
                if (!usable) return@mapNotNull null
                val name = obj.stringOrNull("name") ?: id
                val image = obj.getAsJsonArray("supportedTools")?.any { it.asString == "GenerateImage" } ?: false
                Triple(id, name, image)
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim().substringAfter('/').ifEmpty { requested.trim() }
        return model.ifEmpty { MODELS.first().first }
    }

    override val supportsImageGeneration: Boolean = true

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val body = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体无法解析")
        val model = resolveModel(body.stringOrNull("model").orEmpty())
        val secret = secretOf(account)

        val upstream = buildUpstreamBody(body, model, generateImage = false)
        val opened = postChat(secret, upstream)
        if (opened is Opened.Failed) return opened.call

        val ok = opened as Opened.Ok
        val converted = DuckAiSse.translate(ok.stream, model)
        return StreamingChatCall(ok.status, converted) { ok.close() }
    }

    override fun generateImage(
        account: ProviderAccount,
        request: ImageGenerationRequest,
    ): MediaCall<ImageGenerationResult> {
        val model = resolveModel(request.model)
        val secret = secretOf(account)
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) return MediaCall.Failure(400, "提示词为空")

        val body = JsonObject().apply {
            addProperty("model", model)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", prompt)
                })
            })
            addProperty("canUseTools", true)
            add("toolChoice", JsonObject().apply { addProperty("GenerateImage", true) })
        }.toString()

        val opened = postChat(secret, body)
        if (opened is Opened.Failed) {
            val f = opened.call
            return MediaCall.Failure(f.status, f.errorBody)
        }
        val ok = opened as Opened.Ok
        val text = try {
            ok.stream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            return MediaCall.Failure(0, e.message ?: "读取上游响应失败")
        } finally {
            ok.close()
        }

        val images = DuckAiSse.collectImages(text).map { (b64, _, _) ->
            GeneratedImage(b64Json = b64, url = "")
        }
        if (images.isEmpty()) {
            val note = DuckAiSse.collectText(text).trim()
            val hint = if (note.isEmpty()) "" else "：${note.take(120)}"
            return MediaCall.Failure(502, "上游没有返回图片（该模型可能不支持出图，或额度已用完）$hint")
        }
        return MediaCall.Success(ImageGenerationResult(images))
    }

    private sealed class Opened {
        class Ok(val status: Int, val stream: java.io.InputStream, val close: () -> Unit) : Opened()
        class Failed(val call: FailedChatCall) : Opened()
    }

    private fun postChat(secret: JsonObject, upstream: String): Opened {
        val solver = DuckAiChallenge.solver
            ?: return Opened.Failed(FailedChatCall(501, "当前运行环境不支持 Duck.ai（需要浏览器内核解挑战）"))

        val challenge = fetchChallenge(secret)
            ?: return Opened.Failed(FailedChatCall(502, "上游没有给出挑战（可能被 IP 拦截）"))
        val solved = solver.solve(challenge)
        if (!solved.ok) {
            return Opened.Failed(FailedChatCall(502, "挑战求解失败：${solved.error.ifEmpty { "未知原因" }}"))
        }

        val headers = authHeaders(secret) + mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
            "X-Vqd-Accept" to "1",
            "X-Vqd-Hash-1" to solved.value.orEmpty(),
        )
        val conn = try {
            HttpSupport.open(
                "$BASE$API_PREFIX/chat", "POST", headers, upstream,
                connectTimeoutMs = 20_000, readTimeoutMs = 300_000,
            )
        } catch (e: Exception) {
            return Opened.Failed(FailedChatCall(0, e.message ?: "连接失败"))
        }
        val status = runCatching { conn.responseCode }.getOrElse {
            conn.disconnect()
            return Opened.Failed(FailedChatCall(0, it.message ?: "连接失败"))
        }
        if (status !in 200..299) {
            val text = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return Opened.Failed(FailedChatCall(status, text))
        }
        return Opened.Ok(status, conn.inputStream) { conn.disconnect() }
    }

    private fun fetchChallenge(secret: JsonObject): String? {
        val headers = authHeaders(secret) + mapOf(
            "Accept" to "*/*",
            "X-Vqd-Accept" to "1",
        )
        val conn = runCatching {
            HttpSupport.open(
                "$BASE$API_PREFIX/status", "GET", headers,
                connectTimeoutMs = 15_000, readTimeoutMs = 20_000,
            )
        }.getOrNull() ?: return null
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.getHeaderField("x-vqd-hash-1")
        } finally {
            conn.disconnect()
        }
    }

    private fun buildUpstreamBody(body: JsonObject, model: String, generateImage: Boolean): String {
        val messages = JsonArray()
        body.getAsJsonArray("messages")?.forEach { element ->
            val message = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
            val role = message.stringOrNull("role").orEmpty()
            if (role != "user" && role != "assistant") return@forEach
            val content = message.get("content")
            val text = when {
                content == null || content.isJsonNull -> ""
                content.isJsonPrimitive -> content.asString
                content.isJsonArray -> content.asJsonArray.mapNotNull { part ->
                    runCatching { part.asJsonObject }.getOrNull()?.stringOrNull("text")
                }.joinToString("")
                else -> ""
            }
            if (text.isEmpty()) return@forEach
            messages.add(JsonObject().apply {
                addProperty("role", role)
                addProperty("content", text)
            })
        }
        if (messages.size() == 0) {
            messages.add(JsonObject().apply {
                addProperty("role", "user")
                addProperty("content", "hi")
            })
        }
        return JsonObject().apply {
            addProperty("model", model)
            add("messages", messages)
            addProperty("canUseTools", true)
            reasoningEffort(model)?.let { addProperty("reasoningEffort", it) }
            if (generateImage) {
                add("toolChoice", JsonObject().apply { addProperty("GenerateImage", true) })
            }
        }.toString()
    }

    private fun reasoningEffort(model: String): String? = when (model) {
        "gpt-6-luna", "gpt-5.6-terra", "gpt-5.6-sol" -> "low"
        "gpt-5.4-mini", "claude-haiku-5-5", "claude-haiku-4-5" -> "none"
        "tinfoil/gpt-oss-120b", "tinfoil/gemma4-31b" -> "low"
        else -> null
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val type = runCatching {
            JsonParser.parseString(body).asJsonObject.getAsJsonObject("error")
                ?.stringOrNull("type")
        }.getOrNull().orEmpty()
        return when {
            status == 418 || type.contains("BN_LIMIT") ->
                UpstreamError(ErrorKind.SOFT_RATE, "Duck.ai 拒绝了本次请求（418）：上游按 IP 限流或封禁", 418L)
            type.contains("CHALLENGE") ->
                UpstreamError(ErrorKind.SERVER, "Duck.ai 挑战校验失败（418），请重试", 418L)
            status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "Duck.ai 触发限流（429）", 429L)
            status in 500..599 -> UpstreamError(ErrorKind.SERVER, "Duck.ai 服务端错误（$status）", status.toLong())
            else -> UpstreamError(ErrorKind.CLIENT, "Duck.ai 返回 $status", status.toLong())
        }
    }

    companion object {
        const val ID = "duckai"
        private const val API_PREFIX = "/duckchat/v1"
        private const val BASE = "https://duck.ai"
        private const val MODEL_CACHE_TTL_MS = 10 * 60 * 1000L

        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        private val IMAGE_CAPABLE = mapOf("canImage" to "1")

        private val MODELS = listOf(
            Triple("gpt-5.6-terra", "GPT-5.6 Terra", true),
            Triple("gpt-6-luna", "GPT-6 Luna", true),
            Triple("gpt-5.6-sol", "GPT-5.6 Sol", true),
            Triple("gpt-5.4-mini", "GPT-5.4 mini", true),
            Triple("claude-sonnet-5-5", "Claude Sonnet 5.5", true),
            Triple("claude-opus-5-5", "Claude Opus 5.5", true),
            Triple("claude-haiku-5-5", "Claude Haiku 5.5", false),
            Triple("mistral-small-2603", "Mistral Small 4", false),
            Triple("tinfoil/gpt-oss-120b", "gpt-oss 120B", false),
            Triple("tinfoil/gemma4-31b", "Gemma 4 31B", false),
        )
    }
}
