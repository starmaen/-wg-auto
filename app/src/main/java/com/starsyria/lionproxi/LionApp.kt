package com.starsyria.lionproxi

import android.app.Application

class LionApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Notif.createChannels(this)
        Advanced.init(this)
        if (Store.settings.value.advanced) {
            Thread {
                try {
                    Advanced.refresh()
                    Advanced.cleanupOrphans()
                } catch (_: Throwable) {
                }
            }.start()
        }
    }
}
