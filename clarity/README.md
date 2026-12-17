# Clarity: make fuzzy video clearer

Clarity is an Android app (Android 10 and later) that cleans up soft, grainy, blocky
or low-resolution video on the phone. Pick a clip, watch the effect live with a
before/after split view, pinch to zoom in on the detail, then save a clear copy to
`Movies/Clarity` in the gallery, which carries on in the background. An optional AI
model gives the sharpest results. Everything stays on the phone (see
[Privacy](#privacy)).

## What it does

Each frame goes through up to five GPU passes (OpenGL ES 2 shaders run by
[Media3](https://developer.android.com/media/media3)), in this order:

| Pass | Control | What it does |
| --- | --- | --- |
| Deblock | **Smooth blocks** | Removes the squares of heavily compressed video and the square pixels of clips that were enlarged without smoothing. At each line of the block grid it measures the jump between neighbouring blocks (net of any gradient through them) and spreads it into a ramp reaching halfway into each block. Small jumps next to smooth areas are treated as artefacts; big ones are real edges and stay. For enlarged pixels every step is smoothed, which amounts to interpolating between the original pixels. |
| Denoise | **Reduce grain** | 5 x 5 bilateral filter: averages neighbouring pixels that look alike, so grain and compression blotches smooth out while edges stay put. |
| Upscale | **Upscale** off / 1.5x / 2x | Catmull-Rom bicubic interpolation, clamped to the nearest source pixels so edges don't ring. Output is limited to 4K (3840 x 2160). |
| Edge smoothing | **Sharpen** (above 15%) | Averages a few pixels along each clear edge, never across it, so the stair steps of diagonal edges in low-resolution video become clean lines before they are sharpened. |
| Sharpen | **Sharpen** and **Clarity** | On brightness only, so colours don't fringe. *Crisp edges*: a blurred edge is a slope; pixels on its upper shoulder are pushed towards the brightest value nearby and those on the lower shoulder towards the darkest, which turns the slope into a hard edge without halos, because values never leave the local range. *Detail*: an unsharp mask at two scales that ignores tiny differences (grain). *Clarity*: midtone local contrast. All of it reaches further after upscaling and on wider blur. |

Block smoothing runs first, on the grid as the video was coded. Denoising runs before
upscaling (cheaper, and it doesn't enlarge the grain), and edge smoothing and
sharpening run last at the final size.

The **Sharpen** and **Clarity** sliders are gentle at the low end and grow quickly
towards the top: 100% makes drastic changes, with hard, crisp edges and strong
texture.

**Auto** measures five frames when a video is opened and suggests settings:

- Grain: Immerkær's noise estimator at full and half resolution. At half resolution
  it only counts blocks whose response looks like random grain rather than detail, so
  it can spot grain that compression has smeared without mistaking fur, foliage or
  fabric for noise.
- Softness: the Crété-Roffet perceptual blur metric (re-blur the frame and see how
  much detail survives). Softer video gets more sharpening, and very soft video gets
  sharpening that reaches up to 1.5 times as far. Auto stops at 75% on the Sharpen
  slider, because the drastic top end suits faces badly.
- Contrast: the spread of brightness values.
- Resolution: clips 540p or smaller get 2x upscaling, 720p clips 1.5x. Upscaled clips
  get extra sharpening.
- Blocks: for each whole frame, the average brightness change across every column and
  row boundary. A block grid shows up as a peak every few pixels. Each candidate grid
  (2 to 16 pixels, every offset) is scored by how much its boundaries stand out from
  the boundaries inside the blocks next to them, as a median so real edges in the
  picture don't count; it must show both across and down, and at least two frames
  must agree. Grids of 8 or 16 are compression blocks; smaller ones, or perfectly
  flat squares, are enlarged pixels. Blocky clips get block smoothing. Compression
  blocks also get a little denoising for the ripples inside them, and at most 50%
  sharpening, which would otherwise bring the block edges back. Enlarged pixels come
  out of smoothing soft, so they get at least 60% sharpening, reaching further the
  bigger the pixels were.

The presets (Gentle, Standard, Strong, Max) and the sliders can override any of it.
**Max** turns sharpening all the way up for the most drastic result. The presets only
smooth blocks when Auto found some. Raising **Smooth blocks** on a video
where none were found smooths the usual 8 x 8 grid from the top-left corner.

## AI upscaling

The **AI upscaling** switch replaces the bicubic Upscale pass with a neural network:
Real-ESRGAN's `realesr-general-x4v3` (Xintao Wang et al., BSD 3-Clause), a compact
super-resolution model trained on photos degraded with blur, noise and compression.
It draws clean, hard edges and plausible texture where the plain passes can only
steepen what is there. It runs with Google's [LiteRT](https://ai.google.dev/edge/litert)
(TensorFlow Lite) on the phone's GPU, or on four CPU cores where the GPU can't run it
or gets a self-test wrong.

- **How a frame goes through it.** The frame is read back from the GPU, cut into
  128 x 128 tiles that overlap by 12 pixels (so tile edges never show), and each tile
  is enlarged 4x. The 4x result is area-averaged down to the output size a band of
  rows at a time, so the full 4x picture is never held in memory. The model works at
  4x even when the output is 1x or 1.5x: shrinking its result back still sharpens and
  cleans.
- **Budget.** Frames above about 960 x 540 are shrunk before the model, never so far
  that its 4x result falls short of the output. A 480p frame is 45 tiles.
- **Enlarged pixels.** When Auto finds a video made of enlarged pixels, frames are
  shrunk back to the real pixels before the model (a 640 x 480 clip of 4x pixels
  becomes 160 x 120). The model handles real pixels far better than squares, and it is
  16 times less work.
- **Settings around it.** With AI on, Auto keeps block smoothing for compression
  blocks (left in, their edges look like detail to the model), some grain reduction
  for heavy grain, and only 15% sharpening afterwards: more makes edges look cut out.
  The presets have their own, lighter AI values.
- **Preview.** The model takes seconds per frame, far too slow for live video. While
  the video plays the preview uses the bicubic pass; about half a second after you
  pause (or move while paused), the AI runs on the frame on screen, a badge shows it's
  working, and the result replaces the frame. Its time per frame and an estimate for
  saving the whole video appear under the switch. The result is kept, so moving the
  Sharpen or Clarity sliders reuses it; moving a slider that comes before the AI runs
  it again. Pressing play or seeking stops it after the current tile. The split view
  works with it too.
- **Saving** runs every frame through the model, which takes far longer than saving
  without AI: expect an hour or more per minute of 480p video, depending on the
  phone. The progress line shows the time left.
- `tools/build_sr_model.py` rebuilds the model file from Qualcomm AI Hub's public
  float32 export of the same network, with a fixed 128 x 128 tile, float16 weights and
  layers phone GPUs run directly, and checks its output against the source. The
  licence text ships in the app (the **Open-source licences** button) and in
  `src/main/assets/licenses/`.

## Zoom

Pinch the preview to zoom in up to 8x, drag to look around, and double-tap to zoom in
2.5x on a spot or back out. Only the video moves; the controls stay put. The preview
shows the processed frame at its full output size, so zooming in on a 2x upscale
shows the real result pixel for pixel. A tap still shows or hides the playback
controls, once it's clear it isn't the start of a double-tap. Zoom resets when you
open another video.

## Saving

Exports are H.264 MP4 at about 0.14 bits per pixel per frame (around 9 Mbit/s for
1080p at 30 fps), higher than phones usually record at, so the recovered detail
isn't lost to compression. Audio is copied unchanged. HDR footage, which many recent
phones record by default, is converted to standard range first, because the filters
are tuned for it. If the phone's encoder can't handle the requested size or bitrate,
Media3 falls back to the closest setting it supports.

Saving carries on when you leave Clarity or lock the phone. It runs in a foreground
service (`ExportService`) with a notification that shows the progress and time left
and has a Cancel button; a partial wake lock keeps the processor running with the
screen off. When it finishes, fails or is stopped while you're away, a notification
says so; tapping either notification opens Clarity, which shows the video being saved
and the result, even if its screen had been closed. On Android 13 and later Clarity
asks for permission to show notifications the first time you save; saving works
without it, just with no notification.

Android 15 and later allow 6 hours of this kind of background work a day. Opening
Clarity resets that, so it only matters for very long AI saves left alone all that
time; Clarity then stops cleanly and says why. Some phone makers' battery savers stop
background work more aggressively than Android itself; if saving stops on such a
phone, turn off battery optimisation for Clarity.

## Privacy

Everything stays on the phone.

- Clarity has no internet access: it doesn't ask for Android's internet permission,
  and its manifest removes it (and the network-status permission Media3 asks for), so
  no library can add it. Android itself blocks it from reaching any network.
- Videos are read, processed by the shaders and the AI model, encoded and saved on
  the phone. The model ships inside the app; nothing is downloaded.
- There is no sharing from Clarity. Saved copies go to `Movies/Clarity` on the phone.
  **Play** opens one in a video player on the phone.
- Clarity's own data is excluded from Android's cloud backup and from copying to a
  new phone. (It keeps no settings or videos of its own beyond temporary files.)
- Clarity can still receive a video that another app on the phone shares or opens
  with it.

Saved copies are ordinary videos in the phone's gallery, so other apps with access
to the gallery can see them. A gallery app that backs up to the cloud only uploads
that folder if you have turned on backup for it.

## Limits

- Clarity makes soft, grainy or blocky footage easier to watch. It can't recreate
  detail the camera never captured. A face or number plate that is a few pixels wide stays a few
  pixels wide. The plain passes don't invent detail. The AI does: its edges and
  textures are convincing guesses, not a record of what was there, so it isn't
  evidence of what a blurry number plate said.
- AI results look clean and hard-edged. On faces that can look airbrushed: skin
  smooths over and hair turns to flat strands.
- AI saving is very slow (see above), and it uses a lot of battery: plug the phone in
  for long clips.
- The preview can't show the AI on HDR video; the saved copy, converted to standard
  range first, uses it.
- If Android ends Clarity while it saves (for example when the phone restarts), that
  save is lost and has to be started again; it can't resume half way.
- Strong and Max settings make drastic changes, and they can look painterly: smooth
  areas flatten out and edges turn hard and dark, especially on faces.
- The live preview of a 4K clip with all passes on may drop frames on older phones.
  Exports aren't affected because they don't run in real time.
- Block smoothing removes the grid, not everything compression did: the ripples and
  checks inside very blocky squares, and detail the encoder threw away, remain.
  Blocks are only found in videos up to 1920 pixels on the long side, and in grids up
  to 16 pixels, so a blocky clip that was enlarged 3x or more isn't recognised.

## Building

From the repository root:

```sh
./gradlew :clarity:assembleDebug        # APK in clarity/build/outputs/apk/debug/
./gradlew :clarity:testDebugUnitTest    # unit tests: settings, measurements, block finding, AI tiling
```

Or open the project in Android Studio and run the **clarity** configuration.

## Code map

| File | Purpose |
| --- | --- |
| `MainActivity.kt` | Screen: picker, preview player, controls, export card. |
| `MainViewModel.kt` | Screen state; keeps the video and settings across rotation, and shows the save in progress. |
| `ExportCenter.kt` | The save in progress or its result, for the whole app, so it outlives the screen. |
| `ExportService.kt` | Foreground service that runs the save, with its notifications and wake lock. |
| `EnhanceSettings.kt` | User settings, presets, slider-to-shader mapping, output size and bitrate. Plain Kotlin, unit tested. |
| `ImageMetrics.kt` | Grain, blur and contrast measurements and Auto suggestions. Plain Kotlin, unit tested. |
| `BlockGrid.kt` | Finds the grid of compression blocks or enlarged pixels. Plain Kotlin, unit tested. |
| `VideoAnalyzer.kt` | Reads video facts and samples frames with `MediaMetadataRetriever`. |
| `VideoExporter.kt` | Media3 Transformer export and saving to the gallery through MediaStore. |
| `effects/Shaders.kt` | The GLSL fragment shaders. |
| `effects/EnhanceEffects.kt` | Media3 `GlEffect`s that run the shaders and read live values for the preview. |
| `effects/AiUpscaleEffect.kt` | The AI pass in the video pipeline: reads frames back, runs the model, draws its result; preview and saving modes. |
| `ai/AiEngine.kt` | Loads the model with LiteRT (GPU, else CPU) and runs it on a thread of its own. |
| `ai/TiledUpscaler.kt` | Cuts frames into overlapping tiles and puts the enlarged ones back together at the output size. Plain Kotlin, unit tested. |
| `PreviewZoom.kt` | Pinch, drag and double-tap zoom for the preview. |
| `tools/build_sr_model.py` | Builds the model file in `src/main/assets/`. |

## Ideas for later

- Resuming a save that Android ended part way, from the frames already done.
- Faster AI saving: run the model on the phone's NPU where it has one, or skip
  frames that barely changed and reuse the last result.
- A model trained for faces, used where faces are found, to avoid the airbrushed look.
- Temporal denoising that compares neighbouring frames, which separates grain from
  detail better than any single-frame filter.
- Stabilisation for shaky clips, using Media3's frame transforms.
