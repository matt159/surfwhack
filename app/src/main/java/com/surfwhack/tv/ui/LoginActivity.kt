package com.surfwhack.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.surfwhack.tv.data.ExtensionSpec
import com.surfwhack.tv.data.LoginSpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * An extension's "web" login: the site's own login page, full screen, for sites whose login
 * needs more than a username and password (captchas, two-step codes, single sign-on).
 * Once the page reaches login.doneUrl, or has the login.cookie, the site's cookies are
 * handed back to the app and this closes.
 */
class LoginActivity : ComponentActivity() {
    private lateinit var web: WebView
    private var done: Regex? = null
    private var cookieName: String? = null
    private val urls = LinkedHashSet<String>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = intent.getStringExtra(EXTRA_START) ?: return finish()
        done = intent.getStringExtra(EXTRA_DONE)?.let { runCatching { Regex(it) }.getOrNull() }
        cookieName = intent.getStringExtra(EXTRA_COOKIE)
        intent.getStringExtra(EXTRA_BASE)?.let(urls::add)
        urls += start

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            isFocusable = true
            isFocusableInTouchMode = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) = check(url)
                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) = check(url)
            }
        }
        cookies.setAcceptThirdPartyCookies(web, true)
        setContentView(web)
        web.loadUrl(start)
        web.requestFocus()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else { setResult(RESULT_CANCELED); finish() }
            }
        })
    }

    private fun check(url: String) {
        if (isFinishing || url.toHttpUrlOrNull() == null) return
        urls += url
        val cm = CookieManager.getInstance()
        val hasCookie = cookieName?.let { name -> urls.any { u -> cm.getCookie(u)?.split(';')?.any { it.trim().startsWith("$name=") } == true } }
        val atDone = done?.containsMatchIn(url)
        val ok = when {
            atDone != null && hasCookie != null -> atDone && hasCookie
            atDone != null -> atDone
            else -> hasCookie == true
        }
        if (!ok) return
        cm.flush()
        val list = urls.toList()
        setResult(RESULT_OK, Intent()
            .putExtra(EXTRA_URLS, list.toTypedArray())
            .putExtra(EXTRA_COOKIES, list.map { cm.getCookie(it).orEmpty() }.toTypedArray()))
        finish()
    }

    override fun onDestroy() {
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URLS = "urls"
        const val EXTRA_COOKIES = "cookies"
        private const val EXTRA_START = "start"
        private const val EXTRA_BASE = "base"
        private const val EXTRA_DONE = "done"
        private const val EXTRA_COOKIE = "cookie"

        fun intent(context: Context, spec: ExtensionSpec, login: LoginSpec): Intent {
            val base = spec.baseUrl.toHttpUrlOrNull()
            return Intent(context, LoginActivity::class.java)
                .putExtra(EXTRA_START, base?.resolve(login.url)?.toString() ?: login.url)
                .putExtra(EXTRA_BASE, spec.baseUrl)
                .putExtra(EXTRA_DONE, login.doneUrl?.pattern)
                .putExtra(EXTRA_COOKIE, login.cookie)
        }
    }
}
