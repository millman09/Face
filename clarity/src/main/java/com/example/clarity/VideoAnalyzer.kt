package com.example.clarity

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Facts about a video file that the screen and the exporter need. */
data class VideoInfo(
    /** Frame size as shown on screen, with the file's rotation applied. */
    val size: PixelSize,
    val durationMs: Long,
    val frameRate: Float,
    /** HDR10, HDR10+ or HLG footage, as many recent phones record by default. */
    val isHdr: Boolean,
    val hasAudio: Boolean,
    /** File name without the extension, if the app that shared it gave one. */
    val baseName: String?,
)

/** Reads video facts and measures a few frames. Call off the main thread. */
object VideoAnalyzer {

    /** Frames to sample, as fractions of the duration. Skips the very start and end. */
    private val SAMPLE_POINTS = listOf(0.15, 0.35, 0.5, 0.65, 0.85)

    /**
     * Decode no larger than this, to bound memory for 4K and 8K sources. Smaller videos
     * are decoded at their own size.
     */
    private const val MAX_DECODE_LONG_SIDE = 1920

    /** Measure a centred square of at most this many pixels a side. */
    private const val MAX_ANALYSIS_SIDE = 640

    @Throws(IOException::class)
    fun probe(context: Context, uri: Uri): VideoInfo {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val width = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (width <= 0 || height <= 0) throw IOException("This file has no video track")
            val rotation = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            val durationMs = retriever.longMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val frameCount = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            val track = readVideoTrack(context, uri)
            val frameRate = track?.frameRate
                ?: if (frameCount > 0 && durationMs > 0) frameCount * 1000f / durationMs else 30f
            val sideways = rotation == 90 || rotation == 270
            return VideoInfo(
                size = if (sideways) PixelSize(height, width) else PixelSize(width, height),
                durationMs = durationMs,
                frameRate = frameRate.coerceIn(1f, 240f),
                isHdr = track?.isHdr ?: false,
                hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes",
                baseName = displayName(context, uri)?.substringBeforeLast('.'),
            )
        } catch (e: RuntimeException) {
            // MediaMetadataRetriever reports unreadable files as IllegalArgumentException
            // or RuntimeException.
            throw IOException("Can't read this video", e)
        } finally {
            retriever.release()
        }
    }

    /**
     * Measures grain, softness, contrast and blockiness on a few frames spread through
     * the video.
     */
    @Throws(IOException::class)
    fun analyze(context: Context, uri: Uri, info: VideoInfo): VideoAnalysis {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val storedW = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val storedH = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val durationUs = info.durationMs * 1000
            val samples = SAMPLE_POINTS.mapNotNull { point ->
                val timeUs = (durationUs * point).toLong()
                val bitmap = if (max(storedW, storedH) <= MAX_DECODE_LONG_SIDE) {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } else {
                    // getScaledFrameAtTime takes the stored (unrotated) size.
                    val scale = MAX_DECODE_LONG_SIDE.toFloat() / max(storedW, storedH)
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        max(2, (storedW * scale).roundToInt()),
                        max(2, (storedH * scale).roundToInt()),
                    )
                } ?: return@mapNotNull null
                val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false).also { bitmap.recycle() }
                } else {
                    bitmap
                }
                try {
                    // Blocks can only be found in a frame at its own size, as the preview
                    // and export process it.
                    val wholeFrame = readable.width == info.size.width && readable.height == info.size.height
                    Sample(centreLuma(readable), if (wholeFrame) blockGrid(readable) else null)
                } finally {
                    readable.recycle()
                }
            }
            if (samples.isEmpty()) throw IOException("Couldn't decode any frames")
            return VideoAnalysis.fromFrames(info.size, samples.map { it.luma }, samples.map { it.blocks })
        } catch (e: RuntimeException) {
            throw IOException("Can't analyse this video", e)
        } finally {
            retriever.release()
        }
    }

    private class Sample(val luma: LumaImage, val blocks: BlockGrid?)

    private fun centreLuma(bitmap: Bitmap): LumaImage {
        val side = min(MAX_ANALYSIS_SIDE, min(bitmap.width, bitmap.height))
        val left = (bitmap.width - side) / 2
        val top = (bitmap.height - side) / 2
        val argb = IntArray(side * side)
        bitmap.getPixels(argb, 0, side, left, top, side, side)
        return LumaImage.fromArgb(argb, side, side)
    }

    /** Looks for compression blocks or enlarged pixels over the whole frame. */
    private fun blockGrid(bitmap: Bitmap): BlockGrid? {
        val width = bitmap.width
        val profile = EdgeProfile.Builder(width)
        val argb = IntArray(width)
        val row = FloatArray(width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(argb, 0, width, 0, y, width, 1)
            for (x in 0 until width) row[x] = LumaImage.brightness(argb[x])
            profile.addRow(row)
        }
        return BlockDetector.detect(profile.build())
    }

    private class TrackFacts(val frameRate: Float?, val isHdr: Boolean)

    private fun readVideoTrack(context: Context, uri: Uri): TrackFacts? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?.let { format ->
                    val frameRate = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        format.getNumber(MediaFormat.KEY_FRAME_RATE)?.toFloat()
                    } else {
                        null
                    }
                    val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    } else {
                        0
                    }
                    TrackFacts(
                        frameRate = frameRate?.takeIf { it > 0f },
                        isHdr = transfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                            transfer == MediaFormat.COLOR_TRANSFER_HLG,
                    )
                }
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
    } catch (e: RuntimeException) {
        // Some apps share URIs that can be read but not queried.
        null
    }

    private fun MediaMetadataRetriever.intMetadata(key: Int): Int =
        extractMetadata(key)?.toIntOrNull() ?: 0

    private fun MediaMetadataRetriever.longMetadata(key: Int): Long =
        extractMetadata(key)?.toLongOrNull() ?: 0L
}
