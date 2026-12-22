package app.ember.camera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min

val CORAL: Int = Color.rgb(217, 119, 87)

/** The big round shutter button. */
class ShutterView(context: Context) : View(context) {
    var videoMode = false
        set(v) { field = v; invalidate() }
    var recording = false
        set(v) { field = v; invalidate() }
    private var press = 0f
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun pulse() {
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 220
            addUpdateListener { press = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        ring.strokeWidth = r * 0.09f
        canvas.drawCircle(cx, cy, r - ring.strokeWidth, ring)
        val inner = r * 0.78f * (1f - press * 0.1f)
        if (!videoMode) {
            fill.color = Color.WHITE
            canvas.drawCircle(cx, cy, inner, fill)
        } else if (!recording) {
            fill.color = CORAL
            canvas.drawCircle(cx, cy, inner, fill)
        } else {
            fill.color = CORAL
            val s = r * 0.36f
            canvas.drawRoundRect(RectF(cx - s, cy - s, cx + s, cy + s), s * 0.25f, s * 0.25f, fill)
        }
    }
}

/** Darkens the corners in the preview to match the look's vignette. */
class VignetteView(context: Context) : View(context) {
    var strength = 0f
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        if (strength <= 0f || width == 0) return
        val r = kotlin.math.hypot(width / 2f, height / 2f)
        paint.shader = RadialGradient(
            width / 2f, height / 2f, r,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb((strength * 255 * 0.9f).toInt().coerceIn(0, 255), 0, 0, 0)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}

/** Rule-of-thirds lines. */
class GridView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 255, 255); strokeWidth = 2f }
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in 1..2) {
            canvas.drawLine(w * i / 3f, 0f, w * i / 3f, h, paint)
            canvas.drawLine(0f, h * i / 3f, w, h * i / 3f, paint)
        }
    }
}

/** The little square that shows where you tapped to focus. */
class FocusView(context: Context) : View(context) {
    private var x0 = 0f
    private var y0 = 0f
    private var alphaNow = 0f
    private var scale = 1f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }

    fun show(x: Float, y: Float) {
        x0 = x; y0 = y
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900
            addUpdateListener {
                val t = it.animatedValue as Float
                scale = 1.3f - 0.3f * min(1f, t * 4f)
                alphaNow = if (t < 0.7f) 1f else (1f - (t - 0.7f) / 0.3f)
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (alphaNow <= 0f) return
        val s = resources.displayMetrics.density * 34f * scale
        paint.strokeWidth = resources.displayMetrics.density * 1.5f
        paint.alpha = (alphaNow * 255).toInt()
        canvas.drawRect(x0 - s, y0 - s, x0 + s, y0 + s, paint)
    }
}

/** Shows one frame with everyone's face ringed and numbered; tap a face to pick it. */
class PickView(
    context: Context,
    private val frame: android.graphics.Bitmap,
    private val faces: List<FaceBox>,
    private val onPick: (Int) -> Unit,
) : View(context) {
    private val dst = RectF()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = CORAL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CORAL }
    private var picked = false

    override fun onDraw(canvas: Canvas) {
        val scale = min(width.toFloat() / frame.width, height.toFloat() / frame.height)
        val w = frame.width * scale
        val h = frame.height * scale
        dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        canvas.drawBitmap(frame, null, dst, null)
        val d = resources.displayMetrics.density
        ring.strokeWidth = 3f * d
        text.textSize = 14f * d
        faces.forEachIndexed { i, f ->
            val cx = dst.left + f.cx * w
            val cy = dst.top + f.cy * h
            val r = f.r * min(w, h)
            canvas.drawCircle(cx, cy, r, ring)
            val bx = cx
            val by = cy - r - 14f * d
            canvas.drawCircle(bx, by, 12f * d, badge)
            canvas.drawText("${i + 1}", bx, by + 5f * d, text)
        }
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.action != android.view.MotionEvent.ACTION_UP || picked) return true
        val w = dst.width()
        val h = dst.height()
        var best: FaceBox? = null
        var bestD = Float.MAX_VALUE
        for (f in faces) {
            val dd = kotlin.math.hypot(event.x - (dst.left + f.cx * w), event.y - (dst.top + f.cy * h))
            if (dd < bestD) { bestD = dd; best = f }
        }
        val b = best ?: return true
        if (bestD < b.r * min(w, h) * 2.5f) {
            picked = true
            onPick(b.track)
        }
        return true
    }
}

/**
 * Screen helpers drawn over the preview: focus peaking and zebras (painted in the camera
 * picture's own orientation, then turned the same way the preview is), a histogram and a level.
 */
class AssistView(context: Context) : View(context) {
    var texture: android.view.TextureView? = null
    var overlay: android.graphics.Bitmap? = null
    var histogram: IntArray? = null
    var levelOn = false
    /** How far down from the top of the preview the histogram sits, in pixels. */
    var histTop = 0f
    /** Which way the horizon runs across the screen, in degrees, or NaN when the phone faces up or down. */
    var roll = Float.NaN
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val histFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 255, 255, 255) }
    private val histBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 0, 0, 0) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val dst = RectF()
    private val m = android.graphics.Matrix()

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val tv = texture
        val ov = overlay
        if (tv != null && ov != null && tv.width > 0) {
            // TextureView draws its picture stretched to its size, then applies its transform.
            canvas.save()
            var x = 0f
            var y = 0f
            var v: View? = tv
            while (v != null && v !== this.parent) {
                x += v.left; y += v.top
                v = v.parent as? View
            }
            canvas.translate(x - left, y - top)
            tv.getTransform(m)
            canvas.concat(m)
            dst.set(0f, 0f, tv.width.toFloat(), tv.height.toFloat())
            canvas.drawBitmap(ov, null, dst, bmpPaint)
            canvas.restore()
        }
        histogram?.let { h ->
            val w = 112f * d
            val hh = 50f * d
            val x0 = 12f * d
            val y0 = histTop + 10f * d
            canvas.drawRoundRect(x0 - 4 * d, y0 - 4 * d, x0 + w + 4 * d, y0 + hh + 4 * d, 8 * d, 8 * d, histBg)
            val max = (h.maxOrNull() ?: 1).coerceAtLeast(1)
            val bw = w / h.size
            for (i in h.indices) {
                val v = (h[i].toFloat() / max).coerceAtMost(1f) * hh
                histFill.color = if ((i == 0 || i == h.size - 1) && h[i] > max * 0.15f) CORAL else Color.argb(200, 255, 255, 255)
                canvas.drawRect(x0 + i * bw, y0 + hh - v, x0 + (i + 1) * bw, y0 + hh, histFill)
            }
        }
        if (levelOn && !roll.isNaN()) {
            val cx = width / 2f
            val cy = height / 2f
            val len = min(width, height) * 0.22f
            val straight = Math.round(roll / 90f) * 90f
            val ok = kotlin.math.abs(roll - straight) < 1f
            line.color = if (ok) CORAL else Color.argb(220, 255, 255, 255)
            line.strokeWidth = 2f * d
            // Short fixed ticks show where straight is; the long line follows the real horizon.
            canvas.save()
            canvas.rotate(straight, cx, cy)
            canvas.drawLine(cx - len - 18 * d, cy, cx - len - 6 * d, cy, line)
            canvas.drawLine(cx + len + 6 * d, cy, cx + len + 18 * d, cy, line)
            canvas.restore()
            canvas.save()
            canvas.rotate(roll, cx, cy)
            canvas.drawLine(cx - len, cy, cx + len, cy, line)
            canvas.restore()
        }
    }
}

/** Works out peaking, zebras and the histogram from a small copy of the preview. */
object Assist {
    class Result(val overlay: android.graphics.Bitmap?, val histogram: IntArray?)

    fun analyze(src: android.graphics.Bitmap, peaking: Boolean, zebras: Boolean, histo: Boolean, phase: Int, reuse: android.graphics.Bitmap?): Result {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val lum = IntArray(w * h)
        val hist = if (histo) IntArray(64) else null
        for (i in px.indices) {
            val c = px[i]
            val l = (((c shr 16) and 0xFF) * 54 + ((c shr 8) and 0xFF) * 183 + (c and 0xFF) * 19) shr 8
            lum[i] = l
            hist?.let { it[l shr 2]++ }
        }
        var overlay: android.graphics.Bitmap? = null
        if (peaking || zebras) {
            val out = IntArray(w * h)
            if (peaking) {
                // Strong edges only: the threshold follows how much detail the scene has.
                val mags = IntArray(w * h)
                var sum = 0L
                var count = 0
                for (y in 1 until h - 1) for (x in 1 until w - 1) {
                    val i = y * w + x
                    val gx = lum[i - w + 1] + 2 * lum[i + 1] + lum[i + w + 1] - lum[i - w - 1] - 2 * lum[i - 1] - lum[i + w - 1]
                    val gy = lum[i + w - 1] + 2 * lum[i + w] + lum[i + w + 1] - lum[i - w - 1] - 2 * lum[i - w] - lum[i - w + 1]
                    val g = kotlin.math.abs(gx) + kotlin.math.abs(gy)
                    mags[i] = g
                    sum += g; count++
                }
                val mean = if (count > 0) sum / count else 0
                val line = maxOf(140L, mean * 5).toInt()
                for (i in mags.indices) if (mags[i] > line) out[i] = Color.argb(230, 255, 60, 60)
            }
            if (zebras) {
                for (y in 0 until h) for (x in 0 until w) {
                    val i = y * w + x
                    if (lum[i] >= 247 && ((x + y + phase) / 3) % 2 == 0) out[i] = Color.argb(170, 255, 255, 255)
                }
            }
            val bmp = reuse?.takeIf { it.width == w && it.height == h } ?: android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            bmp.setPixels(out, 0, w, 0, 0, w, h)
            overlay = bmp
        }
        return Result(overlay, hist)
    }
}
