package com.star.wgauto

import java.util.concurrent.TimeUnit

/** أوامر الروت لتثبيت القيم المثلى (اختيارية). */
object RootTools {
    private val ifaceRe = Regex("[A-Za-z0-9_.-]{1,15}")
    private val hostRe = Regex("[A-Za-z0-9.-]{1,253}")
    private val modes = setOf("off", "opportunistic", "hostname")

    /** آخر نتيجة معروفة لطلب صلاحية الجذر (null = لم تُفحص بعد). */
    @Volatile
    var lastGranted: Boolean? = null
        private set

    /**
     * تنفيذ أمر بصلاحية الجذر.
     *
     * ملاحظات مهمة (سبب إصلاح هذا الملف):
     * - القراءة من مخرجات العملية تجري في خيط منفصل، لأن `readText()` يحجب
     *   حتى إغلاق المخرج؛ فإن انتظر su موافقة المستخدم على نافذة Magisk
     *   يبقى النداء معلّقاً إلى الأبد ولا تُطبَّق المهلة إطلاقاً.
     * - المهلة 20 ثانية (كانت 8) لأن أول نداء يفتح نافذة السماح وينتظر
     *   ضغط المستخدم؛ المهلة القصيرة كانت تقتل الطلب وتُظهر «الروت غير متاح»
     *   رغم أن الجهاز مروّت.
     */
    fun su(cmd: String, timeoutSec: Long = 20): Pair<Int, String> = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuilder()
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        sb.append(buf, 0, n)
                    }
                }
            } catch (e: Exception) {
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            try { p.destroy() } catch (e: Exception) {}
        }
        try { reader.join(1500) } catch (e: Exception) {}
        val code = try { if (finished) p.exitValue() else -1 } catch (e: Exception) { -1 }
        code to sb.toString()
    } catch (e: Exception) {
        -1 to ""
    }

    /** هل الجهاز مروّت والصلاحية ممنوحة؟ (نداء سريع — من خيط خلفي فقط). */
    fun isRooted(): Boolean {
        val (code, out) = su("id -u", 20)
        val ok = code == 0 && out.trim().contains("0")
        lastGranted = ok
        return ok
    }

    /**
     * طلب صلاحية الجذر صراحةً من مدير الروت (Magisk / KernelSU / SuperSU).
     * أول نداء يفتح نافذة «السماح/الرفض»؛ لذلك يجب نداؤها من خيط خلفي
     * (Dispatchers.IO) لا من خيط الواجهة، وبمهلة أطول تنتظر تفاعل المستخدم.
     */
    fun requestRoot(): Boolean {
        val ok = try {
            val p = ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(1024)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            sb.append(buf, 0, n)
                        }
                    }
                } catch (e: Exception) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(60, TimeUnit.SECONDS)
            if (!finished) {
                try { p.destroy() } catch (e: Exception) {}
            }
            try { reader.join(1500) } catch (e: Exception) {}
            val code = try { if (finished) p.exitValue() else -1 } catch (e: Exception) { -1 }
            code == 0 && sb.toString().trim().contains("0")
        } catch (e: Exception) {
            false
        }
        lastGranted = ok
        return ok
    }

    fun getIfaceMtu(iface: String): Int? {
        if (!ifaceRe.matches(iface)) return null
        val (code, out) = su("cat /sys/class/net/$iface/mtu")
        return if (code == 0) out.trim().toIntOrNull() else null
    }

    fun setIfaceMtu(iface: String, mtu: Int): Boolean {
        if (!ifaceRe.matches(iface) || mtu !in 576..9000) return false
        return su("ip link set dev $iface mtu $mtu").first == 0
    }

    fun getPrivateDns(): Pair<String, String> {
        val m = su("settings get global private_dns_mode").second.trim()
        val s = su("settings get global private_dns_specifier").second.trim()
        return m to s
    }

    fun setPrivateDns(host: String): Boolean {
        if (!hostRe.matches(host)) return false
        return su(
            "settings put global private_dns_specifier $host && " +
                "settings put global private_dns_mode hostname"
        ).first == 0
    }

    fun restorePrivateDns(mode: String, spec: String): Boolean {
        val m = if (mode in modes) "settings put global private_dns_mode $mode"
        else "settings delete global private_dns_mode"
        val s = if (hostRe.matches(spec) && spec != "null") "settings put global private_dns_specifier $spec"
        else "settings delete global private_dns_specifier"
        return su("$s; $m").first == 0
    }

    // ---------- قاطع الطوارئ (Kill Switch) ----------
    // يمنع أي حركة تخرج خارج نفق WireGuard (tun+) أو المحلي (lo) طالما هو مفعّل،
    // بصرف النظر عن حالة النفق — إن سقط النفق تنقطع الشبكة كلها بدل تسريب IP الحقيقي.
    private const val CHAIN = "wgauto_ks"

    fun killSwitchEnable(): Boolean {
        val cmds = listOf(
            "iptables -D OUTPUT -j $CHAIN 2>/dev/null",
            "iptables -F $CHAIN 2>/dev/null",
            "iptables -N $CHAIN 2>/dev/null",
            "iptables -A $CHAIN -o lo -j RETURN",
            "iptables -A $CHAIN -o tun+ -j RETURN",
            // مخرجات تطبيقنا: أنفاقنا (WG/OpenVPN/Xray) وقنوات الدمج المُشفَّرة — بدونها
            // يقطع القاطع مصافحة نفقة نفسه فتحرم كل المحركات (وكانت تُفقد الدمج المُشفَّر مخرجاته)
            "iptables -A $CHAIN -m owner --uid-owner ${android.os.Process.myUid()} -j RETURN",
            "iptables -A $CHAIN -p udp --dport 53 -j RETURN",   // يسمح بحلّ الأسماء أثناء التبديل بين الكونفيجات
            "iptables -A $CHAIN -j DROP",
            "iptables -I OUTPUT 1 -j $CHAIN"
        )
        return su(cmds.joinToString(" ; ")).first == 0
    }

    fun killSwitchDisable(): Boolean {
        val cmds = listOf(
            "iptables -D OUTPUT -j $CHAIN 2>/dev/null",
            "iptables -F $CHAIN 2>/dev/null",
            "iptables -X $CHAIN 2>/dev/null"
        )
        su(cmds.joinToString(" ; "))
        return true   // تنظيف؛ لا نفشل حتى لو لم تكن القواعد موجودة أصلاً
    }

    fun killSwitchActive(): Boolean = su("iptables -L OUTPUT -n | grep -q $CHAIN").first == 0
}
