package com.example.experimentmonitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.BitmapRegionDecoder
import android.graphics.RectF
import android.graphics.Rect
import android.os.SystemClock
import kotlinx.coroutines.NonCancellable
import androidx.camera.core.CameraControl
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
internal data class LedSample(
    val label:String, val crop:Bitmap, val metrics:LedMetrics,
    val reading:Reading, val requested:Shutter? = null, val reason:String = ""
) {
    val verify get() = when {
        requested == null -> ""
        reading.matches(requested) == false -> " · 요청과 다름"
        reading.matches(requested) == null -> " · 적용 미확인"
        else -> " · 적용 확인"
    }
    val stats get() = String.format(Locale.KOREA,
        "획 포화 %.1f%% · 빈 공간 %d · 점 후보 %s · 점수 %.1f", metrics.shape.clippedRatio*100,
        metrics.shape.holes, if(metrics.shape.dot) "있음" else "없음",metrics.score) +
        "\n획 밝기 ${metrics.shape.level}/255" + if(reason.isBlank()) "" else " · $reason"
}

internal data class LedResult(
    val summary: String, val samples: List<LedSample> = emptyList(), val selected: Int = 0,
    val detail: File? = null, val diagnostic: String = ""
)
internal class LedCamera(
    private val context: Context,
    private val controller: MonitorCamera,
    results: ShotResults,
    private val rotation: () -> Int
) {
    private val sensor = CameraSensor(context, controller, results)
    private val prefs = context.getSharedPreferences("capture_settings", Context.MODE_PRIVATE)
    private val manual = ExposureSequence()
    fun limits() = sensor.limits()

    private val executor = ContextCompat.getMainExecutor(context)

    private val exposure = ExposureSequence()
    private suspend fun resetIfNeeded() {
        manual.recover { sensor.restore() }
        exposure.recover { index ->
            val control = controller.cameraControl ?: throw IOException("카메라 준비 중")
            setExposure(control, index)
        }
    }

    private suspend fun prepareRegion() {
        val zoom = controller.zoomRatio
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

    // Decode only the ROI, at original sensor resolution for small digits. Map EXIF first.
    @Suppress("DEPRECATION")
    private fun crop(file: File, box: LedBox, rotation: Int): Bitmap? {
        val exif = ExifInterface(file)
        if (exif.isFlipped) return null // rear camera only
        val decoder = BitmapRegionDecoder.newInstance(file.path, false) ?: return null
        try {
            val w=decoder.width; val h=decoder.height
            val m=Matrix().apply { setRotate(exif.rotationDegrees.toFloat()) }
            val full=RectF(0f,0f,w.toFloat(),h.toFloat())
            m.mapRect(full)
            if (!box.matches(full.width().roundToInt(),full.height().roundToInt(),rotation)) return null
            m.postTranslate(-full.left,-full.top)
            val inverse = Matrix()
            if(!m.invert(inverse))return null
            val region=RectF(box.left*full.width(),box.top*full.height(),
                box.right*full.width(),box.bottom*full.height())
            inverse.mapRect(region)
            val rect = Rect()
            region.roundOut(rect)
            if(!rect.intersect(0,0,w,h) || minOf(rect.width(),rect.height())<12)return null
            val opt=BitmapFactory.Options().apply {
                inSampleSize=1
                while(maxOf(rect.width(),rect.height()) > 1440*inSampleSize)inSampleSize*=2
            }
            val raw=decoder.decodeRegion(rect,opt) ?: return null
            val scale=minOf(1f,720f/maxOf(raw.width,raw.height))
            val transform=Matrix().apply {
                postRotate(exif.rotationDegrees.toFloat())
                postScale(scale,scale)
            }
            val thumb=Bitmap.createBitmap(raw,0,0,raw.width,raw.height,transform,true)
            if(thumb!==raw)raw.recycle()
            return thumb
        } finally { decoder.recycle() }
    }

    private suspend fun inspect(file:File, box:LedBox, label:String, reading:Reading,
        request:Shutter?=null): LedSample? {
        val r = rotation()
        return withContext(Dispatchers.Default) {
            val bitmap = crop(file,box,r) ?: return@withContext null
            if (bitmap.width<24 || bitmap.height<12) return@withContext null
            val px=IntArray(bitmap.width*bitmap.height)
            bitmap.getPixels(px,0,bitmap.width,0,0,bitmap.width,bitmap.height)
            LedSample(label, bitmap, LedPolicy.measure(px,bitmap.width),reading,request)
        }
    }

    // The saved detail is intentionally separate from filesDir/photos (recent full photo).
    private fun writeDetail(photo: File, sample: LedSample): File {
        val dir=File(context.filesDir,"led_details")
        check(dir.isDirectory || dir.mkdirs())
        val out=File(dir,photo.nameWithoutExtension+"_LED.jpg")
        val crop=sample.crop
        val factor=(960f/maxOf(crop.width,crop.height)).coerceIn(1f,6f)
        val large=Bitmap.createScaledBitmap(crop,(crop.width*factor).roundToInt(),
            (crop.height*factor).roundToInt(),true)
        try {
            out.outputStream().use { check(large.compress(Bitmap.CompressFormat.JPEG,97,it)) }
            return out
        } catch(e:Exception) { out.delete(); throw e }
        finally { if(large!==crop)large.recycle() }
    }

    // Clean up manual control before the next shot, including after pause or cancellation.
    suspend fun capture(box:LedBox?, output:File?, settings:LedSettings, compare:Boolean=false,
        progress:(String)->Unit = {}): LedResult {
        resetIfNeeded()
        require(compare==(output==null))
        if (box==null) {
            val target=requireNotNull(output)
            check(target.parentFile?.let { it.isDirectory||it.mkdirs() }==true)
            take(target)
            return LedResult("기본 촬영")
        }
        val work=File(context.cacheDir,"led-"+java.util.UUID.randomUUID())
        check(work.mkdir())
        val first=File(work,"original.jpg")
        val files=mutableListOf(first)
        var metering="기본 측광"
        val validFraming = box.displayRotation==rotation() &&
            kotlin.math.abs((controller.zoomRatio)-1f)<.001f
        try {
            if (validFraming) {
                progress("표시창 측광 및 초점 확인 중")
                metering=try { sensor.meter(box) }
                catch(e:CancellationException){throw e}
                catch(_:Exception){"기본 측광"}
            }
            progress("기본 사진 촬영 중")
            var fileMode=false
            val firstData = try { sensor.take(first) }
            catch (e:CancellationException){ throw e }
            catch (_:Exception) {
                // Keep the CameraX file capture route if the in-memory JPEG path is unavailable.
                // A late callback from the timed-out capture must never delete its replacement.
                fileMode=true
                files[0]=File(work,"fallback.jpg")
                take(files.first())
                sensor.fromExif(files.first())
            }
            currentCoroutineContext().ensureActive()
            val result = try {
                if(!validFraming || rotation()!=box.displayRotation)
                    LedResult("구도 변경 · 기본 사진 사용 · 다시 지정하세요")
                else evaluate(box,compare,settings,files,firstData,fileMode,progress)
            } catch(e:CancellationException){throw e}
            catch(_:Exception){LedResult("분석 실패 · 기본 사진 사용")}
            currentCoroutineContext().ensureActive()
            val best=result.samples.getOrNull(result.selected)
            val diag=listOf(metering,result.diagnostic).filter { it.isNotBlank() }.joinToString(" · ")
            val trace=buildString {
                appendLine(context.getString(R.string.version_label))
                appendLine(result.summary)
                appendLine(diag)
                result.samples.forEachIndexed { i,s ->
                    appendLine(if(i==result.selected) "✓ "+s.label else s.label)
                    appendLine(s.reading.text+s.verify)
                    appendLine(s.stats)
                }
            }
            prefs.edit().putString("last_trace",""+java.text.SimpleDateFormat(
                "MM-dd HH:mm:ss",Locale.KOREA).format(java.util.Date())+
                (if(compare) "  비교 촬영\n" else "  일반 촬영\n")+trace).apply()
            if (output==null) return result.copy(diagnostic=diag)
            return withContext(Dispatchers.IO) {
                check(output.parentFile?.let { it.isDirectory||it.mkdirs() }==true)
                val extra=if(settings.pair && best!=null)
                    runCatching { writeDetail(output,best) }.getOrNull() else null
                // Full frame and detail must come from exactly the same exposure.
                val full=files[result.selected]
                try { Files.move(full.toPath(),output.toPath(),StandardCopyOption.REPLACE_EXISTING) }
                catch(e:Exception){ extra?.delete();throw e }
                val suffix=when {
                    extra!=null -> " · 선택 전체 + 확대"
                    settings.pair -> " · 확대 실패, 전체만 저장"
                    else -> ""
                }
                LedResult(result.summary+suffix,detail=extra,diagnostic=diag)
            }
        } finally {
            withContext(NonCancellable) {
                if(validFraming)sensor.cancelMeter()
                withContext(Dispatchers.IO){ work.deleteRecursively() }
            }
        }
    }

    private suspend fun evaluate(box:LedBox, compare:Boolean, settings:LedSettings,
        files:MutableList<File>, first:Reading, fileMode:Boolean, progress:(String)->Unit):LedResult {
        val base = inspect(files.first(),box,"기본",first)
            ?: return LedResult("방향 또는 크기 변경 · 표시창을 다시 지정하세요")
        val samples=mutableListOf(base)
        if (!compare && !base.metrics.needsBracket) {
            val note=if(base.metrics.clear) "기본 사진 유지" else "기본 사진 유지 · 판독 확인 필요"
            return LedResult(note,listOf(base.copy(reason="추가 촬영 생략")))
        }
        val limits=sensor.limits()
        val key="a2/${limits?.id}/${settings.iso}/${box.serialize()}"
        val last=if(prefs.getString("cached_key",null)==key)prefs.getLong("cached_ns",0L) else null
        val shots=settings.plan(limits,compare,last)
        val started=SystemClock.elapsedRealtime()
        var restored=true
        var mismatch=0
        val same={ rotation()==box.displayRotation }
        fun canContinue()=same() && SystemClock.elapsedRealtime()-started<32_000
        suspend fun candidate(label:String, requested:Shutter?=null) {
            delay(200)
            if(!canContinue())return
            val file=File(files.first().parentFile,"option-${java.util.UUID.randomUUID()}.jpg")
            val actual=if(fileMode) {
                take(file)
                sensor.fromExif(file)
            } else sensor.take(file)
            if (!same() || file.length()>10L*1024*1024) return
            val sample=inspect(file,box,label,actual,requested) ?: return
            samples+=sample; files+=file
            if(requested!=null && actual.matches(requested)==false)mismatch++
        }
        var mode=when {
            !settings.useManual -> "EV 모드"
            limits==null -> "수동 센서 미지원"
            else -> "수동 센서 지원"
        }
        if(shots.isNotEmpty()) {
            var attempts=0
            restored=manual.run(-1,shots.indices.toList(),{
                // On devices that ignore AE_OFF, reserve two candidate slots for EV recovery.
                canContinue() && (compare || mismatch<2 || mismatch<samples.size-1)
            },{ idx ->
                if(idx<0)sensor.restore() else {
                    attempts++
                    progress("노출 탐색 ${idx+1}/${shots.size} · ${shots[idx].label}")
                    sensor.request(shots[idx])
                }
            }) { idx -> candidate("요청 "+shots[idx].label,shots[idx]) }
            val failed=attempts-(samples.size-1)
            if (mismatch>0)mode+=" · 요청 불일치 ${mismatch}건"
            if (failed>0)mode+=" · 누락 ${failed}건"
        }
        val noManualShots = samples.size==1
        val ignored = mismatch>0 && mismatch==samples.size-1
        val control=controller.cameraControl
        val state=controller.cameraInfo?.exposureState
        // Only run EV after clearing manual overrides, and never append more than five options.
        if (restored && (noManualShots || ignored) && canContinue() && samples.size<6 &&
            control!=null && state!=null && state.isExposureCompensationSupported) {
            val baseIndex=state.exposureCompensationIndex
            val step=state.exposureCompensationStep.toDouble()
            val ev=LedPolicy.steps(baseIndex,state.exposureCompensationRange.lower,step).take(6-samples.size)
            if(ev.isNotEmpty())mode+=" · EV 보정"
            restored=exposure.run(baseIndex,ev,::canContinue,{ setExposure(control,it) }) { idx ->
                val name=String.format(Locale.US,"%+.1f EV",(idx-baseIndex)*step)
                progress("노출 비교 · $name")
                candidate(name)
            }
        }
        // The cache only sets capture order. Rank all available frames together, including
        // in normal, scheduled and /live captures, once the bracket has been started.
        val stable=same()
        val decision=if(stable) LedPolicy.select(samples.map { it.metrics })
            else LedDecision(0,samples.indices.map { if(it==0) "방향 변경 · 기본 보관" else "제외 · 방향 변경" })
        val pick=decision.index
        val ranked=samples.mapIndexed { i, sample -> sample.copy(reason=decision.reasons[i]) }
        val best=ranked[pick]
        val chosen=best.requested
        if(!compare && restored && chosen!=null && best.metrics.clear &&
            best.reading.matches(chosen)==true) {
            prefs.edit().putString("cached_key",key).putLong("cached_ns",chosen.ns).apply()
        }
        val message=when {
            !restored -> "노출 복원 미확인 · 다음 촬영 전 재시도"
            !stable -> "방향 변경 · 기본 사진 사용"
            samples.size==1 -> "기본 사진만 확보"
            else -> "${samples.size}장 비교 · ${best.label} 선택"
        } + (if(!best.metrics.clear)" · 판독 확인 필요" else "")
        if(compare && !base.metrics.needsBracket) mode+=" · 일반 촬영은 기본 사진만 사용"
        return LedResult(message,ranked,pick,diagnostic=mode)
    }
}
