package com.dearded.spektralab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dearded.spektralab.advisor.director.OnDeviceOpticalAnalyzer
import com.dearded.spektralab.advisor.director.ReferenceColorMatcher
import com.dearded.spektralab.advisor.director.SceneMood
import com.dearded.spektralab.advisor.preferences.AestheticTwin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class V05FeaturesTest {

    private val catalog = Catalog(
        films = listOf(
            Stock("kodak_portra_400", "Kodak Portra 400", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("kodak_gold_200", "Kodak Gold 200", positive = false, bw = false, targetPrint = "kodak_portra_endura"),
            Stock("kodak_ultramax_400", "Kodak UltraMax 400", positive = false, bw = false, targetPrint = "kodak_supra_endura"),
            Stock("cinestill_800t", "CineStill 800T", positive = false, bw = false, targetPrint = "kodak_2383"),
            Stock("fujifilm_pro_400h", "Fujifilm Pro 400H", positive = false, bw = false, targetPrint = "fujifilm_crystal_archive_typeii"),
            Stock("fujifilm_velvia_100", "Fujifilm Velvia 100", positive = true, bw = false, targetPrint = null),
            Stock("kodak_ektachrome_100", "Kodak Ektachrome 100", positive = true, bw = false, targetPrint = null),
            Stock("fujifilm_neopan_acros_100_ii", "Fujifilm Neopan Acros 100 II", positive = false, bw = true, targetPrint = "ilford_multigrade_iv_rc"),
            Stock("ilford_hp5_plus_400", "Ilford HP5 Plus 400", positive = false, bw = true, targetPrint = "ilford_multigrade_iv_rc"),
        ),
        papers = listOf(
            Stock("kodak_supra_endura", "Kodak Supra Endura", positive = false, bw = false, targetPrint = null),
            Stock("kodak_portra_endura", "Kodak Portra Endura", positive = false, bw = false, targetPrint = null),
            Stock("kodak_2383", "Kodak 2383", positive = false, bw = false, targetPrint = null),
            Stock("fujifilm_crystal_archive_typeii", "Fujifilm Crystal Archive Type II", positive = false, bw = false, targetPrint = null),
            Stock("ilford_multigrade_iv_rc", "Ilford Multigrade IV RC", positive = false, bw = true, targetPrint = null),
        ),
    )

    @Test
    fun samplePhotoGeneratorWritesValidJpegWithRichExifAndZeroAssetBloat() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uri = SamplePhotoGenerator.ensureSampleUri(context)
        val file = File(requireNotNull(uri.path))
        assertTrue(file.isFile && file.length() > 20_000L)
        MediaSaver.checkJpeg(file, SamplePhotoGenerator.WIDTH, SamplePhotoGenerator.HEIGHT)
        val exif = ExifCopy.read(context, uri)
        assertEquals("SpektraLab", exif.make)
        assertEquals(35, exif.focal35())
        assertEquals(200, exif.iso())
        assertEquals("'26 5 16", Edit.dateBackText(exif.dateTimeOriginal))
    }

    @Test
    fun sceneBundlesApplyPairedBordersOrColourOnlyWithoutChangingFirstBuiltinStyle() {
        assertEquals("lab_gold", Style.ALL.first().id)
        val polaroid = Style.ALL.first { it.id == "scene_polaroid_gold" }
        assertEquals("instant_600", polaroid.borderId)

        val withBorder = polaroid.applyTo(Edit.NONE, catalog, srcW = 1200, srcH = 900, includeBorder = true)!!
        assertFalse(withBorder.noFilm)
        assertEquals("kodak_gold_200", withBorder.film)
        assertEquals("instant_600", withBorder.borderId)
        assertFalse(withBorder.frame.isNone)

        val colourOnly = polaroid.applyTo(Edit.NONE, catalog, srcW = 1200, srcH = 900, includeBorder = false)!!
        assertEquals("kodak_gold_200", colourOnly.film)
        assertEquals("none", colourOnly.borderId)
        assertTrue(colourOnly.frame.isNone)
    }

    @Test
    fun halfFrameDiptychMatches37By24EngineGateAndWiresOverscanPairAndSecondDate() {
        val portraitA = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(210, 140, 110)) }
        val portraitB = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(70, 120, 190)) }
        val horiz = HalfFrameDiptych.composeBitmaps(portraitA, portraitB, DiptychOrientation.AUTO)
        assertEquals(2590, horiz.width)
        assertEquals(1680, horiz.height)
        assertEquals(37.0 / 24.0, horiz.width.toDouble() / horiz.height.toDouble(), 1e-6)
        // Septum center pixel at x = 1295 is unexposed film base
        val septumPx = horiz.getPixel(1295, 840)
        assertTrue(Color.red(septumPx) < 20 && Color.red(horiz.getPixel(400, 840)) > 180)
        assertTrue(Color.blue(horiz.getPixel(2000, 840)) > 160)
        portraitA.recycle(); portraitB.recycle(); horiz.recycle()

        // Wire JSON & Sidecar round-trip
        val preset = Borders.byId("edge_half_pair")!!
        val paired = catalog.normalize(
            Edit.withBorder(Edit(), preset, 2590, 1680).copy(
                dateImprint = true,
                dateText = "'26 5 16",
                dateTextB = "'26 5 17",
            )
        )
        assertTrue(paired.filmEdge)
        assertTrue(paired.edgePair)
        assertEquals("135_half", paired.edgeFormat)
        val wire = paired.toJson()
        assertTrue(wire.getBoolean("overscan_pair"))
        assertEquals("'26 5 17", wire.getString("date_imprint_text_b"))

        val restored = Edit.fromParams(wire, Edit())
        assertTrue(restored.edgePair)
        assertEquals("'26 5 17", restored.dateTextB)

        // Switching away to standard 135 clears overscan_pair so C++ never rejects the delta
        val single135 = catalog.normalize(Edit.withFilmEdge(paired, 2590, 1680, on = true, format = "135"))
        assertFalse(single135.edgePair)
        assertFalse(single135.delta(paired).getBoolean("overscan_pair"))
    }

    @Test
    fun skinSafePartialOtTrimsScreenshotBordersAndPreventsGreenFaceOnPortraits() {
        val rw = 60
        val rh = 60
        // Forest green reference surrounded by 8px pure white social-media screenshot borders
        val forestWithWhiteBorder = IntArray(rw * rh) { idx ->
            val x = idx % rw
            val y = idx / rh
            if (x < 8 || x >= rw - 8 || y < 8 || y >= rh - 8) Color.WHITE
            else Color.rgb(34, 138, 48)
        }
        // Portrait target: warm peach skin face in center, neutral grey background
        val sw = 48
        val sh = 48
        val portraitTarget = IntArray(sw * sh) { idx ->
            val x = idx % sw
            val y = idx / sh
            val d2 = (x - 24) * (x - 24) + (y - 22) * (y - 22)
            if (d2 <= 110) Color.rgb(214, 162, 134) else Color.rgb(112, 114, 118)
        }

        val guarded = ReferenceColorMatcher.matchPixels(
            forestWithWhiteBorder, rw, rh,
            portraitTarget, sw, sh,
            Edit(), catalog,
            protectSkin = true,
        )
        assertTrue("Screenshot white border auto-trimmed", guarded.trimmedBorders)
        assertTrue("Portrait skin guard activated", guarded.skinProtected)
        assertTrue("Green mShift clamped on portrait", guarded.edit.mShift <= 0.05)
        assertTrue("Green Look tint clamped on portrait", guarded.edit.look.tint >= -5.0)

        // Indoor warm tungsten portrait is distinguished from outdoor GOLDEN_HOUR
        val indoorWarm = IntArray(48 * 48) { idx ->
            val x = idx % 48
            val y = idx / 48
            val d2 = (x - 24) * (x - 24) + (y - 24) * (y - 24)
            if (d2 <= 120) Color.rgb(225, 162, 108) else Color.rgb(128, 88, 52)
        }
        val an = OnDeviceOpticalAnalyzer.analyzePixels(indoorWarm, 48, 48)
        assertEquals(SceneMood.INDOOR_WARM_PORTRAIT, an.mood)
        val rescued = OnDeviceOpticalAnalyzer.computeAutoPrinterLights(an, Edit.NONE, catalog)
        assertTrue("Neutralizes warm indoor tungsten cast", rescued.yShift < -0.05)
    }

    @Test
    fun aestheticTwinConvergesEmaAndUnlocksPersonalStripAtThreeSamples() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_twin_v05", 0).also { it.edit().clear().commit() }
        val twin = AestheticTwin(prefs)
        assertFalse(twin.profile().unlocked)

        val custom = Edit(
            film = "cinestill_800t",
            paper = "kodak_2383",
            exposureEv = -0.4,
            yShift = -0.15,
            grainAmount = 1.4,
            halationAmount = 1.6,
            look = Look(contrast = 16.0, fade = 14.0),
        )
        repeat(3) { twin.observe(custom, catalog) }
        val p = twin.profile()
        assertTrue(p.unlocked)
        assertEquals("cinestill_800t", p.favoriteColorFilm)
        assertEquals(-0.4, p.exposureEv, 0.05)

        val px = IntArray(32 * 32) { Color.rgb(110, 105, 100) }
        val an = OnDeviceOpticalAnalyzer.analyzePixels(px, 32, 32)
        val strip = twin.buildPersonalStrip(an, Edit.NONE, catalog, title = "My Twin")
        assertNotNull(strip)
        assertEquals("cinestill_800t", strip!!.edit.film)
    }

    @Test
    fun spk3QrCodecRoundTripsCompactUriAndScansRenderedRecipeShareCard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sourceEdit = catalog.normalize(
            Edit(
                film = "kodak_gold_200",
                paper = "kodak_portra_endura",
                exposureEv = 0.65,
                printExposure = 1.08,
                yShift = -0.15,
                mShift = 0.05,
                grainAmount = 1.2,
                halationAmount = 1.4,
                look = Look(
                    temperature = 9.0,
                    tint = 4.0,
                    contrast = 12.0,
                    saturation = 8.0,
                    fade = 16.0,
                    shadowZone = Zone(hue = 200.0, sat = 14.0),
                    highlightZone = Zone(hue = 44.0, sat = 12.0),
                ),
            )
        )
        val look = sourceEdit.savedStyle("Golden Sunset")
        val uriText = SpkQrCodec.encodeUri(look)
        assertTrue("Compact SPK3 URI fits under 140 chars (actual=${uriText.length})", uriText.length < 140)

        val decodedDirect = SpkQrCodec.decodeUri(uriText)
        assertEquals("Golden Sunset", decodedDirect.name)
        assertEquals("kodak_gold_200", decodedDirect.engine.film)
        assertEquals(0.65, decodedDirect.engine.exposureEv!!, 0.051)
        assertEquals(12.0, decodedDirect.layer2.contrast, 0.5)
        assertEquals(16.0, decodedDirect.layer2.fade, 0.5)

        // Render full editorial Recipe Share Card -> JPEG -> StyleImports QR scan round-trip!
        val photo = SamplePhotoGenerator.renderSampleBitmap(720, 480)
        val card = SpkQrCodec.renderRecipeShareCard(photo, sourceEdit, catalog, "Golden Sunset", context = context)
        val cardFile = SpkQrCodec.writeRecipeCardToShareCache(context, card, "test_qr")
        photo.recycle()
        card.recycle()

        val library = UserLibrary.get(context)
        val pending = library.read(Uri.fromFile(cardFile), catalog)
        assertEquals(ImportKind.STYLE, pending.kind)
        assertEquals("Golden Sunset", pending.look.name)
        assertEquals("kodak_gold_200", pending.look.engine.film)
        assertEquals("kodak_portra_endura", pending.look.engine.paper)
    }

    @Test
    fun ultraHdrAttachesSlideGainmapKeepsPaperBordersSdrAndPreservesExif() {
        assertTrue(UltraHdrWriter.shouldAttach(UltraHdrMode.AUTO_SLIDE, isSlideFilm = true, noFilm = false))
        assertFalse(UltraHdrWriter.shouldAttach(UltraHdrMode.AUTO_SLIDE, isSlideFilm = false, noFilm = false))
        assertFalse(UltraHdrWriter.shouldAttach(UltraHdrMode.ON, isSlideFilm = true, noFilm = true))

        // 320x240 framed card: 32px white paper border around a dark scene with a bright highlight core
        val framed = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val c = Canvas(framed)
        c.drawColor(Color.WHITE) // white gallery border
        val p = Paint()
        p.color = Color.rgb(40, 46, 56)
        c.drawRect(32f, 32f, 288f, 208f, p)
        p.color = Color.rgb(252, 248, 240)
        c.drawCircle(160f, 120f, 36f, p)

        val attached = UltraHdrWriter.attachGainmapIfEligible(
            out = framed,
            isSlideFilm = true,
            photoLeft = 32,
            photoTop = 32,
            photoWidth = 256,
            photoHeight = 176,
        )
        assertTrue(attached)
        val gm = requireNotNull(framed.gainmap)
        assertEquals(2.6f, gm.ratioMax[0], 1e-3f)

        // Verify outer paper border pixel at (1, 1) in gainmap is 0 (pure SDR white), while center highlight is > 200
        val gmBmp = gm.gainmapContents
        val buf = ByteBuffer.allocate(gmBmp.byteCount)
        gmBmp.copyPixelsToBuffer(buf)
        val bytes = buf.array()
        val borderGain = bytes[1 * gmBmp.width + 1].toInt() and 0xFF
        val centerGain = bytes[(gmBmp.height / 2) * gmBmp.width + (gmBmp.width / 2)].toInt() and 0xFF
        assertEquals("Paper border stays at 1.0x SDR white", 0, borderGain)
        assertTrue("Inner slide highlight boosts > 200/255 (actual=$centerGain)", centerGain > 200)

        // Compress JPEG-R + splice EXIF without corrupting EOI or dimensions
        val context = ApplicationProvider.getApplicationContext<Context>()
        val outJpeg = File(context.cacheDir, "ultrahdr_slide_test.jpg")
        outJpeg.outputStream().use { assertTrue(framed.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        val sampleExif = ExifCopy.read(context, SamplePhotoGenerator.ensureSampleUri(context))
        UltraHdrWriter.applyExifPreservingUltraHdr(outJpeg, sampleExif, framed.width, framed.height, wide = false)
        MediaSaver.checkJpeg(outJpeg, 320, 240)
        val readBackExif = ExifCopy.read(context, Uri.fromFile(outJpeg))
        assertEquals("SpektraLab", readBackExif.make)
        assertTrue(abs(readBackExif.fNumber()!! - 2.8) < 0.05)
        framed.recycle()
        outJpeg.delete()
    }
}
