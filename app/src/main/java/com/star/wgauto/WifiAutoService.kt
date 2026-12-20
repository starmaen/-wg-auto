package com.star.wgauto

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * خدمة أمامية للاتصال التلقائي بالواي فاي: تفحص الشبكات المتوفرة وتتصل تلقائياً
 * بالشبكات التي أضافها المستخدم (بكلمة سرها أو الشبكات المفتوحة التي سمح بها) عبر الروت.
 */
class WifiAutoService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private var rootOk = false
    private val app get() = application as WgApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "WG Auto — واي فاي تلقائي", NotificationManager.IMPORTANCE_LOW)
        )
        startForegroundWith(textFor(WifiAuto.state.value))
        scope.launch {
            WifiAuto.state.collect { st ->
                if (st.running) startForegroundWith(textFor(st))
            }
        }
        loopJob = scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWith(textFor(WifiAuto.state.value))
        return START_STICKY
    }

    override fun onDestroy() {
        loopJob?.cancel()
        scope.cancel()
        WifiAuto.state.value = WifiAuto.state.value.copy(running = false, busy = false, scanning = false)
        super.onDestroy()
    }

    /** المستخدم سحب التطبيق من الأخيرة: حاول البقاء حياً (نفس أسلوب AutoService). */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            ContextCompat.startForegroundService(this, Intent(this, WifiAutoService::class.java))
        } catch (e: Exception) {
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun textFor(st: WifiState): String = when {
        st.busy && st.lastEvent.isNotEmpty() -> st.lastEvent
        st.connectedSsid.isNotEmpty() -> "متصل بالواي فاي: ${st.connectedSsid}"
        st.lastEvent.isNotEmpty() -> st.lastEvent
        else -> "الاتصال التلقائي بالواي فاي مفعّل"
    }

    private suspend fun loop() {
        WifiAuto.state.value = WifiAuto.state.value.copy(running = true, scanning = false, busy = false)
        var tick = 0
        while (scope.isActive) {
            try {
                step(tick)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                WifiAuto.state.value = WifiAuto.state.value.copy(
                    busy = false, scanning = false,
                    lastEvent = "خطأ: ${e.message ?: "غير معروف"}"
                )
            }
            tick++
            delay(15_000)
        }
    }

    private suspend fun step(tick: Int) {
        // فحص الروت كل دقيقتين فقط حتى لا تتكرر نافذة السماح إن كان مرفوضاً
        if (tick % 8 == 0) rootOk = RootTools.isRooted()
        if (!rootOk) {
            WifiAuto.state.value = WifiAuto.state.value.copy(
                connectedSsid = "", lastEvent = "الروت غير ممنوح — الاتصال التلقائي لا يعمل"
            )
            return
        }
                // شبكات النظام المحفوظة تُقرأ بالروت: كلمات السر يغيّرها برنامج خارجي باستمرار،
        // فنعيد القراءة دورياً (كل 4 دورات ≈ دقيقة) ونحدّث المخزون قبل كل محاولة اتصال.
        if (tick % 4 == 0 || rootSaved.isEmpty()) {
            val fresh = try { RootWifiStore.readAll() } catch (e: Exception) { emptyList() }
            if (fresh.isNotEmpty()) {
                rootSaved = fresh
                mergeRootSaved(fresh)
            }
        }
        val autoSaved = autoTargets()
        if (autoSaved.isEmpty() && tick % 8 != 0) {
            // لا شبكات محفوظة: نكتفي بتحديث حالة الاتصال دون فحص مستمر
            WifiAuto.state.value = WifiAuto.state.value.copy(
                connectedSsid = WifiAuto.currentSsid(),
                lastEvent = "لا شبكات محفوظة — اضغط «قراءة كلمات السر بالروت» أو أضف شبكة يدوياً"
            )
            return
        }
        // تشغيل الواي فاي إن كان مطفأً
        if (!WifiAuto.wifiReady()) {
            WifiAuto.enableWifi()
            delay(3000)
        }
        val current = WifiAuto.currentSsid()
        // المسح كل 3 دورات (~45 ثانية) لتقليل البطارية وتجاوز حدّ المسح في أندرويد
        if (tick % 3 == 0) {
            WifiAuto.state.value = WifiAuto.state.value.copy(scanning = true)
            val nets = WifiAuto.scan()
            WifiAuto.state.value = WifiAuto.state.value.copy(
                networks = nets, scanning = false, connectedSsid = current
            )
        }
        if (autoSaved.isEmpty()) {
            WifiAuto.state.value = WifiAuto.state.value.copy(
                connectedSsid = current,
                lastEvent = "لا شبكات محفوظة — اضغط «قراءة كلمات السر بالروت» أو أضف شبكة يدوياً"
            )
            return
        }
        val target = WifiAuto.bestAutoTarget(autoSaved, WifiAuto.state.value.networks, current)
        if (target != null) {
            val sw = target.first
            WifiAuto.state.value = WifiAuto.state.value.copy(
                busy = true, lastEvent = "جارٍ الاتصال بـ ${sw.ssid}…"
            )
            val (_, msg) = WifiAuto.connect(sw.ssid, sw.password, sw.open)
            WifiAuto.state.value = WifiAuto.state.value.copy(
                busy = false,
                connectedSsid = WifiAuto.currentSsid(),
                lastEvent = msg
            )
        } else {
            WifiAuto.state.value = WifiAuto.state.value.copy(connectedSsid = current)
        }
    }

        private var rootSaved: List<RootWifiStore.Entry> = emptyList()

    /** يدمج شبكات النظام المقروءة بالروت في المخزون (كلمة السر الأحدث تفوز). */
    private fun mergeRootSaved(list: List<RootWifiStore.Entry>) {
        val cur = app.store.wifiSaved.value
        val bySsid = cur.associateBy { it.ssid }.toMutableMap()
        var changed = false
        for (e in list) {
            val old = bySsid[e.ssid]
            if (old == null) {
                bySsid[e.ssid] = SavedWifi(e.ssid, e.password, e.open, true)
                changed = true
            } else if (old.password != e.password || old.open != e.open) {
                bySsid[e.ssid] = old.copy(password = e.password, open = e.open)
                changed = true
            }
        }
        if (changed) app.store.updateWifiSaved { bySsid.values.toList() }
    }

    /** الشبكات المسموح بالاتصال التلقائي بها: المحفوظة في التطبيق + المقروءة بالروت. */
    private fun autoTargets(): List<SavedWifi> {
        val map = LinkedHashMap<String, SavedWifi>()
        app.store.wifiSaved.value.filter { it.auto }.forEach { map[it.ssid] = it }
        rootSaved.forEach { e ->
            val old = map[e.ssid]
            map[e.ssid] = if (old == null) SavedWifi(e.ssid, e.password, e.open, true)
            else old.copy(password = e.password, open = e.open)
        }
        return map.values.toList()
    }

    private fun startForegroundWith(text: String) {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("WG Auto — واي فاي تلقائي")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    companion object {
        const val CHANNEL = "wgauto_wifi"
        const val NOTIF_ID = 22

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, WifiAutoService::class.java))
            } catch (e: Exception) {
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, WifiAutoService::class.java))
            } catch (e: Exception) {
            }
        }
    }
}
