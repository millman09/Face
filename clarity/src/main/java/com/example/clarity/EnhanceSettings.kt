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
) {
    init {
        require(denoise in 0f..1f) { "denoise must be in 0..1, was $denoise" }
        require(sharpen in 0f..1f) { "sharpen must be in 0..1, was $sharpen" }
        require(clarity in 0f..1f) { "clarity must be in 0..1, was $clarity" }
    }

    /** True when the exported video would look the same as the original. */
    val isNoOp: Boolean
        get() = denoise == 0f && sharpen == 0f && clarity == 0f && upscale == Upscale.OFF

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

    /** Values for the sharpen and local-contrast shader. */
    val sharpenShader: SharpenShaderValues
        get() = SharpenShaderValues(
            amount = 1.8f * sharpen,
            clarity = 0.6f * clarity,
            // After upscaling, blur spans more pixels, so look further for edges.
            radius = upscale.factor,
            // Ignore differences smaller than this so sharpening does not bring back
            // the grain the denoiser removed. About one 8-bit step, more when the
            // user asked for heavy denoising.
            coring = 0.003f + 0.004f * denoise,
            // Allow edges to overshoot their neighbours by this much. A little crispness
            // without the bright and dark outlines of over-sharpened video.
            overshoot = 0.015f,
        )

    /** Rounds each strength to the nearest whole percent, as shown on the sliders. */
    fun rounded(): EnhanceSettings = copy(
        denoise = roundPercent(denoise),
        sharpen = roundPercent(sharpen),
        clarity = roundPercent(clarity),
    )

    companion object {
        val OFF = EnhanceSettings()

        private fun roundPercent(value: Float) = (value * 100f).roundToInt() / 100f
    }
}

data class DenoiseShaderValues(val strength: Float, val rangeFactor: Float, val spatialFactor: Float)

data class SharpenShaderValues(
    val amount: Float,
    val clarity: Float,
    val radius: Float,
    val coring: Float,
    val overshoot: Float,
)

/** Ready-made strengths. [AUTO] uses values measured from the video itself. */
enum class Preset(val denoise: Float, val sharpen: Float, val clarity: Float) {
    AUTO(0f, 0f, 0f),
    GENTLE(0.20f, 0.35f, 0.15f),
    STANDARD(0.35f, 0.60f, 0.30f),
    STRONG(0.55f, 0.90f, 0.45f);

    /** Applies this preset's strengths and keeps the chosen upscale. */
    fun applyTo(settings: EnhanceSettings): EnhanceSettings =
        settings.copy(denoise = denoise, sharpen = sharpen, clarity = clarity)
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
