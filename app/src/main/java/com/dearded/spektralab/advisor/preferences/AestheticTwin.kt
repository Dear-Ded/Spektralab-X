package com.dearded.spektralab.advisor.preferences

import android.content.Context
import android.content.SharedPreferences
import com.dearded.spektralab.Catalog
import com.dearded.spektralab.Edit
import com.dearded.spektralab.tr
import com.dearded.spektralab.advisor.director.DirectorStrip
import com.dearded.spektralab.advisor.director.OnDeviceOpticalAnalyzer
import com.dearded.spektralab.advisor.director.OpticalAnalysis
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Local on-device print preference memory.
 *
 * Learns an 8-dimensional Exponential Moving Average (EMA, alpha = 0.18) of the user's
 * accepted/exported film & print choices (`exposureEv`, `yShift`, `mShift`, `contrast`,
 * `saturation`, `fade`, `grainAmount`, `halationAmount`) plus decayed stock affinity.
 * Unlocks a personalized darkroom strip once [sampleCount] >= [MIN_SAMPLES].
 */
class AestheticTwin(private val prefs: SharedPreferences) {

    data class Profile(
        val sampleCount: Int,
        val exposureEv: Double,
        val yShift: Double,
        val mShift: Double,
        val contrast: Double,
        val saturation: Double,
        val fade: Double,
        val grainAmount: Double,
        val halationAmount: Double,
        val favoriteColorFilm: String,
        val favoriteBwFilm: String,
    ) {
        val unlocked: Boolean get() = sampleCount >= MIN_SAMPLES
    }

    fun observe(edit: Edit, catalog: Catalog? = null, alpha: Double = DEFAULT_ALPHA) {
        if (edit.noFilm) return
        val a = alpha.coerceIn(0.05, 0.5)
        val n = prefs.getInt(KEY_COUNT, 0)
        val look = edit.look.resolved()
        val exp = edit.exposureEv.coerceIn(-2.0, 2.0)
        val y = edit.yShift.coerceIn(-0.6, 0.6)
        val m = edit.mShift.coerceIn(-0.6, 0.6)
        val con = look.contrast.coerceIn(-40.0, 40.0)
        val sat = look.saturation.coerceIn(-40.0, 40.0)
        val fade = look.fade.coerceIn(0.0, 40.0)
        val grain = (if (edit.grainActive) edit.grainAmount else 0.0).coerceIn(0.0, 2.0)
        val hal = (if (edit.halationActive) edit.halationAmount else 0.0).coerceIn(0.0, 2.0)

        val nextExp = if (n == 0) exp else lerp(prefs.getFloat(KEY_EXP, 0f).toDouble(), exp, a)
        val nextY = if (n == 0) y else lerp(prefs.getFloat(KEY_Y, 0f).toDouble(), y, a)
        val nextM = if (n == 0) m else lerp(prefs.getFloat(KEY_M, 0f).toDouble(), m, a)
        val nextCon = if (n == 0) con else lerp(prefs.getFloat(KEY_CON, 0f).toDouble(), con, a)
        val nextSat = if (n == 0) sat else lerp(prefs.getFloat(KEY_SAT, 0f).toDouble(), sat, a)
        val nextFade = if (n == 0) fade else lerp(prefs.getFloat(KEY_FADE, 0f).toDouble(), fade, a)
        val nextGrain = if (n == 0) grain else lerp(prefs.getFloat(KEY_GRAIN, 1f).toDouble(), grain, a)
        val nextHal = if (n == 0) hal else lerp(prefs.getFloat(KEY_HAL, 1f).toDouble(), hal, a)

        val scores = readScores()
        for (k in scores.keys.toList()) {
            val decayed = scores.getValue(k) * 0.88
            if (decayed < 0.05) scores.remove(k) else scores[k] = decayed
        }
        if (edit.film.isNotBlank()) {
            scores[edit.film] = (scores[edit.film] ?: 0.0) + 1.0
        }
        val isBw = catalog?.film(edit.film)?.bw ?: edit.monoPrint
        val scoreJson = JSONObject().apply {
            for ((k, v) in scores) put(k, v)
        }.toString()

        val editor = prefs.edit()
            .putInt(KEY_COUNT, n + 1)
            .putFloat(KEY_EXP, nextExp.toFloat())
            .putFloat(KEY_Y, nextY.toFloat())
            .putFloat(KEY_M, nextM.toFloat())
            .putFloat(KEY_CON, nextCon.toFloat())
            .putFloat(KEY_SAT, nextSat.toFloat())
            .putFloat(KEY_FADE, nextFade.toFloat())
            .putFloat(KEY_GRAIN, nextGrain.toFloat())
            .putFloat(KEY_HAL, nextHal.toFloat())
            .putString(KEY_SCORES, scoreJson)

        val bestStock = scores.entries
            .filter { (id, _) ->
                val stockBw = catalog?.film(id)?.bw
                stockBw == null || stockBw == isBw
            }
            .maxByOrNull { it.value }?.key ?: edit.film
        if (isBw) editor.putString(KEY_FAV_BW, bestStock) else editor.putString(KEY_FAV_COLOR, bestStock)
        editor.apply()
    }

    fun profile(): Profile = Profile(
        sampleCount = prefs.getInt(KEY_COUNT, 0),
        exposureEv = prefs.getFloat(KEY_EXP, 0f).toDouble(),
        yShift = prefs.getFloat(KEY_Y, 0f).toDouble(),
        mShift = prefs.getFloat(KEY_M, 0f).toDouble(),
        contrast = prefs.getFloat(KEY_CON, 0f).toDouble(),
        saturation = prefs.getFloat(KEY_SAT, 0f).toDouble(),
        fade = prefs.getFloat(KEY_FADE, 0f).toDouble(),
        grainAmount = prefs.getFloat(KEY_GRAIN, 0.9f).toDouble(),
        halationAmount = prefs.getFloat(KEY_HAL, 0.9f).toDouble(),
        favoriteColorFilm = prefs.getString(KEY_FAV_COLOR, "kodak_portra_400").orEmpty().ifBlank { "kodak_portra_400" },
        favoriteBwFilm = prefs.getString(KEY_FAV_BW, "ilford_hp5_plus_400").orEmpty().ifBlank { "ilford_hp5_plus_400" },
    )

    fun reset() {
        prefs.edit().clear().apply()
    }

    /**
     * Synthesizes a personalized darkroom strip combining 45% optical auto-rescue for this
     * specific photo with 55% of the user's learned film stock & tonal preferences.
     */
    fun buildPersonalStrip(
        analysis: OpticalAnalysis,
        baseEdit: Edit,
        catalog: Catalog,
        title: String = tr("常用偏好"),
    ): DirectorStrip? {
        val p = profile()
        if (!p.unlocked) return null
        val rescued = OnDeviceOpticalAnalyzer.computeAutoPrinterLights(analysis, baseEdit, catalog)
        val filmId = catalog.film(p.favoriteColorFilm)?.id
            ?: catalog.film(rescued.film)?.id
            ?: baseEdit.film
        val stock = catalog.film(filmId)
        val paperId = stock?.targetPrint?.takeIf { catalog.paper(it) != null }
            ?: catalog.papers.firstOrNull { it.bw == (stock?.bw == true) }?.id
            ?: rescued.paper

        val blendedExp = round2((rescued.exposureEv * 0.55 + p.exposureEv * 0.45).coerceIn(-2.0, 2.0))
        val blendedY = if (stock?.positive == true || stock?.bw == true) 0.0
            else round2((rescued.yShift * 0.45 + p.yShift * 0.55).coerceIn(-0.5, 0.5))
        val blendedM = if (stock?.positive == true || stock?.bw == true) 0.0
            else round2((rescued.mShift * 0.45 + p.mShift * 0.55).coerceIn(-0.4, 0.4))
        val nextLook = rescued.look.copy(
            contrast = round1((rescued.look.contrast * 0.4 + p.contrast * 0.6).coerceIn(-35.0, 35.0)),
            saturation = if (stock?.bw == true) 0.0
                else round1((rescued.look.saturation * 0.4 + p.saturation * 0.6).coerceIn(-35.0, 35.0)),
            fade = round1((rescued.look.fade * 0.35 + p.fade * 0.65).coerceIn(0.0, 35.0)),
        )
        val finalEdit = catalog.normalize(
            rescued.copy(
                film = filmId,
                paper = paperId,
                noFilm = false,
                scanFilm = stock?.positive == true,
                digitalIntermediate = false,
                exposureEv = blendedExp,
                yShift = blendedY,
                mShift = blendedM,
                grainActive = p.grainAmount > 0.05,
                grainAmount = round2(p.grainAmount.coerceIn(0.0, 2.0)),
                halationActive = p.halationAmount > 0.05,
                halationAmount = round2(p.halationAmount.coerceIn(0.0, 2.0)),
                look = nextLook,
            )
        )
        val stockLabel = stock?.label ?: filmId
        return DirectorStrip(
            id = "personal_twin",
            title = title,
            subtitle = stockLabel,
            critique = tr("结合最近 {0} 次保存记录（常用 {1}），配平当前光线并延续你的调色习惯。", p.sampleCount, stockLabel),
            edit = finalEdit,
        )
    }

    private fun readScores(): MutableMap<String, Double> {
        val raw = prefs.getString(KEY_SCORES, null) ?: return LinkedHashMap()
        return runCatching {
            val o = JSONObject(raw)
            val map = LinkedHashMap<String, Double>()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optDouble(k, 0.0)
                if (v.isFinite() && v > 0.0) map[k] = v
            }
            map
        }.getOrDefault(LinkedHashMap())
    }

    companion object {
        const val PREFS_NAME = "aesthetic_twin"
        const val MIN_SAMPLES = 3
        const val DEFAULT_ALPHA = 0.18

        private const val KEY_COUNT = "count"
        private const val KEY_EXP = "exp_ev"
        private const val KEY_Y = "y_shift"
        private const val KEY_M = "m_shift"
        private const val KEY_CON = "contrast"
        private const val KEY_SAT = "saturation"
        private const val KEY_FADE = "fade"
        private const val KEY_GRAIN = "grain"
        private const val KEY_HAL = "halation"
        private const val KEY_SCORES = "stock_scores"
        private const val KEY_FAV_COLOR = "fav_color"
        private const val KEY_FAV_BW = "fav_bw"

        fun of(context: Context): AestheticTwin =
            AestheticTwin(context.applicationContext.getSharedPreferences(PREFS_NAME, 0))

        private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
        private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
        private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
    }
}
