package app.kiro.voice

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick-settings tile "Kiro": opens the Kiro chat in talk mode (the app lock still comes first). */
class TalkTileService : TileService() {
    override fun onStartListening() {
        try {
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                updateTile()
            }
        } catch (t: Throwable) {
        }
    }

    override fun onClick() {
        try {
            if (isLocked) unlockAndRun { open() } else open()
        } catch (t: Throwable) {
            // never take the system UI's binder callback down
        }
    }

    private fun open() {
        try {
            val intent = TalkIntent.create(this)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            } else {
                // Android 12/13 only (below 34): the Intent overload is the one these versions have.
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
        }
    }
}
