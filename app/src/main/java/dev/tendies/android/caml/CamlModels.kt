package dev.tendies.android.caml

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
    val imageFrames: List<String> = emptyList(),
    val floatValues: List<Float> = emptyList()
)

data class CaLayer(
    val id: String,
    val name: String,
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
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationZDeg: Float = 0f,
    val contentSrc: String? = null,
    val animations: List<CaKeyframeAnim> = emptyList(),
    val sublayers: List<CaLayer> = emptyList()
)

data class CaSpringSpec(
    val stiffness: Float = 300f,
    val damping: Float = 38f,
    val mass: Float = 1.5f
)

data class CaDocument(
    val role: String,
    val caDir: File,
    val rootLayer: CaLayer,
    val docWidth: Float,
    val docHeight: Float,
    val states: Map<PosterState, Map<String, Map<String, Float>>>,
    val transitions: Map<String, CaSpringSpec>
)

data class TendiesPackage(
    val id: String,
    val displayName: String,
    val rootDir: File,
    val documents: List<CaDocument>,
    val thumbnailPath: File?
)
