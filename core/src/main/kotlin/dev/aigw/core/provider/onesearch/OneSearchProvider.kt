package dev.aigw.core.provider.onesearch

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
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.newCompletionId
import dev.aigw.core.util.stringOrNull
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class OneSearchProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "AI 反代网关"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("chat-ai.begamob.com")

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("key", "auto") }
        return ProviderAccount(id, "onesearch", "AI 反代网关", secret.toString())
    }

    // 随便填即可用：无账号也返回静态模型表（模型页默认展示，带「随便填即可」提示）。
    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView =
        ProviderModelCatalogView(
            MODELS.map { ProviderModel(id = it.first, name = it.second) },
            fromFallback = true,
            error = "",
        )

    override fun resolveModel(requested: String): String {
        val model = requested.trim().substringAfter('/').ifEmpty { requested.trim() }
        return when (model.lowercase()) {
            "gpt-5-mini", "gpt-5", "gpt-4o", "gpt-4" -> "gpt-5-mini"
            "gemini-2.5-pro", "gemini-2.5", "gemini" -> "gemini-2.5-pro"
            else -> model.ifEmpty { "gpt-5-mini" }
        }
    }

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))
        val messages = buildMessages(openAiBody)
        if (messages.size() == 0) return FailedChatCall(400, "没有可发送的消息")

        val text = try {
            askOnce(messages.toString(), model)
        } catch (e: Exception) {
            return FailedChatCall(502, e.message ?: "对话失败")
        }
        if (text.isEmpty()) return FailedChatCall(502, "上游返回空内容")

        return if (streaming) {
            StreamingChatCall(
                status = 200,
                stream = ByteArrayInputStream(renderSse(text, model).toByteArray(StandardCharsets.UTF_8)),
            )
        } else {
            dev.aigw.core.provider.AggregatedChatCall(200, renderCompletion(text, model))
        }
    }

    /**
     * 把客户端的 OpenAI `messages` 转成上游接受的形态。
     *
     * 上游只认 `user` / `assistant` 两种角色，且 `content` 必须是 `[{type:text,text:...}]`。
     * `system` 不能单独发，折成前缀拼在**下一条**消息前面；`assistant` 照发（上游支持多轮）；
     * 末尾没带走的 `system` / `tool` 结果会作为一条额外的 user 补发。
     * 原先只取最后一条 user 消息，导致多轮上下文与 system 提示全部丢失。
     */
    private fun buildMessages(openAiBody: String): JsonArray {
        val out = JsonArray()
        val body = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return out
        val messages = body.getAsJsonArray("messages") ?: return out
        val pending = StringBuilder()
        var hasUser = false
        for (element in messages) {
            val msg = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val role = msg.stringOrNull("role") ?: "user"
            val content = contentText(msg)
            when (role) {
                "system", "developer" -> pending.append("[系统] ").append(content).append('\n')
                "assistant" -> {
                    val sb = StringBuilder(content)
                    msg.getAsJsonArray("tool_calls")?.forEach { tc ->
                        val fn = runCatching { tc.asJsonObject.getAsJsonObject("function") }.getOrNull() ?: return@forEach
                        val name = fn.stringOrNull("name").orEmpty()
                        if (name.isEmpty()) return@forEach
                        val args = fn.stringOrNull("arguments").orEmpty().ifBlank { "{}" }
                        sb.append("\nTOOL_CALL: ").append(name).append('(').append(args).append(')')
                    }
                    val prefix = takePrefix(pending)
                    val text = if (prefix.isNotEmpty()) prefix + "\n" + sb else sb.toString()
                    out.add(textMessage("assistant", text))
                }
                "tool" -> {
                    pending.append("[工具结果] ").append(content)
                    val id = msg.stringOrNull("tool_call_id").orEmpty()
                    if (id.isNotBlank()) pending.append("\n（以上是调用ID ").append(id).append(" 的真实返回结果）")
                    pending.append('\n')
                }
                else -> {
                    val prefix = takePrefix(pending)
                    val text = if (prefix.isNotEmpty()) prefix + "\n" + content else content
                    out.add(textMessage("user", text))
                    hasUser = true
                }
            }
        }
        if (!hasUser) {
            val rest = pending.toString().trim()
            if (rest.isNotEmpty()) out.add(textMessage("user", rest))
        } else if (pending.isNotEmpty()) {
            out.add(textMessage("user", pending.toString().trim()))
        }
        return out
    }

    private fun takePrefix(pending: StringBuilder): String {
        if (pending.isEmpty()) return ""
        val text = pending.toString()
        pending.setLength(0)
        return text
    }

    private fun textMessage(role: String, text: String): JsonObject = JsonObject().apply {
        addProperty("role", role)
        add("content", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", text)
            })
        })
    }

    /** 把 content 统一成纯文本：兼容字符串与 OpenAI 的 `[{type:text,text}]` 分段格式。 */
    private fun contentText(msg: JsonObject): String {
        val content = msg.get("content") ?: return ""
        if (content.isJsonNull) return ""
        if (content.isJsonPrimitive) return content.asString
        if (!content.isJsonArray) return ""
        val sb = StringBuilder()
        for (part in content.asJsonArray) {
            val obj = runCatching { part.asJsonObject }.getOrNull() ?: continue
            val text = obj.get("text") ?: continue
            if (text.isJsonPrimitive) sb.append(text.asString)
        }
        return sb.toString()
    }

    private fun askOnce(upstreamMessages: String, model: String): String {
        val body = JsonObject().apply {
            add("messages", JsonParser.parseString(upstreamMessages).asJsonArray)
            addProperty("model", model)
            addProperty("response_length", "Auto")
            addProperty("response_tone", "default")
            addProperty("topic_type", "")
            addProperty("image_and_analytic", true)
            addProperty("is_image_vip", true)
        }.toString()

        val token = mintToken()
        val userHeader = buildUserHeader("", "")
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "user-header" to userHeader,
            "x-adjust-id" to "",
            "x-app-version" to APP_VERSION,
            "x-app-bundle-id" to BUNDLE_ID,
            "x-os" to "android",
            "Content-Type" to "application/json; charset=UTF-8",
            "Accept" to "text/event-stream",
            // 缺 User-Agent 会被上游 Cloudflare 拦成 HTML 页面，必须带成官方客户端的 okhttp
            "User-Agent" to "okhttp/4.12.0",
        )
        val conn = HttpSupport.open(
            "$BASE$CHAT_PATH", "POST", headers, body,
            connectTimeoutMs = 20_000, readTimeoutMs = 300_000,
        )
        return try {
            if (conn.responseCode !in 200..299) {
                val err = HttpSupport.readLimited(conn.errorStream)
                throw RuntimeException("HTTP ${conn.responseCode}: $err")
            }
            conn.inputStream.bufferedReader().use { reader ->
                val sb = StringBuilder()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                    val data = obj.getAsJsonObject("data")
                    val text = data?.stringOrNull("content") ?: data?.stringOrNull("contentText")
                    if (!text.isNullOrEmpty()) sb.append(text)
                }
                sb.toString()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun mintToken(): String {
        val headerJson = JsonObject().apply {
            addProperty("alg", "HS256")
            addProperty("typ", "JWT")
        }.toString()
        val now = nowMillis()
        val payloadJson = JsonObject().apply {
            addProperty("iat", now)
            addProperty("exp", now + 1_800_000)
            addProperty("bundleId", BUNDLE_ID)
            addProperty("os", "Android")
            addProperty("versionApp", APP_VERSION)
            addProperty("timezone", "Asia/Shanghai")
        }.toString()
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val h = b64.encodeToString(headerJson.toByteArray(StandardCharsets.UTF_8))
        val p = b64.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$h.$p"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val sig = b64.encodeToString(mac.doFinal(signingInput.toByteArray(StandardCharsets.UTF_8)))
        return "$signingInput.$sig"
    }

    private fun buildUserHeader(userId: String, deviceId: String): String =
        "bundleId:$BUNDLE_ID/versionApp:$APP_VERSION/OS:Android/osVersion:27/userId:$userId/deviceId:$deviceId"

    private fun renderSse(text: String, model: String): String {
        val id = newCompletionId()
        val created = nowMillis() / 1000
        val sb = StringBuilder()
        val chunkSize = 4
        for (i in 0 until text.length step chunkSize) {
            val chunk = text.substring(i, minOf(i + chunkSize, text.length))
            sb.append("data: ").append(JsonObject().apply {
                addProperty("id", id)
                addProperty("object", "chat.completion.chunk")
                addProperty("created", created)
                addProperty("model", model)
                add("choices", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("index", 0)
                        add("delta", JsonObject().apply { addProperty("content", chunk) })
                        add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                    })
                })
            }.toString()).append("\n\n")
        }
        sb.append("data: ").append(JsonObject().apply {
            addProperty("id", id)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", model)
            add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", JsonObject())
                    addProperty("finish_reason", "stop")
                })
            })
        }.toString()).append("\n\n")
        sb.append("data: [DONE]\n\n")
        return sb.toString()
    }

    private fun renderCompletion(text: String, model: String): String = JsonObject().apply {
        addProperty("id", newCompletionId())
        addProperty("object", "chat.completion")
        addProperty("created", nowMillis() / 1000)
        addProperty("model", model)
        add("choices", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("index", 0)
                add("message", JsonObject().apply {
                    addProperty("role", "assistant")
                    addProperty("content", text)
                })
                addProperty("finish_reason", "stop")
            })
        })
        add("usage", JsonObject().apply {
            addProperty("prompt_tokens", 0)
            addProperty("completion_tokens", 0)
            addProperty("total_tokens", 0)
        })
    }.toString()

    override fun classify(status: Int, body: String): UpstreamError = when {
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "AI 反代网关凭证已失效", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "AI 反代网关触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "AI 反代网关服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.SERVER, "AI 反代网关返回 $status", status.toLong())
    }

    companion object {
        const val ID = "onesearch"
        const val BASE = "https://chat-ai.begamob.com"
        const val CHAT_PATH = "/api/v3/chat/stream"
        const val SECRET = "stteam-ikameglobal-chatapiopenai"
        const val BUNDLE_ID = "com.chat.chatai.chatbot.aichatbot"
        const val APP_VERSION = "1.5.7"
        private val MODELS = listOf(
            "gpt-5-mini" to "GPT-5 mini",
            "gemini-2.5-pro" to "Gemini 2.5 Pro",
        )
    }
}
