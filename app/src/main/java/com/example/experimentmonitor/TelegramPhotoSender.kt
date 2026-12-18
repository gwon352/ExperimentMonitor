
package com.example.experimentmonitor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object TelegramPhotoSender {

    suspend fun sendLatestPhoto(
        context: Context,
        selectedPhoto: File? = null
    ): String = withContext(Dispatchers.IO) {

        // 암호화된 봇 토큰 불러오기
        val token = TelegramTokenStore(context)
            .readToken()
            ?: error("봇 토큰이 없습니다.")

        // 연결 테스트에서 저장한 수신자
        val chatId = context.getSharedPreferences(
            "telegram_settings",
            Context.MODE_PRIVATE
        ).getString("chat_id", null)
            ?: error("수신자가 설정되지 않았습니다.")

        // 마지막 촬영 사진 검색
        val photoDir = File(context.filesDir, "photos")

        val photo = selectedPhoto ?: photoDir.listFiles()
            ?.filter {
                it.isFile &&
                        it.extension.equals("jpg", true)
            }
            ?.maxByOrNull { it.lastModified() }
            ?: error("전송할 사진이 없습니다.")

        require(photo.length() <= 10L * 1024 * 1024) {
            "사진이 10MB를 초과합니다."
        }

        val boundary =
            "ExperimentMonitor${UUID.randomUUID()}"

        val url = URL(
            "https://api.telegram.org/bot$token/sendPhoto"
        )

        val connection =
            url.openConnection() as HttpURLConnection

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
                    output.write(
                        value.toByteArray(Charsets.UTF_8)
                    )
                }

                // 수신자 지정
                writeText("--$boundary\r\n")
                writeText(
                    "Content-Disposition: form-data; " +
                            "name=\"chat_id\"\r\n\r\n"
                )
                writeText(chatId)
                writeText("\r\n")

                // 사진 촬영 시각 포함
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

                // 실제 JPEG 사진 첨부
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

            if (responseCode !in 200..299) {
                error("텔레그램 HTTP 오류: $responseCode")
            }

            val response = connection.inputStream
                .bufferedReader()
                .use { it.readText() }

            val json = JSONObject(response)

            if (!json.optBoolean("ok")) {
                error("텔레그램 사진 전송 실패")
            }

            photo.name

        } finally {
            connection.disconnect()
        }
    }
}
