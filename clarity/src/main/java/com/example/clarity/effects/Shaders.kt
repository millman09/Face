package com.example.clarity.effects

/**
 * OpenGL ES 2 (GLSL ES 1.00) shaders for the enhancement passes. Media3 hands each pass
 * the previous pass's output as an RGB texture in 0..1.
 *
 * Every pass's shader takes `uSplit`: pixels whose horizontal position (0 at the left
 * edge, 1 at the right) is below it are passed through unchanged, so the preview can
 * show the original and enhanced video side by side. [SHRINK] only prepares frames for
 * the AI and has none.
 */
internal object Shaders {

    /** Draws a full-frame quad and passes texture coordinates in 0..1. */
    const val VERTEX = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    private const val COMMON = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform float uSplit;
varying vec2 vTexSamplingCoord;

float luma(vec3 c) {
  return dot(c, vec3(0.2126, 0.7152, 0.0722));
}
"""

    /**
     * Removes blockiness: the squares of heavily compressed video, or the big square
     * pixels of a clip that was enlarged without smoothing.
     *
     * The blocks sit on a grid found by the analysis. At each grid line this measures
     * the jump in brightness between the two blocks and spreads it out as a ramp that
     * reaches halfway into each block, so neighbouring blocks blend into one another
     * instead of meeting at a hard edge. For flat blocks this is the same as
     * interpolating between block centres, which turns enlarged pixels back into a
     * smooth picture. Texture inside the blocks is kept.
     *
     * A jump only counts as an artefact if it is small enough and both blocks change
     * little next to it; anything else is an edge in the picture itself and is left
     * alone. The jump is measured net of any gradient running through both blocks, so
     * smooth shading counts as smooth.
     *
     * Blocks in a video that was enlarged after it was compressed have soft edges a
     * few pixels wide. `uStepWidth` is that width: measurements are taken that far
     * apart, and the ramp is eased in over it so it doesn't overshoot.
     */
    const val DEBLOCK = COMMON + """
uniform vec2 uInputSize;
uniform float uBlockSize;
uniform vec2 uBlockOrigin;
uniform float uStepWidth;
uniform float uThreshold;
uniform float uFlatness;

// Colour at a position along one axis, in pixels from the frame edge (pixel i spans
// i to i + 1), keeping the other coordinate of the current pixel.
vec3 colorAt(float position, vec2 axis, vec2 center) {
  vec2 point = mix(center, vec2(position), axis);
  return texture2D(uTexSampler, point / uInputSize).rgb;
}

// Correction from the grid line at `line` (in pixels from the frame edge) along `axis`,
// for a pixel `dist` pixels from it on the side `side` (-1 before, +1 after).
vec3 boundaryRamp(float line, vec2 axis, vec2 center, float dist, float side) {
  vec3 p1 = colorAt(line - 1.5 * uStepWidth, axis, center);
  vec3 p0 = colorAt(line - 0.5 * uStepWidth, axis, center);
  vec3 q0 = colorAt(line + 0.5 * uStepWidth, axis, center);
  vec3 q1 = colorAt(line + 1.5 * uStepWidth, axis, center);
  // The jump across the line, less the slope either side of it.
  vec3 jump = (q0 - p0) - 0.5 * ((p0 - p1) + (q1 - q0));
  float jumpSize = abs(luma(jump));
  float inside = max(abs(luma(p0 - p1)), abs(luma(q1 - q0)));
  // Fade in and out rather than switching, so blocks don't flicker between frames.
  float artefact = (1.0 - smoothstep(0.75 * uThreshold, uThreshold, jumpSize))
      * (1.0 - smoothstep(0.75 * uFlatness, uFlatness, inside));
  float ramp = max(0.0, 0.5 - dist / uBlockSize);
  // A soft edge has already moved the pixels nearest the line part of the way.
  float ease = clamp(dist / max(uStepWidth - 0.5, 0.5), 0.0, 1.0);
  return -side * jump * ramp * ease * artefact;
}

void main() {
  vec4 color = texture2D(uTexSampler, vTexSamplingCoord);
  if (uThreshold <= 0.0 || vTexSamplingCoord.x < uSplit) {
    gl_FragColor = color;
    return;
  }
  vec2 center = vTexSamplingCoord * uInputSize;
  vec2 index = floor(center);
  // Where the current block starts and ends, in pixels from the frame edge.
  vec2 local = mod(index - uBlockOrigin, uBlockSize);
  vec2 start = index - local;
  vec2 end = start + uBlockSize;
  vec2 fromStart = local + 0.5;
  vec2 toEnd = uBlockSize - fromStart;
  vec3 fix = boundaryRamp(start.x, vec2(1.0, 0.0), center, fromStart.x, 1.0)
      + boundaryRamp(end.x, vec2(1.0, 0.0), center, toEnd.x, -1.0)
      + boundaryRamp(start.y, vec2(0.0, 1.0), center, fromStart.y, 1.0)
      + boundaryRamp(end.y, vec2(0.0, 1.0), center, toEnd.y, -1.0);
  gl_FragColor = vec4(clamp(color.rgb + fix, 0.0, 1.0), color.a);
}
"""

    /**
     * Edge-preserving noise reduction: a 5 x 5 bilateral filter. Neighbours are averaged
     * in, weighted down by distance and by how different their colour is, so grain is
     * smoothed while edges between distinct areas stay put.
     */
    const val DENOISE = COMMON + """
uniform vec2 uTexelSize;
uniform float uStrength;
uniform float uRangeFactor;
uniform float uSpatialFactor;

void main() {
  vec4 center = texture2D(uTexSampler, vTexSamplingCoord);
  if (uStrength <= 0.0 || vTexSamplingCoord.x < uSplit) {
    gl_FragColor = center;
    return;
  }
  vec3 sum = center.rgb;
  float weightSum = 1.0;
  for (int dy = -2; dy <= 2; dy++) {
    for (int dx = -2; dx <= 2; dx++) {
      if (dx == 0 && dy == 0) {
        continue;
      }
      vec2 offset = vec2(float(dx), float(dy));
      vec3 c = texture2D(uTexSampler, vTexSamplingCoord + offset * uTexelSize).rgb;
      vec3 d = c - center.rgb;
      float w = exp(-dot(offset, offset) * uSpatialFactor - dot(d, d) * uRangeFactor);
      sum += c * w;
      weightSum += w;
    }
  }
  gl_FragColor = vec4(sum / weightSum, center.a);
}
"""

    /**
     * Upscaling with Catmull-Rom bicubic interpolation, which keeps edges crisper than
     * the bilinear filtering a plain resize uses. The result is limited to the range of
     * the four nearest source pixels so edges do not gain light or dark rings.
     */
    const val UPSCALE = COMMON + """
uniform vec2 uInputSize;

vec4 cubicWeights(float t) {
  return vec4(
      t * (-0.5 + t * (1.0 - 0.5 * t)),
      1.0 + t * t * (-2.5 + 1.5 * t),
      t * (0.5 + t * (2.0 - 1.5 * t)),
      t * t * (-0.5 + 0.5 * t));
}

vec3 fetch(vec2 texelCenter) {
  return texture2D(uTexSampler, texelCenter / uInputSize).rgb;
}

vec3 cubicRow(vec2 base, float dy, vec4 wx) {
  return fetch(base + vec2(-1.0, dy)) * wx.x
      + fetch(base + vec2(0.0, dy)) * wx.y
      + fetch(base + vec2(1.0, dy)) * wx.z
      + fetch(base + vec2(2.0, dy)) * wx.w;
}

void main() {
  vec4 original = texture2D(uTexSampler, vTexSamplingCoord);
  if (vTexSamplingCoord.x < uSplit) {
    gl_FragColor = original;
    return;
  }
  vec2 position = vTexSamplingCoord * uInputSize - 0.5;
  vec2 f = fract(position);
  vec2 base = floor(position) + 0.5;
  vec4 wx = cubicWeights(f.x);
  vec4 wy = cubicWeights(f.y);
  vec3 color = cubicRow(base, -1.0, wx) * wy.x
      + cubicRow(base, 0.0, wx) * wy.y
      + cubicRow(base, 1.0, wx) * wy.z
      + cubicRow(base, 2.0, wx) * wy.w;
  vec3 a = fetch(base);
  vec3 b = fetch(base + vec2(1.0, 0.0));
  vec3 c = fetch(base + vec2(0.0, 1.0));
  vec3 d = fetch(base + vec2(1.0, 1.0));
  vec3 lo = min(min(a, b), min(c, d));
  vec3 hi = max(max(a, b), max(c, d));
  gl_FragColor = vec4(clamp(color, lo, hi), original.a);
}
"""

    /**
     * Smooths along edges, never across them, so the stair steps of diagonal edges in
     * low-resolution video turn into clean lines before sharpening makes them crisp.
     *
     * Finds the edge direction from the brightness gradient and averages a few pixels
     * along it. Flat areas and texture without a clear direction are left alone.
     */
    const val EDGE_SMOOTH = COMMON + """
uniform vec2 uTexelSize;
uniform float uRadius;
uniform float uStrength;

float lumaAt(vec2 offsetPixels) {
  return luma(texture2D(uTexSampler, vTexSamplingCoord + offsetPixels * uTexelSize).rgb);
}

vec3 colorAt(vec2 offsetPixels) {
  return texture2D(uTexSampler, vTexSamplingCoord + offsetPixels * uTexelSize).rgb;
}

void main() {
  vec4 color = texture2D(uTexSampler, vTexSamplingCoord);
  if (uStrength <= 0.0 || vTexSamplingCoord.x < uSplit) {
    gl_FragColor = color;
    return;
  }
  float r = uRadius;
  float n = lumaAt(vec2(0.0, -r));
  float s = lumaAt(vec2(0.0, r));
  float e = lumaAt(vec2(r, 0.0));
  float w = lumaAt(vec2(-r, 0.0));
  float ne = lumaAt(vec2(r, -r));
  float nw = lumaAt(vec2(-r, -r));
  float se = lumaAt(vec2(r, r));
  float sw = lumaAt(vec2(-r, r));
  // Sobel gradient, as brightness change per pixel.
  vec2 gradient = vec2(
      (ne + 2.0 * e + se) - (nw + 2.0 * w + sw),
      (sw + 2.0 * s + se) - (nw + 2.0 * n + ne)) / (8.0 * r);
  float strength = length(gradient);
  if (strength < 0.002) {
    gl_FragColor = color;
    return;
  }
  vec2 along = vec2(-gradient.y, gradient.x) / strength;
  vec3 smoothed = (2.0 * color.rgb
      + colorAt(along * 0.8 * r) + colorAt(-along * 0.8 * r)
      + 0.5 * (colorAt(along * 1.8 * r) + colorAt(-along * 1.8 * r))) / 5.0;
  // Only along clear edges: from about 2 levels of 255 per pixel, fully from 8.
  float weight = uStrength * smoothstep(0.008, 0.03, strength);
  gl_FragColor = vec4(mix(color.rgb, smoothed, weight), color.a);
}
"""

    /**
     * Sharpening and local contrast ("clarity"), applied to brightness only so colours
     * do not fringe. Three parts, each scaled by its own uniform:
     *
     * - Crisp edges: a blurred edge is a slope between a dark and a bright side. Pixels
     *   on the upper shoulder of the slope are pushed towards the brightest value
     *   nearby and pixels on the lower shoulder towards the darkest, which steepens the
     *   slope into a hard edge. Values never leave the local range, so this makes no
     *   halos however strong it is. Only clear edges are steepened, so smooth shading
     *   and faint grain are left alone.
     * - Detail: an unsharp mask at two scales, the finest and twice as wide, for
     *   texture. Tiny differences (grain) are ignored, and the result may only overshoot
     *   the neighbourhood's darkest and brightest values by `uOvershoot`.
     * - Clarity: compares each pixel with a wide neighbourhood and pushes it away from
     *   that average, mostly in the midtones, which lifts hazy, flat-looking footage.
     *
     * The reach of all of these grows with `uRadius`: the upscale factor times how wide
     * the blur in the video is.
     */
    const val SHARPEN = COMMON + """
uniform vec2 uTexelSize;
uniform float uAmount;
uniform float uMedium;
uniform float uCrisp;
uniform float uEdgeFloor;
uniform float uClarity;
uniform float uRadius;
uniform float uCoring;
uniform float uOvershoot;

float lumaAt(vec2 offsetPixels) {
  return luma(texture2D(uTexSampler, vTexSamplingCoord + offsetPixels * uTexelSize).rgb);
}

float ring(float dist) {
  float d = dist * 0.7071;
  return lumaAt(vec2(dist, 0.0)) + lumaAt(vec2(-dist, 0.0))
      + lumaAt(vec2(0.0, dist)) + lumaAt(vec2(0.0, -dist))
      + lumaAt(vec2(d, d)) + lumaAt(vec2(-d, d))
      + lumaAt(vec2(d, -d)) + lumaAt(vec2(-d, -d));
}

void main() {
  vec4 color = texture2D(uTexSampler, vTexSamplingCoord);
  float x = vTexSamplingCoord.x;
  if (x < uSplit) {
    gl_FragColor = color;
    return;
  }
  if (uSplit > 0.0 && x - uSplit < 0.003) {
    // Divider between the original (left) and enhanced (right) sides.
    gl_FragColor = vec4(1.0, 1.0, 1.0, color.a);
    return;
  }
  float y = luma(color.rgb);
  float result = y;

  if (uAmount > 0.0 || uCrisp > 0.0) {
    float r = uRadius;
    // The 3 x 3 neighbourhood at the reach...
    float n = lumaAt(vec2(0.0, -r));
    float s = lumaAt(vec2(0.0, r));
    float e = lumaAt(vec2(r, 0.0));
    float w = lumaAt(vec2(-r, 0.0));
    float ne = lumaAt(vec2(r, -r));
    float nw = lumaAt(vec2(-r, -r));
    float se = lumaAt(vec2(r, r));
    float sw = lumaAt(vec2(-r, r));
    float near = (4.0 * y + 2.0 * (n + s + e + w) + (ne + nw + se + sw)) / 16.0;
    float lo = min(y, min(min(min(n, s), min(e, w)), min(min(ne, nw), min(se, sw))));
    float hi = max(y, max(max(max(n, s), max(e, w)), max(max(ne, nw), max(se, sw))));
    // ...and a ring at twice the reach.
    float r2 = 2.0 * r;
    float d2 = r2 * 0.7071;
    float a0 = lumaAt(vec2(r2, 0.0));
    float a1 = lumaAt(vec2(-r2, 0.0));
    float a2 = lumaAt(vec2(0.0, r2));
    float a3 = lumaAt(vec2(0.0, -r2));
    float a4 = lumaAt(vec2(d2, d2));
    float a5 = lumaAt(vec2(-d2, d2));
    float a6 = lumaAt(vec2(d2, -d2));
    float a7 = lumaAt(vec2(-d2, -d2));
    float far = 0.5 * near + (a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7) / 16.0;
    lo = min(lo, min(min(min(a0, a1), min(a2, a3)), min(min(a4, a5), min(a6, a7))));
    hi = max(hi, max(max(max(a0, a1), max(a2, a3)), max(max(a4, a5), max(a6, a7))));

    if (uCrisp > 0.0) {
      float range = hi - lo;
      // Which shoulder of an edge this pixel is on, and how far up it.
      float side = clamp(4.0 * (y - far) / (range + 0.01), -1.0, 1.0);
      float edge = smoothstep(uEdgeFloor, 2.5 * uEdgeFloor, range);
      float push = uCrisp * edge * abs(side);
      result = side > 0.0 ? mix(y, hi, push) : mix(y, lo, push);
    }
    float fine = y - near;
    fine = sign(fine) * max(abs(fine) - uCoring, 0.0);
    float medium = near - far;
    medium = sign(medium) * max(abs(medium) - 0.5 * uCoring, 0.0);
    result += uAmount * fine + uMedium * medium;
    result = clamp(result, lo - uOvershoot, hi + uOvershoot);
  }

  if (uClarity > 0.0) {
    float wide = (2.0 * y + ring(3.0 * uRadius) + 0.75 * ring(6.0 * uRadius)) / 16.0;
    float localContrast = clamp(y - wide, -0.25, 0.25);
    float midtones = 4.0 * y * (1.0 - y);
    result += uClarity * localContrast * midtones;
  }

  gl_FragColor = vec4(clamp(color.rgb + (result - y), 0.0, 1.0), color.a);
}
"""

    /**
     * Shrinks a frame before the AI pass by averaging the area each output pixel covers.
     * `uRatio` is how many input pixels one output pixel spans, and `uCount` how many
     * samples to take across that span (at most 16). When the ratio is a whole number
     * the samples land on pixel centres, so the enlarged pixels of a blown-up clip come
     * back exactly.
     */
    const val SHRINK = COMMON + """
uniform vec2 uInputSize;
uniform vec2 uRatio;
uniform vec2 uCount;

void main() {
  vec2 start = vTexSamplingCoord * uInputSize - 0.5 * uRatio;
  vec2 stepSize = uRatio / uCount;
  vec3 sum = vec3(0.0);
  for (int j = 0; j < 16; j++) {
    if (float(j) >= uCount.y) break;
    for (int i = 0; i < 16; i++) {
      if (float(i) >= uCount.x) break;
      vec2 p = start + (vec2(float(i), float(j)) + 0.5) * stepSize;
      sum += texture2D(uTexSampler, p / uInputSize).rgb;
    }
  }
  gl_FragColor = vec4(sum / (uCount.x * uCount.y), 1.0);
}
"""

    /**
     * Draws the AI's picture, `uAiSampler`, over the frame. If it is the same size as
     * the output (`uResample` 0) it is copied pixel for pixel; if smaller (`uResample`
     * 1), it is enlarged with the same sharp cubic filter as [UPSCALE]. Left of `uSplit`
     * the original frame shows instead.
     */
    const val AI_COMPOSITE = COMMON + """
uniform sampler2D uAiSampler;
uniform vec2 uAiSize;
uniform float uResample;

vec4 cubicWeights(float t) {
  return vec4(
      t * (-0.5 + t * (1.0 - 0.5 * t)),
      1.0 + t * t * (-2.5 + 1.5 * t),
      t * (0.5 + t * (2.0 - 1.5 * t)),
      t * t * (-0.5 + 0.5 * t));
}

vec3 fetch(vec2 texelCenter) {
  return texture2D(uAiSampler, texelCenter / uAiSize).rgb;
}

vec3 cubicRow(vec2 base, float dy, vec4 wx) {
  return fetch(base + vec2(-1.0, dy)) * wx.x
      + fetch(base + vec2(0.0, dy)) * wx.y
      + fetch(base + vec2(1.0, dy)) * wx.z
      + fetch(base + vec2(2.0, dy)) * wx.w;
}

void main() {
  vec4 original = texture2D(uTexSampler, vTexSamplingCoord);
  if (vTexSamplingCoord.x < uSplit) {
    gl_FragColor = original;
    return;
  }
  if (uResample < 0.5) {
    gl_FragColor = vec4(texture2D(uAiSampler, vTexSamplingCoord).rgb, original.a);
    return;
  }
  vec2 position = vTexSamplingCoord * uAiSize - 0.5;
  vec2 f = fract(position);
  vec2 base = floor(position) + 0.5;
  vec4 wx = cubicWeights(f.x);
  vec4 wy = cubicWeights(f.y);
  vec3 color = cubicRow(base, -1.0, wx) * wy.x
      + cubicRow(base, 0.0, wx) * wy.y
      + cubicRow(base, 1.0, wx) * wy.z
      + cubicRow(base, 2.0, wx) * wy.w;
  vec3 a = fetch(base);
  vec3 b = fetch(base + vec2(1.0, 0.0));
  vec3 c = fetch(base + vec2(0.0, 1.0));
  vec3 d = fetch(base + vec2(1.0, 1.0));
  gl_FragColor = vec4(clamp(color, min(min(a, b), min(c, d)), max(max(a, b), max(c, d))), original.a);
}
"""
}
