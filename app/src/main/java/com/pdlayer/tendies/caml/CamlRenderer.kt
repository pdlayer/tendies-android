package com.pdlayer.tendies.caml

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.SystemClock
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class CamlRenderer(private val depthOnlyMode: Boolean = false) {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val srcRectScratch = Rect()
    private val rectScratch = RectF()
    private val camera = Camera()
    private val matrix3d = Matrix()

    private var pkg: TendiesPackage? = null
    private var currentState: PosterState = PosterState.LOCKED
    private var isDarkMode: Boolean = false
    private var animStartMs: Long = SystemClock.uptimeMillis()
    private var lastStepMs: Long = SystemClock.uptimeMillis()

    // Gyro parallax state
    private var targetTiltX: Float = 0f
    private var targetTiltY: Float = 0f
    private var smoothTiltX: Float = 0f
    private var smoothTiltY: Float = 0f

    // Rolling FPS counter
    private var fpsWindowStartMs: Long = SystemClock.uptimeMillis()
    private var fpsFrames: Int = 0
    private var currentFps: Int = 0

    // Pre-resolved File references & last valid decoded frame per layer (zero per-frame File allocations)
    private val layerStaticFile = mutableMapOf<String, File>()
    private val layerSequenceFiles = mutableMapOf<String, Pair<CaKeyframeAnim, List<File>>>()
    private val lastBitmapByLayer = mutableMapOf<String, Bitmap>()
    private val parallaxByLayerName = mutableMapOf<String, MutableList<CaParallaxRule>>()
    private val stateControlledKeys = mutableSetOf<String>()

    private data class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var age: Float,
        var life: Float,
        var scale: Float,
        var alpha0: Float
    )

    private class EmitterCellRuntime(
        val layer: CaLayer,
        val spec: CaEmitterCellSpec,
        val spriteFile: File?,
        var spawnCarry: Float = 0f,
        val particles: MutableList<Particle> = mutableListOf()
    )

    private val emittersByLayer = mutableMapOf<String, MutableList<EmitterCellRuntime>>()
    private val cutoutCheckCache = mutableMapOf<String, Boolean>()

    private data class SpringVal(var value: Float, var target: Float, var velocity: Float = 0f)
    private val springs = mutableMapOf<String, MutableMap<String, SpringVal>>()
    private val mergedTransitions = mutableMapOf<String, CaSpringSpec>()

    fun setPackage(newPkg: TendiesPackage?) {
        pkg = newPkg
        springs.clear()
        mergedTransitions.clear()
        layerStaticFile.clear()
        layerSequenceFiles.clear()
        lastBitmapByLayer.clear()
        parallaxByLayerName.clear()
        stateControlledKeys.clear()
        emittersByLayer.clear()
        cutoutCheckCache.clear()
        targetTiltX = 0f
        targetTiltY = 0f
        smoothTiltX = 0f
        smoothTiltY = 0f
        animStartMs = SystemClock.uptimeMillis()
        lastStepMs = animStartMs
        fpsWindowStartMs = animStartMs
        fpsFrames = 0
        currentFps = 0

        newPkg?.let { p ->
            val allStatic = mutableListOf<File>()
            val allSeq = mutableListOf<File>()
            for (doc in p.documents) {
                mergedTransitions.putAll(doc.transitions)
                for (rule in doc.parallaxRules) {
                    parallaxByLayerName.getOrPut(rule.layerName) { mutableListOf() }.add(rule)
                }
                collectStateKeys(doc.states)
                collectStateKeys(doc.lightStates)
                collectStateKeys(doc.darkStates)
                initLayerData(doc, doc.rootLayer, allStatic, allSeq)
            }
            applyStateTargets(currentState, animate = false)
            SharedFrameCache.preloadAll(allStatic, allSeq)
        }
    }

    private fun collectStateKeys(stateGroup: Map<PosterState, Map<String, Map<String, Float>>>) {
        for ((_, layerMap) in stateGroup) {
            for ((layerId, props) in layerMap) {
                for (kp in props.keys) {
                    stateControlledKeys.add("$layerId:$kp")
                }
            }
        }
    }

    fun getState(): PosterState = currentState

    fun getFps(): Int = currentFps

    fun setState(state: PosterState, animate: Boolean) {
        currentState = state
        applyStateTargets(state, animate)
    }

    fun resetStepClock() {
        lastStepMs = SystemClock.uptimeMillis()
    }

    fun setInteractiveBlend(from: PosterState, to: PosterState, progress: Float, immediate: Boolean = false) {
        val p = pkg ?: return
        val t = progress.coerceIn(0f, 1f)
        currentState = if (t >= 0.5f) to else from
        for (doc in p.documents) {
            val fromVals = collectTargetValues(doc, from)
            val toVals = collectTargetValues(doc, to)
            for ((layerId, fromMap) in fromVals) {
                val layerSprings = springs[layerId] ?: continue
                val toMap = toVals[layerId] ?: continue
                for ((key, fromV) in fromMap) {
                    val toV = toMap[key] ?: fromV
                    val sv = layerSprings[key] ?: continue
                    val targetVal = fromV + (toV - fromV) * t
                    sv.target = targetVal
                    if (immediate) {
                        sv.value = targetVal
                        sv.velocity = 0f
                    }
                }
            }
        }
    }

    private fun resolveStateMap(doc: CaDocument, state: PosterState): Map<String, Map<String, Float>>? {
        val preferred = if (isDarkMode) doc.darkStates[state] else doc.lightStates[state]
        return preferred
            ?: doc.states[state]
            ?: doc.darkStates[state]
            ?: doc.lightStates[state]
    }

    private fun collectTargetValues(doc: CaDocument, state: PosterState): Map<String, MutableMap<String, Float>> {
        val out = mutableMapOf<String, MutableMap<String, Float>>()
        fun fillBase(layer: CaLayer) {
            out[layer.id] = mutableMapOf(
                "position.x" to layer.posX,
                "position.y" to layer.posY,
                "bounds.size.width" to layer.boundsW,
                "bounds.size.height" to layer.boundsH,
                "transform.scale.x" to layer.scaleX,
                "transform.scale.y" to layer.scaleY,
                "transform.rotation.x" to layer.rotationXDeg,
                "transform.rotation.y" to layer.rotationYDeg,
                "transform.rotation.z" to layer.rotationZDeg,
                "opacity" to layer.opacity,
                "cornerRadius" to layer.cornerRadius,
                "zPosition" to layer.zPosition,
                "hidden" to if (layer.hidden) 1f else 0f
            )
            for (sub in layer.sublayers) fillBase(sub)
        }
        fillBase(doc.rootLayer)
        val stateMap = resolveStateMap(doc, state) ?: return out
        for ((targetId, props) in stateMap) {
            val m = out[targetId] ?: continue
            for ((keyPath, rawVal) in props) {
                when (keyPath) {
                    "transform.scale.xy" -> {
                        m["transform.scale.x"] = rawVal
                        m["transform.scale.y"] = rawVal
                    }
                    "transform.rotation.x", "transform.rotation.y", "transform.rotation.z" -> {
                        m[keyPath] = Math.toDegrees(rawVal.toDouble()).toFloat()
                    }
                    else -> m[keyPath] = rawVal
                }
            }
        }
        return out
    }

    fun setDarkMode(dark: Boolean) {
        if (isDarkMode != dark) {
            isDarkMode = dark
            applyStateTargets(currentState, animate = true)
        }
    }

    fun setTilt(x: Float, y: Float) {
        targetTiltX = x.coerceIn(-1f, 1f)
        targetTiltY = y.coerceIn(-1f, 1f)
    }

    fun hasParallax(): Boolean = pkg?.documents?.any { it.parallaxRules.isNotEmpty() } == true

    fun release() {
        lastBitmapByLayer.clear()
        layerStaticFile.clear()
        layerSequenceFiles.clear()
        parallaxByLayerName.clear()
        stateControlledKeys.clear()
        emittersByLayer.clear()
        cutoutCheckCache.clear()
        springs.clear()
    }

    private fun initLayerData(
        doc: CaDocument,
        layer: CaLayer,
        allStatic: MutableList<File>,
        allSeq: MutableList<File>
    ) {
        val map = springs.getOrPut(layer.id) { mutableMapOf() }
        map["position.x"] = SpringVal(layer.posX, layer.posX)
        map["position.y"] = SpringVal(layer.posY, layer.posY)
        map["bounds.size.width"] = SpringVal(layer.boundsW, layer.boundsW)
        map["bounds.size.height"] = SpringVal(layer.boundsH, layer.boundsH)
        map["transform.scale.x"] = SpringVal(layer.scaleX, layer.scaleX)
        map["transform.scale.y"] = SpringVal(layer.scaleY, layer.scaleY)
        map["transform.rotation.x"] = SpringVal(layer.rotationXDeg, layer.rotationXDeg)
        map["transform.rotation.y"] = SpringVal(layer.rotationYDeg, layer.rotationYDeg)
        map["transform.rotation.z"] = SpringVal(layer.rotationZDeg, layer.rotationZDeg)
        map["opacity"] = SpringVal(layer.opacity, layer.opacity)
        map["cornerRadius"] = SpringVal(layer.cornerRadius, layer.cornerRadius)
        map["zPosition"] = SpringVal(layer.zPosition, layer.zPosition)
        map["hidden"] = SpringVal(if (layer.hidden) 1f else 0f, if (layer.hidden) 1f else 0f)

        layer.contentSrc?.let { src ->
            val f = File(doc.caDir, src)
            layerStaticFile[layer.id] = f
            allStatic.add(f)
        }
        val seqAnim = layer.animations.firstOrNull { it.keyPath == "contents" && it.imageFrames.isNotEmpty() }
        if (seqAnim != null) {
            val files = seqAnim.imageFrames.map { File(doc.caDir, it) }
            layerSequenceFiles[layer.id] = seqAnim to files
            allSeq.addAll(files)
        }
        if (layer.kind == LayerKind.EMITTER && layer.emitterCells.isNotEmpty()) {
            val runtimes = emittersByLayer.getOrPut(layer.id) { mutableListOf() }
            for (cell in layer.emitterCells) {
                val f = cell.contentSrc?.let { File(doc.caDir, it) }
                if (f != null) allStatic.add(f)
                runtimes.add(EmitterCellRuntime(layer, cell, f))
            }
        }

        for (sub in layer.sublayers) {
            initLayerData(doc, sub, allStatic, allSeq)
        }
    }

    private fun applyStateTargets(state: PosterState, animate: Boolean) {
        val p = pkg ?: return
        for (doc in p.documents) {
            resetTargetsToBase(doc.rootLayer, animate)
            val preferred = if (isDarkMode) doc.darkStates[state] else doc.lightStates[state]
            val stateMap = preferred
                ?: doc.states[state]
                ?: doc.darkStates[state]
                ?: doc.lightStates[state]
                ?: continue
            for ((targetId, props) in stateMap) {
                val layerSprings = springs[targetId] ?: continue
                for ((keyPath, rawVal) in props) {
                    when (keyPath) {
                        "transform.scale.xy" -> {
                            setTarget(layerSprings["transform.scale.x"], rawVal, animate)
                            setTarget(layerSprings["transform.scale.y"], rawVal, animate)
                        }
                        "transform.rotation.x", "transform.rotation.y", "transform.rotation.z" -> {
                            val deg = Math.toDegrees(rawVal.toDouble()).toFloat()
                            setTarget(layerSprings[keyPath], deg, animate)
                        }
                        else -> setTarget(layerSprings[keyPath], rawVal, animate)
                    }
                }
            }
        }
    }

    private fun resetTargetsToBase(layer: CaLayer, animate: Boolean) {
        springs[layer.id]?.let { m ->
            setTarget(m["position.x"], layer.posX, animate)
            setTarget(m["position.y"], layer.posY, animate)
            setTarget(m["bounds.size.width"], layer.boundsW, animate)
            setTarget(m["bounds.size.height"], layer.boundsH, animate)
            setTarget(m["transform.scale.x"], layer.scaleX, animate)
            setTarget(m["transform.scale.y"], layer.scaleY, animate)
            setTarget(m["transform.rotation.x"], layer.rotationXDeg, animate)
            setTarget(m["transform.rotation.y"], layer.rotationYDeg, animate)
            setTarget(m["transform.rotation.z"], layer.rotationZDeg, animate)
            setTarget(m["opacity"], layer.opacity, animate)
            setTarget(m["cornerRadius"], layer.cornerRadius, animate)
            setTarget(m["zPosition"], layer.zPosition, animate)
            setTarget(m["hidden"], if (layer.hidden) 1f else 0f, animate)
        }
        for (sub in layer.sublayers) resetTargetsToBase(sub, animate)
    }

    private fun setTarget(sv: SpringVal?, target: Float, animate: Boolean) {
        if (sv == null) return
        sv.target = target
        if (!animate) {
            sv.value = target
            sv.velocity = 0f
        }
    }

    fun stepAndDraw(canvas: Canvas, viewWidth: Int, viewHeight: Int, fitInside: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastStepMs) / 1000f).coerceIn(0.001f, 0.05f)
        lastStepMs = now
        val elapsedSec = (now - animStartMs) / 1000f

        fpsFrames++
        val fpsSpan = now - fpsWindowStartMs
        if (fpsSpan >= 500L) {
            currentFps = ((fpsFrames * 1000L) / fpsSpan).toInt()
            fpsFrames = 0
            fpsWindowStartMs = now
        }

        if (!depthOnlyMode) {
            canvas.drawColor(0xFF0E0E10.toInt())
        }
        val currentPkg = pkg ?: return

        val k = (dt * 10f).coerceAtMost(1f)
        smoothTiltX += (targetTiltX - smoothTiltX) * k
        smoothTiltY += (targetTiltY - smoothTiltY) * k

        stepSprings(dt)
        stepEmitters(dt)

        for (doc in currentPkg.documents) {
            val scale = if (fitInside) {
                min(viewWidth / doc.docWidth, viewHeight / doc.docHeight)
            } else {
                max(viewWidth / doc.docWidth, viewHeight / doc.docHeight)
            }
            val dx = (viewWidth - doc.docWidth * scale) / 2f
            val dy = (viewHeight - doc.docHeight * scale) / 2f

            canvas.save()
            canvas.translate(dx, dy)
            canvas.scale(scale, scale)
            if (fitInside) {
                canvas.clipRect(0f, 0f, doc.docWidth, doc.docHeight)
            }
            drawLayer(
                canvas = canvas,
                layer = doc.rootLayer,
                parentHeight = doc.docHeight,
                parentFlipped = doc.rootLayer.geometryFlipped,
                elapsedSec = elapsedSec,
                inheritedAlpha = 1f
            )
            canvas.restore()
        }
    }

    private fun stepEmitters(dt: Float) {
        if (emittersByLayer.isEmpty()) return
        for (runtimes in emittersByLayer.values) {
            for (rt in runtimes) {
                val spec = rt.spec
                val list = rt.particles
                var i = list.size - 1
                while (i >= 0) {
                    val p = list[i]
                    p.age += dt
                    if (p.age >= p.life) {
                        list.removeAt(i)
                    } else {
                        p.vx += spec.xAcceleration * dt
                        p.vy += spec.yAcceleration * dt
                        p.x += p.vx * dt
                        p.y += p.vy * dt
                    }
                    i--
                }
                val rate = (spec.birthRate * rt.layer.emitterBirthRate).coerceIn(0f, 60f)
                rt.spawnCarry += rate * dt
                while (rt.spawnCarry >= 1f && list.size < 70) {
                    rt.spawnCarry -= 1f
                    val px = rt.layer.emitterPosX + (Random.nextFloat() - 0.5f) * rt.layer.emitterW
                    val py = rt.layer.emitterPosY + (Random.nextFloat() - 0.5f) * rt.layer.emitterH
                    val angle = spec.emissionLongitude + (Random.nextFloat() - 0.5f) * spec.emissionRange
                    val vel = spec.velocity + (Random.nextFloat() - 0.5f) * spec.velocityRange
                    val life = (spec.lifetime + (Random.nextFloat() - 0.5f) * spec.lifetimeRange).coerceAtLeast(0.2f)
                    val sc = (spec.scale + (Random.nextFloat() - 0.5f) * spec.scaleRange).coerceAtLeast(0.02f)
                    val a0 = (1f - Random.nextFloat() * spec.alphaRange).coerceIn(0.1f, 1f)
                    list.add(Particle(px, py, cos(angle) * vel, sin(angle) * vel, 0f, life, sc, a0))
                }
            }
        }
    }

    private fun stepSprings(dt: Float) {
        if (dt <= 0f) return
        val dtD = dt.toDouble()
        for ((layerId, propMap) in springs) {
            for ((key, sv) in propMap) {
                if (sv.value == sv.target && sv.velocity == 0f) continue
                val spec = mergedTransitions["$layerId:$key"] ?: CaSpringSpec()
                val k = max(spec.stiffness.toDouble(), 1.0)
                val m = max(spec.mass.toDouble(), 0.1)
                val c = max(spec.damping.toDouble(), 0.1)

                val omega0 = sqrt(k / m)
                val zeta = c / (2.0 * sqrt(k * m))
                val x0 = (sv.value - sv.target).toDouble()
                val v0 = sv.velocity.toDouble()

                val x: Double
                val v: Double
                when {
                    zeta < 0.999 -> {
                        val omegaD = omega0 * sqrt(1.0 - zeta * zeta)
                        val e = exp(-zeta * omega0 * dtD)
                        val a = x0
                        val b = (v0 + zeta * omega0 * x0) / omegaD
                        val cosW = cos(omegaD * dtD)
                        val sinW = sin(omegaD * dtD)
                        x = e * (a * cosW + b * sinW)
                        v = e * ((b * omegaD - a * zeta * omega0) * cosW - (a * omegaD + b * zeta * omega0) * sinW)
                    }
                    zeta <= 1.001 -> {
                        val e = exp(-omega0 * dtD)
                        val a = x0
                        val b = v0 + omega0 * x0
                        x = e * (a + b * dtD)
                        v = e * (b - omega0 * (a + b * dtD))
                    }
                    else -> {
                        val s = omega0 * sqrt(zeta * zeta - 1.0)
                        val r1 = -zeta * omega0 + s
                        val r2 = -zeta * omega0 - s
                        val c1 = (v0 - r2 * x0) / (r1 - r2)
                        val c2 = x0 - c1
                        val e1 = exp(r1 * dtD)
                        val e2 = exp(r2 * dtD)
                        x = c1 * e1 + c2 * e2
                        v = c1 * r1 * e1 + c2 * r2 * e2
                    }
                }

                if (abs(x) < 0.002 && abs(v) < 0.005) {
                    sv.value = sv.target
                    sv.velocity = 0f
                } else {
                    sv.value = (sv.target + x).toFloat()
                    sv.velocity = v.toFloat()
                }
            }
        }
    }

    private fun drawLayer(
        canvas: Canvas,
        layer: CaLayer,
        parentHeight: Float,
        parentFlipped: Boolean,
        elapsedSec: Float,
        inheritedAlpha: Float
    ) {
        val m = springs[layer.id]
        val hiddenVal = m?.get("hidden")?.value ?: if (layer.hidden) 1f else 0f
        if (hiddenVal >= 0.5f) return

        var posX = composeFloatProp(layer, "position.x", elapsedSec, m?.get("position.x")?.value ?: layer.posX)
        var rawPosY = composeFloatProp(layer, "position.y", elapsedSec, m?.get("position.y")?.value ?: layer.posY)
        val w = composeFloatProp(layer, "bounds.size.width", elapsedSec, m?.get("bounds.size.width")?.value ?: layer.boundsW)
        val h = composeFloatProp(layer, "bounds.size.height", elapsedSec, m?.get("bounds.size.height")?.value ?: layer.boundsH)
        var sx = composeScaleProp(layer, "transform.scale.x", elapsedSec, m?.get("transform.scale.x")?.value ?: layer.scaleX)
        var sy = composeScaleProp(layer, "transform.scale.y", elapsedSec, m?.get("transform.scale.y")?.value ?: layer.scaleY)
        var rotX = composeRotDegProp(layer, "transform.rotation.x", elapsedSec, m?.get("transform.rotation.x")?.value ?: layer.rotationXDeg)
        var rotY = composeRotDegProp(layer, "transform.rotation.y", elapsedSec, m?.get("transform.rotation.y")?.value ?: layer.rotationYDeg)
        var rotZ = composeRotDegProp(layer, "transform.rotation.z", elapsedSec, m?.get("transform.rotation.z")?.value ?: layer.rotationZDeg)
        val cornerR = composeFloatProp(layer, "cornerRadius", elapsedSec, m?.get("cornerRadius")?.value ?: layer.cornerRadius)
        val localOpacity = composeFloatProp(layer, "opacity", elapsedSec, m?.get("opacity")?.value ?: layer.opacity).coerceIn(0f, 1f)
        val totalOpacity = (localOpacity * inheritedAlpha).coerceIn(0f, 1f)

        parallaxByLayerName[layer.name]?.forEach { rule ->
            val axisVal = if (rule.axis.equals("y", ignoreCase = true)) smoothTiltY else smoothTiltX
            val u = ((axisVal + 1f) * 0.5f).coerceIn(0f, 1f)
            val mapped = rule.mapMinTo + (rule.mapMaxTo - rule.mapMinTo) * u
            when (rule.keyPath) {
                "transform.translation.x", "position.x" -> posX += mapped
                "transform.translation.y", "position.y" -> rawPosY += mapped
                "transform.rotation.x" -> rotX += Math.toDegrees(mapped.toDouble()).toFloat()
                "transform.rotation.y" -> rotY += Math.toDegrees(mapped.toDouble()).toFloat()
                "transform.rotation.z" -> rotZ += Math.toDegrees(mapped.toDouble()).toFloat()
                "transform.scale.x" -> sx *= mapped
                "transform.scale.y" -> sy *= mapped
                "transform.scale.xy" -> {
                    sx *= mapped
                    sy *= mapped
                }
            }
        }

        if (totalOpacity <= 0.005f) return

        val copies = if (layer.kind == LayerKind.REPLICATOR) layer.instanceCount else 1
        for (copyIdx in 0 until copies) {
            val copyAlpha = (totalOpacity + copyIdx * layer.instanceAlphaOffset).coerceIn(0f, 1f)
            if (copyAlpha <= 0.005f) continue

            val cx = posX + copyIdx * layer.instanceOffsetX
            val cyRaw = rawPosY + copyIdx * layer.instanceOffsetY
            val cRotZ = rotZ + copyIdx * layer.instanceRotZDeg
            val posY = if (parentFlipped) cyRaw else (parentHeight - cyRaw)
            val anchorTopOffset = if (parentFlipped) -layer.anchorY * h else -(1f - layer.anchorY) * h

            canvas.save()
            canvas.translate(cx, posY)
            if (rotX != 0f || rotY != 0f) {
                camera.save()
                camera.rotateX(rotX)
                camera.rotateY(rotY)
                camera.getMatrix(matrix3d)
                camera.restore()
                canvas.concat(matrix3d)
            }
            val canvasRotZ = if (parentFlipped) cRotZ else -cRotZ
            if (canvasRotZ != 0f) canvas.rotate(canvasRotZ)
            if (sx != 1f || sy != 1f) canvas.scale(sx, sy)
            canvas.translate(-layer.anchorX * w, anchorTopOffset)

            if (layer.masksToBounds && w > 0f && h > 0f) {
                canvas.clipRect(0f, 0f, w, h)
            }

            if (!depthOnlyMode && layer.backgroundColor != null && w > 0f && h > 0f) {
                fillPaint.shader = null
                fillPaint.color = layer.backgroundColor.toArgb()
                fillPaint.alpha = (fillPaint.alpha * copyAlpha).toInt()
                rectScratch.set(0f, 0f, w, h)
                if (cornerR > 0f) {
                    canvas.drawRoundRect(rectScratch, cornerR, cornerR, fillPaint)
                } else {
                    canvas.drawRect(rectScratch, fillPaint)
                }
            }

            if (!depthOnlyMode && layer.kind == LayerKind.GRADIENT && layer.gradientColors.size >= 2 && w > 0f && h > 0f) {
                drawGradient(canvas, layer, w, h, cornerR, copyAlpha)
            }

            if (w > 0f && h > 0f) {
                val bmp = resolveBitmapNonBlocking(layer.id, elapsedSec)
                if (bmp != null && (!depthOnlyMode || isCutoutLayer(layer, bmp))) {
                    bitmapPaint.alpha = (copyAlpha * 255f).toInt()
                    bitmapPaint.blendMode = resolveBlendMode(layer.blendMode)
                    drawBitmapWithGravity(canvas, bmp, w, h, layer.contentsGravity)
                    bitmapPaint.blendMode = null
                }
            }

            if (layer.kind == LayerKind.EMITTER) {
                drawEmitter(canvas, layer, w, h, copyAlpha)
            }

            if (!depthOnlyMode && layer.kind == LayerKind.TEXT && !layer.textString.isNullOrEmpty() && w > 0f && h > 0f) {
                textPaint.color = layer.textColor?.toArgb() ?: 0xFFFFFFFF.toInt()
                textPaint.alpha = (textPaint.alpha * copyAlpha).toInt()
                textPaint.textSize = layer.fontSize
                textPaint.textAlign = when (layer.textAlignment.lowercase()) {
                    "left" -> Paint.Align.LEFT
                    "right" -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                val tx = when (textPaint.textAlign) {
                    Paint.Align.LEFT -> 0f
                    Paint.Align.RIGHT -> w
                    else -> w / 2f
                }
                val ty = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(layer.textString, tx, ty, textPaint)
            }

            if (!depthOnlyMode && layer.borderWidth > 0f && layer.borderColor != null && w > 0f && h > 0f) {
                strokePaint.color = layer.borderColor.toArgb()
                strokePaint.alpha = (strokePaint.alpha * copyAlpha).toInt()
                strokePaint.strokeWidth = layer.borderWidth
                rectScratch.set(0f, 0f, w, h)
                if (cornerR > 0f) {
                    canvas.drawRoundRect(rectScratch, cornerR, cornerR, strokePaint)
                } else {
                    canvas.drawRect(rectScratch, strokePaint)
                }
            }

            if (layer.sublayers.isNotEmpty()) {
                val sortedSubs = if (layer.sublayers.size == 1) {
                    layer.sublayers
                } else {
                    layer.sublayers.sortedBy { springs[it.id]?.get("zPosition")?.value ?: it.zPosition }
                }
                for (sub in sortedSubs) {
                    drawLayer(
                        canvas = canvas,
                        layer = sub,
                        parentHeight = h,
                        parentFlipped = layer.geometryFlipped,
                        elapsedSec = elapsedSec,
                        inheritedAlpha = copyAlpha
                    )
                }
            }

            canvas.restore()
        }
    }

    private fun isCutoutLayer(layer: CaLayer, bmp: Bitmap): Boolean {
        if (layer.blendMode?.contains("multiply", ignoreCase = true) == true) return false
        if (!bmp.hasAlpha()) return false
        cutoutCheckCache[layer.id]?.let { return it }
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 6 || bh < 6) return false
        var transparentCount = 0
        for (ry in 0 until 4) {
            val y = ((ry + 0.5f) / 4f * (bh * 0.40f)).toInt().coerceIn(0, bh - 1)
            for (rx in 0 until 6) {
                val x = ((0.05f + rx / 5f * 0.90f) * bw).toInt().coerceIn(0, bw - 1)
                if (Color.alpha(bmp.getPixel(x, y)) < 128) {
                    transparentCount++
                }
            }
        }
        val result = transparentCount >= 4
        cutoutCheckCache[layer.id] = result
        return result
    }

    private fun drawBitmapWithGravity(
        canvas: Canvas,
        bmp: Bitmap,
        w: Float,
        h: Float,
        gravity: String?
    ) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val bmpAsp = bw / bh
        val dstAsp = w / h

        if (gravity.equals("resizeaspect", ignoreCase = true)) {
            val s = min(w / bw, h / bh)
            val dw = bw * s
            val dh = bh * s
            val left = (w - dw) / 2f
            val top = (h - dh) / 2f
            srcRectScratch.set(0, 0, bmp.width, bmp.height)
            rectScratch.set(left, top, left + dw, top + dh)
            canvas.drawBitmap(bmp, srcRectScratch, rectScratch, bitmapPaint)
            return
        }

        // Aspect-fill (center-crop) preserves natural proportions when layer bounds differ from image aspect
        if (abs(bmpAsp - dstAsp) < 0.005f) {
            srcRectScratch.set(0, 0, bmp.width, bmp.height)
        } else if (bmpAsp > dstAsp) {
            val cropW = (bh * dstAsp).toInt().coerceIn(1, bmp.width)
            val left = (bmp.width - cropW) / 2
            srcRectScratch.set(left, 0, left + cropW, bmp.height)
        } else {
            val cropH = (bw / dstAsp).toInt().coerceIn(1, bmp.height)
            val top = (bmp.height - cropH) / 2
            srcRectScratch.set(0, top, bmp.width, top + cropH)
        }
        rectScratch.set(0f, 0f, w, h)
        canvas.drawBitmap(bmp, srcRectScratch, rectScratch, bitmapPaint)
    }

    private fun drawEmitter(canvas: Canvas, layer: CaLayer, w: Float, h: Float, layerAlpha: Float) {
        val runtimes = emittersByLayer[layer.id] ?: return
        val flipped = layer.geometryFlipped
        for (rt in runtimes) {
            val bmp = rt.spriteFile?.let { SharedFrameCache.getNonBlocking(it, isSequence = false) }
            val spec = rt.spec
            val baseColor = spec.color?.toArgb() ?: 0xFFFFFFFF.toInt()
            for (p in rt.particles) {
                val a = ((p.alpha0 + spec.alphaSpeed * p.age) * layerAlpha).coerceIn(0f, 1f)
                if (a <= 0.01f) continue
                val py = if (flipped) p.y else (h - p.y)
                if (bmp != null) {
                    val halfW = (bmp.width * p.scale) / 2f
                    val halfH = (bmp.height * p.scale) / 2f
                    bitmapPaint.alpha = (a * 255f).toInt()
                    rectScratch.set(p.x - halfW, py - halfH, p.x + halfW, py + halfH)
                    canvas.drawBitmap(bmp, null, rectScratch, bitmapPaint)
                } else {
                    fillPaint.shader = null
                    fillPaint.color = baseColor
                    fillPaint.alpha = (a * 255f).toInt()
                    canvas.drawCircle(p.x, py, 6f * p.scale * 5f, fillPaint)
                }
            }
        }
    }

    private fun resolveBitmapNonBlocking(layerId: String, elapsedSec: Float): Bitmap? {
        val seq = layerSequenceFiles[layerId]
        if (seq != null) {
            val (anim, files) = seq
            val phase = computePhase(anim, elapsedSec)
            val idx = (phase * files.size).toInt().coerceIn(0, files.size - 1)
            val bmp = SharedFrameCache.getNonBlocking(files[idx], isSequence = true)
            if (bmp != null) {
                lastBitmapByLayer[layerId] = bmp
                return bmp
            }
            // Streaming fallback: prefetch next 8 frames without blocking UI thread
            val upcoming = (1..8).map { files[(idx + it) % files.size] }
            SharedFrameCache.prefetch(upcoming)
            return lastBitmapByLayer[layerId]
        }

        val staticFile = layerStaticFile[layerId] ?: return null
        val bmp = SharedFrameCache.getNonBlocking(staticFile, isSequence = false)
        if (bmp != null) {
            lastBitmapByLayer[layerId] = bmp
            return bmp
        }
        return lastBitmapByLayer[layerId]
    }

    private fun drawGradient(canvas: Canvas, layer: CaLayer, w: Float, h: Float, cornerR: Float, alpha: Float) {
        val colors = layer.gradientColors.map { it.toArgb() }.toIntArray()
        val shader: Shader = when (layer.gradientType.lowercase()) {
            "radial" -> RadialGradient(
                layer.gradientStartX * w,
                (1f - layer.gradientStartY) * h,
                max(w, h) * 0.7f,
                colors,
                null,
                Shader.TileMode.CLAMP
            )
            "conic" -> SweepGradient(w / 2f, h / 2f, colors, null)
            else -> LinearGradient(
                layer.gradientStartX * w,
                (1f - layer.gradientStartY) * h,
                layer.gradientEndX * w,
                (1f - layer.gradientEndY) * h,
                colors,
                null,
                Shader.TileMode.CLAMP
            )
        }
        fillPaint.shader = shader
        fillPaint.alpha = (alpha * 255f).toInt()
        rectScratch.set(0f, 0f, w, h)
        if (cornerR > 0f) {
            canvas.drawRoundRect(rectScratch, cornerR, cornerR, fillPaint)
        } else {
            canvas.drawRect(rectScratch, fillPaint)
        }
        fillPaint.shader = null
    }

    private fun resolveBlendMode(blend: String?): BlendMode? = when (blend?.lowercase()) {
        "multiplyblendmode" -> BlendMode.MULTIPLY
        "screenblendmode" -> BlendMode.SCREEN
        "plusl", "plusd" -> BlendMode.PLUS
        "overlayblendmode" -> BlendMode.OVERLAY
        "softlightblendmode" -> BlendMode.SOFT_LIGHT
        "hardlightblendmode" -> BlendMode.HARD_LIGHT
        "darkenblendmode" -> BlendMode.DARKEN
        "lightenblendmode" -> BlendMode.LIGHTEN
        "colordodgeblendmode" -> BlendMode.COLOR_DODGE
        "colorburnblendmode" -> BlendMode.COLOR_BURN
        "differenceblendmode" -> BlendMode.DIFFERENCE
        "exclusionblendmode" -> BlendMode.EXCLUSION
        else -> null
    }

    private fun composeFloatProp(layer: CaLayer, keyPath: String, elapsedSec: Float, baseSpringVal: Float): Float {
        val anim = layer.animations.firstOrNull { it.keyPath == keyPath && it.floatValues.size >= 2 } ?: return baseSpringVal
        val animVal = evalAnimValue(anim, elapsedSec)
        return when {
            anim.additive -> baseSpringVal + animVal
            "${layer.id}:$keyPath" in stateControlledKeys -> baseSpringVal + (animVal - anim.floatValues.first())
            else -> animVal
        }
    }

    private fun composeScaleProp(layer: CaLayer, keyPath: String, elapsedSec: Float, baseSpringVal: Float): Float {
        val anim = layer.animations.firstOrNull {
            (it.keyPath == keyPath || it.keyPath == "transform.scale.xy") && it.floatValues.size >= 2
        } ?: return baseSpringVal
        val animVal = evalAnimValue(anim, elapsedSec)
        return when {
            anim.additive -> baseSpringVal + animVal
            "${layer.id}:${anim.keyPath}" in stateControlledKeys || "${layer.id}:$keyPath" in stateControlledKeys ->
                baseSpringVal + (animVal - anim.floatValues.first())
            else -> animVal
        }
    }

    private fun composeRotDegProp(layer: CaLayer, keyPath: String, elapsedSec: Float, baseSpringDeg: Float): Float {
        val anim = layer.animations.firstOrNull { it.keyPath == keyPath && it.floatValues.size >= 2 } ?: return baseSpringDeg
        val animDeg = Math.toDegrees(evalAnimValue(anim, elapsedSec).toDouble()).toFloat()
        return when {
            anim.additive -> baseSpringDeg + animDeg
            "${layer.id}:$keyPath" in stateControlledKeys -> {
                val baseAnimDeg = Math.toDegrees(anim.floatValues.first().toDouble()).toFloat()
                baseSpringDeg + (animDeg - baseAnimDeg)
            }
            else -> animDeg
        }
    }

    private fun evalAnimValue(anim: CaKeyframeAnim, elapsedSec: Float): Float {
        val phase = computePhase(anim, elapsedSec)
        val vals = anim.floatValues
        val times = if (anim.keyTimes.size == vals.size) anim.keyTimes else null
        if (times != null) {
            for (i in 0 until times.size - 1) {
                if (phase <= times[i + 1]) {
                    val span = (times[i + 1] - times[i]).coerceAtLeast(1e-5f)
                    val u = ((phase - times[i]) / span).coerceIn(0f, 1f)
                    return vals[i] + (vals[i + 1] - vals[i]) * u
                }
            }
            return vals.last()
        }
        val scaled = phase * (vals.size - 1)
        val idx = scaled.toInt().coerceIn(0, vals.size - 2)
        val u = scaled - idx
        return vals[idx] + (vals[idx + 1] - vals[idx]) * u
    }

    private fun computePhase(anim: CaKeyframeAnim, elapsedSec: Float): Float {
        val dur = anim.duration.coerceAtLeast(0.016f)
        val t = elapsedSec * anim.speed
        val raw = if (anim.repeatInfinite) {
            (t % dur) / dur
        } else {
            val total = dur * anim.repeatCount.coerceAtLeast(1f)
            if (t >= total) 1f else (t % dur) / dur
        }
        return if (anim.autoreverses) {
            val cycle = ((t / dur).toInt()) % 2
            if (cycle == 1) 1f - raw else raw
        } else {
            raw
        }
    }
}
