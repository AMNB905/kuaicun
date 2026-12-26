package com.am.kuaicun.web

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.am.kuaicun.core.Ua
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * 应用内 WebView 渲染兜底：当抖音分享页 HTTP 直连被风控时，
 * 用不可见的 WebView 打开 www.douyin.com/note|video/ID，等页面渲染完取 outerHTML。
 */
class WebRenderer {
    private var activityRef: Activity? = null

    fun attach(activity: Activity?) {
        activityRef = activity
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun dumpDom(url: String, timeoutMs: Long = 30_000, settleMs: Long = 4_000): String? =
        withContext(Dispatchers.Main) {
            val act = activityRef ?: return@withContext null
            suspendCancellableCoroutine { cont ->
                val handler = Handler(Looper.getMainLooper())
                val content = act.findViewById<ViewGroup>(android.R.id.content)
                val wv = WebView(act)
                try {
                    wv.layoutParams = FrameLayout.LayoutParams(1, 1).apply {
                        gravity = Gravity.TOP or Gravity.START
                    }
                    wv.alpha = 0f
                    content?.addView(wv)
                } catch (_: Exception) {
                }
                var finished = false
                fun finish(result: String?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    try {
                        content?.removeView(wv)
                    } catch (_: Exception) {
                    }
                    try {
                        wv.stopLoading()
                        wv.destroy()
                    } catch (_: Exception) {
                    }
                    if (cont.isActive) cont.resume(result)
                }
                cont.invokeOnCancellation { handler.post { finish(null) } }
                handler.postDelayed({ finish(null) }, timeoutMs)
                with(wv.settings) {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    userAgentString = Ua.DESKTOP
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, u: String) {
                        if (finished) return
                        handler.postDelayed({
                            if (finished) return@postDelayed
                            try {
                                view.evaluateJavascript(
                                    "(function(){return document.documentElement.outerHTML})()"
                                ) { raw ->
                                    val html = if (raw.isNullOrEmpty() || raw == "null") null else try {
                                        JSONTokener(raw).nextValue() as? String ?: raw
                                    } catch (e: Exception) {
                                        raw
                                    }
                                    finish(html)
                                }
                            } catch (e: Exception) {
                                finish(null)
                            }
                        }, settleMs)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        if (request.isForMainFrame) finish(null)
                    }
                }
                try {
                    wv.loadUrl(url)
                } catch (e: Exception) {
                    finish(null)
                }
            }
        }
}