package dev.aigw.core.provider.capy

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
import java.util.UUID

/**
 * Capy（`capy.ai`）。
 *
 * 对话是「先创建 jam，再轮询事件」：
 *   1. POST /api/jams 拿 jam_id
 *   2. 轮询 GET /api/jams/{id}/events 拿增量
 */
class CapyProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "Capy"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("capy.ai")

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("cookie", text) }
        return ProviderAccount(id, "capy", "Capy", secret.toString())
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
            askOnce(cookie, question, model)
        } catch (e: Exception) {
            return FailedChatCall(502, e.message ?: "对话失败")
        }
        if (text.isEmpty()) return FailedChatCall(502, "上游返回空内容")

        return StreamingChatCall(
            200,
            ByteArrayInputStream(renderSse(text, model).toByteArray(StandardCharsets.UTF_8)),
        )
    }

    private fun askOnce(cookie: String, question: String, model: String): String {
        val headers = mapOf(
            "Cookie" to cookie,
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "User-Agent" to USER_AGENT,
        )
        // 1. 创建 jam
        val createBody = JsonObject().apply {
            addProperty("prompt", question)
            addProperty("model", model)
            addProperty("stream", true)
        }.toString()
        val createConn = HttpSupport.open(
            "$BASE/api/jams", "POST", headers, createBody,
            connectTimeoutMs = 20_000, readTimeoutMs = 30_000,
        )
        val jamId = try {
            val text = HttpSupport.readBody(createConn)
            val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: throw RuntimeException("创建 jam 响应无法解析")
            obj.stringOrNull("id")
                ?: obj.getAsJsonObject("data")?.stringOrNull("id")
                ?: throw RuntimeException("创建 jam 响应里没有 id：${text.take(200)}")
        } finally {
            createConn.disconnect()
        }

        // 2. 轮询事件
        val sb = StringBuilder()
        var lastIndex = 0
        val deadline = nowMillis() + 300_000
        while (nowMillis() < deadline) {
            val conn = HttpSupport.open(
                "$BASE/api/jams/$jamId/events?after=$lastIndex", "GET", headers,
                connectTimeoutMs = 15_000, readTimeoutMs = 30_000,
            )
            val (done, payload) = try {
                val text = HttpSupport.readBody(conn)
                parseEvents(text, sb, lastIndex) to text
            } finally {
                conn.disconnect()
            }
            if (done.first) break
            lastIndex = done.second
            Thread.sleep(600)
        }
        return sb.toString()
    }

    /** 解析事件数组；返回 (是否结束, 下一个游标)。 */
    private fun parseEvents(text: String, sb: StringBuilder, cursor: Int): Pair<Boolean, Int> {
        val arr = runCatching { JsonParser.parseString(text).asJsonArray }.getOrNull()
            ?: runCatching {
                JsonParser.parseString(text).asJsonObject.getAsJsonArray("events")
            }.getOrNull() ?: return false to cursor
        var next = cursor
        var done = false
        for (i in 0 until arr.size()) {
            val ev = runCatching { arr[i].asJsonObject }.getOrNull() ?: continue
            next++
            when (ev.stringOrNull("type").orEmpty()) {
                "message", "delta", "text" -> {
                    val t = ev.stringOrNull("content") ?: ev.stringOrNull("text")
                    if (!t.isNullOrEmpty()) sb.append(t)
                }
                "done", "complete", "finish" -> done = true
            }
        }
        return done to next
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
        status == 401 || status == 403 ->
            UpstreamError(ErrorKind.SESSION_DEAD, "Capy 凭证已失效，请重新登录", status.toLong())
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "Capy 触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "Capy 服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "Capy 返回 $status", status.toLong())
    }

    companion object {
        const val ID = "capy"
        private const val BASE = "https://capy.ai"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        private val MODELS = listOf(
            "claude-sonnet-4-5" to "Claude Sonnet 4.5",
            "gpt-5" to "GPT-5",
            "gemini-2.5-pro" to "Gemini 2.5 Pro",
        )
    }
}
