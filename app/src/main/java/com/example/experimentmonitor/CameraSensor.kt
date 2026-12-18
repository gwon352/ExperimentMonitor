@file:androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
package com.example.experimentmonitor

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import androidx.camera.camera2.interop.*
import androidx.camera.core.*
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong

// Never attribute a repeating preview frame to a still shot. Use exact SENSOR_TIMESTAMP only.
internal class ShotResults : CameraCaptureSession.CaptureCallback() {
    private val frames = LinkedHashMap<Long,Reading>()
    override fun onCaptureCompleted(
        session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
    ) {
        val t = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
        if (t <= 0L) return
        val r = Reading(result[CaptureResult.SENSOR_SENSITIVITY],
            result[CaptureResult.SENSOR_EXPOSURE_TIME], "센서",
            result[CaptureResult.CONTROL_AE_MODE]?.let { it != CameraMetadata.CONTROL_AE_MODE_OFF })
        synchronized(frames) {
            frames[t] = r
            while (frames.size > 96) frames.remove(frames.keys.first())
        }
    }

    fun get(t:Long) = synchronized(frames) { frames.remove(t) }


}

internal class CameraSensor(
    context: Context, private val controller: MonitorCamera,
    private val results: ShotResults
) {
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private var hold: Camera2CameraControl? = null

    fun limits(): SensorLimits? = runCatching {
        val info = Camera2CameraInfo.from(controller.cameraInfo ?: return null)
        val caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?: return null
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) return null
        val iso = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: return null
        val times = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: return null
        SensorLimits(info.cameraId,iso.lower,iso.upper,times.lower,times.upper)
    }.getOrNull()

    private suspend fun accepted(future: ListenableFuture<*>, timeout: Long = 1800L): Boolean =
        withTimeoutOrNull(timeout) {
            suspendCancellableCoroutine<Boolean> { c ->
                future.addListener({
                    val ok = runCatching { future.get() }.isSuccess
                    if (c.isActive) c.resume(ok)
                }, mainExecutor)
            }
        } == true

    suspend fun meter(box: LedBox): String {
        val info = controller.cameraInfo ?: return "측광 대기"
        val camera = controller.cameraControl ?: return "측광 대기"
        val (x,y) = box.sensorCenter(info.getSensorRotationDegrees(box.displayRotation))
        val side = ((box.right-box.left+box.bottom-box.top)*.5f).coerceIn(.06f, .28f)
        val point = controller.meterPoint(x,y,side)
        val ae = FocusMeteringAction.FLAG_AE
        val af = FocusMeteringAction.FLAG_AF
        val interop = Camera2CameraInfo.from(info)
        val hasAe = (interop.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0)>0
        val hasAf = (interop.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0)>0
        val flags = (if (hasAe) ae else 0) or (if (hasAf) af else 0)
        if (flags == 0) return "영역 측광 미지원"
        val action = FocusMeteringAction.Builder(point,flags)
            .setAutoCancelDuration(45, TimeUnit.SECONDS).build()
        if (!info.isFocusMeteringSupported(action)) return "기본 측광"
        val future = camera.startFocusAndMetering(action)
        val complete = accepted(future, 2200L)
        val focused = complete && runCatching { future.get().isFocusSuccessful }.getOrDefault(false)
        delay(180)
        return listOfNotNull(if (hasAe) "영역 측광 요청" else null,
            if (!hasAf) null else if (focused) "초점 확인" else "초점 미확인").joinToString(" · ")
    }

    suspend fun cancelMeter() {
        try { controller.cameraControl?.let { accepted(it.cancelFocusAndMetering(), 850L) } }
        catch (e: CancellationException) { throw e } catch (_: Exception) { /* auto-cancel is armed */ }
    }

    suspend fun request(shot: Shutter): Boolean {
        val camera = controller.cameraControl ?: return false
        val c2 = Camera2CameraControl.from(camera)
        hold = c2 // set BEFORE submit, including cancellation while waiting on the future
        val opts = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, shot.iso)
            .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.ns)
            .setCaptureRequestOption(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
            .build()
        return accepted(c2.setCaptureRequestOptions(opts))
    }

    suspend fun restore(): Boolean {
        val old = hold ?: return true
        val current = controller.cameraControl?.let { Camera2CameraControl.from(it) }
        if (current != null && current !== old) {
            runCatching { old.clearCaptureRequestOptions() }
        }
        if (!accepted((current ?: old).clearCaptureRequestOptions())) return false
        hold = null
        return true
    }

    // LED stills are JPEG buffers. Keep original encoded pixels; never transcode the full shot.
    suspend fun take(file: File): Reading {
        val stamp = withTimeoutOrNull(9000L) {
            suspendCancellableCoroutine<Long> { c ->
                controller.takePicture(Dispatchers.IO.asExecutor(), object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            if (!c.isActive) return
                            check(image.format == ImageFormat.JPEG) { "JPEG 형식 미지원" }
                            val buffer = image.planes[0].buffer
                            val stamp = image.imageInfo.timestamp
                            val rotation = image.imageInfo.rotationDegrees
                            file.outputStream().channel.use { channel ->
                                while (buffer.hasRemaining()) channel.write(buffer)
                            }
                            val exif = ExifInterface(file)
                            if (!exif.isFlipped && exif.rotationDegrees != rotation) {
                                exif.resetOrientation()
                                exif.rotate(rotation)
                                exif.saveAttributes()
                            }
                            if (c.isActive) c.resume(stamp) else file.delete()
                        } catch (e: Exception) {
                            file.delete()
                            if (c.isActive) c.resumeWithException(e)
                        } finally { image.close() }
                    }
                    override fun onError(exception:ImageCaptureException) {
                        if (c.isActive) c.resumeWithException(exception)
                    }
                })
            }
        } ?: throw IOException("촬영 시간 초과")
        var hit = results.get(stamp)
        if (hit == null) { delay(80); hit = results.get(stamp) }
        val recorded = hit
        if (recorded?.iso != null && recorded.ns != null) return recorded
        return fromExif(file, recorded)
    }

    suspend fun fromExif(file:File,recorded:Reading?=null):Reading {
        return withContext(Dispatchers.IO) {
            val x = try { ExifInterface(file) } catch (_:IOException) {
                return@withContext recorded ?: Reading()
            }
            val iso = x.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,0).takeIf { it>0 }
            val ns = x.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME,0.0)
                .takeIf { it.isFinite() && it > 0 }?.let { (it*1e9).roundToLong() }
            val source = if (recorded?.iso != null || recorded?.ns != null) "센서/EXIF" else "EXIF"
            Reading(recorded?.iso ?: iso, recorded?.ns ?: ns, source, recorded?.autoExposure)
        }
    }
}
