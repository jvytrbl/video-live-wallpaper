package io.github.codeg0blin.videowallpaper

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.codeg0blin.videowallpaper.databinding.ActivityGalleryBinding
import io.github.codeg0blin.videowallpaper.databinding.ItemGalleryBinding
import java.util.concurrent.Executors

/**
 * Every wallpaper the user has saved. Tap to make one the wallpaper,
 * long-press to delete. Also hosts the auto-change (rotation) setting.
 */
class GalleryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryBinding
    private lateinit var prefs: SharedPreferences
    private val adapter = GalleryAdapter()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val thumbCache = LruCache<String, Bitmap>(60)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PreferenceManager.getDefaultSharedPreferences(this)

        binding.galleryGrid.layoutManager = GridLayoutManager(this, 3)
        binding.galleryGrid.adapter = adapter

        updateRotateButton()
        binding.rotateButton.setOnClickListener { showRotateDialog() }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        val items = Library.list(this)
        adapter.submit(items)
        binding.emptyText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    // --- Auto-change -----------------------------------------------------

    private fun updateRotateButton() {
        val hours = prefs.getInt(VideoWallpaperService.PREF_ROTATE_HOURS, 0)
        binding.rotateButton.text = getString(R.string.rotate_button_format, rotateLabel(hours))
    }

    private fun rotateLabel(hours: Int): String =
        if (hours <= 0) getString(R.string.rotate_off)
        else resources.getQuantityString(R.plurals.rotate_every_hours, hours, hours)

    private fun showRotateDialog() {
        val current = prefs.getInt(VideoWallpaperService.PREF_ROTATE_HOURS, 0)
        val labels = ROTATE_CHOICES.map { rotateLabel(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rotate_dialog_title)
            .setSingleChoiceItems(labels, ROTATE_CHOICES.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                val hours = ROTATE_CHOICES[which]
                prefs.edit()
                    .putInt(VideoWallpaperService.PREF_ROTATE_HOURS, hours)
                    // Count the interval from now.
                    .putLong(VideoWallpaperService.PREF_LAST_ROTATION_AT, System.currentTimeMillis())
                    .apply()
                updateRotateButton()
                if (hours > 0 && Library.list(this).size < 2) {
                    Toast.makeText(this, R.string.rotate_needs_two, Toast.LENGTH_LONG).show()
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // --- Items -----------------------------------------------------------

    private fun onItemTapped(item: LibraryItem) {
        if (Library.isActive(this, item)) {
            finish()
            return
        }
        Library.setActive(this, item)
        Toast.makeText(this, R.string.wallpaper_changed, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun onItemLongPressed(item: LibraryItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(R.string.delete_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                Library.remove(this, item)
                thumbCache.remove(item.id)
                reload()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun loadThumb(item: LibraryItem, target: ItemGalleryBinding) {
        target.thumb.tag = item.id
        thumbCache.get(item.id)?.let {
            target.thumb.setImageBitmap(it)
            return
        }
        target.thumb.setImageDrawable(null)
        io.execute {
            var bmp = BitmapFactory.decodeFile(item.thumbFile(this).absolutePath)
            if (bmp == null && Library.makeThumbnail(this, item)) {
                bmp = BitmapFactory.decodeFile(item.thumbFile(this).absolutePath)
            }
            if (bmp != null) {
                main.post {
                    thumbCache.put(item.id, bmp)
                    if (target.thumb.tag == item.id) target.thumb.setImageBitmap(bmp)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    private inner class GalleryAdapter : RecyclerView.Adapter<GalleryAdapter.Holder>() {
        private var items: List<LibraryItem> = emptyList()

        fun submit(newItems: List<LibraryItem>) {
            items = newItems
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

        inner class Holder(val b: ItemGalleryBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemGalleryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val b = holder.b
            val active = Library.isActive(this@GalleryActivity, item)
            b.activeBorder.visibility = if (active) View.VISIBLE else View.GONE
            when {
                active -> {
                    b.badge.visibility = View.VISIBLE
                    b.badge.setText(R.string.badge_current)
                }
                item.isGif -> {
                    b.badge.visibility = View.VISIBLE
                    b.badge.setText(R.string.badge_gif)
                }
                else -> b.badge.visibility = View.GONE
            }
            b.durationText.text = "%.1fs".format(item.durationMs / 1000f)
            b.durationText.visibility = if (item.durationMs > 0) View.VISIBLE else View.GONE
            loadThumb(item, b)
            b.root.setOnClickListener { onItemTapped(item) }
            b.root.setOnLongClickListener {
                onItemLongPressed(item)
                true
            }
        }
    }

    companion object {
        private val ROTATE_CHOICES = listOf(0, 1, 3, 6, 12, 24)
    }
}
