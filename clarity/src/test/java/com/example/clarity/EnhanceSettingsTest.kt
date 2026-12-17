package com.example.clarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnhanceSettingsTest {

    @Test
    fun upscaledSize_doublesSmallVideo() {
        assertEquals(PixelSize(2560, 1440), upscaledSize(PixelSize(1280, 720), 2f))
        assertEquals(PixelSize(1280, 720), upscaledSize(PixelSize(640, 360), 2f))
    }

    @Test
    fun upscaledSize_roundsToEvenNumbers() {
        // 853.5 x 1.5 = 1279.5 rounds to 1280; 361 x 2 = 722 stays even.
        assertEquals(PixelSize(1280, 720), upscaledSize(PixelSize(853, 480), 1.5f))
        assertEquals(PixelSize(1282, 722), upscaledSize(PixelSize(641, 361), 2f))
    }

    @Test
    fun upscaledSize_stopsAt4k() {
        assertEquals(PixelSize(3840, 2160), upscaledSize(PixelSize(1920, 1080), 2f))
        // Portrait video is limited the same way.
        assertEquals(PixelSize(2160, 3840), upscaledSize(PixelSize(1080, 1920), 2f))
        // Already 4K: unchanged.
        assertEquals(PixelSize(3840, 2160), upscaledSize(PixelSize(3840, 2160), 1.5f))
    }

    @Test
    fun upscaledSize_neverShrinksLargeVideo() {
        assertEquals(PixelSize(7680, 4320), upscaledSize(PixelSize(7680, 4320), 2f))
        assertEquals(PixelSize(1920, 1080), upscaledSize(PixelSize(1920, 1080), 1f))
    }

    @Test
    fun upscaledSize_keepsAspectRatioWhenCapped() {
        val out = upscaledSize(PixelSize(1440, 1080), 2f)
        assertEquals(2160, out.height)
        assertEquals(2880, out.width)
    }

    @Test
    fun noOp_onlyWhenEverythingIsOff() {
        assertTrue(EnhanceSettings.OFF.isNoOp)
        assertFalse(EnhanceSettings(denoise = 0.01f).isNoOp)
        assertFalse(EnhanceSettings(upscale = Upscale.X2).isNoOp)
        assertFalse(EnhanceSettings(deblock = 0.01f).isNoOp)
    }

    @Test
    fun deblockOff_passesFramesThrough() {
        assertEquals(0f, EnhanceSettings(deblock = 0f, blocks = COMPRESSION_8).deblockShader.threshold)
    }

    @Test
    fun deblock_compressionKeepsRealEdges() {
        val full = EnhanceSettings(deblock = 1f, blocks = COMPRESSION_8).deblockShader
        // Jumps bigger than about a quarter of the brightness range are left alone.
        assertTrue(full.threshold in 0.15f..0.3f)
        assertTrue(full.flatness < full.threshold)
        val light = EnhanceSettings(deblock = 0.3f, blocks = COMPRESSION_8).deblockShader
        assertTrue(light.threshold < full.threshold)
        assertTrue(light.flatness < full.flatness)
    }

    @Test
    fun deblock_smoothsEveryStepBetweenEnlargedPixels() {
        val pixels = BlockGrid(4, 0, 0, BlockKind.PIXELS, strength = 7.0)
        val values = EnhanceSettings(deblock = 1f, blocks = pixels).deblockShader
        assertEquals(1f, values.threshold)
        assertEquals(1f, values.flatness)
        assertEquals(1f, values.stepWidth)
        assertEquals(pixels, values.grid)
    }

    @Test
    fun deblock_largeBlocksHaveSoftEdges() {
        // 16-pixel blocks are usually 8-pixel blocks enlarged 2x, edges and all.
        val enlarged = BlockGrid(16, 0, 0, BlockKind.COMPRESSION, strength = 2.0)
        assertEquals(2f, EnhanceSettings(deblock = 0.5f, blocks = enlarged).deblockShader.stepWidth)
        assertEquals(1f, EnhanceSettings(deblock = 0.5f, blocks = COMPRESSION_8).deblockShader.stepWidth)
    }

    @Test
    fun deblock_guessesTheUsualGridWhenNoneWasFound() {
        assertEquals(BlockGrid.TYPICAL, EnhanceSettings(deblock = 0.5f).deblockShader.grid)
    }

    @Test
    fun denoiseOff_passesFramesThrough() {
        val values = EnhanceSettings(denoise = 0f).denoiseShader
        assertEquals(0f, values.strength)
        assertEquals(0f, values.rangeFactor)
    }

    @Test
    fun denoise_smoothsMoreAsStrengthRises() {
        val light = EnhanceSettings(denoise = 0.2f).denoiseShader
        val heavy = EnhanceSettings(denoise = 0.8f).denoiseShader
        // A smaller factor tolerates larger colour differences, so averages more grain.
        assertTrue(heavy.rangeFactor < light.rangeFactor)
        assertTrue(heavy.spatialFactor < light.spatialFactor)
    }

    @Test
    fun sharpen_reachGrowsWithUpscale() {
        assertEquals(1f, EnhanceSettings(sharpen = 0.5f).sharpenShader.radius)
        assertEquals(2f, EnhanceSettings(sharpen = 0.5f, upscale = Upscale.X2).sharpenShader.radius)
    }

    @Test
    fun sharpen_isGentleAtTheLowEndAndDrasticAtTheTop() {
        val gentle = EnhanceSettings(sharpen = 0.15f)
        assertEquals(0f, gentle.sharpenShader.crisp)
        assertEquals(0f, gentle.edgeSmoothShader.strength)
        assertTrue(gentle.sharpenShader.amount < 0.25f)
        val max = EnhanceSettings(sharpen = 1f).sharpenShader
        assertEquals(1f, max.crisp)
        assertEquals(2.5f, max.amount, 1e-6f)
        assertEquals(1.5f, max.medium, 1e-6f)
        assertTrue(max.overshoot >= 0.05f)
        // Each step up the slider does more than the last.
        val steps = (0..10).map { EnhanceSettings(sharpen = it / 10f).sharpenShader.amount }
        steps.zipWithNext().zipWithNext().forEach { (a, b) ->
            assertTrue(b.second - b.first >= a.second - a.first - 1e-6f)
        }
    }

    @Test
    fun edgeSmoothing_followsEdgeSteepening() {
        val settings = EnhanceSettings(sharpen = 0.6f, upscale = Upscale.X2, reach = 1.5f)
        assertEquals(settings.sharpenShader.crisp, settings.edgeSmoothShader.strength)
        assertEquals(settings.sharpenShader.radius, settings.edgeSmoothShader.radius)
    }

    @Test
    fun sharpen_reachesFurtherForWideBlur() {
        assertEquals(3f, EnhanceSettings(sharpen = 0.5f, upscale = Upscale.X2, reach = 1.5f).sharpenShader.radius)
    }

    @Test
    fun clarity_growsFasterAtTheTop() {
        assertEquals(1.5f, EnhanceSettings(clarity = 1f).sharpenShader.clarity, 1e-6f)
        assertTrue(EnhanceSettings(clarity = 0.3f).sharpenShader.clarity < 0.3f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun reachBelowOneIsRejected() {
        EnhanceSettings(reach = 0.5f)
    }

    @Test
    fun presets_keepChosenUpscale() {
        val start = EnhanceSettings(upscale = Upscale.X1_5)
        val strong = Preset.STRONG.applyTo(start)
        assertEquals(Upscale.X1_5, strong.upscale)
        assertEquals(Preset.STRONG.sharpen, strong.sharpen)
    }

    @Test
    fun presets_smoothBlocksOnlyWhenTheVideoHasThem() {
        assertEquals(0f, Preset.STRONG.applyTo(EnhanceSettings()).deblock)
        val blocky = Preset.STRONG.applyTo(EnhanceSettings(blocks = COMPRESSION_8))
        assertEquals(Preset.STRONG.deblock, blocky.deblock)
        assertEquals(COMPRESSION_8, blocky.blocks)
    }

    @Test
    fun presets_growStronger() {
        val presets = listOf(Preset.GENTLE, Preset.STANDARD, Preset.STRONG, Preset.MAX)
        presets.zipWithNext().forEach { (weaker, stronger) ->
            assertTrue(stronger.denoise > weaker.denoise)
            assertTrue(stronger.sharpen > weaker.sharpen)
            assertTrue(stronger.clarity > weaker.clarity)
            assertTrue(stronger.deblock > weaker.deblock)
        }
    }

    @Test
    fun rounded_matchesSliderPercent() {
        val settings = EnhanceSettings(denoise = 0.123f, sharpen = 0.456f, clarity = 0.999f, deblock = 0.334f).rounded()
        assertEquals(0.33f, settings.deblock, 1e-6f)
        assertEquals(0.12f, settings.denoise, 1e-6f)
        assertEquals(0.46f, settings.sharpen, 1e-6f)
        assertEquals(1.0f, settings.clarity, 1e-6f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun strengthsOutsideRangeAreRejected() {
        EnhanceSettings(sharpen = 1.5f)
    }

    @Test
    fun exportBitrate_scalesWithPixelsAndFrames() {
        val hd = exportBitrate(PixelSize(1920, 1080), 30f)
        assertEquals(8_709_120, hd)
        assertEquals(hd * 2, exportBitrate(PixelSize(1920, 1080), 60f))
        // Tiny and huge videos are kept within sensible limits.
        assertEquals(2_000_000, exportBitrate(PixelSize(320, 240), 15f))
        assertEquals(60_000_000, exportBitrate(PixelSize(3840, 2160), 120f))
    }

    @Test
    fun ai_aloneIsWorthSaving() {
        assertFalse(EnhanceSettings(ai = true).isNoOp)
    }

    @Test
    fun ai_shrinksEnlargedPixelsOnly() {
        assertEquals(4, EnhanceSettings(ai = true, blocks = PIXELS_4).aiPixelShrink)
        assertEquals(1, EnhanceSettings(ai = false, blocks = PIXELS_4).aiPixelShrink)
        assertEquals(1, EnhanceSettings(ai = true, blocks = COMPRESSION_8).aiPixelShrink)
        assertEquals(1, EnhanceSettings(ai = true).aiPixelShrink)
    }

    @Test
    fun ai_sharpensOnlyTheFinestEdges() {
        // The AI leaves edges one pixel wide at 4×, so even 2× upscaling needs no wider reach.
        assertEquals(1f, EnhanceSettings(ai = true, sharpen = 0.5f, upscale = Upscale.X2).sharpenShader.radius)
        assertEquals(2f, EnhanceSettings(ai = false, sharpen = 0.5f, upscale = Upscale.X2).sharpenShader.radius)
        // Pixels enlarged 4× go to the AI at their real size; at 2× its result is
        // enlarged 2× more, so edges widen to 2 pixels.
        val pixels = EnhanceSettings(ai = true, sharpen = 0.5f, upscale = Upscale.X2, blocks = PIXELS_4)
        assertEquals(2f, pixels.sharpenShader.radius)
    }

    @Test
    fun ai_presetsFinishLightly() {
        val start = EnhanceSettings(ai = true, upscale = Upscale.X2, blocks = COMPRESSION_8)
        val strong = Preset.STRONG.applyTo(start)
        assertTrue(strong.ai)
        assertEquals(Upscale.X2, strong.upscale)
        assertEquals(Preset.STRONG.aiSharpen, strong.sharpen)
        assertEquals(Preset.STRONG.aiClarity, strong.clarity)
        assertEquals(Preset.STRONG.aiDenoise, strong.denoise)
        // Compression blocks are still smoothed before the AI sees them.
        assertEquals(Preset.STRONG.deblock, strong.deblock)
        Preset.entries.filter { it != Preset.AUTO }.forEach {
            assertTrue(it.aiSharpen < it.sharpen)
        }
    }

    @Test
    fun ai_presetsGrowStronger() {
        val presets = listOf(Preset.GENTLE, Preset.STANDARD, Preset.STRONG, Preset.MAX)
        presets.zipWithNext().forEach { (weaker, stronger) ->
            assertTrue(stronger.aiDenoise > weaker.aiDenoise)
            assertTrue(stronger.aiSharpen > weaker.aiSharpen)
            assertTrue(stronger.aiClarity > weaker.aiClarity)
        }
    }

    @Test
    fun ai_presetsLeaveEnlargedPixelsToTheAi() {
        assertEquals(0f, Preset.MAX.applyTo(EnhanceSettings(ai = true, blocks = PIXELS_4)).deblock)
        // Without AI they are smoothed as before.
        assertEquals(Preset.MAX.deblock, Preset.MAX.applyTo(EnhanceSettings(blocks = PIXELS_4)).deblock)
    }

    @Test
    fun aiInputDiffers_onlyForPassesBeforeTheAi() {
        val base = EnhanceSettings(ai = true, denoise = 0.2f, sharpen = 0.2f, clarity = 0.2f, upscale = Upscale.X2)
        assertFalse(base.aiInputDiffers(base.copy(sharpen = 0.9f, clarity = 0.5f, reach = 2f)))
        assertTrue(base.aiInputDiffers(base.copy(denoise = 0.3f)))
        assertTrue(base.aiInputDiffers(base.copy(deblock = 0.3f)))
        assertTrue(base.aiInputDiffers(base.copy(upscale = Upscale.X1_5)))
        assertTrue(base.aiInputDiffers(base.copy(blocks = COMPRESSION_8)))
        assertTrue(base.aiInputDiffers(base.copy(ai = false)))
    }

    private companion object {
        val COMPRESSION_8 = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength = 2.5)
        val PIXELS_4 = BlockGrid(4, 0, 0, BlockKind.PIXELS, strength = 7.0)
    }
}
