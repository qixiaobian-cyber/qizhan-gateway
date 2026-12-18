package dev.aigw.core.provider.kimi

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.newCompletionId
import dev.aigw.core.util.stringOrNull
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Kimi 网页版（`kimi.moonshot.cn`）。
 *
 * 协议是 WebSocket：
 *   `wss://kimi.moonshot.cn/api/chat/stream/ws/{chat_id}?token={at}&version=2.2.2`
 * 帧内容是 `data:{json}`，正文增量在 `cmpl.text`。
 *
 * 服务端按 chat_id 维护上下文，所以每次只发最新一条用户消息，
 * 历史由服务端保存 —— 这点和 OpenAI 的「全量 messages」不同。
 */
class KimiProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "Kimi"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("kimi.moonshot.cn", "moonshot.cn")

    /** 每个账号一个 chat_id：服务端按它维护上下文。 */
    private val chatIds = ConcurrentHashMap<String, String>()
    private val seq = AtomicLong(0)

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // 支持 JSON（access_token）或纯 token
        val token = if (text.startsWith("{")) {
            runCatching {
                JsonParser.parseString(text).asJsonObject.stringOrNull("access_token")
                    ?: JsonParser.parseString(text).asJsonObject.stringOrNull("token")
            }.getOrNull()
        } else {
            text
        } ?: return null
        if (token.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("access_token", token) }
        return ProviderAccount(id, "kimi", "Kimi", secret.toString())
    }

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        // 没有账号不算「失败」：登录前本就不该有模型（与其它内置供应商一致）。
        if (account == null) return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        return ProviderModelCatalogView(
            MODELS.map { ProviderModel(id = it.first, name = it.second) },
            fromFallback = true,
            error = "",
        )
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim().substringAfter('/').ifEmpty { requested.trim() }
        return model.ifEmpty { MODELS.first().first }
    }

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val token = runCatching {
            JsonParser.parseString(account.secret).asJsonObject.stringOrNull("access_token")
        }.getOrNull() ?: return FailedChatCall(401, "凭证无法解析")

        val body = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体无法解析")
        val model = resolveModel(body.stringOrNull("model").orEmpty())
        val question = lastUserMessage(body)
        if (question.isEmpty()) return FailedChatCall(400, "没有可发送的用户消息")

        val chatId = chatIds.getOrPut(account.uid) { newChatId() }
        val text = try {
            askOnce(token, chatId, question, model, body)
        } catch (e: Exception) {
            // chat 可能已失效：丢缓存重试一次
            chatIds.remove(account.uid)
            val fresh = chatIds.getOrPut(account.uid) { newChatId() }
            runCatching { askOnce(token, fresh, question, model, body) }
                .getOrElse { return FailedChatCall(502, it.message ?: "对话失败") }
        }
        if (text.isEmpty()) return FailedChatCall(502, "上游返回空内容")

        val id = newCompletionId()
        val created = nowMillis() / 1000
        val sse = StringBuilder()
        sse.append("data: ").append(JsonObject().apply {
            addProperty("id", id); addProperty("object", "chat.completion.chunk")
            addProperty("created", created); addProperty("model", model)
            add("choices", JsonArray().apply { add(JsonObject().apply {
                addProperty("index", 0)
                add("delta", JsonObject().apply { addProperty("role", "assistant") })
                add("finish_reason", com.google.gson.JsonNull.INSTANCE)
            }) })
        }).append("\n\n")
        for (i in text.indices step 4) {
            val chunk = text.substring(i, minOf(i + 4, text.length))
            sse.append("data: ").append(JsonObject().apply {
                addProperty("id", id); addProperty("object", "chat.completion.chunk")
                addProperty("created", created); addProperty("model", model)
                add("choices", JsonArray().apply { add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", JsonObject().apply { addProperty("content", chunk) })
                    add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                }) })
            }).append("\n\n")
        }
        sse.append("data: ").append(JsonObject().apply {
            addProperty("id", id); addProperty("object", "chat.completion.chunk")
            addProperty("created", created); addProperty("model", model)
            add("choices", JsonArray().apply { add(JsonObject().apply {
                addProperty("index", 0)
                add("delta", JsonObject())
                addProperty("finish_reason", "stop")
            }) })
        }).append("\n\n")
        sse.append("data: [DONE]\n\n")

        return StreamingChatCall(
            200,
            ByteArrayInputStream(sse.toString().toByteArray(StandardCharsets.UTF_8)),
        )
    }

    /**
     * 一轮对话。按 JWT 里的 `typ` 字段分两条路：
     *
     *  - `typ=refresh` → 传统 HTTP API（`/api/chat/{chatId}/completion/stream`），
     *    支持多轮对话、文件上传、联网搜索。
     *  - `typ=access`（即 `kimi-auth` cookie）→ Connect RPC
     *    （`/apiv2/kimi.gateway.chat.v1.ChatService/Chat`），只支持基本对话。
     *
     * 两者不能混用：上游会直接回
     * `token type mismatch: got "refresh", want "access"`。
     */
    private fun askOnce(
        token: String,
        chatId: String,
        question: String,
        model: String,
        body: JsonObject,
    ): String = if (jwtType(token) == "refresh") {
        askLegacy(token, chatId, question, model, body)
    } else {
        askConnect(token, chatId, question, model)
    }

    /** 读 JWT payload 的 `typ` 字段；解析不出来时按 access 处理（新版 cookie 就是这种）。 */
    private fun jwtType(token: String): String {
        val payload = token.split('.').getOrNull(1) ?: return "access"
        return runCatching {
            // JWT 的 payload 是 base64url 无填充；补上 padding 再解
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val json = String(
                java.util.Base64.getUrlDecoder().decode(padded),
                Charsets.UTF_8,
            )
            JsonParser.parseString(json).asJsonObject.stringOrNull("typ").orEmpty()
        }.getOrDefault("access")
    }

    /** 传统 API：refresh_token 走这里。响应是 SSE，正文在 `event: cmpl` 的 `text` 里。 */
    private fun askLegacy(
        token: String,
        chatId: String,
        question: String,
        model: String,
        body: JsonObject,
    ): String {
        val payload = JsonObject().apply {
            addProperty("scenario", "SCENARIO_K2")
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("blocks", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", question)
                        })
                    })
                })
            })
        }
        val conn = HttpSupport.open(
            "$BASE/api/chat/$chatId/completion/stream",
            "POST",
            mapOf(
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json",
                "Accept" to "text/event-stream",
                "Origin" to "https://kimi.moonshot.cn",
                "Referer" to "https://kimi.moonshot.cn/chat/$chatId",
                "User-Agent" to USER_AGENT,
            ),
            payload.toString(),
            connectTimeoutMs = 20_000,
            readTimeoutMs = 300_000,
        )
        return try {
            val status = conn.responseCode
            if (status !in 200..299) {
                val err = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
                throw RuntimeException("Kimi HTTP $status：${err.take(300)}")
            }
            val sb = StringBuilder()
            conn.inputStream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val json = l.removePrefix("data:").trim()
                    if (json.isEmpty() || json == "[DONE]") continue
                    val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: continue
                    // 正文增量在 cmpl.text
                    obj.getAsJsonObject("cmpl")?.stringOrNull("text")?.let {
                        if (it.isNotEmpty()) sb.append(it)
                    }
                    val finish = obj.getAsJsonObject("cmpl")?.stringOrNull("finish_reason").orEmpty()
                    if (finish.isNotEmpty()) break
                }
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    /** Connect RPC：access token（kimi-auth cookie）走这里。 */
    private fun askConnect(
        token: String,
        chatId: String,
        question: String,
        model: String,
    ): String {
        val payload = JsonObject().apply {
            add("chat", JsonObject().apply {
                addProperty("id", chatId)
                addProperty("name", "")
            })
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("blocks", JsonArray().apply {
                        add(JsonObject().apply {
                            add("message", JsonObject().apply {
                                addProperty("type", "text")
                                add("text", JsonObject().apply {
                                    addProperty("content", question)
                                })
                            })
                        })
                    })
                })
            })
        }
        val conn = HttpSupport.open(
            "$BASE/apiv2/kimi.gateway.chat.v1.ChatService/Chat",
            "POST",
            mapOf(
                "Authorization" to "Bearer $token",
                "Cookie" to "kimi-auth=$token",
                "Content-Type" to "application/connect+json",
                "Accept" to "application/connect+json",
                "Connect-Protocol-Version" to "1",
                "Origin" to "https://kimi.moonshot.cn",
                "Referer" to "https://kimi.moonshot.cn/",
                "User-Agent" to USER_AGENT,
            ),
            payload.toString(),
            connectTimeoutMs = 20_000,
            readTimeoutMs = 300_000,
        )
        return try {
            val status = conn.responseCode
            if (status !in 200..299) {
                val err = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
                throw RuntimeException("Kimi HTTP $status：${err.take(300)}")
            }
            val sb = StringBuilder()
            conn.inputStream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    val json = l.removePrefix("data:").trim()
                    if (json.isEmpty()) continue
                    val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: continue
                    obj.getAsJsonObject("text")?.stringOrNull("content")?.let {
                        if (it.isNotEmpty()) sb.append(it)
                    }
                    if (obj.has("done") || obj.stringOrNull("event") == "done") break
                }
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    private fun systemPrompt(body: JsonObject): String? {
        val messages = body.getAsJsonArray("messages") ?: return null
        val parts = mutableListOf<String>()
        for (i in 0 until messages.size()) {
            val m = runCatching { messages[i].asJsonObject }.getOrNull() ?: continue
            if (m.stringOrNull("role") == "system") {
                val c = m.get("content")
                if (c != null && c.isJsonPrimitive) parts.add(c.asString)
            }
        }
        return parts.joinToString("\n").ifEmpty { null }
    }

    private fun lastUserMessage(body: JsonObject): String {
        val messages = body.getAsJsonArray("messages") ?: return ""
        for (i in messages.size() - 1 downTo 0) {
            val m = runCatching { messages[i].asJsonObject }.getOrNull() ?: continue
            if (m.stringOrNull("role") != "user") continue
            val c = m.get("content")
            return when {
                c == null || c.isJsonNull -> ""
                c.isJsonPrimitive -> c.asString
                c.isJsonArray -> c.asJsonArray.mapNotNull { p ->
                    runCatching { p.asJsonObject }.getOrNull()?.stringOrNull("text")
                }.joinToString("")
                else -> ""
            }
        }
        return ""
    }

    private fun newChatId(): String =
        "c" + nowMillis().toString(16) + seq.incrementAndGet().toString(16)

    override fun classify(status: Int, body: String): UpstreamError = when {
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "Kimi 凭证已失效，请重新登录", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "Kimi 触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "Kimi 服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "Kimi 返回 $status", status.toLong())
    }

    companion object {
        const val ID = "kimi"
        private const val BASE = "https://kimi.moonshot.cn"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        private val MODELS = listOf(
            "kimi-k2" to "Kimi K2",
            "kimi-k2-turbo" to "Kimi K2 Turbo",
            "moonshot-v1-128k" to "Moonshot v1 128K",
            "moonshot-v1-32k" to "Moonshot v1 32K",
        )
    }
}
