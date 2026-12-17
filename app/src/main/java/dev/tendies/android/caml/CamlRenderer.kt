package dev.tendies.android.caml

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import java.io.File
import kotlin.math.max

class CamlRenderer {

    private val frameCache = FrameCache()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rectScratch = RectF()

    private var pkg: TendiesPackage? = null
    private var currentState: PosterState = PosterState.LOCKED
    private var animStartMs: Long = SystemClock.uptimeMillis()
    private var lastStepMs: Long = SystemClock.uptimeMillis()

    // Per-document -> per-layer -> per-property spring state
    private data class SpringVal(var value: Float, var target: Float, var velocity: Float = 0f)
    private val springs = mutableMapOf<String, MutableMap<String, SpringVal>>()

    fun setPackage(newPkg: TendiesPackage?) {
        pkg = newPkg
        frameCache.clear()
        springs.clear()
        animStartMs = SystemClock.uptimeMillis()
        lastStepMs = animStartMs
        newPkg?.let { p ->
            for (doc in p.documents) {
                initSprings(doc, doc.rootLayer)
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

    private fun initSprings(doc: CaDocument, layer: CaLayer) {
        val map = springs.getOrPut(layer.id) { mutableMapOf() }
        map["position.x"] = SpringVal(layer.posX, layer.posX)
        map["position.y"] = SpringVal(layer.posY, layer.posY)
        map["bounds.size.width"] = SpringVal(layer.boundsW, layer.boundsW)
        map["bounds.size.height"] = SpringVal(layer.boundsH, layer.boundsH)
        map["transform.scale.x"] = SpringVal(layer.scaleX, layer.scaleX)
        map["transform.scale.y"] = SpringVal(layer.scaleY, layer.scaleY)
        map["transform.rotation.z"] = SpringVal(layer.rotationZDeg, layer.rotationZDeg)
        map["opacity"] = SpringVal(layer.opacity, layer.opacity)
        map["zPosition"] = SpringVal(layer.zPosition, layer.zPosition)
        for (sub in layer.sublayers) {
            initSprings(doc, sub)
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
                        "transform.rotation.z" -> {
                            val deg = Math.toDegrees(rawVal.toDouble()).toFloat()
                            setTarget(layerSprings["transform.rotation.z"], deg, animate)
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
            m["transform.rotation.z"]?.target = layer.rotationZDeg
            m["opacity"]?.target = layer.opacity
            m["zPosition"]?.target = layer.zPosition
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

        stepSprings(dt, currentPkg)

        for (doc in currentPkg.documents) {
            val scale = max(viewWidth / doc.docWidth, viewHeight / doc.docHeight)
            val dx = (viewWidth - doc.docWidth * scale) / 2f
            val dy = (viewHeight - doc.docHeight * scale) / 2f

            canvas.save()
            canvas.translate(dx, dy)
            canvas.scale(scale, scale)
            drawLayer(canvas, doc, doc.rootLayer, doc.docHeight, parentFlipped = doc.rootLayer.geometryFlipped, elapsedSec = elapsedSec)
            canvas.restore()
        }
    }

    private fun stepSprings(dt: Float, currentPkg: TendiesPackage) {
        for (doc in currentPkg.documents) {
            for ((layerId, propMap) in springs) {
                for ((key, sv) in propMap) {
                    if (sv.value == sv.target && sv.velocity == 0f) continue
                    val spec = doc.transitions["$layerId:$key"] ?: CaSpringSpec()
                    val force = -spec.stiffness * (sv.value - sv.target) - spec.damping * sv.velocity
                    val accel = force / spec.mass.coerceAtLeast(0.1f)
                    sv.velocity += accel * dt
                    sv.value += sv.velocity * dt
                    if (kotlin.math.abs(sv.value - sv.target) < 0.01f && kotlin.math.abs(sv.velocity) < 0.05f) {
                        sv.value = sv.target
                        sv.velocity = 0f
                    }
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
        elapsedSec: Float
    ) {
        if (layer.hidden) return
        val m = springs[layer.id]
        val posX = m?.get("position.x")?.value ?: layer.posX
        val rawPosY = m?.get("position.y")?.value ?: layer.posY
        val w = m?.get("bounds.size.width")?.value ?: layer.boundsW
        val h = m?.get("bounds.size.height")?.value ?: layer.boundsH
        val sx = m?.get("transform.scale.x")?.value ?: layer.scaleX
        val sy = m?.get("transform.scale.y")?.value ?: layer.scaleY
        val rotZ = m?.get("transform.rotation.z")?.value ?: layer.rotationZDeg
        val opacity = (m?.get("opacity")?.value ?: layer.opacity).coerceIn(0f, 1f)

        if (opacity <= 0.005f) return

        val posY = if (parentFlipped) rawPosY else (parentHeight - rawPosY)

        canvas.save()
        canvas.translate(posX, posY)
        if (rotZ != 0f) canvas.rotate(rotZ)
        if (sx != 1f || sy != 1f) canvas.scale(sx, sy)
        canvas.translate(-layer.anchorX * w, -layer.anchorY * h)

        if (layer.masksToBounds && w > 0f && h > 0f) {
            canvas.clipRect(0f, 0f, w, h)
        }

        if (layer.backgroundColor != null && w > 0f && h > 0f) {
            fillPaint.color = layer.backgroundColor.toArgb()
            fillPaint.alpha = (fillPaint.alpha * opacity).toInt()
            rectScratch.set(0f, 0f, w, h)
            if (layer.cornerRadius > 0f) {
                canvas.drawRoundRect(rectScratch, layer.cornerRadius, layer.cornerRadius, fillPaint)
            } else {
                canvas.drawRect(rectScratch, fillPaint)
            }
        }

        val activeSrc = resolveImageSrc(doc, layer, elapsedSec)
        if (activeSrc != null && w > 0f && h > 0f) {
            val imgFile = File(doc.caDir, activeSrc)
            val bmp = frameCache.getOrDecode(imgFile)
            if (bmp != null) {
                bitmapPaint.alpha = (opacity * 255f).toInt()
                rectScratch.set(0f, 0f, w, h)
                canvas.drawBitmap(bmp, null, rectScratch, bitmapPaint)
            }
        }

        if (layer.sublayers.isNotEmpty()) {
            val sortedSubs = layer.sublayers.sortedBy { springs[it.id]?.get("zPosition")?.value ?: it.zPosition }
            for (sub in sortedSubs) {
                drawLayer(canvas, doc, sub, h, parentFlipped = layer.geometryFlipped, elapsedSec = elapsedSec)
            }
        }

        canvas.restore()
    }

    private fun resolveImageSrc(doc: CaDocument, layer: CaLayer, elapsedSec: Float): String? {
        val anim = layer.animations.firstOrNull { it.keyPath == "contents" && it.imageFrames.isNotEmpty() }
        if (anim != null) {
            val frames = anim.imageFrames
            val dur = anim.duration
            val t = (elapsedSec * anim.speed)
            val phase = if (anim.repeatInfinite) {
                (t % dur) / dur
            } else {
                val total = dur * anim.repeatCount.coerceAtLeast(1f)
                if (t >= total) 1f else (t % dur) / dur
            }
            val idx = ((phase * frames.size).toInt()).coerceIn(0, frames.size - 1)
            val upcoming = (1..4).map { File(doc.caDir, frames[(idx + it) % frames.size]) }
            frameCache.prefetch(upcoming)
            return frames[idx]
        }
        return layer.contentSrc
    }
}
