@file:androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
package com.example.experimentmonitor

import android.hardware.display.DisplayManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.activity.ComponentActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor

/** Bind the two use cases to the same rear camera, with a timestamped Camera2 observer. */
internal class MonitorCamera(private val owner: ComponentActivity, results: ShotResults) {
    private val main = ContextCompat.getMainExecutor(owner)
    private val displays=owner.getSystemService(DisplayManager::class.java)
    private var provider:ProcessCameraProvider? = null
    private var camera:Camera? = null
    private var bound=false
    private var token=0
    private val preview=Preview.Builder().build()
    private val capture=ImageCapture.Builder().apply {
        setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        Camera2Interop.Extender(this).setSessionCaptureCallback(results)
    }.build()
    val cameraControl get() = camera?.cameraControl
    val cameraInfo get() = camera?.cameraInfo
    val zoomRatio get() = cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
    var gesturesEnabled=true
    fun setZoomRatio(ratio:Float) = checkNotNull(cameraControl) { "카메라 준비 중" }.setZoomRatio(ratio)
    fun meterPoint(x:Float, y:Float, size:Float) =
        SurfaceOrientedMeteringPointFactory(1f,1f,capture).createPoint(x,y,size)

    private fun updateRotation() {
        val target=owner.window.decorView.display?.rotation ?: return
        if(capture.targetRotation!=target)capture.targetRotation=target
        if(preview.targetRotation!=target)preview.targetRotation=target
    }

    private val listener=object:DisplayManager.DisplayListener {
        override fun onDisplayChanged(id:Int) { if(bound)updateRotation() }
        override fun onDisplayAdded(id:Int) {}
        override fun onDisplayRemoved(id:Int) {}
    }

    fun bind(onReady:()->Unit, onFailure:(String)->Unit) {
        val ticket=++token
        val future=ProcessCameraProvider.getInstance(owner)
        future.addListener({
            if(ticket!=token || owner.isDestroyed)return@addListener
            try {
                val p=future.get()
                provider=p
                updateRotation()
                camera=p.bindToLifecycle(owner,CameraSelector.DEFAULT_BACK_CAMERA,preview,capture)
                bound=true
                displays.registerDisplayListener(listener,null)
                onReady()
            } catch(e:Exception) { onFailure(e.message ?: "후면 카메라를 확인하세요") }
        },main)
    }

    fun unbind() {
        ++token
        if(bound) {
            displays.unregisterDisplayListener(listener)
            provider?.unbind(preview,capture)
        }
        bound=false
        camera=null
    }

    fun show(view:PreviewView) {
        preview.setSurfaceProvider(view.surfaceProvider)
        val scale=ScaleGestureDetector(owner,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector:ScaleGestureDetector):Boolean {
                val zoom=cameraInfo?.zoomState?.value ?: return false
                if(gesturesEnabled)setZoomRatio((zoom.zoomRatio*detector.scaleFactor)
                    .coerceIn(zoom.minZoomRatio,zoom.maxZoomRatio))
                return true
            }
        })
        var clicked=false
        val tap=GestureDetector(owner,object:GestureDetector.SimpleOnGestureListener(){
            override fun onDown(e:MotionEvent)=true
            override fun onSingleTapUp(e:MotionEvent):Boolean {
                if(gesturesEnabled) {
                    val point=view.meteringPointFactory.createPoint(e.x,e.y)
                    cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                }
                clicked=true
                return true
            }
        })
        view.setOnTouchListener { target,e ->
            clicked=false
            scale.onTouchEvent(e)
            tap.onTouchEvent(e)
            if(clicked)target.performClick()
            true
        }
    }

    fun takePicture(opts:ImageCapture.OutputFileOptions, executor:Executor,
                    callback:ImageCapture.OnImageSavedCallback) {
        check(bound) { "카메라 준비 중" }
        updateRotation()
        capture.takePicture(opts,executor,callback)
    }

    fun takePicture(executor:Executor,callback:ImageCapture.OnImageCapturedCallback) {
        check(bound) { "카메라 준비 중" }
        updateRotation()
        capture.takePicture(executor,callback)
    }
}
