package io.github.codeg0blin.videowallpaper

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * Quick Settings tile: switches to the next wallpaper in the gallery
 * (wrapping around). Changing the active-wallpaper preference is all it
 * takes; the running wallpaper picks it up through its preference listener.
 */
class NextWallpaperTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val next = Library.nextAfterActive(this)
        if (next == null) {
            Toast.makeText(this, R.string.tile_needs_two, Toast.LENGTH_SHORT).show()
            updateTile()
            return
        }
        Library.setActive(this, next)
        DiagLog.init(this)
        DiagLog.log("tile: next wallpaper")
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val count = Library.list(this).size
        tile.state = if (count >= 2) Tile.STATE_ACTIVE else Tile.STATE_UNAVAILABLE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            val index = Library.list(this).indexOfFirst { Library.isActive(this, it) }
            tile.subtitle = if (count >= 2 && index >= 0) getString(R.string.tile_position, index + 1, count)
            else getString(R.string.tile_needs_two_short)
        }
        tile.updateTile()
    }
}
