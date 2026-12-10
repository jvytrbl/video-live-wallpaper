package io.github.codeg0blin.videowallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RenderEffect
import android.graphics.Shader
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import io.github.codeg0blin.videowallpaper.databinding.ActivityMainBinding
import io.github.codeg0blin.videowallpaper.databinding.ItemAddBinding
import io.github.codeg0blin.videowallpaper.databinding.ItemGalleryBinding
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Home screen: the current wallpaper (styled like a lock screen) with Edit,
 * Speed and Apply, the wallpaper gallery as a grid, and auto-change. Rarely
 * used options live in bottom sheets. Glass look: the background is a
 * blurred copy of the current wallpaper and the panels are translucent.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private lateinit var gifPreview: GifPreview

    /** URI currently shown in the preview card (gallery file or legacy pick). */
    private var shownUri: String? = null
    private var showingGif = false
    private var previewPlayer: MediaPlayer? = null
    private var currentSpeed = VideoWallpaperService.DEFAULT_SPEED

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val thumbCache = LruCache<String, Bitmap>(80)
    private val adapter = GridAdapter()
    private var items: List<LibraryItem> = emptyList()

    /** The gallery item being previewed. Tapping a tile only selects; Apply applies. */
    private var selectedId: String? = null

    private val speedWrite = Runnable {
        prefs.edit().putFloat(VideoWallpaperService.PREF_PLAYBACK_SPEED, currentSpeed).apply()
    }

    private val pickLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) onPicked(uri)
        }

    private val pickManyLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            when {
                uris.isEmpty() -> Unit
                uris.size < 2 -> Toast.makeText(this, R.string.combine_need_two, Toast.LENGTH_SHORT).show()
                else -> showCombineSheet(uris)
            }
        }

    private val backupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) runBackup(uri)
        }

    private val restoreLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) runRestore(uri)
        }

    private var combiner: Combiner? = null

    /** After saving in the editor: select the new wallpaper; "Save & use" asks Home / Lock / Both. */
    private val editorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data ?: return@registerForActivityResult
            val id = data.getStringExtra(EditorActivity.EXTRA_RESULT_ITEM_ID) ?: return@registerForActivityResult
            selectedId = id
            refresh()
            binding.scroll.smoothScrollTo(0, 0)
            if (data.getBooleanExtra(EditorActivity.EXTRA_RESULT_APPLY, false)) {
                items.firstOrNull { it.id == id }?.let { showApplySheet(it) }
            }
        }

    private val previewLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data ?: return@registerForActivityResult
            val id = data.getStringExtra(PreviewActivity.EXTRA_ITEM_ID) ?: return@registerForActivityResult
            // Follow what was being viewed in full screen.
            selectedId = id
            refresh()
            if (data.getBooleanExtra(PreviewActivity.EXTRA_APPLY, false)) {
                items.firstOrNull { it.id == id }?.let { showApplySheet(it) }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        gifPreview = GifPreview(binding.previewGif)
        // VideoView asks for audio focus by default whenever it starts, which
        // pauses music apps even though our previews are muted. Never ask.
        binding.previewVideo.setAudioFocusRequest(android.media.AudioManager.AUDIOFOCUS_NONE)
        currentSpeed = prefs.getFloat(VideoWallpaperService.PREF_PLAYBACK_SPEED, VideoWallpaperService.DEFAULT_SPEED)

        // Draw behind the status/navigation bars, keeping content clear of them.
        ViewCompat.setOnApplyWindowInsetsListener(binding.content) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top + dp(12), bottom = bars.bottom + dp(24))
            insets
        }

        binding.grid.layoutManager = GridLayoutManager(this, 4)
        binding.grid.adapter = adapter
        binding.previewFrame.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) sizeVideoPreview()
        }

        binding.settingsButton.setOnClickListener { showSettingsSheet() }
        binding.editButton.setOnClickListener { editCurrent() }
        binding.speedButton.setOnClickListener { showSpeedSheet() }
        binding.applyButton.setOnClickListener { applyWallpaper() }
        binding.autoRow.setOnClickListener { showAutoSheet() }
        binding.titleText.setOnLongClickListener { shareDiagnosticLog(); true }
        binding.countText.setOnClickListener { showSortSheet() }
        binding.heroCard.setOnClickListener { openFullPreview() }
        Combiner.cleanUp(this)
        CrashReports.pending(this)?.let { showCrashPrompt(it) }
    }

    /** After a crash: offer to share the saved report (never sent automatically). */
    private fun showCrashPrompt(report: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.crash_title)
            .setMessage(R.string.crash_message)
            .setPositiveButton(R.string.crash_share) { _, _ ->
                CrashReports.clear(this)
                val text = report + "\n\n--- Recent log ---\n" + DiagLog.dump(this)
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(send, getString(R.string.crash_share)))
            }
            .setNegativeButton(R.string.crash_dismiss) { _, _ -> CrashReports.clear(this) }
            .setCancelable(false)
            .show()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (showingGif) gifPreview.start()
        else if (shownUri != null && !binding.previewVideo.isPlaying) binding.previewVideo.start()
    }

    override fun onPause() {
        super.onPause()
        gifPreview.pause()
        if (binding.previewVideo.isPlaying) binding.previewVideo.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        gifPreview.release()
        combiner?.cancel()
        main.removeCallbacksAndMessages(null)
        io.shutdown()
    }

    // --- State -----------------------------------------------------------

    private fun selectedUri(): String? =
        prefs.getString(VideoWallpaperService.PREF_VIDEO_URI, null)?.takeIf { uriStillUsable(it) }

    private fun uriStillUsable(s: String): Boolean = try {
        val uri = Uri.parse(s)
        if (uri.scheme == "file") File(uri.path ?: "").exists()
        else contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    } catch (e: Exception) {
        false
    }

    private fun isLive(): Boolean = homeLive()

    /** LivePaper is running on the home screen. */
    private fun homeLive(): Boolean = try {
        WallpaperManager.getInstance(this).wallpaperInfo?.packageName == packageName
    } catch (e: Exception) {
        false
    }

    /** LivePaper runs on the lock screen as its own instance (Android 14+), so it can show a different video. */
    private fun lockSeparate(): Boolean = Build.VERSION.SDK_INT >= 34 && try {
        WallpaperManager.getInstance(this).getWallpaperInfo(WallpaperManager.FLAG_LOCK)?.packageName == packageName
    } catch (e: Exception) {
        false
    }

    /** What the lock screen is actually playing (its own video only if it has its own instance). */
    private fun lockShownUri(): String? {
        val home = prefs.getString(VideoWallpaperService.PREF_VIDEO_URI, null)
        return if (lockSeparate()) prefs.getString(VideoWallpaperService.PREF_VIDEO_URI_LOCK, null) ?: home else home
    }

    private fun lockLive(): Boolean = lockSeparate() || (homeLive() && lockSharesHome())

    /** On Android 14+ the lock screen may have its own (non-LivePaper) wallpaper; before that it follows home. */
    private fun lockSharesHome(): Boolean = Build.VERSION.SDK_INT < 34 || try {
        WallpaperManager.getInstance(this).getWallpaperInfo(WallpaperManager.FLAG_LOCK) == null &&
            WallpaperManager.getInstance(this).getWallpaperId(WallpaperManager.FLAG_LOCK) < 0
    } catch (e: Exception) {
        true
    }

    private fun onHome(uri: String?) = uri != null && uri == selectedUri() && homeLive()
    private fun onLock(uri: String?) = uri != null && uri == lockShownUri() && lockLive()

    /** Re-reads everything (gallery, selection, live state) and updates the screen. */
    private fun refresh() {
        items = Library.list(this)
        val homeUri = selectedUri()
        val homeItem = items.firstOrNull { it.uri(this).toString() == homeUri }
        val sel = items.firstOrNull { it.id == selectedId } ?: homeItem
        selectedId = sel?.id
        // Preview the selected item (or a legacy pick that isn't in the gallery).
        val showUri = sel?.uri(this)?.toString() ?: homeUri

        if (showUri != shownUri) {
            shownUri = showUri
            if (showUri == null) showNoSelection() else showPreview(Uri.parse(showUri))
        }
        updateBackground(sel)

        val home = onHome(showUri)
        val lock = onLock(showUri)
        binding.liveDot.setBackgroundResource(if (home || lock) R.drawable.dot_live else R.drawable.dot_off)
        binding.liveText.setText(when {
            home && lock -> R.string.live_both
            home -> R.string.live_home
            lock -> R.string.live_lock
            else -> R.string.live_not_applied
        })
        binding.livePill.visibility = if (showUri != null) View.VISIBLE else View.GONE
        if (home && lock) {
            binding.applyButton.setText(R.string.action_applied)
            binding.applyButton.setBackgroundResource(R.drawable.bg_glass)
            binding.applyButton.setTextColor(0xFF7DFFB8.toInt())
        } else {
            binding.applyButton.setText(R.string.action_apply)
            binding.applyButton.setBackgroundResource(R.drawable.bg_accent_glass)
            binding.applyButton.setTextColor(0xFFFFFFFF.toInt())
        }

        if (sel != null) {
            binding.editedPill.visibility = View.VISIBLE
            binding.editedPill.text = sel.displayName()
        } else {
            binding.editedPill.visibility = View.GONE
        }

        binding.speedButton.text = getString(R.string.action_speed_format, speedLabel(currentSpeed))
        binding.countText.text = getString(R.string.count_sort_format, items.size, sortLabel(Library.sortMode(this)))
        binding.autoValue.text = rotateLabel(prefs.getInt(VideoWallpaperService.PREF_ROTATE_HOURS, 0)) + "  ›"
        adapter.notifyDataSetChanged()
    }

    private fun speedLabel(s: Float) = String.format(java.util.Locale.US, "%.2fx", s)

    private fun rotateLabel(hours: Int): String =
        if (hours <= 0) getString(R.string.rotate_off)
        else resources.getQuantityString(R.plurals.rotate_every_hours, hours, hours)

    /** Blurred copy of the current wallpaper's thumbnail behind everything. */
    private fun updateBackground(current: LibraryItem?) {
        if (current == null) {
            binding.bgImage.setImageDrawable(null)
            return
        }
        loadThumb(current) { bmp ->
            if (Build.VERSION.SDK_INT >= 31) {
                binding.bgImage.setImageBitmap(bmp)
                binding.bgImage.setRenderEffect(RenderEffect.createBlurEffect(70f, 70f, Shader.TileMode.CLAMP))
            } else {
                // Older Android: a tiny copy scaled up with filtering reads as a blur.
                binding.bgImage.setImageBitmap(Bitmap.createScaledBitmap(bmp, 12, max(1, 12 * bmp.height / bmp.width), true))
            }
        }
    }

    private fun loadThumb(item: LibraryItem, onLoaded: (Bitmap) -> Unit) {
        thumbCache.get(item.id)?.let { onLoaded(it); return }
        io.execute {
            var bmp = BitmapFactory.decodeFile(item.thumbFile(this).absolutePath)
            if (bmp == null && Library.makeThumbnail(this, item)) {
                bmp = BitmapFactory.decodeFile(item.thumbFile(this).absolutePath)
            }
            if (bmp != null) main.post {
                thumbCache.put(item.id, bmp)
                if (!isDestroyed) onLoaded(bmp)
            }
        }
    }

    // --- Preview card ----------------------------------------------------

    private fun showNoSelection() {
        showingGif = false
        gifPreview.stop()
        binding.previewVideo.stopPlayback()
        previewPlayer = null
        binding.previewVideo.visibility = View.GONE
        binding.previewGif.visibility = View.GONE
        binding.noVideoText.visibility = View.VISIBLE
    }

    private fun showPreview(uri: Uri) {
        binding.noVideoText.visibility = View.GONE
        if (GifFiles.looksLikeGif(contentResolver, uri)) {
            gifPreview.load(contentResolver, uri) { ok ->
                if (!ok) return@load
                showingGif = true
                binding.previewVideo.stopPlayback()
                binding.previewVideo.visibility = View.GONE
                previewPlayer = null
                binding.previewGif.visibility = View.VISIBLE
                gifPreview.setSpeed(currentSpeed)
                gifPreview.start()
            }
            return
        }
        showingGif = false
        gifPreview.stop()
        binding.previewGif.visibility = View.GONE
        binding.previewVideo.visibility = View.VISIBLE
        binding.previewVideo.setVideoURI(uri)
        binding.previewVideo.setOnPreparedListener { mp ->
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            previewPlayer = mp
            sizeVideoPreview()
            binding.previewVideo.start()
            applySpeedToPreview(currentSpeed)
        }
    }

    /** Sizes the VideoView to cover the card (centre crop); the card clips the rest. */
    private fun sizeVideoPreview() {
        val player = previewPlayer ?: return
        val vw = try { player.videoWidth } catch (e: IllegalStateException) { 0 }
        val vh = try { player.videoHeight } catch (e: IllegalStateException) { 0 }
        val fw = binding.previewFrame.width
        val fh = binding.previewFrame.height
        if (vw <= 0 || vh <= 0 || fw <= 0 || fh <= 0) return
        val scale = max(fw.toFloat() / vw, fh.toFloat() / vh)
        val params = binding.previewVideo.layoutParams as FrameLayout.LayoutParams
        params.width = (vw * scale).roundToInt()
        params.height = (vh * scale).roundToInt()
        params.gravity = Gravity.CENTER
        binding.previewVideo.layoutParams = params
    }

    private fun applySpeedToPreview(speed: Float) {
        val p = previewPlayer ?: return
        try {
            if (!p.isPlaying) p.start()
            p.playbackParams = PlaybackParams().setSpeed(speed)
        } catch (e: IllegalStateException) {
            // Mid-teardown; the next prepare applies it.
        }
    }

    // --- Actions ---------------------------------------------------------

    private fun editCurrent() {
        val sel = items.firstOrNull { it.id == selectedId }
        if (sel != null) { editItem(sel); return }
        val legacy = selectedUri()
        if (legacy != null) { openEditor(Uri.parse(legacy), fromItem = false); return }
        Toast.makeText(this, R.string.add_first, Toast.LENGTH_SHORT).show()
        pickLauncher.launch(arrayOf("video/*", "image/gif"))
    }

    private fun editItem(item: LibraryItem) {
        if (item.isGif) {
            Toast.makeText(this, R.string.gif_not_editable, Toast.LENGTH_SHORT).show()
            return
        }
        openEditor(item.uri(this), fromItem = true)
    }

    private fun openEditor(uri: Uri, fromItem: Boolean) {
        editorLauncher.launch(
            Intent(this, EditorActivity::class.java)
                .setData(uri)
                .putExtra(EditorActivity.EXTRA_FROM_ITEM, fromItem)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }

    private fun applyWallpaper() {
        val sel = items.firstOrNull { it.id == selectedId }
        if (sel != null) { showApplySheet(sel); return }
        // Legacy pick (not in the gallery): can only be the home/lock-shared wallpaper.
        if (selectedUri() == null) {
            Toast.makeText(this, R.string.select_video_first, Toast.LENGTH_SHORT).show()
            return
        }
        if (homeLive()) Toast.makeText(this, R.string.already_applied, Toast.LENGTH_SHORT).show()
        else launchPicker(VideoWallpaperService::class.java, R.string.picker_hint_home)
    }

    /** Opens Android's live-wallpaper preview for one of our two picker entries. */
    private fun launchPicker(cls: Class<*>, hint: Int) {
        Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(this, cls))
        if (intent.resolveActivity(packageManager) != null) startActivity(intent)
        else Toast.makeText(this, R.string.error_live_wallpaper_unavailable, Toast.LENGTH_LONG).show()
    }

    /** Apply the selected wallpaper to the home screen, the lock screen, or both. */
    private fun showApplySheet(item: LibraryItem) = sheet(R.layout.sheet_options) { v, d ->
        v.findViewById<TextView>(R.id.sheetTitle).text = getString(R.string.apply_title, item.displayName())
        val list = v.findViewById<ViewGroup>(R.id.optionList)
        val uri = item.uri(this).toString()
        val onH = onHome(uri)
        val onL = onLock(uri)
        val rows = listOf(
            Triple(R.string.apply_home, onH, "home"),
            Triple(R.string.apply_lock, onL, "lock"),
            Triple(R.string.apply_both, onH && onL, "both"),
        )
        for ((label, done, target) in rows) {
            val row = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
            row.text = if (done) getString(label) + "  ✓" else getString(label)
            if (target == "both") row.setBackgroundResource(R.drawable.bg_accent_glass)
            row.setOnClickListener { d.dismiss(); applyTo(item, target) }
            list.addView(row)
        }
        val note = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
        note.setText(R.string.apply_note)
        note.background = null
        note.isClickable = false
        note.textSize = 12f
        note.setTextColor(0xB8FFFFFF.toInt())
        list.addView(note)
    }

    private fun applyTo(item: LibraryItem, target: String) {
        when (target) {
            "home" -> {
                Library.setActive(this, item)
                if (homeLive()) toastApplied(R.string.applied_home)
                else launchPicker(VideoWallpaperService::class.java, R.string.picker_hint_home)
            }
            "lock" -> {
                if (Build.VERSION.SDK_INT < 34) {
                    Toast.makeText(this, R.string.lock_needs_14, Toast.LENGTH_LONG).show()
                    return
                }
                Library.setLock(this, item)
                if (lockSeparate()) toastApplied(R.string.applied_lock)
                else launchPicker(LockScreenWallpaperService::class.java, R.string.picker_hint_lock)
            }
            else -> {
                Library.setActive(this, item)
                Library.setLock(this, item)
                when {
                    !homeLive() -> launchPicker(VideoWallpaperService::class.java, R.string.picker_hint_both)
                    else -> toastApplied(R.string.applied_both)
                }
            }
        }
        refresh()
    }

    private fun toastApplied(msg: Int) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun onPicked(uri: Uri) {
        if (GifFiles.looksLikeGif(contentResolver, uri)) askGifDestination(uri) else openEditor(uri, fromItem = false)
    }

    /** GIFs skip the editor, so ask here: just add, or add and use. */
    private fun askGifDestination(uri: Uri) = sheet(R.layout.sheet_options) { v, d ->
        v.findViewById<TextView>(R.id.sheetTitle).setText(R.string.gif_sheet_title)
        val list = v.findViewById<ViewGroup>(R.id.optionList)
        for ((label, useNow) in listOf(R.string.add_to_gallery to false, R.string.add_and_use to true)) {
            val row = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
            row.setText(label)
            if (useNow) row.setBackgroundResource(R.drawable.bg_accent_glass)
            row.setOnClickListener { d.dismiss(); importGif(uri, useNow) }
            list.addView(row)
        }
    }

    /** GIFs aren't edited: validated, then copied into the gallery as-is. */
    private fun importGif(uri: Uri, useNow: Boolean) {
        Toast.makeText(this, R.string.importing_gif, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        io.execute {
            val item = LibraryItem(Library.newId(), System.currentTimeMillis(), 0L, isGif = true)
            val ok = try {
                val bytes = GifFiles.readBytes(app.contentResolver, uri)
                GifDecoder.parse(bytes)
                item.mediaFile(app).writeBytes(bytes)
                Library.makeThumbnail(app, item)
                Library.add(app, item)
                true
            } catch (e: Throwable) {
                item.mediaFile(app).delete()
                item.thumbFile(app).delete()
                false
            }
            main.post {
                if (isDestroyed) return@post
                if (ok) {
                    if (useNow) Library.setActive(app, item)
                    Toast.makeText(this, if (useNow) R.string.gif_added else R.string.added_to_gallery, Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    Toast.makeText(this, R.string.error_gif_unusable, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openFullPreview() {
        val intent = Intent(this, PreviewActivity::class.java)
        val sel = items.firstOrNull { it.id == selectedId }
        when {
            sel != null -> intent.putExtra(PreviewActivity.EXTRA_ITEM_ID, sel.id)
            selectedUri() != null -> intent.data = Uri.parse(selectedUri())
            else -> return
        }
        previewLauncher.launch(intent)
    }

    /** Tapping a tile only previews it; nothing changes until Apply. */
    private fun selectItem(item: LibraryItem) {
        if (selectedId == item.id) return
        selectedId = item.id
        refresh()
        binding.scroll.smoothScrollTo(0, 0)
    }

    private fun confirmDelete(item: LibraryItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(R.string.delete_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                Library.remove(this, item)
                thumbCache.remove(item.id)
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun shareDiagnosticLog() {
        val text = "LivePaper ${appVersionName()} diagnostic log\n" +
                "Android ${Build.VERSION.RELEASE}, ${Build.MODEL}\n\n" + DiagLog.dump(this)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, getString(R.string.share_log)))
    }

    @Suppress("DEPRECATION")
    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }

    // --- Bottom sheets ---------------------------------------------------

    /** A glass bottom sheet; on Android 12+ the screen behind it is blurred for real. */
    private fun sheet(layout: Int, bind: (View, BottomSheetDialog) -> Unit) {
        val dialog = BottomSheetDialog(this, R.style.GlassSheetDialog)
        val view = layoutInflater.inflate(layout, null)
        bind(view, dialog)
        dialog.setContentView(view)
        if (Build.VERSION.SDK_INT >= 31 && windowManager.isCrossWindowBlurEnabled) {
            dialog.window?.let { w ->
                w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                w.attributes = w.attributes.apply { blurBehindRadius = dp(24) }
            }
        }
        dialog.show()
    }

    private fun showSpeedSheet() = sheet(R.layout.sheet_speed) { v, _ ->
        val slider = v.findViewById<Slider>(R.id.speedSlider)
        val label = v.findViewById<TextView>(R.id.speedValue)
        slider.value = (Math.round(currentSpeed * 20f) / 20f).coerceIn(0.25f, 2f)
        label.text = speedLabel(slider.value)
        slider.addOnChangeListener { _, value, fromUser ->
            label.text = speedLabel(value)
            if (!fromUser) return@addOnChangeListener
            currentSpeed = value
            applySpeedToPreview(value)
            gifPreview.setSpeed(value)
            binding.speedButton.text = getString(R.string.action_speed_format, speedLabel(value))
            // Debounced: the wallpaper re-applies speed on each write.
            main.removeCallbacks(speedWrite)
            main.postDelayed(speedWrite, 400)
        }
    }

    private fun showAutoSheet() = sheet(R.layout.sheet_options) { v, d ->
        v.findViewById<TextView>(R.id.sheetTitle).setText(R.string.rotate_dialog_title)
        val list = v.findViewById<ViewGroup>(R.id.optionList)
        val current = prefs.getInt(VideoWallpaperService.PREF_ROTATE_HOURS, 0)
        for (hours in listOf(0, 1, 3, 6, 12, 24)) {
            val row = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
            row.text = rotateLabel(hours)
            if (hours == current) row.setBackgroundResource(R.drawable.bg_accent_glass)
            row.setOnClickListener {
                prefs.edit()
                    .putInt(VideoWallpaperService.PREF_ROTATE_HOURS, hours)
                    .putLong(VideoWallpaperService.PREF_LAST_ROTATION_AT, System.currentTimeMillis())
                    .apply()
                if (hours > 0 && items.size < 2) {
                    Toast.makeText(this, R.string.rotate_needs_two, Toast.LENGTH_LONG).show()
                }
                d.dismiss()
                refresh()
            }
            list.addView(row)
        }
        // Say which screen changes, and warn if that screen isn't running LivePaper.
        val note = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
        val lockOk = lockLive()
        note.setText(if (lockOk) R.string.auto_note_lock else R.string.auto_note_lock_not_live)
        note.background = null
        note.isClickable = false
        note.textSize = 12f
        note.setTextColor(if (lockOk) 0xB8FFFFFF.toInt() else 0xFFFFB454.toInt())
        list.addView(note)
    }

    private fun showSettingsSheet() = sheet(R.layout.sheet_settings) { v, d ->
        val group = v.findViewById<MaterialButtonToggleGroup>(R.id.cropToggleGroup)
        val mode = prefs.getInt(VideoWallpaperService.PREF_SCALING_MODE, VideoWallpaperService.DEFAULT_SCALING_MODE)
        group.check(if (mode == MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) R.id.cropFitButton else R.id.cropFillButton)
        group.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val m = if (id == R.id.cropFitButton) MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT
            else MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            prefs.edit().putInt(VideoWallpaperService.PREF_SCALING_MODE, m).apply()
        }
        val modeGroup = v.findViewById<MaterialButtonToggleGroup>(R.id.playModeGroup)
        val unlock = prefs.getString(VideoWallpaperService.PREF_PLAY_MODE, VideoWallpaperService.MODE_LOOP) ==
                VideoWallpaperService.MODE_UNLOCK
        modeGroup.check(if (unlock) R.id.modeUnlockButton else R.id.modeLoopButton)
        modeGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            prefs.edit().putString(
                VideoWallpaperService.PREF_PLAY_MODE,
                if (id == R.id.modeUnlockButton) VideoWallpaperService.MODE_UNLOCK else VideoWallpaperService.MODE_LOOP
            ).apply()
        }
        val smooth = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.smoothLoopSwitch)
        smooth.isChecked = prefs.getBoolean(VideoWallpaperService.PREF_SMOOTH_LOOP, false)
        smooth.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean(VideoWallpaperService.PREF_SMOOTH_LOOP, on).apply()
        }
        val tapGroup = v.findViewById<MaterialButtonToggleGroup>(R.id.doubleTapGroup)
        tapGroup.check(when (prefs.getString(VideoWallpaperService.PREF_DOUBLE_TAP, VideoWallpaperService.TAP_OFF)) {
            VideoWallpaperService.TAP_NEXT -> R.id.tapNextButton
            VideoWallpaperService.TAP_REPLAY -> R.id.tapReplayButton
            else -> R.id.tapOffButton
        })
        tapGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            prefs.edit().putString(VideoWallpaperService.PREF_DOUBLE_TAP, when (id) {
                R.id.tapNextButton -> VideoWallpaperService.TAP_NEXT
                R.id.tapReplayButton -> VideoWallpaperService.TAP_REPLAY
                else -> VideoWallpaperService.TAP_OFF
            }).apply()
        }
        v.findViewById<View>(R.id.backupRow).setOnClickListener {
            d.dismiss()
            val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            backupLauncher.launch("LivePaper-backup-$date.zip")
        }
        v.findViewById<View>(R.id.restoreRow).setOnClickListener {
            d.dismiss()
            restoreLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
        v.findViewById<View>(R.id.shareLogRow).setOnClickListener { d.dismiss(); shareDiagnosticLog() }
        v.findViewById<TextView>(R.id.aboutText).text = getString(R.string.about_format, appVersionName())
    }

    private fun showItemSheet(item: LibraryItem) = sheet(R.layout.sheet_item) { v, d ->
        val uri = item.uri(this).toString()
        loadThumb(item) { v.findViewById<ImageView>(R.id.itemThumb).setImageBitmap(it) }
        v.findViewById<TextView>(R.id.itemTitle).text = item.displayName()
        val kind = when {
            item.edited -> getString(R.string.item_kind_edited, item.lookName ?: getString(R.string.badge_edited))
            item.lookName != null -> item.lookName
            item.isGif -> getString(R.string.item_title_gif)
            else -> getString(R.string.item_title_plain)
        }
        val h = onHome(uri)
        val l = onLock(uri)
        val status = getString(when {
            h && l -> R.string.live_both
            h -> R.string.live_home
            l -> R.string.live_lock
            else -> R.string.item_not_applied
        })
        v.findViewById<TextView>(R.id.itemSub).text = "$kind\n$status"
        v.findViewById<View>(R.id.itemRename).setOnClickListener { d.dismiss(); showRenameDialog(item) }
        v.findViewById<View>(R.id.itemUse).apply {
            setOnClickListener { d.dismiss(); showApplySheet(item) }
        }
        v.findViewById<View>(R.id.itemEdit).apply {
            visibility = if (item.isGif) View.GONE else View.VISIBLE
            setOnClickListener { d.dismiss(); editItem(item) }
        }
        v.findViewById<View>(R.id.itemDelete).setOnClickListener { d.dismiss(); confirmDelete(item) }
    }

    private fun showRenameDialog(item: LibraryItem) {
        val input = com.google.android.material.textfield.TextInputEditText(this)
        input.setText(item.name ?: "")
        input.hint = item.defaultName()
        input.setSingleLine()
        input.filters = arrayOf(android.text.InputFilter.LengthFilter(40))
        input.setSelection(input.text?.length ?: 0)
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_title)
            .setMessage(R.string.rename_message)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                Library.rename(this, item, input.text?.toString() ?: "")
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun sortLabel(mode: String): String = getString(when (mode) {
        Library.SORT_OLDEST -> R.string.sort_oldest
        Library.SORT_EDITED -> R.string.sort_edited
        else -> R.string.sort_newest
    })

    private fun showSortSheet() = sheet(R.layout.sheet_options) { v, d ->
        v.findViewById<TextView>(R.id.sheetTitle).setText(R.string.sort_title)
        val list = v.findViewById<ViewGroup>(R.id.optionList)
        val current = Library.sortMode(this)
        for (mode in listOf(Library.SORT_NEWEST, Library.SORT_OLDEST, Library.SORT_EDITED)) {
            val row = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
            row.text = sortLabel(mode)
            if (mode == current) row.setBackgroundResource(R.drawable.bg_accent_glass)
            row.setOnClickListener {
                prefs.edit().putString(Library.PREF_SORT, mode).apply()
                d.dismiss()
                refresh()
            }
            list.addView(row)
        }
        val note = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
        note.setText(R.string.sort_note)
        note.background = null
        note.isClickable = false
        note.textSize = 12f
        note.setTextColor(0xB8FFFFFF.toInt())
        list.addView(note)
    }

    private fun showAddSheet() = sheet(R.layout.sheet_options) { v, d ->
        v.findViewById<TextView>(R.id.sheetTitle).setText(R.string.add_sheet_title)
        val list = v.findViewById<ViewGroup>(R.id.optionList)
        for ((label, combine) in listOf(R.string.add_single to false, R.string.add_combine to true)) {
            val row = layoutInflater.inflate(R.layout.sheet_row, list, false) as TextView
            row.setText(label)
            row.setOnClickListener {
                d.dismiss()
                if (combine) pickManyLauncher.launch(arrayOf("video/*"))
                else pickLauncher.launch(arrayOf("video/*", "image/gif"))
            }
            list.addView(row)
        }
    }

    private fun showCombineSheet(uris: List<Uri>) = sheet(R.layout.sheet_combine) { v, d ->
        v.findViewById<TextView>(R.id.combineTitle).text = getString(R.string.combine_title, uris.size)
        val group = v.findViewById<MaterialButtonToggleGroup>(R.id.transitionGroup)
        val bar = v.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.combineProgress)
        val button = v.findViewById<TextView>(R.id.combineButton)
        val ticker = object : Runnable {
            override fun run() {
                val pct = combiner?.progressPercent() ?: return
                if (pct >= 0) { bar.isIndeterminate = false; bar.setProgressCompat(pct, true) }
                main.postDelayed(this, 250)
            }
        }
        button.setOnClickListener {
            if (combiner != null) return@setOnClickListener
            val fade = group.checkedButtonId == R.id.transitionFade
            button.setText(R.string.combining)
            button.isEnabled = false
            for (i in 0 until group.childCount) group.getChildAt(i).isEnabled = false
            bar.visibility = View.VISIBLE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val c = Combiner(this)
            combiner = c
            c.start(uris, fade) { file, error ->
                combiner = null
                main.removeCallbacks(ticker)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                d.dismiss()
                if (file != null) openEditor(Uri.fromFile(file), fromItem = false)
                else Toast.makeText(this, getString(R.string.combine_failed, error ?: "?"), Toast.LENGTH_LONG).show()
            }
            main.post(ticker)
        }
        // Closing the sheet mid-way cancels the combine.
        d.setOnDismissListener {
            main.removeCallbacks(ticker)
            if (combiner != null) {
                combiner?.cancel()
                combiner = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun runBackup(dest: Uri) {
        Toast.makeText(this, R.string.backing_up, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        io.execute {
            val msg = try {
                getString(R.string.backup_done, Backup.export(app, dest))
            } catch (e: Exception) {
                DiagLog.log("backup failed: ${e.message}")
                getString(R.string.backup_failed, e.message ?: e.javaClass.simpleName)
            }
            main.post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun runRestore(src: Uri) {
        Toast.makeText(this, R.string.restoring, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        io.execute {
            val msg = try {
                val r = Backup.restore(app, src)
                DiagLog.log("restore: added ${r.added}, skipped ${r.skipped}")
                getString(R.string.restore_done, r.added, r.skipped)
            } catch (e: Exception) {
                DiagLog.log("restore failed: ${e.message}")
                getString(R.string.restore_failed, e.message ?: e.javaClass.simpleName)
            }
            main.post {
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
                if (!isDestroyed) refresh()
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    // --- Grid ------------------------------------------------------------

    private inner class GridAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private inner class AddHolder(val b: ItemAddBinding) : RecyclerView.ViewHolder(b.root)
        private inner class ItemHolder(val b: ItemGalleryBinding) : RecyclerView.ViewHolder(b.root)

        override fun getItemCount() = items.size + 1
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 0) AddHolder(ItemAddBinding.inflate(inf, parent, false))
            else ItemHolder(ItemGalleryBinding.inflate(inf, parent, false))
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is AddHolder) {
                holder.b.addTile.setOnClickListener { showAddSheet() }
                return
            }
            val b = (holder as ItemHolder).b
            val item = items[position - 1]
            val uri = item.uri(this@MainActivity).toString()
            val onH = onHome(uri) || (uri == selectedUri() && !homeLive())
            val onL = onLock(uri)
            b.activeBorder.visibility = if (item.id == selectedId) View.VISIBLE else View.GONE
            b.editedBadge.visibility = if (item.edited) View.VISIBLE else View.GONE
            b.nameText.text = item.displayName()
            b.root.contentDescription = item.displayName()
            when {
                onH && onL -> { b.badge.visibility = View.VISIBLE; b.badge.setText(R.string.badge_home_lock) }
                onH -> { b.badge.visibility = View.VISIBLE; b.badge.setText(R.string.badge_home) }
                onL -> { b.badge.visibility = View.VISIBLE; b.badge.setText(R.string.badge_lock) }
                item.isGif -> { b.badge.visibility = View.VISIBLE; b.badge.setText(R.string.badge_gif) }
                else -> b.badge.visibility = View.GONE
            }
            b.thumb.tag = item.id
            b.thumb.setImageDrawable(null)
            loadThumb(item) { if (b.thumb.tag == item.id) b.thumb.setImageBitmap(it) }
            b.thumb.setOnClickListener { selectItem(item) }
            b.thumb.setOnLongClickListener { showItemSheet(item); true }
            b.moreButton.setOnClickListener { showItemSheet(item) }
        }
    }
}
