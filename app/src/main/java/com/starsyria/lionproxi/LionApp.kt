package com.starsyria.lionproxi

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LionApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

        // 🧹 الحذف التلقائي: تنشيف عند إقلاع التطبيق ثم كل 6 ساعات ما دامت العملية حيّة
        // (المنتهي صلاحيته + من بلغ حد الإخفاقات المتتالية حسب إعدادات المستخدم).
        scope.launch {
            runCatching { ProxyHealth.sweep("عند بدء التطبيق") }
            while (isActive) {
                delay(6 * 60 * 60 * 1000L)
                if (Store.profiles.value.isNotEmpty()) runCatching { ProxyHealth.sweep("دوري") }
            }
        }
    }
}
