package app.ember.camera

import android.graphics.Bitmap
import android.graphics.Rect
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
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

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
    val people: MaskStore?,   // where any person is, 12 times a second
    val displayW: Int,
    val displayH: Int,
)

object FaceFinder {

    const val TICKS_PER_SECOND = 12
    private const val TICK_US = 1_000_000.0 / TICKS_PER_SECOND

    fun detector(): FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.04f)
            .enableTracking()
            .build()
    )

    private fun segmenter(): Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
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

    fun gridSize(dispW: Int, dispH: Int): Pair<Int, Int> {
        val gw = 180
        val gh = (gw * dispH.toFloat() / dispW).toInt().coerceIn(60, 480)
        return gw to gh
    }

    /** Copies ML Kit's person mask (0..1 per spot) into our small grid as 0 or 255. */
    private fun maskToGrid(mask: SegmentationMask, gw: Int, gh: Int): ByteArray {
        val buf = mask.buffer
        buf.rewind()
        val fb = buf.asFloatBuffer()
        val mw = mask.width
        val mh = mask.height
        val out = ByteArray(gw * gh)
        for (y in 0 until gh) {
            val my = min(mh - 1f, (y + 0.5f) * mh / gh).toInt()
            for (x in 0 until gw) {
                val mx = min(mw - 1f, (x + 0.5f) * mw / gw).toInt()
                if (fb.get(my * mw + mx) > 0.5f) out[y * gw + x] = 255.toByte()
            }
        }
        return out
    }

    /**
     * Looks through the whole video and notes where faces are.
     * With wantPeople it also notes where people's bodies are, for the 2D ME look.
     */
    fun scanVideo(path: String, wantPeople: Boolean, workDir: File, onProgress: (Float) -> Unit): ScanResult {
        return try {
            scanWithDecoder(path, wantPeople, workDir, onProgress)
        } catch (e: Exception) {
            scanWithRetriever(path, wantPeople, workDir, onProgress)
        }
    }

    private fun scanWithDecoder(path: String, wantPeople: Boolean, workDir: File, onProgress: (Float) -> Unit): ScanResult {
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
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)

        val codec = MediaCodec.createDecoderByType(mime)
        val detector = detector()
        val seg = if (wantPeople) segmenter() else null
        val people = if (wantPeople) MaskStore(File(workDir, "people_${System.nanoTime()}.bin"), gw, gh) else null
        val samples = ArrayList<FaceSample>()
        var ok = false
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var nextSample = 0.0
            var gotImage = false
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
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (info.size > 0 && info.presentationTimeUs >= nextSample) {
                        val tick = (info.presentationTimeUs / TICK_US).toInt()
                        val image = codec.getOutputImage(outIdx)
                        if (image != null) {
                            gotImage = true
                            val input = InputImage.fromMediaImage(image, rotation)
                            val faces: List<Face> = Tasks.await(detector.process(input))
                            val upW = if (sideways) image.height else image.width
                            val upH = if (sideways) image.width else image.height
                            samples.add(FaceSample(info.presentationTimeUs, faces.map {
                                toBox(it.boundingBox, upW, upH, it.trackingId ?: -1)
                            }))
                            if (seg != null && people != null) {
                                val mask = Tasks.await(seg.process(input))
                                people.put(tick, maskToGrid(mask, gw, gh))
                            }
                            image.close()
                        }
                        nextSample = (tick + 1) * TICK_US
                        if (durationUs > 0) onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (eos) break
                }
            }
            if (!gotImage) throw IllegalStateException("decoder gave no pictures")
            ok = true
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
            detector.close()
            seg?.close()
            if (!ok) people?.delete()
        }
        return ScanResult(FaceTimeline(samples, dispW, dispH), people, dispW, dispH)
    }

    /** Slower backup: grab pictures one by one. */
    private fun scanWithRetriever(path: String, wantPeople: Boolean, workDir: File, onProgress: (Float) -> Unit): ScanResult {
        val mmr = MediaMetadataRetriever()
        val detector = detector()
        val seg = if (wantPeople) segmenter() else null
        var people: MaskStore? = null
        val samples = ArrayList<FaceSample>()
        var dispW = 1
        var dispH = 1
        try {
            mmr.setDataSource(path)
            val durationUs = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
            var tick = 0
            val step = if (wantPeople) 1 else 2
            while (tick * TICK_US <= durationUs) {
                val t = (tick * TICK_US).toLong()
                val bmp: Bitmap? = mmr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 1280)
                if (bmp != null) {
                    dispW = bmp.width; dispH = bmp.height
                    val input = InputImage.fromBitmap(bmp, 0)
                    val faces = Tasks.await(detector.process(input))
                    samples.add(FaceSample(t, faces.map { toBox(it.boundingBox, bmp.width, bmp.height, it.trackingId ?: -1) }))
                    if (seg != null) {
                        val store = people ?: gridSize(dispW, dispH).let { (gw, gh) ->
                            MaskStore(File(workDir, "people_${System.nanoTime()}.bin"), gw, gh)
                        }
                        people = store
                        store.put(tick, maskToGrid(Tasks.await(seg.process(input)), store.w, store.h))
                    }
                    bmp.recycle()
                }
                if (durationUs > 0) onProgress(t.toFloat() / durationUs)
                tick += step
            }
        } finally {
            mmr.release()
            detector.close()
            seg?.close()
        }
        return ScanResult(FaceTimeline(samples, dispW, dispH), people, dispW, dispH)
    }

    /** Keeps the bigger faces first so the 6 circle slots go to the most visible ones. */
    fun biggestFirst(list: List<FaceBox>): List<FaceBox> = list.sortedByDescending { abs(it.r) }
}
