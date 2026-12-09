package com.star.wgauto

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** حالة خدمة الدمج كما تظهر في تبويب الدمج والإشعار. */
data class BondState(
    val mode: String = "off",           // off / starting / running / paused / error
    val errorMsg: String = "",
    val wifiIface: String = "",         // مثل wlan0
    val cellIface: String = "",         // مثل rmnet_data0
    val wifiRttMs: Int = -1,            // آخر قياس كمون عبر الواي فاي (-1 = غير متاح)
    val cellRttMs: Int = -1,            // آخر قياس كمون عبر البيانات
    val wifiWeightPct: Int = 0,         // نسبة الواي فاي من الاتصالات الجديدة (0-100)
    val activeConns: Int = 0,           // اتصالات داخل الموزّع الآن
    val connsWifi: Long = 0,            // إجمالي الاتصالات التي خرجت عبر الواي فاي
    val connsCell: Long = 0,            // إجمالي الاتصالات التي خرجت عبر البيانات
    val bytesWifi: Long = 0,
    val bytesCell: Long = 0,
    val droppedConns: Long = 0,         // فشلت على الواجهتين معاً
    val lastEvent: String = "",
    val startedAt: Long = 0
)

/**
 * SmartBond — دمج الواي فاي وبيانات الجوال على مستوى الاتصال (وليس الحزمة الواحدة).
 *
 * الفكرة العملية على أندرويد (بلا سيرفر خارجي وبلا MPTCP):
 * 1) الروت يحوّل (REDIRECT) اتصالات TCP الجديدة لتطبيقات المستخدم إلى موزّع محلي
 *    داخل التطبيق (127.0.0.1:PORT) — لا نلمس UDP ولا IPv6 ولا DNS ولا النظام.
 * 2) الموزّع يعرف الوجهة الأصلية لكل اتصال من جدول الاتصالات (nf_conntrack)
 *    عبر عملية روت واحدة دائمة تُدقّق الجدول كل ربع ثانية — بلا نداء su لكل اتصال.
 * 3) لكل اتصال يختار الواجهة الأفضل حسب وزن مُقاس (كمون 1.1.1.1:443 عبر كل شبكة
 *    بـ Network.bindSocket) — الشبكة الأسرع تأخذ وزناً أعلى (بين 15% و85%).
 * 4) فشل الاتصال عبر الشبكة المختارة → جرّب الأخرى فوراً (تجاوز فوري للانقطاع).
 * 5) أولوية النفق: عند ظهور أي VPN (WireGuard/OpenVPN/Xray أو خارجي) تُزال قاعدة
 *    التحويل فقط، ويستمر الموزّع حياً — وعند إيقاف النفق تعود القاعدة تلقائياً.
 *
 * الصيانة: كل الأحداث تُسجّل في سجل التطبيق الرئيسي بالبادئة 🔗، والحالة الحية
 * في BondEngine.state التي يعرضها تبويب الدمج.
 */
class BondEngine(private val ctx: Context) {

    companion object {
        /** حالة حية مشتركة تقرأها الواجهة والإشعار مباشرة. */
        val state = MutableStateFlow(BondState())

        const val PORT = 7330                      // منفذ الموزّع المحلي
        private const val CHAIN = "wgauto_bond"    // سلسلة nat الخاصة بنا
        private const val CT_MARKER = "===WGAUTO_CT==="
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val app get() = ctx.applicationContext as WgApp

    private val running = AtomicBoolean(false)
    @Volatile private var rulesReady = false
    @Volatile private var hookApplied = false

    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private var supervisorJob: Job? = null
    private var measureJob: Job? = null
    private var ctProc: Process? = null

    // ---------- قائمة الواجهات المتاحة ----------
    private data class Link(val label: String, val net: Network, val iface: String)
    @Volatile private var links: List<Link> = emptyList()

    // ---------- مراقب جدول الاتصالات ----------
    private val ctLock = ReentrantLock()
    @Volatile private var lastDump: String = ""

    // ====================== التشغيل والإيقاف ======================

    fun start() {
        if (!running.compareAndSet(false, true)) return
        state.value = BondState(mode = "starting", startedAt = System.currentTimeMillis())
        scope.launch {
            try {
                app.engine.log("🔗 تشغيل خدمة الدمج…")
                                // 1) الروت: طلب صريح بمهلة 60 ثانية (نافذة Magisk/KernelSU تنتظر
                //    ضغط المستخدم؛ الفحص القصير كان يُعلن «روت غير متاح» على جهاز مروّت)
                if (!RootTools.requestRoot()) {
                    fail("روت غير ممنوح — اسمح لـ WG Auto في Magisk/KernelSU ثم أعد التشغيل")
                    return@launch
                }
                // 2) دعم النواة لجدول الاتصالات (حل الوجهة الأصلية)
                if (!startCtMonitor()) {
                    fail("النواة لا تعرض جدول الاتصالات (nf_conntrack) — الدمج غير مدعوم على هذا الجهاز")
                    return@launch
                }
                // 3) قواعد iptables (سلسلة + التحقق من دعم REDIRECT/owner)
                val uid = android.os.Process.myUid()
                if (!applyRules(uid)) {
                    fail("تعذر تثبيت قواعد iptables (REDIRECT) — نواة غير مدعومة")
                    return@launch
                }
                // 4) الموزّع المحلي
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 256)
                server = ss
                startAcceptLoop(ss)
                // 5) القياس والحارس
                refreshLinks()
                measureLinks()
                startLoops()
                // 6) تركيب قاعدة التحويل (إلا إن كان نفق نشطاً الآن — سيجريه الحارس)
                if (!isTunnelActive()) {
                    if (insertHook()) hookApplied = true
                }
                state.update { it.copy(mode = "running", lastEvent = "▶ الدمج يعمل") }
                app.engine.log("🔗 ▶ الدمج يعمل: توزيع اتصالات TCP بين الواي فاي وبيانات الجوال")
            } catch (e: Exception) {
                fail("خطأ في بدء الدمج: ${e.message}")
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        teardownAll()
        state.value = BondState()
    }

    private fun fail(msg: String) {
        app.engine.log("🔗 ✗ $msg")
        teardownAll()
        running.set(false)
        state.update { it.copy(mode = "error", errorMsg = msg) }
    }

    private fun teardownAll() {
        try { supervisorJob?.cancel() } catch (e: Exception) {}
        try { measureJob?.cancel() } catch (e: Exception) {}
        try { acceptJob?.cancel() } catch (e: Exception) {}
        try { server?.close() } catch (e: Exception) {}
        server = null
        try { ctProc?.destroy() } catch (e: Exception) {}
        ctProc = null
        // تنظيف كامل بلا فشل إن لم تكن القواعد موجودة
        RootTools.su(
            "iptables -t nat -D OUTPUT -j $CHAIN 2>/dev/null ; " +
            "iptables -t nat -F $CHAIN 2>/dev/null ; " +
            "iptables -t nat -X $CHAIN 2>/dev/null"
        )
        hookApplied = false
        rulesReady = false
        links = emptyList()
        lastDump = ""
    }

    // ====================== قواعد الروت ======================

    private fun ruleCmds(uid: Int, useRange: Boolean): List<String> {
        val l = mutableListOf(
            "iptables -t nat -N $CHAIN 2>/dev/null",
            "iptables -t nat -F $CHAIN",
            "iptables -t nat -A $CHAIN -o lo -j RETURN",
            "iptables -t nat -A $CHAIN -d 10.0.0.0/8 -j RETURN",
            "iptables -t nat -A $CHAIN -d 172.16.0.0/12 -j RETURN",
            "iptables -t nat -A $CHAIN -d 192.168.0.0/16 -j RETURN",
            "iptables -t nat -A $CHAIN -d 169.254.0.0/16 -j RETURN",
            "iptables -t nat -A $CHAIN -d 224.0.0.0/4 -j RETURN",
            "iptables -t nat -A $CHAIN -d 255.255.255.255 -j RETURN",
            "iptables -t nat -A $CHAIN -p tcp --dport 53 -j RETURN",      // استقرار DNS
            "iptables -t nat -A $CHAIN -m owner --uid-owner $uid -j RETURN" // استبعاد أنفسنا (منع الحلقة)
        )
        if (useRange) {
            l += "iptables -t nat -A $CHAIN -m owner --uid-owner 0-9999 -j RETURN" // استبعاد النظام
        } else {
            l += "iptables -t nat -A $CHAIN -m owner --uid-owner 0 -j RETURN"
            l += "iptables -t nat -A $CHAIN -m owner --uid-owner 1000 -j RETURN"
        }
        l += "iptables -t nat -A $CHAIN -p tcp -j REDIRECT --to-ports $PORT"
        return l
    }

    private fun applyRules(uid: Int): Boolean {
        // المحاولة الأولى: مع نطاق النظام 0-9999
        RootTools.su(ruleCmds(uid, true).joinToString(" ; "))
        val hasRange = RootTools.su("iptables -t nat -S $CHAIN | grep -q -- '--uid-owner 0-9999'").first == 0
        if (!hasRange) {
            app.engine.log("🔗 نواة بلا دعم نطاق المالك — استبعاد uid النظام الأساسية فقط")
            RootTools.su(ruleCmds(uid, false).joinToString(" ; "))
        }
        // تحقق نهائي: قاعدة REDIRECT موجودة فعلاً
        val ok = RootTools.su("iptables -t nat -S $CHAIN | grep -q 'REDIRECT --to-ports $PORT'").first == 0
        if (ok) rulesReady = true
        return ok
    }

    private fun insertHook(): Boolean {
        val ok = RootTools.su("iptables -t nat -I OUTPUT 1 -j $CHAIN").first == 0 &&
            RootTools.su("iptables -t nat -C OUTPUT -j $CHAIN").first == 0
        if (ok) hookApplied = true
        return ok
    }

    private fun removeHook(): Boolean {
        RootTools.su("iptables -t nat -D OUTPUT -j $CHAIN 2>/dev/null")
        hookApplied = false
        return true
    }

    // ====================== مراقب nf_conntrack ======================

    /** عملية روت واحدة دائمة تُدقّق الجدول كل ربع ثانية — بلا نداء su لكل اتصال. */
    private fun startCtMonitor(): Boolean {
        val chk = RootTools.su("cat /proc/net/nf_conntrack >/dev/null 2>&1 && echo CTOK")
        if (chk.first != 0 || !chk.second.contains("CTOK")) return false
        try {
            val p = ProcessBuilder(
                "su", "-c",
                "while true; do cat /proc/net/nf_conntrack 2>/dev/null; echo $CT_MARKER; sleep 0.25; done"
            ).redirectErrorStream(true).start()
            ctProc = p
            thread(name = "bond-ct") {
                val ins: InputStream = p.inputStream
                val sb = StringBuilder()
                val buf = ByteArray(8192)
                try {
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        sb.append(String(buf, 0, n))
                        var i = sb.indexOf(CT_MARKER)
                        while (i >= 0) {
                            val chunk = sb.substring(0, i)
                            sb.delete(0, i + CT_MARKER.length)
                            ctLock.withLock { lastDump = chunk }
                            i = sb.indexOf(CT_MARKER)
                        }
                        // أمان ذاكرة: مستند ناقص ضخم نضعه جانباً
                        if (sb.length > 4_000_000) sb.setLength(0)
                    }
                } catch (e: Exception) {
                }
            }
        } catch (e: Exception) {
            return false
        }
        return true
    }

    /**
     * الوجهة الأصلية لاتصال مُحوَّل: نطابق سطر nf_conntrack الذي فيه
     * (src=ip sport=port dst=الأصل dport=الأصل … src=127.0.0.1 sport=PORT)
     * العلامة src=127.0.0.1 sport=PORT تضمن أن السطر اتصال REDIRECT خاص بنا
     * وليس اتصالاً عادياً صادفاً.
     */
            private fun resolveOriginal(ip: String, port: Int): Pair<String, Int>? {
        val dump = ctLock.withLock { lastDump }
        if (dump.isEmpty()) return null
        // صيغة سطر nf_conntrack في نواة أندرويد:
        //   ipv4 2 tcp 6 ... src=<IP الجهاز> dst=<الوجهة> sport=<منفذ العميل> dport=<منفذ الوجهة>
        //                    src=<الوجهة> dst=<IP الجهاز> sport=<منفذ الوجهة> dport=<منفذ العميل>
        // أي أن ترتيب الحقول هو src ثم dst ثم sport ثم dport — والكود السابق كان
        // يطابق src ثم sport ثم dst (ترتيب خاطئ) ويشترط علامة 127.0.0.1 غير موجودة
        // في التربل الأصلي، فكان كل اتصال يفشل بـ«تعذر تحديد الوجهة الأصلية».
        // الحل: نطابق التربل الأصلي عبر منفذ مصدر العميل (فريد لكل اتصال)،
        // ونستبعد اتصال الحلقة المحلي (127.0.0.1:PORT) الذي أنشأه التطبيق نفسه.
        val re = Regex("src=\\S+ dst=(\\S+) sport=$port dport=(\\d+)")
        for (line in dump.lineSequence()) {
            if (!line.contains(" tcp ")) continue
            val m = re.find(line) ?: continue
            val h = m.groupValues[1]
            val p = m.groupValues[2].toIntOrNull() ?: continue
            if (h.startsWith("127.") || p == PORT) continue   // اتصال الموزّع نفسه
            if (p in 1..65535) return h to p
        }
        return null
    }

    // ====================== الموزّع المحلي ======================

    private fun startAcceptLoop(ss: ServerSocket) {
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val c = try {
                    ss.accept()
                } catch (e: Exception) {
                    break
                }
                scope.launch(Dispatchers.IO) { handleClient(c) }
            }
        }
    }

    private fun Socket.closeQuietly() = try { close() } catch (e: Exception) {}

    private suspend fun handleClient(client: Socket) {
        var up: Socket? = null
        var used: String? = null
        try {
            val remote = client.remoteSocketAddress as? InetSocketAddress
            val ip = remote?.address?.hostAddress
            if (remote == null || ip == null) return

            // الوجهة الأصلية: دخول الجدول يظهر خلال ربع ثانية من الـ SYN
            var orig: Pair<String, Int>? = null
            var tries = 0
            while (orig == null && tries < 8) {
                orig = resolveOriginal(ip, remote.port)
                if (orig == null) {
                    delay(150)
                    tries++
                }
            }
            val (host, port) = orig ?: run {
                state.update {
                    it.copy(droppedConns = it.droppedConns + 1, lastEvent = "⚠ تعذر تحديد الوجهة الأصلية")
                }
                app.engine.log("🔗 ⚠ تعذر تحديد الوجهة الأصلية ($ip:${remote.port})")
                return
            }

            // اختيار موزون ثم تجاوز للبديل عند الفشل
            for (l in weightedOrder()) {
                val s = Socket()
                try {
                    l.net.bindSocket(s)
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(InetAddress.getByName(host), port), 3000)
                    up = s
                    used = l.label
                    break
                } catch (e: Exception) {
                    try { s.close() } catch (e2: Exception) {}
                }
            }
            if (up == null || used == null) {
                state.update {
                    it.copy(droppedConns = it.droppedConns + 1, lastEvent = "✗ فشل الاتصال على الواجهتين")
                }
                app.engine.log("🔗 ✗ فشل الاتصال عبر الواجهتين إلى $host:$port")
                return
            }

            state.update {
                it.copy(
                    activeConns = it.activeConns + 1,
                    connsWifi = if (used == "wifi") it.connsWifi + 1 else it.connsWifi,
                    connsCell = if (used == "cell") it.connsCell + 1 else it.connsCell
                )
            }
            relay(client, up, used)
        } catch (e: Exception) {
            // إلغاء أو خطأ: أغلق ما فُتح
        } finally {
            if (up == null) client.closeQuietly()
        }
    }

    /** تمرير ثنائي الاتجاه مع نصف إغلاق صحيح (shutdownOutput عند نهاية الاتجاه). */
    private fun relay(client: Socket, upstream: Socket, label: String) {
        val done = CountDownLatch(2)
        val up1 = AtomicLong(0)   // عميل ← وجهة
        val down = AtomicLong(0)  // وجهة ← عميل
        thread(name = "bond-up") {
            pump(client, upstream, up1)
            done.countDown()
        }
        thread(name = "bond-down") {
            pump(upstream, client, down)
            done.countDown()
        }
        thread(name = "bond-fin") {
            try { done.await() } catch (e: Exception) {}
            val bU = up1.get()
            val bD = down.get()
            client.closeQuietly()
            upstream.closeQuietly()
            state.update {
                it.copy(
                    activeConns = (it.activeConns - 1).coerceAtLeast(0),
                    bytesWifi = if (label == "wifi") it.bytesWifi + bU + bD else it.bytesWifi,
                    bytesCell = if (label == "cell") it.bytesCell + bU + bD else it.bytesCell
                )
            }
        }
    }

    private fun pump(input: Socket, output: Socket, counter: AtomicLong) {
        val buf = ByteArray(65536)
        try {
            val ins = input.getInputStream()
            val outs = output.getOutputStream()
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                outs.write(buf, 0, n)
                counter.addAndGet(n.toLong())
            }
            try { outs.flush() } catch (e: Exception) {}
            try { output.shutdownOutput() } catch (e: Exception) {}
        } catch (e: Exception) {
        }
    }

    // ====================== الواجهات والقياس ======================

    private fun refreshLinks() {
        val out = ArrayList<Link>(2)
        try {
            for (i in NetUtil.all(cm)) {
                if (i.isVpn || i.iface.isBlank()) continue
                val caps = cm.getNetworkCapabilities(i.network) ?: continue
                val label = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                    else -> continue
                }
                if (out.none { it.label == label }) out += Link(label, i.network, i.iface)
            }
        } catch (e: Exception) {
        }
        links = out
        state.update {
            it.copy(
                wifiIface = out.firstOrNull { l -> l.label == "wifi" }?.iface ?: "",
                cellIface = out.firstOrNull { l -> l.label == "cell" }?.iface ?: ""
            )
        }
    }

    /** كمون فتح اتصال TCP عبر شبكة محددة (بلا DNS — عنوان رقمي). */
    private fun probe(net: Network): Int {
        val s = Socket()
        return try {
            net.bindSocket(s)
            val t0 = System.currentTimeMillis()
            s.connect(InetSocketAddress("1.1.1.1", 443), 1500)
            (System.currentTimeMillis() - t0).toInt().coerceAtLeast(1)
        } catch (e: Exception) {
            -1
        } finally {
            try { s.close() } catch (e: Exception) {}
        }
    }

    private suspend fun measureLinks() {
        refreshLinks()
        val wifi = links.firstOrNull { it.label == "wifi" }
        val cell = links.firstOrNull { it.label == "cell" }
        val w = if (wifi != null) probe(wifi.net) else -1
        val c = if (cell != null) probe(cell.net) else -1
        val pct = when {
            wifi == null && cell == null -> 0
            wifi == null -> 0
            cell == null -> 100
            w < 0 && c < 0 -> 50
            c < 0 -> 100
            w < 0 -> 0
            // الشبكة الأسرع وزن أعلى، بسقوف 15-85% لتفادي إغراق الأضعف
            else -> (c * 100 / (w + c)).coerceIn(15, 85)
        }
        state.update {
            it.copy(
                wifiRttMs = if (wifi == null) -1 else w,
                cellRttMs = if (cell == null) -1 else c,
                wifiWeightPct = pct
            )
        }
    }

    /** ترتيب الواجهات لهذا الاتصال: قرعة موزونة، والبديل احتياط فوري. */
    private fun weightedOrder(): List<Link> {
        val l = links
        val wifi = l.firstOrNull { it.label == "wifi" } ?: return l
        val cell = l.firstOrNull { it.label == "cell" } ?: return l
        val p = state.value.wifiWeightPct
        val wifiFirst = Random().nextInt(100) < p
        return if (wifiFirst) listOf(wifi, cell) else listOf(cell, wifi)
    }

    // ====================== الحلقات الدورية ======================

    private fun startLoops() {
        supervisorJob = scope.launch {
            while (isActive) {
                delay(5000)
                try {
                    refreshLinks()
                    val tunnel = isTunnelActive()
                    if (tunnel && hookApplied) {
                        removeHook()
                        state.update {
                            it.copy(mode = "paused", lastEvent = "⏸ توقف مؤقت — نفق VPN نشط")
                        }
                        app.engine.log("🔗 ⏸ أوقفت الدمج مؤقتاً: نفق نشط (سيُستأنف تلقائياً)")
                    } else if (!tunnel && !hookApplied && rulesReady) {
                        if (insertHook()) {
                            state.update {
                                it.copy(mode = "running", lastEvent = "▶ استئناف الدمج")
                            }
                            app.engine.log("🔗 ▶ استُؤنف الدمج")
                        }
                    }
                } catch (e: Exception) {
                }
            }
        }
        measureJob = scope.launch {
            while (isActive) {
                delay(20_000)
                try {
                    measureLinks()
                } catch (e: Exception) {
                }
            }
        }
    }

    /** أي نفق واقف الآن؟ نفقنا (wg/ovpn/xray) أو VPN خارجي — أولوية النفق مطلقة. */
    private fun isTunnelActive(): Boolean {
        return try {
            val st = app.engine.status.value
            st.running || st.connected ||
                app.ovpn.isUp() || XrayEngine.isUp() ||
                NetUtil.all(cm).any { it.isVpn }
        } catch (e: Exception) {
            true // عند الشك: أوقف الدمج حفاظاً على النفق
        }
    }
}
