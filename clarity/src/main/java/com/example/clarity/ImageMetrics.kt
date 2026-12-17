package com.example.clarity

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A grey-scale picture: one brightness value per pixel, 0 to 255, row by row.
 * Plain Kotlin so the measurements below can be tested without a phone.
 */
class LumaImage(val width: Int, val height: Int, val pixels: FloatArray) {
    init {
        require(width > 0 && height > 0) { "Image must not be empty: $width x $height" }
        require(pixels.size == width * height) {
            "Expected ${width * height} pixels for $width x $height, got ${pixels.size}"
        }
    }

    operator fun get(x: Int, y: Int): Float = pixels[y * width + x]

    companion object {
        /** Converts packed ARGB colours, as from `Bitmap.getPixels`, to brightness. */
        fun fromArgb(argb: IntArray, width: Int, height: Int): LumaImage =
            LumaImage(width, height, FloatArray(argb.size) { brightness(argb[it]) })

        /** Brightness of one packed ARGB colour, 0 to 255, with the BT.601 weights. */
        fun brightness(argb: Int): Float {
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            return 0.299f * r + 0.587f * g + 0.114f * b
        }
    }
}

/** Measurements that say how noisy, soft and flat a video frame looks. */
object ImageMetrics {

    private const val NOISE_BLOCK = 16
    private const val NOISE_PERCENTILE = 0.10

    // Taking a low percentile of block estimates ignores textured areas (fur, foliage)
    // that would otherwise be counted as noise, but reads pure noise about 11% low.
    private const val NOISE_PERCENTILE_BIAS = 0.89

    // For random grain, the noise operator's average response is about 1.7 times the
    // Sobel edge operator's; for real detail (texture, edges, gradients) it is below 1.
    // Blocks above this ratio are taken to be mostly grain.
    private const val GRAIN_RATIO = 1.35
    private const val MIN_GRAIN_BLOCK_FRACTION = 0.05

    private const val BLUR_FILTER_LENGTH = 9

    /**
     * Estimated standard deviation of the grain, in 0..255 brightness steps: about 1 for
     * clean footage, 4 for visible grain and 8 or more for very grainy video.
     *
     * Uses Immerkær's fast noise estimator ("Fast Noise Variance Estimation", 1996) in
     * 16 x 16 blocks. Two readings are taken and the larger kept:
     * - at full resolution, a low percentile over all blocks, so detailed areas count less;
     * - at half resolution, over blocks that look like grain rather than detail. Video
     *   compression removes pixel-sized grain but leaves blotches a few pixels wide, which
     *   only show up at the coarser scale.
     */
    fun noiseSigma(image: LumaImage): Double =
        max(fineNoiseSigma(image), coarseGrainSigma(image))

    private fun fineNoiseSigma(image: LumaImage): Double {
        val blocks = blockStats(image)
        if (blocks.isEmpty()) return 0.0
        val sigmas = DoubleArray(blocks.size) { blocks[it].sigma }
        return percentile(sigmas, NOISE_PERCENTILE) / NOISE_PERCENTILE_BIAS
    }

    private fun coarseGrainSigma(image: LumaImage): Double {
        val half = halfSize(image) ?: return 0.0
        val blocks = blockStats(half)
        val grain = blocks
            .filter { it.edge > 0.0 && it.noise / it.edge >= GRAIN_RATIO }
            .map { it.sigma }
        if (grain.size < max(3.0, MIN_GRAIN_BLOCK_FRACTION * blocks.size)) return 0.0
        // Averaging 2 x 2 pixels halves the standard deviation of random grain.
        return 2.0 * median(grain)
    }

    /** One block's noise estimate and the mean responses it came from. */
    private class BlockStats(val sigma: Double, val noise: Double, val edge: Double)

    /** Statistics for each 16 x 16 block of interior pixels (or one block if smaller). */
    private fun blockStats(image: LumaImage): List<BlockStats> {
        val innerW = image.width - 2
        val innerH = image.height - 2
        if (innerW < 1 || innerH < 1) return emptyList()
        val blocksX = innerW / NOISE_BLOCK
        val blocksY = innerH / NOISE_BLOCK
        if (blocksX == 0 || blocksY == 0) return listOf(blockStats(image, 1, 1, innerW, innerH))
        return buildList(blocksX * blocksY) {
            for (by in 0 until blocksY) {
                for (bx in 0 until blocksX) {
                    add(
                        blockStats(
                            image,
                            x0 = 1 + bx * NOISE_BLOCK,
                            y0 = 1 + by * NOISE_BLOCK,
                            width = NOISE_BLOCK,
                            height = NOISE_BLOCK,
                        ),
                    )
                }
            }
        }
    }

    private fun blockStats(image: LumaImage, x0: Int, y0: Int, width: Int, height: Int): BlockStats {
        val p = image.pixels
        val w = image.width
        var noiseSum = 0.0
        var edgeSum = 0.0
        for (y in y0 until y0 + height) {
            val up = (y - 1) * w
            val mid = y * w
            val down = (y + 1) * w
            for (x in x0 until x0 + width) {
                val ul = p[up + x - 1]
                val u = p[up + x]
                val ur = p[up + x + 1]
                val l = p[mid + x - 1]
                val c = p[mid + x]
                val r = p[mid + x + 1]
                val dl = p[down + x - 1]
                val d = p[down + x]
                val dr = p[down + x + 1]
                // Difference of two Laplacians: cancels smooth gradients, keeps noise.
                noiseSum += abs(ul - 2 * u + ur - 2 * l + 4 * c - 2 * r + dl - 2 * d + dr)
                // Sobel: responds to edges and gradients.
                val gx = (ur + 2 * r + dr) - (ul + 2 * l + dl)
                val gy = (dl + 2 * d + dr) - (ul + 2 * u + ur)
                edgeSum += (abs(gx) + abs(gy)) / 2
            }
        }
        val count = width.toDouble() * height
        val noise = noiseSum / count
        return BlockStats(sigma = sqrt(PI / 2) * noise / 6.0, noise = noise, edge = edgeSum / count)
    }

    /** Averages each 2 x 2 group of pixels, or returns null if too small to measure. */
    private fun halfSize(image: LumaImage): LumaImage? {
        val w = image.width / 2
        val h = image.height / 2
        if (w < 3 || h < 3) return null
        val p = image.pixels
        val src = image.width
        val out = FloatArray(w * h) { i ->
            val x = (i % w) * 2
            val y = (i / w) * 2
            (p[y * src + x] + p[y * src + x + 1] + p[(y + 1) * src + x] + p[(y + 1) * src + x + 1]) / 4f
        }
        return LumaImage(w, h, out)
    }

    /**
     * How blurred the picture looks, from 0 (crisp) to 1 (no detail left). Sharp phone
     * footage scores about 0.2 to 0.33, slightly soft or upscaled video 0.35 to 0.5, and
     * badly out-of-focus video 0.6 or more.
     *
     * Crété-Roffet et al., "The Blur Effect: Perception and Estimation with a New
     * No-Reference Perceptual Blur Metric" (2007): blur the picture again and see how
     * much of the neighbour-to-neighbour variation survives. A sharp picture loses a
     * lot; an already blurred one barely changes.
     */
    fun blurScore(image: LumaImage): Double =
        max(blurAlong(image, vertical = true), blurAlong(image, vertical = false))

    private fun blurAlong(image: LumaImage, vertical: Boolean): Double {
        val w = image.width
        val h = image.height
        val blurred = boxBlur(image, vertical)
        val p = image.pixels
        var sumF = 0.0
        var sumV = 0.0
        val step = if (vertical) w else 1
        for (y in (if (vertical) 1 else 0) until h) {
            for (x in (if (vertical) 0 else 1) until w) {
                val i = y * w + x
                val dF = abs(p[i] - p[i - step])
                val dB = abs(blurred[i] - blurred[i - step])
                sumF += dF
                sumV += max(0f, dF - dB)
            }
        }
        return if (sumF == 0.0) 0.0 else (sumF - sumV) / sumF
    }

    /** Averages [BLUR_FILTER_LENGTH] neighbours in one direction, repeating edge pixels. */
    private fun boxBlur(image: LumaImage, vertical: Boolean): FloatArray {
        val w = image.width
        val h = image.height
        val p = image.pixels
        val out = FloatArray(p.size)
        val half = BLUR_FILTER_LENGTH / 2
        val length = if (vertical) h else w
        val lines = if (vertical) w else h
        for (line in 0 until lines) {
            fun at(pos: Int): Float {
                val clamped = min(length - 1, max(0, pos))
                return if (vertical) p[clamped * w + line] else p[line * w + clamped]
            }
            var sum = 0f
            for (k in -half..half) sum += at(k)
            for (pos in 0 until length) {
                val index = if (vertical) pos * w + line else line * w + pos
                out[index] = sum / BLUR_FILTER_LENGTH
                sum += at(pos + half + 1) - at(pos - half)
            }
        }
        return out
    }

    /** Standard deviation of brightness: around 20 to 35 for hazy video, 45+ for punchy. */
    fun contrast(image: LumaImage): Double {
        var sum = 0.0
        var sumSq = 0.0
        for (v in image.pixels) {
            sum += v
            sumSq += v.toDouble() * v
        }
        val n = image.pixels.size
        val mean = sum / n
        return sqrt(max(0.0, sumSq / n - mean * mean))
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    private fun percentile(values: DoubleArray, fraction: Double): Double {
        val sorted = values.sortedArray()
        val position = fraction * (sorted.size - 1)
        val lower = position.toInt()
        val upper = min(sorted.size - 1, lower + 1)
        val t = position - lower
        return sorted[lower] * (1 - t) + sorted[upper] * t
    }
}

/** What the analysis of a few frames found. */
data class VideoAnalysis(
    val size: PixelSize,
    val noiseSigma: Double,
    val blurScore: Double,
    val contrast: Double,
    /** The grid of compression blocks or enlarged pixels, if the video is blocky. */
    val blocks: BlockGrid? = null,
) {
    enum class Grain { CLEAN, LIGHT, GRAINY, VERY_GRAINY }
    enum class Softness { SHARP, SLIGHTLY_SOFT, SOFT, VERY_SOFT }

    val grain: Grain
        get() = when {
            noiseSigma < 2.5 -> Grain.CLEAN
            noiseSigma < 5.0 -> Grain.LIGHT
            noiseSigma < 9.0 -> Grain.GRAINY
            else -> Grain.VERY_GRAINY
        }

    val softness: Softness
        get() = when {
            blurScore < 0.33 -> Softness.SHARP
            blurScore < 0.45 -> Softness.SLIGHTLY_SOFT
            blurScore < 0.60 -> Softness.SOFT
            else -> Softness.VERY_SOFT
        }

    /** Settings that suit what was measured, with or without the AI model. */
    fun suggestedSettings(ai: Boolean = false): EnhanceSettings {
        val upscale = when {
            size.shortSide <= 540 -> Upscale.X2
            size.shortSide <= 720 -> Upscale.X1_5
            else -> Upscale.OFF
        }
        if (ai) return suggestedForAi(upscale)
        var denoise = ((noiseSigma - 2.5) / 9.0).coerceIn(0.0, 0.8)
        // The blur was measured at the original size. Upscaling spreads every edge over
        // more pixels, so the result needs more sharpening than the source suggests.
        val upscaleBoost = 0.15 * (upscale.factor - 1.0)
        // Auto stops short of the drastic top of the slider, which suits faces badly;
        // the Strong and Max presets go further.
        var sharpen = (0.30 + (blurScore - 0.30) * 2.0 + upscaleBoost).coerceIn(0.25, MAX_AUTO_SHARPEN)
        // Sharpening also sharpens grain, so hold back on very grainy footage.
        if (noiseSigma > 6.0) sharpen *= 0.8
        val clarity = (0.15 + (50.0 - contrast) / 100.0).coerceIn(0.1, 0.45)
        val deblock = when (blocks?.kind) {
            null -> 0.0
            // Blocks that barely show need a light touch; glaring ones all it has.
            BlockKind.COMPRESSION -> ((blocks.strength - 1.2) / 1.5).coerceIn(0.35, 1.0)
            BlockKind.PIXELS -> 1.0
        }
        when (blocks?.kind) {
            null -> {}
            // Hard sharpening would bring back the block edges that smoothing removed.
            BlockKind.COMPRESSION -> sharpen = min(sharpen, MAX_SHARPEN_WHEN_COMPRESSED)
            // Smoothed-out pixels are soft: each edge is as wide as a pixel was.
            BlockKind.PIXELS -> sharpen = max(sharpen, MIN_SHARPEN_WHEN_ENLARGED)
        }
        val reach = when (blocks?.kind) {
            BlockKind.PIXELS -> max(1.0, blocks.size / 2.0)
            // Softer video has wider blur, so sharpening has to look further.
            else -> 1.0 + MAX_EXTRA_REACH * ((blurScore - 0.45) / 0.20).coerceIn(0.0, 1.0)
        }
        // Heavy compression also leaves faint checks and ripples inside the blocks,
        // which the noise filter evens out. The grain measurement doesn't see them.
        if (blocks?.kind == BlockKind.COMPRESSION) denoise = max(denoise, MIN_DENOISE_WHEN_COMPRESSED)
        return EnhanceSettings(
            denoise = denoise.toFloat(),
            sharpen = sharpen.toFloat(),
            clarity = clarity.toFloat(),
            upscale = upscale,
            deblock = deblock.toFloat(),
            blocks = blocks,
            reach = ((reach * 100).roundToInt() / 100.0).toFloat(),
        ).rounded()
    }

    /**
     * With AI, the model removes blur, grain and compression ripples itself; the passes
     * before it only prepare the frame and the ones after add a light finish. Sharpening
     * more than this on top of the AI makes edges look cut out.
     */
    private fun suggestedForAi(upscale: Upscale): EnhanceSettings {
        val denoise = when (blocks?.kind) {
            // The checks inside compression blocks look like detail to the model.
            BlockKind.COMPRESSION -> MIN_DENOISE_WHEN_COMPRESSED
            else -> 0.5 * ((noiseSigma - 2.5) / 9.0).coerceIn(0.0, 0.8)
        }
        val deblock = when (blocks?.kind) {
            BlockKind.COMPRESSION -> ((blocks.strength - 1.2) / 1.5).coerceIn(0.35, 1.0)
            // The AI is given the real pixels instead (see EnhanceSettings.aiPixelShrink).
            BlockKind.PIXELS, null -> 0.0
        }
        val clarity = 0.5 * (0.15 + (50.0 - contrast) / 100.0).coerceIn(0.1, 0.45)
        return EnhanceSettings(
            denoise = denoise.toFloat(),
            sharpen = AI_SHARPEN.toFloat(),
            clarity = clarity.toFloat(),
            upscale = upscale,
            deblock = deblock.toFloat(),
            blocks = blocks,
            ai = true,
        ).rounded()
    }

    companion object {
        private const val AI_SHARPEN = 0.15
        private const val MAX_SHARPEN_WHEN_COMPRESSED = 0.5
        private const val MIN_SHARPEN_WHEN_ENLARGED = 0.6
        private const val MAX_EXTRA_REACH = 0.5
        private const val MAX_AUTO_SHARPEN = 0.75
        private const val MIN_DENOISE_WHEN_COMPRESSED = 0.3

        /**
         * Combines frames by taking the median of each measurement, and the block grid
         * that most of [blockGrids] (one per frame, measured on whole frames) agree on.
         */
        fun fromFrames(
            size: PixelSize,
            frames: List<LumaImage>,
            blockGrids: List<BlockGrid?> = emptyList(),
        ): VideoAnalysis {
            require(frames.isNotEmpty()) { "Need at least one frame" }
            return VideoAnalysis(
                size = size,
                noiseSigma = median(frames.map(ImageMetrics::noiseSigma)),
                blurScore = median(frames.map(ImageMetrics::blurScore)),
                contrast = median(frames.map(ImageMetrics::contrast)),
                blocks = BlockDetector.combine(blockGrids),
            )
        }

        private fun median(values: List<Double>): Double {
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
        }
    }
}
