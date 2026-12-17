package com.example.clarity

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** How much larger the exported video is than the original. */
enum class Upscale(val factor: Float) {
    OFF(1f),
    X1_5(1.5f),
    X2(2f),
}

/**
 * What the user has chosen. Each strength runs from 0 (off) to 1 (strongest).
 *
 * This class holds no Android types so the mapping to shader values can be tested on
 * the development machine.
 */
data class EnhanceSettings(
    val denoise: Float = 0f,
    val sharpen: Float = 0f,
    val clarity: Float = 0f,
    val upscale: Upscale = Upscale.OFF,
    /** How much to smooth away blocks: compression squares or enlarged pixels. */
    val deblock: Float = 0f,
    /** Where the blocks are, as measured. Null if the analysis found none. */
    val blocks: BlockGrid? = null,
    /**
     * How wide the blur in the video is, as a multiple of the narrowest (1). Sharpening
     * reaches this much further. Measured, not set by the user.
     */
    val reach: Float = 1f,
    /**
     * Upscale with the AI model instead of the plain filter. It sharpens and cleans up
     * far more, but takes seconds per frame, so the preview shows it only when paused.
     */
    val ai: Boolean = false,
) {
    init {
        require(denoise in 0f..1f) { "denoise must be in 0..1, was $denoise" }
        require(sharpen in 0f..1f) { "sharpen must be in 0..1, was $sharpen" }
        require(clarity in 0f..1f) { "clarity must be in 0..1, was $clarity" }
        require(deblock in 0f..1f) { "deblock must be in 0..1, was $deblock" }
        require(reach >= 1f) { "reach must be at least 1, was $reach" }
    }

    /** True when the exported video would look the same as the original. */
    val isNoOp: Boolean
        get() = !ai && deblock == 0f && denoise == 0f && sharpen == 0f && clarity == 0f && upscale == Upscale.OFF

    /**
     * For video made of enlarged pixels, how many times to shrink frames before the AI
     * pass, which brings back the real pixels: the model works far better on those than
     * on the blocks. 1 means frames go to the AI as they are.
     */
    val aiPixelShrink: Int
        get() = if (ai && blocks?.kind == BlockKind.PIXELS) blocks.size else 1

    /**
     * Whether the AI pass gets a different picture with [other] than with these: the
     * passes before it, or the size it works at, differ. Sharpening and clarity come
     * after it, so changing them reuses the AI's result.
     */
    fun aiInputDiffers(other: EnhanceSettings): Boolean =
        ai != other.ai || deblock != other.deblock || denoise != other.denoise ||
            blocks != other.blocks || upscale != other.upscale

    /** Values for the block smoothing shader. */
    val deblockShader: DeblockShaderValues
        get() {
            val grid = blocks ?: BlockGrid.TYPICAL
            if (deblock == 0f) return DeblockShaderValues(grid, stepWidth = 1f, threshold = 0f, flatness = 0f)
            return when (grid.kind) {
                // Smooth a jump between blocks only if it is small and both blocks change
                // little next to it; bigger jumps are edges in the picture itself. In
                // 0..1 colour units: at full strength, jumps up to about 65 of 255.
                BlockKind.COMPRESSION -> DeblockShaderValues(
                    grid,
                    // Compression blocks are 8 pixels across. Larger ones come from a
                    // video enlarged after it was compressed, which also softened their
                    // edges by the same factor.
                    stepWidth = max(1f, grid.size / 8f),
                    threshold = 0.04f + 0.22f * deblock,
                    flatness = 0.02f + 0.12f * deblock,
                )
                // Every jump between enlarged pixels is an artefact. At full strength,
                // smooth them all, which joins the pixels with straight ramps.
                BlockKind.PIXELS -> DeblockShaderValues(
                    grid,
                    stepWidth = 1f,
                    threshold = 0.1f + 0.9f * deblock,
                    flatness = 0.1f + 0.9f * deblock,
                )
            }
        }

    /** Values for the edge-preserving (bilateral) noise filter. */
    val denoiseShader: DenoiseShaderValues
        get() {
            // Range sigma: how different two pixels may be and still be averaged, in 0..1
            // colour units. Larger values smooth more grain but also more fine texture.
            // Grows with the square root so the low end of the slider is gentle and 0
            // means no smoothing at all. 0.04 suits light grain, 0.07 heavy grain.
            val sigmaRange = 0.09f * sqrt(denoise)
            // Spatial sigma in pixels: how far the averaging reaches.
            val sigmaSpatial = 1.0f + 0.8f * denoise
            return DenoiseShaderValues(
                strength = denoise,
                rangeFactor = if (denoise > 0f) 1f / (2f * sigmaRange * sigmaRange) else 0f,
                spatialFactor = 1f / (2f * sigmaSpatial * sigmaSpatial),
            )
        }

    /**
     * How strongly blurred edges are steepened into hard ones, 0..1. Starts above the
     * gentlest sharpening and reaches full strength at the top of the slider.
     */
    private val crisp: Float
        get() = ((sharpen - CRISP_START) / (1f - CRISP_START)).coerceIn(0f, 1f)

    /** How far, in pixels of the output, the sharpening passes look. */
    private val sharpenRadius: Float
        get() = if (ai) {
            // The AI leaves edges one pixel wide at 4× the size it was given. They only
            // widen if its result is enlarged further, as for enlarged-pixel video.
            max(1f, upscale.factor * aiPixelShrink / AI_SCALE)
        } else {
            // Upscaling and wide blur both spread each edge over more pixels.
            upscale.factor * reach
        }

    /** Values for the pass that smooths along edges before they are sharpened. */
    val edgeSmoothShader: EdgeSmoothShaderValues
        get() = EdgeSmoothShaderValues(strength = crisp, radius = sharpenRadius)

    /**
     * Values for the sharpen and local-contrast shader. The sliders are gentle at the
     * low end and grow quickly towards the top, so 100% makes drastic changes.
     */
    val sharpenShader: SharpenShaderValues
        get() = SharpenShaderValues(
            amount = 1.2f * sharpen + 1.3f * sharpen * sharpen,
            medium = 1.5f * sharpen * sharpen,
            crisp = crisp,
            // Only edges with at least this much contrast (0..1) are steepened, so
            // shading and grain stay as they are.
            edgeFloor = 0.04f,
            clarity = 0.6f * clarity + 0.9f * clarity * clarity,
            radius = sharpenRadius,
            // Ignore differences smaller than this so sharpening does not bring back
            // the grain the denoiser removed. About one 8-bit step, more when the
            // user asked for heavy denoising.
            coring = 0.003f + 0.004f * denoise,
            // Allow edges to overshoot their neighbours by this much: a little at first,
            // to avoid the bright and dark outlines of over-sharpened video, more at
            // the top of the slider.
            overshoot = 0.015f + 0.035f * sharpen * sharpen,
        )

    /** Rounds each strength to the nearest whole percent, as shown on the sliders. */
    fun rounded(): EnhanceSettings = copy(
        deblock = roundPercent(deblock),
        denoise = roundPercent(denoise),
        sharpen = roundPercent(sharpen),
        clarity = roundPercent(clarity),
    )

    companion object {
        val OFF = EnhanceSettings()

        private const val CRISP_START = 0.15f

        /** How many times the AI model enlarges what it is given. */
        private const val AI_SCALE = 4f

        private fun roundPercent(value: Float) = (value * 100f).roundToInt() / 100f
    }
}

/**
 * Values for the block smoothing shader. [stepWidth] is how many pixels a block edge is
 * spread over, [threshold] the largest jump between blocks that counts as an artefact
 * and [flatness] the most a block may change next to its edge, both in 0..1 colour
 * units. A threshold of 0 turns the pass off.
 */
data class DeblockShaderValues(
    val grid: BlockGrid,
    val stepWidth: Float,
    val threshold: Float,
    val flatness: Float,
)

data class DenoiseShaderValues(val strength: Float, val rangeFactor: Float, val spatialFactor: Float)

data class EdgeSmoothShaderValues(val strength: Float, val radius: Float)

data class SharpenShaderValues(
    val amount: Float,
    val medium: Float,
    val crisp: Float,
    val edgeFloor: Float,
    val clarity: Float,
    val radius: Float,
    val coring: Float,
    val overshoot: Float,
)

/**
 * Ready-made strengths. [AUTO] uses values measured from the video itself; [MAX] turns
 * everything up for the most drastic change. Blocks are only smoothed when the analysis
 * found some.
 *
 * With AI on, the sliders add to what the AI does, which already sharpens and cleans a
 * lot, so each preset uses its smaller "ai" strengths.
 */
enum class Preset(
    val denoise: Float,
    val sharpen: Float,
    val clarity: Float,
    val deblock: Float,
    val aiDenoise: Float,
    val aiSharpen: Float,
    val aiClarity: Float,
) {
    AUTO(0f, 0f, 0f, 0f, 0f, 0f, 0f),
    // Grain reduction rises only a little: it softens what sharpening brings out.
    GENTLE(0.20f, 0.40f, 0.15f, 0.40f, aiDenoise = 0f, aiSharpen = 0.05f, aiClarity = 0.10f),
    STANDARD(0.30f, 0.60f, 0.30f, 0.65f, aiDenoise = 0.10f, aiSharpen = 0.15f, aiClarity = 0.20f),
    STRONG(0.35f, 0.85f, 0.45f, 0.90f, aiDenoise = 0.15f, aiSharpen = 0.35f, aiClarity = 0.35f),
    MAX(0.40f, 1.00f, 0.65f, 1.00f, aiDenoise = 0.20f, aiSharpen = 0.60f, aiClarity = 0.50f);

    /** Applies this preset's strengths and keeps the chosen upscale and AI setting. */
    fun applyTo(settings: EnhanceSettings): EnhanceSettings = settings.copy(
        denoise = if (settings.ai) aiDenoise else denoise,
        sharpen = if (settings.ai) aiSharpen else sharpen,
        clarity = if (settings.ai) aiClarity else clarity,
        deblock = when {
            settings.blocks == null -> 0f
            // The AI is given the real pixels instead, which beats smoothing the blocks.
            settings.aiPixelShrink > 1 -> 0f
            else -> deblock
        },
    )
}

/** A width and height in pixels. */
data class PixelSize(val width: Int, val height: Int) {
    val shortSide: Int get() = min(width, height)
    val longSide: Int get() = max(width, height)

    override fun toString() = "$width × $height"
}

/** The largest frame most phone encoders accept: 4K UHD in either orientation. */
const val MAX_OUTPUT_LONG_SIDE = 3840
const val MAX_OUTPUT_SHORT_SIDE = 2160

/**
 * Size of a frame after upscaling [input] by [factor], limited to 4K and rounded to
 * even numbers because video encoders reject odd sizes. Never smaller than the input
 * (apart from rounding an odd size down to even).
 */
fun upscaledSize(input: PixelSize, factor: Float): PixelSize {
    require(input.width > 0 && input.height > 0) { "Size must be positive: $input" }
    require(factor >= 1f) { "Upscale factor must be at least 1: $factor" }
    val limit = min(
        MAX_OUTPUT_LONG_SIDE.toFloat() / input.longSide,
        MAX_OUTPUT_SHORT_SIDE.toFloat() / input.shortSide,
    )
    val scale = max(1f, min(factor, limit))
    return PixelSize(
        width = evenAtLeastTwo((input.width * scale).roundToInt()),
        height = evenAtLeastTwo((input.height * scale).roundToInt()),
    )
}

private fun evenAtLeastTwo(value: Int) = max(2, value - value % 2)

/**
 * Bits per pixel per frame for exports. Sharpened video has more fine detail to keep,
 * so this is about twice what phones typically record at: roughly 9 Mbit/s for 1080p
 * at 30 frames per second.
 */
private const val EXPORT_BITS_PER_PIXEL = 0.14
private const val MIN_EXPORT_BITRATE = 2_000_000L
private const val MAX_EXPORT_BITRATE = 60_000_000L

/** Video bitrate, in bits per second, to request from the encoder. */
fun exportBitrate(size: PixelSize, frameRate: Float): Int =
    (size.width.toLong() * size.height * frameRate * EXPORT_BITS_PER_PIXEL)
        .roundToLong()
        .coerceIn(MIN_EXPORT_BITRATE, MAX_EXPORT_BITRATE)
        .toInt()
