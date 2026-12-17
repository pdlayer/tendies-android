package dev.tendies.android.caml

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.util.UUID

object CamlParser {

    fun parseDocument(caDir: File, role: String): CaDocument? {
        val mainCaml = File(caDir, "main.caml")
        if (!mainCaml.exists()) return null

        val parser = Xml.newPullParser()
        FileInputStream(mainCaml).use { fis ->
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(fis, "UTF-8")

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "CALayer") {
                    val states = mutableMapOf<PosterState, Map<String, Map<String, Float>>>()
                    val transitions = mutableMapOf<String, CaSpringSpec>()
                    val root = parseCALayer(parser, states, transitions)
                    val w = if (root.boundsW > 0f) root.boundsW else 390f
                    val h = if (root.boundsH > 0f) root.boundsH else 844f
                    return CaDocument(
                        role = role,
                        caDir = caDir,
                        rootLayer = root,
                        docWidth = w,
                        docHeight = h,
                        states = states,
                        transitions = transitions
                    )
                }
                event = parser.next()
            }
        }
        return null
    }

    private fun parseCALayer(
        parser: XmlPullParser,
        statesOut: MutableMap<PosterState, Map<String, Map<String, Float>>>,
        transitionsOut: MutableMap<String, CaSpringSpec>
    ): CaLayer {
        val id = parser.getAttributeValue(null, "id") ?: UUID.randomUUID().toString()
        val name = parser.getAttributeValue(null, "name") ?: "Layer"
        val bounds = parseFloatList(parser.getAttributeValue(null, "bounds"))
        val boundsW = bounds.getOrElse(2) { 0f }
        val boundsH = bounds.getOrElse(3) { 0f }

        val pos = parseFloatList(parser.getAttributeValue(null, "position"))
        val posX = pos.getOrElse(0) { boundsW / 2f }
        val posY = pos.getOrElse(1) { boundsH / 2f }

        val anchor = parseFloatList(parser.getAttributeValue(null, "anchorPoint"))
        val anchorX = anchor.getOrElse(0) { 0.5f }
        val anchorY = anchor.getOrElse(1) { 0.5f }

        val zPosition = parser.getAttributeValue(null, "zPosition")?.toFloatOrNull() ?: 0f
        val opacity = parser.getAttributeValue(null, "opacity")?.toFloatOrNull() ?: 1f
        val hidden = parseBool(parser.getAttributeValue(null, "hidden"), false)
        val geometryFlipped = parseBool(parser.getAttributeValue(null, "geometryFlipped"), false)
        val masksToBounds = parseBool(parser.getAttributeValue(null, "masksToBounds"), false)
        val cornerRadius = parser.getAttributeValue(null, "cornerRadius")?.toFloatOrNull() ?: 0f
        val bgColor = parseColor(parser.getAttributeValue(null, "backgroundColor"))

        var scaleX = parser.getAttributeValue(null, "transform.scale.x")?.toFloatOrNull()
            ?: parser.getAttributeValue(null, "transform.scale.xy")?.toFloatOrNull()
            ?: 1f
        var scaleY = parser.getAttributeValue(null, "transform.scale.y")?.toFloatOrNull()
            ?: parser.getAttributeValue(null, "transform.scale.xy")?.toFloatOrNull()
            ?: 1f
        var rotZ = parser.getAttributeValue(null, "transform.rotation.z")?.toFloatOrNull()?.let {
            Math.toDegrees(it.toDouble()).toFloat()
        } ?: 0f

        val transformAttr = parser.getAttributeValue(null, "transform")
        if (!transformAttr.isNullOrBlank()) {
            val scaleMatch = Regex("""scale\(\s*([-\d.]+)\s*,\s*([-\d.]+)""").find(transformAttr)
            if (scaleMatch != null) {
                scaleX = scaleMatch.groupValues[1].toFloatOrNull() ?: scaleX
                scaleY = scaleMatch.groupValues[2].toFloatOrNull() ?: scaleY
            }
            val rotMatch = Regex("""rotate\(\s*([-\d.]+)deg\s*\)""").find(transformAttr)
            if (rotMatch != null) {
                rotZ = rotMatch.groupValues[1].toFloatOrNull() ?: rotZ
            }
        }

        var contentSrc: String? = null
        val animations = mutableListOf<CaKeyframeAnim>()
        val sublayers = mutableListOf<CaLayer>()

        val layerDepth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == layerDepth)) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "contents" -> {
                        val directSrc = parser.getAttributeValue(null, "src")
                        if (!directSrc.isNullOrBlank()) {
                            contentSrc = directSrc
                            skipElement(parser)
                        } else {
                            contentSrc = parseContents(parser) ?: contentSrc
                        }
                    }
                    "animations" -> animations.addAll(parseAnimations(parser))
                    "sublayers" -> sublayers.addAll(parseSublayers(parser, statesOut, transitionsOut))
                    "states" -> parseStates(parser, statesOut)
                    "stateTransitions" -> parseStateTransitions(parser, transitionsOut)
                    else -> skipElement(parser)
                }
            }
            event = parser.next()
        }

        return CaLayer(
            id = id,
            name = name,
            boundsW = boundsW,
            boundsH = boundsH,
            posX = posX,
            posY = posY,
            anchorX = anchorX,
            anchorY = anchorY,
            zPosition = zPosition,
            opacity = opacity,
            hidden = hidden,
            geometryFlipped = geometryFlipped,
            masksToBounds = masksToBounds,
            cornerRadius = cornerRadius,
            backgroundColor = bgColor,
            scaleX = scaleX,
            scaleY = scaleY,
            rotationZDeg = rotZ,
            contentSrc = contentSrc,
            animations = animations,
            sublayers = sublayers
        )
    }

    private fun parseContents(parser: XmlPullParser): String? {
        val depth = parser.depth
        var src: String? = null
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "CGImage") {
                src = parser.getAttributeValue(null, "src") ?: src
            }
            event = parser.next()
        }
        return src
    }

    private fun parseSublayers(
        parser: XmlPullParser,
        statesOut: MutableMap<PosterState, Map<String, Map<String, Float>>>,
        transitionsOut: MutableMap<String, CaSpringSpec>
    ): List<CaLayer> {
        val result = mutableListOf<CaLayer>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "CALayer") {
                result.add(parseCALayer(parser, statesOut, transitionsOut))
            }
            event = parser.next()
        }
        return result
    }

    private fun parseAnimations(parser: XmlPullParser): List<CaKeyframeAnim> {
        val result = mutableListOf<CaKeyframeAnim>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "animation") {
                val type = parser.getAttributeValue(null, "type") ?: ""
                val keyPath = parser.getAttributeValue(null, "keyPath") ?: ""
                val duration = parser.getAttributeValue(null, "duration")?.toFloatOrNull() ?: 1f
                val repeatAttr = parser.getAttributeValue(null, "repeatCount") ?: "0"
                val repeatInf = repeatAttr.equals("inf", ignoreCase = true) ||
                    repeatAttr.equals("infinity", ignoreCase = true) ||
                    (repeatAttr.toFloatOrNull() ?: 0f) > 1e6f
                val repeatCount = if (repeatInf) Float.POSITIVE_INFINITY else (repeatAttr.toFloatOrNull() ?: 1f)
                val autoreverses = parseBool(parser.getAttributeValue(null, "autoreverses"), false)
                val speed = parser.getAttributeValue(null, "speed")?.toFloatOrNull() ?: 1f

                val images = mutableListOf<String>()
                val floats = mutableListOf<Float>()
                val animDepth = parser.depth
                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.depth == animDepth)) {
                    if (inner == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "CGImage" -> parser.getAttributeValue(null, "src")?.let { images.add(it) }
                            "real", "integer" -> parser.getAttributeValue(null, "value")?.toFloatOrNull()?.let { floats.add(it) }
                        }
                    }
                    inner = parser.next()
                }
                if (type == "CAKeyframeAnimation" && keyPath.isNotBlank()) {
                    result.add(
                        CaKeyframeAnim(
                            keyPath = keyPath,
                            duration = duration.coerceAtLeast(0.016f),
                            repeatInfinite = repeatInf,
                            repeatCount = repeatCount,
                            autoreverses = autoreverses,
                            speed = speed,
                            imageFrames = images,
                            floatValues = floats
                        )
                    )
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseStates(
        parser: XmlPullParser,
        statesOut: MutableMap<PosterState, Map<String, Map<String, Float>>>
    ) {
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "LKState") {
                val state = PosterState.fromCamlName(parser.getAttributeValue(null, "name"))
                val targetMap = mutableMapOf<String, MutableMap<String, Float>>()
                val stateDepth = parser.depth
                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.depth == stateDepth)) {
                    if (inner == XmlPullParser.START_TAG && parser.name == "LKStateSetValue") {
                        val targetId = parser.getAttributeValue(null, "targetId") ?: ""
                        val keyPath = parser.getAttributeValue(null, "keyPath") ?: ""
                        val svDepth = parser.depth
                        var valNum: Float? = null
                        var svEv = parser.next()
                        while (!(svEv == XmlPullParser.END_TAG && parser.depth == svDepth)) {
                            if (svEv == XmlPullParser.START_TAG && parser.name == "value") {
                                val raw = parser.getAttributeValue(null, "value")
                                valNum = when {
                                    raw == null -> null
                                    raw.equals("true", true) -> 1f
                                    raw.equals("false", true) -> 0f
                                    else -> raw.toFloatOrNull()
                                }
                            }
                            svEv = parser.next()
                        }
                        if (targetId.isNotBlank() && keyPath.isNotBlank() && valNum != null) {
                            targetMap.getOrPut(targetId) { mutableMapOf() }[keyPath] = valNum
                        }
                    }
                    inner = parser.next()
                }
                if (state != null) {
                    statesOut[state] = targetMap
                }
            }
            event = parser.next()
        }
    }

    private fun parseStateTransitions(
        parser: XmlPullParser,
        transitionsOut: MutableMap<String, CaSpringSpec>
    ) {
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "LKStateTransitionElement") {
                val targetId = parser.getAttributeValue(null, "targetId") ?: ""
                val key = parser.getAttributeValue(null, "key") ?: ""
                val elDepth = parser.depth
                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.depth == elDepth)) {
                    if (inner == XmlPullParser.START_TAG && parser.name == "animation") {
                        val stiffness = parser.getAttributeValue(null, "stiffness")?.toFloatOrNull() ?: 300f
                        val damping = parser.getAttributeValue(null, "damping")?.toFloatOrNull() ?: 38f
                        val mass = parser.getAttributeValue(null, "mass")?.toFloatOrNull() ?: 1.5f
                        if (targetId.isNotBlank() && key.isNotBlank()) {
                            transitionsOut["$targetId:$key"] = CaSpringSpec(stiffness, damping, mass)
                        }
                    }
                    inner = parser.next()
                }
            }
            event = parser.next()
        }
    }

    private fun skipElement(parser: XmlPullParser) {
        if (parser.eventType != XmlPullParser.START_TAG) return
        var depth = 1
        while (depth != 0) {
            when (parser.next()) {
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    private fun parseFloatList(raw: String?): List<Float> =
        raw?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toFloatOrNull() } ?: emptyList()

    private fun parseBool(raw: String?, default: Boolean): Boolean = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> default
    }

    private fun parseColor(raw: String?): CaColor? {
        val parts = parseFloatList(raw)
        if (parts.size < 3) return null
        return CaColor(parts[0], parts[1], parts[2], parts.getOrElse(3) { 1f })
    }
}
