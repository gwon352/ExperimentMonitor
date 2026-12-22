package com.example.experimentmonitor

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 메인 화면이 RESUMED 상태일 때만 실행하는 단일 Telegram 업데이트 수신기. */
class TelegramCommandReceiver(private val context: Context) {

    private val prefs = context.getSharedPreferences(
        "telegram_settings", Context.MODE_PRIVATE
    )

    @Volatile
    private var connection: HttpURLConnection? = null

    fun stop() {
        connection?.disconnect()
    }

    suspend fun listen(
        onLive: () -> Unit,
        onStop: () -> Unit,
        onUnavailable: (String) -> Unit = {}
    ) {
        val token = try {
            TelegramTokenStore(context).readToken()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            onUnavailable("원격 명령 중지 · 텔레그램 설정에서 토큰을 다시 저장하세요")
            return
        } ?: return
        val allowedChatId = prefs.getString("chat_id", null) ?: return
        val startedAtSeconds = System.currentTimeMillis() / 1000L
        var offset = prefs.getLong("live_update_offset", 0L)

        while (currentCoroutineContext().isActive) {
            val updates = try {
                withContext(Dispatchers.IO) { getUpdates(token, offset) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!currentCoroutineContext().isActive) break
                delay(3000L)
                continue
            }

            for (i in 0 until updates.length()) {
                val update = updates.optJSONObject(i) ?: continue
                val id = update.optLong("update_id", -1L)
                if (id < offset) continue

                // 처리 전에 로컬 offset을 저장하여 재수신 시 중복 촬영을 줄인다.
                val nextOffset = id + 1L
                val saved = withContext(Dispatchers.IO) {
                    try {
                        prefs.edit().putLong("live_update_offset", nextOffset).commit()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                }
                // 저장하지 못한 명령은 실행하지 않는다. 다음 화면 복귀 때 수신을 다시 시작한다.
                if (!saved) {
                    onUnavailable("원격 명령 중지 · 저장 공간을 확인하고 메인 화면을 다시 여세요")
                    return
                }
                offset = nextOffset

                val message = update.optJSONObject("message") ?: continue
                val chat = message.optJSONObject("chat") ?: continue

                if (chat.optString("type") != "private") continue
                if (chat.optString("id") != allowedChatId) continue
                if (message.optLong("date") < startedAtSeconds) continue
                when (message.optString("text").trim()) {
                    "/live" -> onLive()
                    "/stop" -> onStop()
                }
            }
        }
    }

    private fun getUpdates(token: String, offset: Long): JSONArray {
        val conn = (URL("https://api.telegram.org/bot$token/getUpdates")
            .openConnection() as HttpURLConnection)

        connection = conn
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10000
            conn.readTimeout = 18000
            conn.setRequestProperty(
                "Content-Type", "application/x-www-form-urlencoded; charset=UTF-8"
            )

            // 10초 long polling. 'message' 이외의 업데이트는 수신하지 않는다.
            val body = "offset=$offset&timeout=10&allowed_updates=%5B%22message%22%5D"
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Telegram API HTTP ${conn.responseCode}")
            }
            val response = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(response)
            if (!json.optBoolean("ok")) error("Telegram 업데이트 수신 실패")
            return json.optJSONArray("result") ?: JSONArray()
        } finally {
            conn.disconnect()
            if (connection === conn) connection = null
        }
    }
}