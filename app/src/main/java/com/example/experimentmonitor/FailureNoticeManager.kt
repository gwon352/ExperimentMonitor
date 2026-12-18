package com.example.experimentmonitor

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * 전송 실패 알림만 보관 및 재전송한다. 실패한 JPEG 파일은 삭제하거나 재촬영하지 않는다.
 * 앱이 전면 실행 중일 때 MainActivity에서 flushPending()을 호출한다.
 */
object FailureNoticeManager {

    private const val PREF_NAME = "failure_notices"
    private const val KEY_QUEUE = "pending_notices"
    private const val KEY_RETRY_AT = "next_notice_retry_at"
    private const val MAX_NOTICES_PER_CHECK = 5

    private val queueLock = Any()
    private val sendLock = Mutex()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun readQueue(context: Context): JSONArray {
        val text = prefs(context).getString(KEY_QUEUE, "[]") ?: "[]"
        return try {
            JSONArray(text)
        } catch (_: Exception) {
            // 비정상 데이터 때문에 앱 실행 자체가 중단되지 않도록 한다.
            JSONArray()
        }
    }

    /** 사진 전송이 최종 실패한 순간 즉시 영구 저장한다. */
    fun recordFailure(
        context: Context,
        photo: File,
        captureTime: String,
        captureMode: String,
        autoRunning: Boolean
    ): Int = synchronized(queueLock) {
        val chatId = context.getSharedPreferences(
            "telegram_settings", Context.MODE_PRIVATE
        ).getString("chat_id", null).orEmpty()

        val queue = readQueue(context)
        val entry = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("chat_id", chatId)
            .put("photo_name", photo.name)
            .put("capture_time", captureTime)
            .put("mode", captureMode)
            .put("auto_running", autoRunning)

        queue.put(entry)
        check(prefs(context).edit()
            .putString(KEY_QUEUE, queue.toString())
            .commit()) { "실패 알림 기록을 저장할 수 없습니다." }
        queue.length()
    }

    fun pendingCount(context: Context): Int = synchronized(queueLock) {
        readQueue(context).length()
    }

    private fun removeById(context: Context, id: String) = synchronized(queueLock) {
        val queue = readQueue(context)
        val remaining = JSONArray()
        for (i in 0 until queue.length()) {
            val item = queue.optJSONObject(i) ?: continue
            if (item.optString("id") != id) remaining.put(item)
        }
        check(prefs(context).edit()
            .putString(KEY_QUEUE, remaining.toString())
            .commit()) { "발송 완료 기록을 저장할 수 없습니다." }
    }

    /** 전면 실행 중 주기적으로 호출. 성공한 알림만 대기열에서 삭제한다. */
    suspend fun flushPending(context: Context): Int = withContext(Dispatchers.IO) {
        sendLock.lock()
        try {
            val appContext = context.applicationContext
            val stored = prefs(appContext)
            val now = System.currentTimeMillis()
            if (now < stored.getLong(KEY_RETRY_AT, 0L)) {
                return@withContext 0
            }

            val token = TelegramTokenStore(appContext).readToken()
                ?: return@withContext 0
            val currentChatId = appContext.getSharedPreferences(
                "telegram_settings", Context.MODE_PRIVATE
            ).getString("chat_id", null) ?: return@withContext 0

            val snapshot = synchronized(queueLock) { readQueue(appContext) }
            var sent = 0

            for (i in 0 until snapshot.length()) {
                if (sent >= MAX_NOTICES_PER_CHECK) break
                val item = snapshot.optJSONObject(i) ?: continue

                // 수신자 변경 시 이전 수신자의 실패 기록을 새 채팅방에 보내지 않는다.
                if (item.optString("chat_id") != currentChatId) continue

                try {
                    sendMessage(token, currentChatId, buildMessage(item))
                    removeById(appContext, item.getString("id"))
                    sent++
                    stored.edit().remove(KEY_RETRY_AT).apply()
                    delay(1100L) // 텔레그램 메시지 연속 발송 간격
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NoticeHttpException) {
                    val defaultWaitMs = if (e.httpCode in 400..403) {
                        5 * 60_000L
                    } else {
                        30_000L
                    }
                    val waitMs = maxOf(defaultWaitMs, e.retryAfterSeconds * 1000L)
                    stored.edit().putLong(
                        KEY_RETRY_AT, System.currentTimeMillis() + waitMs
                    ).apply()
                    break
                } catch (_: Exception) {
                    // 네트워크 장애 및 기록 저장 오류: 잠시 후 다시 시도한다.
                    stored.edit().putLong(
                        KEY_RETRY_AT, System.currentTimeMillis() + 30_000L
                    ).apply()
                    break
                }
            }
            sent
        } finally {
            sendLock.unlock()
        }
    }

    private fun buildMessage(item: JSONObject): String {
        val mode = when (item.optString("mode")) {
            "AUTO" -> "자동 촬영"
            "LIVE" -> "원격 /live 촬영"
            "MANUAL" -> "수동 촬영"
            else -> "사진 촬영"
        }
        val autoState = if (item.optBoolean("auto_running")) "실행 중" else "중지 상태"

        return """
            ⚠️ ExperimentMonitor 사진 전송 실패

            촬영 시각: ${item.optString("capture_time")}
            촬영 종류: $mode
            사진 파일: ${item.optString("photo_name")}
            결과: 사진 전송 최종 실패 (설정 오류를 제외하고 최대 2회 시도)
            원본 사진: 촬영용 휴대폰에 보관됨
            당시 자동 촬영: $autoState

            ※ 네트워크 복구 후 전달된 지연 알림입니다.
        """.trimIndent()
    }

    private class NoticeHttpException(
        val httpCode: Int,
        val retryAfterSeconds: Long = 0L
    ) : Exception("알림 전송 HTTP $httpCode")

    private fun sendMessage(token: String, chatId: String, message: String) {
        val url = URL("https://api.telegram.org/bot$token/sendMessage")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty(
                "Content-Type", "application/json; charset=UTF-8"
            )
            val body = JSONObject()
                .put("chat_id", chatId)
                .put("text", message)
                .toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }

            val code = conn.responseCode
            val response = if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            }
            val json = try {
                JSONObject(response)
            } catch (_: Exception) {
                JSONObject()
            }
            if (code !in 200..299 || !json.optBoolean("ok")) {
                val retryAfter = json.optJSONObject("parameters")
                    ?.optLong("retry_after", 0L) ?: 0L
                throw NoticeHttpException(code, retryAfter)
            }
        } finally {
            conn.disconnect()
        }
    }
}
