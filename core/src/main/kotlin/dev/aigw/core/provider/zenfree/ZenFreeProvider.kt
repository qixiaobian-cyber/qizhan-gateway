package dev.aigw.core.provider.zenfree

import com.google.gson.JsonObject
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.stringOrNull
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * OpenCode Zen 免费层（`opencode.ai/inference/openai/v1`）。
 *
 * 不需要登录：凭据就是公开字符串 `public`。但上游按客户端身份放行——
 * 请求必须带 OpenCode CLI 自己的 UA 与 trace/session 头，否则回 403/429。
 */
class ZenFreeProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "OpenCode Zen"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("opencode.ai")

    /** 无需登录：导入任意非空文本即生成一个可用账号。 */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("key", "public") }
        return ProviderAccount(id, "zen-free", "OpenCode Zen 免费", secret.toString())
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
        val session = opencodeId()
        val trace = hex(16)
        val span = hex(8)
        val headers = mapOf(
            "Authorization" to "Bearer public",
            "Accept" to "*/*",
            "Content-Type" to "application/json",
            "User-Agent" to "opencode/latest/$CLIENT_VERSION/cli",
            "x-opencode-client" to "cli",
            "x-opencode-project" to projectId(),
            "x-opencode-session" to session,
            "x-opencode-session-id" to session,
            "x-session-affinity" to session,
            "x-session-id" to session,
            "b3" to "$trace-$span-1-${hex(8)}",
            "traceparent" to "00-$trace-$span-01",
        )

        val body = forceStream(openAiBody)
        val conn = try {
            HttpSupport.open(
                "$BASE/chat/completions", "POST", headers, body,
                connectTimeoutMs = 20_000, readTimeoutMs = 300_000,
            )
        } catch (e: Exception) {
            return FailedChatCall(0, e.message ?: "连接失败")
        }
        val status = runCatching { conn.responseCode }.getOrElse {
            conn.disconnect()
            return FailedChatCall(0, it.message ?: "连接失败")
        }
        if (status !in 200..299) {
            val text = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, text)
        }
        return StreamingChatCall(status, conn.inputStream) { conn.disconnect() }
    }

    /** 上游要求强制流式；非流式请求补上 stream 与 include_usage。 */
    private fun forceStream(openAiBody: String): String {
        val obj = runCatching {
            com.google.gson.JsonParser.parseString(openAiBody).asJsonObject
        }.getOrNull() ?: return openAiBody
        obj.addProperty("stream", true)
        if (!obj.has("stream_options")) {
            obj.add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
        }
        return obj.toString()
    }

    /**
     * 会话 id：`ses_` + 12 位十六进制（时间戳低 48 位）+ 14 位 base62。
     *
     * 上游校验低 12 位必须 > 4080（即计数 < 15），所以计数器按毫秒重置。
     */
    private fun opencodeId(): String {
        val now = nowMillis()
        val counter = COUNTER.getAndIncrement()
        val ms = now and 0xFFFFFFFFFFFFL
        val suffix = encodeBase62((ms shl 8) or (counter and 0xFF), 14)
        return "ses_" + ms.toString(16).padStart(12, '0') + suffix
    }

    private fun projectId(): String = "prj_" + hex(24)

    private fun encodeBase62(value: Long, width: Int): String {
        val sb = StringBuilder()
        var v = value
        while (v > 0) {
            sb.append(BASE62[(v % 62).toInt()])
            v /= 62
        }
        while (sb.length < width) sb.append('0')
        return sb.reverse().toString().takeLast(width)
    }

    private fun hex(len: Int): String {
        val sb = StringBuilder()
        repeat(len) { sb.append("0123456789abcdef"[RANDOM.nextInt(16)]) }
        return sb.toString()
    }

    override fun classify(status: Int, body: String): UpstreamError = when {
        status == 401 || status == 403 ->
            UpstreamError(ErrorKind.SESSION_DEAD, "OpenCode Zen 拒绝了本次请求（$status）", status.toLong())
        status == 429 ->
            UpstreamError(ErrorKind.SOFT_RATE, "OpenCode Zen 免费额度已用完（429）", 429L)
        status == 404 ->
            UpstreamError(ErrorKind.NOT_FOUND, "OpenCode Zen 模型不存在（404）", 404L)
        status in 500..599 ->
            UpstreamError(ErrorKind.SERVER, "OpenCode Zen 服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "OpenCode Zen 返回 $status", status.toLong())
    }

    companion object {
        const val ID = "zen-free"
        private const val BASE = "https://opencode.ai/inference/openai/v1"
        private const val CLIENT_VERSION = "2.4.2"
        private const val BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

        private val RANDOM = SecureRandom()
        private val COUNTER = AtomicLong(0)

        private val MODELS = listOf(
            "big-pickle" to "Big Pickle",
            "hy4-flash-free" to "HY4 Flash",
            "deepseek-v4.1-flash-free" to "DeepSeek V4.1 Flash",
            "mimo-v2.6-flash-free" to "MiMo V2.6 Flash",
            "iceman-free" to "Iceman",
            "flint-40b-free" to "Flint 40B",
            "beam-free" to "Beam",
            "nemotron-3.5-lightning-free" to "Nemotron 3.5 Lightning",
            "nemotron-3.5-super-vl-free" to "Nemotron 3.5 Super VL",
            "seaglass-alpha-free" to "Seaglass Alpha",
        )
    }
}
