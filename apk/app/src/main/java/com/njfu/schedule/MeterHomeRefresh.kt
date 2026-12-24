package com.njfu.schedule

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

internal suspend fun visibleMeterLoop(enter:()->Unit, tick:()->Long, leave:()->Unit,
    sleep:suspend(Long)->Unit = { delay(it) }) {
    enter()
    try { while (currentCoroutineContext().isActive) sleep(tick().coerceAtLeast(1_000L)) }
    finally { leave() }
}

/** Wall-clock deadlines for confirmed readings; no alarm or work runs outside the home lifecycle. */
internal class MeterRetry {
    var failures = 0; private set
    var notBefore = 0L; private set
    fun reset() { failures = 0; notBefore = 0 }
    fun failed(now:Long) {
        failures = (failures + 1).coerceAtMost(5)
        notBefore = now + (60_000L shl (failures-1)).coerceAtMost(900_000L)
    }
    fun waitMs(now:Long, readAt:Long, attempted:Long):Long {
        val reading = if (readAt in 1L..now) readAt + 300_000 else 0
        val rate = if (attempted in 1L..now) attempted + 60_000 else 0
        // If the device clock jumped back, do not wait forever for a stale deadline.
        val retry = if (notBefore-now in 1L..900_000L) notBefore else 0
        return (maxOf(reading,rate,retry)-now).coerceAtLeast(0)
    }
}

internal enum class MeterStep { Continue, ReuseSession, RequireLogin, Reload, Stop }

/** Per read, including all redirects. A challenge belongs to the interactive page. */
internal class MeterProgress(private val home: Boolean, private val capture: Boolean, fromSso: Boolean) {
    private var triedSso = fromSso
    private var loginHits = 0
    private var reloaded = false
    private var previous = ""
    private var since = 0L

    fun observe(stage: String, now: Long, hasCas: () -> Boolean, optedIn: Boolean): MeterStep {
        if (stage != previous) {
            previous = stage
            since = now
            loginHits = 0
        }
        if (stage in listOf("login","verify","unauthorized")) {
            if (++loginHits < 3 && stage != "unauthorized") return MeterStep.Continue
            if (!capture && !triedSso && stage != "verify" && (hasCas() || !home && optedIn)) {
                triedSso = true
                loginHits = 0
                return MeterStep.ReuseSession
            }
            return MeterStep.RequireLogin
        }
        if (!home || stage == "reading") return MeterStep.Continue
        // Only restart the read-only service entry. Leave active login redirects and queries alone.
        if (!reloaded && !triedSso && now - since >= 6_000 &&
            stage in listOf("waiting","outside","blank","choose","opening","unknown","campus","groups")) {
            reloaded = true
            since = now
            return MeterStep.Reload
        }
        return if (now - since >= 10_000) MeterStep.Stop else MeterStep.Continue
    }
}

/** Mount only during foreground reads: a measured but detached WebView can suspend
 * animation frames and visibility-dependent SPA content. Real page never overlays the
 * app, receives taps, accessibility focus, or autofill. A login is never automated here. */
internal class MeterWindowHost {
    private var layer:FrameLayout? = null
    fun mount(root:ViewGroup, page:WebView):Boolean {
        if (!root.isAttachedToWindow || page.parent != null) return false
        val container = FrameLayout(root.context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            isFocusable = false
        }
        val fill = ViewGroup.LayoutParams.MATCH_PARENT
        container.addView(page, FrameLayout.LayoutParams(fill,fill))
        container.addView(View(root.context).apply {
            setBackgroundColor(android.graphics.Color.WHITE); isClickable=true; isFocusable=false
        }, FrameLayout.LayoutParams(fill,fill))
        root.addView(container,0,ViewGroup.LayoutParams(fill,fill))
        layer = container
        return true
    }
    fun detach() {
        val old = layer ?: return
        layer = null
        old.removeAllViews()
        (old.parent as? ViewGroup)?.removeView(old)
    }
}
