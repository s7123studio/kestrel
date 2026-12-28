package dev.kestrel.linux.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.kestrel.linux.R

class KestrelQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        when (KestrelEngineService.runMode.value) {
            ServiceRunMode.STOPPED -> KestrelEngineService.dispatch(this, KestrelEngineService.ACTION_START_DESKTOP)
            ServiceRunMode.DESKTOP_RUNNING -> KestrelEngineService.dispatch(this, KestrelEngineService.ACTION_FREEZE)
            ServiceRunMode.SMART_FROZEN -> KestrelEngineService.dispatch(this, KestrelEngineService.ACTION_THAW)
            ServiceRunMode.HEADLESS_SERVER -> KestrelEngineService.dispatch(this, KestrelEngineService.ACTION_STOP)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        when (KestrelEngineService.runMode.value) {
            ServiceRunMode.STOPPED -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = getString(R.string.tile_stopped)
            }
            ServiceRunMode.DESKTOP_RUNNING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = getString(R.string.tile_plasma)
            }
            ServiceRunMode.HEADLESS_SERVER -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = getString(R.string.tile_server)
            }
            ServiceRunMode.SMART_FROZEN -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = getString(R.string.tile_frozen)
            }
        }
        tile.updateTile()
    }
}
