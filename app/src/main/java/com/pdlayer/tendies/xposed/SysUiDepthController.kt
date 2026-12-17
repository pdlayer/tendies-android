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
    private var coverSheetRef: WeakReference<TendiesLayerView>? = null
    private var overlayRef: WeakReference<TendiesLayerView>? = null
    private var statusBarControllerRef: WeakReference<Any>? = null
    private var receiverRegistered = false
    private var shadeEventLogged = false
    private var syncRetryScheduled = false
    private var coverSheetVisible = false

    @Volatile private var depthEnabled = true
    @Volatile private var aodSyncEnabled = true
    @Volatile private var coverSheetEnabled = true
    @Volatile private var hasDepthContent = false
    @Volatile private var currentSysUiState = 0 // 0=SHADE, 1=KEYGUARD, 2=SHADE_LOCKED
    @Volatile private var currentDozing = false
    @Volatile private var currentDozeAmount = 0f
    @Volatile private var lastBroadcastMs = 0L
    @Volatile private var lastShadeFraction = 0f
    @Volatile private var lastShadeExpanded = false
    @Volatile private var lastShadeTracking = false
    @Volatile private var lastShadeBroadcastMs = 0L
    @Volatile private var lastUnlockMs = 0L
    private var shadeSessionActive = false

    fun attachToPanel(panelView: ViewGroup) {
        val ctx = panelView.context.applicationContext ?: panelView.context
        appContext = ctx
        panelRef = WeakReference(panelView)
        ensureReceiver(ctx)

        var attachedNew = false
        var coverSheet = coverSheetRef?.get()
        if (coverSheet == null || coverSheet.parent !== panelView) {
            (coverSheet?.parent as? ViewGroup)?.removeView(coverSheet)
            coverSheet = TendiesLayerView(panelView.context, depthOnlyMode = false).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.INVISIBLE
                alpha = 0f
            }
            panelView.addView(coverSheet, 0)
            coverSheetRef = WeakReference(coverSheet)
            attachedNew = true
        } else if (panelView.indexOfChild(coverSheet) != 0) {
            panelView.removeView(coverSheet)
            panelView.addView(coverSheet, 0)
        }

        var overlay = overlayRef?.get()
        val clockIdx = findClockViewIndex(panelView)
        val desiredIdx = if (clockIdx >= 0) (clockIdx + 1).coerceAtMost(panelView.childCount) else 1.coerceAtMost(panelView.childCount)
        if (overlay == null || overlay.parent !== panelView) {
            (overlay?.parent as? ViewGroup)?.removeView(overlay)
            overlay = TendiesLayerView(panelView.context, depthOnlyMode = true).apply {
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
            attachedNew = true
            XposedBridge.log("TendiesXposed: Attached CoverSheet at idx=0 and DepthOverlay at idx=$desiredIdx (clockIdx=$clockIdx)")
        } else if (clockIdx >= 0 && panelView.indexOfChild(overlay) <= clockIdx) {
            panelView.removeView(overlay)
            val newIdx = (clockIdx + 1).coerceAtMost(panelView.childCount)
            panelView.addView(overlay, newIdx)
            XposedBridge.log("TendiesXposed: Repositioned depth overlay above clock at idx=$newIdx")
        }
        if (attachedNew) {
            syncFromProvider(ctx)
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
        if (currentSysUiState != 0 && state == 0) {
            lastUnlockMs = SystemClock.uptimeMillis()
            shadeSessionActive = false
        }
        currentSysUiState = state
        if (state != 0) {
            shadeSessionActive = false
            lastShadeFraction = 0f
        }
        if (state == 1 && !hasDepthContent && depthEnabled) {
            appContext?.let { syncFromProvider(it) }
        }
        mainHandler.post { updateOverlayState() }
        broadcastSysUiState(force = true)
    }

    fun onShadeExpansion(fraction: Float, expanded: Boolean, tracking: Boolean) {
        val ctx = appContext ?: return
        val barState = liveBarState()
        if (barState != 0 || currentDozing) {
            shadeSessionActive = false
            runOnMain { hideCoverSheet() }
            return
        }

        val now = SystemClock.uptimeMillis()
        if (!shadeSessionActive) {
            if (fraction <= 0.002f) {
                runOnMain { hideCoverSheet() }
                return
            }
            if (!tracking && now - lastUnlockMs < 700L) {
                runOnMain { hideCoverSheet() }
                return
            }
            shadeSessionActive = true
        } else if (fraction <= 0.002f) {
            shadeSessionActive = false
        }

        // In-process Cover Sheet runs unthrottled at 120Hz, synchronized 1:1 with Samsung's shade fraction
        runOnMain {
            val cover = coverSheetRef?.get()
            if (cover != null && coverSheetEnabled && hasDepthContent && fraction > 0.002f) {
                if (!coverSheetVisible) {
                    coverSheetVisible = true
                    cover.visibility = View.VISIBLE
                    cover.setActive(true)
                }
                cover.alpha = (fraction / 0.18f).coerceIn(0f, 1f)
                cover.setInteractiveBlend(PosterState.UNLOCK, PosterState.LOCKED, fraction, immediate = true)
            } else {
                hideCoverSheet()
            }
        }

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

        if (!aodSyncEnabled) return
        val intent = Intent(TendiesRepository.ACTION_SHADE_EXPANSION).apply {
            setPackage("com.pdlayer.tendies")
            putExtra("fraction", fraction)
            putExtra("expanded", expanded)
            putExtra("tracking", tracking)
        }
        runCatching { ctx.sendBroadcast(intent) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun hideCoverSheet() {
        val cover = coverSheetRef?.get() ?: return
        if (coverSheetVisible || cover.visibility != View.INVISIBLE) {
            coverSheetVisible = false
            cover.setActive(false)
            cover.visibility = View.INVISIBLE
            cover.alpha = 0f
        }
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
                coverSheetEnabled = bundle.getBoolean("coverSheetEnabled", true)
                val filesJson = bundle.getString("filesJson") ?: "[]"

                if (activeId.isEmpty() || (!depthEnabled && !coverSheetEnabled)) {
                    hasDepthContent = false
                    mainHandler.post {
                        overlayRef?.get()?.setPackage(null)
                        coverSheetRef?.get()?.setPackage(null)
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
                XposedBridge.log("TendiesXposed: Synced activeId=$activeId docs=${docs.size} files=${arr.length()} depth=$depthEnabled cover=$coverSheetEnabled")

                mainHandler.post {
                    overlayRef?.get()?.setPackage(pkg)
                    coverSheetRef?.get()?.setPackage(pkg)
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
        if (currentSysUiState != 0 || currentDozing || !coverSheetEnabled) {
            hideCoverSheet()
        }
        val overlay = overlayRef?.get() ?: return
        val shouldShow = depthEnabled && hasDepthContent && currentSysUiState == 1
        overlay.visibility = if (shouldShow) View.VISIBLE else View.GONE
        overlay.setActive(shouldShow)
        val posterState = when {
            currentDozing || currentDozeAmount > 0.5f -> PosterState.SLEEP
            currentSysUiState == 1 -> PosterState.LOCKED
            else -> PosterState.UNLOCK
        }
        overlay.setPosterState(posterState, animate = true)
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

private class TendiesLayerView(
    context: Context,
    private val depthOnlyMode: Boolean
) : View(context) {
    private val renderer = CamlRenderer(depthOnlyMode = depthOnlyMode)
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

    fun setPosterState(state: PosterState, animate: Boolean = true) {
        if (renderer.getState() != state) {
            renderer.setState(state, animate = animate)
            invalidate()
        }
    }

    fun setInteractiveBlend(from: PosterState, to: PosterState, progress: Float, immediate: Boolean = true) {
        renderer.setInteractiveBlend(from, to, progress, immediate = immediate)
        invalidate()
    }

    fun setActive(isActive: Boolean) {
        if (active == isActive) return
        active = isActive
        syncTilt()
        if (active && hasPkg) {
            renderer.resetStepClock()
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
            if (!depthOnlyMode) {
                // Subtle 20% scrim keeps One UI notification text legible over bright wallpapers
                canvas.drawColor(0x33000000)
            }
        }
    }
}
