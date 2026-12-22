package app.ember.camera

/**
 * The ways "2D ME" can draw you. Each one is a small GPU program that turns a video frame into
 * a drawing. lineColor and glow are for the outline drawn around your body.
 */
enum class BodyStyle(val label: String, val lineColor: FloatArray, val glow: Float, val about: String) {
    COMIC("COMIC", floatArrayOf(0.06f, 0.05f, 0.08f), 0f, "Comic book: flat colors, halftone dots, ink lines, choppy like Spider-Verse"),
    ANIME("ANIME", floatArrayOf(0.17f, 0.10f, 0.12f), 0f, "Anime cel shading: smooth skin, 3 clean tones, thin lines"),
    SKETCH("SKETCH", floatArrayOf(0.20f, 0.20f, 0.23f), 0f, "Pencil sketch on paper with hand-drawn shading lines"),
    MANGA("MANGA", floatArrayOf(0.02f, 0.02f, 0.02f), 0f, "Black and white manga with screen-tone dots"),
    NEON("NEON", floatArrayOf(0.30f, 0.95f, 1.0f), 1f, "Glowing neon outlines on a dark body"),
    PAINT("PAINT", floatArrayOf(0.12f, 0.09f, 0.08f), 0f, "Oil painting with soft brush strokes"),
    POP("POP ART", floatArrayOf(0.02f, 0.02f, 0.04f), 0f, "Pop art: bold pink, cyan and yellow with big dots"),
    PIXEL("PIXEL", floatArrayOf(0.05f, 0.05f, 0.08f), 0f, "8-bit video game pixels");

    val shader: String get() = TOON_HEAD + when (this) {
        COMIC -> COMIC_MAIN
        ANIME -> ANIME_MAIN
        SKETCH -> SKETCH_MAIN
        MANGA -> MANGA_MAIN
        NEON -> NEON_MAIN
        PAINT -> PAINT_MAIN
        POP -> POP_MAIN
        PIXEL -> PIXEL_MAIN
    }

    companion object {
        fun at(i: Int) = values()[i.coerceIn(0, values().size - 1)]
    }
}

/** The color grade, shared by every program so the drawing matches the chosen look. */
const val GRADE_GLSL = """
uniform float uExposure;
uniform float uWarmth;
uniform float uContrast;
uniform float uSat;
uniform float uLift;
uniform float uWhite;
uniform float uVig;
uniform vec3 uShadow;
uniform vec3 uHigh;

float h1(float n) { return fract(sin(n) * 43758.5453); }
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float hash2(vec2 p) {
  p = fract(p * vec2(123.34, 456.21));
  p += dot(p, p + 45.32);
  return fract(p.x * p.y);
}

vec3 grade(vec3 c, vec2 uv) {
  c *= uExposure;
  c.r *= 1.0 + uWarmth * 0.08;
  c.b *= 1.0 - uWarmth * 0.08;
  c = clamp(c, 0.0, 1.0);
  c = mix(c, c * c * (3.0 - 2.0 * c), uContrast);
  float l = luma(c);
  c = mix(vec3(l), c, uSat);
  float sw = 1.0 - smoothstep(0.0, 0.6, l);
  float hw = smoothstep(0.4, 1.0, l);
  c += uShadow * sw + uHigh * hw;
  c = uLift + clamp(c, 0.0, 1.0) * (uWhite - uLift);
  float d = length((uv - 0.5) * 1.41421);
  c *= 1.0 - uVig * smoothstep(0.45, 1.0, d);
  return c;
}
"""

private const val TOON_HEAD = """#version 100
precision highp float;
uniform sampler2D uTex;
uniform vec2 uSize;
uniform float uTick;
varying vec2 vTexSamplingCoord;
""" + GRADE_GLSL + """
vec3 colAt(vec2 p) { return texture2D(uTex, p).rgb; }
float lumAt(vec2 p) { return luma(texture2D(uTex, p).rgb); }

// How strong the edge is here (Sobel), o = one step.
float edgeAt(vec2 uv, vec2 o) {
  float tl = lumAt(uv + o * vec2(-1.0, 1.0));
  float tc = lumAt(uv + o * vec2(0.0, 1.0));
  float tr = lumAt(uv + o * vec2(1.0, 1.0));
  float ml = lumAt(uv + o * vec2(-1.0, 0.0));
  float mr = lumAt(uv + o * vec2(1.0, 0.0));
  float bl = lumAt(uv + o * vec2(-1.0, -1.0));
  float bc = lumAt(uv + o * vec2(0.0, -1.0));
  float br = lumAt(uv + o * vec2(1.0, -1.0));
  float gx = (tr + 2.0 * mr + br) - (tl + 2.0 * ml + bl);
  float gy = (tl + 2.0 * tc + tr) - (bl + 2.0 * bc + br);
  return sqrt(gx * gx + gy * gy);
}

// Soft 9-tap blur, to smooth skin and fabric before drawing.
vec3 softAt(vec2 uv, vec2 o) {
  return colAt(uv) * 0.25
    + (colAt(uv + vec2(o.x, 0.0)) + colAt(uv - vec2(o.x, 0.0)) + colAt(uv + vec2(0.0, o.y)) + colAt(uv - vec2(0.0, o.y))) * 0.125
    + (colAt(uv + o) + colAt(uv - o) + colAt(uv + vec2(o.x, -o.y)) + colAt(uv + vec2(-o.x, o.y))) * 0.0625;
}

// Halftone dot coverage (0..1) for a given darkness, on a grid rotated by a.
float halftone(vec2 px, float cell, float a, float dark) {
  vec2 q = vec2(cos(a) * px.x - sin(a) * px.y, sin(a) * px.x + cos(a) * px.y) / cell
         + vec2(h1(uTick), h1(uTick + 3.0));
  vec2 f = fract(q) - 0.5;
  float rad = 0.5 * sqrt(clamp(dark, 0.0, 1.0)) * 1.2;
  return (1.0 - smoothstep(rad - 0.08, rad + 0.08, length(f))) * step(0.02, dark);
}

float scaleK() { return max(1.0, min(uSize.x, uSize.y) / 720.0); }
"""

private const val COMIC_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = k / uSize;
  vec3 base = vec3(
    texture2D(uTex, uv + vec2(o.x * 1.5, 0.0)).r,
    texture2D(uTex, uv).g,
    texture2D(uTex, uv - vec2(o.x * 1.5, 0.0)).b);
  base = grade(base, uv);
  float l = luma(base);
  float lb = l * 4.0 + 0.3;
  float lq = min(1.0, (floor(lb) + smoothstep(0.4, 0.6, fract(lb))) / 4.0);
  vec3 col = base * (max(lq, 0.04) / max(l, 0.04));
  col = clamp(mix(vec3(luma(col)), col, 1.35), 0.0, 1.0);
  vec2 px = uv * uSize;
  float cell = max(4.0, min(uSize.x, uSize.y) / 150.0);
  col *= 1.0 - 0.35 * halftone(px, cell, 0.785398, smoothstep(0.6, 0.1, l));
  float ink = smoothstep(0.22, 0.45, edgeAt(uv, o));
  col = mix(col, vec3(0.06, 0.05, 0.08), ink);
  gl_FragColor = vec4(col, 1.0);
}
"""

private const val ANIME_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = 1.5 * k / uSize;
  vec3 b = grade(softAt(uv, o), uv);
  float l = luma(b);
  vec3 hue = clamp(b / max(l, 0.05), 0.0, 3.0);
  float lv = l * 3.0;
  float lq = (floor(lv) + smoothstep(0.42, 0.58, fract(lv))) / 3.0;
  lq = clamp(lq * 0.85 + 0.12, 0.0, 1.0);
  vec3 col = hue * lq;
  col = clamp(mix(vec3(luma(col)), col, 1.3), 0.0, 1.0);
  // Cool, slightly purple shadows like anime cels.
  col *= mix(vec3(0.80, 0.76, 0.98), vec3(1.0), smoothstep(0.25, 0.6, lq));
  col += vec3(0.10) * smoothstep(0.86, 0.95, l);
  float line = smoothstep(0.28, 0.55, edgeAt(uv, o));
  col = mix(col, vec3(0.17, 0.10, 0.12), line * 0.9);
  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val SKETCH_MAIN = """
float hatch(vec2 p, float a, float s, float wob) {
  vec2 d = vec2(cos(a), sin(a));
  vec2 n = vec2(-d.y, d.x);
  float t = dot(p, d) / s + 0.25 * sin(dot(p, n) / (s * 9.0) + wob);
  return 1.0 - smoothstep(0.05, 0.16, abs(fract(t) - 0.5));
}
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = 1.2 * k / uSize;
  vec3 base = grade(colAt(uv), uv);
  float l = luma(softAt(uv, o));
  vec2 px = uv * uSize;
  float s = max(4.0, min(uSize.x, uSize.y) / 200.0);
  vec2 j = vec2(h1(uTick), h1(uTick + 5.0)) * s * 3.0;
  float wob = uTick * 1.7;
  float d = 1.0 - l;
  float ink = hatch(px + j, 0.785, s, wob) * smoothstep(0.30, 0.40, d)
            + hatch(px + j, -0.785, s, wob + 2.0) * smoothstep(0.52, 0.62, d)
            + hatch(px + j, 0.10, s * 0.8, wob + 4.0) * smoothstep(0.72, 0.82, d);
  float e = smoothstep(0.14, 0.38, edgeAt(uv + j / uSize * 0.3, o));
  vec3 paper = vec3(0.97, 0.95, 0.90) * (0.97 + 0.03 * hash2(floor(px / 2.0)));
  vec3 graphite = vec3(0.20, 0.20, 0.23);
  vec3 col = mix(paper, graphite, clamp(ink * 0.5 + e * 0.95, 0.0, 1.0));
  col *= mix(0.84, 1.0, smoothstep(0.1, 0.7, l));
  // A faint wash of the real color, like colored pencil.
  col = mix(col, col * (0.75 + 0.5 * base), 0.18);
  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val MANGA_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = 1.2 * k / uSize;
  vec3 base = grade(softAt(uv, o), uv);
  float l = luma(base);
  vec2 px = uv * uSize;
  float cell = max(4.0, min(uSize.x, uSize.y) / 130.0);
  float tone = smoothstep(0.72, 0.30, l);
  float dots = halftone(px, cell, 0.785398, tone);
  float black = 1.0 - smoothstep(0.15, 0.22, l);
  vec3 col = vec3(0.97) * (1.0 - dots * 0.92);
  col = mix(col, vec3(0.03), black);
  float line = smoothstep(0.20, 0.42, edgeAt(uv, o));
  col = mix(col, vec3(0.02), line);
  gl_FragColor = vec4(col, 1.0);
}
"""

private const val NEON_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = 1.2 * k / uSize;
  vec3 base = grade(colAt(uv), uv);
  float l = luma(base);
  float t = 0.5 + 0.5 * sin(uv.y * 5.0 + uv.x * 2.0 + uTick * 0.35);
  vec3 neon = mix(vec3(0.15, 0.95, 1.0), vec3(1.0, 0.25, 0.85), t);
  float e = smoothstep(0.10, 0.32, edgeAt(uv, o));
  float e2 = smoothstep(0.06, 0.30, edgeAt(uv, o * 3.5));
  vec3 col = base * 0.10 + vec3(0.02, 0.0, 0.05);
  col += neon * (e * 1.3 + e2 * 0.35 + l * 0.12);
  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val PAINT_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = 1.6 * k / uSize;
  vec3 m0 = vec3(0.0); vec3 m1 = vec3(0.0); vec3 m2 = vec3(0.0); vec3 m3 = vec3(0.0);
  vec3 s0 = vec3(0.0); vec3 s1 = vec3(0.0); vec3 s2 = vec3(0.0); vec3 s3 = vec3(0.0);
  for (int j = 0; j <= 3; j++) {
    for (int i = 0; i <= 3; i++) {
      float fi = float(i);
      float fj = float(j);
      vec3 c = colAt(uv + vec2(-fi, -fj) * o); m0 += c; s0 += c * c;
      c = colAt(uv + vec2(fi, -fj) * o); m1 += c; s1 += c * c;
      c = colAt(uv + vec2(fi, fj) * o); m2 += c; s2 += c * c;
      c = colAt(uv + vec2(-fi, fj) * o); m3 += c; s3 += c * c;
    }
  }
  float n = 16.0;
  m0 /= n; m1 /= n; m2 /= n; m3 /= n;
  float v0 = dot(s0 / n - m0 * m0, vec3(1.0));
  float v1 = dot(s1 / n - m1 * m1, vec3(1.0));
  float v2 = dot(s2 / n - m2 * m2, vec3(1.0));
  float v3 = dot(s3 / n - m3 * m3, vec3(1.0));
  vec3 col = m0; float best = v0;
  if (v1 < best) { best = v1; col = m1; }
  if (v2 < best) { best = v2; col = m2; }
  if (v3 < best) { best = v3; col = m3; }
  col = grade(col, uv);
  col = clamp(mix(vec3(luma(col)), col, 1.15), 0.0, 1.0);
  vec2 px = uv * uSize;
  col *= 0.95 + 0.07 * hash2(floor(px / (3.0 * k)));
  col *= 1.0 - 0.25 * smoothstep(0.25, 0.6, edgeAt(uv, o));
  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val POP_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float k = scaleK();
  vec2 o = 1.5 * k / uSize;
  vec3 base = grade(softAt(uv, o), uv);
  float l = luma(base);
  vec3 p0 = vec3(0.12, 0.07, 0.30);
  vec3 p1 = vec3(0.95, 0.18, 0.50);
  vec3 p2 = vec3(0.15, 0.75, 0.95);
  vec3 p3 = vec3(1.00, 0.90, 0.20);
  vec3 col = mix(p0, p1, smoothstep(0.22, 0.27, l));
  col = mix(col, p2, smoothstep(0.45, 0.50, l));
  col = mix(col, p3, smoothstep(0.68, 0.73, l));
  col = mix(col, base, 0.12);
  vec2 px = uv * uSize;
  float cell = max(6.0, min(uSize.x, uSize.y) / 70.0);
  col *= 1.0 - 0.22 * halftone(px, cell, 0.4, 0.55);
  float line = smoothstep(0.22, 0.45, edgeAt(uv, o * 1.3));
  col = mix(col, vec3(0.02, 0.02, 0.04), line);
  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val PIXEL_MAIN = """
void main() {
  vec2 uv = vTexSamplingCoord;
  float bs = max(4.0, floor(min(uSize.x, uSize.y) / 96.0));
  vec2 cellId = floor(uv * uSize / bs);
  vec2 cuv = (cellId + 0.5) * bs / uSize;
  vec3 c = grade(colAt(cuv), cuv);
  c = clamp(mix(vec3(luma(c)), c, 1.25), 0.0, 1.0);
  float v = mod(cellId.x, 2.0);
  float w = mod(cellId.y, 2.0);
  float bay = (v * 2.0 + w * 3.0 - v * w * 4.0) / 4.0;
  c = floor(c * 5.0 + bay) / 5.0;
  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""
