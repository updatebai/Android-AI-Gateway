package dev.aigw.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 豆包应用内网页登录。
 *
 * 打开官方登录页（手机号验证码 / 扫码），轮询 CookieManager 直到 `sessionid` 出现，
 * 把整段 Cookie 作为结果回传给 ProviderUi（随后走 `importCredentials` 入池）。
 */
class DoubaoLoginActivity : ComponentActivity() {
    private var webView: WebView? = null
    private var done = false
    private var startedAt = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val poll = object : Runnable {
        override fun run() {
            if (done) return
            if (SystemClock.elapsedRealtime() - startedAt >= LOGIN_TIMEOUT_MS) {
                toast("登录等待超时，请重试")
                finish()
                return
            }
            val cookies = runCatching { CookieManager.getInstance().getCookie(LOGIN_COOKIE_URL) }.getOrNull().orEmpty()
            if (hasSessionCookie(cookies)) {
                finishWithCookies(cookies)
                return
            }
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startedAt = SystemClock.elapsedRealtime()

        val frame = FrameLayout(this)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (3 * resources.displayMetrics.density).toInt(),
            )
        }
        val web = WebView(this)
        webView = web
        frame.addView(
            web,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        frame.addView(progress)
        setContentView(frame)
        // edge-to-edge 下给状态栏/导航栏让位，避免登录页顶到状态栏后面
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
            }
        })

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        // 从干净会话开始：避免旧 Cookie 让轮询立刻命中而导入过期账号
        runCatching { cookies.removeAllCookies(null) }
        runCatching { cookies.flush() }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) android.view.View.GONE else android.view.View.VISIBLE
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 登录页里常见验证码 / 滑块，等待用户操作即可；这里不禁用任何交互
            }
        }
        runCatching { web.loadUrl(LOGIN_START_URL) }

        handler.postDelayed(poll, 1500)
        handler.postDelayed({
            if (!done) {
                toast("登录等待超时，请重试")
                finish()
            }
        }, LOGIN_TIMEOUT_MS)
    }

    override fun onDestroy() {
        done = true
        handler.removeCallbacksAndMessages(null)
        runCatching { webView?.stopLoading() }
        runCatching { webView?.destroy() }
        webView = null
        super.onDestroy()
    }

    private fun finishWithCookies(cookies: String) {
        if (done) return
        done = true
        handler.removeCallbacksAndMessages(null)
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_COOKIES, cookies))
        finish()
    }

    private fun hasSessionCookie(cookies: String): Boolean {
        if (cookies.isBlank()) return false
        for (part in cookies.split(';')) {
            val kv = part.trim()
            val idx = kv.indexOf('=')
            if (idx <= 0) continue
            val name = kv.substring(0, idx).trim()
            val value = kv.substring(idx + 1).trim()
            if ((name.equals("sessionid", ignoreCase = true) || name.equals("sessionid_ss", ignoreCase = true)) &&
                value.isNotEmpty() && !value.equals("null", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_COOKIES = "cookies"
        private const val LOGIN_START_URL = "https://www.doubao.com/chat/"
        private const val LOGIN_COOKIE_URL = "https://www.doubao.com"
        private const val POLL_INTERVAL_MS = 1000L
        private const val LOGIN_TIMEOUT_MS = 5 * 60 * 1000L
    }
}
