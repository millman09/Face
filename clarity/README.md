# Clarity: make fuzzy video clearer

Clarity is an Android app (Android 10 and later) that cleans up soft, grainy, blocky
or low-resolution video on the phone. Pick a clip, watch the effect live with a
before/after split view, then save a clear copy to `Movies/Clarity` in the gallery.
Nothing is uploaded: decoding, processing and encoding all happen on the device.

## What it does

Each frame goes through up to four GPU passes (OpenGL ES 2 shaders run by
[Media3](https://developer.android.com/media/media3)), in this order:

| Pass | Control | What it does |
| --- | --- | --- |
| Deblock | **Smooth blocks** | Removes the squares of heavily compressed video and the square pixels of clips that were enlarged without smoothing. At each line of the block grid it measures the jump between neighbouring blocks (net of any gradient through them) and spreads it into a ramp reaching halfway into each block. Small jumps next to smooth areas are treated as artefacts; big ones are real edges and stay. For enlarged pixels every step is smoothed, which amounts to interpolating between the original pixels. |
| Denoise | **Reduce grain** | 5 x 5 bilateral filter: averages neighbouring pixels that look alike, so grain and compression blotches smooth out while edges stay put. |
| Upscale | **Upscale** off / 1.5x / 2x | Catmull-Rom bicubic interpolation, clamped to the nearest source pixels so edges don't ring. Output is limited to 4K (3840 x 2160). |
| Sharpen | **Sharpen** and **Clarity** | Unsharp mask on brightness only (no colour fringes). Ignores tiny differences so grain isn't brought back, and limits overshoot so edges don't get bright or dark outlines. Clarity boosts local contrast in the midtones, which lifts hazy, flat footage. |

Block smoothing runs first, on the grid as the video was coded. Denoising runs before
upscaling (cheaper, and it doesn't enlarge the grain), and sharpening runs last at the
final size.

**Auto** measures five frames when a video is opened and suggests settings:

- Grain: Immerkær's noise estimator at full and half resolution. At half resolution
  it only counts blocks whose response looks like random grain rather than detail, so
  it can spot grain that compression has smeared without mistaking fur, foliage or
  fabric for noise.
- Softness: the Crété-Roffet perceptual blur metric (re-blur the frame and see how
  much detail survives).
- Contrast: the spread of brightness values.
- Resolution: clips 540p or smaller get 2x upscaling, 720p clips 1.5x. Upscaled clips
  get extra sharpening.
- Blocks: for each whole frame, the average brightness change across every column and
  row boundary. A block grid shows up as a peak every few pixels. Each candidate grid
  (2 to 16 pixels, every offset) is scored by how much its boundaries stand out from
  the boundaries inside the blocks next to them, as a median so real edges in the
  picture don't count; it must show both across and down, and at least two frames
  must agree. Grids of 8 or 16 are compression blocks; smaller ones, or perfectly
  flat squares, are enlarged pixels. Blocky clips get block smoothing, a little
  denoising for the ripples inside the blocks, and less sharpening, which would bring
  the block edges back.

The presets (Gentle, Standard, Strong) and the sliders can override any of it. The
presets only smooth blocks when Auto found some. Raising **Smooth blocks** on a video
where none were found smooths the usual 8 x 8 grid from the top-left corner.

## Saving

Exports are H.264 MP4 at about 0.14 bits per pixel per frame (around 9 Mbit/s for
1080p at 30 fps), higher than phones usually record at, so the recovered detail
isn't lost to compression. Audio is copied unchanged. HDR footage, which many recent
phones record by default, is converted to standard range first, because the filters
are tuned for it. If the phone's encoder can't handle the requested size or bitrate,
Media3 falls back to the closest setting it supports.

## Limits

- Clarity makes soft, grainy or blocky footage easier to watch. It can't recreate
  detail the camera never captured. A face or number plate that is a few pixels wide stays a few
  pixels wide; these filters don't invent detail the way AI "enhance" models do.
- Exporting runs while the app is open. Leaving the app or locking the phone may stop
  it.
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
./gradlew :clarity:testDebugUnitTest    # unit tests for settings, measurements and block finding
```

Or open the project in Android Studio and run the **clarity** configuration.

## Code map

| File | Purpose |
| --- | --- |
| `MainActivity.kt` | Screen: picker, preview player, controls, export card. |
| `MainViewModel.kt` | Screen state; keeps the video, settings and a running export across rotation. |
| `EnhanceSettings.kt` | User settings, presets, slider-to-shader mapping, output size and bitrate. Plain Kotlin, unit tested. |
| `ImageMetrics.kt` | Grain, blur and contrast measurements and Auto suggestions. Plain Kotlin, unit tested. |
| `BlockGrid.kt` | Finds the grid of compression blocks or enlarged pixels. Plain Kotlin, unit tested. |
| `VideoAnalyzer.kt` | Reads video facts and samples frames with `MediaMetadataRetriever`. |
| `VideoExporter.kt` | Media3 Transformer export and saving to the gallery through MediaStore. |
| `effects/Shaders.kt` | The GLSL fragment shaders. |
| `effects/EnhanceEffects.kt` | Media3 `GlEffect`s that run the shaders and read live values for the preview. |

## Ideas for later

- An optional on-device AI super-resolution model (for example a small Real-ESRGAN
  variant through LiteRT) for stronger upscaling of very low-resolution clips.
- A foreground service so exports carry on in the background.
- Temporal denoising that compares neighbouring frames, which separates grain from
  detail better than any single-frame filter.
- Stabilisation for shaky clips, using Media3's frame transforms.
