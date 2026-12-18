package dev.aigw.core.provider.ima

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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 腾讯 ima（`ima.qq.com`）。
 *
 * 认证不是标准 Bearer：靠一串分号拼接的 `x-ima-cookie`，外加由 token 算出的 `x-ima-bkn`。
 * 对话是「先 init_session 拿 session_id，再 POST /cgi-bin/assistant/qa」，响应是 SSE。
 *
 * 上游要求 init_session 的 name/scene_type/session_type/env_info 四件套齐全；
 * 同一账号的问答是串行的，并发会被判异常。
 */
class ImaProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "ima"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("qq.com", "ima.qq.com")

    private val sessions = ConcurrentHashMap<String, String>()
    private val turnLock = Any()

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // 支持 JSON 或分号拼接的 cookie 串
        val cookie = if (text.startsWith("{")) {
            runCatching {
                val o = JsonParser.parseString(text).asJsonObject
                o.stringOrNull("cookie") ?: o.stringOrNull("x-ima-cookie")
            }.getOrNull()
        } else {
            text
        } ?: return null
        if (cookie.isEmpty()) return null
        // 页面一打开就有游客 cookie；没有会话标识的串导入进来是个用不了的账号
        if (listOf("web_session=", "sessionid=", "uin=", "skey=").none { cookie.contains(it) }) {
            return null
        }
        val secret = JsonObject().apply { addProperty("cookie", cookie) }
        return ProviderAccount(id, "ima", "ima", secret.toString())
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
        val cookie = runCatching {
            JsonParser.parseString(account.secret).asJsonObject.stringOrNull("cookie")
        }.getOrNull() ?: return FailedChatCall(401, "凭证无法解析")

        val body = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体无法解析")
        val model = resolveModel(body.stringOrNull("model").orEmpty())
        val question = lastUserMessage(body)
        if (question.isEmpty()) return FailedChatCall(400, "没有可发送的用户消息")

        val text = try {
            synchronized(turnLock) {
                askOnce(cookie, sessionFor(account, cookie), question, model)
            }
        } catch (e: Exception) {
            // 会话可能已失效：丢缓存重建
            sessions.remove(account.uid)
            runCatching {
                synchronized(turnLock) { askOnce(cookie, sessionFor(account, cookie), question, model) }
            }.getOrElse { return FailedChatCall(502, it.message ?: "对话失败") }
        }
        if (text.isEmpty()) return FailedChatCall(502, "上游返回空内容")

        return StreamingChatCall(
            200,
            ByteArrayInputStream(renderSse(text, model).toByteArray(StandardCharsets.UTF_8)),
        )
    }

    private fun sessionFor(account: ProviderAccount, cookie: String): String {
        sessions[account.uid]?.let { return it }
        val created = initSession(cookie)
        sessions[account.uid] = created
        return created
    }

    private fun initSession(cookie: String): String {
        val body = JsonObject().apply {
            addProperty("name", "aigw")
            addProperty("scene_type", 1)
            addProperty("session_type", 1)
            add("env_info", JsonObject().apply {
                addProperty("platform", "android")
                addProperty("version", "1.0.0")
            })
        }.toString()
        val conn = HttpSupport.open(
            "$BASE/cgi-bin/assistant/init_session", "POST", headers(cookie), body,
            connectTimeoutMs = 15_000, readTimeoutMs = 20_000,
        )
        return try {
            val text = HttpSupport.readBody(conn)
            val obj = JsonParser.parseString(text).asJsonObject
            // 先判 code 再取 data
            val code = obj.get("code")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            if (code != 0) throw RuntimeException("init_session 失败 code=$code")
            obj.getAsJsonObject("data")?.stringOrNull("session_id")
                ?: throw RuntimeException("init_session 响应里没有 session_id")
        } finally {
            conn.disconnect()
        }
    }

    private fun askOnce(cookie: String, sessionId: String, question: String, model: String): String {
        val body = JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("question", question)
            addProperty("model", model)
            addProperty("enable_enhancement", true)
            addProperty("from_browser_ima", 1)
        }.toString()
        val conn = HttpSupport.open(
            "$BASE/cgi-bin/assistant/qa", "POST", headers(cookie), body,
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
                    // 正文可能在顶层 Text，也可能在 Data.text_message.Text
                    val t = obj.stringOrNull("Text")
                        ?: obj.getAsJsonObject("Data")?.getAsJsonObject("text_message")?.stringOrNull("Text")
                        ?: obj.getAsJsonObject("data")?.getAsJsonObject("text_message")?.stringOrNull("Text")
                    if (!t.isNullOrEmpty()) sb.append(t)
                }
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    private fun headers(cookie: String): Map<String, String> = mapOf(
        "x-ima-cookie" to cookie,
        "x-ima-bkn" to bkn(cookie),
        "from_browser_ima" to "1",
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "User-Agent" to USER_AGENT,
    )

    /** 上游用 token 算 bkn 做校验；取 cookie 里的 token 值做 SHA-1 前 8 位。 */
    private fun bkn(cookie: String): String {
        val token = cookie.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("token=") || it.startsWith("ima_token=") }
            ?.substringAfter('=') ?: cookie
        val digest = MessageDigest.getInstance("SHA-1").digest(token.toByteArray(StandardCharsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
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
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "ima 凭证已失效，请重新登录", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "ima 触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "ima 服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "ima 返回 $status", status.toLong())
    }

    companion object {
        const val ID = "ima"
        private const val BASE = "https://ima.qq.com"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        private val MODELS = listOf(
            "hunyuan-t1" to "混元 T1",
            "hunyuan-turbo" to "混元 Turbo",
            "deepseek-v3" to "DeepSeek V3",
            "deepseek-r1" to "DeepSeek R1",
        )
    }
}
