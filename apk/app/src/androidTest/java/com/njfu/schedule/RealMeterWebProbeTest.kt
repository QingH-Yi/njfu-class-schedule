package com.njfu.schedule

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real-network WebView redirect probe. Logs only domains, path categories and fixed page markers. */
@RunWith(AndroidJUnit4::class)
class RealMeterWebProbeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun hostKind(host: String) = when (host.lowercase()) {
        "icard.njfu.edu.cn" -> "icard"
        "uia.njfu.edu.cn" -> "uia"
        "jwxt.njfu.edu.cn" -> "jwxt"
        else -> if (host.lowercase().endsWith(".njfu.edu.cn")) "njfu-other" else "external"
    }

    private fun pathKind(url: String): String {
        val path = Uri.parse(url).path.orEmpty()
        return when {
            path.startsWith("/authserver/login") -> "cas-login"
            path.startsWith("/berserker-auth/cas") -> "card-cas"
            path.startsWith("/berserker-base/redirect") -> "card-redirect"
            path.startsWith("/plat/shouyeUser") -> "card-home"
            path.contains("login", true) -> "login-other"
            else -> "other"
        }
    }

    @Test
    fun probeRealCardSsoRedirectsWithoutPageContent() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realMeterWeb") == "true")
        Repository.init(ctx)
        val login = CampusSession.current(ctx)
        assertTrue("A real interactive login is required", login != null)
        val events = CopyOnWriteArrayList<String>()
        val finished = CountDownLatch(1)
        var web: WebView? = null
        inst.runOnMainSync {
            val view = WebView(ctx)
            web = view
            SchoolSession.attach(view, login!!.user)
            configureCardViewport(view.settings)
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            val handler = Handler(Looper.getMainLooper())
            fun snapshot(tag: String) {
                val markerScript = """
                    (() => {
                      const body = String((document.body && document.body.innerText) || '');
                      const title = String(document.title || '');
                      const p = location.pathname || '';
                      const pathKind = p.startsWith('/authserver/login') ? 'cas-login'
                        : p.startsWith('/berserker-auth/cas') ? 'card-cas'
                        : p.startsWith('/berserker-base/redirect') ? 'card-redirect'
                        : p.startsWith('/plat/shouyeUser') ? 'card-home'
                        : /login/i.test(p) ? 'login-other' : 'other';
                      const h = location.hostname || '';
                      const hostKind = h === 'icard.njfu.edu.cn' ? 'icard'
                        : h === 'uia.njfu.edu.cn' ? 'uia'
                        : /\.njfu\.edu\.cn$/.test(h) ? 'njfu-other' : 'external';
                      return [
                        'host=' + hostKind,
                        'path=' + pathKind,
                        'ready=' + (document.readyState || ''),
                        'bodyLen=' + body.length,
                        'titleLogin=' + /登录/.test(title),
                        'passwordInputs=' + document.querySelectorAll('input[type=password]').length,
                        'inputs=' + document.querySelectorAll('input').length,
                        'welcomePlatform=' + body.includes('欢迎登录移动服务平台'),
                        'expiredText=' + /登录已失效|登录已过期|登录状态失效|会话已过期/.test(body),
                        'verifyText=' + /请输入短信验证码|请完成身份验证|请使用微信扫码登录/.test(body),
                        'electricText=' + /缴电费|宿舍电费|电费查询/.test(body),
                        'roomText=' + /选择楼栋|房间号|寝室号/.test(body)
                      ].join('|');
                    })()
                """.trimIndent()
                view.evaluateJavascript(markerScript) { raw ->
                    val text = runCatching { JsonParser.parseString(raw).asString }.getOrDefault("unparsed")
                    events += "$tag:$text"
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                    val u = Uri.parse(url.orEmpty())
                    events += "start:${hostKind(u.host.orEmpty())}/${pathKind(url.orEmpty())}"
                }

                override fun onPageFinished(v: WebView, url: String?) {
                    val u = Uri.parse(url.orEmpty())
                    events += "finish:${hostKind(u.host.orEmpty())}/${pathKind(url.orEmpty())}"
                    handler.postDelayed({ snapshot("at0") }, 250)
                    handler.postDelayed({ snapshot("at5") }, 5_000)
                }

                override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        events += "error:${hostKind(request.url.host.orEmpty())}/${pathKind(request.url.toString())}:${error.errorCode}"
                    }
                }

                override fun onReceivedHttpError(
                    v: WebView, request: WebResourceRequest, response: WebResourceResponse
                ) {
                    if (request.isForMainFrame) {
                        events += "http:${request.url.host.orEmpty()}/${pathKind(request.url.toString())}:${response.statusCode}"
                    }
                }
            }
            val target = "https://icard.njfu.edu.cn/berserker-base/redirect?url=" +
                Uri.encode(ICARD_HOME) + "&type=url"
            val sso = "https://icard.njfu.edu.cn/berserker-auth/cas/login/wisedu?targetUrl=" + Uri.encode(target)
            view.loadUrl(sso)
            handler.postDelayed({ finished.countDown() }, 20_000)
        }
        finished.await(22, TimeUnit.SECONDS)
        inst.runOnMainSync {
            web?.stopLoading()
            web?.destroy()
        }
        events.forEach { Log.i("RealMeterWeb", it) }
        assertTrue(events.any { it.startsWith("finish:") })
    }
}
