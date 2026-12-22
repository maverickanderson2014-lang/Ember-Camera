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
import androidx.media3.transformer.EditedMediaItemSequence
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
    val faces: FaceTimeline?,     // faces that get a circle that follows them smoothly
    val myFaces: FaceTimeline?,   // your face: its circle moves with your choppy drawing
    val body: MaskStore?,         // where "you" are, bodyRate times a second
    val bodyRate: Int,
    val style: BodyStyle,
    val outline: Float,           // outline width as a share of the short side (0 = no outline)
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
    private val toon: GlProgram? = if (plan.body != null) GlProgram(VERTEX, plan.style.shader) else null
    private val copy: GlProgram? = if (plan.body != null) GlProgram(VERTEX, COPY) else null
    private var width = 1
    private var height = 1
    private var turn = 0
    private var maskHeld = 0
    private var maskNext = 0
    private var heldToonTex = 0
    private var heldToonFbo = 0
    private var heldRawTex = 0
    private var heldRawFbo = 0
    private var lastTick = Int.MIN_VALUE
    private var nextLoaded = Int.MIN_VALUE
    private var bodyReady = false
    private var heldTimeUs = 0L
    private var maskBuffer: ByteBuffer? = null

    init {
        for (p in listOfNotNull(program, toon, copy)) {
            p.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        maskHeld = newMaskTexture()
        maskNext = newMaskTexture()
    }

    /** A mask texture that starts as a 1x1 empty picture, so the shader always has something to read. */
    private fun newMaskTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val empty = ByteBuffer.allocateDirect(1).order(ByteOrder.nativeOrder())
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 1, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, empty)
        return ids[0]
    }

    private fun upload(tex: Int, mask: ByteArray, w: Int, h: Int) {
        val buf = maskBuffer?.takeIf { it.capacity() >= w * h }
            ?: ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder()).also { maskBuffer = it }
        buf.clear(); buf.put(mask, 0, w * h); buf.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        turn = if (plan.displayW != plan.displayH && (inputWidth > inputHeight) != (plan.displayW > plan.displayH)) {
            if (plan.rotation == 270) 270 else 90
        } else 0
        if (plan.body != null) {
            if (heldToonFbo != 0) GlUtil.deleteFbo(heldToonFbo)
            if (heldToonTex != 0) GlUtil.deleteTexture(heldToonTex)
            if (heldRawFbo != 0) GlUtil.deleteFbo(heldRawFbo)
            if (heldRawTex != 0) GlUtil.deleteTexture(heldRawTex)
            heldToonTex = GlUtil.createTexture(inputWidth, inputHeight, useHdr)
            heldToonFbo = GlUtil.createFboForTexture(heldToonTex)
            heldRawTex = GlUtil.createTexture(inputWidth, inputHeight, useHdr)
            heldRawFbo = GlUtil.createFboForTexture(heldRawTex)
            lastTick = Int.MIN_VALUE
            nextLoaded = Int.MIN_VALUE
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

    private fun drawInto(fbo: Int, p: GlProgram, inputTexId: Int, tick: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, width, height)
        p.use()
        p.setSamplerTexIdUniform("uTex", inputTexId, 0)
        p.setFloatsUniform("uSize", floatArrayOf(width.toFloat(), height.toFloat()))
        p.setFloatUniform("uTick", (tick % 97).toFloat())
        setGrade(p)
        p.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /**
     * bodyRate times a second: draw this frame as a drawing into a held picture, keep a copy of
     * the real frame, and load the masks of where you are now and where you'll be next.
     * Between those moments the drawing stays frozen (the choppy, drawn-on-twos look).
     */
    private fun updateBody(inputTexId: Int, presentationTimeUs: Long) {
        val body = plan.body ?: return
        val tick = (presentationTimeUs * plan.bodyRate / 1_000_000L).toInt()
        if (tick == lastTick) return
        val wasNext = nextLoaded
        lastTick = tick
        heldTimeUs = tick * 1_000_000L / plan.bodyRate
        val held = body.atOrBefore(tick) ?: body.get(tick + 1)
        if (held == null) { bodyReady = false; return }
        if (wasNext == tick) {
            // The "next" mask we already loaded is now the held one.
            val t = maskHeld; maskHeld = maskNext; maskNext = t
        } else {
            upload(maskHeld, held, body.w, body.h)
        }
        upload(maskNext, body.get(tick + 1) ?: held, body.w, body.h)
        nextLoaded = tick + 1

        val fb = IntArray(1)
        val vp = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, fb, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0)
        toon?.let { drawInto(heldToonFbo, it, inputTexId, tick) }
        copy?.let { drawInto(heldRawFbo, it, inputTexId, tick) }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0])
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
        bodyReady = true
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val seconds = presentationTimeUs / 1_000_000f
        updateBody(inputTexId, presentationTimeUs)

        program.use()
        program.setSamplerTexIdUniform("uTex", inputTexId, 0)
        program.setSamplerTexIdUniform("uHeldToon", if (heldToonTex != 0) heldToonTex else inputTexId, 1)
        program.setSamplerTexIdUniform("uHeldRaw", if (heldRawTex != 0) heldRawTex else inputTexId, 2)
        program.setSamplerTexIdUniform("uMaskH", maskHeld, 3)
        program.setSamplerTexIdUniform("uMaskN", maskNext, 4)
        program.setFloatsUniform("uSize", floatArrayOf(width.toFloat(), height.toFloat()))
        program.setFloatUniform("uTime", seconds % 97f)
        program.setFloatUniform("uGrain", look.grain)
        program.setFloatUniform("uBody", if (bodyReady) 1f else 0f)
        program.setFloatUniform("uTurn", when (turn) { 90 -> 1f; 270 -> 2f; else -> 0f })
        val body = plan.body
        program.setFloatsUniform("uMaskTexel", if (body != null) floatArrayOf(1f / body.w, 1f / body.h) else floatArrayOf(1f, 1f))
        val short = min(width, height).toFloat()
        program.setFloatUniform("uPxPerTexel", if (body != null) short / min(body.w, body.h) else 1f)
        program.setFloatUniform("uLineW", plan.outline * short)
        program.setFloatsUniform("uLineColor", plan.style.lineColor)
        program.setFloatUniform("uGlow", plan.style.glow)
        setGrade(program)

        // The circle's shape is redrawn 8 times a second for a choppy, hand-drawn feel.
        // Other people's circles follow their faces smoothly so nothing slips out;
        // your circle moves with your drawing, so it always sits on the drawn head.
        val boil = floor(seconds * 8f)
        val list = ArrayList<FaceBox>()
        plan.faces?.let { list.addAll(FaceFinder.biggestFirst(it.facesAt(presentationTimeUs))) }
        plan.myFaces?.let { list.addAll(0, it.facesAt(if (bodyReady) heldTimeUs else presentationTimeUs)) }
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
        copy?.delete()
        if (heldToonFbo != 0) GlUtil.deleteFbo(heldToonFbo)
        if (heldToonTex != 0) GlUtil.deleteTexture(heldToonTex)
        if (heldRawFbo != 0) GlUtil.deleteFbo(heldRawFbo)
        if (heldRawTex != 0) GlUtil.deleteTexture(heldRawTex)
        GLES20.glDeleteTextures(2, intArrayOf(maskHeld, maskNext), 0)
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

        /** The real frame with only the look on it (kept to fill in behind you). */
        const val COPY = """#version 100
precision highp float;
uniform sampler2D uTex;
uniform vec2 uSize;
uniform float uTick;
varying vec2 vTexSamplingCoord;
""" + GRADE_GLSL + """
void main() {
  vec2 uv = vTexSamplingCoord;
  gl_FragColor = vec4(grade(texture2D(uTex, uv).rgb, uv), 1.0);
}
"""

        const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTex;
uniform sampler2D uHeldToon;
uniform sampler2D uHeldRaw;
uniform sampler2D uMaskH;
uniform sampler2D uMaskN;
uniform vec2 uSize;
uniform float uTime;
uniform float uGrain;
uniform float uBody;
uniform float uTurn;
uniform vec2 uMaskTexel;
uniform float uPxPerTexel;
uniform float uLineW;
uniform vec3 uLineColor;
uniform float uGlow;
uniform vec4 uF0;
uniform vec4 uF1;
uniform vec4 uF2;
uniform vec4 uF3;
uniform vec4 uF4;
uniform vec4 uF5;
varying vec2 vTexSamplingCoord;
""" + GRADE_GLSL + """
const vec3 CORAL = vec3(0.851, 0.467, 0.341);
const vec3 INK = vec3(0.70, 0.33, 0.22);

// Frame position -> upright picture position (0..1, y going down), where the masks live.
vec2 dispUV(vec2 uv) {
  if (uTurn > 1.5) return vec2(1.0 - uv.y, 1.0 - uv.x);
  if (uTurn > 0.5) return vec2(uv.y, uv.x);
  return vec2(uv.x, 1.0 - uv.y);
}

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

  if (uBody > 0.5) {
    vec2 d = dispUV(uv);
    float mh = texture2D(uMaskH, d).r;
    float mn = texture2D(uMaskN, d).r;
    // How far (in screen pixels) this spot is from the edge of your held drawing; + is inside.
    float gx = texture2D(uMaskH, d + vec2(uMaskTexel.x, 0.0)).r - texture2D(uMaskH, d - vec2(uMaskTexel.x, 0.0)).r;
    float gy = texture2D(uMaskH, d + vec2(0.0, uMaskTexel.y)).r - texture2D(uMaskH, d - vec2(0.0, uMaskTexel.y)).r;
    float g = max(length(vec2(gx, gy)) * 0.5, 0.004);
    float dist = (mh - 0.5) / g * uPxPerTexel;
    float inside = clamp(dist / 1.5 + 0.5, 0.0, 1.0);
    // Near the edge, a spot that looks like the color just inside you (hair, fingers the
    // finder missed) gets drawn too. This only ever grows the drawing, never shrinks it,
    // so the real you can't peek out.
    float near = 1.0 - smoothstep(0.7 * uPxPerTexel, 1.8 * uPxPerTexel, abs(dist));
    if (near > 0.0) {
      vec2 du = vec2(uPxPerTexel) / uSize;
      float mR = texture2D(uMaskH, dispUV(uv + vec2(du.x, 0.0))).r;
      float mL = texture2D(uMaskH, dispUV(uv - vec2(du.x, 0.0))).r;
      float mU = texture2D(uMaskH, dispUV(uv + vec2(0.0, du.y))).r;
      float mD = texture2D(uMaskH, dispUV(uv - vec2(0.0, du.y))).r;
      vec2 gs = vec2(mR - mL, mU - mD);
      if (length(gs) > 0.02) {
        vec2 nrm = normalize(gs) * du * 2.5;
        vec3 c0 = texture2D(uHeldRaw, uv).rgb;
        vec3 ci = texture2D(uHeldRaw, uv + nrm).rgb;
        vec3 co = texture2D(uHeldRaw, uv - nrm).rgb;
        float di = length(c0 - ci);
        float dout = length(c0 - co);
        float byColor = clamp(0.5 + (dout - di) / (length(ci - co) + 0.04), 0.0, 1.0);
        float trust = smoothstep(0.08, 0.25, length(ci - co));
        inside = max(inside, byColor * near * trust * step(0.08, mh));
      }
    }
    // Where you are now (or are about to be) but weren't in the held drawing: show what was
    // behind you a moment ago, so the real you never peeks out of the drawing.
    float cover = smoothstep(0.10, 0.30, max(mh, mn));
    c = mix(c, texture2D(uHeldRaw, uv).rgb, cover * (1.0 - inside));
    c = mix(c, texture2D(uHeldToon, uv).rgb, inside);
    if (uLineW > 0.0) {
      float lw2 = uLineW * 0.5;
      float line = (1.0 - smoothstep(lw2 - 0.8, lw2 + 0.8, abs(dist))) * step(0.02, mh);
      c = mix(c, uLineColor, line);
      c += uLineColor * uGlow * 0.6 * exp(-abs(dist) / (uLineW * 2.5)) * step(0.02, max(mh, mn));
    }
  }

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
                // Our drawing math is made for normal (SDR) video, so HDR clips are turned into SDR here.
                val composition = Composition.Builder(EditedMediaItemSequence(edited))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()
                transformer.start(composition, output.absolutePath)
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
