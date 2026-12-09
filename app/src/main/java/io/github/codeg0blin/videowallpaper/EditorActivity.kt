package io.github.codeg0blin.videowallpaper

import android.content.res.ColorStateList
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import io.github.codeg0blin.videowallpaper.databinding.ActivityEditorBinding
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Trim, crop/position and (optionally) compress a picked video, then save
 * the result into the wallpaper gallery and make it the active wallpaper.
 *
 * The preview sits in a frame with the phone screen's exact aspect ratio.
 * The user drags/pinches the video inside it; whatever is inside the frame
 * is what gets exported. The export is done on-device by Media3 Transformer
 * (hardware encoder), fully offline.
 */
@OptIn(UnstableApi::class)
class EditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var sourceUri: Uri

    // Source video, in *display* orientation (rotation metadata applied).
    private var videoW = 0
    private var videoH = 0
    private var durationMs = 0L

    // Screen size, used for the crop frame's aspect ratio and output size.
    private var screenW = 1080
    private var screenH = 2400

    // Crop state, in source-video pixels: centre of the visible window and
    // zoom (1 = the video just covers the frame).
    private var zoom = 1f
    private var centerX = 0f
    private var centerY = 0f

    // Trim range.
    private var trimStartMs = 0L
    private var trimEndMs = 0L

    private var player: MediaPlayer? = null
    private var playerPrepared = false

    // Preview: MediaPlayer decodes into the renderer's texture; the renderer
    // draws the crop window with the color grade onto the TextureView, on
    // its own GL thread.
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null
    private var renderer: VideoFrameRenderer? = null
    private var previewSurface: Surface? = null
    @Volatile private var viewW = 0
    @Volatile private var viewH = 0
    // Crop window as fractions of the picture [left, top, width, height].
    @Volatile private var regionNorm = floatArrayOf(0f, 0f, 1f, 1f)

    // Color look being edited; comparing = finger held down to see the original.
    // The look = chosen filter at its intensity, plus the Adjust sliders.
    @Volatile private var grade = ColorGrade()
    private var preset = ColorGrade.Preset.NONE
    private var intensity = 1f
    private var offsets = ColorGrade()

    // Enhance tab: classic quality fixes (preview and export share the shader).
    @Volatile private var enhance = Enhance()
    private var autoOn = false
    private var autoGrade: ColorGrade? = null
    // One source pixel in texture coordinates (coded, unrotated size).
    private var texelX = 0f
    private var texelY = 0f
    private var fromItem = false
    private val filterTiles = mutableListOf<Pair<ColorGrade.Preset, View>>()
    @Volatile private var comparing = false

    // Framing: Fill (crop) or fit the whole video on a motion gradient / black.
    @Volatile private var framingMode = FramingMode.FILL
    @Volatile private var palette = FloatArray(12)
    // Position in the trimmed clip, 0..1: drives the gradient drift in the preview.
    @Volatile private var loopPhase = 0f
    private var selectedAdjustment = ColorGrade.Adjustment.EXPOSURE

    private val drawRunnable = Runnable {
        val r = renderer ?: return@Runnable
        val reg = regionNorm
        if (viewW > 0 && viewH > 0) {
            r.drawEditorFrame(viewW, viewH, reg[0], reg[1], reg[2], reg[3],
                if (comparing) ColorGrade() else grade,
                if (comparing) Enhance() else enhance, texelX, texelY,
                framingParams(), loopPhase)
        }
    }
    private val handler = Handler(Looper.getMainLooper())

    private var transformer: Transformer? = null
    private var outputItem: LibraryItem? = null
    private val progressHolder = ProgressHolder()

    // Keeps the preview looping inside the trim range.
    private val loopRunnable = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && playerPrepared) {
                try {
                    val pos = p.currentPosition
                    loopPhase = ((pos - trimStartMs).toFloat() / (trimEndMs - trimStartMs).coerceAtLeast(1)).coerceIn(0f, 1f)
                    if (framingMode == FramingMode.GRADIENT) requestRender()
                    if (pos >= trimEndMs || !p.isPlaying) {
                        p.seekTo(trimStartMs, MediaPlayer.SEEK_CLOSEST)
                        if (!p.isPlaying) p.start()
                    }
                } catch (e: IllegalStateException) {
                    // Player mid-teardown; next tick or release handles it.
                }
            }
            handler.postDelayed(this, 40)
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val t = transformer ?: return
            if (t.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                binding.progressBar.isIndeterminate = false
                binding.progressBar.setProgressCompat(progressHolder.progress, true)
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        sourceUri = uri
        fromItem = intent.getBooleanExtra(EXTRA_FROM_ITEM, false)
        if (fromItem) binding.editorTitle.setText(R.string.action_edit)

        if (!readSourceInfo()) {
            Toast.makeText(this, R.string.error_video_unreadable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        readScreenSize()
        (binding.cropFrame.layoutParams as ConstraintLayout.LayoutParams).dimensionRatio =
            "$screenW:$screenH"
        centerX = videoW / 2f
        centerY = videoH / 2f

        setupTrim()
        setupGestures()
        setupTabs()
        setupFilters()
        setupAdjust()
        setupEnhance()
        setupFraming()
        binding.cropFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyTransform() }
        binding.editorTexture.surfaceTextureListener = surfaceListener

        binding.cancelButton.setOnClickListener { finish() }
        binding.saveButton.setOnClickListener { startExport(useNow = true) }
        binding.galleryButton.setOnClickListener { startExport(useNow = false) }
    }

    /** Reads duration and display-oriented size. Returns false if the file can't be read as video. */
    private fun readSourceInfo(): Boolean {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, sourceUri)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (w > 0 && h > 0) { texelX = 1f / w; texelY = 1f / h }
            if (rot % 180 != 0) {
                videoW = h; videoH = w
            } else {
                videoW = w; videoH = h
            }
            videoW > 0 && videoH > 0 && durationMs > 0
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read video metadata", e)
            false
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun readScreenSize() {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = windowManager.maximumWindowMetrics.bounds
            screenW = b.width(); screenH = b.height()
        } else {
            val m = android.util.DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(m)
            screenW = m.widthPixels; screenH = m.heightPixels
        }
        // Always portrait: the wallpaper is set up for a portrait home screen.
        if (screenW > screenH) screenW = screenH.also { screenH = screenW }
    }

    // --- Trim ------------------------------------------------------------

    private fun setupTrim() {
        val slider = binding.trimSlider
        // Slider works in tenths of a second; valueTo must be a whole number
        // of steps from valueFrom.
        val tenths = (durationMs / 100L).toInt()
        trimStartMs = 0
        trimEndMs = durationMs
        if (tenths < 3) {
            // Too short to trim meaningfully.
            slider.isEnabled = false
            slider.valueFrom = 0f
            slider.valueTo = 1f
            slider.values = listOf(0f, 1f)
        } else {
            slider.valueFrom = 0f
            slider.valueTo = tenths / 10f
            slider.stepSize = 0.1f
            slider.setMinSeparationValue(0.2f)
            slider.values = listOf(0f, tenths / 10f)
            slider.addOnChangeListener { s, _, fromUser ->
                if (!fromUser) return@addOnChangeListener
                val newStart = (s.values[0] * 1000).roundToInt().toLong()
                val newEnd = (s.values[1] * 1000).roundToInt().toLong()
                    .let { if (it >= tenths * 100L) durationMs else it }
                val startMoved = newStart != trimStartMs
                trimStartMs = newStart
                trimEndMs = newEnd
                updateTrimLabel()
                // Show the frame being picked: start handle → jump to start,
                // end handle → jump to just before the end.
                val target = if (startMoved) trimStartMs else max(trimStartMs, trimEndMs - 300)
                try {
                    if (playerPrepared) player?.seekTo(target, MediaPlayer.SEEK_CLOSEST)
                } catch (_: IllegalStateException) {}
            }
        }
        updateTrimLabel()
        binding.perfectLoopButton.visibility = if (durationMs >= 1_600L) View.VISIBLE else View.GONE
        binding.perfectLoopButton.setOnClickListener { findPerfectLoops() }
    }

    // --- Perfect loop -----------------------------------------------------

    private var loopSearch: Thread? = null

    /** Analyse the clip in the background and offer the 3 best seamless loops. */
    private fun findPerfectLoops() {
        if (loopSearch != null || transformer != null) return
        val button = binding.perfectLoopButton
        button.isEnabled = false
        button.text = getString(R.string.finding_loops, 0)
        val t = Thread {
            val samples = try {
                LoopFinder.sample(this, sourceUri, durationMs) { pct ->
                    handler.post { if (!isDestroyed) button.text = getString(R.string.finding_loops, pct) }
                }
            } catch (e: Exception) {
                DiagLog.log("loop finder failed: ${e.message}")
                null
            }
            val minSamples = if (samples == null) 0 else
                kotlin.math.ceil(MIN_LOOP_MS / samples.msPerSample).toInt().coerceAtLeast(2)
            val loops = if (samples == null) emptyList() else LoopFinder.find(
                samples.sigs, minSamples, 3,
                separation = kotlin.math.ceil(400 / samples.msPerSample).toInt().coerceAtLeast(2),
            )
            handler.post {
                loopSearch = null
                if (isDestroyed) return@post
                button.isEnabled = true
                button.setText(R.string.perfect_loop)
                if (samples == null || loops.isEmpty()) {
                    Toast.makeText(this, R.string.no_loops_found, Toast.LENGTH_LONG).show()
                    return@post
                }
                DiagLog.log("loop finder: ${samples.sigs.size} samples, best ratio ${"%.2f".format(loops.first().ratio)}")
                showLoopSheet(loops, samples)
            }
        }
        loopSearch = t
        t.start()
    }

    private fun showLoopSheet(loops: List<LoopFinder.Loop>, samples: LoopFinder.Samples) {
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this, R.style.GlassSheetDialog)
        val v = layoutInflater.inflate(R.layout.sheet_options, null)
        v.findViewById<android.widget.TextView>(R.id.sheetTitle).setText(R.string.perfect_loop_title)
        val list = v.findViewById<android.view.ViewGroup>(R.id.optionList)
        val rows = ArrayList<android.widget.TextView>()
        loops.forEachIndexed { i, loop ->
            val startMs = (loop.start * samples.msPerSample).roundToInt().toLong()
            val endMs = (loop.end * samples.msPerSample).roundToInt().toLong().coerceAtMost(durationMs)
            val row = layoutInflater.inflate(R.layout.sheet_row, list, false) as android.widget.TextView
            val label = getString(R.string.loop_option, (endMs - startMs) / 1000f,
                LoopFinder.quality(loop.ratio).label, formatTime(startMs), formatTime(endMs))
            row.text = if (i == 0) getString(R.string.loop_best, label) else label
            row.setOnClickListener {
                applyLoop(startMs, endMs)
                rows.forEach { it.setBackgroundResource(R.drawable.bg_glass_toggle) }
                row.setBackgroundResource(R.drawable.bg_accent_glass)
            }
            rows += row
            list.addView(row)
        }
        val note = layoutInflater.inflate(R.layout.sheet_row, list, false) as android.widget.TextView
        note.text = if (samples.analysedMs < durationMs) getString(R.string.loop_note_partial, samples.analysedMs / 1000)
        else getString(R.string.loop_note)
        note.background = null
        note.isClickable = false
        note.textSize = 12f
        note.setTextColor(0xB8FFFFFF.toInt())
        list.addView(note)
        dialog.setContentView(v)
        dialog.window?.setDimAmount(0.1f) // keep the preview visible while comparing
        dialog.show()
        // Show the best one right away.
        rows.firstOrNull()?.performClick()
    }

    /** Sets the trim to an exact (frame-accurate) range and loops the preview there. */
    private fun applyLoop(startMs: Long, endMs: Long) {
        trimStartMs = startMs
        trimEndMs = endMs
        val slider = binding.trimSlider
        if (slider.isEnabled) {
            // The slider moves in 0.1 s steps; the exact values stay in trimStartMs/EndMs.
            val a = (Math.round(startMs / 100.0) / 10f).coerceIn(slider.valueFrom, slider.valueTo)
            val b = (Math.round(endMs / 100.0) / 10f).coerceIn(slider.valueFrom, slider.valueTo)
            slider.values = listOf(a, kotlin.math.max(b, a + 0.2f).coerceAtMost(slider.valueTo))
        }
        updateTrimLabel()
        try {
            if (playerPrepared) {
                player?.seekTo(trimStartMs, MediaPlayer.SEEK_CLOSEST)
                player?.start()
            }
        } catch (_: IllegalStateException) {}
    }

    private fun updateTrimLabel() {
        val len = (trimEndMs - trimStartMs) / 1000f
        binding.trimValueText.text = getString(
            R.string.trim_value_format, formatTime(trimStartMs), formatTime(trimEndMs), len
        )
    }

    private fun formatTime(ms: Long): String {
        val totalTenths = ms / 100
        val m = totalTenths / 600
        val s = (totalTenths / 10) % 60
        val t = totalTenths % 10
        return "%d:%02d.%d".format(m, s, t)
    }

    // --- Crop / position -------------------------------------------------

    private fun setupGestures() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoom = (zoom * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
                applyTransform()
                return true
            }
        })
        val panDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                val s = currentScale()
                if (s <= 0f) return false
                // Dragging the picture right shows more of its left side.
                centerX += dx / s
                centerY += dy / s
                applyTransform()
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                comparing = true
                requestRender()
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                zoom = 1f
                centerX = videoW / 2f
                centerY = videoH / 2f
                applyTransform()
                return true
            }
        })
        binding.cropFrame.setOnTouchListener { v, event ->
            if (transformer != null) return@setOnTouchListener true // locked while saving
            // Fit modes show the whole video: nothing to move or zoom.
            if (framingMode != FramingMode.FILL) return@setOnTouchListener true
            scaleDetector.onTouchEvent(event)
            panDetector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (comparing) {
                    comparing = false
                    requestRender()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            }
            true
        }
    }

    /** Pixels on screen per source-video pixel at the current zoom. */
    private fun currentScale(): Float {
        val fw = binding.cropFrame.width.toFloat()
        val fh = binding.cropFrame.height.toFloat()
        if (fw <= 0f || fh <= 0f) return 0f
        return max(fw / videoW, fh / videoH) * zoom
    }

    /**
     * The part of the source video inside the frame, in source pixels:
     * [left, top, width, height]. Also clamps the centre so the frame never
     * shows past the video's edges.
     */
    private fun visibleRegion(): FloatArray? {
        val fw = binding.cropFrame.width.toFloat()
        val fh = binding.cropFrame.height.toFloat()
        if (fw <= 0f || fh <= 0f) return null
        val r = CropMath.visibleRegion(fw, fh, videoW, videoH, zoom, centerX, centerY)
        // Store the clamped centre so further drags start from the edge.
        centerX = r[0] + r[2] / 2f
        centerY = r[1] + r[3] / 2f
        return r
    }

    /** Recomputes the crop window and redraws the preview. */
    private fun applyTransform() {
        if (framingMode != FramingMode.FILL) {
            regionNorm = floatArrayOf(0f, 0f, 1f, 1f) // the whole video
            requestRender()
            return
        }
        val r = visibleRegion() ?: return
        regionNorm = floatArrayOf(r[0] / videoW, r[1] / videoH, r[2] / videoW, r[3] / videoH)
        requestRender()
    }

    private fun frameAspect(): Float = screenW.toFloat() / screenH

    /** Preview/export framing, or null for Fill. */
    private fun framingParams(): FramingParams? {
        val mode = framingMode
        if (mode == FramingMode.FILL) return null
        return FramingParams(mode, Framing.fitRect(videoW.toFloat() / videoH, frameAspect()), palette, frameAspect())
    }

    private fun setupFraming() {
        // Landscape (or any video wider than the screen shape): show it whole by default.
        framingMode = if (videoW > videoH) FramingMode.GRADIENT else FramingMode.FILL
        binding.framingGroup.check(when (framingMode) {
            FramingMode.GRADIENT -> R.id.framingGradient
            FramingMode.BLACK -> R.id.framingBlack
            else -> R.id.framingFill
        })
        updateFramingHint()
        binding.framingGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            framingMode = when (id) {
                R.id.framingGradient -> FramingMode.GRADIENT
                R.id.framingBlack -> FramingMode.BLACK
                else -> FramingMode.FILL
            }
            updateFramingHint()
            applyTransform()
        }
    }

    /** True when the video is (almost) the screen's shape: fitting leaves no room around it. */
    private fun fitsScreenShape(): Boolean {
        val va = videoW.toFloat() / videoH
        return kotlin.math.abs(va - frameAspect()) / frameAspect() < 0.04f
    }

    private fun updateFramingHint() {
        binding.editorHint.setText(when {
            framingMode == FramingMode.FILL -> R.string.editor_hint
            fitsScreenShape() -> R.string.editor_hint_fit_same_shape
            else -> R.string.editor_hint_fit
        })
        if (framingMode != FramingMode.FILL && fitsScreenShape()) {
            Toast.makeText(this, R.string.framing_same_shape_toast, Toast.LENGTH_LONG).show()
        }
        DiagLog.log("editor: framing=$framingMode video=${videoW}x$videoH screen=${screenW}x$screenH")
    }

    private fun requestRender() {
        val h = renderHandler ?: return
        h.removeCallbacks(drawRunnable)
        h.post(drawRunnable)
    }

    // --- Tabs, filters, adjustments ---------------------------------------

    private fun setupTabs() {
        binding.tabGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            binding.trimPanel.visibility = if (id == binding.tabTrim.id) View.VISIBLE else View.GONE
            binding.filtersPanel.visibility = if (id == binding.tabFilters.id) View.VISIBLE else View.GONE
            binding.adjustPanel.visibility = if (id == binding.tabAdjust.id) View.VISIBLE else View.GONE
            binding.enhancePanel.visibility = if (id == binding.tabEnhance.id) View.VISIBLE else View.GONE
        }
    }

    private fun setupEnhance() {
        fun slider(sl: com.google.android.material.slider.Slider, label: android.widget.TextView, set: (Float) -> Unit) {
            sl.addOnChangeListener { _, v, fromUser ->
                label.text = v.roundToInt().toString()
                if (!fromUser) return@addOnChangeListener
                set(v / 100f)
                requestRender()
            }
        }
        slider(binding.sharpenSlider, binding.sharpenValue) { enhance = enhance.copy(sharpen = it) }
        slider(binding.denoiseSlider, binding.denoiseValue) { enhance = enhance.copy(denoise = it) }
        binding.debandSwitch.setOnCheckedChangeListener { _, on ->
            enhance = enhance.copy(deband = if (on) 1f else 0f)
            requestRender()
        }
        binding.autoEnhanceSwitch.setOnCheckedChangeListener { sw, on ->
            autoOn = on
            if (!on || autoGrade != null) {
                recomputeGrade()
                return@setOnCheckedChangeListener
            }
            // First time: analyse three frames (start, middle, end) in the background.
            sw.isEnabled = false
            Toast.makeText(this, R.string.analyzing, Toast.LENGTH_SHORT).show()
            Thread {
                val g = analyseForAuto()
                handler.post {
                    if (isDestroyed) return@post
                    autoGrade = g
                    sw.isEnabled = transformer == null
                    DiagLog.log("editor: auto-enhance $g")
                    recomputeGrade()
                }
            }.start()
        }
    }

    private fun analyseForAuto(): ColorGrade {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, sourceUri)
            val pixels = ArrayList<Int>()
            for (f in listOf(0.1, 0.5, 0.9)) {
                val t = (trimStartMs + (trimEndMs - trimStartMs) * f).toLong() * 1000L
                val frame = r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val small = android.graphics.Bitmap.createScaledBitmap(
                    frame, 64, (64L * frame.height / frame.width).toInt().coerceAtLeast(1), true)
                val px = IntArray(small.width * small.height)
                small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
                px.forEach { pixels.add(it) }
            }
            Enhance.autoGrade(pixels.toIntArray())
        } catch (e: Exception) {
            ColorGrade()
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    private fun makeChip(text: String): Chip = Chip(this).apply {
        this.text = text
        isCheckable = true
        isCheckedIconVisible = false
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        chipBackgroundColor = ColorStateList(states, intArrayOf(
            0xD17C6CF0.toInt(),
            0x1AFFFFFF,
        ))
        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        chipStrokeColor = ColorStateList.valueOf(0x2EFFFFFF)
        chipStrokeWidth = resources.displayMetrics.density
    }

    private fun recomputeGrade() {
        var g = preset.grade.scaled(intensity) + offsets
        if (autoOn) autoGrade?.let { g += it }
        grade = g
        requestRender()
    }

    /** Name for the saved look, e.g. "Noir 60%", "Noir + tweaks · Enhanced", "Custom". */
    private fun lookName(): String? {
        val parts = mutableListOf<String>()
        if (preset != ColorGrade.Preset.NONE) {
            var n = preset.label
            if (intensity < 0.995f) n += " ${(intensity * 100).roundToInt()}%"
            if (!offsets.isIdentity) n += " + tweaks"
            parts += n
        } else if (!offsets.isIdentity) {
            parts += "Custom"
        }
        if (autoOn || !enhance.isIdentity) parts += getString(R.string.look_enhanced)
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }

    private fun setupFilters() {
        val size = (52 * resources.displayMetrics.density).roundToInt()
        for (p in ColorGrade.Preset.values()) {
            val tile = layoutInflater.inflate(R.layout.item_filter, binding.filterRow, false)
            tile.findViewById<android.widget.TextView>(R.id.filterLabel).text = p.label
            tile.contentDescription = p.label
            tile.setOnClickListener {
                preset = p
                intensity = 1f
                binding.intensitySlider.value = 100f
                binding.intensityValue.text = "100%"
                binding.intensityRow.visibility = if (p == ColorGrade.Preset.NONE) View.INVISIBLE else View.VISIBLE
                markFilter()
                recomputeGrade()
            }
            binding.filterRow.addView(tile)
            filterTiles += p to tile
        }
        markFilter()
        binding.intensityValue.text = "100%"
        binding.intensitySlider.addOnChangeListener { _, value, fromUser ->
            binding.intensityValue.text = "${value.roundToInt()}%"
            if (!fromUser) return@addOnChangeListener
            intensity = value / 100f
            recomputeGrade()
        }
        // Thumbnails: the source's first frame through each filter (CPU copy
        // of the shader, so they match the preview).
        Thread {
            val frame = try {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(this, sourceUri)
                    r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally { r.release() }
            } catch (e: Exception) { null } ?: return@Thread
            val small = android.graphics.Bitmap.createScaledBitmap(
                frame, size, (size.toLong() * frame.height / frame.width).toInt().coerceAtLeast(1), true)
            val thumbs = ColorGrade.Preset.values().map { it.grade.applyTo(small) }
            val pal = samplePalette()
            val bg = android.graphics.Bitmap.createScaledBitmap(frame, 64, (64L * frame.height / frame.width).toInt().coerceAtLeast(1), true)
            handler.post {
                if (isDestroyed) return@post
                filterTiles.forEachIndexed { i, (_, tile) ->
                    tile.findViewById<android.widget.ImageView>(R.id.filterThumb).setImageBitmap(thumbs[i])
                }
                setEditorBackground(bg)
                palette = pal
                requestRender()
            }
        }.start()
    }

    /** The video's main colours, from small copies of 6 frames across the clip. */
    private fun samplePalette(): FloatArray {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, sourceUri)
            val px = ArrayList<Int>()
            for (f in listOf(0.05, 0.25, 0.45, 0.65, 0.85, 0.98)) {
                val frame = r.getFrameAtTime((durationMs * f).toLong() * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                val small = android.graphics.Bitmap.createScaledBitmap(frame, 32, (32L * frame.height / frame.width).toInt().coerceAtLeast(1), true)
                val a = IntArray(small.width * small.height)
                small.getPixels(a, 0, small.width, 0, 0, small.width, small.height)
                a.forEach { px.add(it) }
            }
            Framing.palette(px.toIntArray())
        } catch (e: Exception) {
            Framing.palette(IntArray(0))
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    private fun setEditorBackground(bmp: android.graphics.Bitmap) {
        binding.editorBg.setImageBitmap(bmp)
        if (Build.VERSION.SDK_INT >= 31) {
            binding.editorBg.setRenderEffect(
                android.graphics.RenderEffect.createBlurEffect(70f, 70f, android.graphics.Shader.TileMode.CLAMP))
        }
    }

    private fun markFilter() {
        for ((p, tile) in filterTiles) {
            tile.findViewById<View>(R.id.filterRing).visibility = if (p == preset) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun setupAdjust() {
        ColorGrade.Adjustment.values().forEach { adj ->
            val chip = makeChip(adj.label)
            chip.id = View.generateViewId()
            chip.setOnCheckedChangeListener { _, isChecked ->
                if (!isChecked) return@setOnCheckedChangeListener
                selectedAdjustment = adj
                updateAdjustSlider()
            }
            binding.adjustChips.addView(chip)
            if (adj == selectedAdjustment) chip.isChecked = true
        }
        binding.adjustSlider.addOnChangeListener { _, value, fromUser ->
            binding.adjustValueText.text = value.roundToInt().toString()
            if (!fromUser) return@addOnChangeListener
            offsets = offsets.with(selectedAdjustment, value / 100f)
            recomputeGrade()
        }
        binding.resetAdjustButton.setOnClickListener {
            preset = ColorGrade.Preset.NONE
            intensity = 1f
            offsets = ColorGrade()
            binding.intensityRow.visibility = View.INVISIBLE
            markFilter()
            updateAdjustSlider()
            recomputeGrade()
        }
        updateAdjustSlider()
    }

    /** Points the slider at the selected adjustment's range and current value. */
    private fun updateAdjustSlider() {
        val adj = selectedAdjustment
        val slider = binding.adjustSlider
        slider.valueFrom = if (adj.min < 0f) -100f else 0f
        slider.valueTo = 100f
        slider.value = (offsets.get(adj) * 100f).roundToInt().toFloat().coerceIn(slider.valueFrom, slider.valueTo)
        binding.adjustValueText.text = slider.value.roundToInt().toString()
    }

    // --- Preview player --------------------------------------------------

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            viewW = width
            viewH = height
            startRenderer(st)
        }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            viewW = width
            viewH = height
            requestRender()
        }
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            releasePlayer()
            releaseRendererBlocking()
            return true
        }
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    /** Starts the GL preview on the TextureView, then the player once it's ready. */
    private fun startRenderer(st: SurfaceTexture) {
        releaseRendererBlocking()
        val thread = HandlerThread("EditorPreview").also { it.start() }
        val h = Handler(thread.looper)
        renderThread = thread
        renderHandler = h
        val surface = Surface(st)
        previewSurface = surface
        h.post {
            val r = VideoFrameRenderer()
            if (!r.start(surface)) {
                handler.post {
                    Toast.makeText(this, R.string.error_video_unreadable, Toast.LENGTH_LONG).show()
                    finish()
                }
                return@post
            }
            r.onFrameAvailableListener = { requestRender() }
            renderer = r
            val input = r.getVideoInputSurface()
            handler.post { if (input != null && !isDestroyed) startPlayer(input) }
        }
    }

    private fun releaseRendererBlocking() {
        val h = renderHandler
        val r = renderer
        renderer = null
        renderHandler = null
        if (h != null) {
            h.removeCallbacksAndMessages(null)
            val done = CountDownLatch(1)
            h.post {
                r?.release()
                done.countDown()
            }
            done.await(2, TimeUnit.SECONDS)
        }
        renderThread?.quitSafely()
        renderThread = null
        previewSurface?.release()
        previewSurface = null
    }

    private fun startPlayer(input: Surface) {
        releasePlayer()
        try {
            val p = MediaPlayer()
            player = p
            p.setDataSource(this, sourceUri)
            p.setSurface(input)
            p.setVolume(0f, 0f)
            p.setOnPreparedListener {
                playerPrepared = true
                binding.saveButton.isEnabled = transformer == null
                binding.galleryButton.isEnabled = transformer == null
                applyTransform()
                it.seekTo(trimStartMs, MediaPlayer.SEEK_CLOSEST)
                it.start()
                handler.removeCallbacks(loopRunnable)
                handler.post(loopRunnable)
            }
            p.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "Preview error $what/$extra")
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "Preview failed", e)
            Toast.makeText(this, R.string.error_video_unreadable, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun releasePlayer() {
        handler.removeCallbacks(loopRunnable)
        playerPrepared = false
        player?.release()
        player = null
    }

    override fun onPause() {
        super.onPause()
        try { if (playerPrepared) player?.pause() } catch (_: IllegalStateException) {}
    }

    override fun onResume() {
        super.onResume()
        try { if (playerPrepared) player?.start() } catch (_: IllegalStateException) {}
    }

    // --- Export ----------------------------------------------------------

    /** Whether the finished export becomes the wallpaper or only joins the gallery. */
    private var useWhenDone = true

    private fun startExport(useNow: Boolean) {
        useWhenDone = useNow
        val region = visibleRegion() ?: return
        val (left, top, w, h) = region.toList()

        // Crop, in normalised device coordinates (-1..1, y up).
        val effects = mutableListOf<Effect>()
        val optimize = binding.optimizeSwitch.isChecked
        if (optimize) effects += FrameDropEffect.createDefaultFrameDropEffect(TARGET_FPS)
        // Enhance runs on the full source picture (before the crop), like the preview.
        val enh = enhance
        if (!enh.isIdentity) effects += EnhanceEffect(enh)
        val framing = framingParams()
        val outW: Int
        val outH: Int
        if (framing == null) {
            val isFullFrame = w >= videoW - 1 && h >= videoH - 1
            if (!isFullFrame) {
                val ndc = CropMath.toNdc(left, top, w, h, videoW, videoH)
                effects += Crop(ndc[0], ndc[1], ndc[2], ndc[3])
            }
            // Output size: the cropped area, capped to 1080 px wide when optimizing
            // (never upscaled), with even dimensions as encoders require.
            val size = CropMath.outputSize(w, h, optimize, MAX_WIDTH)
            outW = size[0]; outH = size[1]
        } else {
            // Whole video, fitted on a screen-shaped canvas with the background around it.
            val canvasWidth = if (optimize) MAX_WIDTH else minOf(maxOf(videoW, MAX_WIDTH), 1440)
            val size = Framing.canvasSize(canvasWidth, screenW, screenH)
            outW = size[0]; outH = size[1]
            effects += FramingEffect(framing, outW, outH, (trimEndMs - trimStartMs) * 1000L)
        }
        val look = grade
        if (!look.isIdentity) effects += ColorGradeEffect(look)
        effects += Presentation.createForWidthAndHeight(outW, outH, Presentation.LAYOUT_SCALE_TO_FIT)

        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(trimStartMs)
            .apply { if (trimEndMs < durationMs) setEndPositionMs(trimEndMs) }
            .build()
        val mediaItem = MediaItem.Builder()
            .setUri(sourceUri)
            .setClippingConfiguration(clipping)
            .build()
        val edited = EditedMediaItem.Builder(mediaItem)
            .setRemoveAudio(true) // wallpapers are silent
            .setEffects(Effects(emptyList(), effects))
            .build()

        val item = LibraryItem(
            id = Library.newId(),
            createdAt = System.currentTimeMillis(),
            durationMs = trimEndMs - trimStartMs,
            isGif = false,
            edited = fromItem,
            lookName = lookName(),
        )
        outputItem = item

        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(exportListener)
            .build()
        transformer = t

        setExporting(true)
        // Free the preview's hardware decoder for the export.
        releasePlayer()
        DiagLog.log("editor: export ${outW}x$outH, ${item.durationMs}ms, optimize=$optimize, look=$look, enhance=$enh")
        // HDR phone videos are tone-mapped to SDR: wallpapers don't need HDR,
        // and the color look is designed for (and previewed in) SDR.
        val composition = Composition.Builder(EditedMediaItemSequence(edited))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        t.start(composition, item.mediaFile(this).absolutePath)
        handler.post(progressRunnable)
    }

    private val exportListener = object : Transformer.Listener {
        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
            handler.removeCallbacks(progressRunnable)
            transformer = null
            val item = outputItem ?: return
            // Thumbnail + index on a background thread; then back to main.
            Thread {
                Library.makeThumbnail(this@EditorActivity, item)
                Library.add(this@EditorActivity, item)
                handler.post {
                    DiagLog.log("editor: export done, ${item.mediaFile(this@EditorActivity).length() / 1024} KB")
                    Toast.makeText(this@EditorActivity,
                        when {
                            !useWhenDone -> R.string.added_to_gallery
                            fromItem -> R.string.saved_as_copy
                            else -> R.string.saved_to_gallery
                        }, Toast.LENGTH_SHORT).show()
                    // The home screen selects it and, for "Save & use", asks
                    // Home / Lock / Both (one place owns applying).
                    setResult(RESULT_OK, android.content.Intent()
                        .putExtra(EXTRA_RESULT_ITEM_ID, item.id)
                        .putExtra(EXTRA_RESULT_APPLY, useWhenDone))
                    finish()
                }
            }.start()
        }

        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
            handler.removeCallbacks(progressRunnable)
            transformer = null
            Log.e(TAG, "Export failed", exportException)
            DiagLog.log("editor: export failed ${exportException.errorCodeName}: ${exportException.message}")
            outputItem?.mediaFile(this@EditorActivity)?.delete()
            outputItem = null
            setExporting(false)
            renderer?.getVideoInputSurface()?.let { startPlayer(it) }
            Toast.makeText(
                this@EditorActivity,
                getString(R.string.error_export_failed, exportException.errorCodeName),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun setExporting(exporting: Boolean) {
        binding.saveButton.isEnabled = !exporting && playerPrepared
        binding.galleryButton.isEnabled = !exporting && playerPrepared
        // Show "Saving…" on whichever button was pressed.
        binding.saveButton.setText(if (exporting && useWhenDone) R.string.saving else R.string.save_and_use)
        binding.galleryButton.setText(if (exporting && !useWhenDone) R.string.saving else R.string.add_to_gallery)
        binding.optimizeSwitch.isEnabled = !exporting
        binding.perfectLoopButton.isEnabled = !exporting
        binding.framingGroup.isEnabled = !exporting
        for (i in 0 until binding.framingGroup.childCount) binding.framingGroup.getChildAt(i).isEnabled = !exporting
        binding.trimSlider.isEnabled = !exporting && durationMs >= 300
        binding.tabGroup.isEnabled = !exporting
        binding.adjustSlider.isEnabled = !exporting
        binding.resetAdjustButton.isEnabled = !exporting
        binding.intensitySlider.isEnabled = !exporting
        binding.sharpenSlider.isEnabled = !exporting
        binding.denoiseSlider.isEnabled = !exporting
        binding.debandSwitch.isEnabled = !exporting
        binding.autoEnhanceSwitch.isEnabled = !exporting
        for (g in listOf(binding.filterRow, binding.adjustChips)) {
            for (i in 0 until g.childCount) g.getChildAt(i).isEnabled = !exporting
        }
        binding.cropFrame.isEnabled = !exporting
        binding.progressBar.visibility = if (exporting) View.VISIBLE else View.INVISIBLE
        binding.progressBar.isIndeterminate = true
        if (exporting) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        // Leaving mid-export: stop and discard the partial file.
        transformer?.let {
            it.cancel()
            outputItem?.mediaFile(this)?.delete()
        }
        transformer = null
        releasePlayer()
        releaseRendererBlocking()
    }

    companion object {
        /** Intent extra: the source is a gallery item; the result is saved as a new copy. */
        const val EXTRA_FROM_ITEM = "from_item"
        const val EXTRA_RESULT_ITEM_ID = "result_item_id"
        const val EXTRA_RESULT_APPLY = "result_apply"
        private const val TAG = "EditorActivity"
        private const val MAX_ZOOM = 5f
        private const val MIN_LOOP_MS = 1_500.0
        private const val MAX_WIDTH = 1080
        private const val TARGET_FPS = 30f
    }
}
