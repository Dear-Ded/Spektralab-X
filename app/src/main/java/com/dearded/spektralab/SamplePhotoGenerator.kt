package com.dearded.spektralab

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Zero-APK-bloat procedural ray-shaded optical test photograph ("拿样片试冲").
 *
 * Instead of flat vector shapes, renders a continuous per-pixel linear-light evening street scene
 * (`1440×960`, f/2.0 shallow depth-of-field optical simulation) featuring:
 * - Continuous Rayleigh-scattered dusk sky gradient with soft horizon haze;
 * - Out-of-focus tungsten café bokeh discs & neon reflections in linear light (triggers authentic
 *   red-orange CineStill 800T / Portra halation rings in the Vulkan engine);
 * - Rain-damped cobblestone foreground with specular golden reflections (Zone II–V shadow detail);
 * - Smooth 3D Lambertian + rim-lit portrait bust in natural human skin chromaticity + emerald
 *   foliage & crimson signage for DIR coupler separation and skin-guard verification;
 * - Complete EXIF metadata (`35mm f/2.0 1/250s ISO 200`, `DateTimeOriginal`).
 */
object SamplePhotoGenerator {
    private const val SAMPLE_FILE = "spektra_sample_street_v2.jpg"
    const val WIDTH = 1440
    const val HEIGHT = 960

    private val LIN_TO_SRGB = IntArray(4096) { i ->
        val x = (i / 4095.0).coerceIn(0.0, 1.0)
        val s = if (x <= 0.0031308) 12.92 * x else 1.055 * x.pow(1.0 / 2.4) - 0.055
        (s * 255.0).roundToInt().coerceIn(0, 255)
    }

    fun ensureSampleUri(context: Context): Uri {
        val dir = File(context.cacheDir, "sample").apply { mkdirs() }
        val file = File(dir, SAMPLE_FILE)
        if (!file.isFile || file.length() < 16_384L) {
            writeSampleJpeg(file)
        }
        return Uri.fromFile(file)
    }

    internal fun writeSampleJpeg(target: File) {
        val bmp = renderSampleBitmap(WIDTH, HEIGHT)
        try {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.outputStream().buffered().use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 94, out)) {
                    error("Failed to compress sample JPEG")
                }
            }
            runCatching {
                val exif = ExifInterface(tmp)
                exif.setAttribute(ExifInterface.TAG_MAKE, "SpektraLab")
                exif.setAttribute(ExifInterface.TAG_MODEL, "Sample 35mm")
                exif.setAttribute(ExifInterface.TAG_LENS_MODEL, "35mm f/2.0 Summicron")
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "35/1")
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, "35")
                exif.setAttribute(ExifInterface.TAG_F_NUMBER, "28/10")
                exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "1/250")
                exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "200")
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:05:16 17:42:00")
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                exif.saveAttributes()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } finally {
            bmp.recycle()
        }
    }

    private data class BokehLight(val cx: Float, val cy: Float, val r: Float, val lr: Float, val lg: Float, val lb: Float)

    internal fun renderSampleBitmap(w: Int = WIDTH, h: Int = HEIGHT): Bitmap {
        val pixels = IntArray(w * h)
        val invW = 1f / w.toFloat()
        val invH = 1f / h.toFloat()
        val aspect = w.toFloat() / h.toFloat()

        // Out-of-focus f/2.0 bokeh discs in linear RGB (bright enough to drive film shoulder & halation)
        val lights = arrayOf(
            BokehLight(0.22f, 0.52f, 0.030f, 1.35f, 0.86f, 0.36f),
            BokehLight(0.31f, 0.49f, 0.024f, 1.45f, 0.96f, 0.44f),
            BokehLight(0.39f, 0.53f, 0.028f, 1.30f, 0.78f, 0.30f),
            BokehLight(0.76f, 0.46f, 0.036f, 1.50f, 1.12f, 0.62f),
            BokehLight(0.85f, 0.51f, 0.026f, 0.28f, 0.95f, 0.88f), // cyan shopfront accent
            BokehLight(0.91f, 0.48f, 0.022f, 1.35f, 0.34f, 0.24f), // crimson neon accent
            BokehLight(0.14f, 0.47f, 0.020f, 1.25f, 0.82f, 0.38f),
        )

        fun toCode(lin: Float): Int {
            // Soft filmic camera-input knee above 1.0 linear so specular cores stay crisp near 252..255
            val mapped = lin / (1f + 0.16f * max(0f, lin - 0.75f))
            return LIN_TO_SRGB[(mapped.coerceIn(0f, 1f) * 4095f).toInt()]
        }

        for (py in 0 until h) {
            val v = (py + 0.5f) * invH
            val rowOff = py * w
            for (px in 0 until w) {
                val u = (px + 0.5f) * invW

                // 1. Background twilight sky + receding architectural street canyon + wet street
                var r: Float
                var g: Float
                var b: Float

                val horizon = 0.54f
                // Perspective street canyon walls (left warm sandstone cafe, right cool slate twilight shadow)
                val leftWallEdge = 0.44f - max(0f, horizon - v) * 0.52f
                val rightWallEdge = 0.70f + max(0f, horizon - v) * 0.48f

                if (v < horizon && u in leftWallEdge..rightWallEdge) {
                    // Rayleigh twilight sky gradient + warm golden sun glow near horizon
                    val t = (v / horizon).coerceIn(0f, 1f)
                    val sunDist = hypot((u - 0.63f) * aspect, v - 0.44f)
                    val sunGlow = exp(-sunDist * sunDist * 14f)
                    r = 0.035f + 0.58f * t.pow(1.7f) + 0.55f * sunGlow
                    g = 0.095f + 0.36f * t.pow(1.4f) + 0.36f * sunGlow
                    b = 0.260f + 0.16f * t + 0.14f * sunGlow
                } else if (v < 0.73f) {
                    if (u < 0.50f) {
                        // Left sunlit sandstone facade + deep emerald café canopy (v in 0.42..0.52)
                        val tex = 0.94f + 0.06f * sin(u * 95f) * cos(v * 70f)
                        if (v in 0.41f..0.51f && u < 0.43f) {
                            // Emerald green awning (tests green dye & DIR couplers)
                            val stripe = if (((u * 38f).toInt() and 1) == 0) 1.0f else 0.78f
                            r = 0.022f * stripe; g = 0.135f * stripe; b = 0.058f * stripe
                        } else if (v in 0.32f..0.38f && u in 0.08f..0.36f) {
                            // Warm vermilion vintage café sign
                            r = 0.38f * tex; g = 0.042f * tex; b = 0.032f * tex
                        } else if (v > 0.52f && u < 0.22f) {
                            // Lush foliage leaves in planter
                            val leaf = 0.7f + 0.3f * sin(u * 140f + sin(v * 90f))
                            r = 0.032f * leaf; g = 0.165f * leaf; b = 0.042f * leaf
                        } else {
                            // Warm sunlit architectural plaster with dark café window interior
                            val inWindow = v > 0.53f && u in 0.23f..0.42f
                            if (inWindow) {
                                r = 0.028f; g = 0.022f; b = 0.020f
                            } else {
                                val sunFalloff = (1.15f - v * 0.85f).coerceIn(0.35f, 1.1f)
                                r = 0.36f * sunFalloff * tex
                                g = 0.22f * sunFalloff * tex
                                b = 0.12f * sunFalloff * tex
                            }
                        }
                    } else {
                        // Right-side building in cool cobalt-slate shadow
                        val winGrid = sin(u * 110f) * sin(v * 85f)
                        val shade = if (winGrid > 0.45f) 0.65f else 1.0f
                        r = 0.028f * shade; g = 0.042f * shade; b = 0.078f * shade
                    }
                } else {
                    // Rain-wet cobblestone street with golden & cyan reflections
                    val depth = ((v - 0.73f) / 0.27f).coerceIn(0.02f, 1f)
                    val stoneU = u * (26f / (0.35f + depth))
                    val stoneV = depth * 18f
                    val mortar = abs(sin(stoneU * 3.14159f)) * abs(sin(stoneV * 3.14159f))
                    val stoneBump = (0.55f + 0.45f * mortar.pow(0.35f))
                    val warmRefl = exp(-((u - 0.32f) * (u - 0.32f)) * 18f) * (1f - depth * 0.4f)
                    val coolRefl = exp(-((u - 0.78f) * (u - 0.78f)) * 20f) * (1f - depth * 0.3f)
                    r = (0.024f + 0.22f * warmRefl + 0.03f * coolRefl) * stoneBump
                    g = (0.024f + 0.13f * warmRefl + 0.07f * coolRefl) * stoneBump
                    b = (0.028f + 0.05f * warmRefl + 0.12f * coolRefl) * stoneBump
                }

                // 2. Optical f/2.0 bokeh discs (soft spherical aberration rim + bright core)
                for (lt in lights) {
                    val dx = (u - lt.cx) * aspect
                    val dy = v - lt.cy
                    val d = hypot(dx, dy)
                    if (d < lt.r * 1.18f) {
                        val norm = d / lt.r
                        val disc = when {
                            norm < 0.86f -> 0.82f + 0.18f * norm * norm // slight optical cat's-eye rim
                            norm < 1.15f -> (1.15f - norm) / 0.29f * 0.85f
                            else -> 0f
                        }
                        r += lt.lr * disc
                        g += lt.lg * disc
                        b += lt.lb * disc
                    }
                }

                // 3. Smooth 3D-shaded foreground portrait subject (center-right, realistic skin tones & Rim light)
                // Head ellipsoid centered at (0.56, 0.48), shoulders below (0.56, 0.78)
                val headDx = (u - 0.56f) / 0.056f
                val headDy = (v - 0.485f) / 0.088f
                val headR2 = headDx * headDx + headDy * headDy

                val shDx = (u - 0.56f) / 0.135f
                val shDy = (v - 0.80f) / 0.22f
                val shR2 = shDx * shDx + shDy * shDy

                if (headR2 < 1.0f) {
                    val nz = sqrt(max(0f, 1f - headR2))
                    // Golden sunlight from upper-left-back (-0.55, -0.38, 0.74) + cool sky fill from right
                    val ndotl = max(0f, -0.52f * headDx - 0.34f * headDy + 0.78f * nz)
                    val rim = (1f - nz).pow(2.6f) * max(0f, -headDx * 0.6f - headDy * 0.4f + 0.5f)
                    val hairMask = headDy < -0.28f + 0.18f * headDx * headDx || (abs(headDx) > 0.78f && headDy < 0.15f)
                    if (hairMask) {
                        // Dark espresso hair with warm golden rim backlight
                        r = 0.022f + 0.36f * rim
                        g = 0.016f + 0.20f * rim
                        b = 0.015f + 0.08f * rim
                    } else {
                        // Physical human skin reflectance + subsurface scattering warmth at terminator
                        val sss = exp(-((ndotl - 0.32f) * (ndotl - 0.32f)) * 9f) * 0.12f
                        val lum = 0.16f + 0.66f * ndotl + 0.28f * rim
                        r = lum * 0.64f + sss * 0.45f
                        g = lum * 0.39f + sss * 0.14f
                        b = lum * 0.26f + 0.025f * (1f - ndotl)
                    }
                } else if (v > 0.55f && abs(u - 0.56f) < 0.022f && v < 0.63f) {
                    // Neck in soft warm chin shadow
                    val nx = (u - 0.56f) / 0.022f
                    val shade = 0.55f + 0.35f * (1f - nx) * 0.5f
                    r = 0.34f * shade; g = 0.20f * shade; b = 0.14f * shade
                } else if (shR2 < 1.0f && v >= 0.60f) {
                    // Indigo denim / wool coat shoulders with subtle weave & warm shoulder rim
                    val nz = sqrt(max(0f, 1f - shR2))
                    val weave = 0.93f + 0.07f * sin((u + v) * 260f)
                    val rim = (1f - nz).pow(2.2f) * max(0f, -shDx + 0.3f)
                    val lit = (0.28f + 0.55f * nz) * weave
                    r = 0.038f * lit + 0.22f * rim
                    g = 0.068f * lit + 0.14f * rim
                    b = 0.135f * lit + 0.06f * rim
                }

                // Subtle natural lens vignette (cos^4 falloff of a fast 35mm f/2.0 prime)
                val vr2 = (u - 0.5f) * (u - 0.5f) + (v - 0.5f) * (v - 0.5f)
                val vig = (1f - 0.42f * vr2).coerceIn(0.62f, 1f)
                val cr = toCode(r * vig)
                val cg = toCode(g * vig)
                val cb = toCode(b * vig)
                pixels[rowOff + px] = (0xFF shl 24) or (cr shl 16) or (cg shl 8) or cb
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
