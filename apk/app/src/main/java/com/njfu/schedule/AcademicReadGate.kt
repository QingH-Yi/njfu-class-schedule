package com.njfu.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import java.time.LocalDate

internal const val SCHOOL_READ_PROGRESS = "正在查询教务，同一教务系统的请求至少间隔 10 秒。批次较多时可能需要几分钟，可以离开本页。"

internal data class SchoolReadKey(val owner: String, val date: LocalDate, val term: String, val operation: String,
    val params: String = "", val session: Long = 0)
internal data class SchoolRead(val raw: String, val complete: Boolean = false)
internal data class SchoolDelivery(val value: SchoolRead?, val notice: String = "", val reused: Boolean = false)

/** Process-local only. The worker lives across tab changes, but a new login cancels the old session.
 * Content is retained for 60 seconds only when the caller validated a complete structured result. */
internal class AcademicReadGate(private val scope: CoroutineScope, private val nowMs: () -> Long) {
    private data class Entry(val at: Long, val good: SchoolRead?, val reauth: Boolean, val ttlMs: Long)
    private val backoff = Regex("^教务(?:查询过于频繁|暂不可用)[，,]请在\\s*(\\d{1,13})\\s*秒后重试")
    private val lock = Any()
    private var serverBlockedUntil = 0L
    private val recent = LinkedHashMap<SchoolReadKey,Entry>()
    private var running: Pair<SchoolReadKey,Deferred<SchoolRead>>? = null
    private var generation = 0L

    fun reset() {
        val old = synchronized(lock) { generation++; recent.clear(); running?.second.also { running = null } }
        old?.cancel()
    }

    suspend fun read(key: SchoolReadKey, fetch: suspend () -> SchoolRead): SchoolDelivery {
        var joined = false
        val work = synchronized(lock) {
            val now = nowMs()
            recent.entries.removeAll { (_,e) -> now - e.at !in 0L until e.ttlMs }
            recent[key]?.let { e ->
                val age = (now-e.at)/1000
                if (e.good != null) return SchoolDelivery(e.good, "沿用 ${age} 秒前的完整结果，未再次访问教务。${60-age} 秒后可刷新。", true)
                return SchoolDelivery(if(e.reauth) SchoolRead("REAUTH:请验证校园账号后再试。") else null,
                    "刚刚已尝试同一查询，本次未访问教务。${e.ttlMs/1000-age} 秒后可重试。",true)
            }
            if (now < serverBlockedUntil) {
                val wait = (serverBlockedUntil-now+999)/1000
                return SchoolDelivery(null,"学校要求暂缓教务查询，本次未发送。请在 ${wait} 秒后重试。",true)
            }
            running?.let { (other, flight) ->
                if (other != key) return SchoolDelivery(null, "另一项教务查询正在进行。请待它完成后再点刷新，本次未发送或排队。")
                joined = true
                flight
            } ?: run {
                val revision = generation
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        val response = try { fetch() } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { SchoolRead("本次教务查询未完成，请稍后重试。") }
                        synchronized(lock) {
                            if (revision != generation) throw CancellationException("school session changed")
                            if (recent.size >= 24) recent.remove(recent.keys.first())
                            val completed = nowMs()
                            val requested = backoff.find(response.raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                            // Python caps an extreme Retry-After at 10^12 seconds. This host cooldown contains no account data.
                            if (requested>0) serverBlockedUntil = maxOf(serverBlockedUntil,completed + requested.coerceAtMost(1_000_000_000_000L)*1000L)
                            val seconds = if(response.complete) 60L else maxOf(30L,requested.coerceAtMost(1_000_000_000_000L))
                            recent[key] = Entry(completed, response.takeIf { it.complete }, response.raw.startsWith("REAUTH:"),seconds*1000L)
                        }
                        response
                    } finally { synchronized(lock) { if (generation == revision) running = null } }
                }.also { running = key to it }
            }
        }
        work.start()
        return SchoolDelivery(work.await(), if (joined) "已合并同一教务查询，没有额外请求。" else "")
    }
}

/** Give explicit login/SMS/logout precedence without allowing concurrent writers to a school account.
 * A read queued before auth cannot start even if it only acquires the interpreter lock afterwards. */
internal class AcademicAuthPriority {
    private var epoch = 0L
    private var authenticating = 0
    @Synchronized fun ticket(): Long? = epoch.takeIf { authenticating == 0 }
    @Synchronized fun accepts(ticket: Long?): Boolean = ticket != null && authenticating == 0 && ticket == epoch

    fun <T> withAuth(pause: () -> Boolean, resume: () -> Unit, action: () -> T): T {
        synchronized(this) { authenticating++; epoch++ }
        var paused = false
        try {
            paused = pause()
            return action()
        } finally {
            try { if (paused) resume() }
            finally { synchronized(this) { authenticating-- } }
        }
    }
}
