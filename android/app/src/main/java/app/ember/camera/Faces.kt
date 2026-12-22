package app.ember.camera

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One face, in the upright picture. cx and cy are 0..1 across and down.
 * r is the circle size as a share of the picture's shorter side.
 * track stays the same number while it is the same person.
 */
data class FaceBox(val cx: Float, val cy: Float, val r: Float, val id: Int, val track: Int = -1)

data class FaceSample(val timeUs: Long, val faces: List<FaceBox>)

/** Where every face is over the length of a video, so a circle can follow it. */
class FaceTimeline(val samples: List<FaceSample>, val displayW: Int, val displayH: Int) {

    val hasFaces: Boolean get() = samples.any { it.faces.isNotEmpty() }

    fun onlyTrack(track: Int) = FaceTimeline(
        samples.map { s -> FaceSample(s.timeUs, s.faces.filter { it.track == track }) }, displayW, displayH
    )

    fun facesAt(timeUs: Long): List<FaceBox> {
        if (samples.isEmpty()) return emptyList()
        var lo = 0
        var hi = samples.size - 1
        if (timeUs <= samples[0].timeUs) return samples[0].faces
        if (timeUs >= samples[hi].timeUs) return samples[hi].faces
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (samples[mid].timeUs <= timeUs) lo = mid else hi = mid
        }
        val a = samples[lo]
        val b = samples[hi]
        val span = (b.timeUs - a.timeUs).coerceAtLeast(1)
        val t = ((timeUs - a.timeUs).toFloat() / span).coerceIn(0f, 1f)

        val out = ArrayList<FaceBox>()
        val usedB = HashSet<Int>()
        for (fa in a.faces) {
            val j = match(fa, b.faces, usedB)
            if (j >= 0) {
                usedB.add(j)
                val fb = b.faces[j]
                out.add(FaceBox(lerp(fa.cx, fb.cx, t), lerp(fa.cy, fb.cy, t), lerp(fa.r, fb.r, t), fa.id, fa.track))
            } else {
                out.add(fa) // face about to vanish: keep it covered until the next look
            }
        }
        // Faces that appear in the next sample: cover them a little early, never late.
        b.faces.forEachIndexed { j, fb -> if (j !in usedB) out.add(fb) }
        // A face missed for one sample: keep the one before it covered too.
        if (lo > 0) {
            val prev = samples[lo - 1]
            for (fp in prev.faces) {
                if (match(fp, a.faces, HashSet()) < 0 && match(fp, b.faces, HashSet()) < 0) out.add(fp)
            }
        }
        return out
    }

    private fun match(f: FaceBox, list: List<FaceBox>, used: Set<Int>): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        for ((i, g) in list.withIndex()) {
            if (i in used) continue
            if (f.track >= 0 && f.track == g.track) return i
            if (f.id >= 0 && f.id == g.id) return i
            val d = hypot(f.cx - g.cx, f.cy - g.cy)
            if (d < bestD && d < max(0.22f, f.r * 1.5f)) { bestD = d; best = i }
        }
        return best
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}

/** Everything one pass through a video found. */
class ScanResult(
    val timeline: FaceTimeline,
    val people: MaskStore?,   // per tick: blob numbers + how sure, where any person is
    val displayW: Int,
    val displayH: Int,
    val usedFullBody: Boolean,
)

/** Turns a decoded video picture (YUV, 8 or 10 bit) into a small upright color picture. */
object Yuv {
    private const val P010 = 54 // ImageFormat.YCBCR_P010

    fun toUpright(image: Image, rotation: Int, outW: Int, outH: Int, out: IntArray) {
        val crop = image.cropRect
        val rw = crop.width()
        val rh = crop.height()
        val sideways = rotation == 90 || rotation == 270
        val uw = if (sideways) rh else rw
        val uh = if (sideways) rw else rh
        val hi = if (image.format == P010) 1 else 0
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        val yB = yP.buffer
        val uB = uP.buffer
        val vB = vP.buffer
        val yRow = yP.rowStride
        val yPix = yP.pixelStride
        val uRow = uP.rowStride
        val uPix = uP.pixelStride
        val vRow = vP.rowStride
        val vPix = vP.pixelStride
        val yLim = yB.limit() - 1
        val uLim = uB.limit() - 1
        val vLim = vB.limit() - 1
        for (oy in 0 until outH) {
            val uy = min(uh - 1, ((oy + 0.5f) * uh / outH).toInt())
            for (ox in 0 until outW) {
                val ux = min(uw - 1, ((ox + 0.5f) * uw / outW).toInt())
                val packed = MaskMath.uprightToRaw(rotation, ux, uy, rw, rh)
                val rx = (packed shr 32).toInt() + crop.left
                val ry = packed.toInt() + crop.top
                val yv = (yB.get(min(yLim, ry * yRow + rx * yPix + hi)).toInt() and 0xFF) - 16
                val cu = (uB.get(min(uLim, (ry / 2) * uRow + (rx / 2) * uPix + hi)).toInt() and 0xFF) - 128
                val cv = (vB.get(min(vLim, (ry / 2) * vRow + (rx / 2) * vPix + hi)).toInt() and 0xFF) - 128
                val c = 298 * yv + 128
                val r = clamp((c + 459 * cv) shr 8)
                val g = clamp((c - 55 * cu - 136 * cv) shr 8)
                val b = clamp((c + 541 * cu) shr 8)
                out[oy * outW + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v
}

object FaceFinder {

    /** How often faces are checked when only the face circle is wanted. */
    const val FACE_TICKS = 12

    fun detector(): FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.04f)
            .enableTracking()
            .build()
    )

    private fun selfieSegmenter(): Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
    )

    /** Google's full-body "subject" finder: finds each person (head to feet) separately. */
    fun subjectSegmenter(): SubjectSegmenter = SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder()
            .enableMultipleSubjects(
                SubjectSegmenterOptions.SubjectResultOptions.Builder().enableConfidenceMask().build()
            )
            .build()
    )

    /** Turns a detected face into a circle that covers the whole head. */
    fun toBox(bounds: Rect, imgW: Int, imgH: Int, id: Int): FaceBox {
        val bw = bounds.width().toFloat()
        val bh = bounds.height().toFloat()
        val cx = bounds.exactCenterX() / imgW
        val cy = (bounds.exactCenterY() - bh * 0.08f) / imgH
        val r = max(bw, bh) * 0.5f * 1.45f / min(imgW, imgH)
        return FaceBox(cx, cy, r, id)
    }

    fun readRotation(path: String): Int {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) { 0 } finally { mmr.release() }
    }

    /** Mask size: 320 spots on the short side, the long side to match the video. */
    fun gridSize(dispW: Int, dispH: Int): Pair<Int, Int> {
        val short = 320
        return if (dispW <= dispH) short to (short * dispH.toFloat() / dispW).roundToInt().coerceIn(short, 760)
        else (short * dispW.toFloat() / dispH).roundToInt().coerceIn(short, 760) to short
    }

    /** Picture size used for finding faces and bodies (big enough for small faces far away). */
    private fun workSize(dispW: Int, dispH: Int): Pair<Int, Int> {
        val short = 720
        val s = short.toFloat() / min(dispW, dispH)
        if (s >= 1f) return dispW to dispH
        return (dispW * s).roundToInt() to (dispH * s).roundToInt()
    }

    /** Looks at one upright picture: notes faces, and (for 2D ME) where each person is. */
    private class Analyzer(
        wantPeople: Boolean,
        private var fullBody: Boolean,
        private val gw: Int,
        private val gh: Int,
        workDir: File,
    ) {
        val detector = detector()
        var selfie: Segmenter? = null
        var subject: SubjectSegmenter? = if (wantPeople && fullBody) try { subjectSegmenter() } catch (e: Throwable) { null } else null
        val people = if (wantPeople) MaskStore(File(workDir, "people_${System.nanoTime()}.bin"), gw, gh, 2) else null
        val samples = ArrayList<FaceSample>()
        private val plane = ByteArray(gw * gh * 2)
        private val conf = ByteArray(gw * gh)
        private val labels = ByteArray(gw * gh)
        var usedFullBody = false
            private set
        private var emptyWithFaces = 0

        init { if (subject == null) this.fullBody = false }

        fun analyze(bmp: Bitmap, tick: Int, timeUs: Long) {
            val input = InputImage.fromBitmap(bmp, 0)
            val faces: List<Face> = Tasks.await(detector.process(input))
            samples.add(FaceSample(timeUs, faces.map { toBox(it.boundingBox, bmp.width, bmp.height, it.trackingId ?: -1) }))
            val store = people ?: return
            java.util.Arrays.fill(plane, 0)
            var done = false
            val sub = subject
            if (fullBody && sub != null) {
                try {
                    val result = Tasks.await(sub.process(input))
                    if (result.subjects.isNotEmpty() || faces.isEmpty()) {
                        subjectsToGrid(result.subjects, bmp.width, bmp.height)
                        if (result.subjects.isNotEmpty()) usedFullBody = true
                        done = true
                        emptyWithFaces = 0
                    } else if (++emptyWithFaces >= 3 && !usedFullBody) {
                        // A face but never a body: the model is probably still downloading.
                        fullBody = false
                    }
                } catch (e: Exception) {
                    // Model not downloaded yet, or it failed: use the fast finder for the rest of this video.
                    fullBody = false
                }
            }
            if (!done) {
                val seg = selfie ?: selfieSegmenter().also { selfie = it }
                val mask = Tasks.await(seg.process(input))
                selfieToGrid(mask)
            }
            store.put(tick, plane)
        }

        private fun subjectsToGrid(subjects: List<com.google.mlkit.vision.segmentation.subject.Subject>, bw: Int, bh: Int) {
            val n = gw * gh
            val minArea = n / 1500
            var label = 0
            for (s in subjects.sortedByDescending { it.width * it.height }) {
                val fb = s.confidenceMask ?: continue
                val sx = s.startX
                val sy = s.startY
                val sw = s.width
                val sh = s.height
                if (sw <= 0 || sh <= 0) continue
                if (label >= 254) break
                label++
                val gx0 = max(0, (sx.toFloat() * gw / bw).toInt())
                val gx1 = min(gw - 1, ((sx + sw).toFloat() * gw / bw).toInt())
                val gy0 = max(0, (sy.toFloat() * gh / bh).toInt())
                val gy1 = min(gh - 1, ((sy + sh).toFloat() * gh / bh).toInt())
                var count = 0
                for (gy in gy0..gy1) {
                    val my = ((gy + 0.5f) * bh / gh - sy).toInt().coerceIn(0, sh - 1)
                    for (gx in gx0..gx1) {
                        val mx = ((gx + 0.5f) * bw / gw - sx).toInt().coerceIn(0, sw - 1)
                        val idx = my * sw + mx
                        if (idx >= fb.limit()) continue
                        val c = (fb.get(idx) * 255f).toInt().coerceIn(0, 255)
                        if (c < 40) continue
                        val i = gy * gw + gx
                        if (c > (plane[n + i].toInt() and 0xFF)) {
                            plane[n + i] = c.toByte()
                            plane[i] = label.toByte()
                            if (c >= 128) count++
                        }
                    }
                }
                if (count < minArea) {
                    // Too small to be a person: forget it.
                    for (i in 0 until n) if ((plane[i].toInt() and 0xFF) == label) { plane[i] = 0; plane[n + i] = 0 }
                    label--
                }
            }
        }

        private fun selfieToGrid(mask: SegmentationMask) {
            val buf = mask.buffer
            buf.rewind()
            val fb = buf.asFloatBuffer()
            val mw = mask.width
            val mh = mask.height
            for (y in 0 until gh) {
                val my = min(mh - 1f, (y + 0.5f) * mh / gh).toInt()
                for (x in 0 until gw) {
                    val mx = min(mw - 1f, (x + 0.5f) * mw / gw).toInt()
                    conf[y * gw + x] = (fb.get(my * mw + mx) * 255f).toInt().coerceIn(0, 255).toByte()
                }
            }
            val n = gw * gh
            MaskMath.label(conf, gw, gh, labels, n / 1500)
            System.arraycopy(labels, 0, plane, 0, n)
            System.arraycopy(conf, 0, plane, n, n)
        }

        fun close(ok: Boolean) {
            detector.close()
            selfie?.close()
            subject?.close()
            if (!ok) people?.delete()
        }
    }

    /**
     * Looks through the whole video and notes where faces are, ticksPerSecond times a second.
     * With wantPeople it also notes where people's bodies are, for the 2D ME look.
     */
    fun scanVideo(
        path: String,
        wantPeople: Boolean,
        fullBody: Boolean,
        ticksPerSecond: Int,
        workDir: File,
        onProgress: (Float) -> Unit,
    ): ScanResult {
        return try {
            scanWithDecoder(path, wantPeople, fullBody, ticksPerSecond, workDir, onProgress)
        } catch (e: Exception) {
            scanWithRetriever(path, wantPeople, fullBody, ticksPerSecond, workDir, onProgress)
        }
    }

    private fun scanWithDecoder(
        path: String, wantPeople: Boolean, fullBody: Boolean, tps: Int, workDir: File, onProgress: (Float) -> Unit,
    ): ScanResult {
        val rotation = readRotation(path)
        val extractor = MediaExtractor()
        extractor.setDataSource(path)
        var track = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) { track = i; break }
        }
        require(track >= 0) { "no video" }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val rawW = format.getInteger(MediaFormat.KEY_WIDTH)
        val rawH = format.getInteger(MediaFormat.KEY_HEIGHT)
        val sideways = rotation == 90 || rotation == 270
        val dispW = if (sideways) rawH else rawW
        val dispH = if (sideways) rawW else rawH
        val (gw, gh) = gridSize(dispW, dispH)
        val (ww, wh) = workSize(dispW, dispH)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)

        val codec = MediaCodec.createDecoderByType(mime)
        val an = Analyzer(wantPeople, fullBody, gw, gh, workDir)
        val pixels = IntArray(ww * wh)
        val bmp = Bitmap.createBitmap(ww, wh, Bitmap.Config.ARGB_8888)
        var ok = false
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var nextTick = 0L
            var gotImage = false
            var idle = 0
            while (true) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    idle = 0
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val tick = (info.presentationTimeUs * tps / 1_000_000L)
                    if (info.size > 0 && tick >= nextTick) {
                        val image = codec.getOutputImage(outIdx)
                        if (image != null) {
                            gotImage = true
                            Yuv.toUpright(image, rotation, ww, wh, pixels)
                            image.close()
                            bmp.setPixels(pixels, 0, ww, 0, 0, ww, wh)
                            an.analyze(bmp, tick.toInt(), info.presentationTimeUs)
                        }
                        nextTick = tick + 1
                        if (durationUs > 0) onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (eos) break
                } else if (inputDone && ++idle > 300) break
            }
            if (!gotImage) throw IllegalStateException("decoder gave no pictures")
            ok = true
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
            an.close(ok)
            bmp.recycle()
        }
        return ScanResult(FaceTimeline(an.samples, dispW, dispH), an.people, dispW, dispH, an.usedFullBody)
    }

    /** Slower backup: grab pictures one by one. */
    private fun scanWithRetriever(
        path: String, wantPeople: Boolean, fullBody: Boolean, tps: Int, workDir: File, onProgress: (Float) -> Unit,
    ): ScanResult {
        val mmr = MediaMetadataRetriever()
        var an: Analyzer? = null
        var dispW = 1
        var dispH = 1
        var ok = false
        try {
            mmr.setDataSource(path)
            val durationUs = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
            var tick = 0
            while (tick.toLong() * 1_000_000L / tps <= durationUs) {
                val t = tick.toLong() * 1_000_000L / tps
                val frame: Bitmap? = mmr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 1280)
                if (frame != null) {
                    dispW = frame.width; dispH = frame.height
                    val a = an ?: gridSize(dispW, dispH).let { (gw, gh) -> Analyzer(wantPeople, fullBody, gw, gh, workDir) }
                    an = a
                    val (ww, wh) = workSize(frame.width, frame.height)
                    val work = if (ww != frame.width) Bitmap.createScaledBitmap(frame, ww, wh, true) else frame
                    a.analyze(work, tick, t)
                    if (work !== frame) work.recycle()
                    frame.recycle()
                }
                if (durationUs > 0) onProgress(t.toFloat() / durationUs)
                tick++
            }
            ok = true
        } finally {
            mmr.release()
            an?.close(ok)
        }
        val a = an
        return ScanResult(FaceTimeline(a?.samples ?: emptyList(), dispW, dispH), a?.people, dispW, dispH, a?.usedFullBody ?: false)
    }

    /** Keeps the bigger faces first so the 6 circle slots go to the most visible ones. */
    fun biggestFirst(list: List<FaceBox>): List<FaceBox> = list.sortedByDescending { abs(it.r) }
}
