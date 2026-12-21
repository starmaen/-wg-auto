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
    // BSSID  Frequency  RSSI[(chain info)]  Age(sec)  SSID  Flags
    private val bssidLine = Regex(
        """^\s*[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5}\s+\d+\s+(-?\d+)(?:\([^)]*\))?\s+(\S+)\s+(.*)$"""
    )
    // الأعلام في آخر السطر مثل [WPA2-PSK-CCMP][ESS]
    private val flagsTail = Regex("""\s+((?:\[[^\]]*\]\s*)+)$""")
    private val ssidRe = Regex("""SSID:\s*(?:"([^"]*)"|([^,\n]*))""")
    private val wifiStateRe = Regex("""Wifi is ([A-Za-z]+)""", RegexOption.IGNORE_CASE)

    /** تهريب وسيط للـ shell بين علامات اقتباس مفردة. */
    fun q(s: String): String =
        if (safeArg.matches(s) && !s.startsWith("-")) s else "'" + s.replace("'", "'\\''") + "'"

    fun isSecured(flags: String): Boolean = securedRe.containsMatchIn(flags)

    /**
     * يقرأ مخرجات `cmd wifi list-scan-results` (وأي جدول بنفس الشكل من dumpsys wifi).
     * يتحمّل: RSSI مع معلومات السلسلة مثل -55(0:-57)، والعمر >1000.0 أو ___?___،
     * والـ SSID بين علامتي اقتباس، والسطر بلا أعلام.
     */
    fun parseCmdWifi(out: String): List<WifiAp> {
        val res = ArrayList<WifiAp>()
        for (line in out.lines()) {
            val m = bssidLine.find(line) ?: continue
            val rssi = m.groupValues[1].toIntOrNull() ?: continue
            val ageRaw = m.groupValues[2]
            val age = ageRaw.toDoubleOrNull() ?: if (ageRaw.contains('?')) -1.0 else 9999.0
            var rest = m.groupValues[3].trim()
            var flags = ""
            val fm = flagsTail.find(rest)
            if (fm != null) {
                flags = fm.groupValues[1].trim()
                rest = rest.substring(0, fm.range.first).trim()
            }
            var ssid = rest
            if (ssid.length >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                ssid = ssid.substring(1, ssid.length - 1)
            }
            if (ssid.isEmpty() || ssid.length > 64) continue
            res += WifiAp(ssid, rssi, isSecured(flags), flags, age)
        }
        return res
    }

    /** يقرأ مخرجات `iw dev <iface> scan`. */
    fun parseIw(out: String): List<WifiAp> {
        val res = ArrayList<WifiAp>()
        var ssid = ""
        var rssi: Int? = null
        var secured = false
        var hasBlock = false
        fun flush() {
            if (hasBlock && ssid.isNotBlank() && rssi != null) {
                res += WifiAp(ssid, rssi!!, secured)
            }
            ssid = ""
            rssi = null
            secured = false
            hasBlock = false
        }
        for (raw in out.lines()) {
            val line = raw.trim()
            if (raw.startsWith("BSS ")) {
                flush()
                hasBlock = true
                continue
            }
            if (!hasBlock) continue
            when {
                line.startsWith("SSID:") -> ssid = line.removePrefix("SSID:").trim().trim('"')
                line.startsWith("signal:") ->
                    rssi = Regex("-?\\d+").find(line.removePrefix("signal:"))?.value?.toIntOrNull()
                line.startsWith("capability:") ->
                    if (line.contains("Privacy", true)) secured = true
                line.startsWith("RSN:") || line.startsWith("WPA:") -> secured = true
            }
        }
        flush()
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

    /** هل النص يبدو كخطأ من خدمة الواي فاي وليس نتيجة؟ */
    private fun isErr(out: String): Boolean {
        val t = out.lowercase()
        return t.contains("securityexception") || t.contains("permission denial") ||
            t.contains("not granted") || t.contains("inaccessible") ||
            t.contains("unknown command") || t.contains("not found") ||
            t.contains("usage:") || t.contains("exception")
    }

    /**
     * ينفّذ أمر cmd wifi. نجرّب أولاً مستخدم shell (uid 2000) مثل adb بأمر
     * `su 2000 sh -c`، ثم root مباشرة (uid 0 يملك كل الصلاحيات في أندرويد).
     */
    private fun cmdWifi(cmd: String, timeout: Long = 12): Pair<Int, String> {
        val (c1, o1) = RootTools.su("su 2000 sh -c ${q(cmd)}", timeout)
        if (c1 == 0 && !isErr(o1)) return c1 to o1
        val (c2, o2) = RootTools.su(cmd, timeout)
        if (c2 == 0 && !isErr(o2)) return c2 to o2
        val (c3, o3) = RootTools.su("su 2000 -c ${q(cmd)}", timeout)
        if (c3 == 0 && !isErr(o3)) return c3 to o3
        return if (c1 == 0 && o1.isNotBlank()) c1 to o1 else c2 to o2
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
     * فحص الشبكات المتوفرة الآن — يُنفَّذ من خيط خلفي.
     * يطلب فحصاً جديداً وينتظر نتائجه الحديثة (العمر ≤ 15 ثانية).
     * إن لم تصل نتائج حديثة يعيد أحدث النتائج المقروءة من أي مصدر.
     */
    fun scan(): List<WifiAp> {
        triggerScan()
        var cached: List<WifiAp> = emptyList()
        val end = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(900)
            val raw = cmdWifi("cmd wifi list-scan-results", 12).second
            val parsed = clean(parseCmdWifi(raw))
            if (parsed.isNotEmpty()) {
                val fresh = parsed.filter { it.ageSec in 0.0..15.0 }
                if (fresh.isNotEmpty()) return fresh
                cached = parsed
            }
        }
        // dumpsys wifi يحتوي جدول «Latest scan results» بالشكل نفسه
        val dump = RootTools.su(
            "dumpsys wifi 2>/dev/null | grep -E '([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}[[:space:]]+[0-9]+[[:space:]]+-?[0-9]+'",
            25
        ).second
        val fromDump = clean(parseCmdWifi(dump))
        if (fromDump.isNotEmpty()) return fromDump
        if (cached.isNotEmpty()) return cached
        // iw scan مباشرة عبر النواة
        val iw = clean(parseIw(RootTools.su(
            "for i in wlan0 wlan1 wlan2; do iw dev \$i scan 2>/dev/null && break; done", 25
        ).second))
        if (iw.isNotEmpty()) return iw
        // أجهزة قديمة بلا cmd wifi
        val wpa = RootTools.su(
            "for i in wlan0 wlan1 wlan2; do wpa_cli -i \$i scan_results 2>/dev/null && break; done", 15
        ).second
        return clean(parseWpaCli(wpa))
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
        if (!open && password.length < 8) return false to "كلمة سر WPA يجب أن تكون 8 خانات على الأقل"
        enableWifi()
        // connect-network يضيف الشبكة إلى الجهاز ثم يتصل بها. نجرّب WPA2 ثم WPA3
        val kinds = if (open) listOf("open", "owe") else listOf("wpa2", "wpa3")
        var out = ""
        for (kind in kinds) {
            val client = "cmd wifi connect-network ${q(ssid)} $kind" +
                if (open) "" else " ${q(password)}"
            val (_, o) = cmdWifi(client, 25)
            out = o
            if (!isErr(o) && waitFor(ssid, 12)) return true to "تم الاتصال بـ $ssid"
        }
        // احتياطي للأجهزة القديمة التي لا تدعم cmd wifi
        if (connectWpaCli(ssid, password, open) && waitFor(ssid, 10)) return true to "تم الاتصال بـ $ssid"
        val detail = out.trim().lines().lastOrNull { it.isNotBlank() && !it.contains("__WGA") && !it.startsWith("\\t") }?.take(90).orEmpty()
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
