package dev.aigw.core.provider.muse

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 应用内登录产出的 muse.ai cookie → 自建 muse2api 账号池的回归。
 *
 * muse2api 的账号就是 muse.ai 的网页登录态，所以 MuseProvider.importCredentials 收到
 * `museCookies` 时要把它 POST 到 `{baseUrl}/admin/accounts`（Bearer apiKey），
 * 本地的 Muse 账号仍是「服务地址 + API Key」这一条。
 */
class MuseProviderCookiesTest {

    private fun provider() = MuseProvider(nowMillis = { 1_000L })

    private fun payload(baseUrl: String, cookies: String) = JsonObject().apply {
        addProperty("baseUrl", baseUrl)
        addProperty("apiKey", "m2a-test")
        addProperty("museCookies", cookies)
    }.toString()

    private fun withUpstream(
        responseBody: String = """{"added":[{"id":"a1"}],"count":1,"essential_missing":[],"warning":""}""",
        status: Int = 200,
        onRequest: (path: String, body: String, auth: String) -> Unit = { _, _, _ -> },
        block: (baseUrl: String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            onRequest(
                exchange.requestURI.path,
                exchange.requestBody.readBytes().toString(Charsets.UTF_8),
                exchange.requestHeaders.getFirst("Authorization").orEmpty(),
            )
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `登录 cookie 会推到 muse2api 账号池`() {
        var path = ""
        var body = ""
        var auth = ""
        withUpstream(onRequest = { p, b, a -> path = p; body = b; auth = a }) { baseUrl ->
            val account = assertNotNull(provider().importCredentials(payload(baseUrl, "hatch_sess=abc; other=1")))
            assertEquals("muse", account.providerId)
            assertTrue(account.uid.startsWith("muse-"), account.uid)
            assertEquals("/admin/accounts", path)
            assertEquals("Bearer m2a-test", auth)
            assertTrue(body.contains("cookie_header"), body)
            assertTrue(body.contains("hatch_sess=abc"), body)
        }
    }

    @Test
    fun `缺 hatch_sess 的 cookie 不提交`() {
        var called = false
        withUpstream(onRequest = { _, _, _ -> called = true }) { baseUrl ->
            assertFailsWith<IllegalStateException> {
                provider().importCredentials(payload(baseUrl, "foo=1"))
            }
            assertTrue(!called, "cookie 不完整时不该往 muse2api 发请求")
        }
    }

    @Test
    fun `muse2api 报缺核心 cookie 时导入失败`() {
        withUpstream(
            responseBody = """{"added":[{"id":"a1"}],"count":1,"essential_missing":["hatch_sess"],"warning":"x"}""",
        ) { baseUrl ->
            assertFailsWith<IllegalStateException> {
                provider().importCredentials(payload(baseUrl, "hatch_sess=abc"))
            }
        }
    }

    @Test
    fun `地址与 Key 文本导入仍可用`() {
        val account = assertNotNull(provider().importCredentials("http://127.0.0.1:18610 m2a-test"))
        assertTrue(account.secret.contains("m2a-test"), account.secret)
    }
}
