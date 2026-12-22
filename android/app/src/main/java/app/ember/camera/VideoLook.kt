package app.ember.camera

import android.content.Context
import android.net.Uri
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.min

/** Everything the video effect needs to know. */
class VideoPlan(
    val look: Look,
    val faces: FaceTimeline?,     // where to draw the coral circles
    val body: MaskStore?,         // where "you" are, for the choppy 2D drawing
    val rotation: Int,
    val displayW: Int,
    val displayH: Int,
)

/** Bakes the look, grain, the 2D drawn body and the face circles into every frame of a video. */
@UnstableApi
class LookEffect(private val plan: VideoPlan) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        LookShaderProgram(plan, useHdr)
}

@UnstableApi
class LookShaderProgram(private val plan: VideoPlan, private val useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {

    private val look = plan.look
    private val program = GlProgram(VERTEX, FRAGMENT)
    private val toon: GlProgram? = if (plan.body != null) GlProgram(VERTEX, TOON) else null
    private var width = 1
    private var height = 1
    private var turn = 0
    private var maskTex = 0
    private var heldTex = 0
    private var heldFbo = 0
    private var lastTick = Int.MIN_VALUE
    private var bodyReady = false
    private var maskBuffer: ByteBuffer? = null

    init {
        program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        toon?.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        // A 1x1 empty mask so the shader always has something to read.
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        maskTex = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val empty = ByteBuffer.allocateDirect(1).order(ByteOrder.nativeOrder())
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 1, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, empty)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        turn = if (plan.displayW != plan.displayH && (inputWidth > inputHeight) != (plan.displayW > plan.displayH)) {
            if (plan.rotation == 270) 270 else 90
        } else 0
        if (plan.body != null) {
            if (heldFbo != 0) GlUtil.deleteFbo(heldFbo)
            if (heldTex != 0) GlUtil.deleteTexture(heldTex)
            heldTex = GlUtil.createTexture(inputWidth, inputHeight, useHdr)
            heldFbo = GlUtil.createFboForTexture(heldTex)
            lastTick = Int.MIN_VALUE
        }
        return Size(inputWidth, inputHeight)
    }

    private fun setGrade(p: GlProgram) {
        p.setFloatUniform("uExposure", look.exposure)
        p.setFloatUniform("uWarmth", look.warmth)
        p.setFloatUniform("uContrast", look.contrast)
        p.setFloatUniform("uSat", look.saturation)
        p.setFloatUniform("uLift", look.blackLift)
        p.setFloatUniform("uWhite", look.whiteLevel)
        p.setFloatUniform("uVig", look.vignette)
        p.setFloatsUniform("uShadow", look.shadowTint)
        p.setFloatsUniform("uHigh", look.highlightTint)
    }

    /**
     * 12 times a second: draw this frame as a cartoon into a held picture and load
     * the mask of where you are. Between those moments the drawing stays frozen,
     * which gives the choppy, drawn-on-twos look.
     */
    private fun updateBody(inputTexId: Int, seconds: Float) {
        val body = plan.body ?: return
        val tick = floor(seconds * FaceFinder.TICKS_PER_SECOND).toInt()
        if (tick == lastTick) return
        lastTick = tick
        val mask = body.atOrBefore(tick)
        if (mask == null) { bodyReady = false; return }

        val buf = maskBuffer ?: ByteBuffer.allocateDirect(body.w * body.h).order(ByteOrder.nativeOrder()).also { maskBuffer = it }
        buf.clear(); buf.put(mask); buf.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, body.w, body.h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)

        val t = toon ?: return
        val fb = IntArray(1)
        val vp = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, fb, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, heldFbo)
        GLES20.glViewport(0, 0, width, height)
        t.use()
        t.setSamplerTexIdUniform("uTex", inputTexId, 0)
        t.setFloatsUniform("uSize", floatArrayOf(width.toFloat(), height.toFloat()))
        t.setFloatUniform("uTick", (tick % 97).toFloat())
        setGrade(t)
        t.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0])
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
        bodyReady = true
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val seconds = presentationTimeUs / 1_000_000f
        updateBody(inputTexId, seconds)

        program.use()
        program.setSamplerTexIdUniform("uTex", inputTexId, 0)
        program.setSamplerTexIdUniform("uHeld", if (heldTex != 0) heldTex else inputTexId, 1)
        program.setSamplerTexIdUniform("uMask", maskTex, 2)
        program.setFloatsUniform("uSize", floatArrayOf(width.toFloat(), height.toFloat()))
        program.setFloatUniform("uTime", seconds % 97f)
        program.setFloatUniform("uGrain", look.grain)
        program.setFloatUniform("uBody", if (bodyReady) 1f else 0f)
        program.setFloatUniform("uTurn", when (turn) { 90 -> 1f; 270 -> 2f; else -> 0f })
        val body = plan.body
        program.setFloatsUniform("uMaskTexel", if (body != null) floatArrayOf(1f / body.w, 1f / body.h) else floatArrayOf(1f, 1f))
        setGrade(program)

        // The circle's shape is redrawn 8 times a second for a choppy, hand-drawn feel,
        // while its position follows the face smoothly so nothing slips out.
        val boil = floor(seconds * 8f)
        val list = plan.faces?.let { FaceFinder.biggestFirst(it.facesAt(presentationTimeUs)) } ?: emptyList()
        for (i in 0 until 6) {
            val f = list.getOrNull(i)
            val v = if (f == null) floatArrayOf(0f, 0f, 0f, 0f) else toPixels(f, (boil * 1.37f + i * 7.31f) % 89f)
            program.setFloatsUniform("uF$i", v)
        }
        program.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Upright 0..1 position -> pixel position in this frame (GL counts y from the bottom). */
    private fun toPixels(f: FaceBox, seed: Float): FloatArray {
        val xn: Float
        val yn: Float
        when (turn) {
            90 -> { xn = f.cy; yn = 1f - f.cx }
            270 -> { xn = 1f - f.cy; yn = f.cx }
            else -> { xn = f.cx; yn = f.cy }
        }
        return floatArrayOf(xn * width, (1f - yn) * height, f.r * min(width, height), seed)
    }

    override fun release() {
        super.release()
        program.delete()
        toon?.delete()
        if (heldFbo != 0) GlUtil.deleteFbo(heldFbo)
        if (heldTex != 0) GlUtil.deleteTexture(heldTex)
        GLES20.glDeleteTextures(1, intArrayOf(maskTex), 0)
    }

    companion object {
        const val VERTEX = """#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

        private const val GRADE = """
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

        /** Turns a frame into a comic-book drawing: flat color bands, ink lines, halftone dots. */
        const val TOON = """#version 100
precision highp float;
uniform sampler2D uTex;
uniform vec2 uSize;
uniform float uTick;
varying vec2 vTexSamplingCoord;
""" + GRADE + """
float lumAt(vec2 p) { return luma(texture2D(uTex, p).rgb); }

void main() {
  vec2 uv = vTexSamplingCoord;
  float k = max(1.0, min(uSize.x, uSize.y) / 720.0);
  vec2 o = k / uSize;
  // Slightly misaligned color layers, like comic book printing.
  vec3 base = vec3(
    texture2D(uTex, uv + vec2(o.x * 1.5, 0.0)).r,
    texture2D(uTex, uv).g,
    texture2D(uTex, uv - vec2(o.x * 1.5, 0.0)).b);
  base = grade(base, uv);
  float l = luma(base);
  // Flat color bands with soft steps.
  float bands = 4.0;
  float lb = l * bands + 0.3;
  float lq = min(1.0, (floor(lb) + smoothstep(0.4, 0.6, fract(lb))) / bands);
  vec3 col = base * (max(lq, 0.04) / max(l, 0.04));
  col = clamp(mix(vec3(luma(col)), col, 1.35), 0.0, 1.0);
  // Halftone dots in the shadows.
  vec2 px = uv * uSize;
  float cell = max(4.0, min(uSize.x, uSize.y) / 150.0);
  float a = 0.785398;
  vec2 q = vec2(cos(a) * px.x - sin(a) * px.y, sin(a) * px.x + cos(a) * px.y) / cell
         + vec2(h1(uTick), h1(uTick + 3.0));
  vec2 f = fract(q) - 0.5;
  float shade = smoothstep(0.6, 0.1, l);
  float rad = 0.5 * sqrt(shade);
  float dotA = (1.0 - smoothstep(rad - 0.08, rad + 0.08, length(f))) * step(0.02, shade);
  col *= 1.0 - 0.35 * dotA;
  // Ink lines where the picture has edges.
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
  float ink = smoothstep(0.22, 0.45, sqrt(gx * gx + gy * gy));
  col = mix(col, vec3(0.06, 0.05, 0.08), ink);
  gl_FragColor = vec4(col, 1.0);
}
"""

        const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTex;
uniform sampler2D uHeld;
uniform sampler2D uMask;
uniform vec2 uSize;
uniform float uTime;
uniform float uGrain;
uniform float uBody;
uniform float uTurn;
uniform vec2 uMaskTexel;
uniform vec4 uF0;
uniform vec4 uF1;
uniform vec4 uF2;
uniform vec4 uF3;
uniform vec4 uF4;
uniform vec4 uF5;
varying vec2 vTexSamplingCoord;
""" + GRADE + """
const vec3 CORAL = vec3(0.851, 0.467, 0.341);
const vec3 INK = vec3(0.70, 0.33, 0.22);
const vec3 LINE = vec3(0.06, 0.05, 0.08);

float hash2(vec2 p) {
  p = fract(p * vec2(123.34, 456.21));
  p += dot(p, p + 45.32);
  return fract(p.x * p.y);
}

// Frame position -> upright picture position (0..1, y going down), where the mask lives.
vec2 dispUV(vec2 uv) {
  if (uTurn > 1.5) return vec2(1.0 - uv.y, 1.0 - uv.x);
  if (uTurn > 0.5) return vec2(uv.y, uv.x);
  return vec2(uv.x, 1.0 - uv.y);
}

float maskAt(vec2 d) { return smoothstep(0.3, 0.7, texture2D(uMask, d).r); }

vec3 face(vec3 col, vec4 f, vec2 px) {
  if (f.z < 0.5) return col;
  vec2 d = px - f.xy + vec2(0.0001);
  float r = length(d);
  if (r > f.z * 1.3) return col;
  float a = atan(d.y, d.x);
  float s = f.w;
  float wob = 1.0
    + 0.045 * sin(2.0 * a + 6.283 * h1(s + 1.0))
    + 0.030 * sin(3.0 * a + 6.283 * h1(s + 2.0))
    + 0.015 * sin(7.0 * a + 6.283 * h1(s + 3.0));
  float R = f.z * wob;
  float aa = 1.5;
  float fillA = 1.0 - smoothstep(R - aa, R + aa, r);
  float ang = 0.7 + h1(s + 4.0);
  float hc = dot(px, vec2(cos(ang), sin(ang))) / max(f.z * 0.09, 2.0);
  float hatch = 0.93 + 0.07 * smoothstep(0.32, 0.5, abs(fract(hc) - 0.5));
  col = mix(col, CORAL * hatch, fillA);
  float w = f.z * (0.045 + 0.03 * sin(a + 6.283 * h1(s + 5.0)));
  float edge = 1.0 - smoothstep(w * 0.5 - aa, w * 0.5 + aa, abs(r - R));
  col = mix(col, INK, edge);
  float a0 = 6.283 * h1(s + 6.0);
  float da = mod(a - a0 + 12.566, 6.283);
  float arc = 1.6;
  float t = clamp(da / arc, 0.0, 1.0);
  float taper = sin(3.14159 * t) * step(da, arc);
  float R2 = R * (1.07 + 0.03 * t);
  float w2 = f.z * 0.05 * taper;
  float e2 = (1.0 - smoothstep(w2 * 0.5 - aa, w2 * 0.5 + aa, abs(r - R2))) * step(0.001, taper);
  col = mix(col, CORAL, e2);
  return col;
}

void main() {
  vec2 uv = vTexSamplingCoord;
  vec4 src = texture2D(uTex, uv);
  vec3 c = grade(src.rgb, uv);
  vec2 px = uv * uSize;

  // You, drawn in choppy 2D (only where the mask says you are).
  vec2 d = dispUV(uv);
  float m = maskAt(d) * uBody;
  vec3 held = texture2D(uHeld, uv).rgb;
  float sx = uMaskTexel.x * 1.5;
  float sy = uMaskTexel.y * 1.5;
  float mn = min(min(maskAt(d + vec2(sx, 0.0)), maskAt(d - vec2(sx, 0.0))),
                 min(maskAt(d + vec2(0.0, sy)), maskAt(d - vec2(0.0, sy))));
  float outline = clamp((m - mn * uBody) * 2.0, 0.0, 1.0);
  c = mix(c, held, m);
  c = mix(c, LINE, outline);

  c = face(c, uF0, px);
  c = face(c, uF1, px);
  c = face(c, uF2, px);
  c = face(c, uF3, px);
  c = face(c, uF4, px);
  c = face(c, uF5, px);
  float n = hash2(floor(px) + vec2(uTime * 37.0, uTime * 91.0)) - 0.5;
  c += n * uGrain;
  gl_FragColor = vec4(clamp(c, 0.0, 1.0), src.a);
}
"""
    }
}

/** Runs the look, 2D body and face circles over a recorded video and writes a new file. */
@UnstableApi
object VideoProcessor {

    fun process(
        context: Context,
        input: File,
        output: File,
        plan: VideoPlan,
        bitrate: Int,
        onProgress: (Int) -> Unit,
        onDone: (Throwable?) -> Unit,
    ) {
        val main = Handler(Looper.getMainLooper())
        main.post {
            try {
                val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                    .setEffects(Effects(emptyList(), listOf(LookEffect(plan))))
                    .build()
                val encoders = DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    .setEnableFallback(true)
                    .build()
                var finished = false
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H265)
                    .setEncoderFactory(encoders)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            finished = true
                            onDone(null)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            finished = true
                            onDone(exportException)
                        }
                    })
                    .build()
                transformer.start(edited, output.absolutePath)
                val holder = ProgressHolder()
                main.post(object : Runnable {
                    override fun run() {
                        if (finished) return
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(holder.progress)
                        }
                        main.postDelayed(this, 400)
                    }
                })
            } catch (e: Throwable) {
                onDone(e)
            }
        }
    }
}
