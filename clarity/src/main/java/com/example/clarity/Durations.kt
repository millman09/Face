package com.example.clarity

import android.content.Context
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/** "2.4 s", "35 s", "12 min" or "2 h 10 min". */
fun formatDuration(context: Context, seconds: Double): String = when {
    seconds < 10 -> context.getString(R.string.duration_seconds, String.format(Locale.getDefault(), "%.1f", seconds))
    seconds < 60 -> context.getString(R.string.duration_seconds, seconds.roundToInt().toString())
    seconds < 3600 -> context.getString(R.string.duration_minutes, ceil(seconds / 60).toInt())
    else -> {
        val minutes = ceil(seconds / 60).toInt()
        context.getString(R.string.duration_hours, minutes / 60, minutes % 60)
    }
}
