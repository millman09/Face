package com.example.clarity.effects

import android.content.Context
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.example.clarity.PixelSize
import com.example.clarity.ai.AiEngine
import com.example.clarity.ai.AiProcessor
import com.example.clarity.ai.AiResult
import com.example.clarity.ai.RgbaImage
import com.example.clarity.ai.aiFrameSize
import com.example.clarity.upscaledSize
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** When the AI pass runs. */
sealed interface AiMode

/** Saving: every frame goes through the AI. */
data object AiEveryFrame : AiMode

/**
 * The preview. While the video plays, frames are upscaled the plain way, which is fast
 * enough for live video. When it is paused, the screen can [request] the AI for the
 * frame on show, then redraw it. The result is kept, so redrawing the same frame (when
 * a later pass's slider moves, say) doesn't run the AI again.
 */
class AiPreview : AiMode {

    /** What happened to the last frame the AI was asked for. */
    sealed interface Event {
        data object Working : Event
        data class Done(val millis: Long, val processor: AiProcessor) : Event
        data object Stopped : Event
        data class Failed(val message: String?) : Event
        data object NotForHdr : Event
    }

    /** True while the video is paused with AI on. Frames drawn while playing skip the AI. */
    @Volatile
    var paused = false

    /** Gets each [Event] on the main thread. */
    @Volatile
    var listener: ((Event) -> Unit)? = null

    private val requests = AtomicInteger()

    @Volatile
    private var cancelledThrough = 0

    private val main = Handler(Looper.getMainLooper())

    /** Asks for the AI on the next frame drawn while [paused]. */
    fun request() {
        requests.incrementAndGet()
    }

    /** Stops the frame the AI is working on, and any requested so far. */
    fun cancel() {
        cancelledThrough = requests.get()
    }

    internal val latestRequest: Int get() = requests.get()

    internal fun isCancelled(request: Int) = request <= cancelledThrough

    internal fun post(event: Event) {
        main.post { listener?.invoke(event) }
    }
}

/**
 * Upscales frames with the AI model (see [AiEngine]), or the plain cubic way when
 * [mode] says not to. Replaces [UpscaleEffect] when AI is on, even at 1×: the model
 * then works at 4× and its result is shrunk back, which still sharpens and cleans.
 *
 * [pixelShrink] above 1 means the video is made of pixels enlarged that many times;
 * frames are shrunk back to the real pixels first, which the model handles far better
 * than the blocks (and 16 times faster, for 4× pixels).
 */
@OptIn(UnstableApi::class)
class AiUpscaleEffect(
    private val factor: Float,
    private val pixelShrink: Int,
    private val params: ParamSource,
    private val mode: AiMode,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        AiUpscaleProgram(AiEngine.get(context), useHdr, factor, pixelShrink, params, mode)
}

@OptIn(UnstableApi::class)
internal class AiUpscaleProgram(
    private val engine: AiEngine,
    private val useHdr: Boolean,
    private val factor: Float,
    private val pixelShrink: Int,
    private val params: ParamSource,
    private val mode: AiMode,
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ useHdr, /* texturePoolCapacity= */ 1) {

    private val cubic = quadProgram(Shaders.UPSCALE)
    private val shrink = quadProgram(Shaders.SHRINK)
    private val composite = quadProgram(Shaders.AI_COMPOSITE)

    private var inputSize = PixelSize(1, 1)
    private var outputSize = PixelSize(1, 1)

    /** The frame size the model is given, and the size of its result. */
    private var aiInput = PixelSize(1, 1)
    private var aiOutput = PixelSize(1, 1)

    private var shrinkTexture = NONE
    private var shrinkFbo = NONE
    private var aiTexture = NONE
    private var readBuffer: ByteBuffer = ByteBuffer.allocateDirect(4)
    private var uploadBuffer: ByteBuffer = ByteBuffer.allocateDirect(4)

    /** Checksum of the frame [aiTexture] was made from, if it holds one. */
    private var cachedFrame: Long? = null
    private var attemptedRequest = 0
    private var hdrReported = false

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        inputSize = PixelSize(inputWidth, inputHeight)
        outputSize = upscaledSize(inputSize, factor)
        aiInput = aiFrameSize(inputSize, outputSize, pixelShrink)
        aiOutput = PixelSize(
            min(outputSize.width, aiInput.width * SCALE),
            min(outputSize.height, aiInput.height * SCALE),
        )
        deleteTextures()
        cachedFrame = null
        readBuffer = ByteBuffer.allocateDirect(aiInput.width * aiInput.height * 4)
        uploadBuffer = ByteBuffer.allocateDirect(aiOutput.width * aiOutput.height * 4)
        return Size(outputSize.width, outputSize.height)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            when (mode) {
                AiEveryFrame -> drawForExport(inputTexId, presentationTimeUs)
                is AiPreview -> drawForPreview(mode, inputTexId)
            }
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    private fun drawForExport(inputTexId: Int, presentationTimeUs: Long) {
        if (useHdr) {
            // Saving converts HDR to standard range first, so this shouldn't happen.
            throw VideoFrameProcessingException("AI upscaling needs standard-range video", presentationTimeUs)
        }
        readFrame(inputTexId)
        val result = try {
            runModel { false }
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            throw VideoFrameProcessingException("AI upscaling failed: ${cause.message}", cause, presentationTimeUs)
        }
        if (result == null) {
            // Saving was cancelled. The frame is thrown away, so any picture will do.
            drawCubic(inputTexId)
            return
        }
        upload(result.image)
        drawComposite(inputTexId)
    }

    private fun drawForPreview(preview: AiPreview, inputTexId: Int) {
        if (!preview.paused || params.split >= 1f) {
            drawCubic(inputTexId)
            return
        }
        if (useHdr) {
            if (!hdrReported) preview.post(AiPreview.Event.NotForHdr)
            hdrReported = true
            drawCubic(inputTexId)
            return
        }
        val frame = readFrame(inputTexId)
        if (frame == cachedFrame) {
            drawComposite(inputTexId)
            return
        }
        val request = preview.latestRequest
        if (request <= attemptedRequest || preview.isCancelled(request)) {
            drawCubic(inputTexId)
            return
        }
        attemptedRequest = request
        preview.post(AiPreview.Event.Working)
        val result = try {
            runModel { preview.isCancelled(request) }
        } catch (e: ExecutionException) {
            Log.w(TAG, "AI preview failed", e.cause)
            preview.post(AiPreview.Event.Failed(e.cause?.message))
            drawCubic(inputTexId)
            return
        }
        if (result == null) {
            preview.post(AiPreview.Event.Stopped)
            drawCubic(inputTexId)
            return
        }
        upload(result.image)
        cachedFrame = frame
        preview.post(AiPreview.Event.Done(result.millis, result.processor))
        drawComposite(inputTexId)
    }

    /**
     * Copies the input frame, at [aiInput] size, into [readBuffer] and returns its
     * checksum. Leaves the output framebuffer bound as it found it.
     */
    private fun readFrame(inputTexId: Int): Long {
        val framebuffer = IntArray(1)
        val viewport = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, framebuffer, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, viewport, 0)
        if (aiInput == inputSize) {
            val fbo = GlUtil.createFboForTexture(inputTexId)
            readPixels()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
            GlUtil.deleteFbo(fbo)
        } else {
            if (shrinkTexture == NONE) {
                shrinkTexture = GlUtil.createTexture(aiInput.width, aiInput.height, false)
                shrinkFbo = GlUtil.createFboForTexture(shrinkTexture)
            }
            GlUtil.focusFramebufferUsingCurrentContext(shrinkFbo, aiInput.width, aiInput.height)
            val ratio = floatArrayOf(
                inputSize.width.toFloat() / aiInput.width,
                inputSize.height.toFloat() / aiInput.height,
            )
            shrink.use()
            shrink.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            shrink.setFloatsUniform("uInputSize", floatArrayOf(inputSize.width.toFloat(), inputSize.height.toFloat()))
            shrink.setFloatsUniform("uRatio", ratio)
            shrink.setFloatsUniform("uCount", floatArrayOf(samples(ratio[0]), samples(ratio[1])))
            shrink.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            readPixels()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
        }
        GLES20.glViewport(viewport[0], viewport[1], viewport[2], viewport[3])
        GlUtil.checkGlError()
        val crc = CRC32()
        crc.update(readBuffer)
        readBuffer.rewind()
        return crc.value
    }

    private fun readPixels() {
        readBuffer.clear()
        GLES20.glReadPixels(0, 0, aiInput.width, aiInput.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuffer)
        GlUtil.checkGlError()
    }

    /** Runs the model on [readBuffer] and waits for it. Null if cancelled. */
    private fun runModel(isCancelled: () -> Boolean): AiResult? {
        // OpenGL's rows start at the bottom of the picture; the model wants it upright.
        val width = aiInput.width
        val height = aiInput.height
        val row = width * 4
        val image = RgbaImage(width, height)
        for (y in 0 until height) {
            readBuffer.position((height - 1 - y) * row)
            readBuffer.get(image.pixels, y * row, row)
        }
        readBuffer.rewind()
        val job = engine.upscale(image, aiOutput.width, aiOutput.height, isCancelled)
        return try {
            job.get()
        } catch (e: InterruptedException) {
            // The video pipeline is shutting down.
            engine.cancelAll()
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun upload(image: RgbaImage) {
        val row = image.width * 4
        uploadBuffer.clear()
        for (y in image.height - 1 downTo 0) uploadBuffer.put(image.pixels, y * row, row)
        uploadBuffer.rewind()
        if (aiTexture == NONE) aiTexture = GlUtil.createTexture(aiOutput.width, aiOutput.height, false)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, aiTexture)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, image.width, image.height,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, uploadBuffer,
        )
        GlUtil.checkGlError()
    }

    private fun drawComposite(inputTexId: Int) {
        composite.use()
        composite.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        composite.setSamplerTexIdUniform("uAiSampler", aiTexture, 1)
        composite.setFloatsUniform("uAiSize", floatArrayOf(aiOutput.width.toFloat(), aiOutput.height.toFloat()))
        composite.setFloatUniform("uResample", if (aiOutput == outputSize) 0f else 1f)
        composite.setFloatUniform("uSplit", params.split)
        composite.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        // Leave texture unit 0 active, as the other passes expect.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun drawCubic(inputTexId: Int) {
        cubic.use()
        cubic.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        cubic.setFloatsUniform("uInputSize", floatArrayOf(inputSize.width.toFloat(), inputSize.height.toFloat()))
        cubic.setFloatUniform("uSplit", params.split)
        cubic.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    override fun release() {
        super.release()
        try {
            cubic.delete()
            shrink.delete()
            composite.delete()
            deleteTextures()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private fun deleteTextures() {
        if (shrinkFbo != NONE) GlUtil.deleteFbo(shrinkFbo)
        if (shrinkTexture != NONE) GlUtil.deleteTexture(shrinkTexture)
        if (aiTexture != NONE) GlUtil.deleteTexture(aiTexture)
        shrinkFbo = NONE
        shrinkTexture = NONE
        aiTexture = NONE
    }

    private companion object {
        const val TAG = "ClarityAi"
        const val NONE = -1
        const val SCALE = 4
        const val MAX_SHRINK_SAMPLES = 16f

        fun samples(ratio: Float) = min(MAX_SHRINK_SAMPLES, max(1f, ceil(ratio - 1e-4f)))

        fun quadProgram(fragmentShader: String): GlProgram {
            val program = try {
                GlProgram(Shaders.VERTEX, fragmentShader)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
            program.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
            return program
        }
    }
}
