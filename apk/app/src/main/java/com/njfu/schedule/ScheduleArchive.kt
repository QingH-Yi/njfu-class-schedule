package com.njfu.schedule

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.UUID

/** 保存抓取记录原值及校验结果。仅在用户配置归档地址和令牌后上传。 */
internal object ScheduleArchive {
    data class Status(val local: Boolean, val remote: Boolean?)

    fun normalizeServerUrl(value: String): String? {
        val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return null
        if (uri.host == null || uri.scheme != "https" || uri.userInfo != null ||
            uri.query != null || uri.fragment != null || (uri.port != -1 && uri.port !in 1..65535)) return null
        return uri.toASCIIString().trimEnd('/')
    }

    /** 调用方使用 IO dispatcher。数据库内的抓取批次和所有课程明细同事务写入。 */
    fun save(context: Context, capture: ScheduleCapture): Status {
        val id = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()
        val local = runCatching { persist(context.applicationContext, id, createdAt, capture) }.isSuccess
        val address = Repository.captureServerUrl
        val token = Repository.captureServerToken
        if (address.isBlank() || token.isBlank()) return Status(local, null)

        val url = normalizeServerUrl(address) ?: return Status(local, false)
        val sent = runCatching { upload(url, token, id, createdAt, capture) }.getOrDefault(false)
        return Status(local, sent)
    }

    @Synchronized
    private fun persist(context: Context, id: String, createdAt: Long, capture: ScheduleCapture) {
        Database(context).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                db.insertOrThrow("captures", null, ContentValues().apply {
                    put("id", id)
                    put("captured_at", createdAt)
                    put("term", capture.term)
                    put("unmapped_cells", capture.unmappedCells)
                })
                capture.rows.forEachIndexed { index, row ->
                    val c = row.course
                    db.insertOrThrow("schedule_rows", null, ContentValues().apply {
                        put("capture_id", id)
                        put("line", index + 1)
                        put("course", c.name)
                        put("teacher", c.teacher)
                        put("credit", c.credit)
                        put("room", c.location)
                        put("day", c.day)
                        put("week_numbers", c.weeks.joinToString(","))
                        put("start_period", c.startPeriod)
                        put("end_period", c.endPeriod)
                        put("missing_fields", row.missing.joinToString(","))
                    })
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun upload(url: String, token: String, id: String, createdAt: Long, capture: ScheduleCapture): Boolean {
        val body = JSONObject().apply {
            put("id", id)
            put("capturedAt", createdAt)
            put("term", capture.term)
            put("unmappedCells", capture.unmappedCells)
            put("rows", JSONArray(capture.rows.map { row ->
                JSONObject().apply {
                    val c = row.course
                    put("course", c.name)
                    put("teacher", c.teacher)
                    put("credit", c.credit ?: JSONObject.NULL)
                    put("room", c.location)
                    put("day", c.day)
                    put("weeks", JSONArray(c.weeks))
                    put("startPeriod", c.startPeriod)
                    put("endPeriod", c.endPeriod)
                    put("missing", JSONArray(row.missing))
                }
            }))
        }.toString().toByteArray(Charsets.UTF_8)
        val connection = URL("$url/api/captures").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            connection.responseCode in 200..299
        } finally {
            connection.disconnect()
        }
    }

    private class Database(context: Context) : SQLiteOpenHelper(context, "schedule-captures.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE captures (
                    id TEXT PRIMARY KEY, captured_at INTEGER NOT NULL, term TEXT NOT NULL,
                    unmapped_cells INTEGER NOT NULL
                )
            """.trimIndent())
            db.execSQL("""
                CREATE TABLE schedule_rows (
                    capture_id TEXT NOT NULL REFERENCES captures(id), line INTEGER NOT NULL,
                    course TEXT NOT NULL, teacher TEXT NOT NULL, credit TEXT, room TEXT NOT NULL,
                    day INTEGER NOT NULL, week_numbers TEXT NOT NULL, start_period INTEGER NOT NULL,
                    end_period INTEGER NOT NULL, missing_fields TEXT NOT NULL,
                    PRIMARY KEY (capture_id, line)
                )
            """.trimIndent())
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}
