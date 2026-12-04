package com.nikhil.lanshare

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Quick Settings tile "Cast to laptop": tap to show this phone's screen (and sound) on
 * the laptop, tap again to stop. Highlighted while casting.
 */
class CastTile : TileService() {
    override fun onStartListening() {
        val to = CastService.castingTo
        qsTile?.apply {
            state = if (to != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Cast to laptop"
            subtitle = to?.let { "On · ${it.name}" } ?: "Show this screen"
            updateTile()
        }
    }

    override fun onClick() {
        if (CastService.castingTo != null) {
            Log.i("LanShare", "tile: stop casting")
            CastService.stop(this)
            qsTile?.apply { state = Tile.STATE_INACTIVE; subtitle = "Show this screen"; updateTile() }
            return
        }
        Log.i("LanShare", "tile: cast to laptop")
        val i = Intent(this, CastActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 8, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }
}
