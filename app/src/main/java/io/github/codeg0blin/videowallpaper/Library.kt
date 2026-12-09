package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** One saved wallpaper: a video (already edited/compressed) or a GIF, stored in app storage. */
data class LibraryItem(
    val id: String,
    val createdAt: Long,
    val durationMs: Long,
    val isGif: Boolean,
    /** True for a copy made by editing another wallpaper (the original is kept). */
    val edited: Boolean = false,
    /** Name of the color look baked in, e.g. "Noir 60%"; null if none. */
    val lookName: String? = null,
    /** Name the user gave it; null = use [defaultName]. */
    val name: String? = null,
) {
    /** What the gallery shows: the user's name, else e.g. "Dec 9 · Noir 60%". */
    fun displayName(): String = name?.takeIf { it.isNotBlank() } ?: defaultName()

    fun defaultName(): String {
        val date = java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault()).format(java.util.Date(createdAt))
        return "$date · " + (lookName ?: if (isGif) "GIF" else "Video")
    }

    fun mediaFile(context: Context): File =
        File(Library.dir(context), if (isGif) "$id.gif" else "$id.mp4")

    fun thumbFile(context: Context): File = File(Library.dir(context), "$id.jpg")

    fun uri(context: Context): Uri = Uri.fromFile(mediaFile(context))
}

/**
 * The user's wallpaper gallery. Media files live in the app's private
 * storage (files/library), so the wallpaper never depends on file-picker
 * permissions that can be revoked, and deleting the original from the phone's
 * gallery doesn't break the wallpaper. The index is a small JSON file.
 * All functions are synchronous and cheap (a few KB of JSON); call from any
 * thread.
 */
object Library {
    private const val TAG = "Library"
    private const val INDEX_FILE = "library.json"
    private const val THUMB_WIDTH = 360
    private val lock = Any()

    fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "library").apply { mkdirs() }

    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    /** All items, newest first. Items whose media file has gone missing are skipped. */
    /**
     * All items in the order the user chose (see [PREF_SORT]). Auto-change,
     * the Quick Settings tile and double-tap step through this same order,
     * so "next" always means the next tile on screen.
     */
    fun list(context: Context): List<LibraryItem> = synchronized(lock) {
        sort(readIndex(context).filter { it.mediaFile(context).exists() }, sortMode(context))
    }

    const val PREF_SORT = "gallery_sort"
    const val SORT_NEWEST = "newest"
    const val SORT_OLDEST = "oldest"
    const val SORT_EDITED = "edited"

    fun sortMode(context: Context): String =
        prefs(context).getString(PREF_SORT, SORT_NEWEST) ?: SORT_NEWEST

    /** Pure sorting, unit-tested. Edited first: edited copies (newest first), then originals. */
    fun sort(items: List<LibraryItem>, mode: String): List<LibraryItem> = when (mode) {
        SORT_OLDEST -> items.sortedBy { it.createdAt }
        SORT_EDITED -> items.sortedWith(compareByDescending<LibraryItem> { it.edited }.thenByDescending { it.createdAt })
        else -> items.sortedByDescending { it.createdAt }
    }

    /** Renames [item]; a blank name goes back to the default name. */
    fun rename(context: Context, item: LibraryItem, newName: String) = synchronized(lock) {
        val clean = newName.trim().take(40).ifBlank { null }
        writeIndex(context, readIndex(context).map { if (it.id == item.id) it.copy(name = clean) else it })
    }

    fun add(context: Context, item: LibraryItem) = synchronized(lock) {
        val items = readIndex(context).filter { it.id != item.id } + item
        writeIndex(context, items)
    }

    /**
     * Deletes [item]'s files. If it was the active wallpaper, the newest
     * remaining item becomes active (or the selection is cleared if the
     * gallery is now empty). The selection is switched before the file is
     * deleted, so the wallpaper never tries to play a file that's gone.
     */
    fun remove(context: Context, item: LibraryItem) {
        synchronized(lock) {
            writeIndex(context, readIndex(context).filter { it.id != item.id })
        }
        val prefs = prefs(context)
        val uri = item.uri(context).toString()
        if (prefs.getString(VideoWallpaperService.PREF_VIDEO_URI_LOCK, null) == uri) {
            // Lock screen falls back to the home video.
            prefs.edit().remove(VideoWallpaperService.PREF_VIDEO_URI_LOCK).commit()
        }
        if (isActive(context, item)) {
            val next = list(context).firstOrNull()
            if (next != null) setActive(context, next)
            else prefs.edit().remove(VideoWallpaperService.PREF_VIDEO_URI).commit()
        }
        item.mediaFile(context).delete()
        item.thumbFile(context).delete()
    }

    /** The active wallpaper if it is a gallery item. */
    fun active(context: Context): LibraryItem? = list(context).firstOrNull { isActive(context, it) }

    fun isActive(context: Context, item: LibraryItem): Boolean =
        prefs(context).getString(VideoWallpaperService.PREF_VIDEO_URI, null) == item.uri(context).toString()

    /** True if [item] is what the lock screen plays (its own choice, or the home video). */
    fun isOnLock(context: Context, item: LibraryItem): Boolean {
        val p = prefs(context)
        val lock = p.getString(VideoWallpaperService.PREF_VIDEO_URI_LOCK, null)
            ?: p.getString(VideoWallpaperService.PREF_VIDEO_URI, null)
        return lock == item.uri(context).toString()
    }

    /** The gallery item on the lock screen, if any. */
    fun activeLock(context: Context): LibraryItem? = list(context).firstOrNull { isOnLock(context, it) }

    /** Puts [item] on the lock screen only. */
    fun setLock(context: Context, item: LibraryItem) {
        prefs(context).edit()
            .putString(VideoWallpaperService.PREF_VIDEO_URI_LOCK, item.uri(context).toString())
            .commit()
    }

    /** Makes [item] the home-screen wallpaper. The running wallpaper picks it up via its preference listener. */
    fun setActive(context: Context, item: LibraryItem) {
        prefs(context).edit()
            .putString(VideoWallpaperService.PREF_VIDEO_URI, item.uri(context).toString())
            .putLong(VideoWallpaperService.PREF_LAST_ROTATION_AT, System.currentTimeMillis())
            .commit()
    }

    /**
     * The item after the active one (wrapping around), for auto-rotation.
     * Null when there's nothing to rotate to.
     */
    fun nextAfterActive(context: Context): LibraryItem? {
        val items = list(context)
        if (items.size < 2) return null
        val current = items.indexOfFirst { isActive(context, it) }
        return items[(current + 1).mod(items.size)]
    }

    /** Writes a small JPEG thumbnail for [item]. Returns false if no frame could be read. */
    fun makeThumbnail(context: Context, item: LibraryItem): Boolean {
        val bitmap: Bitmap? = try {
            if (item.isGif) {
                BitmapFactory.decodeFile(item.mediaFile(context).absolutePath)
            } else {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(item.mediaFile(context).absolutePath)
                    r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally {
                    r.release()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Thumbnail failed", e)
            null
        }
        if (bitmap == null) return false
        val scaled = if (bitmap.width > THUMB_WIDTH) {
            val h = (bitmap.height.toLong() * THUMB_WIDTH / bitmap.width).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, THUMB_WIDTH, h, true)
        } else bitmap
        return try {
            FileOutputStream(item.thumbFile(context)).use {
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, it)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Writing thumbnail failed", e)
            false
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    private fun readIndex(context: Context): List<LibraryItem> {
        val f = File(dir(context), INDEX_FILE)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                LibraryItem(
                    id = o.getString("id"),
                    createdAt = o.optLong("createdAt"),
                    durationMs = o.optLong("durationMs"),
                    isGif = o.optBoolean("isGif"),
                    edited = o.optBoolean("edited"),
                    lookName = if (o.has("lookName")) o.optString("lookName") else null,
                    name = if (o.has("name")) o.optString("name") else null,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Library index unreadable", e)
            emptyList()
        }
    }

    private fun writeIndex(context: Context, items: List<LibraryItem>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("createdAt", it.createdAt)
                put("durationMs", it.durationMs)
                put("isGif", it.isGif)
                put("edited", it.edited)
                it.lookName?.let { n -> put("lookName", n) }
                it.name?.let { n -> put("name", n) }
            })
        }
        // Write to a temp file then rename, so a crash mid-write can't
        // leave a half-written (unreadable) index behind.
        val f = File(dir(context), INDEX_FILE)
        val tmp = File(dir(context), "$INDEX_FILE.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(f)) {
            f.writeText(arr.toString())
            tmp.delete()
        }
    }
}
