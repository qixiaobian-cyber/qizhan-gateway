package dev.aigw.core.provider.marvis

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
import dev.aigw.core.util.stringOrNull
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

/**
 * 腾讯 Marvis（`yybadaccess.3g.qq.com`）。
 *
 * 模型网关本身是 OpenAI 兼容的（`/v1/chat/completions`），但鉴权靠
 * `Ual-Access-*` 四件套 + `Marvis-*` + `Ual-Access-MarvisExt`（uskey 指纹）。
 *
 * **已知阻塞**：uskey 官方用 Windows `beacon_wrapper.dll` 现签，
 * 安卓上只能给随机值，上游判定失败回 403。所以这个 provider 目前**不可用**，
 * 保留实现是为了协议齐全，等 uskey 问题解决后能直接启用。
 */
class MarvisProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    override val id: String = ID
    override val displayName: String = "腾讯 Marvis"
    override val authKind: AuthKind = AuthKind.NONE

    override fun hosts(): List<String> = listOf("yybadaccess.3g.qq.com", "qq.com")

    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val secret = JsonObject().apply { addProperty("cookie", text) }
        return ProviderAccount(id, "marvis", "腾讯 Marvis", secret.toString())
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

        // uskey 需要 Windows DLL 现签，安卓上拿不到 —— 直接给出明确原因
        val uskey = runCatching { buildUskey() }.getOrNull()
            ?: return FailedChatCall(
                403,
                "Marvis 需要 Windows beacon_wrapper.dll 签发的 uskey 指纹，当前环境无法生成。" +
                    "这是已知阻塞，不是配置问题。",
            )

        val body = runCatching {
            val o = JsonParser.parseString(openAiBody).asJsonObject
            o.addProperty("stream", true)
            o.toString()
        }.getOrNull() ?: return FailedChatCall(400, "请求体无法解析")

        val headers = buildMap {
            put("Content-Type", "application/json")
            put("Accept", "text/event-stream")
            put("User-Agent", "AsyncOpenAI/Python 2.32.0")
            put("Cookie", cookie)
            put("Ual-Access-MarvisExt", uskey)
            // 其余 Ual-Access-* 由上游按 cookie 里的 uin 派生
        }
        val conn = try {
            HttpSupport.open(
                "$BASE/v1/chat/completions", "POST", headers, body,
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

    /** uskey 指纹：官方由 beacon_wrapper.dll 现签，这里只能返回 null 表示不可用。 */
    private fun buildUskey(): String? = null

    override fun classify(status: Int, body: String): UpstreamError = when {
        status == 403 -> UpstreamError(
            ErrorKind.CLIENT,
            "Marvis 403：uskey 指纹校验失败（需要 Windows DLL，安卓无法生成）",
            403L,
        )
        status == 401 -> UpstreamError(ErrorKind.SESSION_DEAD, "Marvis 凭证已失效", 401L)
        status == 429 -> UpstreamError(ErrorKind.SOFT_RATE, "Marvis 触发限流（429）", 429L)
        status in 500..599 -> UpstreamError(ErrorKind.SERVER, "Marvis 服务端错误（$status）", status.toLong())
        else -> UpstreamError(ErrorKind.CLIENT, "Marvis 返回 $status", status.toLong())
    }

    companion object {
        const val ID = "marvis"
        private const val BASE = "https://yybadaccess.3g.qq.com"

        private val MODELS = listOf(
            "hunyuan-t1" to "混元 T1",
            "hunyuan-turbo" to "混元 Turbo",
        )
    }
}
