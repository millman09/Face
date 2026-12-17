package com.example.clarity.ai

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.example.clarity.PixelSize
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate

/** What runs the AI model. */
enum class AiProcessor { GPU, CPU }

/** A frame the AI enlarged, and how long it took. */
class AiResult(val image: RgbaImage, val millis: Long, val tiles: Int, val processor: AiProcessor)

/**
 * Runs the AI upscaling model, one frame at a time, on a thread of its own. There is
 * one for the whole app, shared by the preview and saving.
 *
 * The model is loaded on first use, onto the GPU if the phone's GPU can run it and
 * onto the CPU if not, and unloaded again after a minute without work to free memory.
 */
class AiEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ClarityAi")
    }
    private val cancelled = AtomicInteger()

    // Only touched on the executor's thread.
    private var model: LiteRtTileModel? = null
    private var upscaler: TiledUpscaler? = null
    private var unload: ScheduledFuture<*>? = null

    /** Milliseconds one tile took in the last frame, or 0 before the first. */
    @Volatile
    var millisPerTile: Double = 0.0
        private set

    /** What ran the last frame, or null before the first. */
    @Volatile
    var processor: AiProcessor? = null
        private set

    /** How many tiles a frame of [size] is cut into. */
    fun tileCount(size: PixelSize): Int =
        countTiles(size, LiteRtTileModel.TILE_SIZE, TiledUpscaler.DEFAULT_OVERLAP)

    /**
     * Enlarges [image] with the model and resizes it to [outWidth] × [outHeight]. The
     * result is null if [isCancelled] turned true or [cancelAll] was called before it
     * finished. Fails with the model's error if it can't be loaded.
     */
    fun upscale(
        image: RgbaImage,
        outWidth: Int,
        outHeight: Int,
        isCancelled: () -> Boolean = { false },
    ): Future<AiResult?> {
        val generation = cancelled.get()
        return executor.submit(
            Callable {
                unload?.cancel(false)
                try {
                    val upscaler = loadUpscaler()
                    val tiles = tileCount(PixelSize(image.width, image.height))
                    val start = SystemClock.elapsedRealtime()
                    val result = upscaler.upscale(image, outWidth, outHeight) {
                        isCancelled() || cancelled.get() != generation
                    }
                    val millis = SystemClock.elapsedRealtime() - start
                    if (result == null) {
                        null
                    } else {
                        millisPerTile = millis.toDouble() / tiles
                        AiResult(result, millis, tiles, processor ?: AiProcessor.CPU)
                    }
                } finally {
                    unload = executor.schedule(::unloadModel, UNLOAD_AFTER_SECONDS, TimeUnit.SECONDS)
                }
            },
        )
    }

    /** Stops every frame being worked on or waiting, after the tile in progress. */
    fun cancelAll() {
        cancelled.incrementAndGet()
    }

    private fun loadUpscaler(): TiledUpscaler {
        upscaler?.let { return it }
        val loaded = LiteRtTileModel.load(appContext)
        model = loaded
        processor = loaded.processor
        return TiledUpscaler(loaded).also { upscaler = it }
    }

    private fun unloadModel() {
        model?.close()
        model = null
        upscaler = null
    }

    companion object {
        private const val UNLOAD_AFTER_SECONDS = 60L

        @Volatile
        private var instance: AiEngine? = null

        fun get(context: Context): AiEngine =
            instance ?: synchronized(this) {
                instance ?: AiEngine(context).also { instance = it }
            }
    }
}

/**
 * The Real-ESRGAN model (see `tools/build_sr_model.py`), run with LiteRT. Takes 128 ×
 * 128 tiles and returns them 4× larger. Use from the thread that loaded it only: the
 * GPU delegate is tied to it.
 */
internal class LiteRtTileModel private constructor(
    private val interpreter: Interpreter,
    private val delegate: GpuDelegate?,
) : TileModel, AutoCloseable {

    override val tileSize = TILE_SIZE
    override val scale = SCALE

    val processor = if (delegate != null) AiProcessor.GPU else AiProcessor.CPU

    private val inputBytes = ByteBuffer.allocateDirect(tileSize * tileSize * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val outputBytes = ByteBuffer.allocateDirect(tileSize * scale * tileSize * scale * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())

    override fun run(input: FloatArray, output: FloatArray) {
        inputBytes.rewind()
        inputBytes.asFloatBuffer().put(input)
        outputBytes.rewind()
        interpreter.run(inputBytes, outputBytes)
        outputBytes.rewind()
        outputBytes.asFloatBuffer().get(output)
    }

    override fun close() {
        interpreter.close()
        delegate?.close()
    }

    /**
     * Whether the model gives the right answer for a smooth test pattern: shrunk back,
     * its output should match the pattern closely. A GPU driver that gets the model
     * wrong fails this.
     */
    private fun passesSelfTest(): Boolean {
        val input = FloatArray(tileSize * tileSize * 3)
        for (y in 0 until tileSize) {
            for (x in 0 until tileSize) {
                val i = (y * tileSize + x) * 3
                input[i] = x / (tileSize - 1f)
                input[i + 1] = y / (tileSize - 1f)
                input[i + 2] = (input[i] + input[i + 1]) / 2
            }
        }
        val output = FloatArray(input.size * scale * scale)
        run(input, output)
        val outWidth = tileSize * scale
        var error = 0.0
        for (y in 0 until tileSize) {
            for (x in 0 until tileSize) {
                for (c in 0 until 3) {
                    var sum = 0.0
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            sum += output[((y * scale + dy) * outWidth + x * scale + dx) * 3 + c]
                        }
                    }
                    error += abs(sum / (scale * scale) - input[(y * tileSize + x) * 3 + c])
                }
            }
        }
        // NaN fails too. The model's own error here is about 0.005.
        return error / input.size < SELF_TEST_LIMIT
    }

    companion object {
        const val TILE_SIZE = 128
        const val SCALE = 4
        private const val ASSET = "realesr_general_x4v3.tflite"
        private const val SELF_TEST_LIMIT = 0.03

        // Change when the model file changes, so the GPU doesn't reuse old compiled code.
        private const val CACHE_KEY = "realesr_general_x4v3_t128_v1"
        private const val TAG = "ClarityAi"

        fun load(context: Context): LiteRtTileModel {
            val file = mapAsset(context)
            loadOnGpu(context, file)?.let { return it }
            val options = Interpreter.Options()
                .setNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            return LiteRtTileModel(Interpreter(file, options), null)
        }

        private fun loadOnGpu(context: Context, file: ByteBuffer): LiteRtTileModel? {
            var delegate: GpuDelegate? = null
            var model: LiteRtTileModel? = null
            try {
                val compatibility = CompatibilityList()
                val supported = compatibility.isDelegateSupportedOnThisDevice
                val gpuOptions = if (supported) compatibility.bestOptionsForThisDevice else null
                compatibility.close()
                if (gpuOptions == null) {
                    Log.i(TAG, "This phone's GPU isn't supported; using the CPU")
                    return null
                }
                // Compiling the GPU code takes a few seconds; keep it for next time.
                val cache = File(context.cacheDir, "ai-gpu").apply { mkdirs() }
                gpuOptions.setSerializationParams(cache.absolutePath, CACHE_KEY)
                delegate = GpuDelegate(gpuOptions)
                model = LiteRtTileModel(Interpreter(file, Interpreter.Options().addDelegate(delegate)), delegate)
                if (model.passesSelfTest()) return model
                Log.w(TAG, "The GPU gets the model wrong; using the CPU")
            } catch (e: Exception) {
                Log.w(TAG, "The GPU can't run the model; using the CPU", e)
            } catch (e: LinkageError) {
                Log.w(TAG, "The GPU library didn't load; using the CPU", e)
            }
            if (model != null) model.close() else delegate?.close()
            return null
        }

        private fun mapAsset(context: Context): ByteBuffer =
            context.assets.openFd(ASSET).use { fd ->
                FileInputStream(fd.fileDescriptor).use { stream ->
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
    }
}
