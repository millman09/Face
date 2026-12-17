package com.example.clarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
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
        assertTrue(settings.sharpen <= 0.35f)
        assertEquals(1f, settings.reach)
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

    @Test
    fun analysis_blockyVideoIsSmoothedRatherThanSharpened() {
        val blocks = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength = 2.5)
        val analysis = VideoAnalysis(
            PixelSize(320, 240),
            noiseSigma = 0.5,
            blurScore = 0.45,
            contrast = 40.0,
            blocks = blocks,
        )
        val settings = analysis.suggestedSettings()
        assertEquals(blocks, settings.blocks)
        assertTrue(settings.deblock >= 0.8f)
        // Hard sharpening would bring the block edges back.
        assertTrue(settings.sharpen <= 0.5f)
        assertTrue(analysis.copy(blocks = null).suggestedSettings().sharpen > 0.6f)
        // The faint patterns inside compression blocks need evening out too.
        assertTrue(settings.denoise >= 0.3f)
    }

    @Test
    fun analysis_faintBlocksGetALightTouch() {
        fun deblockFor(strength: Double) = VideoAnalysis(
            PixelSize(640, 480),
            noiseSigma = 1.0,
            blurScore = 0.4,
            contrast = 45.0,
            blocks = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength),
        ).suggestedSettings().deblock
        assertTrue(deblockFor(1.5) < deblockFor(2.2))
        assertTrue(deblockFor(1.5) >= 0.35f)
        assertEquals(1f, deblockFor(6.0))
    }

    @Test
    fun analysis_enlargedPixelsAreFullySmoothed() {
        val analysis = VideoAnalysis(
            PixelSize(640, 480),
            noiseSigma = 0.5,
            blurScore = 0.3,
            contrast = 45.0,
            blocks = BlockGrid(4, 0, 0, BlockKind.PIXELS, strength = 7.0),
        )
        val settings = analysis.suggestedSettings()
        assertEquals(1f, settings.deblock)
        // Smoothed pixels leave edges 4 pixels wide: sharpen firmly, reaching that far.
        assertTrue(settings.sharpen >= 0.6f)
        assertEquals(2f, settings.reach)
    }

    @Test
    fun analysis_softerVideoIsSharpenedHarderAndWider() {
        fun settingsFor(blur: Double) =
            VideoAnalysis(PixelSize(1920, 1080), noiseSigma = 1.0, blurScore = blur, contrast = 50.0).suggestedSettings()
        val slightlySoft = settingsFor(0.40)
        val veryBlurry = settingsFor(0.65)
        assertTrue(veryBlurry.sharpen > slightlySoft.sharpen)
        assertEquals(1f, slightlySoft.reach)
        assertEquals(1.5f, veryBlurry.reach)
        // Auto leaves the drastic end of the slider to the Strong and Max presets.
        assertEquals(0.75f, veryBlurry.sharpen)
        assertTrue(Preset.MAX.sharpen > veryBlurry.sharpen)
    }

    @Test
    fun analysis_withoutBlocksDoesNotSmoothThem() {
        val settings = VideoAnalysis(PixelSize(640, 480), 1.0, 0.4, 45.0).suggestedSettings()
        assertEquals(0f, settings.deblock)
        assertEquals(null, settings.blocks)
    }

    @Test
    fun analysis_fromFramesKeepsTheGridMostFramesShow() {
        val frame = flat(64, 64, 100f)
        val grid = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength = 2.0)
        val analysis = VideoAnalysis.fromFrames(
            PixelSize(64, 64),
            listOf(frame, frame, frame),
            listOf(grid, null, grid),
        )
        assertEquals(grid, analysis.blocks)
    }

    @Test
    fun analysis_withAiFinishesLightly() {
        val analysis = VideoAnalysis(PixelSize(640, 360), noiseSigma = 1.0, blurScore = 0.6, contrast = 30.0)
        val plain = analysis.suggestedSettings()
        val ai = analysis.suggestedSettings(ai = true)
        assertTrue(ai.ai)
        assertFalse(plain.ai)
        assertEquals(plain.upscale, ai.upscale)
        // The model does the sharpening; the passes after it only add a light finish.
        assertEquals(0.15f, ai.sharpen, 1e-6f)
        assertTrue(ai.sharpen < plain.sharpen)
        assertTrue(ai.clarity <= plain.clarity)
        assertTrue(ai.clarity > 0f)
    }

    @Test
    fun analysis_withAiStillCleansCompressionBlocks() {
        val analysis = VideoAnalysis(
            PixelSize(640, 360),
            noiseSigma = 1.0,
            blurScore = 0.4,
            contrast = 45.0,
            blocks = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength = 1.5),
        )
        val settings = analysis.suggestedSettings(ai = true)
        // Left in, the blocks' edges and checks look like detail to the model.
        assertTrue(settings.deblock >= 0.35f)
        assertTrue(settings.denoise > 0f)
    }

    @Test
    fun analysis_withAiGivesEnlargedPixelsToTheModel() {
        val grid = BlockGrid(4, 0, 0, BlockKind.PIXELS, strength = 7.0)
        val analysis = VideoAnalysis(PixelSize(640, 480), noiseSigma = 0.5, blurScore = 0.3, contrast = 45.0, blocks = grid)
        val settings = analysis.suggestedSettings(ai = true)
        assertEquals(0f, settings.deblock)
        assertEquals(grid, settings.blocks)
        assertEquals(4, settings.aiPixelShrink)
    }

    @Test
    fun analysis_withAiSuggestionsStayInRange() {
        val extreme = VideoAnalysis(PixelSize(160, 120), noiseSigma = 50.0, blurScore = 0.0, contrast = 0.0)
        val settings = extreme.suggestedSettings(ai = true)
        listOf(settings.denoise, settings.sharpen, settings.clarity, settings.deblock).forEach {
            assertTrue(it in 0f..1f)
        }
    }
}
