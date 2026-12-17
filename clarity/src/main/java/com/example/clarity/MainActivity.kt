package com.example.clarity

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoFrameProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.example.clarity.databinding.ActivityMainBinding
import com.example.clarity.effects.EnhancePipeline
import com.example.clarity.effects.PreviewShape
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val controls get() = binding.controls
    private val viewModel: MainViewModel by viewModels()

    private var player: ExoPlayer? = null
    private var playerVideo: Uri? = null
    private var playerShape: PreviewShape? = null
    private var renderedSettings: EnhanceSettings? = null
    private var rendering = false

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Frames only pass through the shaders while the video plays. When it's paused, this
     * runs the frame on screen through them again so slider changes show straight away.
     */
    private val redrawPausedFrame = Runnable {
        val p = player ?: return@Runnable
        if (!p.isPlaying && p.playbackState == Player.STATE_READY) {
            p.setVideoEffects(VideoFrameProcessor.REDRAW)
        }
    }

    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.openVideo(uri)
    }

    private val confirmLeaveWhileExporting = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.stop_export_title)
                .setMessage(R.string.stop_export_body)
                .setNegativeButton(R.string.keep_going, null)
                .setPositiveButton(R.string.stop_export_confirm) { _, _ ->
                    viewModel.cancelExport()
                    finish()
                }
                .show()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Preview failed", error)
            Snackbar.make(binding.root, R.string.preview_failed, Snackbar.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Android 15+ draws apps edge to edge, so keep content clear of the system bars.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        onBackPressedDispatcher.addCallback(this, confirmLeaveWhileExporting)
        setUpControls()

        if (savedInstanceState == null) handleIntent(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStop() {
        releasePlayer(keepPosition = true)
        super.onStop()
    }

    /** Opens a video shared to the app or opened with it. */
    private fun handleIntent(intent: Intent?) {
        val uri = when (intent?.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null) viewModel.openVideo(uri)
    }

    private fun chooseVideo() {
        pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    private fun setUpControls() {
        binding.chooseButton.setOnClickListener { chooseVideo() }
        controls.changeVideoButton.setOnClickListener { chooseVideo() }

        controls.chipAuto.setOnClickListener { viewModel.choosePreset(Preset.AUTO) }
        controls.chipGentle.setOnClickListener { viewModel.choosePreset(Preset.GENTLE) }
        controls.chipStandard.setOnClickListener { viewModel.choosePreset(Preset.STANDARD) }
        controls.chipStrong.setOnClickListener { viewModel.choosePreset(Preset.STRONG) }
        controls.chipMax.setOnClickListener { viewModel.choosePreset(Preset.MAX) }

        controls.deblockSlider.onUserChange(viewModel::setDeblock)
        controls.denoiseSlider.onUserChange(viewModel::setDenoise)
        controls.sharpenSlider.onUserChange(viewModel::setSharpen)
        controls.claritySlider.onUserChange(viewModel::setClarity)

        controls.upscaleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || rendering) return@addOnButtonCheckedListener
            viewModel.setUpscale(
                when (checkedId) {
                    R.id.upscale15 -> Upscale.X1_5
                    R.id.upscale2 -> Upscale.X2
                    else -> Upscale.OFF
                },
            )
        }

        binding.compareGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || rendering) return@addOnButtonCheckedListener
            viewModel.setCompare(
                when (checkedId) {
                    R.id.compareOriginal -> CompareMode.ORIGINAL
                    R.id.compareSplit -> CompareMode.SPLIT
                    else -> CompareMode.ENHANCED
                },
            )
            scheduleRedraw()
        }

        controls.exportButton.setOnClickListener {
            player?.pause()
            viewModel.export()
        }
        controls.cancelButton.setOnClickListener { viewModel.cancelExport() }
        controls.dismissButton.setOnClickListener { viewModel.dismissExportResult() }
        controls.playButton.setOnClickListener { savedVideo()?.let(::playVideo) }
        controls.shareButton.setOnClickListener { savedVideo()?.let(::shareVideo) }
    }

    private fun Slider.onUserChange(onChange: (Float) -> Unit) {
        addOnChangeListener { _, value, fromUser ->
            if (fromUser) onChange(value / 100f)
        }
    }

    private fun render(state: UiState) {
        rendering = true
        try {
            val hasVideo = state.video != null && !state.loadFailed
            binding.emptyState.isVisible = !hasVideo
            binding.previewColumn.isVisible = hasVideo
            binding.controlsScroll.isVisible = hasVideo
            binding.emptyBody.setText(if (state.loadFailed) R.string.load_failed else R.string.empty_body)
            binding.loadingIndicator.isVisible = state.loading && state.info == null

            renderVideoFacts(state)
            renderSettings(state)
            renderExport(state)

            binding.compareGroup.check(
                when (state.compare) {
                    CompareMode.ORIGINAL -> R.id.compareOriginal
                    CompareMode.SPLIT -> R.id.compareSplit
                    CompareMode.ENHANCED -> R.id.compareEnhanced
                },
            )
        } finally {
            rendering = false
        }

        if (hasPreview(state)) {
            ensurePlayer(state.video!!, PreviewShape.of(state.settings))
        } else {
            releasePlayer(keepPosition = false)
        }
        if (renderedSettings != null && renderedSettings != state.settings) scheduleRedraw()
        renderedSettings = state.settings
    }

    private fun hasPreview(state: UiState) = state.video != null && state.info != null && !state.loadFailed

    private fun renderVideoFacts(state: UiState) {
        val info = state.info
        controls.videoInfoText.text = info?.let {
            getString(
                if (it.isHdr) R.string.video_info_hdr else R.string.video_info,
                it.size.toString(),
                DateUtils.formatElapsedTime(it.durationMs / 1000),
            )
        } ?: ""
        val analysis = state.analysis
        controls.analysisText.text = when {
            state.loading -> getString(R.string.analysing)
            analysis != null -> {
                val grain = getString(grainText(analysis.grain))
                val softness = getString(softnessText(analysis.softness))
                when (analysis.blocks?.kind) {
                    null -> getString(R.string.analysis_result, grain, softness)
                    BlockKind.COMPRESSION -> getString(
                        R.string.analysis_result_blocks,
                        getString(R.string.blocks_compression),
                        grain,
                        softness,
                    )
                    BlockKind.PIXELS -> getString(
                        R.string.analysis_result_blocks,
                        getString(R.string.blocks_pixels, analysis.blocks.size),
                        grain,
                        softness,
                    )
                }
            }
            info != null -> getString(R.string.analysis_failed)
            else -> ""
        }
        controls.outputSizeText.text = info?.let { outputSizeText(it, state.settings.upscale) } ?: ""
    }

    private fun outputSizeText(info: VideoInfo, upscale: Upscale): String {
        val output = upscaledSize(info.size, upscale.factor)
        val wanted = (info.size.width * upscale.factor).roundToInt()
        return when {
            info.isHdr -> getString(R.string.output_size_hdr, output.toString())
            output.width < wanted - 2 -> getString(R.string.output_size_capped, output.toString())
            else -> getString(R.string.output_size, output.toString())
        }
    }

    private fun renderSettings(state: UiState) {
        val settings = state.settings
        when (state.preset) {
            Preset.AUTO -> controls.presetChips.check(R.id.chipAuto)
            Preset.GENTLE -> controls.presetChips.check(R.id.chipGentle)
            Preset.STANDARD -> controls.presetChips.check(R.id.chipStandard)
            Preset.STRONG -> controls.presetChips.check(R.id.chipStrong)
            Preset.MAX -> controls.presetChips.check(R.id.chipMax)
            null -> controls.presetChips.clearCheck()
        }
        showStrength(controls.deblockSlider, controls.deblockValue, settings.deblock)
        showStrength(controls.denoiseSlider, controls.denoiseValue, settings.denoise)
        showStrength(controls.sharpenSlider, controls.sharpenValue, settings.sharpen)
        showStrength(controls.claritySlider, controls.clarityValue, settings.clarity)
        controls.upscaleGroup.check(
            when (settings.upscale) {
                Upscale.OFF -> R.id.upscaleOff
                Upscale.X1_5 -> R.id.upscale15
                Upscale.X2 -> R.id.upscale2
            },
        )
    }

    private fun showStrength(slider: Slider, label: TextView, value: Float) {
        val percent = (value * 100).roundToInt()
        if (slider.value.roundToInt() != percent) slider.value = percent.toFloat()
        label.text = getString(R.string.percent, percent)
    }

    private fun renderExport(state: UiState) {
        val export = state.export
        val running = export is ExportState.Running
        controls.exportCard.isVisible = export !is ExportState.Idle
        controls.exportProgress.isVisible = running
        controls.exportHint.isVisible = running
        controls.cancelButton.isVisible = running
        controls.dismissButton.isVisible = !running
        controls.playButton.isVisible = export is ExportState.Done
        controls.shareButton.isVisible = export is ExportState.Done
        controls.exportStatus.text = when (export) {
            is ExportState.Running -> getString(R.string.exporting, export.percent)
            is ExportState.Done -> getString(
                R.string.export_done,
                export.video.displayName,
                "Movies/${VideoExporter.ALBUM}",
            )
            is ExportState.Failed -> export.reason?.let { getString(R.string.export_failed_reason, it) }
                ?: getString(R.string.export_failed)
            ExportState.Idle -> ""
        }
        if (export is ExportState.Running) {
            controls.exportProgress.setProgressCompat(export.percent, true)
        }

        val canExport = state.info != null && !state.settings.isNoOp && !running
        controls.exportButton.isEnabled = canExport
        controls.exportNothingText.isVisible = state.settings.isNoOp && !running
        controls.changeVideoButton.isEnabled = !running
        confirmLeaveWhileExporting.isEnabled = running
        if (running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun ensurePlayer(video: Uri, shape: PreviewShape) {
        val current = player
        if (current != null && playerVideo == video) {
            if (playerShape != shape) {
                // A pass was added or removed, or upscaling changed the frame size.
                current.setVideoEffects(EnhancePipeline.preview(viewModel.liveParams))
                playerShape = shape
                scheduleRedraw()
            }
            return
        }
        // A different video: start over rather than keep the old one's position.
        releasePlayer(keepPosition = false)
        val exporting = viewModel.state.value.export is ExportState.Running
        val newPlayer = ExoPlayer.Builder(this).build().apply {
            addListener(playerListener)
            repeatMode = Player.REPEAT_MODE_ONE
            // Must be set before prepare() so ExoPlayer builds its effects pipeline.
            setVideoEffects(EnhancePipeline.preview(viewModel.liveParams))
            setMediaItem(MediaItem.fromUri(video))
            seekTo(viewModel.playbackPositionMs)
            playWhenReady = viewModel.playWhenReady && !exporting
            prepare()
        }
        binding.playerView.player = newPlayer
        player = newPlayer
        playerVideo = video
        playerShape = shape
    }

    private fun releasePlayer(keepPosition: Boolean) {
        val current = player ?: return
        if (keepPosition) {
            viewModel.playbackPositionMs = current.currentPosition
            viewModel.playWhenReady = current.playWhenReady
        }
        handler.removeCallbacks(redrawPausedFrame)
        current.removeListener(playerListener)
        current.release()
        binding.playerView.player = null
        player = null
        playerVideo = null
        playerShape = null
    }

    private fun scheduleRedraw() {
        handler.removeCallbacks(redrawPausedFrame)
        handler.postDelayed(redrawPausedFrame, REDRAW_DELAY_MS)
    }

    private fun savedVideo(): SavedVideo? = (viewModel.state.value.export as? ExportState.Done)?.video

    private fun playVideo(video: SavedVideo) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(video.uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_player, Toast.LENGTH_LONG).show()
        }
    }

    private fun shareVideo(video: SavedVideo) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, video.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    private fun grainText(grain: VideoAnalysis.Grain) = when (grain) {
        VideoAnalysis.Grain.CLEAN -> R.string.grain_clean
        VideoAnalysis.Grain.LIGHT -> R.string.grain_light
        VideoAnalysis.Grain.GRAINY -> R.string.grain_grainy
        VideoAnalysis.Grain.VERY_GRAINY -> R.string.grain_very
    }

    private fun softnessText(softness: VideoAnalysis.Softness) = when (softness) {
        VideoAnalysis.Softness.SHARP -> R.string.soft_sharp
        VideoAnalysis.Softness.SLIGHTLY_SOFT -> R.string.soft_slight
        VideoAnalysis.Softness.SOFT -> R.string.soft_soft
        VideoAnalysis.Softness.VERY_SOFT -> R.string.soft_very
    }

    private companion object {
        const val TAG = "Clarity"
        const val REDRAW_DELAY_MS = 80L
    }
}
