package io.github.codeg0blin.videowallpaper

import android.content.Intent
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.preference.PreferenceManager
import io.github.codeg0blin.videowallpaper.databinding.ActivityPreviewBinding
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Full-screen preview of a wallpaper, with a lock-screen or home-screen
 * mockup on top. Swipe left/right to browse the gallery. Apply returns to
 * the home screen, which shows its Home / Lock / Both choice (one place
 * owns applying). Closing returns the wallpaper last viewed so the home
 * screen's selection follows the browsing.
 */
class PreviewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPreviewBinding
    private lateinit var gifPreview: GifPreview
    private var items: List<LibraryItem> = emptyList()
    private var index = -1
    private var legacyUri: Uri? = null
    private var player: MediaPlayer? = null
    private var speed = VideoWallpaperService.DEFAULT_SPEED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)
        gifPreview = GifPreview(binding.fullGif)
        // Muted preview: don't take audio focus (it would pause the user's music).
        binding.fullVideo.setAudioFocusRequest(android.media.AudioManager.AUDIOFOCUS_NONE)
        speed = PreferenceManager.getDefaultSharedPreferences(this)
            .getFloat(VideoWallpaperService.PREF_PLAYBACK_SPEED, VideoWallpaperService.DEFAULT_SPEED)

        // Real wallpaper look: hide the system bars (swipe from an edge to peek).
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemGestures())
            binding.topBar.updatePadding(top = cut.top + dp(12))
            binding.bottomBar.updatePadding(bottom = max(cut.bottom, dp(16)))
            insets
        }

        items = Library.list(this)
        val id = intent.getStringExtra(EXTRA_ITEM_ID)
        index = items.indexOfFirst { it.id == id }
        if (index < 0) {
            legacyUri = intent.data
            if (legacyUri == null && items.isNotEmpty()) index = 0
        }
        if (index < 0 && legacyUri == null) {
            finish()
            return
        }

        binding.modeGroup.addOnButtonCheckedListener { _, checkedId, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val home = checkedId == R.id.modeHome
            binding.homeOverlay.visibility = if (home) View.VISIBLE else View.GONE
            binding.lockOverlay.visibility = if (home) View.GONE else View.VISIBLE
        }
        binding.closeButton.setOnClickListener { finishWithSelection(apply = false) }
        // Back also returns the wallpaper last viewed, so the home screen follows it.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finishWithSelection(apply = false)
        })
        binding.previewApply.setOnClickListener { finishWithSelection(apply = true) }

        val swipe = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val dx = e2.x - (e1?.x ?: e2.x)
                if (abs(dx) < dp(60) || abs(vx) < abs(vy)) return false
                step(if (dx < 0) 1 else -1)
                return true
            }
        })
        binding.previewRoot.setOnTouchListener { v, ev ->
            swipe.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }
        binding.videoFrame.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) sizeVideo()
        }
        show()
    }

    private fun step(delta: Int) {
        if (items.size < 2 || index < 0) return
        index = (index + delta).mod(items.size)
        show()
    }

    private fun show() {
        val item = items.getOrNull(index)
        val uri = item?.uri(this) ?: legacyUri ?: return
        binding.previewName.text = item?.displayName() ?: getString(R.string.title)
        binding.previewPosition.text = if (item != null && items.size > 1)
            getString(R.string.preview_position, index + 1, items.size) else ""
        binding.previewApply.visibility = if (item != null) View.VISIBLE else View.GONE

        if (item?.isGif == true || (item == null && GifFiles.looksLikeGif(contentResolver, uri))) {
            binding.fullVideo.stopPlayback()
            player = null
            binding.fullVideo.visibility = View.GONE
            gifPreview.load(contentResolver, uri) { ok ->
                if (!ok) return@load
                binding.fullGif.visibility = View.VISIBLE
                gifPreview.setSpeed(speed)
                gifPreview.start()
            }
            return
        }
        gifPreview.stop()
        binding.fullGif.visibility = View.GONE
        binding.fullVideo.visibility = View.VISIBLE
        binding.fullVideo.setVideoURI(uri)
        binding.fullVideo.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, R.string.error_video_unreadable, Toast.LENGTH_SHORT).show()
            true
        }
        binding.fullVideo.setOnPreparedListener { mp ->
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            player = mp
            sizeVideo()
            try { mp.playbackParams = PlaybackParams().setSpeed(speed) } catch (_: Exception) {}
            binding.fullVideo.start()
        }
    }

    /** Centre-crop the video to cover the screen, like the wallpaper does. */
    private fun sizeVideo() {
        val p = player ?: return
        val vw = try { p.videoWidth } catch (_: IllegalStateException) { 0 }
        val vh = try { p.videoHeight } catch (_: IllegalStateException) { 0 }
        val fw = binding.videoFrame.width
        val fh = binding.videoFrame.height
        if (vw <= 0 || vh <= 0 || fw <= 0 || fh <= 0) return
        val s = max(fw.toFloat() / vw, fh.toFloat() / vh)
        binding.fullVideo.layoutParams = (binding.fullVideo.layoutParams as FrameLayout.LayoutParams).apply {
            width = (vw * s).roundToInt()
            height = (vh * s).roundToInt()
            gravity = Gravity.CENTER
        }
    }

    private fun finishWithSelection(apply: Boolean) {
        items.getOrNull(index)?.let {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_ITEM_ID, it.id).putExtra(EXTRA_APPLY, apply))
        }
        finish()
    }

    override fun onPause() {
        super.onPause()
        gifPreview.pause()
        if (binding.fullVideo.isPlaying) binding.fullVideo.pause()
    }

    override fun onResume() {
        super.onResume()
        if (binding.fullGif.visibility == View.VISIBLE) gifPreview.start()
        else if (player != null) binding.fullVideo.start()
    }

    override fun onDestroy() {
        super.onDestroy()
        gifPreview.release()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_APPLY = "apply"
    }
}
