package com.surfwhack.tv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebView
import android.webkit.WebViewClient
import com.surfwhack.tv.data.ApiException
import com.surfwhack.tv.data.PageRenderer
import com.surfwhack.tv.data.RenderSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Renders pages for extensions with "render": an off-screen browser view loads the page (its
 * JavaScript runs), waits for an element, optionally clicks something, and hands back the HTML.
 * One page at a time.
 */
class WebViewRenderer(private val context: Context) : PageRenderer {
    private val lock = Mutex()

    override suspend fun render(url: String, headers: Map<String, String>, cookies: String?, spec: RenderSpec): Pair<String, String> =
        lock.withLock {
            withContext(Dispatchers.Main) {
                val web = create()
                try {
                    withTimeout(spec.timeoutMs) { run(web, url, headers, cookies, spec) }
                } catch (e: TimeoutCancellationException) {
                    throw ApiException("The page took too long to load (${spec.timeoutMs / 1000}s)")
                } finally {
                    web.stopLoading()
                    web.destroy()
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create() = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = true
        settings.loadsImagesAutomatically = false
        webViewClient = WebViewClient()
        // Off screen but laid out, so pages that measure themselves behave.
        layout(0, 0, 1280, 720)
    }

    private suspend fun run(web: WebView, url: String, headers: Map<String, String>, cookies: String?, spec: RenderSpec): Pair<String, String> {
        if (cookies != null) {
            val cm = CookieManager.getInstance()
            cookies.split(';').map { it.trim() }.filter { '=' in it }.forEach { cm.setCookie(url, it) }
        }
        web.loadUrl(url, headers)
        // Loaded, then (optionally) the element we're waiting for.
        while (web.progress < 100) delay(200)
        waitFor(web, spec.waitFor)
        if (spec.click != null) {
            repeat(spec.clicks) {
                val clicked = js(web, "(function(){var e=document.querySelector(${JSONObject.quote(spec.click)});if(!e)return false;e.click();return true})()")
                if (clicked != "true") return@repeat
                delay(800)
                while (web.progress < 100) delay(200)
            }
            waitFor(web, spec.then)
        }
        val html = js(web, "document.documentElement.outerHTML")
        val text = runCatching { JSONArray("[$html]").getString(0) }.getOrDefault("")
        return (web.url ?: url) to text
    }

    private suspend fun waitFor(web: WebView, selector: String?) {
        if (selector == null) { delay(1_000); return }
        while (js(web, "!!document.querySelector(${JSONObject.quote(selector)})") != "true") delay(300)
    }

    private suspend fun js(web: WebView, script: String): String = suspendCancellableCoroutine { c ->
        web.evaluateJavascript(script, ValueCallback { v -> if (c.isActive) c.resume(v ?: "null") })
    }
}
