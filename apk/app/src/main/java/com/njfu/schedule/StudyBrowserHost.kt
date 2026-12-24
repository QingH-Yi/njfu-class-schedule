package com.njfu.schedule

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat

/** A user-opened target=_blank remains a real child window: no URL guessing, no replay of
 * POSTs, and normal window.opener/history. Neither credentials nor page contents leave the profile. */
@SuppressLint("SetJavaScriptEnabled")
internal class StudyBrowserHost(context: Context, private val portal: StudyPortal, private val profile: String,
    private var desktop: Boolean, private val changed: (WebView, Boolean, Boolean) -> Unit,
    private val finished: (WebView, String) -> Unit, private val warning: (String) -> Unit) : FrameLayout(context) {
    private val pages = mutableListOf<WebView>()
    val active: WebView get() = pages.last()
    private val canGoBack: Boolean get() = pages.size > 1 || active.canGoBack()

    init { createPage().loadUrl(portal.address) }

    private fun createPage(): WebView {
        val page = WebView(context)
        WebViewCompat.setProfile(page,profile)
        val jar = WebViewCompat.getProfile(page).cookieManager
        jar.setAcceptCookie(true)
        page.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            if (desktop) userAgentString = MainActivity.DESKTOP_UA
        }
        page.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val target=request.url
                if (request.isForMainFrame && !portal.assignments && request.method=="GET" &&
                    target.scheme=="http" && target.host.equals("jwxt.njfu.edu.cn",true) &&
                    target.userInfo==null && target.port in listOf(-1,80) &&
                    (target.path=="/" || target.path?.startsWith("/jsxsd/")==true)) {
                    // CAS registers the JWXT service with an http identifier. Do not transmit its
                    // callback over HTTP, forward a POST, or hand the callback to another host.
                    view.loadUrl(target.buildUpon().scheme("https").encodedAuthority("jwxt.njfu.edu.cn").build().toString())
                    return true
                }
                if (!request.isForMainFrame || portal.allows(request.url) || request.url.toString()=="about:blank") return false
                if (pages.lastOrNull() === view) warning("该链接不在平台范围内，已停止打开。可从学校融合门户核对。")
                return true
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (pages.lastOrNull() === view) changed(view,true,canGoBack)
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (pages.lastOrNull() !== view) return
                changed(view,false,canGoBack)
                finished(view,url)
            }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame && pages.lastOrNull() === v) {
                    changed(v,false,canGoBack)
                    warning("未能加载学校页面，请检查校园网或学校 VPN，或改从官方入口打开。")
                }
            }
            override fun onReceivedHttpError(v: WebView, r: WebResourceRequest, e: WebResourceResponse) {
                if (r.isForMainFrame && pages.lastOrNull() === v)
                    warning("网站返回 HTTP " + e.statusCode + "，可从平台首页或官方入口重试。")
            }
        }
        page.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (pages.lastOrNull() !== view || !isUserGesture || pages.size >= 3 ||
                    !portal.allows(Uri.parse(view.url.orEmpty()))) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = createPage()
                resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) {
                if (pages.size > 1 && pages.last() === window) pop()
            }
        }
        pages.lastOrNull()?.visibility = View.GONE
        pages.add(page)
        addView(page, LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT))
        changed(page,true,canGoBack)
        return page
    }

    private fun dispose(page: WebView) {
        removeView(page)
        page.stopLoading()
        page.webViewClient = WebViewClient()
        page.webChromeClient = null
        page.destroy()
    }
    private fun pop() {
        dispose(pages.removeAt(pages.lastIndex))
        active.visibility = View.VISIBLE
        changed(active,false,canGoBack)
    }
    fun back() { if(active.canGoBack()) active.goBack() else if(pages.size > 1) pop() }
    fun home(address: String = portal.address) {
        while(pages.size > 1) pop()
        active.loadUrl(address)
    }
    fun displayMode(toDesktop: Boolean) {
        desktop=toDesktop
        // Return to an explicit GET entry rather than re-submitting a selection/evaluation form.
        while(pages.size > 1) pop()
        active.settings.userAgentString = if(desktop) MainActivity.DESKTOP_UA else WebSettings.getDefaultUserAgent(context)
        home()
    }
    fun release() { while(pages.isNotEmpty()) dispose(pages.removeAt(pages.lastIndex)) }
}
