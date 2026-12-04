package dev.bluecarrel.app.data

import org.json.JSONObject
import java.io.File

/**
 * Persists the phone's built-in reader position per book (`filesDir/app-progress/<filename>.json`).
 *
 * Stored atomically (write temp + rename) and kept separate from `filesDir/books`
 * so sidecars never appear on the offline shelf.
 */
class ReaderProgressStore(private val dir: File) {

    init {
        dir.mkdirs()
    }

    private fun fileFor(filename: String): File = File(dir, "$filename.json")

    fun load(filename: String): PositionSyncPlanner.LocalAppPosition? = runCatching {
        val f = fileFor(filename)
        if (!f.exists() || f.length() == 0L) return null
        val j = JSONObject(f.readText())
        val setAt = j.optLong("set_at", 0L)
        if (setAt < Progress.PLAUSIBLE_EPOCH) return null
        PositionSyncPlanner.LocalAppPosition(
            spine = j.optInt("spine", 0).coerceAtLeast(0),
            spineCount = j.optInt("spine_n", 0).coerceAtLeast(0),
            spineFrac = j.optDouble("spine_frac", 0.0).toFloat().coerceIn(0f, 1f),
            percent = j.optDouble("pct", 0.0).toFloat().coerceIn(0f, 1f),
            setAt = setAt,
        )
    }.getOrNull()

    fun save(filename: String, pos: PositionSyncPlanner.LocalAppPosition) {
        runCatching {
            val target = fileFor(filename)
            val tmp = File(dir, ".${filename}.${System.nanoTime()}.tmp")
            val json = JSONObject().apply {
                put("spine", pos.spine)
                put("spine_n", pos.spineCount)
                put("spine_frac", pos.spineFrac.coerceIn(0f, 1f).toDouble())
                put("pct", pos.percent.coerceIn(0f, 1f).toDouble())
                put("set_at", pos.setAt)
            }
            tmp.writeText(json.toString())
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) tmp.delete()
            }
        }
    }

    fun delete(filename: String) {
        runCatching { fileFor(filename).delete() }
    }
}
