package com.example.clarity

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job as Work

/** What to save: [source] with [settings] applied. */
data class ExportRequest(val source: Uri, val info: VideoInfo, val settings: EnhanceSettings)

/** A save and how it's going. */
data class ExportTask(val request: ExportRequest, val state: ExportState)

/**
 * The save in progress, or the last one to finish until it's dismissed. There is one
 * for the whole app, so saving outlives the screen: [ExportService] does the work, and
 * the screen shows it whenever it's open. Use from the main thread.
 */
object ExportCenter {

    private val _task = MutableStateFlow<ExportTask?>(null)

    /** Null when nothing is saving and no result is waiting to be seen. */
    val task: StateFlow<ExportTask?> = _task.asStateFlow()

    /** True while Clarity's screen is on show, when results need no notification. */
    var screenVisible = false

    private var pending: ExportRequest? = null
    private var work: Work? = null

    val isRunning: Boolean get() = _task.value?.state is ExportState.Running

    /** Starts saving [request] in the background. Call while the app is on screen. */
    fun start(context: Context, request: ExportRequest) {
        if (isRunning) return
        pending = request
        _task.value = ExportTask(request, ExportState.Running(0))
        try {
            ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java))
        } catch (e: IllegalStateException) {
            // Android refused to start the service, for example because the app went
            // into the background just before.
            pending = null
            _task.value = ExportTask(request, ExportState.Failed(e.message))
        }
    }

    /** Stops the save in progress and deletes what it had made. */
    fun cancel() {
        work?.cancel()
        work = null
        pending = null
        _task.value = null
    }

    /** Forgets a finished save's result. */
    fun dismiss() {
        if (!isRunning) _task.value = null
    }

    /** The request [ExportService] should save, once. */
    internal fun takePending(): ExportRequest? = pending.also { pending = null }

    internal fun attach(work: Work) {
        this.work = work
    }

    internal fun progress(state: ExportState.Running) {
        _task.update { current -> if (current?.state is ExportState.Running) current.copy(state = state) else current }
    }

    /** Records how the save ended. [ExportState.Idle] means it was stopped and leaves nothing to show. */
    internal fun finish(request: ExportRequest, state: ExportState) {
        // Nothing to do if it was cancelled already, or another save has started since.
        if (_task.value?.request !== request) return
        work = null
        _task.value = if (state is ExportState.Idle) null else ExportTask(request, state)
    }
}

/**
 * Seconds left, judged from the pace so far: null until a few seconds and percent in,
 * when the pace says little yet, and at 100%.
 */
fun estimateSecondsLeft(elapsedSeconds: Double, percent: Int): Long? {
    if (percent < MIN_PERCENT_FOR_ESTIMATE || percent >= 100 || elapsedSeconds < MIN_SECONDS_FOR_ESTIMATE) return null
    return (elapsedSeconds * (100 - percent) / percent).toLong()
}

private const val MIN_PERCENT_FOR_ESTIMATE = 2
private const val MIN_SECONDS_FOR_ESTIMATE = 5.0
