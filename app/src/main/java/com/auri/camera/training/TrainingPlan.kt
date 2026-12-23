package com.auri.camera.training

import com.auri.camera.camera.Exposure
import com.auri.camera.camera.SensorLimits
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What the shutter of Auri Collect records. */
enum class TrainingKind(val file: String, val title: String, val hint: String, val starting: String, val saving: String) {
    SCENE("scene", "TRIPOD SCENE", "Phone on something steady", "Starting, let go of the phone", "Saving, you can move the phone"),
    SHAKE("shake", "HANDHELD", "Hold the phone as always", "Keep holding and aiming", "Got it, saving"),
    DARK("dark", "LENS COVERED", "Camera down on a table", "Starting, keep the lens covered", "Saving, you can pick up the phone")
}

/** Exposures and how many frames of each. */
class TrainingStep(val exposure: Exposure, val frames: Int)

/** The exposures of one training scene. All let the same light in, so clean and noisy frames are equally bright. */
class TrainingPlan(val clean: Exposure, val noisy: List<TrainingStep>) {
    val frames get() = 2 * CLEAN_HALF + noisy.sumOf { it.frames }

    companion object {
        /** Clean frames before the noisy ones, and as many after them. */
        const val CLEAN_HALF = 8
        /** A whole burst with the noise of a real photo here. */
        const val BURST = 12
        private const val EXTRA = 4
        private const val LONGEST_CLEAN = 1.0
        /** What can be held by hand. */
        private const val LONGEST_NOISY = 0.1
        private const val LOWEST_NOISY = 400f
        /** Shorter ones catch only a part of a lamp's flicker, and stripes of it. */
        private const val FLICKER_SAFE = 0.01
        /** Highlights must not burn out: they would teach nothing. */
        private const val DARKER = 0.7
        private const val DARK_SEC = 0.05

        fun of(live: Exposure, limits: SensorLimits): TrainingPlan {
            val light = live.product * DARKER
            val lowest = max(1f, limits.minIso)
            val cleanSec = (light / lowest).coerceIn(limits.minSec, max(limits.minSec, min(LONGEST_CLEAN, limits.maxSec)))
            val clean = Exposure(cleanSec, (light / cleanSec).toFloat().coerceIn(lowest, max(lowest, limits.maxIso)))
            val iso = max((light / min(live.sec, LONGEST_NOISY)).toFloat(), max(LOWEST_NOISY, clean.iso * 2))
            fun at(iso: Float) = Exposure(light / iso, iso).takeIf { iso <= limits.maxIso && it.sec >= limits.minSec && it.sec <= limits.maxSec }
            // Darker than the sensor can hold by hand: longer, as on a tripod
            val burst = at(min(iso, limits.maxIso)) ?: return TrainingPlan(clean, emptyList())
            val more = listOf(2, 4, 8).mapNotNull { at(burst.iso * it) }
            val steady = more.filter { it.sec >= FLICKER_SAFE }
            return TrainingPlan(clean, listOf(TrainingStep(burst, BURST)) + steady.ifEmpty { more }.takeLast(2).map { TrainingStep(it, EXTRA) })
        }

        /** ISO steps for frames without light: they show what the sensor adds by itself. */
        fun dark(limits: SensorLimits): List<Exposure> {
            val sec = DARK_SEC.coerceIn(limits.minSec, max(limits.minSec, limits.maxSec))
            return generateSequence(max(100f, limits.minIso)) { it * 2 }.takeWhile { it <= limits.maxIso }.map { Exposure(sec, it) }.toList().let { all ->
                // Two stops apart from the top: what lies between follows from those
                all.filterIndexed { i, _ -> (all.lastIndex - i) % 2 == 0 }.takeLast(4)
            }
        }
    }
}

/** A piece of a picture; training looks only at small ones, so the rest need not be kept. */
data class Piece(val x: Int, val y: Int, val width: Int, val height: Int) {
    companion object {
        const val SIDE = 1024
        const val COUNT = 4

        /** Pieces of equal size all over the picture, on even places so that the colours of the sensor stay in order. */
        fun grid(width: Int, height: Int): List<Piece> {
            val w = min(SIDE, width and 1.inv())
            val h = min(SIDE, height and 1.inv())
            val cols = width / w
            val rows = height / h
            fun at(i: Int, n: Int, size: Int, all: Int) = if (n == 1) (all - size) / 2 and 1.inv() else ((all - size).toLong() * i / (n - 1)).toInt() and 1.inv()
            return List(cols * rows) { Piece(at(it % cols, cols, w, width), at(it / cols, rows, h, height), w, h) }
        }

        /**
         * The most useful pieces of the clean picture [p]: two with the most detail, the darkest and the plainest of the rest.
         * Pieces where something moved between [p] and [later] come last, as do burnt-out ones.
         */
        fun best(p: ShortArray, later: ShortArray, width: Int, height: Int, black: Float, white: Float): List<Piece> {
            class Seen(val piece: Piece, val light: Double, val detail: Double, val bad: Boolean)
            val all = grid(width, height).map { t ->
                var sum = 0.0
                var edges = 0.0
                var burnt = 0
                var n = 0
                for (y in t.y until t.y + t.height - 2 step 4) for (x in t.x until t.x + t.width - 2 step 4) {
                    fun v(dx: Int, dy: Int) = (p[(y + dy) * width + x + dx].toInt() and 0xFFFF).toDouble()
                    val a = v(0, 0)
                    sum += max(0.0, a - black)
                    edges += abs(v(2, 0) - a) + abs(v(0, 2) - a)
                    if (a > black + 0.95 * (white - black)) burnt++
                    n++
                }
                val light = sum / n / (white - black)
                val moved = SceneChange.between(p, later, width, height, black, white, t).moved
                Seen(t, light, edges / n / (white - black) / (light + 0.02), moved > 0.02 || burnt > n * 0.3)
            }
            val pool = (all.filter { !it.bad }.ifEmpty { all }).toMutableList()
            val picked = ArrayList<Seen>()
            fun take(choose: (List<Seen>) -> Seen) { if (pool.isNotEmpty()) picked += choose(pool).also(pool::remove) }
            take { l -> l.maxBy { it.detail } }
            take { l -> l.maxBy { it.detail } }
            take { l -> l.minBy { it.light } }
            take { l -> l.minBy { it.detail } }
            return picked.map { it.piece }
        }
    }
}

/** Mean of several RAW frames in 16 bits: raw value times [scale]. */
class FrameAverage(val width: Int, val height: Int, white: Float) {
    val scale = max(1, (65535 / max(1f, white)).toInt())
    private var sums: IntArray? = IntArray(width * height)
    var count = 0
        private set

    fun add(row: (Int, ShortArray) -> Unit) {
        val s = checkNotNull(sums)
        val line = ShortArray(width)
        for (y in 0 until height) {
            row(y, line)
            val at = y * width
            for (x in 0 until width) s[at + x] += line[x].toInt() and 0xFFFF
        }
        count++
    }

    /** Ends the sum and frees its memory. */
    fun finish(): ShortArray {
        val s = checkNotNull(sums)
        sums = null
        check(count > 0)
        return ShortArray(s.size) { min(65535L, (s[it].toLong() * scale + count / 2) / count).toShort() }
    }
}

/** What differs between the clean frames before and after the noisy ones. */
data class SceneChange(
    /** Brightness of the second half against the first. */
    val light: Float,
    /** Share of the picture that looks different apart from that. */
    val moved: Float
) {
    val isStill get() = moved < 0.02f && abs(light - 1) < 0.05f

    companion object {
        private const val BLOCK = 16

        /** [black] and [white] in the scale of the frames. */
        fun between(
            a: ShortArray, b: ShortArray, width: Int, height: Int, black: Float, white: Float, part: Piece = Piece(0, 0, width, height)
        ): SceneChange {
            val cols = part.width / BLOCK
            val rows = part.height / BLOCK
            val floor = (white - black) * 0.01f
            fun mean(p: ShortArray, col: Int, row: Int): Float {
                var sum = 0L
                for (y in row * BLOCK until (row + 1) * BLOCK) for (x in col * BLOCK until (col + 1) * BLOCK) sum += p[(part.y + y) * width + part.x + x].toInt() and 0xFFFF
                return max(0f, sum.toFloat() / (BLOCK * BLOCK) - black) + floor
            }
            val ratios = FloatArray(cols * rows) { mean(b, it % cols, it / cols) / mean(a, it % cols, it / cols) }
            if (ratios.isEmpty()) return SceneChange(1f, 0f)
            val light = ratios.sortedArray()[ratios.size / 2]
            return SceneChange(light, ratios.count { abs(it / light - 1) > 0.04f } / ratios.size.toFloat())
        }
    }
}
