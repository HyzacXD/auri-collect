package com.auri.camera.training

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.auri.camera.camera.CameraTraits
import com.auri.camera.camera.Frame
import com.auri.camera.camera.RawPixels
import com.auri.camera.raw.RawMeta
import com.auri.camera.raw.RawMetaFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * One recording for training the denoiser. Stays on the phone, as one file in Download/Auri Training, without place or name.
 * Read by `scripts/training_scene.py`.
 *
 * - [TrainingKind.SCENE]: the mean of the clean frames before and after the noisy ones, and the noisy frames as the sensor gave
 *   them; of all only the most useful pieces
 * - [TrainingKind.SHAKE]: a handheld burst in a quarter of the size, enough to measure how the hand moved
 * - [TrainingKind.DARK]: frames without light for every ISO: their mean, and pieces of single ones
 */
class TrainingScene(private val kind: TrainingKind, private val traits: CameraTraits, private val lens: String) {
    /** Mean of [count] frames. */
    private class Mean(val pixels: ShortArray, val meta: RawMeta, val count: Int, val scale: Int)

    private val means = ArrayList<Mean>()
    private val frames = ArrayList<Pair<Frame, RawMeta>>()
    private var width = 0
    private var height = 0
    private var change: SceneChange? = null

    /** Whether a clean frame shows the picture in another place than the first. */
    var jumped = false
        private set

    @Throws(IOException::class)
    private fun meta(f: Frame): RawMeta = RawMetaFactory.fromCamera2(traits.chars, f.result) ?: throw IOException("This lens does not describe its RAW")

    private fun sized(raw: RawPixels) {
        if (width == 0) {
            width = raw.width
            height = raw.height
        } else if (raw.width != width || raw.height != height) throw IOException("The camera changed its picture size")
    }

    /** Frames are added one by one, so that they need not all be kept. */
    inner class Averaging {
        private var sum: FrameAverage? = null
        private var first: RawMeta? = null
        private var start: ShortArray? = null

        @Throws(IOException::class)
        fun add(f: Frame) {
            val raw = f.raw ?: return
            sized(raw)
            val m = first ?: meta(f).also { first = it }
            if (kind == TrainingKind.SCENE) {
                // The lens of some phones jumps between frames. Both halves then hold the same double picture, so [compare] cannot see it
                val now = bands(raw)
                val then = start ?: now.also { start = it }
                if (!SceneChange.between(then, now, width, now.size / width, m.blackLevel.average().toFloat(), m.whiteLevel).isStill) jumped = true
            }
            (sum ?: FrameAverage(width, height, m.whiteLevel).also { sum = it }).add { y, line -> raw.row(y, line) }
        }

        @Throws(IOException::class)
        fun finish() {
            val s = sum ?: throw IOException("No frames arrived")
            means += Mean(s.finish(), first!!, s.count, s.scale)
        }
    }

    /** Every fourth band of rows. */
    private fun bands(raw: RawPixels): ShortArray {
        val rows = (0 until height).filter { it / SceneChange.BLOCK % 4 == 0 }
        val out = ShortArray(rows.size * width)
        val line = ShortArray(width)
        for ((i, y) in rows.withIndex()) {
            raw.row(y, line)
            line.copyInto(out, i * width)
        }
        return out
    }

    /** Keeps [f] itself. */
    @Throws(IOException::class)
    fun add(f: Frame) {
        val raw = f.raw ?: return
        sized(raw)
        frames += f to meta(f)
    }

    /** Light on the sensor, 0..1: whether the lens is really covered. */
    fun light(f: Frame): Float {
        val raw = f.raw ?: return 1f
        val m = meta(f)
        val row = ShortArray(raw.width)
        var sum = 0.0
        var n = 0
        for (y in 0 until raw.height step 16) {
            raw.row(y, row)
            for (v in row) sum += v.toInt() and 0xFFFF
            n += row.size
        }
        val black = m.blackLevel.average()
        return max(0.0, (sum / n - black) / (m.whiteLevel - black)).toFloat()
    }

    /** What moved between the two halves of a scene. */
    fun compare(): SceneChange {
        val (a, b) = means
        return SceneChange.between(a.pixels, b.pixels, width, height, a.black, a.white).also { change = it }
    }

    private val Mean.black get() = meta.blackLevel.average().toFloat() * scale
    private val Mean.white get() = min(65535f, meta.whiteLevel * scale)

    /** Writes the file and returns its size. [onPart] gets the share that is written. */
    @Throws(IOException::class)
    fun save(context: Context, time: String, onPart: (Double) -> Unit): Long {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = try {
            resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${kind.file}_$time.zip")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
        } catch (e: RuntimeException) {
            throw IOException("Cannot save the recording", e)
        } ?: throw IOException("Cannot save the recording")
        try {
            var size = 0L
            (resolver.openOutputStream(uri) ?: throw IOException("Cannot save the recording")).use { out ->
                write(object : OutputStream() {
                    override fun write(b: Int) { out.write(b); size++ }
                    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); size += len }
                }, onPart)
            }
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) != 1) throw IOException("Cannot save the recording")
            return size
        } catch (t: Throwable) {
            // Only the unfinished file created above
            resolver.delete(uri, null, null)
            throw if (t is RuntimeException) IOException("Cannot save the recording", t) else t
        }
    }

    private fun write(out: OutputStream, onPart: (Double) -> Unit) {
        val whole = Piece(0, 0, width, height)
        val pieces = when (kind) {
            TrainingKind.SCENE -> means.let { (a, b) -> Piece.best(a.pixels, b.pixels, width, height, a.black, a.white) }
            TrainingKind.SHAKE -> emptyList()
            TrainingKind.DARK -> Piece.grid(width, height).let { g -> listOf(g.first(), g[g.size / 2]).distinct() }
        }
        val zip = ZipOutputStream(out.buffered(1 shl 16))
        zip.setLevel(Deflater.BEST_SPEED)
        zip.putNextEntry(ZipEntry("scene.json"))
        zip.write(describe(pieces).toString(1).toByteArray())
        zip.closeEntry()
        var done = 0
        val total = means.size + frames.size
        for ((i, m) in means.withIndex()) {
            val parts = if (kind == TrainingKind.DARK) listOf(whole) else pieces
            zip.picture("mean$i", parts) { p, y, line -> val at = (p.y + y) * width + p.x; m.pixels.copyInto(line, 0, at, at + p.width) }
            onPart(++done / total.toDouble())
        }
        val row = ShortArray(width)
        for ((i, f) in frames.withIndex()) {
            val raw = f.first.raw!!
            if (kind == TrainingKind.SHAKE) zip.picture("frame$i", listOf(Piece(0, 0, width / SMALLER, height / SMALLER))) { p, y, line -> smaller(raw, y, row, line, p.width) }
            else zip.picture("frame$i", pieces) { p, y, line -> raw.row(p.y + y, row); row.copyInto(line, 0, p.x, p.x + p.width) }
            onPart(++done / total.toDouble())
        }
        zip.finish()
        zip.flush()
    }

    /** One row of the mean of [SMALLER] x [SMALLER] pixels, all colours together. */
    private fun smaller(raw: RawPixels, y: Int, row: ShortArray, into: ShortArray, count: Int) {
        val sums = IntArray(count)
        for (k in 0 until SMALLER) {
            raw.row(y * SMALLER + k, row)
            for (x in 0 until count * SMALLER) sums[x / SMALLER] += row[x].toInt() and 0xFFFF
        }
        for (x in 0 until count) into[x] = (sums[x] / (SMALLER * SMALLER)).toShort()
    }

    /** All high bytes, then all low bytes: that packs far better than pairs of them. */
    private fun ZipOutputStream.picture(name: String, pieces: List<Piece>, line: (Piece, Int, ShortArray) -> Unit) {
        putNextEntry(ZipEntry(name))
        for (p in pieces) {
            val values = ShortArray(p.width)
            val bytes = ByteArray(p.width)
            for (shift in intArrayOf(8, 0)) for (y in 0 until p.height) {
                line(p, y, values)
                for (x in 0 until p.width) bytes[x] = (values[x].toInt() shr shift).toByte()
                write(bytes)
            }
        }
        closeEntry()
    }

    private fun describe(pieces: List<Piece>): JSONObject {
        val m = means.firstOrNull()?.meta ?: frames[0].second
        return JSONObject().apply {
            put("format", 2)
            put("kind", kind.file)
            put("model", Build.MODEL)
            put("camera", traits.id)
            put("lens", lens)
            put("width", width)
            put("height", height)
            put("cfa", m.cfa.name)
            put("white", m.whiteLevel.toDouble())
            put("pieces", JSONArray().also { all -> pieces.forEach { all.put(JSONArray(listOf(it.x, it.y, it.width, it.height))) } })
            if (kind == TrainingKind.SHAKE) put("smaller", SMALLER)
            traits.rawActive?.let { put("active", JSONArray(listOf(it.left, it.top, it.right, it.bottom))) }
            change?.let { put("light", it.light.toDouble()).put("moved", it.moved.toDouble()).put("still", it.isStill && !jumped).put("jumped", jumped) }
            put("wb", list(m.wbGains))
            put("ccm", list(m.colorCorrectionTransform))
            put("neutral", list(m.asShotNeutral))
            m.lensShading?.let { put("shading", JSONObject().put("cols", it.cols).put("rows", it.rows).put("gains", list(it.gains))) }
            put("shadingApplied", m.lensShadingApplied)
            put("means", JSONArray().also { all -> means.forEachIndexed { i, h -> all.put(exposure("mean$i", h.meta).put("frames", h.count).put("scale", h.scale)) } })
            put("frames", JSONArray().also { all ->
                frames.forEachIndexed { i, f -> all.put(exposure("frame$i", f.second).put("time", f.first.result[android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP] ?: 0L)) }
            })
        }
    }

    private fun exposure(name: String, m: RawMeta) = JSONObject().put("name", name).put("iso", m.iso.toDouble()).put("ns", m.exposureTimeNs)
        .put("black", list(m.blackLevel)).put("noise", list(m.noiseProfile))

    private fun list(v: FloatArray?): Any = v?.let { a -> JSONArray().also { j -> a.forEach { x -> j.put(if (x.isFinite()) x.toDouble() else 0.0) } } } ?: JSONObject.NULL

    companion object {
        val FOLDER = "${Environment.DIRECTORY_DOWNLOADS}/Auri Training"
        private const val SMALLER = 4

        /** Recordings of this kind on this phone, since Auri was installed. */
        fun count(context: Context, kind: TrainingKind): Int = context.contentResolver.query(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("$FOLDER/", "${kind.file}%"), null
        )?.use { it.count } ?: 0

        private fun RawPixels.row(y: Int, into: ShortArray) {
            val b = buffer.duplicate().order(buffer.order())
            b.position(y * rowStride)
            b.asShortBuffer().get(into, 0, width)
        }
    }
}
