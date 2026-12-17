package com.example.clarity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BlockGridTest {

    /** A detailed picture: sharp-edged shapes with fine texture, like real footage. */
    private fun scene(w: Int, h: Int, seed: Long) = addNoise(deadLeaves(w, h, seed), 4.0, seed + 100)

    @Test
    fun detect_findsEnlargedPixels() {
        val grid = BlockDetector.detect(EdgeProfile.of(enlarge(scene(80, 60, seed = 1), 4)))
        assertNotNull(grid)
        grid!!
        assertEquals(4, grid.size)
        assertEquals(0, grid.originX)
        assertEquals(0, grid.originY)
        assertEquals(BlockKind.PIXELS, grid.kind)
    }

    @Test
    fun detect_findsWhereTheSquaresStart() {
        // Drop the first column and the first two rows: squares now start at x = 3, y = 2.
        val enlarged = enlarge(scene(80, 60, seed = 2), 4)
        val grid = BlockDetector.detect(EdgeProfile.of(crop(enlarged, left = 1, top = 2)))!!
        assertEquals(4, grid.size)
        assertEquals(3, grid.originX)
        assertEquals(2, grid.originY)
    }

    @Test
    fun detect_findsOddSizedPixels() {
        val grid = BlockDetector.detect(EdgeProfile.of(enlarge(scene(100, 80, seed = 3), 3)))!!
        assertEquals(3, grid.size)
        assertEquals(BlockKind.PIXELS, grid.kind)
    }

    @Test
    fun detect_findsHeavyCompressionBlocks() {
        val compressed = jpeg(scene(320, 240, seed = 4), quality = 8)
        val grid = BlockDetector.detect(EdgeProfile.of(compressed))
        assertNotNull(grid)
        grid!!
        // JPEG, like most video formats, codes 8 x 8 blocks from the top-left corner.
        assertEquals(8, grid.size)
        assertEquals(0, grid.originX)
        assertEquals(0, grid.originY)
        assertEquals(BlockKind.COMPRESSION, grid.kind)
    }

    @Test
    fun detect_ignoresCleanPictures() {
        assertNull(BlockDetector.detect(EdgeProfile.of(scene(320, 240, seed = 5))))
        assertNull(BlockDetector.detect(EdgeProfile.of(gaussianBlur(scene(320, 240, seed = 6), 1.5))))
        // Good-quality compression leaves no blocks worth smoothing.
        assertNull(BlockDetector.detect(EdgeProfile.of(jpeg(scene(320, 240, seed = 7), quality = 85))))
    }

    @Test
    fun detect_ignoresPlainAndTinyPictures() {
        assertNull(BlockDetector.detect(EdgeProfile.of(flat(64, 48, 90f))))
        assertNull(BlockDetector.detect(EdgeProfile.of(addNoise(flat(16, 16, 90f), 5.0, seed = 8))))
    }

    @Test
    fun edgeProfile_averagesChangesAcrossEachBoundary() {
        // Two columns of 10 then two of 30, in two rows.
        val image = LumaImage(4, 2, floatArrayOf(10f, 10f, 30f, 30f, 10f, 10f, 30f, 30f))
        val profile = EdgeProfile.of(image)
        assertEquals(listOf(0.0, 0.0, 20.0, 0.0), profile.columns.toList())
        assertEquals(listOf(0.0, 0.0), profile.rows.toList())
    }

    @Test
    fun combine_needsTwoFramesToAgree() {
        val grid = BlockGrid(8, 0, 0, BlockKind.COMPRESSION, strength = 2.0)
        val other = BlockGrid(8, 4, 0, BlockKind.COMPRESSION, strength = 2.0)
        assertNull(BlockDetector.combine(listOf(grid, null, null, other, null)))
        assertEquals(grid, BlockDetector.combine(listOf(grid, null, grid, other, null)))
        // With just one frame measured, it decides.
        assertEquals(grid, BlockDetector.combine(listOf(grid)))
        assertNull(BlockDetector.combine(listOf(null, null)))
        assertNull(BlockDetector.combine(emptyList()))
    }

    @Test
    fun combine_takesTheMedianStrength() {
        val strengths = listOf(1.6, 2.4, 3.0)
        val combined = BlockDetector.combine(strengths.map { BlockGrid(8, 0, 0, BlockKind.COMPRESSION, it) })!!
        assertEquals(2.4, combined.strength, 1e-9)
    }

    @Test
    fun originFromBottom_countsRowsAsOpenGlDoes() {
        assertEquals(0, BlockGrid(8, 0, 0, BlockKind.COMPRESSION, 2.0).originFromBottom(240))
        // 1080 rows is 67.5 blocks of 16, so the bottom row is mid-block.
        assertEquals(8, BlockGrid(16, 0, 0, BlockKind.COMPRESSION, 2.0).originFromBottom(1080))
        // Rows 2 to 5 from the top are rows 236 down to 233 from the bottom.
        assertEquals(1, BlockGrid(4, 0, 2, BlockKind.PIXELS, 6.0).originFromBottom(239))
    }

    @Test(expected = IllegalArgumentException::class)
    fun grid_originMustBeInsideOneBlock() {
        BlockGrid(8, 8, 0, BlockKind.COMPRESSION, 2.0)
    }

    /** Blows each pixel up into a [factor] x [factor] square, with no smoothing. */
    private fun enlarge(image: LumaImage, factor: Int): LumaImage {
        val w = image.width * factor
        val h = image.height * factor
        return LumaImage(w, h, FloatArray(w * h) { i -> image[(i % w) / factor, (i / w) / factor] })
    }

    private fun crop(image: LumaImage, left: Int, top: Int): LumaImage {
        val w = image.width - left
        val h = image.height - top
        return LumaImage(w, h, FloatArray(w * h) { i -> image[left + i % w, top + i / w] })
    }
}
