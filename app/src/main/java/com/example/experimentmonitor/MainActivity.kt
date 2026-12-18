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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.TextButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    LIVE,
    SETUP,
    COMPARE
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Mint, onPrimary = Ink, background = Ink)) {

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
                            .fillMaxSize().background(Ink)
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("카메라 권한이 필요합니다.", color = Color.White)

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
            isPinchToZoomEnabled = false
        }
    }

    var ledBox by remember {
        mutableStateOf(LedBox.parse(capturePreferences.getString("led_box_v1", null)))
    }
    var snapshot by remember { mutableStateOf<Snapshot?>(null) }
    var comparison by remember { mutableStateOf<LedResult?>(null) }
    var recent by remember { mutableStateOf("") }
    var captureJob by remember { mutableStateOf<Job?>(null) }
    val ledCamera = remember(cameraController) {
        LedCamera(activity.applicationContext, cameraController) {
            activity.window.decorView.display?.rotation ?: 0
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
                if (isSaving) status = "앱 이탈로 촬영 중단"
                captureJob?.cancel()
                queuedLive = 0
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

    fun send(photo: File, displayTime: String, reason: CaptureReason) {
        val telegram = activity.getSharedPreferences("telegram_settings", Context.MODE_PRIVATE)
        if (telegram.getString("chat_id", null).isNullOrBlank()) {
            status = "기기에만 저장됨 · 텔레그램 설정을 완료하세요"
            return
        }
        val wasRunning = autoRunning
        sendScope.launch {
            try {
                TelegramPhotoSender.sendLatestPhoto(activity, photo, onStatus = { status = it })
                status = "텔레그램 전송 완료 · $displayTime"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                try {
                    pendingNoticeCount = FailureNoticeManager.recordFailure(
                        activity.applicationContext, photo, displayTime, reason.name, wasRunning
                    )
                    status = "전송 실패 · 사진과 오류 알림 보관"
                } catch (_: Exception) {
                    status = "전송 실패 · 오류 기록 저장 실패"
                }
            }
        }
    }

    // One camera job at a time. Only AUTO advances the regular timer.
    val capturePhoto: (CaptureReason) -> Unit = { reason ->
        if (!isSaving && receiverEnabled) {
            isSaving = true
            val savedBox = ledBox
            status = when (reason) {
                CaptureReason.SETUP -> "표시창 설정용 사진 촬영 중"
                CaptureReason.COMPARE -> "노출별 사진 비교 중"
                else -> if (savedBox != null) "표시창 확인 중" else "촬영 중"
            }
            captureJob = sendScope.launch {
                try {
                    when (reason) {
                        CaptureReason.SETUP -> {
                            snapshot = ledCamera.setup()
                            status = "표시창 설정용 사진 준비 완료"
                        }
                        CaptureReason.COMPARE -> {
                            val result = ledCamera.capture(requireNotNull(savedBox), null, true)
                            comparison = result
                            status = result.summary
                        }
                        else -> {
                            val now = Date()
                            val time = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
                            val display = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(now)
                            val photo = File(activity.filesDir, "photos/IMG_$time.jpg")
                            val result = ledCamera.capture(savedBox, photo)
                            currentCoroutineContext().ensureActive()
                            lastCapture = display
                            recent = result.summary
                            status = "텔레그램 전송 중"
                            send(photo, display, reason)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = "촬영 실패 · ${e.message ?: "카메라를 확인하세요"}"
                } finally {
                    if (autoRunning && reason == CaptureReason.AUTO) {
                        nextCaptureAt = SystemClock.elapsedRealtime() + captureIntervalMs
                    }
                    isSaving = false
                }
            }
        }
    }

    // 원격 촬영 요청 대기열
    val latestCapture by rememberUpdatedState(capturePhoto)

    LaunchedEffect(queuedLive, isSaving, receiverEnabled, snapshot, comparison) {
        if (!isSaving && receiverEnabled && queuedLive > 0 && snapshot == null && comparison == null) {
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
                latestCapture(CaptureReason.AUTO)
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


    snapshot?.let { snap ->
        SelectDisplay(snap, ledBox, dismiss = { snapshot = null; status = "설정 취소" }) { newBox ->
            if (newBox != null && newBox.displayRotation != activity.window.decorView.display?.rotation) {
                status = "방향이 바뀌었습니다. 다시 지정하세요."
            } else {
                ledBox = newBox
                capturePreferences.edit().putString("led_box_v1", newBox?.serialize()).apply()
                status = if (newBox == null) "표시창 해제 · 기본 촬영" else "저장 완료 · 비교 촬영으로 확인하세요"
                recent = ""
            }
            snapshot = null
        }
    }
    comparison?.let { CompareDisplay(it) { comparison = null } }

    val preview: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier.background(Color.Black)) {
            AndroidView(factory = { context ->
                PreviewView(context).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    controller = cameraController
                }
            }, modifier = Modifier.fillMaxSize())
            Text(if (ledBox == null) "기본 촬영" else "LED 자동 보정",
                color = if (ledBox == null) Color.White else Mint,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(10.dp).background(Ink.copy(alpha = .88f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
    val controls: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (autoRunning) {
                    if (isSaving) "촬영 중" else String.format(Locale.US, "다음 촬영  %02d:%02d",
                        remainingSeconds / 60, remainingSeconds % 60)
                } else "촬영 대기", color = if (autoRunning) Mint else Color.White,
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(enabled = !isSaving && !autoRunning, onClick = {
                    activity.startActivity(Intent(activity, TelegramSettingsActivity::class.java))
                }) { Text("텔레그램 설정") }
            }
            Text(status, color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 2)
            if (pendingNoticeCount > 0) Text("미발송 오류 알림 $pendingNoticeCount 건",
                color = Color(0xFFFFB077), style = MaterialTheme.typography.bodySmall)
            Text(if (recent.isEmpty()) "마지막 촬영 · $lastCapture" else "$lastCapture  ·  $recent",
                color = Muted, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f), enabled = !isSaving && !autoRunning,
                    contentPadding = PaddingValues(6.dp),
                    onClick = { capturePhoto(CaptureReason.SETUP) }) {
                    Text(if (ledBox == null) "표시창 지정" else "표시창 변경")
                }
                OutlinedButton(modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(6.dp),
                    enabled = ledBox != null && !isSaving && !autoRunning,
                    onClick = { capturePhoto(CaptureReason.COMPARE) }) { Text("비교 촬영") }
            }
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("간격 ${captureIntervalMinutes}분", color = Muted, style = MaterialTheme.typography.bodyMedium)
                Slider(value = captureIntervalMinutes.toFloat(), onValueChange = { value ->
                    val minutes = value.roundToInt().coerceIn(1, 60)
                    if (!autoRunning && captureIntervalMinutes != minutes) {
                        captureIntervalMinutes = minutes
                        capturePreferences.edit().putInt("capture_interval_minutes", minutes).apply()
                    }
                }, valueRange = 1f..60f, steps = 58, enabled = !autoRunning, modifier = Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f), enabled = !isSaving && !autoRunning,
                    contentPadding = PaddingValues(6.dp),
                    onClick = { capturePhoto(CaptureReason.MANUAL) }) { Text("촬영 후 전송") }
                Button(modifier = Modifier.weight(1f), enabled = autoRunning || !isSaving,
                    contentPadding = PaddingValues(6.dp), onClick = {
                        nextCaptureAt = 0L
                        remainingSeconds = 0
                        autoRunning = !autoRunning
                        status = if (autoRunning) "자동 촬영 시작" else "자동 촬영 중지"
                    }) { Text(if (autoRunning) "자동 중지" else "자동 시작") }
            }
            Text("자동 촬영 중에는 이 화면을 유지하세요.", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Ink).safeDrawingPadding()) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize()) {
                preview(Modifier.weight(1f).fillMaxHeight())
                controls(Modifier.width(minOf(370.dp, this@BoxWithConstraints.maxWidth * .52f)).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                preview(Modifier.weight(1f).fillMaxWidth())
                controls(Modifier.fillMaxWidth().heightIn(max = this@BoxWithConstraints.maxHeight * .62f))
            }
        }
    }
}
