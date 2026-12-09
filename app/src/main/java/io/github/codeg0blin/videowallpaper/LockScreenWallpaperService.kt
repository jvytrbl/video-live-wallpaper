package io.github.codeg0blin.videowallpaper

/**
 * "LivePaper · Lock screen": the same wallpaper, listed separately so the
 * lock screen gets its own instance and plays the lock-screen video.
 */
class LockScreenWallpaperService : VideoWallpaperService() {
    override val isLockComponent: Boolean get() = true
}
