package dev.tendies.android.wallpaper

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.service.wallpaper.WallpaperService
import android.view.Choreographer
import android.view.SurfaceHolder
import dev.tendies.android.caml.CamlRenderer
import dev.tendies.android.caml.PosterState
import dev.tendies.android.caml.TendiesRepository

class TendiesWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = TendiesEngine()

    inner class TendiesEngine : Engine() {
        private val repo = TendiesRepository(applicationContext)
        private val renderer = CamlRenderer()
        private val choreographer = Choreographer.getInstance()
        private var visible = false
        private var hasPackage = false
        private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B0B0B8")
            textAlign = Paint.Align.CENTER
            textSize = 42f
        }

        private val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!visible) return
                drawFrame()
                choreographer.postFrameCallback(this)
            }
        }

        private val systemReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> renderer.setState(PosterState.SLEEP, animate = false)
                    Intent.ACTION_SCREEN_ON -> {
                        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        val target = if (km?.isKeyguardLocked == true) PosterState.LOCKED else PosterState.UNLOCK
                        renderer.setState(target, animate = true)
                    }
                    Intent.ACTION_USER_PRESENT -> renderer.setState(PosterState.UNLOCK, animate = true)
                    TendiesRepository.ACTION_RELOAD -> loadActivePackage()
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            loadActivePackage()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(TendiesRepository.ACTION_RELOAD)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(systemReceiver, filter)
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val target = if (km?.isKeyguardLocked == true) PosterState.LOCKED else PosterState.UNLOCK
                if (renderer.getState() != target) {
                    renderer.setState(target, animate = true)
                }
                choreographer.removeFrameCallback(frameCallback)
                choreographer.postFrameCallback(frameCallback)
            } else {
                choreographer.removeFrameCallback(frameCallback)
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            drawFrame()
        }

        override fun onDestroy() {
            choreographer.removeFrameCallback(frameCallback)
            runCatching { unregisterReceiver(systemReceiver) }
            renderer.release()
            super.onDestroy()
        }

        private fun loadActivePackage() {
            val pkg = repo.getActivePackage()
            hasPackage = pkg != null
            renderer.setPackage(pkg)
            if (visible) drawFrame()
        }

        private fun drawFrame() {
            val holder = surfaceHolder ?: return
            var canvas: Canvas? = null
            try {
                canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    holder.lockHardwareCanvas()
                } else {
                    holder.lockCanvas()
                }
                if (canvas != null) {
                    if (hasPackage) {
                        renderer.stepAndDraw(canvas, canvas.width, canvas.height)
                    } else {
                        canvas.drawColor(0xFF0E0E10.toInt())
                        canvas.drawText("Import a .tendies file in Tendies", canvas.width / 2f, canvas.height / 2f, emptyPaint)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (canvas != null) {
                    runCatching { holder.unlockCanvasAndPost(canvas) }
                }
            }
        }
    }
}
