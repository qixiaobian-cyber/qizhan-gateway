package dev.aigw.core.provider.zhipu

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

/**
 * 智谱清言（`chatglm.cn`）。
 *
 * 这是个 Flutter 应用，对话协议在 Dart AOT 里。已确认：
 *  - Base：`https://chatglm.cn/chatglm/`
 *  - 开流：POST `mainchat-api/engine/stream`
 *  - 发输入：POST `agent-api/stream/add_input`
 *  - 鉴权：`Authorization: Bearer <access_token>`
 *
 * 注意：请求体格式是从编译后的 Dart 字符串反推的，**未经真机验证**。
 * 如果对话失败，最可能是请求体字段不对。
 */
class ZhipuProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "智谱清言"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("chatglm.cn")

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val token = if (text.startsWith("{")) {
            runCatching {
                val o = JsonParser.parseString(text).asJsonObject
                o.stringOrNull("access_token") ?: o.stringOrNull("token")
            }.getOrNull()
        } else {
            extractToken(text)
        } ?: return null
        if (token.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("access_token", token) }
        return ProviderAccount(id, "zhipu", "智谱清言", secret.toString())
    }

    /**
     * 从 cookie 串里抠 access_token。
     *
     * 抠不到返回空串——不能「把整串当 token」：未登录时页面也有一堆游客 cookie，
     * 那样会建出一个永远 401 的账号。宁可让导入失败，也不留脏账号。
     */
    private fun extractToken(raw: String): String {
        for (pair in raw.split(";")) {
            val t = pair.trim()
            val eq = t.indexOf('=')
            if (eq <= 0) continue
            val k = t.substring(0, eq).trim()
            if (k == "access_token" || k == "token" || k == "atoken") {
                return t.substring(eq + 1).trim()
            }
        }
        return ""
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

        val text = try {
            askOnce(token, question, model)
        } catch (e: Exception) {
            return FailedChatCall(502, e.message ?: "对话失败")
        }
        if (text.isEmpty()) return FailedChatCall(502, "上游返回空内容")

        return StreamingChatCall(
            200,
            ByteArrayInputStream(renderSse(text, model).toByteArray(StandardCharsets.UTF_8)),
        )
    }

    private fun askOnce(token: String, question: String, model: String): String {
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
        )
        val body = JsonObject().apply {
            addProperty("chat_type", "user_chat")
            addProperty("is_cache", false)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("content", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", question)
                        })
                    })
                })
            })
            add("meta_data", JsonObject().apply { addProperty("model", model) })
        }.toString()

        val conn = HttpSupport.open(
            "$BASE${SEND_PATH}", "POST", headers, body,
            connectTimeoutMs = 20_000, readTimeoutMs = 300_000,
        )
        return try {
            if (conn.responseCode !in 200..299) {
                val err = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
                throw RuntimeException("HTTP ${conn.responseCode}: $err")
            }
            val sb = StringBuilder()
            conn.inputStream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                    // 正文可能在多处，逐个试
                    val t = obj.stringOrNull("message")
                        ?: obj.stringOrNull("text")
                        ?: obj.stringOrNull("content")
                        ?: obj.getAsJsonObject("data")?.stringOrNull("content")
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
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "智谱凭证已失效，请重新登录", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "智谱触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "智谱服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "智谱返回 $status", status.toLong())
    }

    companion object {
        const val ID = "zhipu"
        private const val BASE = "https://chatglm.cn/chatglm/"
        private const val SEND_PATH = "mainchat-api/engine/stream"

        private val MODELS = listOf(
            "glm-4" to "GLM-4",
            "glm-4-plus" to "GLM-4 Plus",
            "glm-4-flash" to "GLM-4 Flash",
            "glm-4.5" to "GLM-4.5",
            "glm-4.6" to "GLM-4.6",
        )
    }
}
