package com.pdlayer.tendies.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import com.pdlayer.tendies.caml.CamlRenderer
import com.pdlayer.tendies.caml.PosterState
import com.pdlayer.tendies.caml.TendiesPackage
import com.pdlayer.tendies.caml.TiltSensorController

class TendiesPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val renderer = CamlRenderer()
    private val tiltController = TiltSensorController(context) { tx, ty -> renderer.setTilt(tx, ty) }
    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var hasPkg = false
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8E8E93")
        textAlign = Paint.Align.CENTER
        textSize = 36f
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            invalidate()
            choreographer.postFrameCallback(this)
        }
    }

    init {
        syncDarkMode()
    }

    fun setPackage(pkg: TendiesPackage?) {
        hasPkg = pkg != null
        renderer.setPackage(pkg)
        syncDarkMode()
        syncTiltSensor()
        invalidate()
    }

    fun setPosterState(state: PosterState, animate: Boolean = true) {
        renderer.setState(state, animate)
        invalidate()
    }

    fun setAnimSpeed(speed: Float) {
        renderer.setAnimSpeed(speed)
    }

    fun getFps(): Int = renderer.getFps()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startLoop() else stopLoop()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        syncDarkMode()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        tiltController.stop()
        renderer.release()
        super.onDetachedFromWindow()
    }

    private fun syncDarkMode() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        renderer.setDarkMode(dark)
    }

    private fun syncTiltSensor() {
        if (running && renderer.hasParallax()) {
            tiltController.start()
        } else {
            tiltController.stop()
        }
    }

    private fun startLoop() {
        if (running) return
        running = true
        syncTiltSensor()
        choreographer.removeFrameCallback(frameCallback)
        choreographer.postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        running = false
        syncTiltSensor()
        choreographer.removeFrameCallback(frameCallback)
    }

    override fun onDraw(canvas: Canvas) {
        if (hasPkg) {
            renderer.stepAndDraw(canvas, width, height, fitInside = true)
        } else {
            canvas.drawColor(0xFF16161A.toInt())
            canvas.drawText("Import .tendies to preview", width / 2f, height / 2f, hintPaint)
        }
    }
}
