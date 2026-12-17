package com.pdlayer.tendies.caml

import android.graphics.Color
import java.io.File

enum class PosterState(val camlName: String) {
    SLEEP("Sleep"),
    LOCKED("Locked"),
    UNLOCK("Unlock");

    companion object {
        fun fromCamlName(name: String?): PosterState? = when (name?.lowercase()) {
            "sleep" -> SLEEP
            "locked" -> LOCKED
            "unlock" -> UNLOCK
            else -> null
        }
    }
}

enum class LayerKind {
    BASIC,
    TEXT,
    GRADIENT,
    TRANSFORM,
    REPLICATOR,
    EMITTER,
    BACKDROP
}

data class CaColor(val r: Float, val g: Float, val b: Float, val a: Float = 1f) {
    fun toArgb(): Int {
        val ai = (a.coerceIn(0f, 1f) * 255f).toInt()
        val ri = (r.coerceIn(0f, 1f) * 255f).toInt()
        val gi = (g.coerceIn(0f, 1f) * 255f).toInt()
        val bi = (b.coerceIn(0f, 1f) * 255f).toInt()
        return Color.argb(ai, ri, gi, bi)
    }
}

data class CaKeyframeAnim(
    val keyPath: String,
    val duration: Float,
    val repeatInfinite: Boolean,
    val repeatCount: Float,
    val autoreverses: Boolean,
    val speed: Float,
    val additive: Boolean = false,
    val imageFrames: List<String> = emptyList(),
    val floatValues: List<Float> = emptyList(),
    val keyTimes: List<Float> = emptyList()
)

data class CaEmitterCellSpec(
    val birthRate: Float = 8f,
    val lifetime: Float = 5f,
    val lifetimeRange: Float = 1f,
    val velocity: Float = 40f,
    val velocityRange: Float = 15f,
    val emissionLongitude: Float = -1.5708f,
    val emissionRange: Float = 0.3f,
    val scale: Float = 0.15f,
    val scaleRange: Float = 0.05f,
    val alphaRange: Float = 0.3f,
    val alphaSpeed: Float = -0.1f,
    val xAcceleration: Float = 0f,
    val yAcceleration: Float = 0f,
    val color: CaColor? = null,
    val contentSrc: String? = null
)

data class CaLayer(
    val id: String,
    val name: String,
    val kind: LayerKind = LayerKind.BASIC,
    val boundsW: Float,
    val boundsH: Float,
    val posX: Float,
    val posY: Float,
    val anchorX: Float = 0.5f,
    val anchorY: Float = 0.5f,
    val zPosition: Float = 0f,
    val opacity: Float = 1f,
    val hidden: Boolean = false,
    val geometryFlipped: Boolean = false,
    val masksToBounds: Boolean = false,
    val cornerRadius: Float = 0f,
    val backgroundColor: CaColor? = null,
    val borderWidth: Float = 0f,
    val borderColor: CaColor? = null,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationXDeg: Float = 0f,
    val rotationYDeg: Float = 0f,
    val rotationZDeg: Float = 0f,
    val blendMode: String? = null,
    val contentSrc: String? = null,
    val contentsGravity: String? = null,
    // CAEmitterLayer
    val emitterPosX: Float = 0f,
    val emitterPosY: Float = 0f,
    val emitterW: Float = 0f,
    val emitterH: Float = 0f,
    val emitterBirthRate: Float = 1f,
    val emitterCells: List<CaEmitterCellSpec> = emptyList(),
    // CATextLayer
    val textString: String? = null,
    val fontSize: Float = 24f,
    val textColor: CaColor? = null,
    val textAlignment: String = "center",
    // CAGradientLayer
    val gradientType: String = "axial",
    val gradientColors: List<CaColor> = emptyList(),
    val gradientStartX: Float = 0.5f,
    val gradientStartY: Float = 0f,
    val gradientEndX: Float = 0.5f,
    val gradientEndY: Float = 1f,
    // CAReplicatorLayer
    val instanceCount: Int = 1,
    val instanceOffsetX: Float = 0f,
    val instanceOffsetY: Float = 0f,
    val instanceRotZDeg: Float = 0f,
    val instanceAlphaOffset: Float = 0f,
    val animations: List<CaKeyframeAnim> = emptyList(),
    val sublayers: List<CaLayer> = emptyList()
)

data class CaSpringSpec(
    val stiffness: Float = 280f,
    val damping: Float = 32f,
    val mass: Float = 1.4f
)

data class CaParallaxRule(
    val layerName: String,
    val keyPath: String,
    val axis: String,
    val mapMinTo: Float,
    val mapMaxTo: Float
)

data class CaDocument(
    val role: String,
    val caDir: File,
    val rootLayer: CaLayer,
    val docWidth: Float,
    val docHeight: Float,
    val states: Map<PosterState, Map<String, Map<String, Float>>>,
    val transitions: Map<String, CaSpringSpec>,
    val lightStates: Map<PosterState, Map<String, Map<String, Float>>> = emptyMap(),
    val darkStates: Map<PosterState, Map<String, Map<String, Float>>> = emptyMap(),
    val parallaxRules: List<CaParallaxRule> = emptyList()
)

data class TendiesPackage(
    val id: String,
    val displayName: String,
    val rootDir: File,
    val documents: List<CaDocument>,
    val thumbnailPath: File?
)
