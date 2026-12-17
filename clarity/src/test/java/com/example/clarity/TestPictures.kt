package com.example.clarity

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// Synthetic pictures for the measurement tests.

internal fun flat(w: Int, h: Int, value: Float) = LumaImage(w, h, FloatArray(w * h) { value })

internal fun addNoise(image: LumaImage, sigma: Double, seed: Long): LumaImage {
    val random = Random(seed)
    val pixels = FloatArray(image.pixels.size) { i ->
        (image.pixels[i] + random.nextGaussian() * sigma).toFloat()
    }
    return LumaImage(image.width, image.height, pixels)
}

/**
 * Overlapping flat rectangles of random brightness with a gentle shading, like the
 * "dead leaves" model of natural images: plenty of sharp edges, no grain.
 */
internal fun deadLeaves(w: Int, h: Int, seed: Long): LumaImage {
    val random = Random(seed)
    val pixels = FloatArray(w * h) { 128f }
    repeat(40) {
        val rw = 16 + random.nextInt(w / 2)
        val rh = 16 + random.nextInt(h / 2)
        val x0 = random.nextInt(w)
        val y0 = random.nextInt(h)
        val level = 30f + random.nextInt(196)
        for (y in y0 until min(h, y0 + rh)) {
            for (x in x0 until min(w, x0 + rw)) pixels[y * w + x] = level
        }
    }
    for (y in 0 until h) {
        for (x in 0 until w) {
            pixels[y * w + x] += (6 * sin(x / 17.0) * sin(y / 23.0)).toFloat()
        }
    }
    return LumaImage(w, h, pixels)
}

/** Round-trips [image] through a JPEG encoder at the given quality (0 to 100). */
internal fun jpeg(image: LumaImage, quality: Int): LumaImage {
    val w = image.width
    val h = image.height
    val gray = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
    val raster = gray.raster
    for (y in 0 until h) {
        for (x in 0 until w) raster.setSample(x, y, 0, image[x, y].roundToInt().coerceIn(0, 255))
    }
    val bytes = ByteArrayOutputStream()
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val params = writer.defaultWriteParam.apply {
        compressionMode = ImageWriteParam.MODE_EXPLICIT
        compressionQuality = quality / 100f
    }
    ImageIO.createImageOutputStream(bytes).use { out ->
        writer.output = out
        writer.write(null, IIOImage(gray, null, null), params)
    }
    writer.dispose()
    val decoded = ImageIO.read(ByteArrayInputStream(bytes.toByteArray())).raster
    return LumaImage(w, h, FloatArray(w * h) { i -> decoded.getSample(i % w, i / w, 0).toFloat() })
}

internal fun gaussianBlur(image: LumaImage, sigma: Double): LumaImage {
    val radius = (sigma * 3).roundToInt()
    val kernel = DoubleArray(2 * radius + 1) { i ->
        val d = (i - radius).toDouble()
        exp(-d * d / (2 * sigma * sigma))
    }
    val total = kernel.sum()
    val w = image.width
    val h = image.height
    fun pass(src: FloatArray, horizontal: Boolean): FloatArray = FloatArray(src.size) { index ->
        val x = index % w
        val y = index / w
        var sum = 0.0
        for (k in -radius..radius) {
            val sx = if (horizontal) min(w - 1, max(0, x + k)) else x
            val sy = if (horizontal) y else min(h - 1, max(0, y + k))
            sum += src[sy * w + sx] * kernel[k + radius]
        }
        (sum / total).toFloat()
    }
    return LumaImage(w, h, pass(pass(image.pixels, true), false))
}
