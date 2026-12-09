package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.net.Uri
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backs up the whole gallery (videos, GIFs, thumbnails, index) plus the
 * app's settings into one .zip file the user saves anywhere (Files, Google
 * Drive...), and merges such a file back in.
 *
 * Restore treats the file as untrusted: only entries with the exact names a
 * backup writes are read, ids must be short plain tokens, and sizes are
 * capped, so a damaged or hostile file can't write outside the gallery
 * folder or fill the disk.
 */
object Backup {
    private const val FORMAT = 1
    private const val MANIFEST = "livepaper-backup.json"
    private const val MAX_ENTRY_BYTES = 600L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    internal val MEDIA_ENTRY = Regex("media/([A-Za-z0-9_-]{1,64})\\.(mp4|gif|jpg)")

    private val PREF_KEYS_FLOAT = listOf(VideoWallpaperService.PREF_PLAYBACK_SPEED)
    private val PREF_KEYS_INT = listOf(VideoWallpaperService.PREF_SCALING_MODE, VideoWallpaperService.PREF_ROTATE_HOURS)
    private val PREF_KEYS_STRING = listOf(VideoWallpaperService.PREF_PLAY_MODE, VideoWallpaperService.PREF_DOUBLE_TAP, Library.PREF_SORT)
    private val PREF_KEYS_BOOL = listOf(VideoWallpaperService.PREF_SMOOTH_LOOP)

    data class Result(val added: Int, val skipped: Int)

    /** Writes the backup to [dest]. Returns the number of wallpapers saved. */
    @Throws(IOException::class)
    fun export(context: Context, dest: Uri): Int {
        val items = Library.list(context)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val manifest = JSONObject().apply {
            put("format", FORMAT)
            put("createdAt", System.currentTimeMillis())
            put("activeId", Library.active(context)?.id ?: JSONObject.NULL)
            if (prefs.contains(VideoWallpaperService.PREF_VIDEO_URI_LOCK)) {
                put("activeLockId", Library.activeLock(context)?.id ?: JSONObject.NULL)
            }
            put("items", JSONArray().apply {
                items.forEach {
                    put(JSONObject().apply {
                        put("id", it.id)
                        put("createdAt", it.createdAt)
                        put("durationMs", it.durationMs)
                        put("isGif", it.isGif)
                        put("edited", it.edited)
                        it.lookName?.let { n -> put("lookName", n) }
                        it.name?.let { n -> put("name", n) }
                    })
                }
            })
            put("settings", JSONObject().apply {
                PREF_KEYS_FLOAT.forEach { k -> if (prefs.contains(k)) put(k, prefs.getFloat(k, 1f).toDouble()) }
                PREF_KEYS_INT.forEach { k -> if (prefs.contains(k)) put(k, prefs.getInt(k, 0)) }
                PREF_KEYS_STRING.forEach { k -> prefs.getString(k, null)?.let { put(k, it) } }
                PREF_KEYS_BOOL.forEach { k -> if (prefs.contains(k)) put(k, prefs.getBoolean(k, false)) }
            })
        }
        val out = context.contentResolver.openOutputStream(dest, "w") ?: throw IOException("Can't write backup")
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest.toString(2).toByteArray())
            zip.closeEntry()
            for (item in items) {
                val media = item.mediaFile(context)
                zip.putNextEntry(ZipEntry("media/" + media.name))
                media.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                val thumb = item.thumbFile(context)
                if (thumb.exists()) {
                    zip.putNextEntry(ZipEntry("media/" + thumb.name))
                    thumb.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        return items.size
    }

    /**
     * Merges a backup: adds wallpapers not already in the gallery (same id =
     * duplicate, skipped), applies the backup's settings, and keeps the
     * current wallpaper (the backup's active one is used only if none is set).
     */
    @Throws(IOException::class)
    fun restore(context: Context, src: Uri): Result {
        val dir = Library.dir(context)
        val existing = Library.list(context).map { it.id }.toSet()
        val staging = File(context.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        var manifest: JSONObject? = null
        var total = 0L
        try {
            val input = context.contentResolver.openInputStream(src) ?: throw IOException("Can't read backup")
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.isDirectory) continue
                    if (e.name == MANIFEST) {
                        val bytes = readCapped(zip, 2L * 1024 * 1024)
                        manifest = JSONObject(String(bytes))
                        continue
                    }
                    val m = MEDIA_ENTRY.matchEntire(e.name) ?: continue // ignore anything unexpected
                    if (m.groupValues[1] in existing) continue
                    val target = File(staging, "${m.groupValues[1]}.${m.groupValues[2]}")
                    target.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var n: Int
                        var size = 0L
                        while (zip.read(buf).also { n = it } > 0) {
                            size += n
                            total += n
                            if (size > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) throw IOException("Backup entry too large")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            val man = manifest ?: throw IOException("Not a LivePaper backup")
            if (man.optInt("format", 0) != FORMAT) throw IOException("Unsupported backup version")

            var added = 0
            var skipped = 0
            val items = man.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (!ID.matches(id) || id in existing) { skipped++; continue }
                val isGif = o.optBoolean("isGif")
                val media = File(staging, if (isGif) "$id.gif" else "$id.mp4")
                if (!media.exists()) { skipped++; continue }
                val item = LibraryItem(
                    id = id,
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    durationMs = o.optLong("durationMs"),
                    isGif = isGif,
                    edited = o.optBoolean("edited"),
                    lookName = if (o.has("lookName")) o.optString("lookName").take(60) else null,
                    name = if (o.has("name")) o.optString("name").take(40) else null,
                )
                moveInto(media, item.mediaFile(context))
                File(staging, "$id.jpg").takeIf { it.exists() }?.let { moveInto(it, item.thumbFile(context)) }
                if (!item.thumbFile(context).exists()) Library.makeThumbnail(context, item)
                Library.add(context, item)
                added++
            }

            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val settings = man.optJSONObject("settings")
            if (settings != null) {
                val edit = prefs.edit()
                PREF_KEYS_FLOAT.forEach { k -> if (settings.has(k)) edit.putFloat(k, settings.optDouble(k, 1.0).toFloat().coerceIn(0.25f, 2f)) }
                PREF_KEYS_INT.forEach { k -> if (settings.has(k)) edit.putInt(k, settings.optInt(k)) }
                PREF_KEYS_STRING.forEach { k -> if (settings.has(k)) edit.putString(k, settings.optString(k).take(20)) }
                PREF_KEYS_BOOL.forEach { k -> if (settings.has(k)) edit.putBoolean(k, settings.optBoolean(k)) }
                edit.apply()
            }
            if (Library.active(context) == null && prefs.getString(VideoWallpaperService.PREF_VIDEO_URI, null) == null) {
                val activeId = man.optString("activeId")
                Library.list(context).firstOrNull { it.id == activeId }?.let { Library.setActive(context, it) }
            }
            if (!prefs.contains(VideoWallpaperService.PREF_VIDEO_URI_LOCK) && man.has("activeLockId")) {
                val lockId = man.optString("activeLockId")
                Library.list(context).firstOrNull { it.id == lockId }?.let { Library.setLock(context, it) }
            }
            dir.mkdirs()
            return Result(added, skipped)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun readCapped(zip: ZipInputStream, cap: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var n: Int
        while (zip.read(buf).also { n = it } > 0) {
            out.write(buf, 0, n)
            if (out.size() > cap) throw IOException("Backup manifest too large")
        }
        return out.toByteArray()
    }

    private fun moveInto(from: File, to: File) {
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }
}
