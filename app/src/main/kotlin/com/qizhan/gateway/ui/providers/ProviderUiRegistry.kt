package com.qizhan.gateway.ui.providers

import java.util.concurrent.ConcurrentHashMap
import com.qizhan.gateway.ui.providers.antigravity.AntigravityUi
import com.qizhan.gateway.ui.providers.chatgpt.ChatGPTUi
import com.qizhan.gateway.ui.providers.codebuddy.CodeBuddyUi
import com.qizhan.gateway.ui.providers.custom.CustomUi
import com.qizhan.gateway.ui.providers.loomy.LoomyUi
import com.qizhan.gateway.ui.providers.raccoon.RaccoonUi
import com.qizhan.gateway.ui.providers.trae.TraeUi
import com.qizhan.gateway.ui.providers.onesearch.OneSearchUi
import com.qizhan.gateway.ui.providers.paste.PasteProviderUi
import androidx.compose.ui.graphics.Color

/**
 * 供应商 UI 组件的登记处。
 *
 * 新增一个供应商 = 新增一个 `ProviderUi` 实现 + 在这里加一行。
 * 页面只按 `providerId` 取组件，不认识任何具体供应商。
 */
object ProviderUiRegistry {

    private val builtin: Map<String, ProviderUi> = listOf(
        TraeUi,
        LoomyUi,
        CodeBuddyUi,
        AntigravityUi,
        ChatGPTUi,
        RaccoonUi,
        OneSearchUi,
        // 粘贴凭证型供应商
        PasteProviderUi(
            id = "kimi", title = "Kimi",
            blurb = "Kimi 网页版，WebSocket 协议",
            hint = "粘贴 access_token（或 JSON {\"access_token\":\"...\"}）",
            accent = Color(0xFF3B6FF5), needsLogin = true,
        ),
        PasteProviderUi(
            id = "ima", title = "ima",
            blurb = "腾讯 ima，混元 / DeepSeek",
            hint = "粘贴 x-ima-cookie 串（应用内登录可自动抓取）",
            accent = Color(0xFF2F7DD1), needsLogin = true,
        ),
        PasteProviderUi(
            id = "capy", title = "Capy",
            blurb = "Capy AI，jam 事件流",
            hint = "粘贴 cookie 串",
            accent = Color(0xFF7B5CD6), needsLogin = true,
        ),
        PasteProviderUi(
            id = "mirai", title = "Mirai",
            blurb = "Mirai 游客通道",
            hint = "随便填几个字即可（游客自动登录）",
            accent = Color(0xFFD65C8A),
        ),
        PasteProviderUi(
            id = "scnet", title = "超算互联网",
            blurb = "SCNet，DeepSeek / Qwen / GLM",
            hint = "粘贴 API Key",
            accent = Color(0xFF2E8B57),
        ),
        PasteProviderUi(
            id = "zen-free", title = "OpenCode Zen",
            blurb = "OpenCode Zen 免费层（免费）",
            hint = "无需凭证：随便填几个字点导入即可",
            accent = Color(0xFF17867A),
        ),
        PasteProviderUi(
            id = "duckai", title = "Duck.ai",
            blurb = "DuckDuckGo AI（免费）",
            hint = "可留空匿名使用；也可粘贴登录 cookie",
            accent = Color(0xFFDE5833), needsLogin = true,
        ),
        PasteProviderUi(
            id = "zhipu", title = "智谱清言",
            blurb = "智谱 ChatGLM",
            hint = "粘贴 access_token 或 cookie 串",
            accent = Color(0xFF1A73E8), needsLogin = true,
        ),
        PasteProviderUi(
            id = "marvis", title = "腾讯 Marvis",
            blurb = "腾讯 Marvis（uskey 阻塞，暂不可用）",
            hint = "粘贴 cookie 串",
            accent = Color(0xFF1E6FD9),
        ),
        PasteProviderUi(
            id = "muse", title = "Muse",
            blurb = "Muse（muse.ai）via 自建 muse2api 服务",
            hint = "先粘贴自建 muse2api 的服务地址与 API Key（如：http://192.168.1.5:18610 m2a_…）并点「导入」；再点「应用内登录」用 muse.ai 账号登录，Cookie 会自动上传到 muse2api 账号池",
            accent = Color(0xFF6A5ACD), needsLogin = true,
        ),
    ).associateBy { it.id }

    private val customCache = ConcurrentHashMap<String, ProviderUi>()

    /** 签到站点也是动态的：每个 `checkin:<key>` 一个实例（与 [customCache] 同理）。 */
    private val checkinCache = ConcurrentHashMap<String, ProviderUi>()

    fun of(providerId: String): ProviderUi? = when {
        builtin.containsKey(providerId) -> builtin[providerId]
        // 每个自定义供应商一个实例：组件需要知道自己绑定的 providerId，缓存实例避免重复创建导致 Compose 无法跳过重组
        providerId.startsWith(CUSTOM_PREFIX) -> customCache.computeIfAbsent(providerId) { CustomUi(it) }
        providerId.startsWith(CHECKIN_PREFIX) ->
            checkinCache.computeIfAbsent(providerId) { com.qizhan.gateway.ui.providers.checkinsite.CheckinSiteUi(it) }
        else -> null
    }

    fun require(providerId: String): ProviderUi =
        of(providerId) ?: error("没有为供应商 $providerId 注册 UI 组件")

    const val CUSTOM_PREFIX = "custom:"

    /** 签到站点前缀（见 `NewApiSiteProfile.PREFIX`）。 */
    const val CHECKIN_PREFIX = "checkin:"
}
