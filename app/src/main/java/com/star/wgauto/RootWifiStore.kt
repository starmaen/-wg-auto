package com.star.wgauto

/**
 * قراءة كلمات سر شبكات الواي فاي المحفوظة في نظام أندرويد عبر الروت.
 *
 * أندرويد يخزّن إعدادات الشبكات في:
 *  - /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml  (أندرويد 11+)
 *  - /data/misc/wifi/WifiConfigStore.xml                        (أندرويد 10 وأقدم)
 *  - /data/misc/wifi/wpa_supplicant.conf                        (أجهزة قديمة جداً)
 *
 * هذه الملفات مملوكة لنظام الواي فاي ولا تُقرأ إلا بالروت. لا نكسر أي تشفير:
 * نقرأ فقط ما كتبه النظام نفسه (كلمة السر التي أدخلها المستخدم أو برنامج آخر على الجهاز).
 */
object RootWifiStore {

    data class Entry(val ssid: String, val password: String, val open: Boolean)

    private val xmlPaths = listOf(
        "/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml",
        "/data/misc/wifi/WifiConfigStore.xml",
        "/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml.bak",
        "/data/misc/wifi/WifiConfigStore.xml.bak"
    )

    private val confPaths = listOf(
        "/data/misc/wifi/wpa_supplicant.conf",
        "/data/misc/apexdata/com.android.wifi/wpa_supplicant.conf"
    )

    private val hexRe = Regex("^[0-9a-fA-F]+$")

    /** يقرأ كل الشبكات المحفوظة في النظام. يعيد قائمة فارغة إن لم يوجد روت أو ملف. */
    fun readAll(): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        for (p in xmlPaths) {
            val raw = readFile(p) ?: continue
            parseXml(raw).forEach { e -> if (e.ssid.isNotBlank()) out.putIfAbsent(e.ssid, e) }
            if (out.isNotEmpty()) break
        }
        if (out.isEmpty()) {
            for (p in confPaths) {
                val raw = readFile(p) ?: continue
                parseSupplicant(raw).forEach { e -> if (e.ssid.isNotBlank()) out.putIfAbsent(e.ssid, e) }
                if (out.isNotEmpty()) break
            }
        }
        return out.values.toList()
    }

    /** يقرأ ملفاً واحداً بالروت. null = غير موجود أو غير مقروء. */
    private fun readFile(path: String): String? {
        val (code, out) = RootTools.su("cat $path 2>/dev/null", 15)
        if (code != 0 || out.isBlank()) return null
        return out
    }

    /** يفكّ ترميز قيمة نصية كما يكتبها أندرويد: "نص" أو hex. */
    fun decode(v: String): String {
        val t = v.trim()
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length - 1)
        }
        if (t.length >= 2 && t.length % 2 == 0 && hexRe.matches(t)) {
            try {
                val bytes = ByteArray(t.length / 2) {
                    t.substring(it * 2, it * 2 + 2).toInt(16).toByte()
                }
                val s = String(bytes, Charsets.UTF_8)
                if (s.all { c -> c.code in 0x20..0x7E || c.code > 0x7F }) return s
            } catch (e: Exception) {
            }
        }
        return t
    }

    /** يقرأ WifiConfigStore.xml: كل <WifiConfiguration> فيه SSID و PreSharedKey. */
    fun parseXml(xml: String): List<Entry> {
        val res = ArrayList<Entry>()
        val blocks = xml.split("<WifiConfiguration>").drop(1)
        for (b in blocks) {
            val block = b.substringBefore("</WifiConfiguration>")
            val ssidRaw = tagValue(block, "SSID") ?: continue
            val ssid = decode(ssidRaw)
            if (ssid.isBlank()) continue
            val pskRaw = tagValue(block, "PreSharedKey")
                ?: tagValue(block, "SAE-Password")
                ?: ""
            val psk = if (pskRaw.isBlank()) "" else decode(pskRaw)
            val open = psk.isEmpty() || psk == "*"
            res += Entry(ssid, if (open) "" else psk, open)
        }
        return res
    }

    private fun tagValue(block: String, name: String): String? {
        val re = Regex("<string\\s+name=\"" + name + "\">([^<]*)</string>")
        return re.find(block)?.groupValues?.get(1)
    }

    /** يقرأ wpa_supplicant.conf: network={ ssid="..." psk="..." }. */
    fun parseSupplicant(conf: String): List<Entry> {
        val res = ArrayList<Entry>()
        val blocks = conf.split("network={").drop(1)
        for (b in blocks) {
            val block = b.substringBefore("}")
            val ssid = Regex("ssid=\"([^\"]*)\"").find(block)?.groupValues?.get(1) ?: continue
            val psk = Regex("psk=\"([^\"]*)\"").find(block)?.groupValues?.get(1) ?: ""
            val open = psk.isEmpty() || psk == "*"
            res += Entry(ssid, if (open) "" else psk, open)
        }
        return res
    }
}
