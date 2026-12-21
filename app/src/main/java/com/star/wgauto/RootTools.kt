package com.star.wgauto

import java.util.concurrent.LinkedBlockingQueue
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
     * جلسة روت واحدة دائمة: كل تشغيل لـ su يُظهر إشعار «تم منح الروت»، لذلك نفتح
     * su مرة واحدة ونمرر له الأوامر عبر stdin بدل عملية جديدة لكل أمر.
     *
     * انتهاء مهلة أمر بطيء لا يقتل الجلسة (قتلها كان يجعل أول أمر بعدها يفتح su جديداً
     * فيظهر الإشعار من جديد): نتخلّى عن انتظار ذلك الأمر فقط، ونستنزف مخرجاته قبل
     * الأمر التالي. لا تُغلق الجلسة إلا إن ماتت فعلاً أو علقت أكثر من دقيقتين.
     */
    private class Shell {
        private val process = ProcessBuilder("su").redirectErrorStream(true).start()
        private val input = process.outputStream.bufferedWriter()
        private val lines = LinkedBlockingQueue<String>()
        private val eof = String(charArrayOf('E', 'O', 'F'))
        private var seq = 0

        @Volatile
        private var dead = false

        /** علامة أمر انتهت مهلته وما زال يعمل داخل الجلسة. */
        private var abandonedMark: String? = null
        private var abandonedAt = 0L

        val alive: Boolean get() = !dead && process.isAlive

        init {
            val reader = Thread {
                try {
                    process.inputStream.bufferedReader().forEachLine { lines.put(it) }
                } catch (e: Exception) {
                }
                lines.put(eof)
            }
            reader.isDaemon = true
            reader.start()
        }

        /** كم مضى (مللي ثانية) على أمر متخلّى عنه ما زال عالقاً؛ 0 إن لا يوجد. */
        fun stuckMs(): Long =
            if (abandonedMark == null) 0L else (System.nanoTime() - abandonedAt) / 1_000_000L

        private fun drain(mark: String, endNanos: Long): Boolean {
            while (true) {
                val line = lines.poll(endNanos - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return false
                if (line === eof) { dead = true; return false }
                if (line.contains(mark)) return true
            }
        }

        /** null = انتهت المهلة (الجلسة قد تبقى حيّة) أو ماتت الجلسة. */
        fun run(cmd: String, timeoutSec: Long): Pair<Int, String>? {
            abandonedMark?.let { old ->
                // أمر سابق ما زال يعمل: ننتظر انتهاءه ضمن مهلة هذا الأمر، وإلا يفشل هذا الأمر فقط
                if (!drain(old, System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec))) return null
                abandonedMark = null
            }
            val mark = "__WGA_${++seq}__"
            try {
                input.write("( $cmd\n) </dev/null 2>&1; echo \"$mark $?\"\n")
                input.flush()
            } catch (e: Exception) {
                dead = true
                return null
            }
            val out = StringBuilder()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
            while (true) {
                val line = lines.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS)
                if (line == null) {
                    abandonedMark = mark
                    abandonedAt = System.nanoTime()
                    return null
                }
                if (line === eof) { dead = true; return null }
                val i = line.indexOf(mark)
                if (i >= 0) {
                    out.append(line, 0, i)
                    val code = line.substring(i + mark.length).trim().toIntOrNull() ?: -1
                    return code to out.toString()
                }
                out.append(line).append('\n')
            }
        }

        fun close() {
            try { process.destroy() } catch (e: Exception) {}
        }
    }

    @Volatile
    private var shell: Shell? = null

    /** هل الجلسة الدائمة حيّة الآن؟ (لا تستدعي su) */
    fun shellAlive(): Boolean = shell?.alive == true

    /**
     * تنفيذ أمر بصلاحية الجذر عبر الجلسة الدائمة.
     * فتح الجلسة ينتظر حتى 60 ثانية لأن أول مرة تفتح نافذة السماح.
     */
    @Synchronized
    fun su(cmd: String, timeoutSec: Long = 20): Pair<Int, String> {
        return try {
            val sh = shell?.takeIf { it.alive } ?: run {
                closeShell()
                Shell().also { s ->
                    shell = s
                    if (s.run("true", 60)?.first != 0) throw IllegalStateException("no root")
                }
            }
            sh.run(cmd, timeoutSec) ?: run {
                // مهلة أمر بطيء: الجلسة تبقى. نغلقها فقط إن ماتت أو علقت أمداً طويلاً.
                if (!sh.alive || sh.stuckMs() > 120_000) closeShell()
                -1 to ""
            }
        } catch (e: Exception) {
            closeShell()
            -1 to ""
        }
    }

    private fun closeShell() {
        shell?.close()
        shell = null
    }

    /** فحص MTU بالروت: true وصلت، false لم تصل، null الأمر غير مدعوم. */
    fun rootPing(cmd: String): Boolean? {
        val (code, out) = su(cmd, 8)
        val low = out.lowercase()
        return when {
            code == 0 -> true
            "invalid option" in low || "unknown option" in low || "usage" in low || "not found" in low -> null
            else -> false
        }
    }

    /** هل الجهاز مروّت والصلاحية ممنوحة؟ (من خيط خلفي فقط). */
    fun isRooted(): Boolean {
        // الجلسة الدائمة حيّة وسبق إثبات الروت فيها: لا حاجة لأي نداء su جديد
        // (الفحص الدوري كل دقيقتين كان يمرّ هنا ويُظهر إشعار «تم منح الروت» كلما أُعيد فتح su).
        if (lastGranted == true && shellAlive()) return true
        val (code, out) = su("id -u")
        val ok = code == 0 && out.trim() == "0"
        lastGranted = ok
        return ok
    }

    /** طلب الصلاحية صراحةً (من خيط خلفي). */
    fun requestRoot(): Boolean = isRooted()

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
