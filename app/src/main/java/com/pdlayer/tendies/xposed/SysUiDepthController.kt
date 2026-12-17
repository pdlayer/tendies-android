package com.pdlayer.tendies.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import com.pdlayer.tendies.caml.CaDocument
import com.pdlayer.tendies.caml.CamlParser
import com.pdlayer.tendies.caml.CamlRenderer
import com.pdlayer.tendies.caml.PosterState
import com.pdlayer.tendies.caml.TendiesPackage
import com.pdlayer.tendies.caml.TendiesRepository
import com.pdlayer.tendies.caml.TiltSensorController
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * Runs inside com.android.systemui via LSPosed to:
 * 1) Insert a transparent cutout-only TendiesDepthOverlayView above SecKeyguardStatusView (the clock).
 * 2) Sync live StatusBarStateControllerImpl state / dozing / dozeAmount back to TendiesWallpaperService.
 */
object SysUiDepthController {

    private const val BRIDGE_AUTH = "com.pdlayer.tendies.bridge"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TendiesDepthSync").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var panelRef: WeakReference<ViewGroup>? = null
    private var overlayRef: WeakReference<TendiesDepthOverlayView>? = null
    private var statusBarControllerRef: WeakReference<Any>? = null
    private var receiverRegistered = false
    private var shadeEventLogged = false
    private var syncRetryScheduled = false

    @Volatile private var depthEnabled = true
    @Volatile private var aodSyncEnabled = true
    @Volatile private var hasDepthContent = false
    @Volatile private var currentSysUiState = 0 // 0=SHADE, 1=KEYGUARD, 2=SHADE_LOCKED
    @Volatile private var currentDozing = false
    @Volatile private var currentDozeAmount = 0f
    @Volatile private var lastBroadcastMs = 0L
    @Volatile private var lastShadeFraction = 0f
    @Volatile private var lastShadeExpanded = false
    @Volatile private var lastShadeTracking = false
    @Volatile private var lastShadeBroadcastMs = 0L

    fun attachToPanel(panelView: ViewGroup) {
        val ctx = panelView.context.applicationContext ?: panelView.context
        appContext = ctx
        panelRef = WeakReference(panelView)
        ensureReceiver(ctx)

        var overlay = overlayRef?.get()
        val clockIdx = findClockViewIndex(panelView)
        val desiredIdx = if (clockIdx >= 0) (clockIdx + 1).coerceAtMost(panelView.childCount) else 1.coerceAtMost(panelView.childCount)
        if (overlay == null || overlay.parent !== panelView) {
            (overlay?.parent as? ViewGroup)?.removeView(overlay)
            overlay = TendiesDepthOverlayView(panelView.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            panelView.addView(overlay, desiredIdx)
            overlayRef = WeakReference(overlay)
            XposedBridge.log("TendiesXposed: Attached depth overlay at idx=$desiredIdx (clockIdx=$clockIdx)")
            syncFromProvider(ctx)
        } else if (clockIdx >= 0 && panelView.indexOfChild(overlay) <= clockIdx) {
            panelView.removeView(overlay)
            val newIdx = (clockIdx + 1).coerceAtMost(panelView.childCount)
            panelView.addView(overlay, newIdx)
            XposedBridge.log("TendiesXposed: Repositioned depth overlay above clock at idx=$newIdx")
        }
        updateOverlayState()
    }

    fun getPanelContext(): Context? = appContext ?: panelRef?.get()?.context

    fun setStatusBarStateController(obj: Any) {
        statusBarControllerRef = WeakReference(obj)
    }

    private fun liveBarState(): Int {
        val ctrl = statusBarControllerRef?.get() ?: return currentSysUiState
        return runCatching { XposedHelpers.callMethod(ctrl, "getState") as? Int }.getOrNull() ?: currentSysUiState
    }

    fun onStatusBarState(ctx: Context?, state: Int) {
        if (ctx != null && appContext == null) appContext = ctx.applicationContext ?: ctx
        currentSysUiState = state
        if (state != 0) lastShadeFraction = 0f
        if (state == 1 && !hasDepthContent && depthEnabled) {
            appContext?.let { syncFromProvider(it) }
        }
        mainHandler.post { updateOverlayState() }
        broadcastSysUiState(force = true)
    }

    fun onShadeExpansion(fraction: Float, expanded: Boolean, tracking: Boolean) {
        val ctx = appContext ?: return
        val barState = liveBarState()
        if (!aodSyncEnabled || barState != 0 || currentDozing) return
        val now = SystemClock.uptimeMillis()
        val stateChanged = expanded != lastShadeExpanded || tracking != lastShadeTracking
        val isEndpoint = fraction <= 0.01f || fraction >= 0.99f
        if (!stateChanged && !isEndpoint && kotlin.math.abs(fraction - lastShadeFraction) < 0.005f) return
        if (!stateChanged && !isEndpoint && now - lastShadeBroadcastMs < 16L) return

        lastShadeFraction = fraction
        lastShadeExpanded = expanded
        lastShadeTracking = tracking
        lastShadeBroadcastMs = now

        if (!shadeEventLogged) {
            shadeEventLogged = true
            XposedBridge.log("TendiesXposed: Shade event frac=$fraction exp=$expanded track=$tracking barState=$barState")
        }

        val intent = Intent(TendiesRepository.ACTION_SHADE_EXPANSION).apply {
            setPackage("com.pdlayer.tendies")
            putExtra("fraction", fraction)
            putExtra("expanded", expanded)
            putExtra("tracking", tracking)
        }
        runCatching { ctx.sendBroadcast(intent) }
    }

    fun onDozingChanged(ctx: Context?, dozing: Boolean) {
        if (ctx != null && appContext == null) appContext = ctx.applicationContext ?: ctx
        currentDozing = dozing
        mainHandler.post { updateOverlayState() }
        broadcastSysUiState(force = true)
    }

    fun onDozeAmount(ctx: Context?, amount: Float) {
        if (ctx != null && appContext == null) appContext = ctx.applicationContext ?: ctx
        currentDozeAmount = amount
        val now = SystemClock.uptimeMillis()
        val isEndpoint = amount <= 0.02f || amount >= 0.98f
        if (isEndpoint || now - lastBroadcastMs >= 32L) {
            broadcastSysUiState(force = isEndpoint)
        }
        if (isEndpoint) {
            mainHandler.post { updateOverlayState() }
        }
    }

    private fun ensureReceiver(ctx: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        val filter = IntentFilter(TendiesRepository.ACTION_CONFIG_CHANGED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == TendiesRepository.ACTION_CONFIG_CHANGED) {
                    syncFromProvider(ctx)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, filter)
        }
    }

    private fun syncFromProvider(ctx: Context) {
        syncExecutor.execute {
            runCatching {
                val uri = Uri.parse("content://$BRIDGE_AUTH")
                val bundle = ctx.contentResolver.call(uri, "get_state", null, null) ?: return@runCatching
                val activeId = bundle.getString("activeId") ?: ""
                depthEnabled = bundle.getBoolean("depthEnabled", true)
                aodSyncEnabled = bundle.getBoolean("aodSyncEnabled", true)
                val filesJson = bundle.getString("filesJson") ?: "[]"

                if (activeId.isEmpty() || !depthEnabled) {
                    hasDepthContent = false
                    mainHandler.post {
                        overlayRef?.get()?.setPackage(null)
                        updateOverlayState()
                    }
                    return@runCatching
                }

                val cacheRoot = File(ctx.cacheDir, "tendies_depth").apply { mkdirs() }
                cacheRoot.listFiles()?.forEach { f ->
                    if (f.isDirectory && f.name != activeId) f.deleteRecursively()
                }
                val pkgDir = File(cacheRoot, activeId).apply { mkdirs() }

                val arr = JSONArray(filesJson)
                for (i in 0 until arr.length()) {
                    val rel = arr.optString(i)
                    if (rel.isNullOrBlank()) continue
                    val outFile = File(pkgDir, rel)
                    if (!outFile.exists() || outFile.length() == 0L) {
                        outFile.parentFile?.mkdirs()
                        val fileUri = Uri.parse("content://$BRIDGE_AUTH/file/$activeId/$rel")
                        ctx.contentResolver.openInputStream(fileUri)?.use { input ->
                            FileOutputStream(outFile).use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                }

                val docs = mutableListOf<CaDocument>()
                pkgDir.walkTopDown().forEach { f ->
                    if (f.isDirectory && f.name.endsWith(".ca", ignoreCase = true) && File(f, "main.caml").exists()) {
                        val lower = f.name.lowercase()
                        val role = when {
                            "background" in lower -> "Background"
                            "floating" in lower -> "Floating"
                            "foreground" in lower -> "Foreground"
                            else -> "Layer"
                        }
                        CamlParser.parseDocument(f, role)?.let { docs.add(it) }
                    }
                }
                docs.sortBy {
                    when (it.role) {
                        "Background" -> 0
                        "Floating" -> 1
                        "Layer" -> 2
                        "Foreground" -> 3
                        else -> 4
                    }
                }

                val pkg = if (docs.isNotEmpty()) {
                    TendiesPackage(activeId, activeId, pkgDir, docs, null)
                } else null
                hasDepthContent = pkg != null
                syncRetryScheduled = false
                XposedBridge.log("TendiesXposed: Synced activeId=$activeId docs=${docs.size} depth=$depthEnabled")

                mainHandler.post {
                    overlayRef?.get()?.setPackage(pkg)
                    updateOverlayState()
                }
            }.onFailure {
                XposedBridge.log("TendiesXposed: syncFromProvider failed: ${it.message}")
                if (!syncRetryScheduled) {
                    syncRetryScheduled = true
                    mainHandler.postDelayed({ syncFromProvider(ctx) }, 2500L)
                }
            }
        }
    }

    private fun updateOverlayState() {
        val overlay = overlayRef?.get() ?: return
        val shouldShow = depthEnabled && hasDepthContent && currentSysUiState == 1
        overlay.visibility = if (shouldShow) View.VISIBLE else View.GONE
        overlay.setActive(shouldShow)
        val posterState = when {
            currentDozing || currentDozeAmount > 0.5f -> PosterState.SLEEP
            currentSysUiState == 1 -> PosterState.LOCKED
            else -> PosterState.UNLOCK
        }
        overlay.setPosterState(posterState)
    }

    private fun broadcastSysUiState(force: Boolean) {
        val ctx = appContext ?: return
        if (!aodSyncEnabled) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastBroadcastMs < 32L) return
        lastBroadcastMs = now
        val intent = Intent(TendiesRepository.ACTION_SYSUI_STATE).apply {
            setPackage("com.pdlayer.tendies")
            putExtra("state", currentSysUiState)
            putExtra("dozing", currentDozing)
            putExtra("dozeAmount", currentDozeAmount)
        }
        runCatching { ctx.sendBroadcast(intent) }
    }

    private fun findClockViewIndex(parent: ViewGroup): Int {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val cls = child.javaClass.name
            if ("SecKeyguardStatusView" in cls || "KeyguardStatusView" in cls) return i
            if (child.id != View.NO_ID) {
                val entry = runCatching { parent.resources.getResourceEntryName(child.id) }.getOrNull()
                if (entry == "keyguard_status_view") return i
            }
        }
        return -1
    }
}

private class TendiesDepthOverlayView(context: Context) : View(context) {
    private val renderer = CamlRenderer(depthOnlyMode = true)
    private val tiltController = TiltSensorController(context) { tx, ty -> renderer.setTilt(tx, ty) }
    private val choreographer = Choreographer.getInstance()
    private var active = false
    private var hasPkg = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            invalidate()
            choreographer.postFrameCallback(this)
        }
    }

    init {
        setWillNotDraw(false)
        syncDarkMode()
    }

    fun setPackage(pkg: TendiesPackage?) {
        hasPkg = pkg != null
        renderer.setPackage(pkg)
        syncDarkMode()
        syncTilt()
        invalidate()
    }

    fun setPosterState(state: PosterState) {
        if (renderer.getState() != state) {
            renderer.setState(state, animate = true)
            invalidate()
        }
    }

    fun setActive(isActive: Boolean) {
        if (active == isActive) return
        active = isActive
        syncTilt()
        if (active && hasPkg) {
            choreographer.removeFrameCallback(frameCallback)
            choreographer.postFrameCallback(frameCallback)
        } else {
            choreographer.removeFrameCallback(frameCallback)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        syncDarkMode()
    }

    override fun onDetachedFromWindow() {
        setActive(false)
        renderer.release()
        super.onDetachedFromWindow()
    }

    private fun syncDarkMode() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        renderer.setDarkMode(dark)
    }

    private fun syncTilt() {
        if (active && hasPkg && renderer.hasParallax()) {
            tiltController.start()
        } else {
            tiltController.stop()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (active && hasPkg) {
            renderer.stepAndDraw(canvas, width, height, fitInside = false)
        }
    }
}
