package com.starsyria.lionproxi

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Quick Settings tile: tap to connect / disconnect without opening the app. */
class LionTileService : TileService() {
    private var job: Job? = null

    override fun onStartListening() {
        job = CoroutineScope(Dispatchers.Main).launch {
            VpnState.state.collect { render(it) }
        }
    }

    override fun onStopListening() {
        job?.cancel()
    }

    private fun render(s: ConnState) {
        val t = qsTile ?: return
        t.state = if (s == ConnState.CONNECTED) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Lion Proxi"
        if (Build.VERSION.SDK_INT >= 29) {
            t.subtitle = when (s) {
                ConnState.CONNECTED -> "متصل"
                ConnState.CONNECTING -> "جارٍ الاتصال"
                ConnState.RECONNECTING -> "إعادة الاتصال"
                ConnState.ERROR -> "فشل"
                ConnState.DISCONNECTED -> "غير متصل"
            }
        }
        t.updateTile()
    }

    override fun onClick() {
        val s = VpnState.state.value
        if (s == ConnState.CONNECTED || s == ConnState.CONNECTING || s == ConnState.RECONNECTING) {
            stopVpn(this)
            return
        }
        if (Store.activeProfile() == null || VpnService.prepare(this) != null) {
            openApp()
            return
        }
        startVpn(this)
    }

    @Suppress("DEPRECATION")
    private fun openApp() {
        val i = Intent(this, com.star.wgauto.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(i)
        }
    }
}
