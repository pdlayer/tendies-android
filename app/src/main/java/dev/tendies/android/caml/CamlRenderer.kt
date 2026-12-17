package dev.tendies.android.caml

import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.SystemClock
import java.io.File
import kotlin.math.abs
import kotlin.math.max

class CamlRenderer {

    private val frameCache = FrameCache()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rectScratch = RectF()
    private val camera = Camera()
    private val matrix3d = Matrix()

    private var pkg: TendiesPackage? = null
    private var currentState: PosterState = PosterState.LOCKED
    private var animStartMs: Long = SystemClock.uptimeMillis()
    private var lastStepMs: Long = SystemClock.uptimeMillis()

    private data class SpringVal(var value: Float, var target: Float, var velocity: Float = 0f)
    private val springs = mutableMapOf<String, MutableMap<String, SpringVal>>()
    private val mergedTransitions = mutableMapOf<String, CaSpringSpec>()

    fun setPackage(newPkg: TendiesPackage?) {
        pkg = newPkg
        frameCache.clear()
        springs.clear()
        mergedTransitions.clear()
        animStartMs = SystemClock.uptimeMillis()
        lastStepMs = animStartMs
        newPkg?.let { p ->
            for (doc in p.documents) {
                mergedTransitions.putAll(doc.transitions)
                initSprings(doc.rootLayer)
            }
            applyStateTargets(currentState, animate = false)
        }
    }

    fun getState(): PosterState = currentState

    fun setState(state: PosterState, animate: Boolean) {
        currentState = state
        applyStateTargets(state, animate)
    }

    fun release() {
        frameCache.shutdown()
    }

    private fun initSprings(layer: CaLayer) {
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
        for (sub in layer.sublayers) {
            initSprings(sub)
        }
    }

    private fun applyStateTargets(state: PosterState, animate: Boolean) {
        val p = pkg ?: return
        for (doc in p.documents) {
            resetTargetsToBase(doc.rootLayer)
            val stateMap = doc.states[state] ?: continue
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

    private fun resetTargetsToBase(layer: CaLayer) {
        springs[layer.id]?.let { m ->
            m["position.x"]?.target = layer.posX
            m["position.y"]?.target = layer.posY
            m["bounds.size.width"]?.target = layer.boundsW
            m["bounds.size.height"]?.target = layer.boundsH
            m["transform.scale.x"]?.target = layer.scaleX
            m["transform.scale.y"]?.target = layer.scaleY
            m["transform.rotation.x"]?.target = layer.rotationXDeg
            m["transform.rotation.y"]?.target = layer.rotationYDeg
            m["transform.rotation.z"]?.target = layer.rotationZDeg
            m["opacity"]?.target = layer.opacity
            m["cornerRadius"]?.target = layer.cornerRadius
            m["zPosition"]?.target = layer.zPosition
            m["hidden"]?.target = if (layer.hidden) 1f else 0f
        }
        for (sub in layer.sublayers) resetTargetsToBase(sub)
    }

    private fun setTarget(sv: SpringVal?, target: Float, animate: Boolean) {
        if (sv == null) return
        sv.target = target
        if (!animate) {
            sv.value = target
            sv.velocity = 0f
        }
    }

    fun stepAndDraw(canvas: Canvas, viewWidth: Int, viewHeight: Int) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastStepMs) / 1000f).coerceIn(0.001f, 0.05f)
        lastStepMs = now
        val elapsedSec = (now - animStartMs) / 1000f

        canvas.drawColor(0xFF0E0E10.toInt())
        val currentPkg = pkg ?: return

        stepSprings(dt)

        for (doc in currentPkg.documents) {
            val scale = max(viewWidth / doc.docWidth, viewHeight / doc.docHeight)
            val dx = (viewWidth - doc.docWidth * scale) / 2f
            val dy = (viewHeight - doc.docHeight * scale) / 2f

            canvas.save()
            canvas.translate(dx, dy)
            canvas.scale(scale, scale)
            drawLayer(
                canvas = canvas,
                doc = doc,
                layer = doc.rootLayer,
                parentHeight = doc.docHeight,
                parentFlipped = doc.rootLayer.geometryFlipped,
                elapsedSec = elapsedSec,
                inheritedAlpha = 1f
            )
            canvas.restore()
        }
    }

    private fun stepSprings(dt: Float) {
        for ((layerId, propMap) in springs) {
            for ((key, sv) in propMap) {
                if (sv.value == sv.target && sv.velocity == 0f) continue
                val spec = mergedTransitions["$layerId:$key"] ?: CaSpringSpec()
                val force = -spec.stiffness * (sv.value - sv.target) - spec.damping * sv.velocity
                val accel = force / spec.mass.coerceAtLeast(0.1f)
                sv.velocity += accel * dt
                sv.value += sv.velocity * dt
                if (abs(sv.value - sv.target) < 0.01f && abs(sv.velocity) < 0.05f) {
                    sv.value = sv.target
                    sv.velocity = 0f
                }
            }
        }
    }

    private fun drawLayer(
        canvas: Canvas,
        doc: CaDocument,
        layer: CaLayer,
        parentHeight: Float,
        parentFlipped: Boolean,
        elapsedSec: Float,
        inheritedAlpha: Float
    ) {
        val m = springs[layer.id]
        val hiddenVal = m?.get("hidden")?.value ?: if (layer.hidden) 1f else 0f
        if (hiddenVal >= 0.5f) return

        val posX = evalFloatAnim(layer, "position.x", elapsedSec) ?: (m?.get("position.x")?.value ?: layer.posX)
        val rawPosY = evalFloatAnim(layer, "position.y", elapsedSec) ?: (m?.get("position.y")?.value ?: layer.posY)
        val w = evalFloatAnim(layer, "bounds.size.width", elapsedSec) ?: (m?.get("bounds.size.width")?.value ?: layer.boundsW)
        val h = evalFloatAnim(layer, "bounds.size.height", elapsedSec) ?: (m?.get("bounds.size.height")?.value ?: layer.boundsH)
        val uniformScaleAnim = evalFloatAnim(layer, "transform.scale.xy", elapsedSec)
        val sx = uniformScaleAnim ?: evalFloatAnim(layer, "transform.scale.x", elapsedSec) ?: (m?.get("transform.scale.x")?.value ?: layer.scaleX)
        val sy = uniformScaleAnim ?: evalFloatAnim(layer, "transform.scale.y", elapsedSec) ?: (m?.get("transform.scale.y")?.value ?: layer.scaleY)
        val rotX = evalFloatAnim(layer, "transform.rotation.x", elapsedSec)?.let { Math.toDegrees(it.toDouble()).toFloat() }
            ?: (m?.get("transform.rotation.x")?.value ?: layer.rotationXDeg)
        val rotY = evalFloatAnim(layer, "transform.rotation.y", elapsedSec)?.let { Math.toDegrees(it.toDouble()).toFloat() }
            ?: (m?.get("transform.rotation.y")?.value ?: layer.rotationYDeg)
        val rotZ = evalFloatAnim(layer, "transform.rotation.z", elapsedSec)?.let { Math.toDegrees(it.toDouble()).toFloat() }
            ?: (m?.get("transform.rotation.z")?.value ?: layer.rotationZDeg)
        val cornerR = evalFloatAnim(layer, "cornerRadius", elapsedSec) ?: (m?.get("cornerRadius")?.value ?: layer.cornerRadius)
        val localOpacity = (evalFloatAnim(layer, "opacity", elapsedSec) ?: (m?.get("opacity")?.value ?: layer.opacity)).coerceIn(0f, 1f)
        val totalOpacity = (localOpacity * inheritedAlpha).coerceIn(0f, 1f)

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
            if (cRotZ != 0f) canvas.rotate(cRotZ)
            if (sx != 1f || sy != 1f) canvas.scale(sx, sy)
            canvas.translate(-layer.anchorX * w, anchorTopOffset)

            if (layer.masksToBounds && w > 0f && h > 0f) {
                canvas.clipRect(0f, 0f, w, h)
            }

            if (layer.backgroundColor != null && w > 0f && h > 0f) {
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

            if (layer.kind == LayerKind.GRADIENT && layer.gradientColors.size >= 2 && w > 0f && h > 0f) {
                drawGradient(canvas, layer, w, h, cornerR, copyAlpha)
            }

            val activeSrc = resolveImageSrc(doc, layer, elapsedSec)
            if (activeSrc != null && w > 0f && h > 0f) {
                val imgFile = File(doc.caDir, activeSrc)
                val bmp = frameCache.getOrDecode(imgFile)
                if (bmp != null) {
                    bitmapPaint.alpha = (copyAlpha * 255f).toInt()
                    bitmapPaint.xfermode = resolveBlendMode(layer.blendMode)
                    rectScratch.set(0f, 0f, w, h)
                    canvas.drawBitmap(bmp, null, rectScratch, bitmapPaint)
                    bitmapPaint.xfermode = null
                }
            }

            if (layer.kind == LayerKind.TEXT && !layer.textString.isNullOrEmpty() && w > 0f && h > 0f) {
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

            if (layer.borderWidth > 0f && layer.borderColor != null && w > 0f && h > 0f) {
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
                val sortedSubs = layer.sublayers.sortedBy { springs[it.id]?.get("zPosition")?.value ?: it.zPosition }
                for (sub in sortedSubs) {
                    drawLayer(
                        canvas = canvas,
                        doc = doc,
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

    private fun resolveBlendMode(blend: String?): PorterDuffXfermode? = when (blend?.lowercase()) {
        "multiplyblendmode" -> PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
        "screenblendmode" -> PorterDuffXfermode(PorterDuff.Mode.SCREEN)
        "plusl", "plusd" -> PorterDuffXfermode(PorterDuff.Mode.ADD)
        else -> null
    }

    private fun evalFloatAnim(layer: CaLayer, keyPath: String, elapsedSec: Float): Float? {
        val anim = layer.animations.firstOrNull { it.keyPath == keyPath && it.floatValues.size >= 2 } ?: return null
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

    private fun resolveImageSrc(doc: CaDocument, layer: CaLayer, elapsedSec: Float): String? {
        val anim = layer.animations.firstOrNull { it.keyPath == "contents" && it.imageFrames.isNotEmpty() }
        if (anim != null) {
            val frames = anim.imageFrames
            val phase = computePhase(anim, elapsedSec)
            val idx = (phase * frames.size).toInt().coerceIn(0, frames.size - 1)
            val upcoming = (1..4).map { File(doc.caDir, frames[(idx + it) % frames.size]) }
            frameCache.prefetch(upcoming)
            return frames[idx]
        }
        return layer.contentSrc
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
