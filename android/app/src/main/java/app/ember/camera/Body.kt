package app.ember.camera

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Small black-and-white pictures (one per 1/12 second) saying where a body is.
 * Kept in a file so long videos don't fill the phone's memory.
 */
class MaskStore(private val file: File, val w: Int, val h: Int) {
    private val raf = RandomAccessFile(file, "rw")
    private val present = HashSet<Int>()
    var maxTick = -1
        private set

    @Synchronized
    fun put(tick: Int, mask: ByteArray) {
        raf.seek(tick.toLong() * w * h)
        raf.write(mask, 0, w * h)
        present.add(tick)
        if (tick > maxTick) maxTick = tick
    }

    @Synchronized
    fun get(tick: Int): ByteArray? {
        if (tick !in present) return null
        val out = ByteArray(w * h)
        raf.seek(tick.toLong() * w * h)
        raf.readFully(out)
        return out
    }

    /** The newest mask at or a little before this tick. */
    fun atOrBefore(tick: Int): ByteArray? {
        for (t in tick downTo max(0, tick - 3)) get(t)?.let { return it }
        return null
    }

    @Synchronized
    fun delete() {
        try { raf.close() } catch (_: Exception) {}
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
            // First appearance of every other track after "me" was last seen.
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

/** Works out which part of the "any person" mask is you, 12 times a second. */
object BodyMaker {

    fun build(
        people: MaskStore,
        samples: List<FaceSample>,
        meTracks: Set<Int>,
        out: MaskStore,
        onProgress: (Float) -> Unit,
    ): Int {
        val w = people.w
        val h = people.h
        val myFaces = samples.mapNotNull { s ->
            s.faces.firstOrNull { it.track in meTracks }?.let { s.timeUs to it }
        }
        var prev: ByteArray? = null
        var made = 0
        val labels = IntArray(w * h)
        val queue = IntArray(w * h)
        for (tick in 0..people.maxTick) {
            if (people.maxTick > 0) onProgress(tick.toFloat() / people.maxTick)
            val all = people.get(tick) ?: continue
            val timeUs = tick * 1_000_000L / FaceFinder.TICKS_PER_SECOND
            val face = nearestFace(myFaces, timeUs)
            val count = label(all, w, h, labels, queue)
            if (count == 0) { prev = null; continue }

            var chosen = 0
            if (face != null) {
                // Look just under the face (neck and chest) first, then the face itself.
                val r = face.r * minOf(w, h)
                val fx = face.cx * w
                val fy = face.cy * h
                val seeds = listOf(fx to fy + r * 1.2f, fx to fy + r * 2.2f, fx to fy, fx - r * 0.6f to fy + r * 1.5f, fx + r * 0.6f to fy + r * 1.5f)
                for ((sx, sy) in seeds) {
                    val x = sx.roundToInt(); val y = sy.roundToInt()
                    if (x in 0 until w && y in 0 until h && labels[y * w + x] > 0) { chosen = labels[y * w + x]; break }
                }
            }
            if (chosen == 0 && prev != null) {
                // Face not seen right now: keep following the same body as last time.
                val overlap = IntArray(count + 1)
                for (i in 0 until w * h) if (prev[i] != 0.toByte() && labels[i] > 0) overlap[labels[i]]++
                var best = 0
                for (l in 1..count) if (overlap[l] > overlap[best]) best = l
                if (best > 0 && overlap[best] > 0) chosen = best
            }
            if (chosen == 0) { prev = null; continue }

            val mine = ByteArray(w * h)
            for (i in 0 until w * h) if (labels[i] == chosen) mine[i] = 255.toByte()
            prev = mine
            out.put(tick, dilate(mine, w, h, 2))
            made++
        }
        return made
    }

    private fun nearestFace(list: List<Pair<Long, FaceBox>>, timeUs: Long): FaceBox? {
        var best: FaceBox? = null
        var bestGap = 300_000L
        for ((t, f) in list) {
            val gap = kotlin.math.abs(t - timeUs)
            if (gap < bestGap) { bestGap = gap; best = f }
        }
        return best
    }

    /** Numbers each separate blob (each person, if they aren't touching). Returns how many. */
    private fun label(mask: ByteArray, w: Int, h: Int, labels: IntArray, queue: IntArray): Int {
        java.util.Arrays.fill(labels, 0)
        var n = 0
        for (start in 0 until w * h) {
            if (mask[start] == 0.toByte() || labels[start] != 0) continue
            n++
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = n
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                if (x > 0) tail = visit(p - 1, mask, labels, queue, tail, n)
                if (x < w - 1) tail = visit(p + 1, mask, labels, queue, tail, n)
                if (y > 0) tail = visit(p - w, mask, labels, queue, tail, n)
                if (y < h - 1) tail = visit(p + w, mask, labels, queue, tail, n)
            }
        }
        return n
    }

    private fun visit(q: Int, mask: ByteArray, labels: IntArray, queue: IntArray, tail: Int, n: Int): Int {
        if (mask[q] == 0.toByte() || labels[q] != 0) return tail
        labels[q] = n
        queue[tail] = q
        return tail + 1
    }

    /** Grows the mask a little so the drawn body covers you even while you move. */
    private fun dilate(src: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
        var cur = src
        repeat(radius) {
            val next = cur.copyOf()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (cur[i] != 0.toByte()) continue
                if ((x > 0 && cur[i - 1] != 0.toByte()) || (x < w - 1 && cur[i + 1] != 0.toByte()) ||
                    (y > 0 && cur[i - w] != 0.toByte()) || (y < h - 1 && cur[i + w] != 0.toByte())
                ) next[i] = 255.toByte()
            }
            cur = next
        }
        return cur
    }
}
