package com.example.clarity.effects

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.example.clarity.EnhanceSettings
import com.example.clarity.PixelSize
import com.example.clarity.Upscale
import com.example.clarity.upscaledSize

/** Process the whole frame. */
const val NO_SPLIT = -1f

/** Process none of the frame: show the original. */
const val SHOW_ORIGINAL = 2f

/** Show the original on the left half and the enhanced video on the right. */
const val HALF_SPLIT = 0.5f

/**
 * Where the shaders get their values. They read it on the video processing thread for
 * every frame, so the preview can follow the sliders without rebuilding the pipeline.
 */
interface ParamSource {
    val settings: EnhanceSettings

    /** Horizontal position (0..1) left of which frames stay unprocessed. */
    val split: Float
}

/** Values that never change, for exporting. */
class FixedParams(override val settings: EnhanceSettings) : ParamSource {
    override val split: Float = NO_SPLIT
}

/** Values the preview screen changes while the video plays. */
class LiveParams(initial: EnhanceSettings) : ParamSource {
    @Volatile
    override var settings: EnhanceSettings = initial

    @Volatile
    override var split: Float = NO_SPLIT
}

/**
 * Which passes the preview's chain of effects holds. Strengths can change while the
 * video plays, but when this changes the chain has to be rebuilt.
 */
data class PreviewShape(
    val upscale: Upscale,
    val deblock: Boolean,
    val ai: Boolean = false,
    val aiPixelShrink: Int = 1,
) {
    companion object {
        fun of(settings: EnhanceSettings) = PreviewShape(
            upscale = settings.upscale,
            // Even at zero strength a pass costs a full-frame copy, so block smoothing is
            // left out for videos that showed no blocks until the user asks for it.
            deblock = settings.blocks != null || settings.deblock > 0f,
            ai = settings.ai,
            aiPixelShrink = settings.aiPixelShrink,
        )
    }
}

/** Builds the list of Media3 video effects for a set of settings. */
@OptIn(UnstableApi::class)
object EnhancePipeline {

    /**
     * Effects for the live preview, laid out as [PreviewShape] says. Denoise, edge
     * smoothing and sharpen are always present (at zero strength they pass frames
     * through), so strengths can change while playing. With AI on, [aiPreview] decides
     * which frames the AI works on.
     */
    fun preview(params: LiveParams, aiPreview: AiPreview): List<Effect> {
        val shape = PreviewShape.of(params.settings)
        val upscale = shape.upscale
        return buildList {
            if (shape.deblock) add(DeblockEffect(params))
            add(DenoiseEffect(params))
            if (shape.ai) {
                add(AiUpscaleEffect(upscale.factor, shape.aiPixelShrink, params, aiPreview))
            } else if (upscale != Upscale.OFF) {
                add(UpscaleEffect(upscale.factor, params))
            }
            add(EdgeSmoothEffect(params))
            add(SharpenEffect(params))
        }
    }

    /** Effects for exporting: only the passes that change the picture. */
    fun export(settings: EnhanceSettings): List<Effect> {
        val params = FixedParams(settings)
        return buildList {
            if (settings.deblock > 0f) add(DeblockEffect(params))
            if (settings.denoise > 0f) add(DenoiseEffect(params))
            if (settings.ai) {
                add(AiUpscaleEffect(settings.upscale.factor, settings.aiPixelShrink, params, AiEveryFrame))
            } else if (settings.upscale != Upscale.OFF) {
                add(UpscaleEffect(settings.upscale.factor, params))
            }
            if (settings.edgeSmoothShader.strength > 0f) add(EdgeSmoothEffect(params))
            if (settings.sharpen > 0f || settings.clarity > 0f) add(SharpenEffect(params))
        }
    }
}

@OptIn(UnstableApi::class)
class DeblockEffect(private val params: ParamSource) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        DeblockProgram(useHdr, params)
}

@OptIn(UnstableApi::class)
class DenoiseEffect(private val params: ParamSource) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        DenoiseProgram(useHdr, params)
}

@OptIn(UnstableApi::class)
class UpscaleEffect(private val factor: Float, private val params: ParamSource) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        UpscaleProgram(useHdr, factor, params)
}

@OptIn(UnstableApi::class)
class EdgeSmoothEffect(private val params: ParamSource) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        EdgeSmoothProgram(useHdr, params)
}

@OptIn(UnstableApi::class)
class SharpenEffect(private val params: ParamSource) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        SharpenProgram(useHdr, params)
}

/**
 * Runs one fragment shader over the whole frame. Subclasses set their uniforms and may
 * change the output size.
 */
@OptIn(UnstableApi::class)
internal abstract class FragmentShaderProgram(
    useHdr: Boolean,
    fragmentShader: String,
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ useHdr, /* texturePoolCapacity= */ 1) {

    private val program: GlProgram = try {
        GlProgram(Shaders.VERTEX, fragmentShader)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    protected var inputWidth: Int = 1
        private set
    protected var inputHeight: Int = 1
        private set

    init {
        // Draw over the whole output, from -1 to 1 on both axes.
        program.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    final override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth
        this.inputHeight = inputHeight
        return outputSize(inputWidth, inputHeight)
    }

    protected open fun outputSize(inputWidth: Int, inputHeight: Int): Size =
        Size(inputWidth, inputHeight)

    protected abstract fun setUniforms(program: GlProgram)

    final override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex= */ 0)
            setUniforms(program)
            program.bindAttributesAndUniforms()
            // The four-vertex triangle strip forms a quad over the whole frame.
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, /* first= */ 0, /* count= */ 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    protected fun texelSize() = floatArrayOf(1f / inputWidth, 1f / inputHeight)
}

@OptIn(UnstableApi::class)
internal class DeblockProgram(
    useHdr: Boolean,
    private val params: ParamSource,
) : FragmentShaderProgram(useHdr, Shaders.DEBLOCK) {
    override fun setUniforms(program: GlProgram) {
        val values = params.settings.deblockShader
        val grid = values.grid
        program.setFloatsUniform("uInputSize", floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat()))
        program.setFloatUniform("uBlockSize", grid.size.toFloat())
        // The grid was measured from the top of the picture. OpenGL counts rows from
        // the bottom, which is where frames start here.
        program.setFloatsUniform(
            "uBlockOrigin",
            floatArrayOf(grid.originX.toFloat(), grid.originFromBottom(inputHeight).toFloat()),
        )
        program.setFloatUniform("uStepWidth", values.stepWidth)
        program.setFloatUniform("uThreshold", values.threshold)
        program.setFloatUniform("uFlatness", values.flatness)
        program.setFloatUniform("uSplit", params.split)
    }
}

@OptIn(UnstableApi::class)
internal class DenoiseProgram(
    useHdr: Boolean,
    private val params: ParamSource,
) : FragmentShaderProgram(useHdr, Shaders.DENOISE) {
    override fun setUniforms(program: GlProgram) {
        val values = params.settings.denoiseShader
        program.setFloatsUniform("uTexelSize", texelSize())
        program.setFloatUniform("uStrength", values.strength)
        program.setFloatUniform("uRangeFactor", values.rangeFactor)
        program.setFloatUniform("uSpatialFactor", values.spatialFactor)
        program.setFloatUniform("uSplit", params.split)
    }
}

@OptIn(UnstableApi::class)
internal class UpscaleProgram(
    useHdr: Boolean,
    private val factor: Float,
    private val params: ParamSource,
) : FragmentShaderProgram(useHdr, Shaders.UPSCALE) {
    override fun outputSize(inputWidth: Int, inputHeight: Int): Size {
        val size = upscaledSize(PixelSize(inputWidth, inputHeight), factor)
        return Size(size.width, size.height)
    }

    override fun setUniforms(program: GlProgram) {
        program.setFloatsUniform(
            "uInputSize",
            floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat()),
        )
        program.setFloatUniform("uSplit", params.split)
    }
}

@OptIn(UnstableApi::class)
internal class EdgeSmoothProgram(
    useHdr: Boolean,
    private val params: ParamSource,
) : FragmentShaderProgram(useHdr, Shaders.EDGE_SMOOTH) {
    override fun setUniforms(program: GlProgram) {
        val values = params.settings.edgeSmoothShader
        program.setFloatsUniform("uTexelSize", texelSize())
        program.setFloatUniform("uRadius", values.radius)
        program.setFloatUniform("uStrength", values.strength)
        program.setFloatUniform("uSplit", params.split)
    }
}

@OptIn(UnstableApi::class)
internal class SharpenProgram(
    useHdr: Boolean,
    private val params: ParamSource,
) : FragmentShaderProgram(useHdr, Shaders.SHARPEN) {
    override fun setUniforms(program: GlProgram) {
        val values = params.settings.sharpenShader
        program.setFloatsUniform("uTexelSize", texelSize())
        program.setFloatUniform("uAmount", values.amount)
        program.setFloatUniform("uMedium", values.medium)
        program.setFloatUniform("uCrisp", values.crisp)
        program.setFloatUniform("uEdgeFloor", values.edgeFloor)
        program.setFloatUniform("uClarity", values.clarity)
        program.setFloatUniform("uRadius", values.radius)
        program.setFloatUniform("uCoring", values.coring)
        program.setFloatUniform("uOvershoot", values.overshoot)
        program.setFloatUniform("uSplit", params.split)
    }
}
