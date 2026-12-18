package com.qizhan.gateway.duckai

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.aigw.core.provider.duckai.DuckAiChallengeSolver
import dev.aigw.core.provider.duckai.SolveResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 用隐藏 WebView 解 duck.ai 的反爬挑战。
 *
 * 挑战脚本读 `offsetWidth`、`getBoundingClientRect`、`innerHTML`、`querySelectorAll`
 * 这些只有真实排版引擎才有的值，纯 JVM 模拟永远对不上。所以在真浏览器里跑。
 *
 * 注意 `evaluateJavascript` **不会等 Promise**：挑战脚本是 `async` 的，
 * 直接读它的返回值只会拿到 `{}`。所以结果必须由页面回调 [Bridge] 送回来。
 */
class WebViewChallengeSolver(
    context: Context,
    private val userAgent: String,
) : DuckAiChallengeSolver {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var loaded = false

    private val pageReady = CountDownLatch(1)

    private val pending = AtomicReference<((String?) -> Unit)?>(null)

    @Volatile
    var lastError: String = ""
        private set

    private inner class Bridge {
        @JavascriptInterface
        fun done(value: String?) {
            pending.getAndSet(null)?.invoke(value)
        }

        @JavascriptInterface
        fun fail(message: String?) {
            lastError = message.orEmpty()
            pending.getAndSet(null)?.invoke(null)
        }
    }

    private fun ensure(onReady: (WebView) -> Unit, onFail: () -> Unit) {
        webView?.let { onReady(it); return }
        main.post {
            try {
                val view = WebView(appContext)
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    userAgentString = userAgent
                }
                view.addJavascriptInterface(Bridge(), "AigwDuck")
                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView?, url: String?) {
                        // 挑战脚本会读这两个标记判断「是不是 duck.ai 自己的页面」
                        v?.evaluateJavascript(
                            "window.__DDG_BE_VERSION__=1;window.__DDG_FE_CHAT_HASH__=1;",
                            null,
                        )
                        loaded = true
                        pageReady.countDown()
                    }

                    override fun onReceivedError(
                        v: WebView?,
                        request: android.webkit.WebResourceRequest?,
                        error: android.webkit.WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            lastError = "页面加载失败：${error?.description ?: "网络错误"}"
                        }
                    }
                }
                view.loadUrl("https://duck.ai/")
                webView = view
                onReady(view)
            } catch (e: Exception) {
                lastError = e.message.orEmpty()
                onFail()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun solve(challengeBase64: String): SolveResult {
        val viewRef = AtomicReference<WebView?>(null)
        val acquired = CountDownLatch(1)
        ensure(
            onReady = { viewRef.set(it); acquired.countDown() },
            onFail = { acquired.countDown() },
        )
        if (!acquired.await(20, TimeUnit.SECONDS)) return SolveResult.fail("WebView 初始化超时")
        val view = viewRef.get() ?: return SolveResult.fail(lastError.ifEmpty { "WebView 创建失败" })

        if (!loaded && !pageReady.await(20, TimeUnit.SECONDS)) {
            return SolveResult.fail(lastError.ifEmpty { "duck.ai 页面 20 秒内没有加载完成" })
        }

        lastError = ""
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        pending.set { value ->
            result.set(value)
            latch.countDown()
        }
        main.post {
            try {
                view.evaluateJavascript(buildScript(challengeBase64), null)
            } catch (e: Exception) {
                pending.getAndSet(null)?.invoke(null)
            }
        }
        if (!latch.await(30, TimeUnit.SECONDS)) {
            pending.set(null)
            return SolveResult.fail("页面 30 秒内没有回报结果")
        }
        val value = result.get()
            ?: return SolveResult.fail(lastError.ifEmpty { "页面脚本没有返回结果" })
        if (value.startsWith("ERR:")) return SolveResult.fail(value.removePrefix("ERR:"))
        return SolveResult.ok(value)
    }

    private fun buildScript(challengeBase64: String): String {
        val b64 = quote(challengeBase64)
        return """
            (async () => {
              try {
                if (!(window.crypto && crypto.subtle)) {
                  AigwDuck.fail('不是安全上下文（页面可能没加载成功），crypto.subtle 不可用');
                  return;
                }
                const code = atob($b64);
                const res = await (0, eval)(code);
                res.client_hashes[0] = navigator.userAgent;
                const enc = new TextEncoder();
                const hashed = [];
                for (const t of res.client_hashes) {
                  const buf = await crypto.subtle.digest('SHA-256', enc.encode(t));
                  hashed.push(btoa(String.fromCharCode.apply(null, new Uint8Array(buf))));
                }
                res.client_hashes = hashed;
                if (res.meta) {
                  res.meta.origin = location.origin;
                  const st = (new Error().stack || '').split('\n').slice(1, 6)
                    .map(s => s.trim()).join('\n');
                  res.meta.stack = st;
                  res.meta.duration = String(20 + Math.floor(Math.random() * 30));
                }
                AigwDuck.done(btoa(JSON.stringify(res)));
              } catch (e) {
                AigwDuck.fail(e && e.message ? e.message : String(e));
              }
            })();
        """.trimIndent()
    }

    private fun quote(s: String): String {
        val escaped = s.replace("\\", "\\\\").replace("'", "\\'")
        return "'$escaped'"
    }

    fun release() {
        main.post {
            runCatching { webView?.destroy() }
            webView = null
            loaded = false
        }
    }
}
