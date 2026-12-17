package com.example.clarity.effects

/**
 * OpenGL ES 2 (GLSL ES 1.00) shaders for the three enhancement passes. Media3 hands
 * each pass the previous pass's output as an RGB texture in 0..1.
 *
 * Every fragment shader takes `uSplit`: pixels whose horizontal position (0 at the left
 * edge, 1 at the right) is below it are passed through unchanged, so the preview can
 * show the original and enhanced video side by side.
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
     * Sharpening and local contrast ("clarity"), applied to brightness only so colours
     * do not fringe.
     *
     * Sharpen is an unsharp mask over a 3 x 3 neighbourhood whose reach grows with the
     * upscale factor. Tiny differences (grain) are ignored, and the result may only
     * overshoot the neighbourhood's darkest and brightest values by a little, which
     * stops the bright and dark outlines of over-sharpened video.
     *
     * Clarity compares each pixel with a wide neighbourhood and pushes it away from that
     * average, mostly in the midtones, which lifts hazy, flat-looking footage.
     */
    const val SHARPEN = COMMON + """
uniform vec2 uTexelSize;
uniform float uAmount;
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

  if (uAmount > 0.0) {
    float r = uRadius;
    float n = lumaAt(vec2(0.0, -r));
    float s = lumaAt(vec2(0.0, r));
    float e = lumaAt(vec2(r, 0.0));
    float w = lumaAt(vec2(-r, 0.0));
    float ne = lumaAt(vec2(r, -r));
    float nw = lumaAt(vec2(-r, -r));
    float se = lumaAt(vec2(r, r));
    float sw = lumaAt(vec2(-r, r));
    float blurred = (4.0 * y + 2.0 * (n + s + e + w) + (ne + nw + se + sw)) / 16.0;
    float lo = min(y, min(min(min(n, s), min(e, w)), min(min(ne, nw), min(se, sw))));
    float hi = max(y, max(max(max(n, s), max(e, w)), max(max(ne, nw), max(se, sw))));
    float detail = y - blurred;
    detail = sign(detail) * max(abs(detail) - uCoring, 0.0);
    result = clamp(y + uAmount * detail, lo - uOvershoot, hi + uOvershoot);
  }

  if (uClarity > 0.0) {
    float wide = (2.0 * y + ring(3.0 * uRadius) + 0.75 * ring(6.0 * uRadius)) / 16.0;
    float localContrast = clamp(y - wide, -0.15, 0.15);
    float midtones = 4.0 * y * (1.0 - y);
    result += uClarity * localContrast * midtones;
  }

  gl_FragColor = vec4(clamp(color.rgb + (result - y), 0.0, 1.0), color.a);
}
"""
}
