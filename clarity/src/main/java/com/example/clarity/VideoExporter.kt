package com.example.clarity

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.example.clarity.ai.AiEngine
import com.example.clarity.effects.EnhancePipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Where an exported video was saved. */
data class SavedVideo(val uri: Uri, val displayName: String)

/**
 * Re-encodes a video with the enhancement effects and saves it to Movies/Clarity.
 * Must be called on the main thread; the heavy work runs on Media3's own threads.
 */
@OptIn(UnstableApi::class)
class VideoExporter(context: Context) {

    private val context = context.applicationContext

    /**
     * Exports [source] and returns the saved copy. Cancelling the coroutine stops the
     * export and deletes the partial file. [onProgress] gets 0 to 100.
     */
    suspend fun export(
        source: Uri,
        info: VideoInfo,
        settings: EnhanceSettings,
        onProgress: (Int) -> Unit,
    ): SavedVideo = coroutineScope {
        val dir = File(context.cacheDir, "export").apply { mkdirs() }
        // Only one save runs at a time, so anything here is left from one that Android
        // ended part way.
        withContext(Dispatchers.IO) { dir.listFiles()?.forEach { it.delete() } }
        val output = File(dir, "clarity-${System.currentTimeMillis()}.mp4")
        try {
            val transformer = buildTransformer(info, settings)
            val poller = launch {
                val holder = ProgressHolder()
                while (isActive) {
                    if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(holder.progress)
                    }
                    delay(PROGRESS_INTERVAL_MS)
                }
            }
            try {
                runExport(transformer, composition(source, info, settings), output)
            } finally {
                poller.cancel()
            }
            onProgress(100)
            withContext(Dispatchers.IO) { saveToGallery(output, outputName(info)) }
        } finally {
            // Runs after cancelling too, so it must not be cancellable itself.
            withContext(NonCancellable + Dispatchers.IO) { output.delete() }
        }
    }

    private fun buildTransformer(info: VideoInfo, settings: EnhanceSettings): Transformer {
        val outputSize = upscaledSize(info.size, settings.upscale.factor)
        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(exportBitrate(outputSize, info.frameRate))
                    .build(),
            )
            // If the phone's encoder can't take this size or bitrate, use the closest it can.
            .setEnableFallback(true)
            .build()
        return Transformer.Builder(context)
            // H.264 plays everywhere, including older TVs and messaging apps.
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setEncoderFactory(encoderFactory)
            .apply {
                // Transformer gives up if nothing is written for 10 seconds. A large
                // frame can take the AI longer than that on a slow phone.
                if (settings.ai) setMaxDelayBetweenMuxerSamplesMs(C.TIME_UNSET)
            }
            .build()
    }

    private fun composition(source: Uri, info: VideoInfo, settings: EnhanceSettings): Composition {
        val item = EditedMediaItem.Builder(MediaItem.fromUri(source))
            .setEffects(Effects(/* audioProcessors= */ emptyList(), EnhancePipeline.export(settings)))
            .build()
        // Keep the sound if there is any, without adding a silent track to clips that have none.
        val sequence = if (info.hasAudio) {
            EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item))
        } else {
            EditedMediaItemSequence.withVideoFrom(listOf(item))
        }
        return Composition.Builder(sequence)
            // The shaders expect standard-range video. HDR phone footage is converted to
            // SDR first, so it keeps natural colours in the result.
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }

    private suspend fun runExport(transformer: Transformer, composition: Composition, output: File) =
        suspendCancellableCoroutine<Unit> { continuation ->
            transformer.addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    continuation.resume(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    continuation.resumeWithException(exportException)
                }
            })
            continuation.invokeOnCancellation {
                // Stop the AI after its current tile, so the video pipeline can shut down.
                AiEngine.get(context).cancelAll()
                // Transformer may only be used on the thread that built it.
                val main = Looper.getMainLooper()
                if (Looper.myLooper() == main) {
                    transformer.cancel()
                } else {
                    Handler(main).post { transformer.cancel() }
                }
            }
            transformer.start(composition, output.absolutePath)
        }

    private fun outputName(info: VideoInfo): String {
        val base = info.baseName?.takeIf { it.isNotBlank() }
            ?: ("Clarity_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()))
        return "${base}_clear.mp4"
    }

    /** Copies [file] into the shared Movies/Clarity folder so it shows in the gallery. */
    private fun saveToGallery(file: File, displayName: String): SavedVideo {
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, MimeTypes.VIDEO_MP4)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$ALBUM")
            // Hidden from other apps until the copy is complete.
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val item = resolver.insert(collection, values)
            ?: throw IOException("Couldn't create a file in the gallery")
        try {
            val out = resolver.openOutputStream(item)
                ?: throw IOException("Couldn't write to the gallery")
            out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(item, values, null, null)
        } catch (e: Exception) {
            resolver.delete(item, null, null)
            throw e
        }
        return SavedVideo(item, displayName)
    }

    companion object {
        const val ALBUM = "Clarity"

        private const val PROGRESS_INTERVAL_MS = 250L
    }
}
