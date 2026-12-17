package com.pdlayer.tendies.wallpaper

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceHolder
import com.pdlayer.tendies.caml.CamlRenderer
import com.pdlayer.tendies.caml.PosterState
import com.pdlayer.tendies.caml.SharedFrameCache
import com.pdlayer.tendies.caml.TendiesRepository
import com.pdlayer.tendies.caml.TiltSensorController

class TendiesWallpaperService : WallpaperService() {

    private val activeEngines = mutableSetOf<TendiesEngine>()

    override fun onCreateEngine(): Engine = TendiesEngine().also { activeEngines.add(it) }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        activeEngines.forEach { it.onDarkModeChanged(dark) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            SharedFrameCache.trimHalf()
        }
    }

    inner class TendiesEngine : Engine() {
        private val repo = TendiesRepository(applicationContext)
        private val renderer = CamlRenderer()
        private val tiltController = TiltSensorController(applicationContext) { tx, ty -> renderer.setTilt(tx, ty) }
        private val choreographer = Choreographer.getInstance()
        private val keyguardManager by lazy {
            getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        }
        private val powerManager by lazy {
            getSystemService(Context.POWER_SERVICE) as? PowerManager
        }

        private var visible = false
        private var hasPackage = false
        private var lastPollMs = 0L
        private var lastSysUiEventMs = 0L
        private var sysUiKeyguardState = 0
        private var shadeActive = false

        private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B0B0B8")
            textAlign = Paint.Align.CENTER
            textSize = 42f
        }

        private val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!visible) return
                val now = SystemClock.uptimeMillis()
                if (now - lastPollMs >= 120L) {
                    lastPollMs = now
                    syncStateFromSystem(animate = true)
                }
                drawFrame()
                choreographer.postFrameCallback(this)
            }
        }

        private val systemReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> renderer.setState(PosterState.SLEEP, animate = false)
                    Intent.ACTION_SCREEN_ON -> syncStateFromSystem(animate = true)
                    Intent.ACTION_USER_PRESENT -> renderer.setState(PosterState.UNLOCK, animate = true)
                }
            }
        }

        private val reloadReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    TendiesRepository.ACTION_RELOAD,
                    TendiesRepository.ACTION_CONFIG_CHANGED -> loadActivePackage()
                }
            }
        }

        private val sysUiStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!repo.isAodSyncEnabled()) return
                when (intent.action) {
                    TendiesRepository.ACTION_SYSUI_STATE -> {
                        lastSysUiEventMs = SystemClock.uptimeMillis()
                        val state = intent.getIntExtra("state", 0)
                        sysUiKeyguardState = state
                        if (state != 0) shadeActive = false
                        val dozing = intent.getBooleanExtra("dozing", false)
                        val dozeAmount = intent.getFloatExtra("dozeAmount", 0f)
                        val desired = when {
                            dozing || dozeAmount > 0.5f -> PosterState.SLEEP
                            state == 1 -> PosterState.LOCKED
                            else -> PosterState.UNLOCK
                        }
                        if (renderer.getState() != desired) {
                            Log.d("TendiesWallpaper", "SysUI state=$state dozing=$dozing doze=$dozeAmount -> $desired")
                            renderer.setState(desired, animate = true)
                        }
                    }
                    TendiesRepository.ACTION_SHADE_EXPANSION -> {
                        if (sysUiKeyguardState != 0) return
                        lastSysUiEventMs = SystemClock.uptimeMillis()
                        val fraction = intent.getFloatExtra("fraction", 0f)
                        val expanded = intent.getBooleanExtra("expanded", false)
                        val tracking = intent.getBooleanExtra("tracking", false)
                        if (tracking) {
                            if (!shadeActive && fraction > 0.005f) {
                                Log.d("TendiesWallpaper", "Shade drag start frac=$fraction")
                            }
                            shadeActive = fraction > 0.005f
                            renderer.setInteractiveBlend(PosterState.UNLOCK, PosterState.LOCKED, fraction)
                        } else if (expanded || fraction >= 0.35f) {
                            Log.d("TendiesWallpaper", "Shade settle LOCKED frac=$fraction exp=$expanded")
                            shadeActive = true
                            renderer.setState(PosterState.LOCKED, animate = true)
                        } else {
                            Log.d("TendiesWallpaper", "Shade settle UNLOCK frac=$fraction exp=$expanded")
                            shadeActive = false
                            renderer.setState(PosterState.UNLOCK, animate = true)
                        }
                    }
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            loadActivePackage()

            val sysFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            val reloadFilter = IntentFilter().apply {
                addAction(TendiesRepository.ACTION_RELOAD)
                addAction(TendiesRepository.ACTION_CONFIG_CHANGED)
            }
            val sysUiFilter = IntentFilter().apply {
                addAction(TendiesRepository.ACTION_SYSUI_STATE)
                addAction(TendiesRepository.ACTION_SHADE_EXPANSION)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemReceiver, sysFilter, Context.RECEIVER_EXPORTED)
                registerReceiver(sysUiStateReceiver, sysUiFilter, Context.RECEIVER_EXPORTED)
                registerReceiver(reloadReceiver, reloadFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(systemReceiver, sysFilter)
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(sysUiStateReceiver, sysUiFilter)
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(reloadReceiver, reloadFilter)
            }
        }

        override fun onCommand(
            action: String?,
            x: Int,
            y: Int,
            z: Int,
            extras: Bundle?,
            resultRequested: Boolean
        ): Bundle? {
            when (action) {
                "android.wallpaper.keyguardgoingaway" -> renderer.setState(PosterState.UNLOCK, animate = true)
                "android.wallpaper.wakingup" -> syncStateFromSystem(animate = true)
                "android.wallpaper.goingtosleep" -> renderer.setState(PosterState.SLEEP, animate = true)
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) {
                syncDarkMode()
                syncStateFromSystem(animate = true)
                syncTiltSensor()
                choreographer.removeFrameCallback(frameCallback)
                choreographer.postFrameCallback(frameCallback)
            } else {
                syncTiltSensor()
                choreographer.removeFrameCallback(frameCallback)
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            drawFrame()
        }

        override fun onDestroy() {
            activeEngines.remove(this)
            tiltController.stop()
            choreographer.removeFrameCallback(frameCallback)
            runCatching { unregisterReceiver(systemReceiver) }
            runCatching { unregisterReceiver(sysUiStateReceiver) }
            runCatching { unregisterReceiver(reloadReceiver) }
            renderer.release()
            super.onDestroy()
        }

        fun onDarkModeChanged(dark: Boolean) {
            renderer.setDarkMode(dark)
        }

        private fun syncDarkMode() {
            val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            renderer.setDarkMode(dark)
        }

        private fun syncTiltSensor() {
            if (visible && renderer.hasParallax()) {
                tiltController.start()
            } else {
                tiltController.stop()
            }
        }

        private fun syncStateFromSystem(animate: Boolean) {
            if (shadeActive || (repo.isAodSyncEnabled() && SystemClock.uptimeMillis() - lastSysUiEventMs < 3000L)) {
                return
            }
            val interactive = powerManager?.isInteractive ?: true
            val locked = keyguardManager?.isKeyguardLocked ?: false
            val desired = when {
                !interactive -> PosterState.SLEEP
                locked -> PosterState.LOCKED
                else -> PosterState.UNLOCK
            }
            if (renderer.getState() != desired) {
                renderer.setState(desired, animate = animate)
            }
        }

        private fun loadActivePackage() {
            val pkg = repo.getActivePackage()
            hasPackage = pkg != null
            renderer.setPackage(pkg)
            syncDarkMode()
            syncStateFromSystem(animate = false)
            syncTiltSensor()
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
                        canvas.drawText(
                            "Import a .tendies file in Tendies",
                            canvas.width / 2f,
                            canvas.height / 2f,
                            emptyPaint
                        )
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
