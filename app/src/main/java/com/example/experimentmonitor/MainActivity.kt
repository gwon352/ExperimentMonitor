
package com.example.experimentmonitor

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.Intent

// 테스트: 1분 간격
private const val CAPTURE_INTERVAL_MS = 30 * 60 * 1000L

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

    var status by remember {
        mutableStateOf("촬영 준비 완료")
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
            if (event == Lifecycle.Event.ON_PAUSE) {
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
    val capturePhoto: () -> Unit = {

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
                                        photoFile
                                    )
                                    status = "텔레그램 전송 성공: ${photoFile.name}"
                                } catch (e: Exception) {
                                    status = "사진 저장됨 / 텔레그램 전송 실패"
                                }
                            }

                            if (autoRunning) {
                                nextCaptureAt =
                                    SystemClock.elapsedRealtime() +
                                            CAPTURE_INTERVAL_MS
                            }
                        }

                        override fun onError(
                            exception: ImageCaptureException
                        ) {
                            isSaving = false
                            status = "촬영 오류: ${exception.message}"

                            if (autoRunning) {
                                nextCaptureAt =
                                    SystemClock.elapsedRealtime() +
                                            CAPTURE_INTERVAL_MS
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                isSaving = false
                status = "촬영 실패: ${e.message}"

                if (autoRunning) {
                    nextCaptureAt =
                        SystemClock.elapsedRealtime() +
                                CAPTURE_INTERVAL_MS
                }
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
                capturePhoto()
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

        Spacer(Modifier.height(10.dp))

        // 수동 촬영 및 자동 촬영 버튼
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { capturePhoto() },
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
