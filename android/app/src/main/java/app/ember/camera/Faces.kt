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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * One face, in the upright picture. cx and cy are 0..1 across and down.
 * r is the circle size as a share of the picture's shorter side.
 */
data class FaceBox(val cx: Float, val cy: Float, val r: Float, val id: Int)

data class FaceSample(val timeUs: Long, val faces: List<FaceBox>)

/** Where every face is over the length of a video, so a circle can follow it. */
class FaceTimeline(val samples: List<FaceSample>, val displayW: Int, val displayH: Int) {

    val hasFaces: Boolean get() = samples.any { it.faces.isNotEmpty() }

    fun facesAt(timeUs: Long): List<FaceBox> {
        if (samples.isEmpty()) return emptyList()
        // Last sample at or before timeUs.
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
                out.add(FaceBox(lerp(fa.cx, fb.cx, t), lerp(fa.cy, fb.cy, t), lerp(fa.r, fb.r, t), fa.id))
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
            if (f.id >= 0 && f.id == g.id) return i
            val d = hypot(f.cx - g.cx, f.cy - g.cy)
            if (d < bestD && d < max(0.22f, f.r * 1.5f)) { bestD = d; best = i }
        }
        return best
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}

object FaceFinder {

    private const val STEP_US = 100_000L // look for faces 10 times a second

    fun detector(): FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.04f)
            .enableTracking()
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

    /** Looks through the whole video and notes where faces are. */
    fun scanVideo(path: String, onProgress: (Float) -> Unit): FaceTimeline {
        return try {
            scanWithDecoder(path, onProgress)
        } catch (e: Exception) {
            scanWithRetriever(path, onProgress)
        }
    }

    private fun scanWithDecoder(path: String, onProgress: (Float) -> Unit): FaceTimeline {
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
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)

        val codec = MediaCodec.createDecoderByType(mime)
        val detector = detector()
        val samples = ArrayList<FaceSample>()
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var nextSample = 0L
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
                            image.close()
                        }
                        nextSample = info.presentationTimeUs + STEP_US
                        if (durationUs > 0) onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (eos) break
                }
            }
            if (!gotImage) throw IllegalStateException("decoder gave no pictures")
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            extractor.release()
            detector.close()
        }
        return FaceTimeline(samples, dispW, dispH)
    }

    /** Slower backup: grab pictures one by one. */
    private fun scanWithRetriever(path: String, onProgress: (Float) -> Unit): FaceTimeline {
        val mmr = MediaMetadataRetriever()
        val detector = detector()
        val samples = ArrayList<FaceSample>()
        var dispW = 1
        var dispH = 1
        try {
            mmr.setDataSource(path)
            val durationUs = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
            var t = 0L
            val step = 200_000L
            while (t <= durationUs) {
                val bmp: Bitmap? = mmr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, 1280, 1280)
                if (bmp != null) {
                    dispW = bmp.width; dispH = bmp.height
                    val faces = Tasks.await(detector.process(InputImage.fromBitmap(bmp, 0)))
                    samples.add(FaceSample(t, faces.map { toBox(it.boundingBox, bmp.width, bmp.height, it.trackingId ?: -1) }))
                    bmp.recycle()
                }
                if (durationUs > 0) onProgress(t.toFloat() / durationUs)
                t += step
            }
        } finally {
            mmr.release()
            detector.close()
        }
        return FaceTimeline(samples, dispW, dispH)
    }

    /** Keeps the bigger faces first so the 6 circle slots go to the most visible ones. */
    fun biggestFirst(list: List<FaceBox>): List<FaceBox> = list.sortedByDescending { abs(it.r) }
}
