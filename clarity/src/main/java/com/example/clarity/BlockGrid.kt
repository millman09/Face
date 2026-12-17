package com.example.clarity

import kotlin.math.abs
import kotlin.math.min

/** What makes a video look blocky. */
enum class BlockKind {
    /**
     * Compression blocks. Video formats code the picture in tiles of 8 x 8 or 16 x 16
     * pixels, and when too little data is spent on it each tile turns into a flat patch.
     */
    COMPRESSION,

    /** Enlarged pixels: a small video blown up without smoothing, so each pixel is a square. */
    PIXELS,
}

/**
 * Where the squares of a blocky video are: [size] pixels across, with one starting
 * [originX] pixels from the left edge and [originY] pixels from the top.
 */
data class BlockGrid(
    val size: Int,
    val originX: Int,
    val originY: Int,
    val kind: BlockKind,
    /**
     * How much brighter or darker the block edges are than the inside of the blocks,
     * as a ratio: about 1 when there are no blocks, 2 when they show clearly and 5 or
     * more when the blocks are flat squares.
     */
    val strength: Double,
) {
    init {
        require(size in 2..MAX_BLOCK_SIZE) { "Block size must be 2..$MAX_BLOCK_SIZE, was $size" }
        require(originX in 0 until size && originY in 0 until size) {
            "Origin must be within one block: ($originX, $originY) for size $size"
        }
    }

    /**
     * Where a block starts counting rows from the bottom of a picture [height] pixels
     * high, as OpenGL numbers them.
     */
    fun originFromBottom(height: Int): Int = (height - originY).mod(size)

    companion object {
        const val MAX_BLOCK_SIZE = 16

        /**
         * Where compression blocks usually are: 8 x 8 from the top-left corner. Used when
         * the user smooths blocks that the analysis didn't find.
         */
        val TYPICAL = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength = 1.0)
    }
}

/**
 * How much brightness changes, on average, across each boundary between neighbouring
 * columns and between neighbouring rows of a frame. Blocky video shows a peak at every
 * block edge.
 *
 * `columns[i]` is the mean change between column `i - 1` and column `i`; `columns[0]` is
 * unused. The same goes for [rows].
 */
class EdgeProfile(val columns: DoubleArray, val rows: DoubleArray) {

    /** Builds a profile from one row of brightness values at a time. */
    class Builder(private val width: Int) {
        private val columnSums = DoubleArray(width)
        private val rowChanges = ArrayList<Double>()
        private var previous: FloatArray? = null

        init {
            require(width > 0) { "Width must be positive: $width" }
        }

        /** Adds the next row, top to bottom. The array is copied. */
        fun addRow(row: FloatArray) {
            require(row.size == width) { "Expected $width values, got ${row.size}" }
            for (x in 1 until width) columnSums[x] += abs(row[x] - row[x - 1]).toDouble()
            val above = previous
            if (above == null) {
                rowChanges += 0.0
                previous = row.copyOf()
            } else {
                var sum = 0.0
                for (x in 0 until width) sum += abs(row[x] - above[x]).toDouble()
                rowChanges += sum / width
                row.copyInto(above)
            }
        }

        fun build(): EdgeProfile {
            val rowCount = rowChanges.size
            val columns = DoubleArray(width) { x -> if (x == 0 || rowCount == 0) 0.0 else columnSums[x] / rowCount }
            return EdgeProfile(columns, rowChanges.toDoubleArray())
        }
    }

    companion object {
        fun of(image: LumaImage): EdgeProfile {
            val builder = Builder(image.width)
            for (y in 0 until image.height) {
                builder.addRow(image.pixels.copyOfRange(y * image.width, (y + 1) * image.width))
            }
            return builder.build()
        }
    }
}

/** Finds the grid of squares in blocky video. */
object BlockDetector {

    /**
     * Block edges must stand out at least this much ([BlockGrid.strength]). Clean
     * pictures, including JPEG photos, score at most about 1.2; visibly blocky video 1.7
     * or more.
     */
    const val MIN_STRENGTH = 1.4

    /** Edges this strong mean the blocks are flat squares: enlarged pixels. */
    private const val FLAT_SQUARES_STRENGTH = 5.0

    /** Compression blocks are 8 or 16 pixels across; smaller squares are enlarged pixels. */
    private const val LARGEST_PIXEL_SCALE = 6

    /**
     * A grid of 16 lines up with every other edge of a grid of 8, so it can score as
     * well or better. Take the finest grid that scores at least this share of the best.
     */
    private const val FINER_GRID_SHARE = 0.8

    /** Added to every change so near-flat areas don't produce huge ratios: half a step. */
    private const val FLOOR = 0.5

    /** Too few block edges to judge by. */
    private const val MIN_EDGES = 4

    /** The block grid in one frame, or null if it doesn't look blocky. */
    fun detect(profile: EdgeProfile): BlockGrid? {
        val sizes = 2..BlockGrid.MAX_BLOCK_SIZE
        val alongX = sizes.associateWith { bestPhase(profile.columns, it) }
        val alongY = sizes.associateWith { bestPhase(profile.rows, it) }
        // Blocks are square, so a grid must show in both directions.
        fun score(size: Int) = min(alongX.getValue(size).score, alongY.getValue(size).score)
        val best = sizes.maxBy(::score)
        val size = sizes.first { best % it == 0 && score(it) >= FINER_GRID_SHARE * score(best) }
        val strength = score(size)
        if (strength < MIN_STRENGTH) return null
        return BlockGrid(
            size = size,
            originX = alongX.getValue(size).phase,
            originY = alongY.getValue(size).phase,
            kind = kindOf(size, strength),
            strength = strength,
        )
    }

    /**
     * The grid most frames agree on, or null if none does. At least two frames must
     * agree (or the only one, if just one was measured), so a frame that matches a grid
     * by chance isn't enough.
     */
    fun combine(frames: List<BlockGrid?>): BlockGrid? {
        val found = frames.filterNotNull()
        val group = found
            .groupBy { Triple(it.size, it.originX, it.originY) }
            .values
            .maxByOrNull { it.size }
            ?: return null
        if (group.size < min(2, frames.size)) return null
        val strength = median(group.map { it.strength })
        val first = group.first()
        return first.copy(kind = kindOf(first.size, strength), strength = strength)
    }

    private fun kindOf(size: Int, strength: Double) =
        if (size <= LARGEST_PIXEL_SCALE || strength >= FLAT_SQUARES_STRENGTH) BlockKind.PIXELS else BlockKind.COMPRESSION

    private class Phase(val phase: Int, val score: Double)

    private fun bestPhase(changes: DoubleArray, size: Int): Phase =
        (0 until size).map { Phase(it, gridScore(changes, size, it)) }.maxBy { it.score }

    /**
     * How much the changes at block edges stand out from the changes inside the blocks
     * either side. Compares each edge with its own neighbourhood, so detailed and plain
     * parts of the picture count equally, and takes the median so a few strong edges in
     * the picture itself don't decide it.
     */
    private fun gridScore(changes: DoubleArray, size: Int, phase: Int): Double {
        val ratios = ArrayList<Double>()
        var edge = phase + size
        while (edge + size - 1 < changes.size) {
            var inside = 0.0
            for (i in edge - size + 1 until edge) inside += changes[i]
            for (i in edge + 1 until edge + size) inside += changes[i]
            inside /= 2 * (size - 1)
            ratios += (changes[edge] + FLOOR) / (inside + FLOOR)
            edge += size
        }
        return if (ratios.size < MIN_EDGES) 0.0 else median(ratios)
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }
}
