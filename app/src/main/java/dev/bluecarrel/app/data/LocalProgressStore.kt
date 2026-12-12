package dev.bluecarrel.app.data

import org.json.JSONObject
import java.io.File

/**
 * Standalone kosync-format reading progress store.
 *
 * When neither CWA kosync nor Kobo is connected, Bluecarrel becomes the source
 * of truth for reading progress, storing rows in exact kosync JSON shape keyed
 * by canonical book ID (ASIN -> ISBN-13 -> Calibre UUID -> partial MD5).
 *
 * Also supports exporting/merging with a portable `.bluecarrel-progress.json`
 * stored inside a connected cloud folder (Dropbox / OneDrive / Google Drive / SAF)
 * so multiple devices stay in sync without any server.
 */
class LocalProgressStore(private val file: File) {

    @Synchronized
    fun all(): Map<String, Progress> {
        if (!file.exists() || file.length() == 0L) return emptyMap()
        return parseJson(runCatching { file.readText() }.getOrDefault(""))
    }

    @Synchronized
    fun get(vararg candidateKeys: String?): Progress? {
        val map = all()
        var best: Progress? = null
        for (raw in candidateKeys) {
            val k = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val hit = map[k] ?: continue
            if (best == null || hit.ageStamp > best.ageStamp) best = hit
        }
        return best
    }

    @Synchronized
    fun put(
        documentKey: String,
        percentage: Float,
        device: String,
        rawProgress: String,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
    ): Progress {
        val map = all().toMutableMap()
        val entry = Progress(
            document = documentKey,
            percentage = percentage.coerceIn(0f, 1f),
            device = device.ifBlank { APP_HOST_NAME },
            timestamp = timestampSec,
            raw = rawProgress,
        )
        map[documentKey] = entry
        writeAll(map)
        return entry
    }

    /**
     * Merges remote `.bluecarrel-progress.json` entries into this local store
     * (newest `ageStamp` wins per key) and returns the merged JSON string to
     * write back if local entries were newer.
     */
    @Synchronized
    fun mergeRemoteJson(remoteJson: String): Pair<Map<String, Progress>, Boolean> {
        val local = all().toMutableMap()
        val remote = parseJson(remoteJson)
        var remoteNeedsUpdate = false
        var localChanged = false

        for ((key, r) in remote) {
            val l = local[key]
            if (l == null || r.ageStamp > l.ageStamp) {
                local[key] = r
                localChanged = true
            } else if (l.ageStamp > r.ageStamp) {
                remoteNeedsUpdate = true
            }
        }
        for (key in local.keys) {
            if (key !in remote) remoteNeedsUpdate = true
        }
        if (localChanged) writeAll(local)
        return local to remoteNeedsUpdate
    }

    @Synchronized
    fun exportJson(): String = serializeJson(all())

    private fun writeAll(map: Map<String, Progress>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
            tmp.writeText(serializeJson(map))
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    companion object {
        const val CLOUD_PROGRESS_FILENAME = ".bluecarrel-progress.json"

        fun parseJson(jsonText: String): Map<String, Progress> {
            if (jsonText.isBlank()) return emptyMap()
            val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyMap()
            val entries = root.optJSONObject("entries") ?: root
            val out = LinkedHashMap<String, Progress>()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val doc = keys.next()
                val obj = entries.optJSONObject(doc) ?: continue
                out[doc] = Progress(
                    document = obj.optString("document").ifBlank { doc },
                    percentage = obj.optDouble("percentage", 0.0).toFloat().coerceIn(0f, 1f),
                    device = obj.optString("device", "unknown"),
                    timestamp = obj.optLong("timestamp", 0L),
                    raw = obj.optString("progress").orEmpty(),
                )
            }
            return out
        }

        fun serializeJson(map: Map<String, Progress>): String {
            val entries = JSONObject()
            for ((key, p) in map) {
                entries.put(
                    key,
                    JSONObject()
                        .put("document", p.document)
                        .put("percentage", p.percentage.toDouble())
                        .put("device", p.device)
                        .put("timestamp", p.timestamp)
                        .put("progress", p.raw),
                )
            }
            return JSONObject()
                .put("version", 1)
                .put("format", "kosync")
                .put("entries", entries)
                .toString(2)
        }
    }
}
