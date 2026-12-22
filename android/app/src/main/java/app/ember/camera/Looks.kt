package app.ember.camera

import android.graphics.ColorMatrix
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A "look" is a color grade. The same numbers drive three places:
 * the live preview (a color matrix), photos (per-pixel math below)
 * and videos (the GL shader in LookShaderProgram), so all three match.
 */
class Look(
    val name: String,
    val exposure: Float = 1f,
    val warmth: Float = 0f,        // -1 cool .. +1 warm
    val contrast: Float = 0f,      // 0 flat .. 1 strong S-curve
    val saturation: Float = 1f,
    val shadowTint: FloatArray = floatArrayOf(0f, 0f, 0f),
    val highlightTint: FloatArray = floatArrayOf(0f, 0f, 0f),
    val blackLift: Float = 0f,     // raises blacks (film look)
    val whiteLevel: Float = 1f,    // softens highlights
    val vignette: Float = 0f,
    val grain: Float = 0f,
) {
    val isClean: Boolean
        get() = exposure == 1f && warmth == 0f && contrast == 0f && saturation == 1f &&
            shadowTint.all { it == 0f } && highlightTint.all { it == 0f } &&
            blackLift == 0f && whiteLevel == 1f && vignette == 0f && grain == 0f

    /** Grade one ARGB pixel. u, v are 0..1 position in the frame, noise is 0..1. */
    fun gradePixel(argb: Int, u: Float, v: Float, noise: Float): Int {
        var r = ((argb shr 16) and 0xFF) / 255f
        var g = ((argb shr 8) and 0xFF) / 255f
        var b = (argb and 0xFF) / 255f
        r *= exposure * (1f + warmth * 0.08f)
        g *= exposure
        b *= exposure * (1f - warmth * 0.08f)
        r = clamp01(r); g = clamp01(g); b = clamp01(b)
        r += (r * r * (3f - 2f * r) - r) * contrast
        g += (g * g * (3f - 2f * g) - g) * contrast
        b += (b * b * (3f - 2f * b) - b) * contrast
        val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
        r = l + (r - l) * saturation
        g = l + (g - l) * saturation
        b = l + (b - l) * saturation
        val sw = 1f - smooth(0f, 0.6f, l)
        val hw = smooth(0.4f, 1f, l)
        r += shadowTint[0] * sw + highlightTint[0] * hw
        g += shadowTint[1] * sw + highlightTint[1] * hw
        b += shadowTint[2] * sw + highlightTint[2] * hw
        val span = whiteLevel - blackLift
        r = blackLift + clamp01(r) * span
        g = blackLift + clamp01(g) * span
        b = blackLift + clamp01(b) * span
        if (vignette > 0f) {
            val dx = (u - 0.5f) * 1.41421f
            val dy = (v - 0.5f) * 1.41421f
            val k = 1f - vignette * smooth(0.45f, 1f, sqrt(dx * dx + dy * dy))
            r *= k; g *= k; b *= k
        }
        if (grain > 0f) {
            val n = (noise - 0.5f) * grain
            r += n; g += n; b += n
        }
        return (0xFF shl 24) or (to255(r) shl 16) or (to255(g) shl 8) or to255(b)
    }

    /** A close match of the grade for the live preview. */
    fun previewMatrix(): ColorMatrix {
        val m = ColorMatrix()
        m.setScale(exposure * (1f + warmth * 0.08f), exposure, exposure * (1f - warmth * 0.08f), 1f)
        val k = 1f + contrast * 0.45f
        val off = 127.5f * (1f - k)
        m.postConcat(ColorMatrix(floatArrayOf(
            k, 0f, 0f, 0f, off,
            0f, k, 0f, 0f, off,
            0f, 0f, k, 0f, off,
            0f, 0f, 0f, 1f, 0f)))
        m.postConcat(ColorMatrix().apply { setSaturation(saturation) })
        val tr = (shadowTint[0] + highlightTint[0]) * 0.5f * 255f
        val tg = (shadowTint[1] + highlightTint[1]) * 0.5f * 255f
        val tb = (shadowTint[2] + highlightTint[2]) * 0.5f * 255f
        m.postConcat(ColorMatrix(floatArrayOf(
            1f, 0f, 0f, 0f, tr,
            0f, 1f, 0f, 0f, tg,
            0f, 0f, 1f, 0f, tb,
            0f, 0f, 0f, 1f, 0f)))
        val s = whiteLevel - blackLift
        val o = blackLift * 255f
        m.postConcat(ColorMatrix(floatArrayOf(
            s, 0f, 0f, 0f, o,
            0f, s, 0f, 0f, o,
            0f, 0f, s, 0f, o,
            0f, 0f, 0f, 1f, 0f)))
        return m
    }

    private fun clamp01(x: Float) = min(1f, max(0f, x))
    private fun to255(x: Float) = (clamp01(x) * 255f + 0.5f).toInt()
    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = clamp01((x - e0) / (e1 - e0))
        return t * t * (3f - 2f * t)
    }
}

object Looks {
    val all = listOf(
        // Matched to the sample video: soft contrast, lifted blacks,
        // blue-green shadows, warm skin, a little less color, gentle vignette, fine grain.
        Look(
            "CINEMATIC", warmth = 0.12f, contrast = 0.35f, saturation = 0.84f,
            shadowTint = floatArrayOf(-0.035f, 0.012f, 0.04f),
            highlightTint = floatArrayOf(0.035f, 0.012f, -0.025f),
            blackLift = 0.045f, whiteLevel = 0.965f, vignette = 0.28f, grain = 0.022f,
        ),
        // No grade at all: the cleanest, highest quality straight from the sensor.
        Look("NATURAL"),
        Look(
            "GOLDEN", warmth = 0.45f, contrast = 0.28f, saturation = 0.95f,
            shadowTint = floatArrayOf(0.01f, -0.005f, -0.02f),
            highlightTint = floatArrayOf(0.05f, 0.02f, -0.04f),
            blackLift = 0.03f, whiteLevel = 0.97f, vignette = 0.22f, grain = 0.018f,
        ),
        Look(
            "BLUE HOUR", warmth = -0.35f, contrast = 0.3f, saturation = 0.8f,
            shadowTint = floatArrayOf(-0.03f, 0f, 0.05f),
            highlightTint = floatArrayOf(0f, 0.01f, 0.02f),
            blackLift = 0.04f, whiteLevel = 0.96f, vignette = 0.3f, grain = 0.02f,
        ),
        Look(
            "MONO", contrast = 0.45f, saturation = 0f,
            blackLift = 0.035f, whiteLevel = 0.97f, vignette = 0.32f, grain = 0.035f,
        ),
    )
}
