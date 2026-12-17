package com.example.clarity.ai

import com.example.clarity.PixelSize
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A picture with one byte each of red, green, blue and alpha per pixel, rows from the
 * top. Holds no Android types so the upscaling can be tested on the development machine.
 */
class RgbaImage(
    val width: Int,
    val height: Int,
    val pixels: ByteArray = ByteArray(width * height * 4),
) {
    init {
        require(width > 0 && height > 0) { "Size must be positive: $width × $height" }
        require(pixels.size == width * height * 4) { "Expected ${width * height * 4} bytes, got ${pixels.size}" }
    }
}

/** A neural network that enlarges square tiles of a fixed size. */
interface TileModel {
    /** Width and height of an input tile, in pixels. */
    val tileSize: Int

    /** How many times wider and taller an output tile is. */
    val scale: Int

    /**
     * Enlarges one tile. [input] holds `tileSize²` pixels and [output] receives
     * `(tileSize × scale)²`, both as red, green, blue in 0..1, row by row from the top.
     */
    fun run(input: FloatArray, output: FloatArray)
}

/**
 * Enlarges whole pictures with a [TileModel], which only takes small tiles.
 *
 * The picture is cut into tiles that overlap by twice [overlap] pixels. The network
 * looks a few dozen pixels around each pixel, so near a tile's edge it would see a
 * false border; only the middle of each tile is kept, and neighbouring tiles cover the
 * rest. The enlarged picture is then shrunk to the requested size by averaging each
 * output pixel's area, tile by tile, so the full-size result never has to be held in
 * memory.
 *
 * Not thread-safe: use each instance from one thread.
 */
class TiledUpscaler(private val model: TileModel, private val overlap: Int = DEFAULT_OVERLAP) {

    private val tile = model.tileSize
    private val scale = model.scale
    private val outTile = tile * scale
    private val input = FloatArray(tile * tile * 3)
    private val output = FloatArray(outTile * outTile * 3)

    init {
        require(tile > 2 * overlap) { "Tiles of $tile pixels can't overlap by $overlap on each side" }
        require(overlap >= 0 && scale >= 1)
    }

    /** How many tiles a picture of [size] takes, for estimating the time. */
    fun tileCount(size: PixelSize): Int = countTiles(size, tile, overlap)

    /**
     * Enlarges [source] [TileModel.scale] times with the network and returns it resized
     * to [outWidth] × [outHeight], which may be at most that large. Returns null if
     * [isCancelled] turns true, which is checked before each tile.
     */
    fun upscale(
        source: RgbaImage,
        outWidth: Int,
        outHeight: Int,
        isCancelled: () -> Boolean = { false },
    ): RgbaImage? {
        require(outWidth in 1..source.width * scale && outHeight in 1..source.height * scale) {
            "Can't make $outWidth × $outHeight from ${source.width} × ${source.height} at ${scale}x"
        }
        val columns = tileSpans(source.width, tile, overlap)
        val rows = tileSpans(source.height, tile, overlap)
        val xMap = AreaMap(source.width * scale, outWidth)
        val yMap = AreaMap(source.height * scale, outHeight)
        val result = RgbaImage(outWidth, outHeight)

        // Output rows that a row of tiles adds to. Rows are written out once no later
        // tile can add to them; the last one or two carry over to the next row of tiles.
        val bandRows = rows.maxOf { yMap.lastTarget(it.keepTo * scale) - yMap.first[it.keepFrom * scale] + 1 }
        val band = FloatArray(bandRows * outWidth * 3)
        var bandStart = 0
        val lineSum = FloatArray(outWidth * 3)

        for ((rowIndex, row) in rows.withIndex()) {
            for (column in columns) {
                if (isCancelled()) return null
                fillInput(source, column.start, row.start)
                model.run(input, output)
                addTile(column, row, xMap, yMap, band, bandStart, lineSum)
            }
            // Rows before the next tile row's first output row are complete.
            val complete = if (rowIndex == rows.lastIndex) {
                outHeight
            } else {
                yMap.first[rows[rowIndex + 1].keepFrom * scale]
            }
            bandStart = flush(band, bandStart, complete, result)
        }
        return result
    }

    /** Copies the tile at ([x], [y]) into [input], repeating the edge pixels past the border. */
    private fun fillInput(source: RgbaImage, x: Int, y: Int) {
        val pixels = source.pixels
        var i = 0
        for (ty in 0 until tile) {
            val sy = min(y + ty, source.height - 1)
            val rowOffset = sy * source.width
            for (tx in 0 until tile) {
                val p = (rowOffset + min(x + tx, source.width - 1)) * 4
                input[i] = BYTE_TO_UNIT[pixels[p].toInt() and 0xFF]
                input[i + 1] = BYTE_TO_UNIT[pixels[p + 1].toInt() and 0xFF]
                input[i + 2] = BYTE_TO_UNIT[pixels[p + 2].toInt() and 0xFF]
                i += 3
            }
        }
    }

    /** Adds the kept part of [output] to [band], averaged down to the output size. */
    private fun addTile(
        column: TileSpan,
        row: TileSpan,
        xMap: AreaMap,
        yMap: AreaMap,
        band: FloatArray,
        bandStart: Int,
        lineSum: FloatArray,
    ) {
        val u0 = column.keepFrom * scale
        val u1 = column.keepTo * scale
        val xFirst = xMap.first[u0]
        val xLast = xMap.lastTarget(u1)
        val width = xMap.targetLength
        for (v in row.keepFrom * scale until row.keepTo * scale) {
            // Average this enlarged row across the output columns...
            lineSum.fill(0f, xFirst * 3, (xLast + 1) * 3)
            var o = ((v - row.start * scale) * outTile + (u0 - column.start * scale)) * 3
            for (u in u0 until u1) {
                val r = output[o].coerceIn(0f, 1f)
                val g = output[o + 1].coerceIn(0f, 1f)
                val b = output[o + 2].coerceIn(0f, 1f)
                o += 3
                val x = xMap.first[u] * 3
                val w0 = xMap.weight0[u]
                lineSum[x] += w0 * r
                lineSum[x + 1] += w0 * g
                lineSum[x + 2] += w0 * b
                val w1 = xMap.weight1[u]
                if (w1 > 0f) {
                    lineSum[x + 3] += w1 * r
                    lineSum[x + 4] += w1 * g
                    lineSum[x + 5] += w1 * b
                }
            }
            // ...then add it to the output rows it falls in.
            val y = yMap.first[v] - bandStart
            addLine(band, y, yMap.weight0[v], lineSum, width, xFirst, xLast)
            val w1 = yMap.weight1[v]
            if (w1 > 0f) addLine(band, y + 1, w1, lineSum, width, xFirst, xLast)
        }
    }

    private fun addLine(
        band: FloatArray,
        bandRow: Int,
        weight: Float,
        line: FloatArray,
        width: Int,
        xFirst: Int,
        xLast: Int,
    ) {
        val offset = bandRow * width * 3
        for (i in xFirst * 3 until (xLast + 1) * 3) {
            band[offset + i] += weight * line[i]
        }
    }

    /**
     * Writes output rows from [bandStart] up to [complete] into [result], moves the
     * rest to the top of the band and returns the new first row of the band.
     */
    private fun flush(band: FloatArray, bandStart: Int, complete: Int, result: RgbaImage): Int {
        val width = result.width
        val pixels = result.pixels
        for (y in bandStart until complete) {
            var b = (y - bandStart) * width * 3
            var p = y * width * 4
            for (x in 0 until width) {
                pixels[p] = toByte(band[b])
                pixels[p + 1] = toByte(band[b + 1])
                pixels[p + 2] = toByte(band[b + 2])
                pixels[p + 3] = OPAQUE
                b += 3
                p += 4
            }
        }
        val done = (complete - bandStart) * width * 3
        band.copyInto(band, destinationOffset = 0, startIndex = done, endIndex = band.size)
        band.fill(0f, band.size - done, band.size)
        return complete
    }

    companion object {
        /**
         * Pixels dropped at each inner edge of a tile. Real-ESRGAN's own tiling uses 10;
         * the network's 33 layers see 33 pixels out, but the far ones matter little.
         */
        const val DEFAULT_OVERLAP = 12

        private const val OPAQUE = 0xFF.toByte()

        private val BYTE_TO_UNIT = FloatArray(256) { it / 255f }

        private fun toByte(value: Float): Byte = (value * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
    }
}

/** How many tiles of [tileSize] pixels, overlapping by twice [overlap], cover a picture of [size]. */
fun countTiles(size: PixelSize, tileSize: Int, overlap: Int): Int =
    tileSpans(size.width, tileSize, overlap).size * tileSpans(size.height, tileSize, overlap).size

/** Where a tile starts along one side, and the part of it, [keepFrom] to [keepTo], that is used. */
internal data class TileSpan(val start: Int, val keepFrom: Int, val keepTo: Int)

/**
 * Tiles of [tile] pixels covering [length], each overlapping the next by at least
 * twice [overlap]. The kept parts meet halfway through each overlap and together cover
 * the whole length once. A length shorter than a tile gets one tile, padded past the end.
 */
internal fun tileSpans(length: Int, tile: Int, overlap: Int): List<TileSpan> {
    require(length > 0) { "Length must be positive: $length" }
    if (length <= tile) return listOf(TileSpan(0, 0, length))
    val step = tile - 2 * overlap
    val starts = ArrayList<Int>()
    var start = 0
    while (start + tile < length) {
        starts += start
        start += step
    }
    // The last tile ends at the edge, overlapping its neighbour more than the others do.
    starts += length - tile
    return starts.indices.map { i ->
        TileSpan(
            start = starts[i],
            keepFrom = if (i == 0) 0 else (starts[i - 1] + tile + starts[i]) / 2,
            keepTo = if (i == starts.lastIndex) length else (starts[i] + tile + starts[i + 1]) / 2,
        )
    }
}

/**
 * Shrinks [sourceLength] pixels to [targetLength] by averaging: each source pixel goes
 * into the one or two target pixels it overlaps, weighted by how much of each it covers.
 */
internal class AreaMap(sourceLength: Int, val targetLength: Int) {
    /** The first target pixel each source pixel falls in. */
    val first = IntArray(sourceLength)

    /** How much each source pixel adds to [first], and to the target pixel after it. */
    val weight0 = FloatArray(sourceLength)
    val weight1 = FloatArray(sourceLength)

    init {
        require(targetLength in 1..sourceLength) { "Can't average $sourceLength pixels into $targetLength" }
        val ratio = sourceLength.toDouble() / targetLength
        for (u in 0 until sourceLength) {
            val from = u / ratio
            val to = (u + 1) / ratio
            val x = min(floor(from + EPSILON).toInt(), targetLength - 1)
            first[u] = x
            val boundary = (x + 1).toDouble()
            if (to <= boundary + EPSILON || x + 1 >= targetLength) {
                weight0[u] = (min(to, boundary) - from).toFloat()
            } else {
                weight0[u] = (boundary - from).toFloat()
                weight1[u] = (to - boundary).toFloat()
            }
        }
    }

    /** The last target pixel that source pixels before [end] add to. */
    fun lastTarget(end: Int): Int = first[end - 1] + if (weight1[end - 1] > 0f) 1 else 0

    private companion object {
        const val EPSILON = 1e-9
    }
}

/** Frames with more pixels than this are shrunk before the AI pass: about 960 × 540. */
const val MAX_AI_INPUT_PIXELS = 960 * 544

/**
 * The size to give the AI a frame of [source] at, for an output of [output]. Large
 * frames are shrunk to about [maxPixels], since the time taken grows with the pixel
 * count, but never so far that the 4× enlargement ([scale]) falls short of [output].
 */
fun aiInputSize(
    source: PixelSize,
    output: PixelSize,
    scale: Int = 4,
    maxPixels: Int = MAX_AI_INPUT_PIXELS,
): PixelSize {
    val pixels = source.width.toDouble() * source.height
    val shrink = if (pixels <= maxPixels) 1.0 else sqrt(pixels / maxPixels)
    fun side(length: Int, outLength: Int): Int {
        val shrunk = ceil(length / shrink - 1e-9).toInt()
        val needed = ceil(outLength.toDouble() / scale).toInt()
        return max(shrunk, needed).coerceIn(1, length)
    }
    return PixelSize(side(source.width, output.width), side(source.height, output.height))
}

/**
 * The size frames of [source] go to the AI at, for an output of [output]. Video made
 * of pixels enlarged [pixelShrink] times is shrunk back to its real pixels first. Then
 * [aiInputSize] applies.
 */
fun aiFrameSize(source: PixelSize, output: PixelSize, pixelShrink: Int): PixelSize {
    val real = if (pixelShrink > 1) {
        PixelSize(
            max(1, (source.width.toFloat() / pixelShrink).roundToInt()),
            max(1, (source.height.toFloat() / pixelShrink).roundToInt()),
        )
    } else {
        source
    }
    return aiInputSize(real, output)
}
