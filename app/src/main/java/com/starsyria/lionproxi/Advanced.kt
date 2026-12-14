package com.starsyria.lionproxi

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import rikka.shizuku.Shizuku
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * Advanced mode: runs privileged commands through root (su) or Shizuku.
 *  - Transparent hotspot (iptables REDIRECT)          needs uid 0
 *  - Leak guard firewall + system IPv6 off            needs uid 0
 *  - Battery-optimization exemption                   root or Shizuku
 * Every rule lives in our own chains (LION_*) and is removed when the feature stops.
 */
object Advanced {
    enum class Backend { NONE, ROOT, SHIZUKU_ROOT, SHIZUKU_SHELL }

    data class Status(
        val backend: Backend = Backend.NONE,
        val rootAvailable: Boolean = false,
        val shizukuRunning: Boolean = false,
        val shizukuGranted: Boolean = false,
        val shizukuUid: Int = -1,
        val checked: Boolean = false,
    ) {
        val privileged: Boolean get() = backend == Backend.ROOT || backend == Backend.SHIZUKU_ROOT
        val active: Boolean get() = backend != Backend.NONE
        val label: String
            get() = when (backend) {
                Backend.ROOT -> "روت"
                Backend.SHIZUKU_ROOT -> "Shizuku (صلاحية روت)"
                Backend.SHIZUKU_SHELL -> "Shizuku (adb)"
                Backend.NONE -> "غير متوفر"
            }
    }

    data class Sh(val code: Int, val out: String)

    const val TCP_PORT = 8123
    const val DNS_PORT = 5353
    private const val GUARD = "LION_GUARD"
    private const val NAT = "LION_NAT"
    private const val FWD = "LION_FWD"
    private const val FWD6 = "LION_FWD6"

    val status = MutableStateFlow(Status())
    val guardOn = MutableStateFlow(false)
    val hotspotOn = MutableStateFlow(false)
    val ipv6Off = MutableStateFlow(false)
    val batteryOk = MutableStateFlow(false)

    private lateinit var app: Context

    fun init(ctx: Context) {
        app = ctx.applicationContext
    }

    private fun prefs() = app.getSharedPreferences("adv", Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ detection

    @Synchronized
    fun refresh(): Status {
        var running = false
        var granted = false
        var uid = -1
        try {
            running = Shizuku.pingBinder()
            if (running) {
                granted = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                if (granted) uid = Shizuku.getUid()
            }
        } catch (_: Throwable) {
        }
        val root = execSu("id -u").let { it.code == 0 && it.out.lines().lastOrNull()?.trim() == "0" }
        val backend = when {
            granted && uid == 0 -> Backend.SHIZUKU_ROOT
            root -> Backend.ROOT
            granted -> Backend.SHIZUKU_SHELL
            else -> Backend.NONE
        }
        val st = Status(backend, root, running, granted, uid, true)
        status.value = st
        AppLog.add("الوضع المتقدم: ${st.label} (روت=${root}, Shizuku=${if (running) (if (granted) "مفعّل uid=$uid" else "بلا إذن") else "غير شغّال"})")
        return st
    }

    fun requestShizuku() {
        try { Shizuku.requestPermission(1001) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ shell

    private fun execSu(script: String): Sh = try {
        val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(30, TimeUnit.SECONDS)
        Sh(runCatching { p.exitValue() }.getOrDefault(-1), out.trim())
    } catch (e: Exception) {
        Sh(-1, e.message ?: "")
    }

    private fun execShizuku(script: String): Sh = try {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
        )
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", script), null, null) as Process
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor()
        Sh(p.exitValue(), out.trim())
    } catch (e: Throwable) {
        Sh(-1, e.message ?: e.toString())
    }

    /** Runs with full privileges (uid 0). */
    private fun priv(script: String): Sh = when (status.value.backend) {
        Backend.SHIZUKU_ROOT -> execShizuku(script)
        Backend.ROOT -> execSu(script)
        else -> Sh(-1, "يتطلب صلاحية روت")
    }

    /** Runs with whatever the best backend gives (root or adb shell). */
    private fun anyShell(script: String): Sh = when (status.value.backend) {
        Backend.SHIZUKU_ROOT, Backend.SHIZUKU_SHELL -> execShizuku(script)
        Backend.ROOT -> execSu(script)
        else -> Sh(-1, "الوضع المتقدم غير متاح")
    }

    // ------------------------------------------------------------------ leak guard (firewall)

    private fun guardScript(ipt: String, uids: Set<Int>): String = buildString {
        appendLine("$ipt -w -N $GUARD 2>/dev/null")
        appendLine("$ipt -w -F $GUARD")
        appendLine("$ipt -w -A $GUARD -o lo -j RETURN")
        appendLine("$ipt -w -A $GUARD -o tun+ -j RETURN")
        uids.forEach { appendLine("$ipt -w -A $GUARD -m owner --uid-owner $it -j RETURN") }
        appendLine("$ipt -w -A $GUARD -j REJECT")
        appendLine("while $ipt -w -D OUTPUT -j $GUARD 2>/dev/null; do :; done")
        appendLine("$ipt -w -I OUTPUT 1 -j $GUARD")
    }

    /** Blocks any packet leaving through a real network unless it comes from our app, the system, or an excluded app. */
    fun applyGuard(s: AppSettings): Boolean {
        if (!status.value.privileged) return false
        if (s.splitMode == SplitMode.ONLY) {
            AppLog.add("الجدار الناري لا يعمل مع «التطبيقات المحددة فقط» (تُترك بقية التطبيقات مباشرة)")
            return false
        }
        val uids = mutableSetOf(0, 1000, app.applicationInfo.uid)
        if (s.splitMode == SplitMode.EXCEPT) {
            s.splitApps.forEach { pkg ->
                runCatching { uids += app.packageManager.getApplicationInfo(pkg, 0).uid }
            }
        }
        val r = priv(guardScript("iptables", uids) + guardScript("ip6tables", uids))
        val ok = priv("iptables -w -S OUTPUT | grep -c $GUARD").out.trim().toIntOrNull()?.let { it > 0 } == true
        guardOn.value = ok
        AppLog.add(if (ok) "الجدار الناري مفعّل" else "تعذر تفعيل الجدار الناري: ${r.out.takeLast(200)}")
        return ok
    }

    fun removeGuard() {
        if (!status.value.privileged) return
        val script = listOf("iptables", "ip6tables").joinToString("\n") { ipt ->
            "while $ipt -w -D OUTPUT -j $GUARD 2>/dev/null; do :; done\n$ipt -w -F $GUARD 2>/dev/null\n$ipt -w -X $GUARD 2>/dev/null"
        }
        priv(script)
        guardOn.value = false
    }

    // ------------------------------------------------------------------ system IPv6

    fun setSystemIpv6Off(off: Boolean) {
        if (!status.value.privileged) return
        val v = if (off) 1 else 0
        priv("echo $v > /proc/sys/net/ipv6/conf/all/disable_ipv6; echo $v > /proc/sys/net/ipv6/conf/default/disable_ipv6")
        prefs().edit().putBoolean("ipv6_disabled", off).apply()
        ipv6Off.value = off
        AppLog.add(if (off) "IPv6 معطّل على مستوى النظام" else "أُعيد IPv6 للنظام")
    }

    // ------------------------------------------------------------------ transparent hotspot

    fun detectTetherIfaces(): List<String> {
        val found = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .filter { ni -> ni.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress } }
                .map { it.name }
                .filterNot {
                    it == "wlan0" || it.startsWith("rmnet") || it.startsWith("ccmni") || it.startsWith("tun") ||
                        it.startsWith("dummy") || it.startsWith("v4-") || it.startsWith("clat")
                }
        } catch (e: Exception) {
            emptyList()
        }
        return found.ifEmpty { listOf("ap0", "swlan0", "wlan1", "rndis0", "bt-pan") }
    }

    fun applyHotspot(ifaces: List<String>): Boolean {
        if (!status.value.privileged) return false
        val sb = StringBuilder()
        sb.appendLine(removeHotspotScript())
        sb.appendLine("iptables -w -t nat -N $NAT")
        sb.appendLine("iptables -w -N $FWD")
        sb.appendLine("ip6tables -w -N $FWD6")
        for (i in ifaces) {
            sb.appendLine("iptables -w -t nat -A $NAT -i $i -p udp --dport 53 -j REDIRECT --to-ports $DNS_PORT")
            for (net in listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "169.254.0.0/16", "224.0.0.0/4")) {
                sb.appendLine("iptables -w -t nat -A $NAT -i $i -d $net -j RETURN")
            }
            sb.appendLine("iptables -w -t nat -A $NAT -i $i -p tcp -j REDIRECT --to-ports $TCP_PORT")
            sb.appendLine("iptables -w -A $FWD -i $i -p udp -j REJECT")
            sb.appendLine("ip6tables -w -A $FWD6 -i $i -j REJECT")
        }
        sb.appendLine("iptables -w -t nat -I PREROUTING 1 -j $NAT")
        sb.appendLine("iptables -w -I FORWARD 1 -j $FWD")
        sb.appendLine("ip6tables -w -I FORWARD 1 -j $FWD6")
        val r = priv(sb.toString())
        val ok = priv("iptables -w -t nat -S PREROUTING | grep -c $NAT").out.trim().toIntOrNull()?.let { it > 0 } == true
        hotspotOn.value = ok
        AppLog.add(if (ok) "البث الشفاف مفعّل على: ${ifaces.joinToString()}" else "تعذر تفعيل البث الشفاف: ${r.out.takeLast(200)}")
        return ok
    }

    private fun removeHotspotScript(): String = """
while iptables -w -t nat -D PREROUTING -j $NAT 2>/dev/null; do :; done
iptables -w -t nat -F $NAT 2>/dev/null
iptables -w -t nat -X $NAT 2>/dev/null
while iptables -w -D FORWARD -j $FWD 2>/dev/null; do :; done
iptables -w -F $FWD 2>/dev/null
iptables -w -X $FWD 2>/dev/null
while ip6tables -w -D FORWARD -j $FWD6 2>/dev/null; do :; done
ip6tables -w -F $FWD6 2>/dev/null
ip6tables -w -X $FWD6 2>/dev/null
""".trimIndent()

    fun removeHotspot() {
        if (!status.value.privileged) return
        priv(removeHotspotScript())
        hotspotOn.value = false
    }

    // ------------------------------------------------------------------ battery

    fun exemptFromBattery(): Boolean {
        val pkg = app.packageName
        val r = anyShell("dumpsys deviceidle whitelist +$pkg; cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
        val ok = r.code == 0
        batteryOk.value = ok
        AppLog.add(if (ok) "تم استثناء التطبيق من توفير البطارية" else "تعذر استثناء البطارية: ${r.out.takeLast(150)}")
        return ok
    }

    // ------------------------------------------------------------------ hooks

    fun onVpnConnected(s: AppSettings) {
        if (!s.advanced) return
        if (!status.value.checked) refresh()
        if (!status.value.privileged) return
        if (s.advGuard) applyGuard(s)
        if (s.advIpv6Off) setSystemIpv6Off(true)
    }

    fun onVpnStopped() {
        if (guardOn.value) removeGuard()
        if (ipv6Off.value) setSystemIpv6Off(false)
    }

    /** After a crash/kill our rules can outlive the app: remove everything we ever added. */
    fun cleanupOrphans() {
        if (!status.value.privileged) return
        removeGuard()
        removeHotspot()
        if (prefs().getBoolean("ipv6_disabled", false)) setSystemIpv6Off(false)
    }

    fun emergencyReset() {
        if (!status.value.checked) refresh()
        removeGuard()
        removeHotspot()
        setSystemIpv6Off(false)
        AppLog.add("تمت إزالة كل قواعد الحماية")
    }
}
