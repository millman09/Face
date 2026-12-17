package com.example.clarity

import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView

/**
 * Pinch-to-zoom for the video preview: pinch to zoom, drag to look around while zoomed
 * and double-tap to zoom in on a spot or back out. Only the video moves; the playback
 * controls stay put. The video never moves so far that its edge comes into view.
 *
 * Needs the player to draw into a TextureView, as a SurfaceView can't be scaled.
 */
@OptIn(UnstableApi::class)
class PreviewZoom(
    private val playerView: PlayerView,
    private val onZoomChanged: (Float) -> Unit,
) {
    /** The frame that holds the video surface, sized to the video's shape. */
    private val content: View = playerView.findViewById(androidx.media3.ui.R.id.exo_content_frame)

    /** How many times larger than normal the video shows. */
    var scale = 1f
        private set

    private var offsetX = 0f
    private var offsetY = 0f

    private val scaleDetector = ScaleGestureDetector(
        playerView.context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomAround(detector.focusX, detector.focusY, scale * detector.scaleFactor)
                return true
            }
        },
    ).apply {
        // Double-tap-and-drag zooming would clash with double-tap to zoom in or out.
        isQuickScaleEnabled = false
    }

    private val gestures = GestureDetector(
        playerView.context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                if (scale <= 1f) return false
                offsetX -= distanceX
                offsetY -= distanceY
                apply()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scale > 1f) reset() else zoomAround(e.x, e.y, DOUBLE_TAP_SCALE)
                return true
            }

            // A tap shows or hides the playback controls, once it's clear it isn't the
            // first half of a double-tap.
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                playerView.performClick()
                return true
            }
        },
    )

    // Touches on the video come here; those on the playback controls' buttons and time
    // bar go to them as usual. Taps reach PlayerView through performClick.
    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        content.pivotX = 0f
        content.pivotY = 0f
        // Keep the video covering its box when the box changes size.
        content.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) apply()
        }
        playerView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestures.onTouchEvent(event)
            true
        }
    }

    /** Back to the whole video. */
    fun reset() {
        scale = 1f
        offsetX = 0f
        offsetY = 0f
        apply()
    }

    /** Zooms to [newScale], keeping the point at ([x], [y]) of the player view in place. */
    private fun zoomAround(x: Float, y: Float, newScale: Float) {
        val target = newScale.coerceIn(1f, MAX_SCALE)
        // The point of the unzoomed video under the fingers stays under them.
        val videoX = (x - content.left - offsetX) / scale
        val videoY = (y - content.top - offsetY) / scale
        offsetX = x - content.left - videoX * target
        offsetY = y - content.top - videoY * target
        scale = target
        apply()
    }

    private fun apply() {
        val width = content.width.toFloat()
        val height = content.height.toFloat()
        // The zoomed video must still cover the area it fills unzoomed.
        offsetX = offsetX.coerceIn(width - width * scale, 0f)
        offsetY = offsetY.coerceIn(height - height * scale, 0f)
        content.scaleX = scale
        content.scaleY = scale
        content.translationX = offsetX
        content.translationY = offsetY
        onZoomChanged(scale)
    }

    private companion object {
        const val MAX_SCALE = 8f
        const val DOUBLE_TAP_SCALE = 2.5f
    }
}
