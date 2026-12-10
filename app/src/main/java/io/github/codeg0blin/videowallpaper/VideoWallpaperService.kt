package io.github.codeg0blin.videowallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.app.WallpaperManager
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import java.io.IOException

/**
 * Renders the user's chosen video as a looping live wallpaper.
 *
 * Android creates a new Engine instance per surface that needs the wallpaper
 * (home screen, lock screen, or both — depending on OEM/launcher behavior),
 * so each Engine owns its own MediaPlayer to avoid cross-talk between them.
 */
open class VideoWallpaperService : WallpaperService() {

    /**
     * True for [LockScreenWallpaperService]: a second entry in the wallpaper
     * picker so home and lock always get separate wallpaper instances. On
     * Android 14+ each instance also asks the system which screen it is on.
     */
    protected open val isLockComponent: Boolean get() = false

    override fun onCreateEngine(): Engine = VideoEngine()

    inner class VideoEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener {

        private var mediaPlayer: MediaPlayer? = null

        // Which preference this instance plays: the home video or the lock video.
        private var targetKey = PREF_VIDEO_URI
        private var loadedUri: String? = null

        private fun resolveTargetKey(): String {
            if (Build.VERSION.SDK_INT >= 34 && !isPreview) {
                val f = wallpaperFlags
                if (f == WallpaperManager.FLAG_LOCK) return PREF_VIDEO_URI_LOCK
                if (f and WallpaperManager.FLAG_SYSTEM != 0) return PREF_VIDEO_URI
            }
            return if (isLockComponent) PREF_VIDEO_URI_LOCK else PREF_VIDEO_URI
        }

        /** The video for this screen; the lock screen falls back to the home video. */
        private fun effectiveUri(): String? {
            val p = prefs ?: return null
            return if (targetKey == PREF_VIDEO_URI_LOCK) {
                p.getString(PREF_VIDEO_URI_LOCK, null) ?: p.getString(PREF_VIDEO_URI, null)
            } else {
                p.getString(PREF_VIDEO_URI, null)
            }
        }

        /** Forgets this screen's video (file gone or unreadable). */
        private fun clearSelection() {
            val p = prefs ?: return
            val key = if (targetKey == PREF_VIDEO_URI_LOCK && p.contains(PREF_VIDEO_URI_LOCK)) PREF_VIDEO_URI_LOCK else PREF_VIDEO_URI
            p.edit().remove(key).apply()
        }

        private fun flagsForLog(): String =
            if (Build.VERSION.SDK_INT >= 34 && !isPreview) wallpaperFlags.toString() else "n/a"

        override fun onWallpaperFlagsChanged(which: Int) {
            super.onWallpaperFlagsChanged(which)
            val k = resolveTargetKey()
            if (k != targetKey) {
                DiagLog.log("now showing on ${if (k == PREF_VIDEO_URI_LOCK) "lock" else "home"} screen")
                targetKey = k
                currentHolder?.let { preparePlayer(it) }
            }
        }
        private var prefs: SharedPreferences? = null
        // @Volatile because the GIF path reads it on the render thread.
        @Volatile
        private var visible = false

        // Counts consecutive prepare attempts that ended in a "transient"
        // error in a row, so a genuinely broken source (not just a one-off
        // state-machine hiccup) can't retry forever and spin the CPU.
        private var consecutiveErrorRetries = 0

        // Tracks whether *we* believe the player is currently started, kept
        // independently of MediaPlayer.isPlaying(). On some OEM MediaPlayer
        // implementations (observed here) isPlaying() can lag behind the
        // actual native state transition by a short window, so relying on it
        // alone to guard against a duplicate start() call isn't reliable —
        // two onVisibilityChanged(true) calls landing close together (a known
        // quirk during unlock animations on some launchers) could both see
        // isPlaying()==false and both call start(), producing error -38.
        private var weBelieveStarted = false

        // The playback speed we last pushed to the current MediaPlayer. A new
        // player always starts at 1.0, so this resets whenever the player is
        // released. Tracking it (rather than skipping the call whenever the
        // requested speed is 1.0) is what lets the slider return to normal
        // speed after being moved, without touching playbackParams needlessly.
        private var appliedSpeed = 1.0f

        // Kept so the pref listener can trigger a re-prepare with the
        // correct surface without waiting for the next onSurfaceCreated.
        private var currentHolder: SurfaceHolder? = null

        // Owns the EGL/GL pipeline that draws video frames with real Fill/Fit
        // crop-or-letterbox math (see VideoFrameRenderer) — replaces the old
        // direct MediaPlayer-to-Surface path, since setVideoScalingMode() is
        // a no-op on a WallpaperService Engine's surface (issue #1).
        private var renderer: VideoFrameRenderer? = null

        // All renderer/EGL calls (start, drawFrame, release) must happen on
        // this single thread — EGL contexts are thread-confined. Created in
        // onSurfaceCreated, quit in onSurfaceDestroyed.
        private var renderThread: HandlerThread? = null
        private var renderHandler: Handler? = null

        // GIF playback (issue #2). gifPlayer is only touched on the render
        // thread; everything that changes it is posted to renderHandler.
        // prepareGeneration is bumped by every releasePlayer() so a GIF load
        // that is still in flight when the selection changes (or the surface
        // goes away) discards its result instead of starting stale playback.
        private var gifPlayer: GifPlayer? = null

        @Volatile
        private var prepareGeneration = 0

        // --- Freeze recovery ---------------------------------------------
        // Main-thread handler for MediaPlayer retries and the stall watchdog.
        private val mainHandler = Handler(Looper.getMainLooper())

        // Uptime of the last decoded video frame (written from whatever
        // thread SurfaceTexture calls back on, read on main).
        @Volatile
        private var lastFrameAtMs = 0L

        // True only when the current MediaPlayer decodes into the renderer's
        // SurfaceTexture, i.e. when frame callbacks exist to watch at all.
        private var playerUsesRenderer = false

        // Set when playback broke while the wallpaper was hidden; the next
        // time it becomes visible we rebuild the player instead of leaving
        // a dead (frozen) one on screen.
        private var needsReprepare = false

        // Last known decoded video size; kept across player rebuilds of the
        // same video so a redraw never has to guess (see drawFrameRunnable).
        @Volatile
        private var knownVideoWidth = 0
        @Volatile
        private var knownVideoHeight = 0

        // Auto-change: re-checks while the wallpaper stays visible for a
        // long time (the main check happens each time it becomes visible).
        // --- Smooth loop -------------------------------------------------
        private var clipDurationMs = 0

        private fun smoothLoopActive(): Boolean =
            prefs?.getBoolean(PREF_SMOOTH_LOOP, false) == true && !unlockMode() && gifPlayer == null

        /**
         * Drives the renderer's blend into the first frame over the last
         * part of each loop. Polls the position only near the end; sleeps
         * the rest of the time.
         */
        private val loopTicker = object : Runnable {
            override fun run() {
                mainHandler.removeCallbacks(this)
                val p = mediaPlayer
                val r = renderer
                if (!visible || p == null || !playerPrepared || r == null || !smoothLoopActive()) {
                    r?.loopFade = 0f
                    return
                }
                val dur = clipDurationMs
                if (dur < 800) return // too short to blend meaningfully
                val pos = try { p.currentPosition } catch (e: IllegalStateException) { return }
                val window = minOf(500, dur / 4)
                val remaining = dur - pos
                if (remaining < window) {
                    val t = (1f - remaining.toFloat() / window).coerceIn(0f, 1f)
                    r.loopFade = t * t * (3f - 2f * t)
                    mainHandler.postDelayed(this, 16)
                } else {
                    r.loopFade = 0f
                    val speed = (prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED).coerceAtLeast(0.25f)
                    val sleep = ((remaining - window - 60) / speed).toLong().coerceIn(16L, 1000L)
                    mainHandler.postDelayed(this, sleep)
                }
            }
        }

        // --- Double-tap -------------------------------------------------
        private var lastTapAt = 0L
        private var lastTapX = 0
        private var lastTapY = 0

        override fun onCommand(action: String?, x: Int, y: Int, z: Int, extras: Bundle?, resultRequested: Boolean): Bundle? {
            if (action == WallpaperManager.COMMAND_TAP && !isPreview) onTap(x, y)
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        private fun onTap(x: Int, y: Int) {
            val mode = prefs?.getString(PREF_DOUBLE_TAP, TAP_OFF) ?: TAP_OFF
            if (mode == TAP_OFF || targetKey != PREF_VIDEO_URI) return
            val now = SystemClock.uptimeMillis()
            val slop = (100 * resources.displayMetrics.density).toInt()
            if (now - lastTapAt < 400 && Math.abs(x - lastTapX) < slop && Math.abs(y - lastTapY) < slop) {
                lastTapAt = 0L
                DiagLog.log("double-tap: $mode")
                when (mode) {
                    TAP_NEXT -> Library.nextAfterActive(this@VideoWallpaperService)
                        ?.let { Library.setActive(this@VideoWallpaperService, it) }
                    TAP_REPLAY -> replayClip()
                }
            } else {
                lastTapAt = now
                lastTapX = x
                lastTapY = y
            }
        }

        private fun replayClip() {
            if (unlockMode()) {
                lastPlayOnceAt = 0L
                playOnce("double-tap")
                return
            }
            val p = mediaPlayer ?: return
            if (!playerPrepared) return
            try {
                p.seekTo(0)
                if (!weBelieveStarted && visible) {
                    p.start()
                    weBelieveStarted = true
                }
            } catch (e: IllegalStateException) { }
        }

        private val rotationRunnable = Runnable {
            if (visible) {
                if (!maybeRotate()) scheduleRotationCheck()
            }
        }

        /**
         * Switches to the next gallery item if auto-change is on and the
         * chosen interval has passed. Writing the preference makes every
         * engine (home, lock, preview) load the new video through
         * onSharedPreferenceChanged. Returns true if it switched.
         */
        private fun screenName() = if (targetKey == PREF_VIDEO_URI_LOCK) "lock" else "home"

        /**
         * True if this instance draws the lock screen: Android 14+ says so in
         * the wallpaper flags; before that one instance always serves both.
         */
        private fun showsLockScreen(): Boolean {
            if (targetKey == PREF_VIDEO_URI_LOCK) return true
            if (Build.VERSION.SDK_INT >= 34 && !isPreview) {
                return wallpaperFlags and WallpaperManager.FLAG_LOCK != 0
            }
            return true
        }

        private fun maybeRotate(): Boolean {
            if (isPreview) return false
            val p = prefs ?: return false
            val hours = p.getInt(PREF_ROTATE_HOURS, 0)
            if (hours <= 0) return false
            // Auto-change rotates the lock screen. It runs in the instance that
            // draws the lock screen: its own lock instance, or a single
            // instance shared by both screens.
            if (!showsLockScreen()) {
                DiagLog.logThrottled("rot-home", "auto-change: skipped on home screen (flags=${flagsForLog()})")
                return false
            }
            val now = System.currentTimeMillis()
            val last = p.getLong(PREF_LAST_ROTATION_AT, 0L)
            if (last == 0L || last > now) {
                // First run, or the clock went backwards: start counting now.
                p.edit().putLong(PREF_LAST_ROTATION_AT, now).apply()
                DiagLog.log("auto-change: timer started (every ${hours}h)")
                return false
            }
            if (now - last < hours * 3_600_000L) {
                DiagLog.logThrottled("rot-wait", "auto-change: not due yet (${(hours * 3_600_000L - (now - last)) / 60_000} min left)")
                return false
            }
            val ctx = this@VideoWallpaperService
            val next = if (targetKey == PREF_VIDEO_URI_LOCK) Library.nextAfterLock(ctx) else Library.nextAfterActive(ctx)
            if (next == null) {
                DiagLog.log("auto-change: due, but the gallery needs 2+ wallpapers")
                return false
            }
            DiagLog.log("auto-change: switching the lock screen after ${hours}h")
            // Separate lock instance: change the lock video. Shared instance:
            // change the shared (home) video, which is what the lock screen shows.
            if (targetKey == PREF_VIDEO_URI_LOCK) Library.setLock(ctx, next, restartTimer = true)
            else Library.setActive(ctx, next)
            return true
        }

        private fun scheduleRotationCheck() {
            mainHandler.removeCallbacks(rotationRunnable)
            val p = prefs ?: return
            val hours = p.getInt(PREF_ROTATE_HOURS, 0)
            if (hours <= 0 || isPreview) return
            val due = p.getLong(PREF_LAST_ROTATION_AT, 0L) + hours * 3_600_000L
            val delay = (due - System.currentTimeMillis()).coerceIn(60_000L, hours * 3_600_000L)
            mainHandler.postDelayed(rotationRunnable, delay)
        }

        // --- Play on unlock ------------------------------------------------
        // In this mode the video plays once when the screen turns on and once
        // more when the phone is unlocked, then rests on its last frame.
        private var pendingPlay = false      // a trigger arrived while hidden/unready
        private var resumeOnVisible = false  // hidden in the middle of a play
        private var lastPlayOnceAt = 0L

        private fun unlockMode(): Boolean =
            prefs?.getString(PREF_PLAY_MODE, MODE_LOOP) == MODE_UNLOCK

        private val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!unlockMode()) return
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> pendingPlay = true
                    Intent.ACTION_SCREEN_ON -> {
                        pendingPlay = true
                        if (visible) playOnce("screen on")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        // Face/fingerprint unlock often lands right after
                        // screen-on: don't restart a play that just began.
                        val recent = SystemClock.uptimeMillis() - lastPlayOnceAt < 1500
                        if (weBelieveStarted && recent) return
                        pendingPlay = true
                        if (visible) playOnce("unlock")
                    }
                }
            }
        }

        /** Plays the clip once from the start (unlock mode). */
        private fun playOnce(reason: String) {
            val p = mediaPlayer
            if (p == null || !playerPrepared || !visible) {
                pendingPlay = true
                return
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastPlayOnceAt < 500) return
            lastPlayOnceAt = now
            pendingPlay = false
            resumeOnVisible = false
            try {
                p.seekTo(0)
                p.start()
                weBelieveStarted = true
                val speed = prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED
                if (speed != appliedSpeed) {
                    p.playbackParams = PlaybackParams().setSpeed(speed)
                    appliedSpeed = speed
                }
                DiagLog.log("play once ($reason)")
                startWatchdog()
            } catch (e: IllegalStateException) {
                DiagLog.log("play once failed: ${e.message}")
            }
        }

        // True between onPrepared and releasePlayer(): start() is legal.
        private var playerPrepared = false

        // Watchdog rebuilds in a row that didn't bring frames back. After
        // a couple, the GL pipeline itself (not just the player) is rebuilt.
        private var rebuildsWithoutFrames = 0

        private val retryPrepareRunnable = Runnable {
            if (!visible) {
                needsReprepare = true
                return@Runnable
            }
            currentHolder?.let { preparePlayer(it) }
        }

        // Safety net for every freeze the player doesn't report as an error
        // (e.g. Android silently reclaiming the hardware decoder for TikTok,
        // Reels, the camera...). While visible and supposedly playing, if no
        // new frame has arrived for STALL_TIMEOUT_MS, rebuild the player.
        private val watchdogRunnable = object : Runnable {
            override fun run() {
                mainHandler.removeCallbacks(this)
                if (!visible || currentHolder == null) return
                val player = mediaPlayer
                if (player != null && playerPrepared && playerUsesRenderer) {
                    val now = SystemClock.uptimeMillis()
                    if (!weBelieveStarted && !unlockMode()) {
                        // Visible but not playing — the exact state of a
                        // frozen, squashed frame. Kick the player again.
                        DiagLog.log("watchdog: visible but player not started — starting")
                        val speed = prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED
                        applySpeed(player, speed)
                    }
                    val stalledFor = now - lastFrameAtMs
                    // A clip resting on its last frame (unlock mode) is not a stall.
                    if (stalledFor > STALL_TIMEOUT_MS && weBelieveStarted) {
                        rebuildsWithoutFrames++
                        if (rebuildsWithoutFrames >= 3) {
                            DiagLog.log("watchdog: no frame for ${stalledFor}ms after " +
                                    "${rebuildsWithoutFrames - 1} player rebuilds — rebuilding renderer too")
                            rebuildsWithoutFrames = 0
                            restartPipeline()
                        } else {
                            DiagLog.log("watchdog: no frame for ${stalledFor}ms — rebuilding player")
                            currentHolder?.let { preparePlayer(it) }
                        }
                        return // onPrepared restarts the watchdog
                    }
                    if (lastFrameAtMs > watchdogStartedAtMs) {
                        // Real frames since the watchdog started: healthy.
                        consecutiveErrorRetries = 0
                        rebuildsWithoutFrames = 0
                        // Frames arrive but never reach the screen?
                        val r = renderer
                        if (r != null) {
                            val lastSwap = maxOf(r.lastSuccessfulSwapAtMs, watchdogStartedAtMs)
                            if (now - lastSwap > STALL_TIMEOUT_MS) {
                                DiagLog.log("watchdog: frames arriving but screen not updating " +
                                        "for ${now - lastSwap}ms — rebuilding renderer")
                                restartPipeline()
                                return
                            }
                        }
                    }
                }
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }

        /** Tears down player and GL renderer and builds both again. */
        private fun restartPipeline() {
            val holder = currentHolder ?: return
            mainHandler.removeCallbacks(retryPrepareRunnable)
            stopWatchdog()
            releasePlayer()
            releaseRenderer()
            initPipeline(holder)
        }

        private var watchdogStartedAtMs = 0L

        private fun startWatchdog() {
            watchdogStartedAtMs = SystemClock.uptimeMillis()
            lastFrameAtMs = watchdogStartedAtMs
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
        }

        private fun stopWatchdog() {
            mainHandler.removeCallbacks(watchdogRunnable)
        }

        // Draws exactly one frame using the current holder/player state.
        // Posted either by VideoFrameRenderer's onFrameAvailableListener
        // (normal case — a new decoded frame is ready) or directly by
        // startDrawLoopIfVisible() for a one-shot "redraw the last frame"
        // kick after a resize or becoming visible again, since a resize
        // alone doesn't produce a new video frame but does need a redraw
        // at the new viewport size.
        //
        // Deliberately NOT a fixed-rate timer: drawing unconditionally at
        // ~60fps regardless of whether a new frame had arrived wasted GPU
        // work on every redundant redraw of an unchanged frame, which adds
        // up for a continuously-running live wallpaper. Driving off actual
        // frame arrival means we draw only as often as the video itself
        // produces new frames.
        private val drawFrameRunnable = Runnable {
            val r = renderer ?: return@Runnable
            if (!visible) {
                // Hidden: don't draw, but still take queued frames out of
                // the SurfaceTexture so they can't pile up and stall the
                // decoder (the main cause of freezing after lock/unlock).
                if (gifPlayer == null) r.consumePendingFrames()
                return@Runnable
            }
            val holder = currentHolder ?: return@Runnable
            if (gifPlayer != null) {
                // GIF active: redraw the last uploaded frame (resize, becoming
                // visible, Fill/Fit change). New frames are driven by GifPlayer.
                r.drawGifFrame(holder.surfaceFrame.width(), holder.surfaceFrame.height())
                return@Runnable
            }
            // Use the remembered video size. Passing 0x0 whenever the player
            // wasn't marked as playing made the renderer fall back to
            // stretching the frame over the whole screen — the "squashed"
            // look that appeared together with a freeze.
            r.drawFrame(
                holder.surfaceFrame.width(),
                holder.surfaceFrame.height(),
                knownVideoWidth,
                knownVideoHeight
            )
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            prefs = PreferenceManager.getDefaultSharedPreferences(this@VideoWallpaperService)
            prefs?.registerOnSharedPreferenceChangeListener(this)
            DiagLog.init(this@VideoWallpaperService)
            targetKey = resolveTargetKey()
            DiagLog.log("engine created (preview=$isPreview, screen=${if (targetKey == PREF_VIDEO_URI_LOCK) "lock" else "home"})")
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                this@VideoWallpaperService, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            currentHolder = holder
            consecutiveErrorRetries = 0
            targetKey = resolveTargetKey()
            DiagLog.log("surface created (preview=$isPreview)")
            initPipeline(holder)
        }

        /** Starts the render thread + GL renderer, then prepares playback. */
        private fun initPipeline(holder: SurfaceHolder) {
            val thread = HandlerThread("VideoFrameRenderer").also { it.start() }
            renderThread = thread
            val handler = Handler(thread.looper)
            renderHandler = handler
            handler.post {
                val r = VideoFrameRenderer()
                if (r.start(holder.surface)) {
                    renderer = r
                    applyScalingModePref()
                    // Draw exactly when a new frame arrives, rather than
                    // polling on a fixed timer. The listener itself may
                    // fire on an arbitrary thread (per SurfaceTexture's
                    // docs), so hop back onto our own render thread via
                    // renderHandler before touching the renderer/GL state.
                    r.onFrameAvailableListener = {
                        lastFrameAtMs = SystemClock.uptimeMillis()
                        renderHandler?.post(drawFrameRunnable)
                    }
                } else {
                    Log.e(TAG, "VideoFrameRenderer failed to initialize — falling back to no crop/fit support")
                }
                // preparePlayer() reads renderer.getVideoInputSurface(), so
                // it must run after renderer is set (or confirmed failed)
                // above — not just "hopefully after", since this whole
                // block runs on the render thread while preparePlayer()
                // touches MediaPlayer, which needs to stay on the main
                // thread. Post back to main rather than calling directly.
                mainHandler.post {
                    // The surface may have been destroyed (e.g. a quick
                    // lock/unlock) while the renderer was initializing.
                    // Preparing against a dead surface used to throw, and
                    // the catch block then wiped the saved video.
                    if (currentHolder === holder) preparePlayer(holder)
                }
            }
        }

        override fun onVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            DiagLog.log("visible=$isVisible (${screenName()}, flags=${flagsForLog()}, lockEntry=$isLockComponent, preview=$isPreview, player=${mediaPlayer != null}, " +
                    "prepared=$playerPrepared, started=$weBelieveStarted)")
            if (isVisible) {
                startDrawLoopIfVisible()
            } else {
                stopDrawLoop()
            }
            renderHandler?.post {
                if (isVisible) gifPlayer?.start() else gifPlayer?.pause()
            }
            if (!isVisible) {
                stopWatchdog()
                mainHandler.removeCallbacks(rotationRunnable)
            } else {
                // If it's time for the next wallpaper, switching re-prepares
                // playback via the preference listener; nothing else to do.
                if (maybeRotate()) return
                scheduleRotationCheck()
            }
            if (isVisible && needsReprepare) {
                // Playback died while hidden: rebuild instead of resuming a
                // dead player (which is what showed up as a frozen frame
                // right after unlocking or leaving TikTok/Reels).
                needsReprepare = false
                currentHolder?.let { preparePlayer(it) }
                return
            }
            val player = mediaPlayer ?: return
            if (unlockMode()) {
                if (isVisible) {
                    when {
                        pendingPlay -> playOnce("visible")
                        resumeOnVisible -> try {
                            // Hidden mid-play (e.g. opened an app): finish the play.
                            player.start()
                            weBelieveStarted = true
                            resumeOnVisible = false
                            startWatchdog()
                        } catch (e: IllegalStateException) { }
                    }
                } else if (weBelieveStarted) {
                    try { player.pause() } catch (e: IllegalStateException) { }
                    weBelieveStarted = false
                    resumeOnVisible = true
                }
                return
            }
            // Route through applySpeed rather than calling start()/pause()
            // directly here. Having two independent call sites (this one and
            // the one inside preparePlayer's onPreparedListener) both touching
            // start()/pause() on the same MediaPlayer was racy — if a visibility
            // change and a prepare-completion landed close together, they could
            // stack an extra start() on top of one that was still resolving,
            // which some OEM MediaPlayer implementations (observed on
            // Adreno/TCL) turn into error -38. Funneling everything through
            // applySpeed keeps state transitions to one guarded path.
            val speed = prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED
            applySpeed(player, speed)
            if (isVisible) {
                startWatchdog()
                loopTicker.run()
            } else {
                mainHandler.removeCallbacks(loopTicker)
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            currentHolder = holder
            DiagLog.log("surface changed ${width}x$height (preview=$isPreview)")
            // Resize alone doesn't produce a new video frame, but the
            // viewport dimensions changed, so geometry needs recomputing
            // (handled inside drawFrame's cache-invalidation check) and
            // the screen needs a redraw at the new size.
            startDrawLoopIfVisible()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            currentHolder = null
            DiagLog.log("surface destroyed (preview=$isPreview)")
            mainHandler.removeCallbacks(retryPrepareRunnable)
            stopWatchdog()
            releasePlayer()
            releaseRenderer()
        }

        override fun onDestroy() {
            super.onDestroy()
            DiagLog.log("engine destroyed (preview=$isPreview)")
            try {
                unregisterReceiver(screenReceiver)
            } catch (e: IllegalArgumentException) {
                // Not registered.
            }
            prefs?.unregisterOnSharedPreferenceChangeListener(this)
            mainHandler.removeCallbacksAndMessages(null)
            releasePlayer()
            releaseRenderer()
        }

        /**
         * Stops the draw loop, releases the renderer's EGL/GL resources (on
         * the render thread, since EGL calls are thread-confined), then
         * quits the render thread itself. Safe to call even if nothing was
         * ever successfully initialized.
         */
        private fun releaseRenderer() {
            stopDrawLoop()
            val handler = renderHandler
            val r = renderer
            renderer = null
            if (handler != null && r != null) {
                handler.post { r.release() }
            }
            renderThread?.quitSafely()
            renderThread = null
            renderHandler = null
        }

        /**
         * Called whenever any SharedPreference changes — including writes from
         * MainActivity when the user adjusts speed, crop mode, or picks a new video.
         * Speed is applied cheaply to the running player; everything else needs a
         * full re-prepare since MediaPlayer doesn't support hot-swapping video source
         * or scaling mode mid-playback.
         */
        override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
            val holder = currentHolder ?: return
            when (key) {
                PREF_PLAYBACK_SPEED -> {
                    // Speed can be applied to the running player without re-preparing.
                    val speed = sharedPreferences?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED)
                        ?: DEFAULT_SPEED
                    mediaPlayer?.let { applySpeed(it, speed) }
                    renderHandler?.post { gifPlayer?.setSpeed(speed) }
                }
                PREF_SCALING_MODE -> {
                    // Unlike video URI, scaling mode doesn't need a full
                    // MediaPlayer re-prepare now that it's handled by the
                    // renderer's geometry rather than MediaPlayer itself —
                    // just update the renderer's mode on its own thread.
                    val handler = renderHandler
                    if (handler != null) {
                        handler.post {
                            applyScalingModePref()
                            // A paused or single-frame GIF won't redraw on its own.
                            if (gifPlayer != null) drawFrameRunnable.run()
                        }
                    }
                }
                PREF_PLAY_MODE, PREF_SMOOTH_LOOP -> {
                    preparePlayer(holder)
                }
                PREF_ROTATE_HOURS -> {
                    if (visible) scheduleRotationCheck()
                }
                PREF_VIDEO_URI, PREF_VIDEO_URI_LOCK -> {
                    // Only react if *this* screen's video actually changed.
                    if (effectiveUri() != loadedUri) {
                        knownVideoWidth = 0
                        knownVideoHeight = 0
                        preparePlayer(holder)
                    }
                }
            }
        }

        private fun preparePlayer(holder: SurfaceHolder) {
            mainHandler.removeCallbacks(retryPrepareRunnable)
            stopWatchdog()
            needsReprepare = false
            releasePlayer()

            val uriString = effectiveUri()
            loadedUri = uriString
            if (uriString.isNullOrBlank()) return
            val uri = try {
                Uri.parse(uriString)
            } catch (e: Exception) {
                Log.e(TAG, "Stored video URI was malformed", e)
                return
            }
            val speed = prefs?.getFloat(PREF_PLAYBACK_SPEED, DEFAULT_SPEED) ?: DEFAULT_SPEED
            // Confirm we still hold read permission before touching MediaPlayer.
            // Permission can be revoked out from under us at any time (user
            // action in system settings, storage change, etc.), and without
            // this check a revoked URI fails silently deep inside setDataSource
            // with no way for the user to tell why their wallpaper went blank.
            // Gallery items live in our own storage (file://) and need no
            // grant; only legacy picker URIs (content://) are checked.
            val stillGranted = if (uri.scheme == "file") {
                java.io.File(uri.path ?: "").exists()
            } else try {
                applicationContext.contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check persisted URI permissions", e)
                false
            }
            if (!stillGranted) {
                Log.w(TAG, "Lost read permission for stored video URI — clearing selection")
                DiagLog.log("lost permission to the video — selection cleared")
                clearSelection()
                return
            }

            if (GifFiles.looksLikeGif(applicationContext.contentResolver, uri)) {
                prepareGif(uri, speed)
                return
            }

            var created: MediaPlayer? = null
            try {
                val player = MediaPlayer()
                created = player
                player.setDataSource(applicationContext, uri)
                // Target the renderer's input Surface (backed by a
                // SurfaceTexture), not holder.surface directly. MediaPlayer
                // decodes into that texture; VideoFrameRenderer draws it to
                // holder.surface itself with real Fill/Fit crop/letterbox
                // math, since setVideoScalingMode() has no effect on a
                // WallpaperService Engine's surface (issue #1) — kept below
                // only as an intentional no-op fallback, see comment there.
                val inputSurface = renderer?.getVideoInputSurface()
                playerUsesRenderer = inputSurface != null
                if (inputSurface != null) {
                    player.setSurface(inputSurface)
                } else {
                    // Renderer not ready yet (still initializing on the
                    // render thread, or failed to start) — fall back to the
                    // raw surface so video still plays, just without
                    // crop/fit support, rather than showing nothing.
                    Log.w(TAG, "Renderer not ready — falling back to raw surface (no crop/fit)")
                    player.setSurface(holder.surface)
                }
                val playOnceMode = unlockMode()
                renderer?.dropLoopFrame()
                renderer?.loopFade = 0f
                player.isLooping = !playOnceMode
                if (playOnceMode) {
                    // Finished: MediaPlayer holds the last frame on screen.
                    player.setOnCompletionListener {
                        weBelieveStarted = false
                        resumeOnVisible = false
                    }
                }
                player.setVolume(0f, 0f) // wallpapers should be silent
                player.setOnVideoSizeChangedListener { _, w, h ->
                    if (w > 0 && h > 0) {
                        knownVideoWidth = w
                        knownVideoHeight = h
                    }
                }
                player.setOnPreparedListener {
                    playerPrepared = true
                    if (it.videoWidth > 0 && it.videoHeight > 0) {
                        knownVideoWidth = it.videoWidth
                        knownVideoHeight = it.videoHeight
                    }
                    DiagLog.log("player prepared ${it.videoWidth}x${it.videoHeight} (visible=$visible)")
                    clipDurationMs = try { it.duration } catch (e: IllegalStateException) { 0 }
                    // Smooth loop: the first frame drawn is the clip's start; keep a copy.
                    if (smoothLoopActive()) renderer?.captureNextFrame = true
                    // Note: consecutiveErrorRetries is reset by the watchdog
                    // once frames actually flow, not here — a file that
                    // prepares fine but errors on every frame must still
                    // count toward the retry limit.
                    if (playOnceMode) {
                        // Show the (new) clip once now if visible, else on the next trigger.
                        lastPlayOnceAt = 0L
                        if (visible) playOnce("prepared") else pendingPlay = true
                    } else {
                        applySpeed(it, speed)
                        if (visible) {
                            startWatchdog()
                            loopTicker.run()
                        }
                    }
                    startDrawLoopIfVisible()
                }
                player.setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "MediaPlayer error: what=$what extra=$extra")
                    DiagLog.log("player error what=$what extra=$extra (retry #${consecutiveErrorRetries + 1})")
                    // The player is unusable after any error — it's stuck in
                    // MEDIA_PLAYER_STATE_ERROR and further start()/pause() calls
                    // against it (e.g. from a later onVisibilityChanged) will just
                    // keep re-triggering the same error in a loop. Release it and
                    // clear the reference immediately so nothing else can touch
                    // this broken instance; only preparePlayer() (triggered here
                    // for the source-error case, or by the next onSurfaceCreated/
                    // pref change) creates a new, working one.
                    releasePlayer()
                    // Never wipe the saved video over a runtime error. On a
                    // Pixel the most common one is the hardware decoder being
                    // taken away by another app (TikTok, Reels, camera), which
                    // shows up as MEDIA_ERROR_SERVER_DIED (100) — the old code
                    // treated that as "bad file" and deleted the selection.
                    // Instead, rebuild the player with a growing delay, and
                    // only give up if it keeps failing without ever playing.
                    consecutiveErrorRetries++
                    if (consecutiveErrorRetries <= MAX_CONSECUTIVE_ERROR_RETRIES) {
                        val delay = (RETRY_BASE_DELAY_MS shl (consecutiveErrorRetries - 1))
                            .coerceAtMost(RETRY_MAX_DELAY_MS)
                        Log.w(TAG, "MediaPlayer error — retrying in ${delay}ms " +
                                "($consecutiveErrorRetries/$MAX_CONSECUTIVE_ERROR_RETRIES)")
                        mainHandler.postDelayed(retryPrepareRunnable, delay)
                    } else {
                        // Try again from scratch next time it becomes visible.
                        Log.e(TAG, "Giving up for now after $MAX_CONSECUTIVE_ERROR_RETRIES errors")
                        consecutiveErrorRetries = 0
                        needsReprepare = true
                    }
                    true
                }
                player.prepareAsync()
                mediaPlayer = player
            } catch (e: Exception) {
                // Usually transient (surface torn down mid-setup, decoder
                // busy). The URI permission was already verified above, so
                // keep the selection and try again later.
                Log.e(TAG, "Failed to prepare video wallpaper", e)
                DiagLog.log("prepare failed: ${e.javaClass.simpleName}: ${e.message}")
                if (created != null && created !== mediaPlayer) created.release()
                releasePlayer()
                needsReprepare = true
                if (visible) mainHandler.postDelayed(retryPrepareRunnable, RETRY_MAX_DELAY_MS)
            }
        }

        /**
         * Loads and starts a GIF wallpaper. File reading and parsing happen
         * on the render thread (GIFs can be several MB), and playback is
         * driven entirely from there. Needs the renderer; without one (GL
         * setup failed) GIFs are unsupported and nothing plays.
         */
        private fun prepareGif(uri: Uri, speed: Float) {
            val handler = renderHandler
            if (handler == null || renderer == null) {
                Log.w(TAG, "Renderer not ready — cannot play GIF")
                return
            }
            val generation = prepareGeneration
            handler.post {
                if (generation != prepareGeneration) return@post
                val gif = try {
                    GifDecoder.parse(GifFiles.readBytes(applicationContext.contentResolver, uri))
                } catch (e: GifFormatException) {
                    // The file itself is unusable — same treatment as a bad video source.
                    Log.e(TAG, "Selected GIF could not be decoded — clearing selection", e)
                    clearSelection()
                    return@post
                } catch (e: IOException) {
                    Log.e(TAG, "Could not read selected GIF — keeping selection", e)
                    return@post
                } catch (e: SecurityException) {
                    Log.e(TAG, "No permission to read selected GIF — keeping selection", e)
                    return@post
                } catch (e: OutOfMemoryError) {
                    Log.e(TAG, "Out of memory loading selected GIF — keeping selection", e)
                    return@post
                }
                if (generation != prepareGeneration) return@post

                val player = GifPlayer(handler, gif) { drawGifFrameNow(it) }
                player.setSpeed(speed)
                gifPlayer = player
                if (visible) player.start()
            }
        }

        /**
         * Called by GifPlayer on the render thread for every new frame:
         * uploads it to the GL texture and, if we're visible, draws it.
         * Returns false to stop playback (renderer or surface is gone, or
         * the upload failed).
         */
        private fun drawGifFrameNow(gif: GifDecoder): Boolean {
            val r = renderer ?: return false
            val holder = currentHolder ?: return false
            if (!r.uploadGifFrame(gif.pixels, gif.width, gif.height)) return false
            if (visible) {
                r.drawGifFrame(holder.surfaceFrame.width(), holder.surfaceFrame.height())
            }
            return true
        }

        /**
         * Single guarded entry point for all player state transitions
         * (start/pause) and speed changes. Called from onPreparedListener,
         * onVisibilityChanged, and onSharedPreferenceChanged (speed changes)
         * — must be safe to call repeatedly and in any order, since any two
         * of these can land close together. Guards against duplicate start()
         * calls using our own weBelieveStarted flag rather than
         * MediaPlayer.isPlaying(), since isPlaying() was observed to lag
         * behind the actual native state transition on this device closely
         * enough for two back-to-back calls to both see it as false.
         */
        private fun applySpeed(player: MediaPlayer, speed: Float) {
            // start()/pause() before onPrepared is illegal (error -38);
            // onPrepared calls this again once the player is ready.
            if (!playerPrepared) return
            // Unlock mode: only playOnce() starts playback; a speed change
            // while resting must not set the clip running.
            if (visible && !weBelieveStarted && unlockMode()) return
            try {
                if (visible) {
                    if (!weBelieveStarted) {
                        player.start()
                        weBelieveStarted = true
                    }
                    if (speed != appliedSpeed) {
                        player.playbackParams = PlaybackParams().setSpeed(speed)
                        appliedSpeed = speed
                    }
                } else {
                    // PlaybackParams can only be set on a running player on some
                    // OEM implementations, so briefly start, apply, then pause
                    // if we're not actually meant to be visible yet.
                    if (speed != 1.0f && !weBelieveStarted) {
                        player.start()
                        weBelieveStarted = true
                        player.playbackParams = PlaybackParams().setSpeed(speed)
                        appliedSpeed = speed
                    }
                    if (weBelieveStarted) {
                        player.pause()
                        weBelieveStarted = false
                    }
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Could not apply playback speed on this device", e)
                DiagLog.log("start/pause failed: ${e.message}")
            }
        }

        /**
         * Reads PREF_SCALING_MODE and applies it to the renderer, mapping
         * from MediaPlayer's int constants (what the pref/UI already use)
         * to our ScalingMode enum. Safe to call even if renderer isn't
         * ready yet — it's a no-op until the next time it's called after
         * the renderer exists.
         */
        private fun applyScalingModePref() {
            val r = renderer ?: return
            val modeInt = prefs?.getInt(PREF_SCALING_MODE, DEFAULT_SCALING_MODE) ?: DEFAULT_SCALING_MODE
            val mode = if (modeInt == MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) {
                VideoFrameRenderer.ScalingMode.FIT
            } else {
                // Default/VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING and
                // any unrecognized value both fall back to FILL, matching
                // DEFAULT_SCALING_MODE's existing crop-based default below.
                VideoFrameRenderer.ScalingMode.FILL
            }
            r.setScalingMode(mode)
        }

        /**
         * Posts a single redraw if we're visible. Normal frame updates are
         * driven by VideoFrameRenderer's onFrameAvailableListener now, not
         * this — this exists only for the cases where the screen needs a
         * redraw but a new video frame hasn't necessarily arrived: becoming
         * visible again (the last frame may be stale/never drawn at the
         * current size) and after preparePlayer's onPreparedListener fires
         * (first frame may already be available by then). Safe to call
         * repeatedly; each call just posts one more draw.
         */
        private fun startDrawLoopIfVisible() {
            if (!visible) return
            renderHandler?.post(drawFrameRunnable)
        }

        /** No-op now that drawing is event-driven rather than a loop —
         * kept so call sites (onVisibilityChanged) don't need to change,
         * and as a hook if a pending one-shot draw ever needs cancelling.
         */
        private fun stopDrawLoop() {
            renderHandler?.removeCallbacks(drawFrameRunnable)
        }

        private fun releasePlayer() {
            mainHandler.removeCallbacks(loopTicker)
            renderer?.loopFade = 0f
            // Invalidate any GIF load still in flight, and stop/discard the
            // active GIF player on the render thread that owns it. If there
            // is no render thread any more, nothing else can be using it.
            prepareGeneration++
            val gifHandler = renderHandler
            if (gifHandler != null) {
                gifHandler.post {
                    gifPlayer?.release()
                    gifPlayer = null
                }
            } else {
                gifPlayer = null
            }
            mediaPlayer?.let {
                try {
                    if (it.isPlaying) it.stop()
                } catch (e: IllegalStateException) {
                    // already stopped/released — safe to ignore
                }
                it.release()
            }
            mediaPlayer = null
            playerUsesRenderer = false
            playerPrepared = false
            resumeOnVisible = false
            weBelieveStarted = false
            appliedSpeed = 1.0f
        }
    }

    companion object {
        private const val TAG = "VideoWallpaperService"
        private const val MAX_CONSECUTIVE_ERROR_RETRIES = 5
        private const val RETRY_BASE_DELAY_MS = 500L
        private const val RETRY_MAX_DELAY_MS = 8_000L
        private const val WATCHDOG_INTERVAL_MS = 1_500L
        private const val STALL_TIMEOUT_MS = 4_000L
        /** The home-screen video (also the lock video unless one is set). */
        const val PREF_VIDEO_URI = "selected_video_uri"
        /** The lock-screen video; unset = same as home. */
        const val PREF_VIDEO_URI_LOCK = "lock_video_uri"
        const val PREF_PLAYBACK_SPEED = "playback_speed"
        const val PREF_SCALING_MODE = "scaling_mode"
        /** Auto-change interval in hours; 0 = off (manual only). */
        const val PREF_ROTATE_HOURS = "rotate_hours"
        /** Wall-clock time the wallpaper was last changed (manually or automatically). */
        const val PREF_LAST_ROTATION_AT = "last_rotation_at"
        /** [MODE_LOOP] (default) or [MODE_UNLOCK] (play once on screen-on and unlock). */
        const val PREF_PLAY_MODE = "play_mode"
        const val MODE_LOOP = "loop"
        const val MODE_UNLOCK = "unlock"
        /** Boolean: blend the end of each loop into its first frame. */
        const val PREF_SMOOTH_LOOP = "smooth_loop"
        /** [TAP_OFF], [TAP_NEXT] or [TAP_REPLAY]. */
        const val PREF_DOUBLE_TAP = "double_tap"
        const val TAP_OFF = "off"
        const val TAP_NEXT = "next"
        const val TAP_REPLAY = "replay"
        const val DEFAULT_SPEED = 1.0f
        const val DEFAULT_SCALING_MODE = MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
    }
}