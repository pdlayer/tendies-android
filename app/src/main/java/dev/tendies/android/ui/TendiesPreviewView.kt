package dev.tendies.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import dev.tendies.android.caml.CamlRenderer
import dev.tendies.android.caml.PosterState
import dev.tendies.android.caml.TendiesPackage

class TendiesPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val renderer = CamlRenderer()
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

    fun setPackage(pkg: TendiesPackage?) {
        hasPkg = pkg != null
        renderer.setPackage(pkg)
        invalidate()
    }

    fun setPosterState(state: PosterState, animate: Boolean = true) {
        renderer.setState(state, animate)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        choreographer.postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
        renderer.release()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (hasPkg) {
            renderer.stepAndDraw(canvas, width, height)
        } else {
            canvas.drawColor(0xFF16161A.toInt())
            canvas.drawText("Import .tendies to preview", width / 2f, height / 2f, hintPaint)
        }
    }
}
