package com.njfu.schedule

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.UUID
import java.util.WeakHashMap

/** School WebViews share an account-scoped profile. The assistant never accepts a
 * browser cookie as proof of identity. Third-party learning platforms stay separate. */
internal object SchoolSession {
    const val CAS = "https://uia.njfu.edu.cn/authserver/login"
    private const val JWXT = "jwxt.njfu.edu.cn"
    private val casPair = Regex("""(?:TGC|CASTGC)=[\x21\x23-\x2b\x2d-\x3a\x3c-\x5b\x5d-\x7e]{1,4096}""")
    const val UPDATE_WEBVIEW = "当前系统网页组件不支持账号隔离，请更新 Android System WebView 或 Chrome 后重试。"
    fun isolated() = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)
    fun profileKey(user: String) = "school-v2:$user"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("campus_power", Context.MODE_PRIVATE)
    private val guests = WeakHashMap<Context, String>()

    @Synchronized
    fun profile(ctx: Context, user: String): String {
        // A manual import has no verified identity. Never persist a common "empty user" name.
        if (user.isBlank()) return guests.getOrPut(ctx) { "school-guest-" + UUID.randomUUID() }
        val sp = prefs(ctx)
        return sp.getString(profileKey(user), null) ?: ("dorm-" + UUID.randomUUID()).also {
            sp.edit().putString(profileKey(user), it).apply()
        }
    }

    @Synchronized
    fun clearGuest(ctx: Context) {
        val name = guests.remove(ctx) ?: return
        if (isolated()) runCatching { ProfileStore.getInstance().deleteProfile(name) }
    }

    fun attach(page: WebView, user: String): CookieManager {
        check(isolated()) { UPDATE_WEBVIEW }
        WebViewCompat.setProfile(page, profile(page.context, user))
        return WebViewCompat.getProfile(page).cookieManager
    }

    // No bridge on older WebViews: their one global cookie store has no account boundary.
    fun manager(ctx: Context, user: String): CookieManager? =
        if (user.isNotBlank() && isolated())
            ProfileStore.getInstance().getOrCreateProfile(profile(ctx, user)).cookieManager
        else null

    fun casHeader(header: String?): String = header.orEmpty().split(';').map { it.trim() }
        .filter { casPair.matches(it) }.joinToString("; ")

    // Only the app's successful, explicit CAS login may seed this isolated WebView.
    fun publish(manager: CookieManager, setCookie: String) {
        // Python constructs the attributes from the school's ticket; never accept extra headers.
        if (setCookie.length !in 1..4600 || setCookie.any { it !in ' '..'~' } ||
            !casPair.matches(setCookie.substringBefore(';'))) return
        manager.setCookie(CAS, setCookie)
        manager.flush()
    }

    fun clear(ctx: Context, user: String) {
        if (user.isBlank()) clearGuest(ctx)
        Repository.httpCookies = "" // discard legacy unowned/plaintext snapshots, never migrate them
        CampusVault.save(ctx, "jwxt-session:$user", null)
        val sp = prefs(ctx)
        val old = listOfNotNull(sp.getString(profileKey(user), null), sp.getString("profile:$user", null)).distinct()
        // Detach the name first; even if an open page prevents deletion, it can never be reused.
        sp.edit().remove(profileKey(user)).remove("profile:$user").remove("sso:$user").apply()
        if (isolated()) old.forEach { name -> runCatching { ProfileStore.getInstance().deleteProfile(name) } }
    }

    fun afterImport(ctx: Context, user: String, snapshot: String) {
        if (user.isBlank() || CampusSession.current(ctx)?.user != user) return
        // HTTP import only needs its JWXT service session. Never persist the identity-provider jar.
        val scoped = snapshot.lineSequence().filter { it.substringBefore('\t') == JWXT }.joinToString("\n")
        CampusVault.save(ctx, "jwxt-session:$user", scoped.takeIf { it.isNotBlank() })
        Repository.httpCookies = ""
    }

    fun forImport(ctx: Context, user: String): String {
        if (user.isBlank() || CampusSession.current(ctx)?.user != user) return ""
        if (Repository.httpCookies.isNotBlank()) Repository.httpCookies = ""
        return CampusVault.load(ctx, "jwxt-session:$user").orEmpty()
    }

    fun preferWebImport(ctx: Context, user: String, snapshot: String): Boolean =
        snapshot.isBlank() && runCatching {
            casHeader(manager(ctx, user)?.getCookie(CAS)).isNotEmpty()
        }.getOrDefault(false)
}
