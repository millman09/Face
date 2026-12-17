package com.example.clarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class ImageMetricsTest {

    @Test
    fun fromArgb_usesStandardBrightnessWeights() {
        val image = LumaImage.fromArgb(
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0xFF000000.toInt()),
            width = 3,
            height = 1,
        )
        assertEquals(255f, image[0, 0], 0.01f)
        assertEquals(76.245f, image[1, 0], 0.01f)
        assertEquals(0f, image[2, 0], 0.01f)
    }

    @Test
    fun noise_flatImageHasNone() {
        val flat = LumaImage(64, 64, FloatArray(64 * 64) { 128f })
        assertEquals(0.0, ImageMetrics.noiseSigma(flat), 1e-9)
        assertEquals(0.0, ImageMetrics.blurScore(flat), 1e-9)
        assertEquals(0.0, ImageMetrics.contrast(flat), 1e-9)
    }

    @Test
    fun noise_measuresAddedGrain() {
        for (sigma in listOf(3.0, 6.0, 10.0)) {
            val noisy = addNoise(flat(256, 256, 120f), sigma, seed = sigma.toLong())
            val measured = ImageMetrics.noiseSigma(noisy)
            assertEquals("sigma $sigma", sigma, measured, sigma * 0.15)
        }
    }

    @Test
    fun noise_isNotFooledByEdges() {
        // Hard-edged shapes with no grain: the estimate should stay near zero.
        val shapes = deadLeaves(320, 240, seed = 1)
        assertTrue(ImageMetrics.noiseSigma(shapes) < 1.0)
        // ...and grain on top of them is still found.
        val grainy = addNoise(shapes, 6.0, seed = 2)
        assertEquals(6.0, ImageMetrics.noiseSigma(grainy), 1.2)
    }

    @Test
    fun noise_findsGrainThatCompressionSmeared() {
        // JPEG, like video compression, removes pixel-sized grain and leaves larger
        // blotches; the half-resolution reading should still see it.
        val compressed = jpeg(addNoise(flat(320, 240, 120f), 6.0, seed = 7), quality = 70)
        assertEquals(5.5, ImageMetrics.noiseSigma(compressed), 1.5)
    }

    @Test
    fun noise_isNotFooledByFineTexture() {
        // Stripes and ripples a few pixels wide, like fabric or foliage, with no grain.
        val w = 320
        val h = 240
        val texture = FloatArray(w * h) { i ->
            val x = (i % w).toDouble()
            val y = (i / w).toDouble()
            (128 + 40 * sin(x * 1.3 + 0.4 * sin(y * 0.21)) + 25 * sin(y * 0.9 + x * 0.35)).toFloat()
        }
        val image = jpeg(LumaImage(w, h, texture), quality = 80)
        assertTrue(ImageMetrics.noiseSigma(image) < 3.0)
    }

    @Test
    fun blur_risesAsThePictureSoftens() {
        val sharp = deadLeaves(320, 240, seed = 3)
        val slightly = gaussianBlur(sharp, 1.0)
        val very = gaussianBlur(sharp, 3.0)
        val sharpScore = ImageMetrics.blurScore(sharp)
        val slightScore = ImageMetrics.blurScore(slightly)
        val veryScore = ImageMetrics.blurScore(very)
        assertTrue("sharp $sharpScore < slight $slightScore", sharpScore + 0.1 < slightScore)
        assertTrue("slight $slightScore < very $veryScore", slightScore + 0.1 < veryScore)
        assertTrue(veryScore in 0.0..1.0)
    }

    @Test
    fun contrast_isBrightnessSpread() {
        // Half black, half white: standard deviation 127.5.
        val image = LumaImage(10, 10, FloatArray(100) { if (it < 50) 0f else 255f })
        assertEquals(127.5, ImageMetrics.contrast(image), 1e-6)
    }

    @Test
    fun analysis_cleanSharpHdVideoNeedsLittle() {
        val analysis = VideoAnalysis(PixelSize(1920, 1080), noiseSigma = 1.0, blurScore = 0.25, contrast = 60.0)
        assertEquals(VideoAnalysis.Grain.CLEAN, analysis.grain)
        assertEquals(VideoAnalysis.Softness.SHARP, analysis.softness)
        val settings = analysis.suggestedSettings()
        assertEquals(0f, settings.denoise)
        assertTrue(settings.sharpen <= 0.25f)
        assertEquals(Upscale.OFF, settings.upscale)
    }

    @Test
    fun analysis_grainySoftLowResVideoGetsEverything() {
        val analysis = VideoAnalysis(PixelSize(854, 480), noiseSigma = 8.0, blurScore = 0.55, contrast = 30.0)
        assertEquals(VideoAnalysis.Grain.GRAINY, analysis.grain)
        assertEquals(VideoAnalysis.Softness.SOFT, analysis.softness)
        val settings = analysis.suggestedSettings()
        assertTrue(settings.denoise > 0.5f)
        assertTrue(settings.sharpen > 0.5f)
        assertTrue(settings.clarity > 0.3f)
        assertEquals(Upscale.X2, settings.upscale)
    }

    @Test
    fun analysis_720pIsUpscaledByHalf() {
        val analysis = VideoAnalysis(PixelSize(720, 1280), noiseSigma = 2.0, blurScore = 0.4, contrast = 50.0)
        assertEquals(Upscale.X1_5, analysis.suggestedSettings().upscale)
    }

    @Test
    fun analysis_upscaledVideoGetsMoreSharpening() {
        fun sharpenFor(size: PixelSize) =
            VideoAnalysis(size, noiseSigma = 1.0, blurScore = 0.3, contrast = 50.0).suggestedSettings().sharpen
        assertTrue(sharpenFor(PixelSize(854, 480)) > sharpenFor(PixelSize(1280, 720)))
        assertTrue(sharpenFor(PixelSize(1280, 720)) > sharpenFor(PixelSize(1920, 1080)))
    }

    @Test
    fun analysis_suggestionsStayInRange() {
        val extreme = VideoAnalysis(PixelSize(320, 240), noiseSigma = 50.0, blurScore = 1.0, contrast = 0.0)
        val settings = extreme.suggestedSettings()
        assertTrue(settings.denoise in 0f..1f)
        assertTrue(settings.sharpen in 0f..1f)
        assertTrue(settings.clarity in 0f..1f)
    }

    @Test
    fun analysis_fromFramesTakesMedians() {
        val clean = flat(64, 64, 100f)
        val noisy = addNoise(clean, 8.0, seed = 5)
        val analysis = VideoAnalysis.fromFrames(PixelSize(64, 64), listOf(clean, noisy, clean))
        assertEquals(0.0, analysis.noiseSigma, 1e-9)
    }

    // --- Synthetic pictures -------------------------------------------------------

    private fun flat(w: Int, h: Int, value: Float) = LumaImage(w, h, FloatArray(w * h) { value })

    private fun addNoise(image: LumaImage, sigma: Double, seed: Long): LumaImage {
        val random = Random(seed)
        val pixels = FloatArray(image.pixels.size) { i ->
            (image.pixels[i] + random.nextGaussian() * sigma).toFloat()
        }
        return LumaImage(image.width, image.height, pixels)
    }

    /**
     * Overlapping flat rectangles of random brightness with a gentle shading, like the
     * "dead leaves" model of natural images: plenty of sharp edges, no grain.
     */
    private fun deadLeaves(w: Int, h: Int, seed: Long): LumaImage {
        val random = Random(seed)
        val pixels = FloatArray(w * h) { 128f }
        repeat(40) {
            val rw = 16 + random.nextInt(w / 2)
            val rh = 16 + random.nextInt(h / 2)
            val x0 = random.nextInt(w)
            val y0 = random.nextInt(h)
            val level = 30f + random.nextInt(196)
            for (y in y0 until min(h, y0 + rh)) {
                for (x in x0 until min(w, x0 + rw)) pixels[y * w + x] = level
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] += (6 * sin(x / 17.0) * sin(y / 23.0)).toFloat()
            }
        }
        return LumaImage(w, h, pixels)
    }

    /** Round-trips [image] through a JPEG encoder at the given quality (0 to 100). */
    private fun jpeg(image: LumaImage, quality: Int): LumaImage {
        val w = image.width
        val h = image.height
        val gray = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        val raster = gray.raster
        for (y in 0 until h) {
            for (x in 0 until w) raster.setSample(x, y, 0, image[x, y].roundToInt().coerceIn(0, 255))
        }
        val bytes = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val params = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = quality / 100f
        }
        ImageIO.createImageOutputStream(bytes).use { out ->
            writer.output = out
            writer.write(null, IIOImage(gray, null, null), params)
        }
        writer.dispose()
        val decoded = ImageIO.read(ByteArrayInputStream(bytes.toByteArray())).raster
        return LumaImage(w, h, FloatArray(w * h) { i -> decoded.getSample(i % w, i / w, 0).toFloat() })
    }

    private fun gaussianBlur(image: LumaImage, sigma: Double): LumaImage {
        val radius = (sigma * 3).roundToInt()
        val kernel = DoubleArray(2 * radius + 1) { i ->
            val d = (i - radius).toDouble()
            exp(-d * d / (2 * sigma * sigma))
        }
        val total = kernel.sum()
        val w = image.width
        val h = image.height
        fun pass(src: FloatArray, horizontal: Boolean): FloatArray = FloatArray(src.size) { index ->
            val x = index % w
            val y = index / w
            var sum = 0.0
            for (k in -radius..radius) {
                val sx = if (horizontal) min(w - 1, max(0, x + k)) else x
                val sy = if (horizontal) y else min(h - 1, max(0, y + k))
                sum += src[sy * w + sx] * kernel[k + radius]
            }
            (sum / total).toFloat()
        }
        return LumaImage(w, h, pass(pass(image.pixels, true), false))
    }
}
