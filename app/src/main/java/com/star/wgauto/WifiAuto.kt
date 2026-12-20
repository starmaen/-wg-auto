package com.star.wgauto

import kotlinx.coroutines.flow.MutableStateFlow

/** شبكة واي فاي حفظها المستخدم للاتصال التلقائي. */
data class SavedWifi(
    val ssid: String,
    val password: String = "",
    val open: Boolean = false,
    val auto: Boolean = true
)

/** شبكة ظهرت في فحص الواي فاي. */
data class WifiAp(
    val ssid: String,
    val rssi: Int,
    val secured: Boolean,
    val flags: String = "",
    /** عمر نتيجة الفحص بالثواني (0 = غير معروف). */
    val ageSec: Double = 0.0
) {
    /** قوة الإشارة 0–4. */
    val bars: Int
        get() = when {
            rssi >= -55 -> 4
            rssi >= -67 -> 3
            rssi >= -78 -> 2
            rssi >= -88 -> 1
            else -> 0
        }
}

data class WifiState(
    val running: Boolean = false,
    val busy: Boolean = false,
    val scanning: Boolean = false,
    val connectedSsid: String = "",
    val networks: List<WifiAp> = emptyList(),
    val lastEvent: String = "",
    val lastError: String = ""
)

/**
 * منطق فحص شبكات الواي فاي والاتصال بها عبر صلاحيات الروت (cmd wifi ثم wpa_cli احتياطاً).
 * لا يتصل إلا بالشبكات التي أضافها المستخدم بكلمة سرها، أو الشبكات المفتوحة التي سمح بها صراحةً.
 */
object WifiAuto {
    val state = MutableStateFlow(WifiState())

    private val safeArg = Regex("^[A-Za-z0-9_@%+=:,./-]+$")
    private val securedRe = Regex("WPA|WEP|SAE|OWE|EAP|PSK|WAPI", RegexOption.IGNORE_CASE)
    private val bssidLine =
        Regex("""^\s*[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5}\s+\d+\s+(-?\d+)\s+([\d.]+)\s+(.*)$""")
    private val ssidRe = Regex("""SSID:\s*(?:"([^"]*)"|([^,\n]*))""")
    private val wifiStateRe = Regex("""Wifi is ([A-Za-z]+)""", RegexOption.IGNORE_CASE)

    /** تهريب وسيط للـ shell بين علامات اقتباس مفردة. */
    fun q(s: String): String =
        if (safeArg.matches(s)) s else "'" + s.replace("'", "'\\''") + "'"

    fun isSecured(flags: String): Boolean = securedRe.containsMatchIn(flags)

    /** يقرأ مخرجات `cmd wifi list-scan-results`. */
    fun parseCmdWifi(out: String): List<WifiAp> {
        val res = ArrayList<WifiAp>()
        for (line in out.lines()) {
            val m = bssidLine.find(line) ?: continue
            val rssi = m.groupValues[1].toIntOrNull() ?: continue
            val age = m.groupValues[2].toDoubleOrNull() ?: 0.0
            val rest = m.groupValues[3]
            val fi = rest.lastIndexOf("  [")
            val ssid: String
            var flags = ""
            if (fi >= 0) {
                ssid = rest.substring(0, fi).trim()
                flags = rest.substring(fi).trim()
            } else {
                ssid = rest.trim()
            }
            if (ssid.isEmpty()) continue
            res += WifiAp(ssid, rssi, isSecured(flags), flags, age)
        }
        return res
    }

    /** يقرأ مخرجات `wpa_cli scan_results` (أجهزة قديمة). */
    fun parseWpaCli(out: String): List<WifiAp> {
        val res = ArrayList<WifiAp>()
        for (line in out.lines()) {
            if (!line.contains('\t')) continue
            val p = line.split('\t')
            if (p.size < 5) continue
            val rssi = p[2].trim().toIntOrNull() ?: continue
            val flags = p[3].trim()
            val ssid = p.drop(4).joinToString("\t").trim()
            if (ssid.isEmpty() || ssid.equals("SSID", true)) continue
            res += WifiAp(ssid, rssi, isSecured(flags), flags)
        }
        return res
    }

    /**
     * ينفّذ أمر cmd wifi بهوية مستخدم shell (uid 2000) مثل adb، لأن مستخدم root
     * لا يملك صلاحيات الواي فاي فتذهب الأوامر هكذا. إن فشل نعود لأمر root مباشرة.
     */
    private fun cmdWifi(cmd: String, timeout: Long = 12): Pair<Int, String> {
        val (c1, o1) = RootTools.su("su 2000 -c ${q(cmd)}", timeout)
        if (c1 == 0) return c1 to o1
        val (c2, o2) = RootTools.su(cmd, timeout)
        return if (c2 == 0 || o2.isNotBlank()) c2 to o2 else c1 to o1
    }

    /** يشغّل الواي فاي إن كان مطفأً. */
    fun enableWifi() {
        val (c, _) = cmdWifi("cmd wifi set-wifi-enabled enabled", 10)
        if (c != 0) RootTools.su("svc wifi enable", 10)
    }

    /** هل الواي فاي مفعّل في الجهاز؟ */
    fun wifiReady(): Boolean {
        val out = cmdWifi("cmd wifi status", 10).second
        val m = wifiStateRe.find(out)
        if (m != null) return m.groupValues[1].equals("enabled", true)
        val on = RootTools.su("settings get global wifi_on 2>/dev/null", 8).second.trim()
        return on != "0"
    }

    /** اسم الشبكة المتصل بها الآن (فارغ = غير متصل). */
    fun currentSsid(): String {
        val out = cmdWifi("cmd wifi status", 10).second
        val m = ssidRe.find(out) ?: return ""
        val v = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim().trim('"')
        return if (v.isEmpty() || v == "<unknown ssid>") "" else v
    }

    /** يطلب فحصاً جديداً؛ إن رفضه النظام يوقف تقييد الفحص ويعيد المحاولة مرة واحدة. */
    private fun triggerScan() {
        val (c, out) = cmdWifi("cmd wifi start-scan", 12)
        val t = out.lowercase()
        val failed = c != 0 || t.contains("fail") || t.contains("denied") ||
            t.contains("not allowed") || t.contains("throttl") || t.contains("error")
        if (failed) {
            RootTools.su("settings put global wifi_scan_throttle_enabled 0", 8)
            cmdWifi("cmd wifi start-scan", 12)
        }
    }

    /**
     * فحص الشبكات المتوفرة الآن فقط — يُنفَّذ من خيط خلفي.
     * يطلب فحصاً جديداً وينتظر نتائجه الحديثة (العمر ≤ 15 ثانية)، ويتجاهل نتائج الكاش القديمة.
     * إن لم تصل نتائج حديثة يعيد قائمة فارغة بدل عرض شبكات قديمة غير متوفرة.
     */
    fun scan(): List<WifiAp> {
        triggerScan()
        var fallback: List<WifiAp> = emptyList()
        val end = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(900)
            val raw = cmdWifi("cmd wifi list-scan-results", 12).second
            val parsed = clean(parseCmdWifi(raw))
            val fresh = parsed.filter { it.ageSec <= 15.0 }
            if (fresh.isNotEmpty()) return fresh
            val usable = parsed.filter { it.ageSec <= 90.0 }
            if (usable.isNotEmpty()) fallback = usable
        }
        if (fallback.isNotEmpty()) return fallback
        // أجهزة قديمة بلا cmd wifi
        val raw = RootTools.su("wpa_cli -i wlan0 scan_results 2>/dev/null", 12).second
        return clean(parseWpaCli(raw))
    }

    /** يدمج الشبكات المكررة (عدة نقاط وصول) بإبقاء الأقوى إشارة. */
    private fun clean(list: List<WifiAp>): List<WifiAp> =
        list.filter { it.ssid.isNotBlank() && it.ssid.length <= 64 }
            .groupBy { it.ssid }
            .map { (_, v) -> v.maxByOrNull { it.rssi }!! }
            .sortedByDescending { it.rssi }

    /** يتصل بشبكة. كلمة السر فارغة = شبكة مفتوحة. يعيد (نجح, رسالة). من خيط خلفي. */
    fun connect(ssid: String, password: String, open: Boolean): Pair<Boolean, String> {
        if (ssid.isBlank()) return false to "اسم الشبكة فارغ"
        if (!open && password.isEmpty()) return false to "كلمة السر فارغة"
        enableWifi()
        val client = if (open) "cmd wifi connect-network ${q(ssid)} open"
        else "cmd wifi connect-network ${q(ssid)} wpa2 ${q(password)}"
        val (code, out) = cmdWifi(client, 20)
        if (code == 0 && waitFor(ssid, 12)) return true to "تم الاتصال بـ $ssid"
        // احتياطي للأجهزة القديمة التي لا تدعم cmd wifi
        if (connectWpaCli(ssid, password, open) && waitFor(ssid, 10)) return true to "تم الاتصال بـ $ssid"
        val detail = out.trim().lines().lastOrNull { it.isNotBlank() && !it.contains("__WGA") }?.take(90).orEmpty()
        return false to ("تعذّر الاتصال بـ $ssid" + if (detail.isNotEmpty()) " — $detail" else "")
    }

    private fun waitFor(ssid: String, seconds: Int): Boolean {
        for (i in 0 until seconds) {
            Thread.sleep(1000)
            if (currentSsid() == ssid) return true
        }
        return false
    }

    /** احتياطي عبر wpa_cli لشبكات قديمة أو أجهزة بلا cmd wifi. */
    private fun connectWpaCli(ssid: String, password: String, open: Boolean): Boolean {
        val iface = "wlan0"
        val idOut = RootTools.su("wpa_cli -i $iface add_network 2>/dev/null", 10)
        if (idOut.first != 0) return false
        val id = idOut.second.lines().map { it.trim() }.lastOrNull { it.toIntOrNull() != null } ?: return false
        val ssidV = "\"" + ssid.replace("\"", "") + "\""
        val cmd = StringBuilder()
        cmd.append("wpa_cli -i $iface set_network $id ssid ${q(ssidV)}")
        if (open) {
            cmd.append(" && wpa_cli -i $iface set_network $id key_mgmt NONE")
        } else {
            val pskV = "\"" + password.replace("\"", "") + "\""
            cmd.append(" && wpa_cli -i $iface set_network $id psk ${q(pskV)}")
            cmd.append(" && wpa_cli -i $iface set_network $id key_mgmt WPA-PSK")
        }
        cmd.append(" && wpa_cli -i $iface enable_network $id")
        cmd.append(" && wpa_cli -i $iface select_network $id")
        return RootTools.su(cmd.toString(), 15).first == 0
    }

    /**
     * أفضل شبكة للاتصال التلقائي: من الشبكات التي حفظها المستخدم وفعّل لها «تلقائي»،
     * والأقوى إشارة بين المتاحة الآن. يعيد null إذا لم توجد حاجة للتبديل.
     */
    fun bestAutoTarget(
        saved: List<SavedWifi>,
        scanned: List<WifiAp>,
        currentSsid: String
    ): Pair<SavedWifi, WifiAp>? {
        val allowed = saved.filter { it.auto }.associateBy { it.ssid }
        if (allowed.isEmpty()) return null
        if (currentSsid.isNotEmpty() && currentSsid in allowed) return null
        val bestAp = scanned.filter { it.ssid in allowed }.maxByOrNull { it.rssi } ?: return null
        return allowed.getValue(bestAp.ssid) to bestAp
    }
}
