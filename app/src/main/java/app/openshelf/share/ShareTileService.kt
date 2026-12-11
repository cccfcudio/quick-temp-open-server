package app.openshelf.share

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import app.openshelf.R

/**
 * Android Quick Settings Tile allowing one-tap start/stop of the temporary server
 * directly from the system notification shade.
 */
class ShareTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val running = ShareHub.state.value.phase == ServerPhase.RUNNING
        val action = if (running) ShareService.ACTION_STOP else ShareService.ACTION_START
        val intent = Intent(this, ShareService::class.java).setAction(action)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
            // Foreground service launch may be restricted in some lockscreen states.
        }
        qsTile?.let { tile ->
            tile.state = if (running) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            tile.updateTile()
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val state = ShareHub.state.value
        val running = state.phase == ServerPhase.RUNNING
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                state.publicUrl != null -> getString(R.string.tunnel_up)
                running -> getString(R.string.server_running_at, state.port)
                else -> getString(R.string.server_stopped)
            }
        }
        tile.updateTile()
    }
}
