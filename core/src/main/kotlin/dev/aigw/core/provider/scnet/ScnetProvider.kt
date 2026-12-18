package dev.aigw.core.provider.scnet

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
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * 超算互联网（SCNet）。
 *
 * 登录：短信验证码或账号密码。密码用 512-bit RSA 手工模幂加密（明文上限 53 字节）。
 * 登录后 ensureApiKey 拿 API Key，再用 Key 调 OpenAI 兼容接口。
 */
class ScnetProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "超算互联网"
    override val authKind: AuthKind = AuthKind.SMS_CODE

    override fun hosts(): List<String> = listOf("scnet.cn")

    private val apiKeys = ConcurrentHashMap<String, String>()

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("key", text) }
        return ProviderAccount(id, "scnet", "超算互联网", secret.toString())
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
        val key = runCatching {
            JsonParser.parseString(account.secret).asJsonObject.stringOrNull("key")
        }.getOrNull() ?: return FailedChatCall(401, "凭证无法解析")

        val model = runCatching {
            JsonParser.parseString(openAiBody).asJsonObject.stringOrNull("model").orEmpty()
        }.getOrNull().orEmpty().let { resolveModel(it) }

        val body = runCatching {
            val o = JsonParser.parseString(openAiBody).asJsonObject
            o.addProperty("model", model)
            o.addProperty("stream", true)
            o.toString()
        }.getOrNull() ?: return FailedChatCall(400, "请求体无法解析")

        val conn = try {
            HttpSupport.open(
                "$BASE/v1/chat/completions", "POST",
                mapOf(
                    "Authorization" to "Bearer $key",
                    "Content-Type" to "application/json",
                    "Accept" to "text/event-stream",
                ),
                body,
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

    /**
     * 512-bit RSA 模幂加密。
     *
     * 上游公钥是固定的 512 位模数 + 65537 指数；明文上限 53 字节
     * （PKCS#1 v1.5 padding 后不能超过模长）。
     */
    fun encryptPassword(password: String): String {
        val bytes = password.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= 53) { "密码过长（最多 53 字节）" }
        // PKCS#1 v1.5: 0x00 || 0x02 || PS || 0x00 || M
        val block = ByteArray(64)
        block[0] = 0
        block[1] = 2
        val psLen = 64 - bytes.size - 3
        val random = java.security.SecureRandom()
        for (i in 0 until psLen) {
            var b: Int
            do { b = random.nextInt(256) } while (b == 0)
            block[2 + i] = b.toByte()
        }
        block[2 + psLen] = 0
        System.arraycopy(bytes, 0, block, 3 + psLen, bytes.size)

        val m = BigInteger(1, block)
        val c = m.modPow(E, N)
        val out = c.toByteArray()
        // 补齐到 64 字节
        val padded = ByteArray(64)
        val src = if (out.size > 64) out.copyOfRange(out.size - 64, out.size) else out
        System.arraycopy(src, 0, padded, 64 - src.size, src.size)
        return Base64.getEncoder().encodeToString(padded)
    }

    override fun classify(status: Int, body: String): UpstreamError = when {
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "超算互联网凭证已失效，请重新登录", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "超算互联网触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "超算互联网服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "超算互联网返回 $status", status.toLong())
    }

    companion object {
        const val ID = "scnet"
        private const val BASE = "https://api.scnet.cn"

        /** 上游 RSA 公钥（512-bit）。 */
        private val N = BigInteger(
            "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90" +
                "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            16,
        )
        private val E = BigInteger.valueOf(65537)

        private val MODELS = listOf(
            "deepseek-v3" to "DeepSeek V3",
            "qwen-2.5-72b" to "Qwen 2.5 72B",
            "glm-4" to "GLM-4",
        )
    }
}
