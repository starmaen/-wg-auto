package com.starsyria.lionproxi

import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.ServiceCompat
import hev.htproxy.TProxyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-tunnel VPN over SOCKS5 (hev-socks5-tunnel).
 *  - Kill switch: when the proxy drops, the TUN stays up and swallows traffic instead of leaking.
 *  - Auto-reconnect on network change / health-check failure, with failover to other profiles.
 */
class LionVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.starsyria.lionproxi.START"
        const val ACTION_STOP = "com.starsyria.lionproxi.STOP"
        private const val NOTIF_ID = 1
        private const val TUN_V4 = "198.18.0.1"
        private const val TUN_V6 = "fc00::1"
        private const val MAP_DNS = "198.18.0.2"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var pfd: ParcelFileDescriptor? = null
    private var configFile: File? = null
    private var nativeStarted = false
    private var statsJob: Job? = null
    private var watchJob: Job? = null
    private var recoverJob: Job? = null
    private val recovering = AtomicBoolean(false)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var netCb: ConnectivityManager.NetworkCallback? = null

    @Volatile private var userStopped = false
    @Volatile private var lastNetwork: Network? = null
    @Volatile private var netLost = false

    // ------------------------------------------------------------------ lifecycle

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            teardown()
            return START_NOT_STICKY
        }
        goForeground("جارٍ الاتصال…")
        val st = VpnState.state.value
        if (st == ConnState.CONNECTING || st == ConnState.CONNECTED || st == ConnState.RECONNECTING) {
            return START_NOT_STICKY
        }
        userStopped = false
        VpnState.set(ConnState.CONNECTING)
        AppLog.add("بدء الاتصال")
        scope.launch {
            try {
                initialConnect()
            } catch (e: Throwable) {
                fail(describe(e))
            }
        }
        return START_NOT_STICKY
    }

    private fun describe(e: Throwable): String =
        if (e is IllegalStateException) (e.message ?: "خطأ") else "${e.javaClass.simpleName}: ${e.message}"

    private fun goForeground(text: String) {
        val n = Notif.build(this, Notif.CH_VPN, text, LionVpnService::class.java, ACTION_STOP)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else 0
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
    }

    // ------------------------------------------------------------------ connect

    private suspend fun initialConnect() {
        val s = Store.settings.value
        if (s.splitMode == SplitMode.ONLY && s.splitApps.isEmpty()) {
            throw IllegalStateException("وضع «التطبيقات المحددة فقط» مفعّل ولم تحدد أي تطبيق")
        }
        // 🧹 تنظيف تلقائي قبل أي محاولة اتصال: المنتهي صلاحيته ومن بلغ حد الإخفاقات
        runCatching { ProxyHealth.sweep("قبل الاتصال") }
        val p = pickWorkingProfile()
        if (userStopped) return
        ensureTun(s, force = true)
        startEngine(p, s)
        onConnected(p)
    }

    private fun usableProfiles(): List<ProxyProfile> {
        val now = System.currentTimeMillis()
        return Store.profiles.value.filter { it.expiry == 0L || it.expiry > now }
    }

    private fun candidates(): List<ProxyProfile> {
        val usable = usableProfiles()
        val active = Store.activeProfile()?.takeIf { it.expiry == 0L || it.expiry > System.currentTimeMillis() }
            ?: return usable.take(1)
        if (!Store.settings.value.failover) return listOf(active)
        return listOf(active) + usable.filter { it.id != active.id }
    }

    /**
     * يختار بروكسياً للاتصال:
     *  - خيار الانتقاء التلقائي مفعّل → فحص كل الصالح على التوازي واختيار الأسرع العامل وجعله نشطاً.
     *  - وإلا → المسار اليدوي: النشط أولاً ثم البدائل بالترتيب.
     * كل فحص يمرّ عبر [ProxyHealth] حتى تُحدَّث عدّادات الإخفاقات ويُطبَّق الحذف التلقائي.
     */
    private suspend fun pickWorkingProfile(): ProxyProfile {
        if (userStopped) throw IllegalStateException("تم الإيقاف")
        val s = Store.settings.value
        if (s.autoPick) {
            val usable = usableProfiles()
            if (usable.isEmpty()) throw IllegalStateException("لا يوجد بروكسي صالح — أضف بروكسياً من تبويب «البروكسي»")
            val batch = ProxyHealth.autoSelect(usable)
            val winner = batch.bestId?.let { id -> Store.profiles.value.firstOrNull { it.id == id } }
            if (winner != null) {
                AppLog.add("الانتقاء التلقائي: ${winner.name} — ${batch.bestMs}ms من ${batch.tested} مرشّح")
                return winner
            }
            throw IllegalStateException(
                "الانتقاء التلقائي: لا بروكسي عامل من ${batch.tested}" +
                    if (batch.removed > 0) " (حُذف ${batch.removed} تلقائياً)" else "",
            )
        }
        val list = candidates()
        if (list.isEmpty()) throw IllegalStateException("اختر ملف بروكسي أولاً")
        var firstErr: String? = null
        for (p in list) {
            if (userStopped) throw IllegalStateException("تم الإيقاف")
            val o = ProxyHealth.testOne(p)
            AppLog.add("فحص ${p.name}: ${o.message}")
            if (o.ok) return p
            if (firstErr == null) firstErr = "${p.name}: ${o.message}"
        }
        throw IllegalStateException("تعذر استخدام البروكسي — $firstErr")
    }

    private fun ensureTun(s: AppSettings, force: Boolean) {
        synchronized(lock) { if (!force && pfd != null) return }
        val b = Builder()
            .setSession("Lion Proxi")
            .setMtu(s.mtu)
            .addAddress(TUN_V4, 32)
            .addRoute("0.0.0.0", 0)
            // IPv6 is always routed into the tunnel; when IPv6 is off the engine drops it, so nothing leaks outside.
            .addAddress(TUN_V6, 128)
            .addRoute("::", 0)
        if (s.dnsMode == DnsMode.PROXY) {
            b.addDnsServer(MAP_DNS)
        } else {
            s.customDns.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                try { b.addDnsServer(it) } catch (_: Exception) {}
            }
        }
        // Our own app is always excluded so its sockets (proxy link, hotspot relay, tests) never loop into the tunnel.
        when (s.splitMode) {
            SplitMode.ALL -> b.addDisallowedApplication(packageName)
            SplitMode.EXCEPT -> {
                b.addDisallowedApplication(packageName)
                s.splitApps.forEach { try { b.addDisallowedApplication(it) } catch (_: Exception) {} }
            }
            SplitMode.ONLY -> {
                var added = 0
                s.splitApps.filter { it != packageName }.forEach {
                    try { b.addAllowedApplication(it); added++ } catch (_: Exception) {}
                }
                if (added == 0) throw IllegalStateException("لم يتم العثور على التطبيقات المحددة")
            }
        }
        lastNetwork?.let { try { b.setUnderlyingNetworks(arrayOf(it)) } catch (_: Exception) {} }
        val fd = b.establish() ?: throw IllegalStateException("لم يمنح النظام إذن VPN")
        val old: ParcelFileDescriptor?
        synchronized(lock) { old = pfd; pfd = fd }
        closeQuiet(old)
    }

    private fun closeTun() {
        val old: ParcelFileDescriptor?
        synchronized(lock) { old = pfd; pfd = null }
        closeQuiet(old)
    }

    private fun startEngine(p: ProxyProfile, s: AppSettings) {
        val fd = synchronized(lock) { pfd } ?: throw IllegalStateException("لا يوجد نفق نشط")
        val ip = InetAddress.getByName(p.host).hostAddress ?: p.host
        File(filesDir, "tproxy.log").delete()
        val cfg = File(filesDir, "tproxy.yml")
        cfg.writeText(buildConfig(p, ip, s))
        configFile = cfg
        if (!TProxyService.TProxyStartService(cfg.absolutePath, fd.fd)) {
            throw IllegalStateException("فشل تشغيل محرك النفق")
        }
        nativeStarted = true
        Thread.sleep(1200)
        if (!TProxyService.TProxyIsRunning()) {
            val tail = runCatching { File(filesDir, "tproxy.log").readText().takeLast(300) }.getOrDefault("")
            stopEngine()
            throw IllegalStateException("توقف محرك النفق فور التشغيل. $tail".trim())
        }
    }

    private fun stopEngine() {
        synchronized(lock) {
            if (nativeStarted) {
                runCatching { TProxyService.TProxyStopService() }
                nativeStarted = false
            }
        }
    }

    private fun onConnected(p: ProxyProfile) {
        com.star.wgauto.BondEngine.notifyTunnel("lion", true)
        VpnState.currentProfile.value = p.name
        // نجاح الاتصال = نجاح فحص: تصفير عدّاد الإخفاقات لهذا البروكسي
        Store.updateProfile(p.id) { it.copy(fails = 0) }
        VpnState.set(ConnState.CONNECTED)
        goForeground("متصل — ${p.name}")
        AppLog.add("متصل عبر ${p.name}")
        val st = Store.settings.value
        if (st.advanced) scope.launch { runCatching { Advanced.onVpnConnected(st) } }
        startStats()
        startWatchdog(p)
        registerNetwork()
    }

    private fun buildConfig(p: ProxyProfile, ip: String, s: AppSettings): String {
        fun q(v: String) = "'" + v.replace("'", "''") + "'"
        val sb = StringBuilder()
        sb.append("tunnel:\n  mtu: ${s.mtu}\n  ipv4: $TUN_V4\n")
        if (s.ipv6) sb.append("  ipv6: '$TUN_V6'\n")
        sb.append("socks5:\n  port: ${p.port}\n  address: ${q(ip)}\n  udp: '${if (s.udpRelay) "udp" else "tcp"}'\n")
        if (p.username.isNotEmpty()) {
            sb.append("  username: ${q(p.username)}\n  password: ${q(p.password)}\n")
        }
        if (s.dnsMode == DnsMode.PROXY) {
            sb.append("mapdns:\n  address: $MAP_DNS\n  port: 53\n  network: 100.64.0.0\n  netmask: 255.192.0.0\n  cache-size: 10000\n")
        }
        sb.append("misc:\n  log-level: warn\n  log-file: ${q(File(filesDir, "tproxy.log").absolutePath)}\n")
        return sb.toString()
    }

    // ------------------------------------------------------------------ stats + health

    private fun startStats() {
        statsJob?.cancel()
        val baseRx = VpnState.rxBytes.value
        val baseTx = VpnState.txBytes.value
        statsJob = scope.launch {
            var lastRx = 0L
            var lastTx = 0L
            while (isActive) {
                delay(1000)
                val st = runCatching { TProxyService.TProxyGetStats() }.getOrNull() ?: continue
                if (st.size < 4) continue
                val tx = st[1]
                val rx = st[3]
                VpnState.txBytes.value = baseTx + tx
                VpnState.rxBytes.value = baseRx + rx
                VpnState.txSpeed.value = (tx - lastTx).coerceAtLeast(0)
                VpnState.rxSpeed.value = (rx - lastRx).coerceAtLeast(0)
                lastTx = tx
                lastRx = rx
            }
        }
    }

    private fun startWatchdog(p: ProxyProfile) {
        watchJob?.cancel()
        watchJob = scope.launch {
            var fails = 0
            while (isActive) {
                delay(20_000)
                if (VpnState.state.value != ConnState.CONNECTED) continue
                val engineOk = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)
                val proxyOk = engineOk && ProxyTester.quickCheck(p)
                val upstreamOk = engineOk && proxyOk
                // فحص الصحة الدوري يُحسب في نفس عدّاد الإخفاقات (والنجاح يصفّره) — دون حذف أثناء الاتصال
                if (engineOk) ProxyHealth.note(p, proxyOk, 0L)
                if (upstreamOk) {
                    fails = 0
                    continue
                }
                fails++
                AppLog.add("فحص الصحة فشل ($fails)")
                if (!engineOk || fails >= 2) {
                    fails = 0
                    triggerRecovery(if (!engineOk) "توقف المحرك" else "البروكسي لا يستجيب")
                }
            }
        }
    }

    // ------------------------------------------------------------------ recovery (kill switch / failover)

    private fun triggerRecovery(reason: String) {
        if (userStopped) return
        if (!recovering.compareAndSet(false, true)) return
        recoverJob = scope.launch {
            try {
                recover(reason)
            } catch (e: Throwable) {
                AppLog.add("خطأ أثناء الاسترجاع: ${describe(e)}")
            } finally {
                recovering.set(false)
            }
        }
    }

    private suspend fun recover(reason: String) {
        val s0 = Store.settings.value
        AppLog.add("انقطاع: $reason")
        statsJob?.cancel()
        watchJob?.cancel()
        stopEngine()
        // Kill switch ON: the TUN stays established with no engine behind it, so traffic is blocked, not leaked.
        if (!s0.killSwitch) closeTun()

        if (!s0.autoReconnect) {
            if (s0.killSwitch) {
                VpnState.set(ConnState.ERROR, "انقطع الاتصال والحركة محجوبة (قاطع الطوارئ). اضغط للاتصال من جديد، أو أوقف الخدمة من الإشعار.")
                goForeground("انقطع — الحركة محجوبة")
            } else {
                fail("انقطع الاتصال: $reason")
            }
            return
        }

        VpnState.set(ConnState.RECONNECTING, if (s0.killSwitch) "الحركة محجوبة حتى يعود الاتصال" else "جارٍ إعادة الاتصال…")
        goForeground("إعادة الاتصال…")
        var attempt = 0
        while (!userStopped) {
            attempt++
            try {
                val s = Store.settings.value
                val p = pickWorkingProfile()
                ensureTun(s, force = false)
                startEngine(p, s)
                AppLog.add("عاد الاتصال بعد $attempt محاولة")
                onConnected(p)
                return
            } catch (e: Exception) {
                AppLog.add("محاولة $attempt فشلت: ${describe(e)}")
                stopEngine()
            }
            withTimeoutOrNull(minOf(30_000L, 2_000L * attempt)) { wake.receive() }
        }
    }

    private fun registerNetwork() {
        if (netCb != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                val prev = lastNetwork
                lastNetwork = network
                try { setUnderlyingNetworks(arrayOf(network)) } catch (_: Exception) {}
                when (VpnState.state.value) {
                    ConnState.CONNECTED -> if (netLost || (prev != null && prev != network)) {
                        netLost = false
                        AppLog.add("تغيّرت الشبكة — إعادة ربط النفق")
                        triggerRecovery("تغيّرت الشبكة")
                    }
                    ConnState.RECONNECTING -> {
                        netLost = false
                        wake.trySend(Unit)
                    }
                    else -> {}
                }
            }

            override fun onLost(network: Network) {
                if (network == lastNetwork) {
                    lastNetwork = null
                    netLost = true
                    AppLog.add("فُقدت الشبكة")
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) {
            AppLog.add("تعذر مراقبة الشبكة: ${e.message}")
        }
    }

    private fun unregisterNetwork() {
        val cb = netCb ?: return
        netCb = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    // ------------------------------------------------------------------ stop

    private fun cleanup() {
        if (Advanced.guardOn.value || Advanced.ipv6Off.value) {
            Thread { runCatching { Advanced.onVpnStopped() } }.start()
        }
        statsJob?.cancel()
        watchJob?.cancel()
        stopEngine()
        closeTun()
        configFile?.delete()
        configFile = null
    }

    private fun fail(msg: String) {
        AppLog.add("فشل: $msg")
        unregisterNetwork()
        cleanup()
        VpnState.set(ConnState.ERROR, msg)
        com.star.wgauto.BondEngine.notifyTunnel("lion", false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardown() {
        userStopped = true
        AppLog.add("إيقاف الاتصال")
        wake.trySend(Unit)
        scope.launch {
            unregisterNetwork()
            recoverJob?.cancel()
            cleanup()
            VpnState.currentProfile.value = null
            VpnState.set(ConnState.DISCONNECTED)
            ServiceCompat.stopForeground(this@LionVpnService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onRevoke() {
        teardown()
    }

    override fun onDestroy() {
        userStopped = true
        unregisterNetwork()
        cleanup()
        if (VpnState.state.value != ConnState.ERROR) VpnState.set(ConnState.DISCONNECTED)
        scope.cancel()
        super.onDestroy()
    }
}
