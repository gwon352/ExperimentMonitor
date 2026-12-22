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

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.darkColorScheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle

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

    val shotResults = remember(activity) { ShotResults() }
    var exposureDialog by remember { mutableStateOf(false) }
    var settings by remember {
        mutableStateOf(LedSettings(
            iso = capturePreferences.getInt("led_iso",100),
            testSpeed = capturePreferences.getInt("led_speed",0),
            useManual = capturePreferences.getBoolean("led_manual",true),
            pair = capturePreferences.getBoolean("led_pair",false)
        ))
    }
    // CameraX 설정
    val cameraController = remember(activity) { MonitorCamera(activity,shotResults) }
    var cameraReady by remember { mutableStateOf(false) }

    // Save one region independently from Telegram and the V2 interval.
    var ledBox by remember {
        mutableStateOf(LedBox.parse(capturePreferences.getString("led_box_v2", null)))
    }
    var snapshot by remember { mutableStateOf<Snapshot?>(null) }
    var comparison by remember { mutableStateOf<LedResult?>(null) }
    var captureJob by remember { mutableStateOf<Job?>(null) }
    var ledNote by remember { mutableStateOf("") }
    val ledCamera = remember(cameraController) {
        LedCamera(activity.applicationContext, cameraController, shotResults) {
            activity.window.decorView.display?.rotation ?: 0
        }
    }
    // Keep the original V2 pinch gesture in normal mode. With ROI the same 1x framing
    // must survive a camera restart. No zoom gestures while selecting the area.
    SideEffect {
        cameraController.gesturesEnabled = ledBox == null && snapshot == null && !isSaving
    }

    // 카메라 생명주기 연결
    DisposableEffect(cameraController) {
        try {
            cameraController.bind(onReady = { cameraReady = true },
                onFailure = { status="카메라 오류 · $it" })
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

    // The optional detail gets the same V2 retry & failure handling as the full photo.
    fun send(full: File, detail: File?, displayTime: String, reason: CaptureReason, wasRunning: Boolean) {
        val telegram = activity.getSharedPreferences("telegram_settings", Context.MODE_PRIVATE)
        if (telegram.getString("chat_id", null).isNullOrBlank()) {
            status = "기기에만 저장됨 · 텔레그램 설정을 완료하세요"
            return
        }
        sendScope.launch {
            val photos = listOfNotNull(full,detail)
            var failures=0
            var recordFailed=false
            for (photo in photos) {
                try {
                    TelegramPhotoSender.sendLatestPhoto(activity, photo, onStatus = { status = it })
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failures++
                    try {
                        pendingNoticeCount = FailureNoticeManager.recordFailure(
                            activity.applicationContext, photo, displayTime, reason.name, wasRunning
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) { recordFailed=true }
                }
            }
            status = when {
                recordFailed -> "일부 전송 및 실패 기록 저장 실패"
                failures>0 -> "사진 ${failures}장 전송 실패 · 오류 알림 보관"
                else -> "텔레그램 ${photos.size}장 전송 완료"
            }
        }
    }

    // This lock covers the entire exposure sequence. Telegram sends do not block the camera.
    val capturePhoto: (CaptureReason) -> Unit = { reason ->
        if (!isSaving && receiverEnabled) {
            isSaving = true
            val savedBox = ledBox
            val wasRunning = autoRunning
            status = when (reason) {
                CaptureReason.SETUP -> "표시창 설정용 사진 촬영 중"
                CaptureReason.COMPARE -> "노출별 사진 비교 중"
                else -> if (savedBox != null) "LED 표시창 확인 중" else "사진 촬영 중..."
            }
            captureJob = sendScope.launch {
                try {
                    when (reason) {
                        CaptureReason.SETUP -> {
                            snapshot = ledCamera.setup()
                            status = "표시창을 지정하세요"
                        }
                        CaptureReason.COMPARE -> {
                            val result = ledCamera.capture(requireNotNull(savedBox), null, settings, true) { status = it }
                            comparison = result
                            status = result.summary
                        }
                        else -> {
                            val now = Date()
                            val time = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
                            val display = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(now)
                            val photo = File(activity.filesDir, "photos/IMG_$time.jpg")
                            val result = ledCamera.capture(savedBox, photo, settings) { status = it }
                            currentCoroutineContext().ensureActive()
                            lastCapture = display
                            ledNote = if (savedBox == null) "" else result.summary
                            status = "저장 완료, 텔레그램 전송 중..."
                            send(photo, result.detail, display, reason, wasRunning)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = "촬영 실패: ${e.message ?: "카메라를 확인하세요"}"
                } finally {
                    nextCaptureAt = reason.deadlineAfter(nextCaptureAt, autoRunning,
                        SystemClock.elapsedRealtime(), captureIntervalMs)
                    isSaving = false
                }
            }
        }
    }

    // 원격 촬영 요청 대기열
    val latestCapture by rememberUpdatedState(capturePhoto)

    LaunchedEffect(queuedLive, isSaving, receiverEnabled) {
        if (receiverEnabled && !isSaving && queuedLive > 0) {
            queuedLive--
            latestCapture(CaptureReason.LIVE)
        }
    }

    // 텔레그램 원격 명령 수신
    var receiverWarning by remember { mutableStateOf<String?>(null) }
    // 빠르게 화면을 나갔다가 돌아와도 매번 저장된 토큰을 다시 확인한다.
    LaunchedEffect(activity) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            receiverWarning = null
            try {
                telegramReceiver.listen(
                    onUnavailable = { receiverWarning = it },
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


    MaterialTheme(colorScheme = darkColorScheme(primary = Mint, onPrimary = Ink, background = Ink)) {
        if (exposureDialog) {
            val limits=remember(cameraController,cameraReady) { ledCamera.limits() }
            ExposureDialog(
                settings, limits, capturePreferences.getString("last_trace",null),
                dismiss = { exposureDialog=false }
            ) { updated ->
                capturePreferences.edit()
                    .putInt("led_iso",updated.iso)
                    .putInt("led_speed",updated.testSpeed)
                    .putBoolean("led_manual",updated.useManual)
                    .putBoolean("led_pair",updated.pair).apply()
                settings=updated
                exposureDialog=false
            }
        }
        snapshot?.let { snap ->
            SelectDisplay(snap, ledBox, dismiss = { snapshot = null; status = "설정 취소" }) { box ->
                if (box != null && box.displayRotation != activity.window.decorView.display?.rotation) {
                    status = "방향이 바뀌었습니다. 다시 지정하세요."
                } else {
                    ledBox = box
                    capturePreferences.edit().putString("led_box_v2", box?.serialize()).remove("cached_key").remove("cached_ns").apply()
                    ledNote = ""
                    status = if (box == null) "표시창 해제 · 기본 촬영" else "표시창 저장 완료 · 비교 촬영으로 확인하세요"
                }
                snapshot = null
            }
        }
        comparison?.let { CompareDisplay(it) { comparison = null } }
    }

    val preview: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("EM ${stringResource(R.string.version_label)}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(10.dp))
                Text(if (ledBox == null) "기본" else if (settings.useManual) "LED 자동 · ISO ${settings.iso}" else "LED · EV", color = if (ledBox == null) Color.LightGray else Mint,
                    style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.height(6.dp))
            AndroidView(
                factory = { context ->
                    PreviewView(context).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        cameraController.show(this)
                    }
                }, modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }

    val controls: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = status,
                color = Color.White,
                maxLines = 2,
                style = MaterialTheme.typography.bodySmall
            )

            if (ledNote.isNotEmpty()) {
                Text(ledNote, color = Mint, style = MaterialTheme.typography.bodySmall)
            }

            receiverWarning?.let {
                Text(it, color = Color.Yellow, style = MaterialTheme.typography.bodySmall)
            }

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
                    enabled = cameraReady && !isSaving && !autoRunning,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("수동 촬영")
                }

                Button(
                    enabled = autoRunning || (cameraReady && !isSaving),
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

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    enabled = cameraReady && !isSaving && !autoRunning,
                    onClick = { capturePhoto(CaptureReason.SETUP) },
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(3.dp)
                ) { Text(if (ledBox == null) "표시창 지정" else "표시창 변경", color = Mint) }
                OutlinedButton(
                    enabled = cameraReady && ledBox != null && !isSaving && !autoRunning,
                    onClick = { capturePhoto(CaptureReason.COMPARE) },
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(3.dp)
                ) { Text("비교 촬영", color = if (ledBox == null || isSaving || autoRunning) Color.Gray else Mint) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    enabled = !isSaving && !autoRunning,
                    onClick = { exposureDialog=true },
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(3.dp)
                ) { Text("노출 설정", color = Color.LightGray) }
                OutlinedButton(
                    enabled = !isSaving && !autoRunning,
                    onClick = {
                        activity.startActivity(Intent(activity, TelegramSettingsActivity::class.java))
                    },
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(3.dp)
                ) { Text("텔레그램 설정", color = Color.LightGray) }
            }
        }
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color(0xFF111111)).safeDrawingPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        val panelWidth = minOf(maxWidth * .52f, 380.dp)
        val panelHeight = maxHeight * .60f
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                preview(Modifier.weight(1f).fillMaxHeight())
                controls(Modifier.width(panelWidth).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                preview(Modifier.weight(1f).fillMaxWidth())
                controls(Modifier.fillMaxWidth().heightIn(max = panelHeight))
            }
        }
    }
}
