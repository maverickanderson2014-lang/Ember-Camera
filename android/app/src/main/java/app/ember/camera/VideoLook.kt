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
import kotlin.math.floor
import kotlin.math.min

/** Bakes the look, grain and the drawn face circles into every frame of a video. */
@UnstableApi
class LookEffect(
    private val look: Look,
    private val faces: FaceTimeline?,
    private val rotation: Int,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        LookShaderProgram(look, faces, rotation, useHdr)
}

@UnstableApi
class LookShaderProgram(
    private val look: Look,
    private val faces: FaceTimeline?,
    private val rotation: Int,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, 1) {

    private val program = GlProgram(VERTEX, FRAGMENT)
    private var width = 1
    private var height = 1
    private var turn = 0

    init {
        program.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        val tl = faces
        turn = if (tl != null && tl.displayW != tl.displayH &&
            (inputWidth > inputHeight) != (tl.displayW > tl.displayH)
        ) {
            if (rotation == 270) 270 else 90
        } else 0
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        program.use()
        program.setSamplerTexIdUniform("uTex", inputTexId, 0)
        program.setFloatsUniform("uSize", floatArrayOf(width.toFloat(), height.toFloat()))
        val seconds = presentationTimeUs / 1_000_000f
        program.setFloatUniform("uTime", seconds % 97f)
        program.setFloatUniform("uExposure", look.exposure)
        program.setFloatUniform("uWarmth", look.warmth)
        program.setFloatUniform("uContrast", look.contrast)
        program.setFloatUniform("uSat", look.saturation)
        program.setFloatUniform("uLift", look.blackLift)
        program.setFloatUniform("uWhite", look.whiteLevel)
        program.setFloatUniform("uVig", look.vignette)
        program.setFloatUniform("uGrain", look.grain)
        program.setFloatsUniform("uShadow", look.shadowTint)
        program.setFloatsUniform("uHigh", look.highlightTint)

        // The circle's shape is redrawn 8 times a second for a choppy, hand-drawn feel,
        // while its position follows the face smoothly so nothing slips out.
        val boil = floor(seconds * 8f)
        val list = faces?.let { FaceFinder.biggestFirst(it.facesAt(presentationTimeUs)) } ?: emptyList()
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

        const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTex;
uniform vec2 uSize;
uniform float uTime;
uniform float uExposure;
uniform float uWarmth;
uniform float uContrast;
uniform float uSat;
uniform float uLift;
uniform float uWhite;
uniform float uVig;
uniform float uGrain;
uniform vec3 uShadow;
uniform vec3 uHigh;
uniform vec4 uF0;
uniform vec4 uF1;
uniform vec4 uF2;
uniform vec4 uF3;
uniform vec4 uF4;
uniform vec4 uF5;
varying vec2 vTexSamplingCoord;

const vec3 CORAL = vec3(0.851, 0.467, 0.341);
const vec3 INK = vec3(0.70, 0.33, 0.22);

float h1(float n) { return fract(sin(n) * 43758.5453); }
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
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  c = mix(vec3(l), c, uSat);
  float sw = 1.0 - smoothstep(0.0, 0.6, l);
  float hw = smoothstep(0.4, 1.0, l);
  c += uShadow * sw + uHigh * hw;
  c = uLift + clamp(c, 0.0, 1.0) * (uWhite - uLift);
  float d = length((uv - 0.5) * 1.41421);
  c *= 1.0 - uVig * smoothstep(0.45, 1.0, d);
  return c;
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
  // Solid fill with light pencil hatching, so the face is fully hidden.
  float fillA = 1.0 - smoothstep(R - aa, R + aa, r);
  float ang = 0.7 + h1(s + 4.0);
  float hc = dot(px, vec2(cos(ang), sin(ang))) / max(f.z * 0.09, 2.0);
  float hatch = 0.93 + 0.07 * smoothstep(0.32, 0.5, abs(fract(hc) - 0.5));
  col = mix(col, CORAL * hatch, fillA);
  // Darker drawn outline that gets thicker and thinner.
  float w = f.z * (0.045 + 0.03 * sin(a + 6.283 * h1(s + 5.0)));
  float edge = 1.0 - smoothstep(w * 0.5 - aa, w * 0.5 + aa, abs(r - R));
  col = mix(col, INK, edge);
  // A loose second stroke that overshoots, like a quick pen circle.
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

/** Runs the look + face circles over a recorded video and writes a new file. */
@UnstableApi
object VideoProcessor {

    fun process(
        context: Context,
        input: File,
        output: File,
        look: Look,
        faces: FaceTimeline?,
        rotation: Int,
        bitrate: Int,
        onProgress: (Int) -> Unit,
        onDone: (Throwable?) -> Unit,
    ) {
        val main = Handler(Looper.getMainLooper())
        main.post {
            try {
                val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                    .setEffects(Effects(emptyList(), listOf(LookEffect(look, faces, rotation))))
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
