package com.example.experimentmonitor

import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import android.content.Intent

// 자동 촬영 간격 기본값 (분)
private const val DEFAULT_CAPTURE_INTERVAL_MINUTES = 30

private enum class CaptureReason {
    MANUAL,
    AUTO,
    LIVE
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {

                var hasPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA
                        ) == PackageManager.PERMISSION_GRANTED
                    )
                }

                val permissionLauncher =
                    rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { granted ->
                        hasPermission = granted
                    }

                LaunchedEffect(Unit) {
                    if (!hasPermission) {
                        permissionLauncher.launch(
                            Manifest.permission.CAMERA
                        )
                    }
                }

                if (hasPermission) {
                    CameraScreen(this@MainActivity)
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("카메라 권한이 필요합니다.")

                        Spacer(Modifier.height(16.dp))

                        Button(
                            onClick = {
                                permissionLauncher.launch(
                                    Manifest.permission.CAMERA
                                )
                            }
                        ) {
                            Text("카메라 권한 허용")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CameraScreen(activity: ComponentActivity) {

    val sendScope = rememberCoroutineScope()

    var queuedLive by remember {
        mutableIntStateOf(0)
    }

    var receiverEnabled by remember {
        mutableStateOf(
            activity.lifecycle.currentState.isAtLeast(
                Lifecycle.State.RESUMED
            )
        )
    }

    val telegramReceiver = remember(activity) {
        TelegramCommandReceiver(activity.applicationContext)
    }

    var status by remember {
        mutableStateOf("촬영 준비 완료")
    }

    var pendingNoticeCount by remember {
        mutableIntStateOf(
            FailureNoticeManager.pendingCount(activity.applicationContext)
        )
    }

    var isSaving by remember {
        mutableStateOf(false)
    }

    var autoRunning by remember {
        mutableStateOf(false)
    }

    var nextCaptureAt by remember {
        mutableLongStateOf(0L)
    }

    var remainingSeconds by remember {
        mutableIntStateOf(0)
    }

    var lastCapture by remember {
        mutableStateOf("아직 없음")
    }

    // 자동 촬영 시작 전에 선택하는 간격 (1~60분, 앱 재실행 후에도 유지)
    val capturePreferences = remember(activity) {
        activity.getSharedPreferences("capture_settings", Context.MODE_PRIVATE)
    }
    var captureIntervalMinutes by remember {
        mutableIntStateOf(
            capturePreferences.getInt(
                "capture_interval_minutes",
                DEFAULT_CAPTURE_INTERVAL_MINUTES
            ).coerceIn(1, 60)
        )
    }
    val captureIntervalMs = captureIntervalMinutes * 60_000L

    // CameraX 설정
    val cameraController = remember(activity) {
        LifecycleCameraController(activity).apply {
            cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            setEnabledUseCases(CameraController.IMAGE_CAPTURE)
        }
    }

    // 카메라 생명주기 연결
    DisposableEffect(cameraController) {
        try {
            cameraController.bindToLifecycle(activity)
        } catch (e: Exception) {
            status = "카메라 오류: ${e.message}"
        }

        onDispose {
            cameraController.unbind()
        }
    }

    // 앱이 화면에서 벗어나면 자동 촬영 중지
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                receiverEnabled = true
            }

            if (event == Lifecycle.Event.ON_PAUSE) {
                receiverEnabled = false
                telegramReceiver.stop()

                if (autoRunning) {
                    autoRunning = false
                    nextCaptureAt = 0L
                    remainingSeconds = 0
                    status = "앱 이탈로 자동 촬영 중지"
                }
            }
        }

        activity.lifecycle.addObserver(observer)

        onDispose {
            receiverEnabled = false
            telegramReceiver.stop()
            activity.lifecycle.removeObserver(observer)
        }
    }

    // 자동 촬영 중 화면 켜짐 유지
    DisposableEffect(autoRunning, activity) {
        if (autoRunning) {
            activity.window.addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        } else {
            activity.window.clearFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }

        onDispose {
            activity.window.clearFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }

    // 사진 촬영 공통 함수
    val capturePhoto: (CaptureReason) -> Unit = { reason ->

        if (!isSaving) {
            isSaving = true
            status = "사진 촬영 중..."

            val photoDir = File(
                activity.filesDir,
                "photos"
            ).apply {
                mkdirs()
            }

            val now = Date()

            val fileTime = SimpleDateFormat(
                "yyyyMMdd_HHmmss_SSS",
                Locale.US
            ).format(now)

            val displayTime = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss",
                Locale.KOREA
            ).format(now)

            val photoFile = File(
                photoDir,
                "IMG_$fileTime.jpg"
            )

            val options =
                ImageCapture.OutputFileOptions.Builder(
                    photoFile
                ).build()

            try {
                cameraController.takePicture(
                    options,
                    ContextCompat.getMainExecutor(activity),
                    object : ImageCapture.OnImageSavedCallback {

                        override fun onImageSaved(
                            output: ImageCapture.OutputFileResults
                        ) {
                            isSaving = false
                            lastCapture = displayTime
                            status = "저장 완료, 텔레그램 전송 중..."

                            sendScope.launch {
                                try {
                                    TelegramPhotoSender.sendLatestPhoto(
                                        activity,
                                        photoFile,
                                        onStatus = { message ->
                                            status = message
                                        }
                                    )
                                    status = "텔레그램 전송 성공: ${photoFile.name}"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    try {
                                        pendingNoticeCount = FailureNoticeManager.recordFailure(
                                            activity.applicationContext,
                                            photoFile,
                                            displayTime,
                                            reason.name,
                                            autoRunning
                                        )
                                        status = "사진 전송 최종 실패 · 오류 알림 보관"
                                    } catch (_: Exception) {
                                        status = "사진 전송 실패 · 오류 기록 저장 실패"
                                    }
                                }
                            }

                            if (autoRunning && reason == CaptureReason.AUTO) {
                                nextCaptureAt =
                                    SystemClock.elapsedRealtime() +
                                            captureIntervalMs
                            }
                        }

                        override fun onError(
                            exception: ImageCaptureException
                        ) {
                            isSaving = false
                            status = "촬영 오류: ${exception.message}"

                            if (autoRunning && reason == CaptureReason.AUTO) {
                                nextCaptureAt =
                                    SystemClock.elapsedRealtime() +
                                            captureIntervalMs
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                isSaving = false
                status = "촬영 실패: ${e.message}"

                if (autoRunning && reason == CaptureReason.AUTO) {
                    nextCaptureAt =
                        SystemClock.elapsedRealtime() +
                                captureIntervalMs
                }
            }
        }
    }

    // 원격 촬영 요청 대기열
    val latestCapture by rememberUpdatedState(capturePhoto)

    LaunchedEffect(queuedLive, isSaving) {
        if (!isSaving && queuedLive > 0) {
            queuedLive--
            latestCapture(CaptureReason.LIVE)
        }
    }

    // 텔레그램 원격 명령 수신
    LaunchedEffect(receiverEnabled) {
        if (receiverEnabled) {
            try {
                telegramReceiver.listen(
                    onLive = {
                        queuedLive++
                        status = "원격 촬영 요청 수신"
                    },
                    onStop = {
                        if (autoRunning) {
                            autoRunning = false
                            nextCaptureAt = 0L
                            remainingSeconds = 0
                            status = "텔레그램 명령으로 자동 촬영 중지"
                        } else {
                            status = "자동 촬영이 이미 중지된 상태"
                        }
                    }
                )
            } finally {
                telegramReceiver.stop()
            }
        }
    }

    // 앱이 켜져 있는 동안 보관된 실패 알림 발송 시도 (30초 간격)
    LaunchedEffect(receiverEnabled) {
        if (receiverEnabled) {
            while (isActive) {
                try {
                    val sent = FailureNoticeManager.flushPending(
                        activity.applicationContext
                    )
                    pendingNoticeCount = FailureNoticeManager.pendingCount(
                        activity.applicationContext
                    )
                    if (sent > 0) {
                        status = "보관된 전송 실패 알림 ${sent}건 전송 완료"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 알림 전송 오류는 카메라 촬영을 중단하지 않는다.
                }
                delay(30_000L)
            }
        }
    }

    // 자동 촬영 및 카운트다운
    LaunchedEffect(autoRunning) {
        while (autoRunning && isActive) {

            val now = SystemClock.elapsedRealtime()

            if (!isSaving &&
                (nextCaptureAt == 0L || now >= nextCaptureAt)
            ) {
                capturePhoto(CaptureReason.AUTO)
            }

            val millisLeft = if (nextCaptureAt > 0L) {
                (nextCaptureAt -
                        SystemClock.elapsedRealtime())
                    .coerceAtLeast(0L)
            } else {
                0L
            }

            remainingSeconds =
                ((millisLeft + 999L) / 1000L).toInt()

            delay(500L)
        }
    }


    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF111111))
            .safeDrawingPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Text(
            "Experiment Monitor",
            color = Color.White,
            style = MaterialTheme.typography.titleLarge
        )

        Spacer(Modifier.height(6.dp))

        // 남는 공간만 카메라 미리보기에 할당
        AndroidView(
            factory = { context ->
                PreviewView(context).apply {
                    implementationMode =
                        PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    controller = cameraController
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = status,
            color = Color.White,
            maxLines = 2,
            style = MaterialTheme.typography.bodySmall
        )

        if (pendingNoticeCount > 0) {
            Text(
                text = "미발송 오류 알림: ${pendingNoticeCount}건",
                color = Color.Yellow,
                style = MaterialTheme.typography.bodySmall
            )
        }

        Spacer(Modifier.height(4.dp))

        Text(
            text = "마지막 촬영: $lastCapture",
            color = Color.LightGray,
            style = MaterialTheme.typography.bodySmall
        )

        Spacer(Modifier.height(4.dp))

        Text(
            text = if (autoRunning) {
                if (isSaving) {
                    "자동 촬영 중..."
                } else {
                    "다음 촬영까지: " +
                            "${remainingSeconds / 60}분 " +
                            "${remainingSeconds % 60}초"
                }
            } else {
                "자동 촬영 중지 상태"
            },
            color = if (autoRunning) Color.Green else Color.LightGray,
            style = MaterialTheme.typography.bodySmall
        )

        Spacer(Modifier.height(6.dp))

        Text(
            text = "자동 촬영 간격: ${captureIntervalMinutes}분",
            color = Color.White,
            style = MaterialTheme.typography.bodySmall
        )

        Slider(
            value = captureIntervalMinutes.toFloat(),
            onValueChange = { value ->
                if (!autoRunning) {
                    val minutes = value.roundToInt().coerceIn(1, 60)
                    if (minutes != captureIntervalMinutes) {
                        captureIntervalMinutes = minutes
                        capturePreferences.edit()
                            .putInt("capture_interval_minutes", minutes)
                            .apply()
                    }
                }
            },
            valueRange = 1f..60f,
            steps = 58,
            enabled = !autoRunning,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(4.dp))

        // 수동 촬영 및 자동 촬영 버튼
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { capturePhoto(CaptureReason.MANUAL) },
                enabled = !isSaving && !autoRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("수동 촬영")
            }

            Button(
                enabled = autoRunning || !isSaving,
                onClick = {
                    if (autoRunning) {
                        autoRunning = false
                        nextCaptureAt = 0L
                        remainingSeconds = 0
                        status = "자동 촬영 중지"
                    } else {
                        nextCaptureAt = 0L
                        remainingSeconds = 0
                        autoRunning = true
                        status = "자동 촬영 시작"
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (autoRunning) "자동 중지" else "자동 시작")
            }
        }

        // 작은 텔레그램 설정 버튼
        OutlinedButton(
            onClick = {
                activity.startActivity(
                    Intent(
                        activity,
                        TelegramSettingsActivity::class.java
                    )
                )
            },
            contentPadding = PaddingValues(
                horizontal = 14.dp,
                vertical = 4.dp
            )
        ) {
            Text(
                "텔레그램 설정",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}