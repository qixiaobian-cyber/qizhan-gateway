package com.qizhan.gateway

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.gateway.AccountImportGate
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

/**
 * 通用「应用内登录」页。
 *
 * 打开供应商的网页登录页，登录成功后按 [Profile] 的配置取凭证：
 *  - [Profile.captureCookies] = true：直接读 CookieManager 里的整串 cookie
 *  - 否则执行 [Profile.extractJs]，从 localStorage 里抠 token
 *
 * 自动轮询 + 手动「立即读取」两条路都保留：有些站点的登录态写入时机不固定，
 * 自动抓可能早于写入，手动补一刀更稳。
 */
class TokenLoginActivity : ComponentActivity() {

    private var webView: WebView? = null
    private var status: TextView? = null
    private var progress: ProgressBar? = null
    private var profile: Profile? = null
    private var closed = false
    private var ready = false
    private var saving = false
    private var startedAt = 0L
    // 每次导入用一个新 gate：它 commit 一次就自我关闭，
    // 复用同一个会让「自动轮询成功过一次」之后的手动读取全部报「登录已取消」。
    @Volatile private var commitGate: AccountImportGate? = null
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "token-login").apply { isDaemon = true }
    }
    private var importFuture: Future<*>? = null
    private val handler = Handler(Looper.getMainLooper())

    private val poll = object : Runnable {
        override fun run() {
            if (closed || !ready) return
            if (SystemClock.elapsedRealtime() - startedAt >= LOGIN_TIMEOUT_MS) {
                setStatus("等待超时。可返回手动粘贴凭证")
                return
            }
            if (!saving) capture(auto = true)
            if (!closed) handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val providerId = intent.getStringExtra(EXTRA_PROVIDER_ID).orEmpty()
        val target = PROFILES.firstOrNull { it.providerId == providerId }
        if (target == null) {
            finish()
            return
        }
        profile = target

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(8))
            setBackgroundColor(Color.rgb(0xF5, 0xF5, 0xF5))
        }
        bar.addView(TextView(this).apply {
            text = "${target.title} 登录"
            textSize = 17f
            setTextColor(Color.BLACK)
        })
        bar.addView(TextView(this).apply {
            text = target.tip
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
            setTextColor(Color.rgb(0x77, 0x74, 0x70))
        })
        val statusView = TextView(this).apply {
            text = "等待登录…"
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
            setTextColor(Color.rgb(0x77, 0x74, 0x70))
        }
        status = statusView
        bar.addView(statusView)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        actions.addView(Button(this).apply {
            text = "立即读取"
            setOnClickListener { capture(auto = false) }
        }, weight())
        actions.addView(Button(this).apply {
            text = "重新登录"
            setOnClickListener { resetSession() }
        }, weight())
        actions.addView(Button(this).apply {
            text = "完成"
            setOnClickListener { finish() }
        }, weight())
        bar.addView(actions)

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(3),
            )
        }
        progress = progressBar

        val web = WebView(this)
        webView = web
        val frame = FrameLayout(this)
        frame.addView(web, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        frame.addView(progressBar)

        root.addView(bar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        root.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        setContentView(root)

        configure(web, progressBar)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val w = webView
                if (w != null && w.canGoBack()) w.goBack() else finish()
            }
        })

        // 旧会话可能在服务端已失效，进来先清干净
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        web.clearCache(true)
        web.clearHistory()
        web.clearFormData()
        web.loadUrl(target.loginUrl)
        startedAt = SystemClock.elapsedRealtime()
        handler.postDelayed(poll, POLL_MS)
    }

    override fun onDestroy() {
        // 先置 closed：WebView 的 evaluateJavascript 回调可能在 destroy 之后才到，
        // 那些回调一律走 submit()，必须让它们看到 closed 直接返回。
        closed = true
        handler.removeCallbacksAndMessages(null)
        webView?.destroy()
        webView = null
        commitGate?.cancel()
        commitGate = null
        importFuture?.cancel(true)
        importFuture = null
        // shutdownNow 之后线程池是 Terminated 状态，再 submit 会抛
        // RejectedExecutionException；submit() 里的 closed 检查负责挡住那条路径。
        executor.shutdownNow()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(web: WebView, progress: ProgressBar) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            // 桌面 UA：这些站点对手机 UA 只给下载引导页
            userAgentString = DESKTOP_UA
            allowFileAccess = false
            allowContentAccess = false
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) ProgressBar.GONE else ProgressBar.VISIBLE
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                ready = true
                capture(auto = true)
            }
        }
    }

    /** 抓凭证并导入。 */
    private fun capture(auto: Boolean) {
        val web = webView ?: return
        val target = profile ?: return

        if (target.captureCookies) {
            val url = target.cookieUrl.ifEmpty { web.url.orEmpty() }
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull().orEmpty()
            if (cookie.isEmpty()) {
                if (!auto) setStatus("还没有 cookie：请先在页面里登录")
                return
            }
            if (!target.isRealLogin(cookie)) {
                // 页面刚打开时就有游客 cookie，那不是登录态
                if (!auto) setStatus("还没登录：请在页面里完成登录后点「立即读取」")
                return
            }
            CookieManager.getInstance().flush()
            val payload = if (target.providerId == PROVIDER_MUSE) {
                val p = museCookiePayload(cookie)
                if (p == null) {
                    setStatus("请先粘贴 muse2api 服务地址与 API Key 并点「导入」")
                    return
                }
                p
            } else {
                target.buildPayload(cookie) ?: cookie
            }
            submit(payload, auto, cookie)
            return
        }

        saving = true
        web.evaluateJavascript(target.extractJs) { value ->
            val raw = unquote(value)
            if (raw.isEmpty() || raw == "null") {
                saving = false
                if (!auto) setStatus("还没读到登录信息：请先在页面里完成登录")
                return@evaluateJavascript
            }
            if (!target.isRealLogin(raw)) {
                saving = false
                if (!auto) setStatus("还没登录：请在页面里完成登录后点「立即读取」")
                return@evaluateJavascript
            }
            val payload = target.buildPayload(raw)
            if (payload == null) {
                saving = false
                if (!auto) setStatus("页面里找到了字段但解析失败，可返回手动粘贴")
                return@evaluateJavascript
            }
            submit(payload, auto, raw)
        }
    }

    /** 交给引擎导入，并反馈结果。 */
    private fun submit(payload: String, auto: Boolean, rawLabel: String) {
        val target = profile ?: return
        // Activity 已销毁或线程池已关：直接放弃，不能再往池里提交
        if (closed || executor.isShutdown) return
        saving = true
        // 每次提交独立的 gate：AccountImportGate 是一次性的（commit 后自我关闭），
        // 复用同一个会让「自动轮询成功过一次」之后的手动读取全部报「登录已取消」。
        val gate = AccountImportGate()
        commitGate = gate
        importFuture = runCatching {
            executor.submit {
                val app = application as? AiGatewayApp
                val result = runCatching {
                    app?.engine?.importAccountJson(target.providerId, payload, gate)
                }.getOrNull()
                handler.post {
                    saving = false
                    if (closed) return@post
                    when {
                        result == null -> {
                            setStatus("网关尚未初始化")
                            if (!auto) toast("网关未就绪")
                        }
                        result.ok -> {
                            toast("已添加：${result.nickname.ifEmpty { result.uid }}")
                            setResult(RESULT_OK)
                            // 成功即停止轮询：抓到的 cookie 已入库，再轮询会重复提交／重复建号
                            ready = false
                            setStatus("已保存账号「${result.nickname.ifEmpty { result.uid }}」，可返回")
                        }
                        else -> {
                            val hint = if (rawLabel.length in 1..40) "（$rawLabel）" else ""
                            setStatus("导入失败$hint：${result.error.ifEmpty { "未知原因" }}")
                            if (!auto) toast("导入失败")
                        }
                    }
                }
            }
        }.getOrNull()
    }

    private fun resetSession() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        val web = webView ?: return
        web.clearCache(true)
        web.clearHistory()
        web.clearFormData()
        ready = false
        saving = false
        startedAt = SystemClock.elapsedRealtime()
        web.loadUrl(profile?.loginUrl.orEmpty())
        setStatus("已清除登录状态，请重新登录")
    }

    private fun unquote(value: String?): String {
        if (value == null) return ""
        var v = value.trim()
        if (v == "null" || v == "undefined") return ""
        if (v.startsWith("\"") && v.endsWith("\"") && v.length >= 2) {
            v = v.substring(1, v.length - 1)
            v = v.replace("\\\"", "\"").replace("\\\\", "\\")
                .replace("\\n", "\n").replace("\\/", "/").replace("\\u003d", "=")
        }
        return v.trim()
    }

    private fun setStatus(text: String) {
        handler.post { status?.text = text }
    }

    /**
     * Muse 的登录产物不是本地账号，而是 muse2api 账号池里的一条 muse.ai 账号。
     *
     * 本地的 Muse 账号（服务地址 + API Key）要先存在：从它取 baseUrl/apiKey，
     * 把抓到的 cookie（含 HttpOnly）摆在 museCookies 里交给 MuseProvider.importCredentials 推过去。
     */
    private fun museCookiePayload(cookie: String): String? {
        val engine = (application as? AiGatewayApp)?.engine ?: return null
        val status = engine.accounts(PROVIDER_MUSE).firstOrNull() ?: return null
        val account = engine.account(PROVIDER_MUSE, status.uid) ?: return null
        val obj = runCatching { JsonParser.parseString(account.secret).asJsonObject }.getOrNull() ?: return null
        val baseUrl = obj.get("baseUrl")?.asString.orEmpty()
        val apiKey = obj.get("apiKey")?.asString.orEmpty()
        if (baseUrl.isEmpty() || apiKey.isEmpty()) return null
        return JsonObject().apply {
            addProperty("baseUrl", baseUrl)
            addProperty("apiKey", apiKey)
            addProperty("museCookies", cookie)
        }.toString()
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun weight(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        }

    /** 一个供应商的抓取配置。 */
    private class Profile(
        val providerId: String,
        val title: String,
        val tip: String,
        val loginUrl: String,
        val extractJs: String = "(function(){return ''})()",
        val buildPayload: (String) -> String? = { it },
        val captureCookies: Boolean = false,
        val cookieUrl: String = "",
        /**
         * 判断抓到的东西是不是「真正的登录态」。
         *
         * 页面一打开就会有游客 cookie / 临时 token，直接拿非空值去导入
         * 会得到一个建得出来但用不了的账号。这里按供应商自己的登录标志位判断。
         */
        val isRealLogin: (String) -> Boolean = { it.isNotEmpty() },
    )

    companion object {
        private const val POLL_MS = 1500L
        private const val LOGIN_TIMEOUT_MS = 300_000L
        private const val EXTRA_PROVIDER_ID = "provider_id"
        private const val PROVIDER_MUSE = "muse"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        fun intent(context: Context, providerId: String): Intent =
            Intent(context, TokenLoginActivity::class.java).putExtra(EXTRA_PROVIDER_ID, providerId)

        /** 各家登录页与抓取方式。 */
        private val PROFILES = listOf(
            Profile(
                providerId = "kimi",
                title = "Kimi",
                tip = "用 Kimi 账号登录后会自动抓取 access_token",
                loginUrl = "https://kimi.moonshot.cn/",
                // Kimi 网页版把凭证放在 localStorage 的 `refresh_token`（传统 API），
                // 新版只给 `kimi-auth` cookie（Connect RPC）。
                // 两种都抓，前者优先——它支持多轮对话与文件上传。
                extractJs = """
                    (function(){
                      try {
                        // 1. refresh_token（传统 API，功能最全）
                        var rt = localStorage.getItem('refresh_token');
                        if (rt) {
                          try { var p = JSON.parse(rt); if (Array.isArray(p)) rt = p.join('.'); } catch(e) {}
                          if (rt && rt.length > 20) return rt;
                        }
                        // 2. 其它可能的键名
                        var keys = ['access_token','kimi_auth_token','Authorization','authorization','token'];
                        for (var i = 0; i < keys.length; i++) {
                          var v = localStorage.getItem(keys[i]);
                          if (v && v.length > 20) return v.replace(/^Bearer\s+/i, '').replace(/^"|"$/g, '');
                        }
                        // 3. kimi-auth cookie（Connect RPC）
                        var m = document.cookie.match(/(?:^|;\s*)kimi-auth=([^;]+)/);
                        if (m && m[1].length > 20) return m[1];
                        // 4. 兜底：扫一遍但排除明显的非 token 键
                        for (var j = 0; j < localStorage.length; j++) {
                          var k = localStorage.key(j);
                          if (/(expire|refresh_ts|timestamp|_at$|_ts$|count|flag|version)/i.test(k)) continue;
                          if (!/(token|auth)/i.test(k)) continue;
                          var val = localStorage.getItem(k) || '';
                          if (val.length > 40 && !/^\d+$/.test(val)) {
                            return val.replace(/^Bearer\s+/i, '').replace(/^"|"$/g, '');
                          }
                        }
                      } catch (e) {}
                      return '';
                    })()
                """.trimIndent(),
            ),
            Profile(
                providerId = "ima",
                title = "ima",
                tip = "用腾讯账号登录后会自动抓取 cookie",
                loginUrl = "https://ima.qq.com/",
                captureCookies = true,
                cookieUrl = "https://ima.qq.com/",
                // 页面一打开就有一堆游客 cookie；只有登录后才出现会话标识
                isRealLogin = { cookie ->
                    listOf("web_session=", "sessionid=", "uin=", "skey=")
                        .any { cookie.contains(it) }
                },
            ),
            Profile(
                providerId = "capy",
                title = "Capy",
                tip = "登录后自动抓取 cookie",
                loginUrl = "https://capy.ai/",
                captureCookies = true,
                cookieUrl = "https://capy.ai/",
                // 会话类 cookie 才代表登录成功
                isRealLogin = { cookie ->
                    listOf("session=", "__session=", "auth=", "token=")
                        .any { cookie.contains(it) }
                },
            ),
            Profile(
                providerId = "duckai",
                title = "Duck.ai",
                tip = "用 DuckDuckGo 账号登录后会自动抓 cookie；没账号也可直接用",
                loginUrl = "https://duck.ai/",
                captureCookies = true,
                cookieUrl = "https://duck.ai/",
                // Duck.ai 匿名也能用，这里只要不是空串就放行
                isRealLogin = { it.isNotEmpty() },
            ),
            Profile(
                providerId = "zhipu",
                title = "智谱清言",
                tip = "用智谱账号登录后会自动抓 cookie（含 access_token）",
                loginUrl = "https://chatglm.cn/",
                captureCookies = true,
                cookieUrl = "https://chatglm.cn/",
                // 未登录时页面也有 cookie，但没有 access_token
                isRealLogin = { cookie ->
                    Regex("(?:^|;\\s*)access_token=[^;]{10,}").containsMatchIn(cookie)
                },
            ),
            Profile(
                providerId = "marvis",
                title = "腾讯 Marvis",
                tip = "用 QQ / 微信登录后抓 cookie",
                loginUrl = "https://yybadaccess.3g.qq.com/",
                captureCookies = true,
                cookieUrl = "https://yybadaccess.3g.qq.com/",
                isRealLogin = { cookie ->
                    listOf("uin=", "skey=", "p_uin=", "pt4_token=")
                        .any { cookie.contains(it) }
                },
            ),
            Profile(
                providerId = "muse",
                title = "Muse",
                tip = "登录 muse.ai 后自动抓取 cookie 并上传到自建 muse2api 的账号池",
                loginUrl = "https://muse.ai/",
                captureCookies = true,
                cookieUrl = "https://muse.ai/",
                // muse.ai 的主登录态在 HttpOnly 的 hatch_sess：document.cookie 看不到，CookieManager 能读
                isRealLogin = { cookie -> cookie.contains("hatch_sess=") },
            ),
        )
    }
}
