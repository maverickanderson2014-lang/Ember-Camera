package app.ember.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import com.google.mlkit.vision.common.InputImage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object PhotoLook {

    /** Grades every pixel, using all the phone's cores, a band of rows at a time (so big photos fit in memory). */
    suspend fun grade(bmp: Bitmap, look: Look) = withContext(Dispatchers.Default) {
        val w = bmp.width
        val h = bmp.height
        val band = max(1, (4_000_000 / w))
        val parts = 8
        var y0 = 0
        while (y0 < h) {
            val rows = min(band, h - y0)
            val px = IntArray(w * rows)
            bmp.getPixels(px, 0, w, 0, y0, w, rows)
            coroutineScope {
                (0 until parts).map { p ->
                    async {
                        val r0 = rows * p / parts
                        val r1 = rows * (p + 1) / parts
                        for (r in r0 until r1) {
                            val y = y0 + r
                            val v = y.toFloat() / h
                            val row = r * w
                            for (x in 0 until w) {
                                px[row + x] = look.gradePixel(px[row + x], x.toFloat() / w, v, noise(x, y))
                            }
                        }
                    }
                }.awaitAll()
            }
            bmp.setPixels(px, 0, w, 0, y0, w, rows)
            y0 += rows
        }
    }

    private fun noise(x: Int, y: Int): Float {
        var n = x * 374761393 + y * 668265263
        n = (n xor (n ushr 13)) * 1274126177
        return ((n xor (n ushr 16)) and 0xFFFF) / 65535f
    }

    /** Finds faces in a photo and covers each one with a drawn coral circle. Returns how many. */
    suspend fun hideFaces(bmp: Bitmap): Int {
        val scale = min(1f, 1600f / max(bmp.width, bmp.height))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val detector = FaceFinder.detector()
        val faces = try {
            detector.process(InputImage.fromBitmap(small, 0)).await()
        } finally {
            detector.close()
        }
        val boxes = faces.map { FaceFinder.toBox(it.boundingBox, small.width, small.height, -1) }
        if (small !== bmp) small.recycle()
        val canvas = Canvas(bmp)
        val seedBase = (System.currentTimeMillis() % 1000).toFloat()
        boxes.forEachIndexed { i, f ->
            CircleDrawer.draw(canvas, f.cx * bmp.width, f.cy * bmp.height, f.r * min(bmp.width, bmp.height), seedBase + i * 7.31f)
        }
        return boxes.size
    }
}

/** The same hand-drawn coral circle as the video shader, drawn with Canvas. */
object CircleDrawer {
    private val CORAL = Color.rgb(217, 119, 87)
    private val INK = Color.rgb(179, 84, 56)

    private fun h1(n: Float): Float {
        val v = sin(n.toDouble()) * 43758.5453
        return (v - floor(v)).toFloat()
    }

    private fun radiusAt(a: Float, base: Float, s: Float): Float {
        val wob = 1f +
            0.045f * sin(2f * a + 6.283f * h1(s + 1f)) +
            0.030f * sin(3f * a + 6.283f * h1(s + 2f)) +
            0.015f * sin(7f * a + 6.283f * h1(s + 3f))
        return base * wob
    }

    fun draw(canvas: Canvas, cx: Float, cy: Float, r: Float, seed: Float) {
        val s = seed % 89f
        val steps = 180
        val path = Path()
        for (i in 0..steps) {
            val a = (i.toFloat() / steps) * 2f * PI.toFloat()
            val rr = radiusAt(a, r, s)
            val x = cx + rr * cos(a)
            val y = cy + rr * sin(a)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CORAL; style = Paint.Style.FILL }
        canvas.drawPath(path, fill)

        // Pencil hatching inside the circle.
        canvas.save()
        canvas.clipPath(path)
        val hatch = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(28, 120, 50, 30)
            strokeWidth = max(2f, r * 0.03f)
        }
        val ang = 0.7f + h1(s + 4f)
        val gap = max(r * 0.09f, 4f)
        canvas.rotate(Math.toDegrees(ang.toDouble()).toFloat(), cx, cy)
        var off = -r * 1.5f
        while (off < r * 1.5f) {
            canvas.drawLine(cx + off, cy - r * 1.5f, cx + off, cy + r * 1.5f, hatch)
            off += gap
        }
        canvas.restore()

        // Outline that thickens and thins.
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
        }
        for (i in 0 until steps) {
            val a0 = (i.toFloat() / steps) * 2f * PI.toFloat()
            val a1 = ((i + 1).toFloat() / steps) * 2f * PI.toFloat()
            ink.strokeWidth = r * (0.045f + 0.03f * sin(a0 + 6.283f * h1(s + 5f)))
            val r0 = radiusAt(a0, r, s)
            val r1 = radiusAt(a1, r, s)
            canvas.drawLine(cx + r0 * cos(a0), cy + r0 * sin(a0), cx + r1 * cos(a1), cy + r1 * sin(a1), ink)
        }

        // Loose overshooting second stroke.
        val loose = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CORAL; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
        }
        val start = 6.283f * h1(s + 6f)
        val arc = 1.6f
        val n = 60
        for (i in 0 until n) {
            val t0 = i.toFloat() / n
            val t1 = (i + 1).toFloat() / n
            val taper = sin(PI.toFloat() * (t0 + t1) * 0.5f)
            loose.strokeWidth = max(1f, r * 0.05f * abs(taper))
            val a0 = start + arc * t0
            val a1 = start + arc * t1
            val r0 = radiusAt(a0, r, s) * (1.07f + 0.03f * t0)
            val r1 = radiusAt(a1, r, s) * (1.07f + 0.03f * t1)
            canvas.drawLine(cx + r0 * cos(a0), cy + r0 * sin(a0), cx + r1 * cos(a1), cy + r1 * sin(a1), loose)
        }
    }
}
