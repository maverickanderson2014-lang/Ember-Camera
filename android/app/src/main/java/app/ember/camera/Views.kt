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
