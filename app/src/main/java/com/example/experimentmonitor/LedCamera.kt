package com.example.experimentmonitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.CameraControl
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.LifecycleCameraController
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

internal data class Snapshot(val bitmap: Bitmap, val rotation: Int)
internal data class LedSample(val label: String, val crop: Bitmap, val metrics: LedMetrics)
internal data class LedResult(
    val summary: String,
    val samples: List<LedSample> = emptyList(),
    val selected: Int = 0
)

internal class LedCamera(
    private val context: Context,
    private val controller: LifecycleCameraController,
    private val rotation: () -> Int
) {
    private val executor = ContextCompat.getMainExecutor(context)

    private val exposure = ExposureSequence()
    private suspend fun resetIfNeeded() {
        exposure.recover { index ->
            val control = controller.cameraControl ?: throw IOException("카메라 준비 중")
            setExposure(control, index)
        }
    }

    private suspend fun prepareRegion() {
        val zoom = controller.zoomState.value?.zoomRatio ?: 1f
        if (kotlin.math.abs(zoom - 1f) < 0.001f) return
        val ready = withTimeoutOrNull(2000L) {
            val future = controller.setZoomRatio(1f)
            suspendCancellableCoroutine<Boolean> { c ->
                future.addListener({
                    if (c.isActive) c.resume(runCatching { future.get() }.isSuccess)
                }, executor)
            }
        }
        check(ready == true) { "1배 줌으로 변경한 뒤 다시 지정하세요" }
        delay(200L)
    }

    private suspend fun take(file: File) {
        val done = withTimeoutOrNull(9000L) {
            suspendCancellableCoroutine<Unit> { c ->
                controller.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(),
                    executor, object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                            if (c.isActive) c.resume(Unit) else file.delete()
                        }
                        override fun onError(exception: ImageCaptureException) {
                            file.delete()
                            if (c.isActive) c.resumeWithException(exception)
                        }
                    })
            }
            true
        }
        if (done != true) throw IOException("촬영 시간 초과")
    }

    private suspend fun setExposure(control: CameraControl, index: Int): Boolean {
        return try {
            withTimeoutOrNull(1800L) {
                val future = control.setExposureCompensationIndex(index)
                suspendCancellableCoroutine<Boolean> { c ->
                    future.addListener({
                        if (c.isActive) c.resume(runCatching { future.get() == index }.getOrDefault(false))
                    }, executor)
                }
            } == true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    // Both setup and scoring use identical EXIF-corrected, downsampled JPEG coordinates.
    private fun upright(file: File): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "사진을 열 수 없습니다" }
        options.inJustDecodeBounds = false
        // Android permits an unset (zero) inSampleSize. Always compute our own positive value.
        options.inSampleSize = LedPolicy.decodeSampleSize(options.outWidth, options.outHeight)
        val src = requireNotNull(BitmapFactory.decodeFile(file.path, options))
        val exif = ExifInterface(file)
        if (exif.rotationDegrees == 0 && !exif.isFlipped) return src
        val matrix = Matrix().apply {
            if (exif.isFlipped) postScale(-1f, 1f)
            postRotate(exif.rotationDegrees.toFloat())
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true).also {
            if (it !== src) src.recycle()
        }
    }

    suspend fun setup(): Snapshot {
        resetIfNeeded()
        prepareRegion()
        val file = File.createTempFile("roi-", ".jpg", context.cacheDir)
        val r = rotation()
        try {
            take(file)
            check(rotation() == r) { "화면 방향이 바뀌었습니다. 다시 지정하세요." }
            return Snapshot(withContext(Dispatchers.Default) { upright(file) }, r)
        } finally { file.delete() }
    }

    private suspend fun inspect(file: File, box: LedBox, label: String): LedSample? {
        val r = rotation()
        return withContext(Dispatchers.Default) {
            val image = upright(file)
            try {
                val w = image.width
                val h = image.height
                if (!box.matches(w, h, r)) return@withContext null
                val x = (box.left * w).roundToInt()
                val y = (box.top * h).roundToInt()
                val cw = (box.right * w).roundToInt() - x
                val ch = (box.bottom * h).roundToInt() - y
                if (cw < 24 || ch < 12) return@withContext null
                val local = Bitmap.createBitmap(image, x, y, cw, ch)
                val scale = minOf(1f, 720f / maxOf(cw, ch))
                val thumb = Bitmap.createScaledBitmap(local, (cw * scale).roundToInt().coerceAtLeast(2),
                    (ch * scale).roundToInt().coerceAtLeast(2), true)
                if (local !== thumb && local !== image) local.recycle()
                val pixels = IntArray(thumb.width * thumb.height)
                thumb.getPixels(pixels, 0, thumb.width, 0, 0, thumb.width, thumb.height)
                LedSample(label, thumb, LedPolicy.measure(pixels, thumb.width))
            } finally {
                // A full-size selection can alias the source. Preserve it only in that case.
                if (maxOf(image.width, image.height) > 720) image.recycle()
            }
        }
    }

    // Only normal captures are committed to filesDir. Setup and comparison never call Telegram.
    suspend fun capture(box: LedBox?, output: File?, compare: Boolean = false): LedResult {
        resetIfNeeded()
        require(compare == (output == null))
        if (box == null) {
            // Preserve the original V2 one-shot CameraX path. No decode or secondary capture.
            val target = requireNotNull(output)
            check(target.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
            take(target)
            return LedResult("기본 촬영")
        }
        val work = File(context.cacheDir, "led-" + java.util.UUID.randomUUID())
        check(work.mkdir()) { "임시 폴더 생성 실패" }
        val first = File(work, "original.jpg")
        try {
            take(first)
            currentCoroutineContext().ensureActive()
            val files = mutableListOf(first)
            val result = try {
                evaluate(box, compare, files)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { LedResult("분석 실패 · 기본 사진 사용") }
            currentCoroutineContext().ensureActive()
            if (output != null) withContext(Dispatchers.IO) {
                check(output.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                Files.move(files[result.selected].toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return result
        } finally { work.deleteRecursively() }
    }

    private suspend fun evaluate(box: LedBox, compare: Boolean, files: MutableList<File>): LedResult {
        if (kotlin.math.abs((controller.zoomState.value?.zoomRatio ?: 1f) - 1f) >= 0.001f) {
            return LedResult("줌 변경 · 기본 사진 사용 · 표시창을 다시 지정하세요")
        }
        val baseline = inspect(files.first(), box, "기본")
            ?: return LedResult("화면 방향 또는 크기 변경 · 표시창을 다시 지정하세요")
        val samples = mutableListOf(baseline)
        if (!compare && !baseline.metrics.needsBracket) {
            return LedResult(if (baseline.metrics.plausible) "기본 사진 유지" else "녹색 신호 불확실 · 기본 사진")
        }
        val control = controller.cameraControl ?: return LedResult("카메라 준비 중 · 기본 사진", samples)
        val state = controller.cameraInfo?.exposureState
        if (state == null || !state.isExposureCompensationSupported) {
            return LedResult("이 카메라는 노출 보정을 지원하지 않습니다", samples)
        }
        val base = state.exposureCompensationIndex
        val step = state.exposureCompensationStep.toDouble()
        val targets = LedPolicy.steps(base, state.exposureCompensationRange.lower, step)
        if (targets.isEmpty()) return LedResult("노출을 더 낮출 수 없습니다", samples)
        val restored = exposure.run(
            base, targets,
            sameOrientation = { rotation() == box.displayRotation },
            apply = { index -> setExposure(control, index) }
        ) { index ->
            delay(240L)
            if (rotation() != box.displayRotation) return@run
            val candidate = File(files.first().parentFile, "candidate-$index.jpg")
            take(candidate)
            if (candidate.length() > 10L * 1024 * 1024) return@run
            val label = String.format(Locale.US, "%+.1f EV", (index - base) * step)
            val sample = inspect(candidate, box, label) ?: return@run
            samples.add(sample)
            files.add(candidate)
        }
        val pick = if (rotation() == box.displayRotation && baseline.metrics.needsBracket) {
            LedPolicy.choose(samples.map { it.metrics })
        } else 0
        val note = when {
            !restored -> "노출 복원 확인 필요 · 앱을 다시 여세요"
            rotation() != box.displayRotation -> "촬영 중 방향 변경 · 기본 사진"
            samples.size == 1 -> "노출 비교 실패 · 기본 사진"
            !baseline.metrics.needsBracket -> "자동 촬영 시 추가 노출 생략 · 기본 사진"
            !samples[pick].metrics.plausible -> "판독 불확실 · 기본 사진"
            else -> "${samples.size}장 비교 · ${samples[pick].label} 선택"
        }
        return LedResult(note, if (compare) samples else emptyList(), pick)
    }
}
