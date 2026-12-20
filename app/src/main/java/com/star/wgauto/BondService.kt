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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * خدمة أمامية مستقلة للدمج الذكي (SmartBond):
 * توزيع اتصالات TCP بين الواي فاي وكل شرائح الجوال بالروت، مع إشعار حالة حي،
 * توقف مؤقت تلقائي عند وجود نفق VPN واستئناف فور إيقافه، وعودة مع الإقلاع.
 *
 * مستقلة تماماً عن AutoService: إيقاف أي منهما لا يمس الآخر ولا الأنفاق.
 */
class BondService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: BondEngine? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "WG Auto — الدمج", NotificationManager.IMPORTANCE_LOW)
        )
        // نرفع الخدمة أمامياً فوراً (البدء عبر startForegroundService إلزامي)
        startForegroundWith(textFor(BondEngine.state.value))
        val e = BondEngine(this)
        engine = e
        scope.launch {
            BondEngine.state.collect { st ->
                if (st.mode != "off") startForegroundWith(textFor(st))
            }
        }
        e.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWith(textFor(BondEngine.state.value))
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        engine?.stop()
        engine = null
        super.onDestroy()
    }

    /** المستخدم سحب التطبيق من الأخيرة: حاول البقاء حياً (نفس أسلوب AutoService). */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            ContextCompat.startForegroundService(this, Intent(this, BondService::class.java))
        } catch (e: Exception) {
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun textFor(st: BondState): String = when (st.mode) {
        "running" -> {
            val parts = st.links.filter { it.enabled }
                .joinToString(" ↔ ") { "${it.title.removeSuffix(" 🌍")} ${it.sharePct}%" }
            if (parts.isEmpty())
                "دمج نشط • اتصالات نشطة ${st.activeConns}"
            else
                "دمج نشط: $parts • اتصالات نشطة ${st.activeConns}"
        }
        "paused" -> "متوقف مؤقتاً — نفق VPN نشط (استئناف تلقائي)"
        "error" -> st.errorMsg.ifEmpty { "خطأ في خدمة الدمج" }
        "starting" -> "جارٍ تشغيل الدمج…"
        else -> "خدمة الدمج"
    }

    private fun startForegroundWith(text: String) {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("WG Auto — الدمج الذكي")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, NOTIF_ID, n,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    companion object {
        const val CHANNEL = "wgauto_bond"
        const val NOTIF_ID = 21

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, BondService::class.java))
            } catch (e: Exception) {
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, BondService::class.java))
            } catch (e: Exception) {
            }
        }
    }
}
