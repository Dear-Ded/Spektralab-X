package com.dearded.spektralab.advisor.director

import com.dearded.spektralab.Catalog
import com.dearded.spektralab.Curve
import com.dearded.spektralab.CurvePoint
import com.dearded.spektralab.CurveSet
import com.dearded.spektralab.Edit
import com.dearded.spektralab.Look
import com.dearded.spektralab.MaskTone
import com.dearded.spektralab.Zone
import com.squareup.moshi.JsonReader
import okio.Buffer
import kotlin.math.roundToInt

data class DirectorStrip(
    val id: String,
    val title: String,
    val subtitle: String,
    val critique: String,
    val edit: Edit,
)

data class AnchorMaskSpec(
    val anchorId: String,
    val exposure: Double = 0.0,
    val contrast: Double = 0.0,
    val highlights: Double = 0.0,
    val shadows: Double = 0.0,
    val temperature: Double = 0.0,
    val inverted: Boolean = false,
)

data class DarkroomRecipeV4(
    val overallCritique: String,
    val strips: List<DirectorStrip>,
)

/**
 * Schema v4 parser and continuous `0%..150%` recipe interpolator for Spektra AI Director.
 * Enforces strict duplicate-key rejection, range clamping, and catalog validation.
 */
object DarkroomRecipeV4Parser {
    const val SCHEMA_VERSION = 4
    const val MAX_BYTES = 32 * 1024

    fun parse(
        jsonText: String,
        baseEdit: Edit,
        catalog: Catalog,
        analysis: OpticalAnalysis,
    ): DarkroomRecipeV4 {
        val cleaned = unwrapJsonFence(jsonText.trim())
        val bytes = cleaned.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "Recipe v4 payload out of bounds" }

        val root = JsonReader.of(Buffer().write(bytes)).use { reader ->
            val parsed = readNode(reader, 0)
            if (reader.peek() != JsonReader.Token.END_DOCUMENT) {
                throw IllegalArgumentException("Trailing tokens after Recipe v4 JSON")
            }
            parsed as? Map<*, *> ?: throw IllegalArgumentException("Recipe v4 root must be an object")
        }
        val ver = (root["schema_version"] as? Double)?.toInt()
        require(ver == SCHEMA_VERSION) { "Expected schema_version 4, got $ver" }

        val critique = (root["overall_critique"] as? String)?.trim()?.take(240).orEmpty()
        val rawStrips = root["strips"] as? List<*> ?: throw IllegalArgumentException("Missing strips array")
        require(rawStrips.size in 1..3) { "strips must contain 1..3 candidates" }

        val strips = rawStrips.mapIndexed { idx, item ->
            val m = item as? Map<*, *> ?: throw IllegalArgumentException("Strip $idx must be an object")
            val id = (m["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "strip_${idx + 1}"
            val title = (m["title"] as? String)?.trim()?.take(32)?.takeIf { it.isNotEmpty() } ?: "方案 ${idx + 1}"
            val stripCritique = (m["critique"] as? String)?.trim()?.take(180).orEmpty()

            val requestedFilm = (m["film_stock"] as? String)?.trim().orEmpty()
            val filmId = requestedFilm.takeIf { catalog.film(it) != null } ?: baseEdit.film
            val filmStock = catalog.film(filmId)
            val requestedPaper = (m["print_stock"] as? String)?.trim().orEmpty()
            val paperId = requestedPaper.takeIf {
                val p = catalog.paper(it)
                p != null && (filmStock == null || p.bw == filmStock.bw)
            } ?: filmStock?.targetPrint?.takeIf { catalog.paper(it) != null }
                ?: catalog.papers.firstOrNull { it.bw == (filmStock?.bw == true) }?.id
                ?: baseEdit.paper

            val exposureEv = num(m["exposure_ev"], baseEdit.exposureEv, -3.0, 3.0)
            val printExp = num(m["print_exposure"], baseEdit.printExposure, 0.5, 2.0)
            val yShift = num(m["y_shift"], baseEdit.yShift, -0.8, 0.8)
            val mShift = num(m["m_shift"], baseEdit.mShift, -0.8, 0.8)
            val grain = num(m["grain_amount"], baseEdit.grainAmount, 0.0, 2.0)
            val halation = num(m["halation_amount"], baseEdit.halationAmount, 0.0, 2.0)
            val filter = (m["camera_filter"] as? String)?.trim().orEmpty()
                .takeIf { it in Edit.CAMERA_FILTERS } ?: ""

            val lookObj = m["look"] as? Map<*, *>
            val baseLook = baseEdit.look
            val anchorMasksRaw = (m["anchor_masks"] as? List<*>).orEmpty()
            val resolvedMasks = anchorMasksRaw.mapNotNull { am ->
                val ao = am as? Map<*, *> ?: return@mapNotNull null
                val aid = (ao["anchor_id"] as? String)?.trim() ?: return@mapNotNull null
                val anchor = analysis.anchor(aid) ?: return@mapNotNull null
                val tone = MaskTone(
                    exposure = num(ao["exposure"], 0.0, -1.8, 1.8),
                    contrast = num(ao["contrast"], 0.0, -35.0, 35.0),
                    highlights = num(ao["highlights"], 0.0, -60.0, 60.0),
                    shadows = num(ao["shadows"], 0.0, -60.0, 60.0),
                    temperature = num(ao["temperature"], 0.0, -50.0, 50.0),
                )
                if (tone.neutral) null
                else anchor.toEditMask(tone, feather = 65.0, inverted = ao["inverted"] == true)
            }.take(3)

            val nextLook = baseLook.copy(
                exposure = num(lookObj?.get("exposure"), baseLook.exposure, -2.5, 2.5),
                contrast = num(lookObj?.get("contrast"), baseLook.contrast, -45.0, 45.0),
                highlights = num(lookObj?.get("highlights"), baseLook.highlights, -85.0, 85.0),
                shadows = num(lookObj?.get("shadows"), baseLook.shadows, -85.0, 85.0),
                temperature = num(lookObj?.get("temperature"), baseLook.temperature, -75.0, 75.0),
                tint = num(lookObj?.get("tint"), baseLook.tint, -75.0, 75.0),
                saturation = num(lookObj?.get("saturation"), baseLook.saturation, -75.0, 75.0),
                vibrance = num(lookObj?.get("vibrance"), baseLook.vibrance, -75.0, 75.0),
                fade = num(lookObj?.get("fade"), baseLook.fade, 0.0, 40.0),
                vignette = num(lookObj?.get("vignette"), baseLook.vignette, -45.0, 20.0),
                masks = (baseLook.masks.take(2) + resolvedMasks).take(4),
            )

            val edit = catalog.normalize(
                baseEdit.copy(
                    film = filmId,
                    paper = paperId,
                    noFilm = false,
                    scanFilm = filmStock?.positive == true,
                    exposureEv = exposureEv,
                    printExposure = printExp,
                    yShift = if (filmStock?.positive == true) 0.0 else yShift,
                    mShift = if (filmStock?.positive == true) 0.0 else mShift,
                    grainActive = grain > 0.02,
                    grainAmount = grain,
                    halationActive = halation > 0.02,
                    halationAmount = halation,
                    cameraFilter = filter,
                    look = nextLook,
                )
            )
            DirectorStrip(
                id = id,
                title = title,
                subtitle = filmStock?.label ?: filmId,
                critique = stripCritique.ifEmpty { critique },
                edit = edit,
            )
        }
        return DarkroomRecipeV4(overallCritique = critique, strips = strips)
    }

    /**
     * Smoothly interpolates every physical darkroom & Layer-2 parameter between
     * [base] (`0%`) and [target] (`100%`), supporting overdrive up to `150%`.
     */
    fun interpolateEdit(base: Edit, target: Edit, strengthPercent: Int, catalog: Catalog): Edit {
        val k = (strengthPercent.coerceIn(0, 150) / 100.0)
        if (k <= 0.001) return base
        fun lerp(a: Double, b: Double) = a + (b - a) * k
        fun lerpZone(a: Zone, b: Zone) = Zone(
            hue = if (k < 0.5 && b.neutral) a.hue else b.hue,
            sat = lerp(a.sat, b.sat).coerceIn(0.0, 100.0),
            lum = lerp(a.lum, b.lum).coerceIn(-100.0, 100.0),
        )
        fun lerpCurve(a: Curve, b: Curve): Curve {
            if (a.isIdentity && b.isIdentity) return Curve.IDENTITY
            val src = if (b.isIdentity) a else b
            return Curve(src.points.map { p ->
                val baseVal = if (a.isIdentity) p.x else p.y
                val tgtVal = if (b.isIdentity) p.x else p.y
                CurvePoint(p.x, (baseVal + (tgtVal - baseVal) * k).coerceIn(0.0, 1.0))
            })
        }

        val useTargetStock = strengthPercent >= 15
        val bl = base.look
        val tl = target.look
        val scaledMasks = tl.masks.map { m ->
            m.copy(amount = (m.amount * k.coerceAtMost(1.25)).coerceIn(0.0, 100.0))
        }
        val look = tl.copy(
            temperature = lerp(bl.temperature, tl.temperature).coerceIn(-100.0, 100.0),
            tint = lerp(bl.tint, tl.tint).coerceIn(-100.0, 100.0),
            exposure = lerp(bl.exposure, tl.exposure).coerceIn(-3.0, 3.0),
            contrast = lerp(bl.contrast, tl.contrast).coerceIn(-50.0, 50.0),
            brightness = lerp(bl.brightness, tl.brightness).coerceIn(-50.0, 50.0),
            saturation = lerp(bl.saturation, tl.saturation).coerceIn(-100.0, 100.0),
            vibrance = lerp(bl.vibrance, tl.vibrance).coerceIn(-100.0, 100.0),
            highlights = lerp(bl.highlights, tl.highlights).coerceIn(-100.0, 100.0),
            shadows = lerp(bl.shadows, tl.shadows).coerceIn(-100.0, 100.0),
            blackPoint = lerp(bl.blackPoint, tl.blackPoint).coerceIn(0.0, 50.0),
            whitePoint = lerp(bl.whitePoint, tl.whitePoint).coerceIn(0.0, 50.0),
            fade = lerp(bl.fade, tl.fade).coerceIn(0.0, 100.0),
            vignette = lerp(bl.vignette, tl.vignette).coerceIn(-100.0, 100.0),
            shadowZone = lerpZone(bl.shadowZone, tl.shadowZone),
            midZone = lerpZone(bl.midZone, tl.midZone),
            highlightZone = lerpZone(bl.highlightZone, tl.highlightZone),
            curves = CurveSet(
                rgb = lerpCurve(bl.curves.rgb, tl.curves.rgb),
                luma = lerpCurve(bl.curves.luma, tl.curves.luma),
                red = lerpCurve(bl.curves.red, tl.curves.red),
                green = lerpCurve(bl.curves.green, tl.curves.green),
                blue = lerpCurve(bl.curves.blue, tl.curves.blue),
            ),
            masks = if (useTargetStock) scaledMasks else bl.masks,
        )

        val chosen = if (useTargetStock) target else base
        return catalog.normalize(
            chosen.copy(
                exposureEv = round2(lerp(base.exposureEv, target.exposureEv).coerceIn(-4.0, 4.0)),
                printExposure = round2(lerp(base.printExposure, target.printExposure).coerceIn(0.2, 3.0)),
                yShift = round2(lerp(base.yShift, target.yShift).coerceIn(-1.0, 1.0)),
                mShift = round2(lerp(base.mShift, target.mShift).coerceIn(-1.0, 1.0)),
                grainAmount = round2(lerp(base.grainAmount, target.grainAmount).coerceIn(0.0, 2.0)),
                halationAmount = round2(lerp(base.halationAmount, target.halationAmount).coerceIn(0.0, 2.0)),
                look = look,
            )
        )
    }

    internal fun unwrapJsonFence(raw: String): String {
        if (!raw.startsWith("```")) return raw
        val firstNewline = raw.indexOf('\n')
        val body = if (firstNewline >= 0) raw.substring(firstNewline + 1) else raw.removePrefix("```")
        return body.removeSuffix("```").trim()
    }

    private fun num(v: Any?, fallback: Double, lo: Double, hi: Double): Double {
        val d = (v as? Number)?.toDouble() ?: return fallback
        return if (d.isFinite()) d.coerceIn(lo, hi) else fallback
    }

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    private fun readNode(reader: JsonReader, depth: Int): Any? {
        require(depth <= 16) { "JSON nesting too deep" }
        return when (reader.peek()) {
            JsonReader.Token.BEGIN_OBJECT -> {
                val map = LinkedHashMap<String, Any?>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(!map.containsKey(key)) { "Duplicate JSON key: $key" }
                    map[key] = readNode(reader, depth + 1)
                }
                reader.endObject()
                map
            }
            JsonReader.Token.BEGIN_ARRAY -> {
                val list = ArrayList<Any?>()
                reader.beginArray()
                while (reader.hasNext()) list += readNode(reader, depth + 1)
                reader.endArray()
                list
            }
            JsonReader.Token.STRING -> reader.nextString()
            JsonReader.Token.NUMBER -> reader.nextDouble().also { require(it.isFinite()) }
            JsonReader.Token.BOOLEAN -> reader.nextBoolean()
            JsonReader.Token.NULL -> reader.nextNull<Any>()
            else -> throw IllegalArgumentException("Unexpected JSON token")
        }
    }
}
