package dev.aigw.core.provider.codebuddy

import com.sun.net.httpserver.HttpServer
import dev.aigw.core.provider.ProviderAccount
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 国际版模型目录按 User-Agent 分流：CLI UA 只回 26 个旧模型，桌面端 UA `WorkBuddy/1.0.0`
 * 才回完整清单（含 kimi-k3.2-flash / hy4.1-flash）。客户端曾因未同步服务端的 UA 修复，
 * 模型页国际版只剩 26 款。
 */
class CodeBuddyGlobalModelsUaTest {

    private fun fakeJwt(): String {
        val payload = """{"iss":"https://www.workbuddy.ai"}"""
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "eyJhbGciOiJIUzI1NiJ9.$encoded.sig"
    }

    @Test
    fun `国际版目录请求使用桌面端 UA 并拿到完整清单`() {
        val cliOnly = """{"code":0,"data":{"agents":[{"name":"cli","models":["old-model"]}],"models":[{"id":"old-model","name":"Old"}]}}"""
        val full = """{"code":0,"data":{"agents":[{"name":"cli","models":["old-model","kimi-k3.2-flash","hy4.1-flash"]}],
            "models":[{"id":"old-model","name":"Old"},{"id":"kimi-k3.2-flash","name":"Kimi K3.2 Flash"},
            {"id":"hy4.1-flash","name":"HY4.1 Flash"}]}}"""
        var ua = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v3/config") { exchange ->
            ua = exchange.requestHeaders.getFirst("User-Agent").orEmpty()
            val body = if (ua == CodeBuddyProvider.DESKTOP_UA) full else cliOnly
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            val provider = CodeBuddyProvider(
                endpointFor = {
                    CodeBuddyProvider.Companion.Endpoint(
                        label = "国际版假上游",
                        chatBase = "http://127.0.0.1:${server.address.port}",
                        billingBase = "http://127.0.0.1:${server.address.port}",
                        origin = "http://127.0.0.1:${server.address.port}",
                        modelsPath = "/v3/config",
                    )
                },
            )
            val account = assertNotNull(
                provider.importCredentials("""{"accessToken":"${fakeJwt()}","uid":"u1","domain":"workbuddy.ai"}"""),
            )
            assertEquals(CodeBuddyProvider.REGION_GLOBAL, provider.regionOf(account))
            val catalog = provider.listModels(ProviderAccount(account.providerId, account.uid, account.nickname, account.secret))
            assertEquals(CodeBuddyProvider.DESKTOP_UA, ua)
            assertEquals(listOf("old-model", "kimi-k3.2-flash", "hy4.1-flash"), catalog.models.map { it.id })
            assertEquals("", catalog.error)
        } finally {
            server.stop(0)
        }
    }
}
