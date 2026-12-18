package com.example.experimentmonitor

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object TelegramPhotoSender {

    // 일시적인 HTTP 오류에만 사용하는 예외
    private class RetryableSendException(
        message: String,
        val retryAfterSeconds: Long = 0L
    ) : IOException(message)

    suspend fun sendLatestPhoto(
        context: Context,
        selectedPhoto: File? = null,
        onStatus: ((String) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {

        // 기존 설정 및 파일 검사: 설정 오류는 재시도하지 않는다.
        val token = TelegramTokenStore(context)
            .readToken()
            ?: error("봇 토큰이 없습니다.")

        val chatId = context.getSharedPreferences(
            "telegram_settings",
            Context.MODE_PRIVATE
        ).getString("chat_id", null)
            ?: error("수신자가 설정되지 않았습니다.")

        val photoDir = File(context.filesDir, "photos")
        val photo = selectedPhoto ?: photoDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("jpg", true) }
            ?.maxByOrNull { it.lastModified() }
        ?: error("전송할 사진이 없습니다.")

        require(photo.isFile) { "사진 파일이 없습니다." }
        require(photo.length() <= 10L * 1024 * 1024) {
            "사진이 10MB를 초과합니다."
        }

        // 첫 시도 실패 시 10초 대기 후 같은 파일 1회 재시도
        try {
            sendOnce(token, chatId, photo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Telegram 429의 retry_after가 10초보다 길면 서버 지정 시간 우선
            val waitSeconds = if (e is RetryableSendException) {
                maxOf(10L, e.retryAfterSeconds)
            } else {
                10L
            }
            withContext(Dispatchers.Main) {
                onStatus?.invoke("전송 실패 · ${waitSeconds}초 후 재시도")
            }
            delay(waitSeconds * 1000L)
            withContext(Dispatchers.Main) {
                onStatus?.invoke("사진 재전송 중 (마지막 시도)")
            }
            sendOnce(token, chatId, photo)
        }
    }

    private fun sendOnce(
        token: String,
        chatId: String,
        photo: File
    ): String {
        val boundary = "ExperimentMonitor${UUID.randomUUID()}"
        val connection = URL(
            "https://api.telegram.org/bot$token/sendPhoto"
        ).openConnection() as HttpURLConnection

        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.setRequestProperty(
                "Content-Type",
                "multipart/form-data; boundary=$boundary"
            )
            connection.setChunkedStreamingMode(65536)

            connection.outputStream.use { output ->
                fun writeText(value: String) {
                    output.write(value.toByteArray(Charsets.UTF_8))
                }

                // 수신자 지정
                writeText("--$boundary\r\n")
                writeText(
                    "Content-Disposition: form-data; " +
                            "name=\"chat_id\"\r\n\r\n"
                )
                writeText(chatId)
                writeText("\r\n")

                // 기존 사진 캡션 유지
                writeText("--$boundary\r\n")
                writeText(
                    "Content-Disposition: form-data; " +
                            "name=\"caption\"\r\n\r\n"
                )
                writeText(
                    "ExperimentMonitor\n" +
                            "촬영 파일: ${photo.name}"
                )
                writeText("\r\n")

                // 원본 JPEG 파일 전송 (재시도할 때도 같은 파일 사용)
                writeText("--$boundary\r\n")
                writeText(
                    "Content-Disposition: form-data; " +
                            "name=\"photo\"; " +
                            "filename=\"${photo.name}\"\r\n"
                )
                writeText("Content-Type: image/jpeg\r\n\r\n")
                photo.inputStream().use { input ->
                    input.copyTo(output)
                }
                writeText("\r\n--$boundary--\r\n")
            }

            val responseCode = connection.responseCode
            val response = if (responseCode in 200..299) {
                connection.inputStream
                    .bufferedReader()
                    .use { it.readText() }
            } else {
                connection.errorStream
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    .orEmpty()
            }

            if (responseCode !in 200..299) {
                if (responseCode == 408 || responseCode == 429 ||
                    responseCode in 500..599
                ) {
                    val retryAfter = parseRetryAfter(response)
                        .takeIf { it > 0L }
                        ?: connection.getHeaderField("Retry-After")
                            ?.toLongOrNull()
                        ?: 0L
                    throw RetryableSendException(
                        "텔레그램 일시적 HTTP 오류: $responseCode",
                        retryAfter
                    )
                }
                // 인증 오류(401/403), 잘못된 채팅 ID(400) 등은 즉시 실패
                error("텔레그램 HTTP 오류: $responseCode")
            }

            val json = JSONObject(response)
            if (!json.optBoolean("ok")) {
                val errorCode = json.optInt("error_code", 0)
                if (errorCode == 429 || errorCode in 500..599) {
                    throw RetryableSendException(
                        "텔레그램 일시적 API 오류: $errorCode",
                        parseRetryAfter(response)
                    )
                }
                error("텔레그램 사진 전송 실패")
            }

            return photo.name
        } finally {
            connection.disconnect()
        }
    }

    private fun parseRetryAfter(response: String): Long {
        return try {
            JSONObject(response)
                .optJSONObject("parameters")
                ?.optLong("retry_after", 0L)
                ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}