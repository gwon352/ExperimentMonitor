
package com.example.experimentmonitor

import android.content.Context
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private data class TelegramChat(
    val id: String,
    val name: String
)

class TelegramSettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val tokenStore = TelegramTokenStore(this)
        val preferences = getSharedPreferences(
            "telegram_settings",
            Context.MODE_PRIVATE
        )

        setContent {
            var tokenInput by remember {
                mutableStateOf("")
            }

            var tokenSaved by remember {
                mutableStateOf(tokenStore.hasToken())
            }

            var chats by remember {
                mutableStateOf<List<TelegramChat>>(emptyList())
            }

            var selectedChat by remember {
                mutableStateOf<TelegramChat?>(null)
            }

            var savedChatId by remember {
                mutableStateOf(
                    preferences.getString("chat_id", null)
                )
            }

            var busy by remember {
                mutableStateOf(false)
            }

            var status by remember {
                mutableStateOf("설정 준비 완료")
            }

            MaterialTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement =
                        Arrangement.spacedBy(14.dp)
                ) {

                    Text(
                        "Telegram 설정",
                        style =
                            MaterialTheme.typography.headlineMedium
                    )

                    HorizontalDivider()

                    Text("1. Bot Token 설정")

                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = {
                            tokenInput = it
                        },
                        label = {
                            Text("Bot Token")
                        },
                        visualTransformation =
                            PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Button(
                        enabled = !busy,
                        onClick = {
                            val value = tokenInput.trim()

                            if (!Regex(
                                    "^\\d+:[A-Za-z0-9_-]+$"
                                ).matches(value)
                            ) {
                                status = "토큰 형식을 확인하세요."
                            } else {
                                try {
                                    tokenStore.saveToken(value)

                                    preferences.edit()
                                        .remove("chat_id")
                                        .apply()

                                    tokenInput = ""
                                    tokenSaved = true
                                    selectedChat = null
                                    savedChatId = null
                                    chats = emptyList()

                                    status = "토큰 암호화 저장 완료"
                                } catch (e: Exception) {
                                    status = "토큰 저장 실패"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("토큰 저장")
                    }

                    Text(
                        if (tokenSaved)
                            "토큰 상태: 저장됨"
                        else
                            "토큰 상태: 미설정"
                    )

                    HorizontalDivider()

                    Text("2. 텔레그램 채팅 검색")

                    Text(
                        "사진을 받을 계정에서 봇에게 " +
                                "test 메시지를 보낸 다음 검색하세요."
                    )

                    Button(
                        enabled = tokenSaved && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {

                            busy = true
                            status = "채팅 검색 중..."

                            lifecycleScope.launch {
                                try {
                                    val result = withContext(
                                        Dispatchers.IO
                                    ) {
                                        val token =
                                            tokenStore.readToken()
                                                ?: error("토큰 없음")

                                        TelegramBotApi
                                            .findChats(token)
                                    }

                                    chats = result

                                    status = if (result.isEmpty()) {
                                        "채팅이 없습니다. 봇에 test를 다시 보내세요."
                                    } else {
                                        "${result.size}개 채팅 검색 완료"
                                    }

                                } catch (e: Exception) {
                                    status =
                                        "검색 실패: 토큰과 인터넷 연결을 확인하세요."
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) {
                        Text("채팅 자동 검색")
                    }

                    chats.forEach { chat ->
                        OutlinedButton(
                            onClick = {
                                selectedChat = chat
                                status =
                                    "${chat.name} 계정 선택됨"
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (selectedChat?.id == chat.id)
                                    "✓ ${chat.name} (${chat.id})"
                                else
                                    "${chat.name} (${chat.id})"
                            )
                        }
                    }

                    Text(
                        "선택된 계정: " +
                                (selectedChat?.name ?: "없음")
                    )

                    HorizontalDivider()

                    Text("3. 연결 테스트")

                    Button(
                        enabled = selectedChat != null && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {

                            val target = selectedChat
                                ?: return@Button

                            busy = true
                            status = "테스트 메시지 전송 중..."

                            lifecycleScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        val token =
                                            tokenStore.readToken()
                                                ?: error("토큰 없음")

                                        TelegramBotApi.sendMessage(
                                            token,
                                            target.id,
                                            "ExperimentMonitor 연결 테스트 성공!"
                                        )
                                    }

                                    val saved = preferences.edit()
                                        .putString("chat_id", target.id)
                                        .remove("live_update_offset")
                                        .commit()

                                    if (saved) {
                                        savedChatId = target.id
                                        status =
                                            "전송 성공! 수신자 저장 완료"
                                    } else {
                                        status =
                                            "전송 성공, 수신자 저장 실패"
                                    }

                                } catch (e: Exception) {
                                    status =
                                        "전송 실패: 연결 또는 수신자를 확인하세요."
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) {
                        Text("테스트 메시지 전송")
                    }


                    Button(
                        enabled = savedChatId != null && !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            busy = true
                            status = "최근 사진 전송 중..."

                            lifecycleScope.launch {
                                try {
                                    val fileName =
                                        TelegramPhotoSender.sendLatestPhoto(
                                            this@TelegramSettingsActivity
                                        )

                                    status = "사진 전송 성공: $fileName"

                                } catch (e: IllegalStateException) {
                                    status = "전송 실패: ${e.message}"

                                } catch (e: Exception) {
                                    status = "전송 실패: 인터넷 연결을 확인하세요."

                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) {
                        Text("최근 사진 전송 테스트")
                    }

                    Spacer(Modifier.height(8.dp))

                    Text("저장된 Chat ID: ${savedChatId ?: "없음"}")

                    Text(status)

                    HorizontalDivider()

                    OutlinedButton(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            tokenStore.clearToken()

                            preferences.edit()
                                .remove("chat_id")
                                .remove("live_update_offset")
                                .apply()

                            tokenSaved = false
                            tokenInput = ""
                            savedChatId = null
                            selectedChat = null
                            chats = emptyList()

                            status = "설정 삭제 완료"
                        }
                    ) {
                        Text("텔레그램 설정 초기화")
                    }

                    Text(
                        "봇 토큰은 암호화 저장됩니다. " +
                                "수신자는 연결 테스트 성공 후 저장됩니다.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

// Telegram HTTPS API
private object TelegramBotApi {

    private fun request(
        token: String,
        method: String,
        parameters: Map<String, String> = emptyMap()
    ): JSONObject {

        val connection = URL(
            "https://api.telegram.org/bot$token/$method"
        ).openConnection() as HttpURLConnection

        try {
            connection.connectTimeout = 10000
            connection.readTimeout = 15000

            if (parameters.isNotEmpty()) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-urlencoded; charset=UTF-8"
                )

                val body = parameters.entries.joinToString("&") {
                    URLEncoder.encode(it.key, "UTF-8") +
                            "=" +
                            URLEncoder.encode(it.value, "UTF-8")
                }

                connection.outputStream.use {
                    it.write(body.toByteArray(Charsets.UTF_8))
                }
            }

            val code = connection.responseCode

            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }

            val response = connection.inputStream
                .bufferedReader()
                .use { it.readText() }

            val json = JSONObject(response)

            if (!json.optBoolean("ok")) {
                throw IllegalStateException("API 오류")
            }

            return json

        } finally {
            connection.disconnect()
        }
    }

    fun findChats(token: String): List<TelegramChat> {

        val json = request(token, "getUpdates")
        val updates = json.optJSONArray("result")
            ?: return emptyList()

        val found = linkedMapOf<String, TelegramChat>()

        for (i in 0 until updates.length()) {

            val update = updates.optJSONObject(i)
                ?: continue

            val message = update.optJSONObject("message")
                ?: continue

            val chat = message.optJSONObject("chat")
                ?: continue

            if (chat.optString("type") != "private") {
                continue
            }

            val id = chat.optString("id")

            if (id.isBlank()) continue

            val name = chat.optString("first_name")
                .ifBlank { "사용자" }

            found[id] = TelegramChat(id, name)
        }

        return found.values.toList()
    }

    fun sendMessage(
        token: String,
        chatId: String,
        message: String
    ) {
        request(
            token,
            "sendMessage",
            mapOf(
                "chat_id" to chatId,
                "text" to message
            )
        )
    }
}

// Android Keystore 토큰 암호화 저장
internal class TelegramTokenStore(
    context: Context
) {

    private val prefs = context.getSharedPreferences(
        "telegram_secrets",
        Context.MODE_PRIVATE
    )

    private val alias =
        "experiment_monitor_telegram_key"

    private val prefKey = "encrypted_bot_token"

    private fun getKey(): SecretKey {

        val keyStore = KeyStore.getInstance(
            "AndroidKeyStore"
        ).apply {
            load(null)
        }

        val existing = keyStore.getKey(alias, null)
                as? SecretKey

        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )

        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or
                        KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(
                    KeyProperties.BLOCK_MODE_GCM
                )
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE
                )
                .build()
        )

        return generator.generateKey()
    }

    fun hasToken(): Boolean {
        return prefs.contains(prefKey)
    }

    fun saveToken(token: String) {

        val cipher = Cipher.getInstance(
            "AES/GCM/NoPadding"
        )

        cipher.init(
            Cipher.ENCRYPT_MODE,
            getKey()
        )

        val encrypted = cipher.doFinal(
            token.toByteArray(Charsets.UTF_8)
        )

        val iv = cipher.iv

        val combined =
            byteArrayOf(iv.size.toByte()) +
                    iv + encrypted

        val encoded = Base64.encodeToString(
            combined,
            Base64.NO_WRAP
        )

        check(
            prefs.edit()
                .putString(prefKey, encoded)
                .commit()
        )
    }

    fun readToken(): String? {

        val encoded = prefs.getString(
            prefKey,
            null
        ) ?: return null

        val combined = Base64.decode(
            encoded,
            Base64.NO_WRAP
        )

        require(combined.isNotEmpty()) { "저장된 토큰이 비어 있습니다." }
        val ivSize = combined[0].toInt() and 0xFF

        require(ivSize in 12..16)
        require(combined.size > ivSize + 1)

        val iv = combined.copyOfRange(
            1,
            1 + ivSize
        )

        val encrypted = combined.copyOfRange(
            1 + ivSize,
            combined.size
        )

        val cipher = Cipher.getInstance(
            "AES/GCM/NoPadding"
        )

        cipher.init(
            Cipher.DECRYPT_MODE,
            getKey(),
            GCMParameterSpec(128, iv)
        )

        return String(
            cipher.doFinal(encrypted),
            Charsets.UTF_8
        )
    }

    fun clearToken() {
        prefs.edit()
            .remove(prefKey)
            .commit()
    }
}
