package com.example.clarity

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.clarity.effects.AiPreview
import com.example.clarity.effects.HALF_SPLIT
import com.example.clarity.effects.LiveParams
import com.example.clarity.effects.NO_SPLIT
import com.example.clarity.effects.SHOW_ORIGINAL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Which part of the preview shows the enhancement. */
enum class CompareMode { ENHANCED, SPLIT, ORIGINAL }

sealed interface ExportState {
    data object Idle : ExportState
    /** [secondsLeft] is an estimate, once there is enough progress to make one. */
    data class Running(val percent: Int, val secondsLeft: Long? = null) : ExportState
    data class Done(val video: SavedVideo) : ExportState
    data class Failed(val reason: String?) : ExportState
    /** Stopped by Android's daily limit on long background work (Android 15+). */
    data object TimedOut : ExportState
}

data class UiState(
    val video: Uri? = null,
    val info: VideoInfo? = null,
    val loading: Boolean = false,
    val loadFailed: Boolean = false,
    val analysis: VideoAnalysis? = null,
    /** The chosen preset, or null once the user has moved a slider. */
    val preset: Preset? = Preset.AUTO,
    val settings: EnhanceSettings = Preset.STANDARD.applyTo(EnhanceSettings.OFF),
    val compare: CompareMode = CompareMode.ENHANCED,
    val export: ExportState = ExportState.Idle,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Read by the preview's shaders on every frame. */
    val liveParams = LiveParams(_state.value.settings)

    /** When the preview's AI pass runs. */
    val aiPreview = AiPreview()

    /** Where the preview was, so it can resume after rotation or returning to the app. */
    var playbackPositionMs: Long = 0L
    var playWhenReady: Boolean = true

    private var loadJob: Job? = null

    init {
        // Saving carries on without the screen. If it was closed while saving, show
        // that video again, with the settings being saved, so progress or the result
        // has somewhere to appear.
        ExportCenter.task.value?.let { restore(it.request) }
        viewModelScope.launch {
            ExportCenter.task.collect { task ->
                _state.update { it.copy(export = task?.state ?: ExportState.Idle) }
            }
        }
    }

    fun openVideo(uri: Uri) {
        if (ExportCenter.isRunning) return
        // A new video replaces the last save's result.
        ExportCenter.dismiss()
        playbackPositionMs = 0L
        playWhenReady = true
        _state.update {
            UiState(
                video = uri,
                loading = true,
                preset = Preset.AUTO,
                compare = it.compare,
            ).withSettings(
                // The last video's blocks say nothing about this one.
                it.settings.copy(deblock = 0f, blocks = null),
            )
        }
        load(uri, knownInfo = null)
    }

    private fun restore(request: ExportRequest) {
        playWhenReady = false
        _state.update {
            UiState(
                video = request.source,
                info = request.info,
                loading = true,
                preset = null,
                compare = it.compare,
                export = ExportCenter.task.value?.state ?: ExportState.Idle,
            ).withSettings(request.settings)
        }
        // The facts are known already; the measurements are only for show here.
        load(request.source, knownInfo = request.info)
    }

    private fun load(uri: Uri, knownInfo: VideoInfo?) {
        loadJob?.cancel()
        val app = getApplication<Application>()
        loadJob = viewModelScope.launch {
            val info = knownInfo ?: try {
                withContext(Dispatchers.IO) { VideoAnalyzer.probe(app, uri) }
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't read $uri", e)
                _state.update { it.copy(loading = false, loadFailed = true) }
                return@launch
            }
            _state.update { it.copy(info = info) }
            val analysis = try {
                withContext(Dispatchers.Default) { VideoAnalyzer.analyze(app, uri, info) }
            } catch (e: IOException) {
                // The preview and manual settings still work without the measurements.
                Log.w(TAG, "Couldn't analyse $uri", e)
                null
            }
            _state.update { current ->
                val auto = analysis?.suggestedSettings(ai = current.settings.ai)
                val settings = if (current.preset == Preset.AUTO && auto != null) auto else current.settings
                current.copy(loading = false, analysis = analysis).withSettings(settings)
            }
        }
    }

    fun choosePreset(preset: Preset) {
        _state.update { current ->
            val settings = if (preset == Preset.AUTO) {
                current.analysis?.suggestedSettings(ai = current.settings.ai) ?: current.settings
            } else {
                preset.applyTo(current.settings)
            }
            current.copy(preset = preset).withSettings(settings)
        }
    }

    fun setDeblock(value: Float) = editSettings { it.copy(deblock = value) }

    fun setDenoise(value: Float) = editSettings { it.copy(denoise = value) }

    fun setSharpen(value: Float) = editSettings { it.copy(sharpen = value) }

    fun setClarity(value: Float) = editSettings { it.copy(clarity = value) }

    fun setUpscale(upscale: Upscale) {
        // Upscaling doesn't change the strengths, so it keeps the chosen preset.
        _state.update { it.withSettings(it.settings.copy(upscale = upscale)) }
    }

    /**
     * Turns the AI model on or off. A chosen preset is applied again in its AI or plain
     * form, since the sliders do much less work with the AI on.
     */
    fun setAi(on: Boolean) {
        _state.update { current ->
            val switched = current.settings.copy(ai = on)
            val settings = when (val preset = current.preset) {
                null -> switched
                Preset.AUTO -> current.analysis?.suggestedSettings(ai = on) ?: switched
                else -> preset.applyTo(switched)
            }
            current.withSettings(settings)
        }
    }

    fun setCompare(mode: CompareMode) {
        liveParams.split = when (mode) {
            CompareMode.ENHANCED -> NO_SPLIT
            CompareMode.SPLIT -> HALF_SPLIT
            CompareMode.ORIGINAL -> SHOW_ORIGINAL
        }
        _state.update { it.copy(compare = mode) }
    }

    /** Saves a clear copy in the background; see [ExportService]. */
    fun export() {
        val current = _state.value
        val uri = current.video ?: return
        val info = current.info ?: return
        if (ExportCenter.isRunning || current.settings.isNoOp) return
        ExportCenter.start(getApplication(), ExportRequest(uri, info, current.settings.rounded()))
    }

    fun cancelExport() = ExportCenter.cancel()

    fun dismissExportResult() = ExportCenter.dismiss()

    private fun editSettings(change: (EnhanceSettings) -> EnhanceSettings) {
        _state.update { current -> current.copy(preset = null).withSettings(change(current.settings)) }
    }

    /** Applies [settings] to the state and to the live preview together. */
    private fun UiState.withSettings(settings: EnhanceSettings): UiState {
        liveParams.settings = settings
        return copy(settings = settings)
    }

    override fun onCleared() {
        aiPreview.cancel()
        aiPreview.listener = null
    }

    private companion object {
        const val TAG = "Clarity"
    }
}
