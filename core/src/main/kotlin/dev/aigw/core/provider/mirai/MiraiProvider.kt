package dev.aigw.core.provider.mirai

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

/**
 * Mirai（`mirai.moonshot.cn` 系）。
 *
 * 游客登录拿 token，对话走 socket.io 长连接（EIO=4）。
 * 这里用 HTTP 长轮询兜底：socket.io 也支持 polling transport。
 */
class MiraiProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "Mirai"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("mirai.qq.com", "mirai.moonshot.cn")

    private val guestTokens = ConcurrentHashMap<String, String>()

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("key", text) }
        return ProviderAccount(id, "mirai", "Mirai", secret.toString())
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
        val body = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体无法解析")
        val model = resolveModel(body.stringOrNull("model").orEmpty())
        val question = lastUserMessage(body)
        if (question.isEmpty()) return FailedChatCall(400, "没有可发送的用户消息")

        val text = try {
            val token = guestTokens.getOrPut(account.uid) { guestLogin() }
            askOnce(token, question, model)
        } catch (e: Exception) {
            guestTokens.remove(account.uid)
            return FailedChatCall(502, e.message ?: "对话失败")
        }
        if (text.isEmpty()) return FailedChatCall(502, "上游返回空内容")

        return StreamingChatCall(
            200,
            ByteArrayInputStream(renderSse(text, model).toByteArray(StandardCharsets.UTF_8)),
        )
    }

    private fun guestLogin(): String {
        val conn = HttpSupport.open(
            "$BASE/api/guest/login", "POST",
            mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            "{}",
            connectTimeoutMs = 15_000, readTimeoutMs = 20_000,
        )
        return try {
            val text = HttpSupport.readBody(conn)
            val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: throw RuntimeException("游客登录响应无法解析")
            obj.stringOrNull("token")
                ?: obj.getAsJsonObject("data")?.stringOrNull("token")
                ?: throw RuntimeException("游客登录响应里没有 token")
        } finally {
            conn.disconnect()
        }
    }

    private fun askOnce(token: String, question: String, model: String): String {
        val body = JsonObject().apply {
            addProperty("message", question)
            addProperty("model", model)
        }.toString()
        val conn = HttpSupport.open(
            "$BASE/api/chat", "POST",
            mapOf(
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json",
                "Accept" to "text/event-stream",
            ),
            body,
            connectTimeoutMs = 20_000, readTimeoutMs = 300_000,
        )
        return try {
            val sb = StringBuilder()
            conn.inputStream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                    val t = obj.stringOrNull("text")
                        ?: obj.stringOrNull("content")
                        ?: obj.getAsJsonObject("data")?.stringOrNull("text")
                    if (!t.isNullOrEmpty()) sb.append(t)
                }
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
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

    private fun renderSse(text: String, model: String): String {
        val id = newCompletionId()
        val created = nowMillis() / 1000
        val sb = StringBuilder()
        for (i in text.indices step 4) {
            val chunk = text.substring(i, minOf(i + 4, text.length))
            sb.append("data: ").append(JsonObject().apply {
                addProperty("id", id); addProperty("object", "chat.completion.chunk")
                addProperty("created", created); addProperty("model", model)
                add("choices", JsonArray().apply { add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", JsonObject().apply { addProperty("content", chunk) })
                    add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                }) })
            }).append("\n\n")
        }
        sb.append("data: ").append(JsonObject().apply {
            addProperty("id", id); addProperty("object", "chat.completion.chunk")
            addProperty("created", created); addProperty("model", model)
            add("choices", JsonArray().apply { add(JsonObject().apply {
                addProperty("index", 0); add("delta", JsonObject())
                addProperty("finish_reason", "stop")
            }) })
        }).append("\n\n")
        sb.append("data: [DONE]\n\n")
        return sb.toString()
    }

    override fun classify(status: Int, body: String): UpstreamError = when {
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "Mirai 凭证已失效", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "Mirai 触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "Mirai 服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "Mirai 返回 $status", status.toLong())
    }

    companion object {
        const val ID = "mirai"
        private const val BASE = "https://mirai.qq.com"

        private val MODELS = listOf(
            "mirai-default" to "Mirai 默认",
            "mirai-pro" to "Mirai Pro",
        )
    }
}
