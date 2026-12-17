package com.pdlayer.tendies.caml

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.util.UUID

object CamlParser {

    private val LAYER_TAGS = mapOf(
        "CALayer" to LayerKind.BASIC,
        "CATextLayer" to LayerKind.TEXT,
        "CAGradientLayer" to LayerKind.GRADIENT,
        "CATransformLayer" to LayerKind.TRANSFORM,
        "CAReplicatorLayer" to LayerKind.REPLICATOR,
        "CAEmitterLayer" to LayerKind.EMITTER,
        "CABackdropLayer" to LayerKind.BACKDROP
    )

    private data class RawPropertyGroup(
        val layerName: String,
        val keyPath: String,
        val vSleep: Float?,
        val vLock: Float?,
        val vHome: Float?
    )

    fun parseDocument(caDir: File, role: String): CaDocument? {
        val mainCaml = File(caDir, "main.caml")
        if (!mainCaml.exists()) return null

        val parser = Xml.newPullParser()
        FileInputStream(mainCaml).use { fis ->
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(fis, "UTF-8")

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name in LAYER_TAGS) {
                    val rawStates = mutableMapOf<String, Pair<String?, Map<String, Map<String, Float>>>>()
                    val transitions = mutableMapOf<String, CaSpringSpec>()
                    val parallaxRules = mutableListOf<CaParallaxRule>()
                    val propGroups = mutableListOf<RawPropertyGroup>()
                    val root = parseCALayer(
                        parser,
                        LAYER_TAGS.getValue(parser.name),
                        rawStates,
                        transitions,
                        parallaxRules,
                        propGroups
                    )
                    val (defaultStates, lightStates, darkStates) = resolveStateInheritance(rawStates)
                    mergePropertyGroups(root, propGroups, defaultStates)
                    val w = if (root.boundsW > 0f) root.boundsW else 390f
                    val h = if (root.boundsH > 0f) root.boundsH else 844f
                    return CaDocument(
                        role = role,
                        caDir = caDir,
                        rootLayer = root,
                        docWidth = w,
                        docHeight = h,
                        states = defaultStates,
                        transitions = transitions,
                        lightStates = lightStates,
                        darkStates = darkStates,
                        parallaxRules = parallaxRules
                    )
                }
                event = parser.next()
            }
        }
        return null
    }

    private fun parseCALayer(
        parser: XmlPullParser,
        kind: LayerKind,
        rawStatesOut: MutableMap<String, Pair<String?, Map<String, Map<String, Float>>>>,
        transitionsOut: MutableMap<String, CaSpringSpec>,
        parallaxOut: MutableList<CaParallaxRule>,
        propGroupsOut: MutableList<RawPropertyGroup>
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
        val borderWidth = parser.getAttributeValue(null, "borderWidth")?.toFloatOrNull() ?: 0f
        val borderColor = parseColor(parser.getAttributeValue(null, "borderColor"))
        val contentsGravity = parser.getAttributeValue(null, "contentsGravity")

        var scaleX = parser.getAttributeValue(null, "transform.scale.x")?.toFloatOrNull()
            ?: parser.getAttributeValue(null, "transform.scale.xy")?.toFloatOrNull()
            ?: 1f
        var scaleY = parser.getAttributeValue(null, "transform.scale.y")?.toFloatOrNull()
            ?: parser.getAttributeValue(null, "transform.scale.xy")?.toFloatOrNull()
            ?: 1f
        var rotX = parser.getAttributeValue(null, "transform.rotation.x")?.toFloatOrNull()?.let {
            Math.toDegrees(it.toDouble()).toFloat()
        } ?: 0f
        var rotY = parser.getAttributeValue(null, "transform.rotation.y")?.toFloatOrNull()?.let {
            Math.toDegrees(it.toDouble()).toFloat()
        } ?: 0f
        var rotZ = parser.getAttributeValue(null, "transform.rotation.z")?.toFloatOrNull()?.let {
            Math.toDegrees(it.toDouble()).toFloat()
        } ?: 0f

        val transformAttr = parser.getAttributeValue(null, "transform")
        if (!transformAttr.isNullOrBlank()) {
            Regex("""scale\(\s*([-\d.]+)\s*,\s*([-\d.]+)""").find(transformAttr)?.let { m ->
                scaleX = m.groupValues[1].toFloatOrNull() ?: scaleX
                scaleY = m.groupValues[2].toFloatOrNull() ?: scaleY
            }
            Regex("""rotate\(\s*([-\d.]+)deg\s*\)""").find(transformAttr)?.let { m ->
                rotZ = m.groupValues[1].toFloatOrNull() ?: rotZ
            }
            Regex("""rotate\(\s*([-\d.]+)deg\s*,\s*0\s*,\s*1\s*,\s*0\s*\)""").find(transformAttr)?.let { m ->
                rotY = m.groupValues[1].toFloatOrNull() ?: rotY
            }
            Regex("""rotate\(\s*([-\d.]+)deg\s*,\s*1\s*,\s*0\s*,\s*0\s*\)""").find(transformAttr)?.let { m ->
                rotX = m.groupValues[1].toFloatOrNull() ?: rotX
            }
        }

        // CATextLayer attrs
        var textString = parser.getAttributeValue(null, "string")
        val fontSize = parser.getAttributeValue(null, "fontSize")?.toFloatOrNull() ?: 24f
        val textColor = parseColor(parser.getAttributeValue(null, "foregroundColor"))
        val textAlignment = parser.getAttributeValue(null, "alignmentMode") ?: "center"

        // CAGradientLayer attrs
        val gradientType = parser.getAttributeValue(null, "type") ?: "axial"
        val startPt = parseFloatList(parser.getAttributeValue(null, "startPoint"))
        val endPt = parseFloatList(parser.getAttributeValue(null, "endPoint"))
        val gradStartX = startPt.getOrElse(0) { 0.5f }
        val gradStartY = startPt.getOrElse(1) { 0f }
        val gradEndX = endPt.getOrElse(0) { 0.5f }
        val gradEndY = endPt.getOrElse(1) { 1f }
        val gradientColors = mutableListOf<CaColor>()

        // CAReplicatorLayer attrs
        val instanceCount = parser.getAttributeValue(null, "instanceCount")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val instanceAlphaOffset = parser.getAttributeValue(null, "instanceAlphaOffset")?.toFloatOrNull() ?: 0f
        var instanceOffsetX = 0f
        var instanceOffsetY = 0f
        var instanceRotZDeg = 0f
        parser.getAttributeValue(null, "instanceTransform")?.let { itAttr ->
            Regex("""translate\(\s*([-\d.]+)\s*,\s*([-\d.]+)""").find(itAttr)?.let { m ->
                instanceOffsetX = m.groupValues[1].toFloatOrNull() ?: 0f
                instanceOffsetY = m.groupValues[2].toFloatOrNull() ?: 0f
            }
            Regex("""rotate\(\s*([-\d.]+)deg\s*\)""").find(itAttr)?.let { m ->
                instanceRotZDeg = m.groupValues[1].toFloatOrNull() ?: 0f
            }
        }

        // CAEmitterLayer attrs
        val ePos = parseFloatList(parser.getAttributeValue(null, "emitterPosition"))
        val emitterPosX = ePos.getOrElse(0) { boundsW / 2f }
        val emitterPosY = ePos.getOrElse(1) { boundsH / 2f }
        val eSize = parseFloatList(parser.getAttributeValue(null, "emitterSize"))
        val emitterW = eSize.getOrElse(0) { boundsW }
        val emitterH = eSize.getOrElse(1) { boundsH }
        val emitterBirthRate = parser.getAttributeValue(null, "birthRate")?.toFloatOrNull() ?: 1f
        val emitterCells = mutableListOf<CaEmitterCellSpec>()

        var contentSrc: String? = null
        var blendMode: String? = null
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
                    "compositingFilter" -> {
                        blendMode = parser.getAttributeValue(null, "filter") ?: parser.getAttributeValue(null, "name")
                        skipElement(parser)
                    }
                    "string" -> {
                        textString = parser.getAttributeValue(null, "value") ?: readElementText(parser)
                    }
                    "colors" -> {
                        gradientColors.addAll(parseGradientColors(parser))
                    }
                    "emitterCells" -> {
                        emitterCells.addAll(parseEmitterCells(parser))
                    }
                    "animations" -> animations.addAll(parseAnimations(parser))
                    "sublayers" -> sublayers.addAll(
                        parseSublayers(parser, rawStatesOut, transitionsOut, parallaxOut, propGroupsOut)
                    )
                    "style" -> parseStyle(parser, parallaxOut, propGroupsOut)
                    "states" -> parseStates(parser, rawStatesOut)
                    "stateTransitions" -> parseStateTransitions(parser, transitionsOut)
                    else -> skipElement(parser)
                }
            }
            event = parser.next()
        }

        return CaLayer(
            id = id,
            name = name,
            kind = kind,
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
            borderWidth = borderWidth,
            borderColor = borderColor,
            scaleX = scaleX,
            scaleY = scaleY,
            rotationXDeg = rotX,
            rotationYDeg = rotY,
            rotationZDeg = rotZ,
            blendMode = blendMode,
            contentSrc = contentSrc,
            contentsGravity = contentsGravity,
            emitterPosX = emitterPosX,
            emitterPosY = emitterPosY,
            emitterW = emitterW,
            emitterH = emitterH,
            emitterBirthRate = emitterBirthRate,
            emitterCells = emitterCells,
            textString = textString,
            fontSize = fontSize,
            textColor = textColor,
            textAlignment = textAlignment,
            gradientType = gradientType,
            gradientColors = gradientColors,
            gradientStartX = gradStartX,
            gradientStartY = gradStartY,
            gradientEndX = gradEndX,
            gradientEndY = gradEndY,
            instanceCount = instanceCount,
            instanceOffsetX = instanceOffsetX,
            instanceOffsetY = instanceOffsetY,
            instanceRotZDeg = instanceRotZDeg,
            instanceAlphaOffset = instanceAlphaOffset,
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

    private fun parseGradientColors(parser: XmlPullParser): List<CaColor> {
        val result = mutableListOf<CaColor>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "CGColor") {
                parseColor(parser.getAttributeValue(null, "value"))?.let { result.add(it) }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseSublayers(
        parser: XmlPullParser,
        rawStatesOut: MutableMap<String, Pair<String?, Map<String, Map<String, Float>>>>,
        transitionsOut: MutableMap<String, CaSpringSpec>,
        parallaxOut: MutableList<CaParallaxRule>,
        propGroupsOut: MutableList<RawPropertyGroup>
    ): List<CaLayer> {
        val result = mutableListOf<CaLayer>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name in LAYER_TAGS) {
                result.add(
                    parseCALayer(
                        parser,
                        LAYER_TAGS.getValue(parser.name),
                        rawStatesOut,
                        transitionsOut,
                        parallaxOut,
                        propGroupsOut
                    )
                )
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
            if (event == XmlPullParser.START_TAG && (parser.name == "animation" || parser.name == "p")) {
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
                val additive = parseBool(parser.getAttributeValue(null, "additive"), false)
                val fromVal = parser.getAttributeValue(null, "fromValue")?.toFloatOrNull()
                val toVal = parser.getAttributeValue(null, "toValue")?.toFloatOrNull()

                val images = mutableListOf<String>()
                val floats = mutableListOf<Float>()
                val keyTimes = mutableListOf<Float>()
                var inKeyTimes = false
                val animDepth = parser.depth
                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.depth == animDepth)) {
                    if (inner == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "keyTimes" -> inKeyTimes = true
                            "CGImage" -> parser.getAttributeValue(null, "src")?.let { images.add(it) }
                            "real", "integer" -> {
                                val v = parser.getAttributeValue(null, "value")?.toFloatOrNull()
                                if (v != null) {
                                    if (inKeyTimes) keyTimes.add(v) else floats.add(v)
                                }
                            }
                        }
                    } else if (inner == XmlPullParser.END_TAG && parser.name == "keyTimes") {
                        inKeyTimes = false
                    }
                    inner = parser.next()
                }
                if (type == "CABasicAnimation" && keyPath.isNotBlank() && fromVal != null && toVal != null) {
                    result.add(
                        CaKeyframeAnim(
                            keyPath = keyPath,
                            duration = duration.coerceAtLeast(0.016f),
                            repeatInfinite = repeatInf,
                            repeatCount = repeatCount,
                            autoreverses = autoreverses,
                            speed = speed,
                            additive = additive,
                            floatValues = listOf(fromVal, toVal)
                        )
                    )
                } else if (type == "CAKeyframeAnimation" && keyPath.isNotBlank()) {
                    result.add(
                        CaKeyframeAnim(
                            keyPath = keyPath,
                            duration = duration.coerceAtLeast(0.016f),
                            repeatInfinite = repeatInf,
                            repeatCount = repeatCount,
                            autoreverses = autoreverses,
                            speed = speed,
                            additive = additive,
                            imageFrames = images,
                            floatValues = floats,
                            keyTimes = keyTimes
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
        rawStatesOut: MutableMap<String, Pair<String?, Map<String, Map<String, Float>>>>
    ) {
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "LKState") {
                val stateName = parser.getAttributeValue(null, "name")
                val basedOn = parser.getAttributeValue(null, "basedOn")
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
                if (!stateName.isNullOrBlank()) {
                    rawStatesOut[stateName] = basedOn to targetMap
                }
            }
            event = parser.next()
        }
    }

    private fun parseEmitterCells(parser: XmlPullParser): List<CaEmitterCellSpec> {
        val cells = mutableListOf<CaEmitterCellSpec>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "CAEmitterCell") {
                val birthRate = parser.getAttributeValue(null, "birthRate")?.toFloatOrNull() ?: 8f
                val lifetime = parser.getAttributeValue(null, "lifetime")?.toFloatOrNull() ?: 5f
                val lifetimeRange = parser.getAttributeValue(null, "lifetimeRange")?.toFloatOrNull() ?: 0f
                val velocity = parser.getAttributeValue(null, "velocity")?.toFloatOrNull() ?: 40f
                val velocityRange = parser.getAttributeValue(null, "velocityRange")?.toFloatOrNull() ?: 0f
                val emissionLong = parser.getAttributeValue(null, "emissionLongitude")?.toFloatOrNull() ?: -1.5708f
                val emissionRange = parser.getAttributeValue(null, "emissionRange")?.toFloatOrNull() ?: 0.3f
                val scale = parser.getAttributeValue(null, "scale")?.toFloatOrNull() ?: 0.15f
                val scaleRange = parser.getAttributeValue(null, "scaleRange")?.toFloatOrNull() ?: 0f
                val alphaRange = parser.getAttributeValue(null, "alphaRange")?.toFloatOrNull() ?: 0f
                val alphaSpeed = parser.getAttributeValue(null, "alphaSpeed")?.toFloatOrNull() ?: 0f
                val xAccel = parser.getAttributeValue(null, "xAcceleration")?.toFloatOrNull() ?: 0f
                val yAccel = parser.getAttributeValue(null, "yAcceleration")?.toFloatOrNull() ?: 0f
                var color: CaColor? = null
                var src: String? = null
                val cDepth = parser.depth
                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.depth == cDepth)) {
                    if (inner == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "color" -> {
                                val base = parseColor(parser.getAttributeValue(null, "value"))
                                val op = parser.getAttributeValue(null, "opacity")?.toFloatOrNull()
                                if (base != null) {
                                    color = if (op != null) base.copy(a = op) else base
                                }
                            }
                            "contents" -> {
                                val direct = parser.getAttributeValue(null, "src")
                                src = direct ?: parseContents(parser) ?: src
                            }
                        }
                    }
                    inner = parser.next()
                }
                cells.add(
                    CaEmitterCellSpec(
                        birthRate = birthRate,
                        lifetime = lifetime.coerceAtLeast(0.1f),
                        lifetimeRange = lifetimeRange,
                        velocity = velocity,
                        velocityRange = velocityRange,
                        emissionLongitude = emissionLong,
                        emissionRange = emissionRange,
                        scale = scale,
                        scaleRange = scaleRange,
                        alphaRange = alphaRange,
                        alphaSpeed = alphaSpeed,
                        xAcceleration = xAccel,
                        yAcceleration = yAccel,
                        color = color,
                        contentSrc = src
                    )
                )
            }
            event = parser.next()
        }
        return cells
    }

    private fun parseStyle(
        parser: XmlPullParser,
        parallaxOut: MutableList<CaParallaxRule>,
        propGroupsOut: MutableList<RawPropertyGroup>
    ) {
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "wallpaperParallaxGroups" -> parseParallaxGroups(parser, parallaxOut)
                    "wallpaperPropertyGroups" -> parsePropertyGroups(parser, propGroupsOut)
                    else -> skipElement(parser)
                }
            }
            event = parser.next()
        }
    }

    private fun parseParallaxGroups(parser: XmlPullParser, out: MutableList<CaParallaxRule>) {
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "NSDictionary") {
                val dict = readNsDictionary(parser)
                val layerName = dict["layerName"] ?: ""
                val keyPath = dict["keyPath"] ?: ""
                val axis = dict["axis"] ?: "x"
                val minTo = dict["mapMinTo"]?.toFloatOrNull() ?: 0f
                val maxTo = dict["mapMaxTo"]?.toFloatOrNull() ?: 0f
                if (layerName.isNotBlank() && keyPath.isNotBlank()) {
                    out.add(CaParallaxRule(layerName, keyPath, axis, minTo, maxTo))
                }
            }
            event = parser.next()
        }
    }

    private fun parsePropertyGroups(parser: XmlPullParser, out: MutableList<RawPropertyGroup>) {
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG && parser.name == "NSDictionary") {
                val dict = readNsDictionary(parser)
                val layerName = dict["layerName"] ?: ""
                val keyPath = dict["keyPath"] ?: ""
                val vSleep = dict["v_sleep"]?.toFloatOrNull()
                val vLock = dict["v_lock"]?.toFloatOrNull()
                val vHome = dict["v_home"]?.toFloatOrNull()
                if (layerName.isNotBlank() && keyPath.isNotBlank()) {
                    out.add(RawPropertyGroup(layerName, keyPath, vSleep, vLock, vHome))
                }
            }
            event = parser.next()
        }
    }

    private fun readNsDictionary(parser: XmlPullParser): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.START_TAG) {
                val key = parser.name
                val v = parser.getAttributeValue(null, "value")
                if (v != null) {
                    result[key] = v
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun mergePropertyGroups(
        root: CaLayer,
        propGroups: List<RawPropertyGroup>,
        defaultStates: MutableMap<PosterState, MutableMap<String, MutableMap<String, Float>>>
    ) {
        if (propGroups.isEmpty()) return
        val byName = mutableMapOf<String, MutableList<Triple<String, Float, Float>>>()
        fun collect(layer: CaLayer, accOffX: Float, accOffY: Float) {
            byName.getOrPut(layer.name) { mutableListOf() }.add(Triple(layer.id, accOffX, accOffY))
            val childOffX = accOffX + (layer.boundsW * layer.anchorX - layer.posX)
            val childOffY = accOffY + (layer.boundsH * layer.anchorY - layer.posY)
            for (sub in layer.sublayers) {
                collect(sub, childOffX, childOffY)
            }
        }
        collect(root, 0f, 0f)

        for (pg in propGroups) {
            val targets = byName[pg.layerName] ?: continue
            for ((layerId, offX, offY) in targets) {
                fun adj(v: Float): Float = when (pg.keyPath) {
                    "position.x" -> v + offX
                    "position.y" -> v + offY
                    else -> v
                }
                pg.vSleep?.let { v ->
                    defaultStates.getOrPut(PosterState.SLEEP) { mutableMapOf() }
                        .getOrPut(layerId) { mutableMapOf() }
                        .putIfAbsent(pg.keyPath, adj(v))
                }
                pg.vLock?.let { v ->
                    defaultStates.getOrPut(PosterState.LOCKED) { mutableMapOf() }
                        .getOrPut(layerId) { mutableMapOf() }
                        .putIfAbsent(pg.keyPath, adj(v))
                }
                pg.vHome?.let { v ->
                    defaultStates.getOrPut(PosterState.UNLOCK) { mutableMapOf() }
                        .getOrPut(layerId) { mutableMapOf() }
                        .putIfAbsent(pg.keyPath, adj(v))
                }
            }
        }
    }

    private fun resolveStateInheritance(
        raw: Map<String, Pair<String?, Map<String, Map<String, Float>>>>
    ): Triple<
        MutableMap<PosterState, MutableMap<String, MutableMap<String, Float>>>,
        MutableMap<PosterState, MutableMap<String, MutableMap<String, Float>>>,
        MutableMap<PosterState, MutableMap<String, MutableMap<String, Float>>>
    > {
        val defaults = mutableMapOf<PosterState, MutableMap<String, MutableMap<String, Float>>>()
        val lights = mutableMapOf<PosterState, MutableMap<String, MutableMap<String, Float>>>()
        val darks = mutableMapOf<PosterState, MutableMap<String, MutableMap<String, Float>>>()

        for ((name, _) in raw) {
            val norm = name.trim().lowercase()
            val (targetMap, ps) = when (norm) {
                "sleep" -> defaults to PosterState.SLEEP
                "locked" -> defaults to PosterState.LOCKED
                "unlock" -> defaults to PosterState.UNLOCK
                "sleep light" -> lights to PosterState.SLEEP
                "locked light" -> lights to PosterState.LOCKED
                "unlock light" -> lights to PosterState.UNLOCK
                "sleep dark" -> darks to PosterState.SLEEP
                "locked dark" -> darks to PosterState.LOCKED
                "unlock dark" -> darks to PosterState.UNLOCK
                else -> continue
            }
            val merged = mutableMapOf<String, MutableMap<String, Float>>()
            val chain = mutableListOf<String>()
            var cur: String? = name
            val visited = mutableSetOf<String>()
            while (cur != null && visited.add(cur)) {
                chain.add(cur)
                cur = raw[cur]?.first
            }
            for (sName in chain.asReversed()) {
                val overrides = raw[sName]?.second ?: continue
                for ((tid, props) in overrides) {
                    merged.getOrPut(tid) { mutableMapOf() }.putAll(props)
                }
            }
            targetMap[ps] = merged
        }
        return Triple(defaults, lights, darks)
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
                        val stiffness = parser.getAttributeValue(null, "stiffness")?.toFloatOrNull() ?: 75f
                        val damping = parser.getAttributeValue(null, "damping")?.toFloatOrNull() ?: 21f
                        val mass = parser.getAttributeValue(null, "mass")?.toFloatOrNull() ?: 1.8f
                        if (targetId.isNotBlank() && key.isNotBlank()) {
                            val spec = CaSpringSpec(stiffness, damping, mass)
                            if (key == "transform.scale.xy") {
                                transitionsOut["$targetId:transform.scale.x"] = spec
                                transitionsOut["$targetId:transform.scale.y"] = spec
                            } else {
                                transitionsOut["$targetId:$key"] = spec
                            }
                        }
                    }
                    inner = parser.next()
                }
            }
            event = parser.next()
        }
    }

    private fun readElementText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        val depth = parser.depth
        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.depth == depth)) {
            if (event == XmlPullParser.TEXT) sb.append(parser.text)
            event = parser.next()
        }
        return sb.toString()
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
