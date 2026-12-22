package app.ember.camera

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Small pictures (one per drawing tick) saying where bodies are, squeezed and kept in a file
 * so long videos don't fill the phone's memory. Each tick holds [planes] pictures of w x h bytes.
 */
class MaskStore(private val file: File, val w: Int, val h: Int, val planes: Int = 1) {
    private val raf = RandomAccessFile(file, "rw")
    private val offsets = HashMap<Int, LongArray>()
    private var end = 0L
    private val deflater = Deflater(Deflater.BEST_SPEED)
    private val inflater = Inflater()
    private var packBuf = ByteArray(w * h * planes + 1024)
    val size get() = w * h * planes
    var maxTick = -1
        private set

    @Synchronized
    fun put(tick: Int, data: ByteArray) {
        deflater.reset()
        deflater.setInput(data, 0, size)
        deflater.finish()
        var n = 0
        while (!deflater.finished()) {
            if (n == packBuf.size) packBuf = packBuf.copyOf(packBuf.size * 2)
            n += deflater.deflate(packBuf, n, packBuf.size - n)
        }
        raf.seek(end)
        raf.write(packBuf, 0, n)
        offsets[tick] = longArrayOf(end, n.toLong())
        end += n
        if (tick > maxTick) maxTick = tick
    }

    @Synchronized
    fun has(tick: Int) = offsets.containsKey(tick)

    @Synchronized
    fun get(tick: Int): ByteArray? {
        val o = offsets[tick] ?: return null
        val packed = ByteArray(o[1].toInt())
        raf.seek(o[0])
        raf.readFully(packed)
        val out = ByteArray(size)
        inflater.reset()
        inflater.setInput(packed)
        var n = 0
        while (n < size && !inflater.finished()) {
            val got = inflater.inflate(out, n, size - n)
            if (got == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            n += got
        }
        return out
    }

    /** The newest mask at or a little before this tick. */
    fun atOrBefore(tick: Int, back: Int = 2): ByteArray? {
        for (t in tick downTo max(0, tick - back)) get(t)?.let { return it }
        return null
    }

    @Synchronized
    fun delete() {
        try { raf.close() } catch (_: Exception) {}
        deflater.end()
        inflater.end()
        file.delete()
    }
}

/** Gives every face a track number that stays the same while it is the same person. */
object Tracker {
    private class Active(var box: FaceBox, var lastTime: Long, val track: Int)

    fun assign(samples: List<FaceSample>): List<FaceSample> {
        val active = ArrayList<Active>()
        var next = 0
        return samples.map { s ->
            val used = HashSet<Int>()
            val faces = s.faces.map { f ->
                var best: Active? = null
                var bestD = Float.MAX_VALUE
                for (a in active) {
                    if (a.track in used) continue
                    val gap = s.timeUs - a.lastTime
                    if (gap > 1_500_000) continue
                    if (f.id >= 0 && f.id == a.box.id) { best = a; break }
                    val d = hypot(f.cx - a.box.cx, f.cy - a.box.cy)
                    val limit = max(0.12f, a.box.r * 1.6f) * (1f + gap / 1_000_000f)
                    if (d < limit && d < bestD) { bestD = d; best = a }
                }
                val a = best ?: Active(f, s.timeUs, next++).also { active.add(it) }
                used.add(a.track)
                a.box = f
                a.lastTime = s.timeUs
                f.copy(track = a.track)
            }
            FaceSample(s.timeUs, faces)
        }
    }

    /** One person's face over the video, plus how much they're in it. */
    class Person(val track: Int, val seen: Int, val avgSize: Float, val firstTime: Long, val lastTime: Long)

    /** People who show up long enough to count (not a passing blur), most visible first. */
    fun people(samples: List<FaceSample>): List<Person> {
        val byTrack = HashMap<Int, MutableList<Pair<Long, FaceBox>>>()
        for (s in samples) for (f in s.faces) byTrack.getOrPut(f.track) { ArrayList() }.add(s.timeUs to f)
        val all = byTrack.map { (t, list) ->
            Person(t, list.size, list.map { it.second.r }.average().toFloat(), list.first().first, list.last().first)
        }
        val real = all.filter { it.seen >= 4 }.ifEmpty { all }
        return real.sortedByDescending { it.seen * it.avgSize }
    }

    /**
     * ML Kit can lose a face (turned away, walked out) and give it a new number when it comes back.
     * This joins later tracks that start close to where "me" was last seen.
     */
    fun joinMe(samples: List<FaceSample>, me: Int): Set<Int> {
        val mine = hashSetOf(me)
        var changed = true
        while (changed) {
            changed = false
            var lastBox: FaceBox? = null
            var lastTime = 0L
            for (s in samples) {
                for (f in s.faces) {
                    if (f.track in mine) { lastBox = f; lastTime = s.timeUs }
                }
            }
            val lb = lastBox ?: break
            val firsts = HashMap<Int, Pair<Long, FaceBox>>()
            for (s in samples) for (f in s.faces) {
                if (f.track !in mine && f.track !in firsts) firsts[f.track] = s.timeUs to f
            }
            val candidate = firsts.entries
                .filter { (_, v) -> v.first > lastTime && v.first - lastTime < 2_000_000 }
                .filter { (_, v) -> hypot(v.second.cx - lb.cx, v.second.cy - lb.cy) < max(0.25f, lb.r * 2f) }
                .minByOrNull { it.value.first }
            if (candidate != null) { mine.add(candidate.key); changed = true }
        }
        return mine
    }
}

/** Plain picture math for masks (kept free of Android so it can be tested on a computer). */
object MaskMath {

    /**
     * A spot in the upright picture -> the same spot in the stored (sideways) video picture.
     * rotation is how far the stored picture must turn clockwise to stand upright.
     * Returns x in the high 32 bits and y in the low 32 bits.
     */
    fun uprightToRaw(rotation: Int, ux: Int, uy: Int, rw: Int, rh: Int): Long {
        val rx: Int
        val ry: Int
        when (rotation) {
            90 -> { rx = uy; ry = rh - 1 - ux }
            180 -> { rx = rw - 1 - ux; ry = rh - 1 - uy }
            270 -> { rx = rw - 1 - uy; ry = ux }
            else -> { rx = ux; ry = uy }
        }
        return (rx.toLong() shl 32) or (ry.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Numbers each separate blob where conf is over the line (each person, if they aren't touching).
     * Blobs smaller than minArea are dropped. Writes 1..254 into labels. Returns how many.
     */
    fun label(conf: ByteArray, w: Int, h: Int, labels: ByteArray, minArea: Int, line: Int = 128): Int {
        java.util.Arrays.fill(labels, 0)
        val tmp = IntArray(w * h)
        val queue = IntArray(w * h)
        var n = 0
        val areas = ArrayList<Int>()
        for (start in 0 until w * h) {
            if ((conf[start].toInt() and 0xFF) < line || tmp[start] != 0) continue
            n++
            var head = 0
            var tail = 0
            queue[tail++] = start
            tmp[start] = n
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                if (x > 0) tail = visit(p - 1, conf, tmp, queue, tail, n, line)
                if (x < w - 1) tail = visit(p + 1, conf, tmp, queue, tail, n, line)
                if (y > 0) tail = visit(p - w, conf, tmp, queue, tail, n, line)
                if (y < h - 1) tail = visit(p + w, conf, tmp, queue, tail, n, line)
            }
            areas.add(tail)
        }
        // Renumber the blobs that are big enough, biggest first, into 1..254.
        val order = (1..n).filter { areas[it - 1] >= minArea }.sortedByDescending { areas[it - 1] }
        val map = IntArray(n + 1)
        order.forEachIndexed { i, old -> map[old] = min(254, i + 1) }
        for (i in 0 until w * h) if (tmp[i] != 0) labels[i] = map[tmp[i]].toByte()
        return min(254, order.size)
    }

    private fun visit(q: Int, conf: ByteArray, tmp: IntArray, queue: IntArray, tail: Int, n: Int, line: Int): Int {
        if ((conf[q].toInt() and 0xFF) < line || tmp[q] != 0) return tail
        tmp[q] = n
        queue[tail] = q
        return tail + 1
    }

    /** Soft blur (a box blur, radius 1) that smooths stair steps on the edge. */
    fun blur(src: ByteArray, w: Int, h: Int): ByteArray {
        val tmp = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val a = src[row + max(0, x - 1)].toInt() and 0xFF
                val b = src[row + x].toInt() and 0xFF
                val c = src[row + min(w - 1, x + 1)].toInt() and 0xFF
                tmp[row + x] = a + 2 * b + c
            }
        }
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val up = max(0, y - 1) * w
            val row = y * w
            val dn = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                out[row + x] = ((tmp[up + x] + 2 * tmp[row + x] + tmp[dn + x] + 8) / 16).toByte()
            }
        }
        return out
    }

    /** Grows the mask by r spots (keeps the softest edge), so the drawing covers you even at the edges. */
    fun grow(src: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        if (r <= 0) return src
        val tmp = ByteArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 0
                for (dx in -r..r) {
                    val xx = x + dx
                    if (xx < 0 || xx >= w) continue
                    val v = src[row + xx].toInt() and 0xFF
                    if (v > m) m = v
                }
                tmp[row + x] = m.toByte()
            }
        }
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var m = 0
                for (dy in -r..r) {
                    val yy = y + dy
                    if (yy < 0 || yy >= h) continue
                    val v = tmp[yy * w + x].toInt() and 0xFF
                    if (v > m) m = v
                }
                out[y * w + x] = m.toByte()
            }
        }
        return out
    }

    /** Adds a soft round spot (your head) to the mask. cx, cy, r are in mask spots. */
    fun addDisk(mask: ByteArray, w: Int, h: Int, cx: Float, cy: Float, r: Float) {
        if (r <= 0f) return
        val x0 = max(0, (cx - r - 2).toInt())
        val x1 = min(w - 1, (cx + r + 2).toInt())
        val y0 = max(0, (cy - r - 2).toInt())
        val y1 = min(h - 1, (cy + r + 2).toInt())
        for (y in y0..y1) for (x in x0..x1) {
            val d = hypot(x + 0.5f - cx, y + 0.5f - cy)
            val v = ((r + 1f - d) * 255f).roundToInt().coerceIn(0, 255)
            val i = y * w + x
            if (v > (mask[i].toInt() and 0xFF)) mask[i] = v.toByte()
        }
    }

    /** Fills spots that blinked off for just one tick: max(now, min(before, after)). */
    fun fillBlinks(prev: ByteArray?, cur: ByteArray, next: ByteArray?): ByteArray {
        if (prev == null || next == null) return cur
        val out = cur.copyOf()
        for (i in out.indices) {
            val both = min(prev[i].toInt() and 0xFF, next[i].toInt() and 0xFF)
            if (both > (out[i].toInt() and 0xFF)) out[i] = both.toByte()
        }
        return out
    }

    /** Moves the whole mask by (dx, dy) spots. */
    fun shift(src: ByteArray, w: Int, h: Int, dx: Int, dy: Int): ByteArray {
        if (dx == 0 && dy == 0) return src.copyOf()
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val sy = y - dy
            if (sy !in 0 until h) continue
            for (x in 0 until w) {
                val sx = x - dx
                if (sx in 0 until w) out[y * w + x] = src[sy * w + sx]
            }
        }
        return out
    }

    fun area(mask: ByteArray, line: Int = 128): Int {
        var n = 0
        for (b in mask) if ((b.toInt() and 0xFF) >= line) n++
        return n
    }
}

/**
 * Works out which body in each tick is you, using where your face is (or, when your face
 * isn't seen, which body overlaps where you were), then cleans up the edge.
 * people holds 2 planes per tick: blob numbers, then how sure (0..255).
 */
object BodyMaker {

    fun build(
        people: MaskStore,
        samples: List<FaceSample>,
        meTracks: Set<Int>,
        ticksPerSecond: Int,
        out: MaskStore,
        onProgress: (Float) -> Unit,
    ): Int {
        val w = people.w
        val h = people.h
        val n = w * h
        val myFaces = samples.mapNotNull { s ->
            s.faces.firstOrNull { it.track in meTracks }?.let { s.timeUs to it }
        }
        val grow = max(1, min(w, h) / 220)
        var prevRaw: ByteArray? = null
        var curRaw: ByteArray? = null
        var curTick = -1
        var lastChosen: ByteArray? = null
        var lastFace: FaceBox? = null
        var made = 0
        var heldFor = 0

        fun emit(prev: ByteArray?, cur: ByteArray, next: ByteArray?, tick: Int) {
            val filled = MaskMath.fillBlinks(prev, cur, next)
            out.put(tick, MaskMath.grow(MaskMath.blur(MaskMath.blur(filled, w, h), w, h), w, h, grow))
            made++
        }

        for (tick in 0..people.maxTick) {
            if (people.maxTick > 0) onProgress(tick.toFloat() / people.maxTick)
            val data = people.get(tick)
            var mine: ByteArray? = null
            var face: FaceBox? = null
            if (data != null) {
                val timeUs = tick * 1_000_000L / ticksPerSecond
                face = nearestFace(myFaces, timeUs, 1_000_000L / ticksPerSecond * 2 + 50_000)
                mine = pickMine(data, w, h, face, lastChosen)
            }
            val prevShape = lastChosen
            if (mine == null && prevShape != null && heldFor < 2 && data != null) {
                // Lost your body for a moment (a blurry frame): keep the last shape for a tick or two,
                // moved along with your face if we can still see it.
                val lf = lastFace
                mine = if (face != null && lf != null) {
                    MaskMath.shift(prevShape, w, h, ((face.cx - lf.cx) * w).roundToInt(), ((face.cy - lf.cy) * h).roundToInt())
                } else prevShape.copyOf()
                heldFor++
            } else if (mine != null) heldFor = 0
            if (mine != null && face != null) {
                val s = min(w, h).toFloat()
                MaskMath.addDisk(mine, w, h, face.cx * w, face.cy * h, face.r * s * 1.08f)
            }
            if (mine != null) {
                lastChosen = mine
                if (face != null) lastFace = face
            }

            // Emit the tick before this one, now that we know the one after it.
            if (curRaw != null) emit(prevRaw, curRaw, mine, curTick)
            prevRaw = curRaw
            curRaw = mine
            curTick = tick
            if (mine == null) prevRaw = null
        }
        curRaw?.let { emit(prevRaw, it, null, curTick) }
        return made
    }

    private fun nearestFace(list: List<Pair<Long, FaceBox>>, timeUs: Long, within: Long): FaceBox? {
        var best: FaceBox? = null
        var bestGap = within
        for ((t, f) in list) {
            val gap = kotlin.math.abs(t - timeUs)
            if (gap < bestGap) { bestGap = gap; best = f }
        }
        return best
    }

    /** Returns your body for this tick as a 0..255 mask, or null if you can't be found. */
    private fun pickMine(data: ByteArray, w: Int, h: Int, face: FaceBox?, prev: ByteArray?): ByteArray? {
        val n = w * h
        val votes = IntArray(256)
        if (face != null) {
            // Look at your face and just under it (neck and chest), where your own body must be.
            val r = face.r * min(w, h)
            val fx = face.cx * w
            val fy = face.cy * h
            for (j in 0 until 7) for (i in -3..3) {
                val x = (fx + i * r * 0.22f).roundToInt()
                val y = (fy + (j - 1) * r * 0.35f).roundToInt()
                if (x !in 0 until w || y !in 0 until h) continue
                val l = data[y * w + x].toInt() and 0xFF
                if (l != 0) votes[l] += if (j <= 1) 1 else 2
            }
        }
        var chosen = 0
        for (l in 1..254) if (votes[l] > votes[chosen]) chosen = l
        if (chosen == 0 && prev != null) {
            // Face not seen right now: follow the body that overlaps where you just were.
            val overlap = IntArray(256)
            for (i in 0 until n) {
                val l = data[i].toInt() and 0xFF
                if (l != 0 && (prev[i].toInt() and 0xFF) >= 128) overlap[l]++
            }
            for (l in 1..254) if (overlap[l] > overlap[chosen]) chosen = l
            if (overlap[chosen] < 8) chosen = 0
        }
        if (chosen == 0) return null

        // Your blob, plus small pieces (a hand, a foot) that sit where you just were.
        val keep = BooleanArray(256)
        keep[chosen] = true
        if (prev != null) {
            val area = IntArray(256)
            val inPrev = IntArray(256)
            for (i in 0 until n) {
                val l = data[i].toInt() and 0xFF
                if (l == 0) continue
                area[l]++
                if ((prev[i].toInt() and 0xFF) >= 64) inPrev[l]++
            }
            for (l in 1..254) {
                if (l == chosen || area[l] == 0) continue
                if (area[l] < area[chosen] / 2 && inPrev[l] * 10 >= area[l] * 6) keep[l] = true
            }
        }
        val mine = ByteArray(n)
        for (i in 0 until n) {
            val l = data[i].toInt() and 0xFF
            if (keep[l]) mine[i] = data[n + i]
        }
        return mine
    }
}
