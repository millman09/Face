package com.example.clarity.ai

import com.example.clarity.PixelSize
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

class TiledUpscalerTest {

    /** Enlarges each pixel into a [scale] × [scale] square. */
    private class NearestModel(override val tileSize: Int, override val scale: Int = 4) : TileModel {
        var calls = 0

        override fun run(input: FloatArray, output: FloatArray) {
            calls++
            val out = tileSize * scale
            for (y in 0 until out) for (x in 0 until out) {
                val i = ((y / scale) * tileSize + x / scale) * 3
                val o = (y * out + x) * 3
                for (c in 0 until 3) output[o + c] = input[i + c]
            }
        }
    }

    /**
     * Blurs with a 5 × 5 box, repeating the tile's edge pixels, then enlarges like
     * [NearestModel]. Near a tile's edge it sees a false border, like a real network.
     */
    private class BlurModel(override val tileSize: Int, override val scale: Int = 4) : TileModel {
        override fun run(input: FloatArray, output: FloatArray) {
            val blurred = boxBlur(input, tileSize, tileSize)
            val out = tileSize * scale
            for (y in 0 until out) for (x in 0 until out) {
                val i = ((y / scale) * tileSize + x / scale) * 3
                val o = (y * out + x) * 3
                for (c in 0 until 3) output[o + c] = blurred[i + c]
            }
        }
    }

    @Test
    fun `tile spans cover the length once and keep away from inner tile edges`() {
        for (length in listOf(1, 50, 128, 129, 200, 233, 480, 961)) {
            val spans = tileSpans(length, tile = 128, overlap = 12)
            assertEquals("length $length starts at 0", 0, spans.first().keepFrom)
            assertEquals("length $length ends at the end", length, spans.last().keepTo)
            for ((a, b) in spans.zipWithNext()) assertEquals(a.keepTo, b.keepFrom)
            for ((i, span) in spans.withIndex()) {
                assertTrue(span.keepFrom < span.keepTo)
                if (length >= 128) assertTrue(span.start >= 0 && span.start + 128 <= length)
                if (i > 0) assertTrue("margin before, length $length", span.keepFrom - span.start >= 12)
                if (i < spans.lastIndex) assertTrue("margin after, length $length", span.start + 128 - span.keepTo >= 12)
            }
        }
        // 480 pixels: steps of 104, then a last tile flush with the end.
        assertEquals(listOf(0, 104, 208, 312, 352), tileSpans(480, 128, 12).map { it.start })
    }

    @Test
    fun `area map weights add up to one for every output pixel`() {
        for ((from, to) in listOf(512 to 128, 512 to 256, 512 to 192, 1080 to 811, 7 to 7, 9 to 2)) {
            val map = AreaMap(from, to)
            val total = DoubleArray(to)
            for (u in 0 until from) {
                total[map.first[u]] += map.weight0[u].toDouble()
                if (map.weight1[u] > 0f) total[map.first[u] + 1] += map.weight1[u].toDouble()
            }
            for (x in 0 until to) assertEquals("$from to $to, pixel $x", 1.0, total[x], 1e-4)
        }
    }

    @Test
    fun `enlarging 4x with a nearest-neighbour model repeats each pixel`() {
        val source = randomImage(150, 70, seed = 1)
        val result = TiledUpscaler(NearestModel(tileSize = 32), overlap = 4).upscale(source, 600, 280)!!
        for (y in 0 until 280) for (x in 0 until 600) for (c in 0 until 4) {
            assertEquals(source.pixels[((y / 4) * 150 + x / 4) * 4 + c], result.pixels[(y * 600 + x) * 4 + c])
        }
    }

    @Test
    fun `shrinking the enlarged picture back gives the original`() {
        val source = randomImage(301, 173, seed = 2)
        val result = TiledUpscaler(NearestModel(tileSize = 64), overlap = 8).upscale(source, 301, 173)!!
        assertArrayEquals(source.pixels, result.pixels)
    }

    @Test
    fun `tiles join without seams`() {
        val source = randomImage(230, 150, seed = 3)
        val tiled = TiledUpscaler(BlurModel(tileSize = 48), overlap = 4).upscale(source, 460, 300)!!
        // The same blur over the whole picture at once, enlarged and shrunk to 2x.
        val whole = boxBlur(toFloats(source), 230, 150)
        val reference = areaResample(nearest(whole, 230, 150, 4), 920, 600, 460, 300)
        var worst = 0
        for (i in 0 until 460 * 300) for (c in 0 until 3) {
            val expected = (reference[i * 3 + c] * 255f + 0.5f).toInt().coerceIn(0, 255)
            worst = max(worst, abs(expected - (tiled.pixels[i * 4 + c].toInt() and 0xFF)))
        }
        assertTrue("largest difference $worst of 255", worst <= 1)
    }

    @Test
    fun `odd output sizes match a direct area average`() {
        val source = randomImage(97, 61, seed = 4)
        val (outW, outH) = 146 to 91 // about 1.5x
        val tiled = TiledUpscaler(BlurModel(tileSize = 40), overlap = 4).upscale(source, outW, outH)!!
        val whole = boxBlur(toFloats(source), 97, 61)
        val reference = areaResample(nearest(whole, 97, 61, 4), 388, 244, outW, outH)
        for (i in 0 until outW * outH) for (c in 0 until 3) {
            val expected = (reference[i * 3 + c] * 255f + 0.5f).toInt().coerceIn(0, 255)
            assertEquals("pixel $i", expected.toFloat(), (tiled.pixels[i * 4 + c].toInt() and 0xFF).toFloat(), 1f)
        }
        assertTrue((0 until outW * outH).all { tiled.pixels[it * 4 + 3] == 0xFF.toByte() })
    }

    @Test
    fun `a picture smaller than a tile takes one padded tile`() {
        val model = NearestModel(tileSize = 128)
        val source = randomImage(40, 25, seed = 5)
        val result = TiledUpscaler(model).upscale(source, 80, 50)!!
        assertEquals(1, model.calls)
        assertEquals(80, result.width)
        assertEquals(source.pixels[0], result.pixels[0])
        assertEquals(source.pixels[(24 * 40 + 39) * 4], result.pixels[(49 * 80 + 79) * 4])
    }

    @Test
    fun `cancelling stops before the next tile`() {
        val model = NearestModel(tileSize = 32)
        var asked = 0
        val result = TiledUpscaler(model, overlap = 4).upscale(randomImage(200, 200, seed = 6), 400, 400) { ++asked > 3 }
        assertNull(result)
        assertEquals(3, model.calls)
    }

    @Test
    fun `tile count follows the frame size`() {
        val upscaler = TiledUpscaler(NearestModel(tileSize = 128))
        assertEquals(1, upscaler.tileCount(PixelSize(100, 100)))
        assertEquals(5 * 3, upscaler.tileCount(PixelSize(480, 270)))
        assertEquals(9 * 5, upscaler.tileCount(PixelSize(960, 540)))
    }

    @Test
    fun `small frames go to the AI at full size`() {
        assertEquals(PixelSize(640, 360), aiInputSize(PixelSize(640, 360), PixelSize(1280, 720)))
        assertEquals(PixelSize(960, 540), aiInputSize(PixelSize(960, 540), PixelSize(960, 540)))
    }

    @Test
    fun `large frames are shrunk to about half a megapixel`() {
        val ai = aiInputSize(PixelSize(1920, 1080), PixelSize(1920, 1080))
        assertTrue("$ai", ai.width in 950..970 && ai.height in 535..548)
        assertTrue(ai.width * ai.height <= MAX_AI_INPUT_PIXELS * 1.01)
    }

    @Test
    fun `frames are never shrunk below a quarter of the output`() {
        val ai = aiInputSize(PixelSize(1920, 1080), PixelSize(3840, 2160))
        assertTrue("$ai", ai.width >= 960 && ai.height >= 540)
        val tight = aiInputSize(PixelSize(1920, 1080), PixelSize(3840, 2160), maxPixels = 100_000)
        assertEquals(PixelSize(960, 540), tight)
    }

    private fun randomImage(width: Int, height: Int, seed: Int): RgbaImage {
        val random = Random(seed)
        val image = RgbaImage(width, height)
        for (i in 0 until width * height) {
            for (c in 0 until 3) image.pixels[i * 4 + c] = random.nextInt(256).toByte()
            image.pixels[i * 4 + 3] = 0xFF.toByte()
        }
        return image
    }

    private fun toFloats(image: RgbaImage) = FloatArray(image.width * image.height * 3) { i ->
        (image.pixels[(i / 3) * 4 + i % 3].toInt() and 0xFF) / 255f
    }

    private fun nearest(rgb: FloatArray, width: Int, height: Int, scale: Int): FloatArray {
        val out = FloatArray(width * scale * height * scale * 3)
        for (y in 0 until height * scale) for (x in 0 until width * scale) for (c in 0 until 3) {
            out[(y * width * scale + x) * 3 + c] = rgb[((y / scale) * width + x / scale) * 3 + c]
        }
        return out
    }

    /** Averages each output pixel's area, straightforwardly. */
    private fun areaResample(rgb: FloatArray, width: Int, height: Int, outW: Int, outH: Int): FloatArray {
        val out = FloatArray(outW * outH * 3)
        val sx = width.toDouble() / outW
        val sy = height.toDouble() / outH
        for (oy in 0 until outH) for (ox in 0 until outW) {
            val x0 = ox * sx
            val x1 = (ox + 1) * sx
            val y0 = oy * sy
            val y1 = (oy + 1) * sy
            val sum = DoubleArray(3)
            for (y in y0.toInt() until min(height, kotlin.math.ceil(y1).toInt())) {
                val wy = min(y1, y + 1.0) - max(y0, y.toDouble())
                for (x in x0.toInt() until min(width, kotlin.math.ceil(x1).toInt())) {
                    val w = wy * (min(x1, x + 1.0) - max(x0, x.toDouble()))
                    for (c in 0 until 3) sum[c] += w * rgb[(y * width + x) * 3 + c]
                }
            }
            for (c in 0 until 3) out[(oy * outW + ox) * 3 + c] = (sum[c] / (sx * sy)).toFloat()
        }
        return out
    }

    private companion object {
        /** A 5 × 5 box blur that repeats the edge pixels. */
        fun boxBlur(rgb: FloatArray, width: Int, height: Int): FloatArray {
            val out = FloatArray(rgb.size)
            for (y in 0 until height) for (x in 0 until width) for (c in 0 until 3) {
                var sum = 0f
                for (dy in -2..2) for (dx in -2..2) {
                    val sx = (x + dx).coerceIn(0, width - 1)
                    val sy = (y + dy).coerceIn(0, height - 1)
                    sum += rgb[(sy * width + sx) * 3 + c]
                }
                out[(y * width + x) * 3 + c] = sum / 25f
            }
            return out
        }
    }

    @Test
    fun aiFrameSize_givesEnlargedPixelsBackTheirRealSize() {
        // 160 × 120 pixels shown 4× as large: the AI gets the 160 × 120.
        assertEquals(PixelSize(160, 120), aiFrameSize(PixelSize(640, 480), PixelSize(1280, 960), 4))
        // Sizes that don't divide evenly round to the nearest pixel.
        assertEquals(PixelSize(214, 120), aiFrameSize(PixelSize(642, 360), PixelSize(1284, 720), 3))
    }

    @Test
    fun aiFrameSize_withoutEnlargedPixelsFollowsTheBudget() {
        val source = PixelSize(1920, 1080)
        val output = PixelSize(1920, 1080)
        assertEquals(aiInputSize(source, output), aiFrameSize(source, output, 1))
        // Even shrunk to its real pixels, a huge frame stays within the budget.
        val huge = aiFrameSize(PixelSize(3840, 2160), PixelSize(3840, 2160), 2)
        assertTrue(huge.width * huge.height < 1920 * 1080)
        assertTrue(huge.width * 4 >= 3840 && huge.height * 4 >= 2160)
    }
}
