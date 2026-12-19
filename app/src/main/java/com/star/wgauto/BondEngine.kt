package com.star.wgauto

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
    val wifiWeightPct: Int = 0,         // حصة الواي فاي من السعة المقاسة (0-100)
    val activeConns: Int = 0,           // اتصالات داخل الموزّع الآن
    val connsWifi: Long = 0,            // إجمالي الاتصالات التي خرجت عبر الواي فاي
    val connsCell: Long = 0,            // إجمالي الاتصالات التي خرجت عبر البيانات
    val bytesWifi: Long = 0,
    val bytesCell: Long = 0,
    val droppedConns: Long = 0,         // فشلت على الواجهتين معاً
    val lastEvent: String = "",
    val startedAt: Long = 0,
    /** سعة مقاسة تقريبية (Mbps) لكل شبكة — تُستخدم في الجدولة. */
    val wifiMbps: Double = 0.0,
    val cellMbps: Double = 0.0,
    /** هل حجب UDP/443 (QUIC) مفعّل ليرجع التطبيق إلى TCP الذي يمر بالدمج. */
    val quicBlocked: Boolean = false,
    /** عدد نطاقات النفق المقسّم المستثناة من التحويل (0 = لا استثناءات/نفق كامل). */
    val splitCidrs: Int = 0,
    /** الدمج المُشفَّر عبر مُرحّل كلود فلاير: هل قناة واحدة على الأقل جاهزة. */
    val cfReady: Boolean = false,
    /** حالة/خطأ قنوات كلود فلاير للعرض في التبويب. */
    val cfMsg: String = "",
    /** تدفّقات مفتوحة عبر القنوات المُشفَّرة الآن. */
    val cfStreams: Int = 0
)

/**
 * SmartBond — دمج الواي فاي وبيانات الجوال على مستوى الاتصال (وليس الحزمة الواحدة).
 *
 * الفكرة العملية (بلا سيرفر خارجي وبلا MPTCP):
 * 1) الروت يحوّل (REDIRECT) اتصالات TCP الجديدة إلى موزّع محلي 127.0.0.1:PORT.
 * 2) الوجهة الأصلية تُقرأ من nf_conntrack عبر عملية روت دائمة واحدة (مفلترة على اتصالاتنا فقط،
 *    مع تحوّل تلقائي للوضع الكامل إن لم تُحل الوجهة).
 * 3) الجدولة: «أقل ازدحاماً بالنسبة للسعة» (weighted least-connections) بسعة مقاسة فعلياً
 *    (تحميل قصير + مراقبة المعدل الفعلي)، لا بالكمون وحده.
 * 4) ثبات الوجهة (affinity): اتصالات نفس المضيف تخرج من نفس الشبكة لمدة 45 ثانية
 *    لتفادي كسر جلسات المرتبطة بالـIP، مع تدفّق للشبكة الأخرى عند التحميلات المتعددة.
 * 5) فتح الاتصال بسباق (شبيه happy eyeballs): الأفضل أولاً ثم البديل بعد 250ms أو فور فشل الأول.
 * 6) QUIC: حجب UDP/443 لتطبيقات المستخدم فيعود كروم/يوتيوب إلى TCP المشمول بالدمج
 *    (مفعّل افتراضياً؛ SharedPreferences "wgauto_bond" المفتاح blockQuic).
 * 7) حارس استقرار: إعادة تركيب قاعدة التحويل إن اختفت، وإعادة تشغيل مراقب conntrack إن مات،
 *    وطلب شبكة الجوال حتى لا يسقطها أندرويد أثناء اتصال الواي فاي.
 * 8) أولوية النفق: عند ظهور أي VPN تُزال قاعدتا التحويل والحجب فقط وتعودان عند إيقافه.
 */
class BondEngine(private val ctx: Context) {

    companion object {
        /** حالة حية مشتركة تقرأها الواجهة والإشعار مباشرة. */
        val state = MutableStateFlow(BondState())

        const val PORT = 7330                      // منفذ الموزّع المحلي
        private const val CHAIN = "wgauto_bond"    // سلسلة nat الخاصة بنا
        private const val QCHAIN = "wgauto_bondq"  // سلسلة filter لحجب QUIC
        private const val CT_MARKER = "===WGAUTO_CT==="
        private const val PIN_TTL_MS = 45_000L
        private const val PIN_SPILL = 4            // بعد هذا العدد من الاتصالات لنفس المضيف يبدأ التدفّق
        private const val CAP_REPROBE_MS = 15 * 60_000L

        /** مصادر الأنفاق النشطة (wg/ovpn/xray) — الدجم يستسلم لأي مصدر حيّ فوراً. */
        private val sources: MutableSet<String> =
            java.util.Collections.synchronizedSet(mutableSetOf<String>())
        /** CIDRs نفق WireGuard المقسّم المعلن عند الاتصال (فارغة = نفق كامل أو غير معروف). */
        @Volatile private var wgSplit: List<String> = emptyList()
        /** نسخة المحرك الجارية — لاستقبال التنسيق اللحظي من محرّكات الأنفاق. */
        @Volatile private var inst: BondEngine? = null

        /**
         * تنسيق لحظي بين محرّكات الأنفاق والدمج — يُستدعى فوراً عند رفع/إنزال أي نفق
         * بدل انتظار دورة الاستطلاع (كانت النافذة السوداء حتى 5 ثوانٍ عند كل بدء نفق).
         * @param source معرّف المصدر: "wg" / "ovpn" / "xray"
         * @param split  للـ wg فقط: CIDRs النفق المقسّم (null/فارغة = نفق كامل)
         */
        fun notifyTunnel(source: String, up: Boolean, split: List<String>? = null) {
            if (up) {
                sources.add(source)
                if (source == "wg") wgSplit = split ?: emptyList()
            } else {
                sources.remove(source)
                if (source == "wg") wgSplit = emptyList()
            }
            val i = inst ?: return
            if (i.running.get()) {
                i.scope.launch {
                    try { i.tickPolicy(0) } catch (e: Exception) {}
                }
            }
        }

        /** نداء مختصر لمحرّك WireGuard. */
        fun notifyTunnel(up: Boolean, split: List<String>? = null) = notifyTunnel("wg", up, split)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val app get() = ctx.applicationContext as WgApp
    private val prefs = ctx.applicationContext.getSharedPreferences("wgauto_bond", Context.MODE_PRIVATE)
    private val rnd = Random()

    private val running = AtomicBoolean(false)
    @Volatile private var rulesReady = false
    @Volatile private var quicReady = false
    @Volatile private var rangeOk = false
    @Volatile private var hookApplied = false

    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private var supervisorJob: Job? = null
    private var measureJob: Job? = null
    @Volatile private var ctProc: Process? = null
    @Volatile private var ctFiltered = true
    @Volatile private var resolveFails = 0
    private var cellCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var cellHeld = false

    /** CIDRs المستثناة حالياً من التحويل لصالح نفق مقسّم (null = لا استثناءات). */
    @Volatile private var appliedSplit: List<String>? = null
    /** إعادة المحاولة التصاعدية بعد فشل التشغيل (ما دام المفتاح مفعّلاً). */
    private var retryJob: Job? = null
    @Volatile private var retryDelayMs = 30_000L
    /** مُرحّل كلود فلاير المُشفَّر (قنوات WebSocket واحدة لكل شبكة). */
    private val cf = CfRelay()
    /** يمنع تداخل جولتين في تطبيق سياسة النفق (الاستطلاع + التنسيق اللحظي). */
    private val policyLock = Mutex()

    // ---------- الواجهات ومقاييسها ----------
    private data class Link(val label: String, val net: Network, val iface: String)
    @Volatile private var links: List<Link> = emptyList()
    private val activeBy = ConcurrentHashMap<String, AtomicInteger>()
    private val capMbps = ConcurrentHashMap<String, Double>()
    private val rttMs = ConcurrentHashMap<String, Int>()
    private val penaltyUntil = ConcurrentHashMap<String, Long>()
    private val failStreak = ConcurrentHashMap<String, AtomicInteger>()
    private val probedNet = ConcurrentHashMap<String, Network>()
    private val lastCapProbe = ConcurrentHashMap<String, Long>()

    // ---------- ثبات الوجهة ----------
    private class Pin(val label: String, expiresAt: Long) {
        @Volatile var expires: Long = expiresAt
        val active = AtomicInteger(0)
    }
    private val pins = ConcurrentHashMap<String, Pin>()

    // ---------- مراقب جدول الاتصالات ----------
    private val ctLock = ReentrantLock()
    @Volatile private var lastDump: String = ""

    private fun Socket.closeQuietly() = try { close() } catch (e: Exception) {}

    // ====================== التشغيل والإيقاف ======================

    fun start() {
        if (!running.compareAndSet(false, true)) return
        inst = this@BondEngine
        retryDelayMs = 30_000L
        state.value = BondState(mode = "starting", startedAt = System.currentTimeMillis())
        scope.launch {
            try {
                app.engine.log("🔗 تشغيل خدمة الدمج…")
                // 1) الروت: طلب صريح بمهلة 60 ثانية (نافذة Magisk/KernelSU تنتظر ضغط المستخدم)
                if (!RootTools.requestRoot()) {
                    fail("روت غير ممنوح — اسمح لـ WG Auto في Magisk/KernelSU ثم أعد التشغيل")
                    return@launch
                }
                // تنظيف بقايا تشغيل سابق انهار (قواعد مكررة)
                cleanupRules()
                // 2) دعم النواة لجدول الاتصالات (حل الوجهة الأصلية)
                if (!startCtMonitor()) {
                    fail("النواة لا تعرض جدول الاتصالات (nf_conntrack) — الدمج غير مدعوم على هذا الجهاز")
                    return@launch
                }
                // 3) قواعد iptables (مع استثناءات نفق مقسّم إن كان نشطاً وقت التشغيل)
                val uid = android.os.Process.myUid()
                val policy0 = tunnelPolicy()
                val split0 = policy0.orEmpty()
                if (!applyRules(uid, split0)) {
                    fail("تعذر تثبيت قواعد iptables (REDIRECT) — نواة غير مدعومة")
                    return@launch
                }
                quicReady = try { applyQuicRules(uid, split0) } catch (e: Exception) { false }
                appliedSplit = if (split0.isEmpty()) null else split0
                // 4) الموزّع المحلي
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 512)
                server = ss
                startAcceptLoop(ss)
                // 5) إبقاء شبكة الجوال حيّة + القياس والحارس
                requestCell()
                refreshLinks()
                startLoops()
                syncRelayChannels()
                // 6) تركيب قاعدة التحويل بحسب سياسة النفق الحالية
                if (policy0 == null || !policy0.isNullOrEmpty()) insertHook()
                val live = hookApplied
                val fullPause = policy0 != null && policy0.isEmpty() && !live
                state.update {
                    it.copy(
                        mode = when {
                            live -> "running"
                            fullPause -> "paused"
                            else -> "error"
                        },
                        lastEvent = when {
                            live && !policy0.isNullOrEmpty() -> "▶ الدمج يعمل مع النفق المقسّم"
                            live -> "▶ الدمج يعمل"
                            fullPause -> "⏸ نفق VPN كامل — الدمج موقوف مؤقتاً"
                            else -> "⚠ تعذر تركيب قاعدة التحويل"
                        },
                        splitCidrs = if (live) policy0?.size ?: 0 else 0,
                        quicBlocked = live && quicReady && prefs.getBoolean("blockQuic", true)
                    )
                }
                if (!live && !fullPause) {
                    fail("تعذر تركيب قاعدة التحويل (iptables) — نواة غير مدعومة")
                    return@launch
                }
                app.engine.log(
                    "🔗 ▶ الدمج يعمل: جدولة ذكية لاتصالات TCP بين الواي فاي وبيانات الجوال" +
                        (if (live && !policy0.isNullOrEmpty()) " • مع استثناءات نفق مقسّم" else "") +
                        (if (quicReady && prefs.getBoolean("blockQuic", true)) " • QUIC محجوب (يرجع التطبيق إلى TCP)" else "")
                )
            } catch (e: Exception) {
                fail("خطأ في بدء الدمج: ${e.message}")
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { retryJob?.cancel() } catch (e: Exception) {}
        inst = null
        teardownAll()
        state.value = BondState()
    }

    private fun fail(msg: String) {
        app.engine.log("🔗 ✗ $msg")
        teardownAll()
        running.set(false)
        state.update { it.copy(mode = "error", errorMsg = msg) }
        scheduleRetry()
    }

    /**
     * إعادة محاولة تلقائية تصاعدية (30 ثوانٍ ← 5 دقائق كحد أقصى) ما دام مفتاح الدمج مفعّلاً —
     * بلا بقاء أبدي في وضع الخطأ (كانت الرسالة تظل حتى إعادة تشغيل يدوية).
     */
    private fun scheduleRetry() {
        try {
            if (app.store.prefGet("bondEnabled") != "1") return
        } catch (e: Exception) {
            return
        }
        try { retryJob?.cancel() } catch (e: Exception) {}
        retryJob = scope.launch {
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(300_000L)
            try {
                if (app.store.prefGet("bondEnabled") == "1") {
                    app.engine.log("🔗 ↻ إعادة محاولة تشغيل الدمج…")
                    start()
                }
            } catch (e: Exception) {
            }
        }
    }

    private fun teardownAll() {
        try { supervisorJob?.cancel() } catch (e: Exception) {}
        try { measureJob?.cancel() } catch (e: Exception) {}
        try { acceptJob?.cancel() } catch (e: Exception) {}
        try { server?.close() } catch (e: Exception) {}
        server = null
        try { ctProc?.destroy() } catch (e: Exception) {}
        ctProc = null
        try { cf.closeAll() } catch (e: Exception) {}
        releaseCell()
        cleanupRules()
        hookApplied = false
        rulesReady = false
        quicReady = false
        appliedSplit = null
        links = emptyList()
        lastDump = ""
        pins.clear()
        activeBy.clear()
        penaltyUntil.clear()
        failStreak.clear()
        probedNet.clear()
        lastCapProbe.clear()
    }

    // ====================== قواعد الروت ======================

    private fun cleanupRules() {
        RootTools.su(
            "while iptables -t nat -D OUTPUT -j $CHAIN 2>/dev/null; do :; done ; " +
            "iptables -t nat -F $CHAIN 2>/dev/null ; iptables -t nat -X $CHAIN 2>/dev/null ; " +
            "while iptables -t filter -D OUTPUT -j $QCHAIN 2>/dev/null; do :; done ; " +
            "iptables -t filter -F $QCHAIN 2>/dev/null ; iptables -t filter -X $QCHAIN 2>/dev/null"
        )
    }

    private fun ruleCmds(uid: Int, useRange: Boolean, split: List<String> = emptyList()): List<String> {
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
        // وجهات النفق المقسّم: تُترك لتدخل tun مشفّرة — هكذا يعمل الدمج والنفق معاً فعلاً
        val safeCidr = Regex("""^\d{1,3}(\.\d{1,3}){3}/\d{1,2}$""")
        for (c in split) {
            if (safeCidr.matches(c)) l += "iptables -t nat -A $CHAIN -d $c -j RETURN"
        }
        l += "iptables -t nat -A $CHAIN -p tcp -j REDIRECT --to-ports $PORT"
        return l
    }

    private fun applyRules(uid: Int, split: List<String> = emptyList()): Boolean {
        RootTools.su(ruleCmds(uid, true, split).joinToString(" ; "))
        rangeOk = RootTools.su("iptables -t nat -S $CHAIN | grep -q -- '--uid-owner 0-9999'").first == 0
        if (!rangeOk) {
            app.engine.log("🔗 نواة بلا دعم نطاق المالك — استبعاد uid النظام الأساسية فقط")
            RootTools.su(ruleCmds(uid, false, split).joinToString(" ; "))
        }
        val ok = RootTools.su("iptables -t nat -S $CHAIN | grep -q 'REDIRECT --to-ports $PORT'").first == 0
        if (ok) rulesReady = true
        return ok
    }

    /** حجب UDP/443 لتطبيقات المستخدم فقط (نفس استثناءات سلسلة التحويل + استثناءات النفق المقسّم). فشله غير قاتل. */
    private fun applyQuicRules(uid: Int, split: List<String> = emptyList()): Boolean {
        val l = mutableListOf(
            "iptables -t filter -N $QCHAIN 2>/dev/null",
            "iptables -t filter -F $QCHAIN",
            "iptables -t filter -A $QCHAIN -o lo -j RETURN",
            "iptables -t filter -A $QCHAIN -d 10.0.0.0/8 -j RETURN",
            "iptables -t filter -A $QCHAIN -d 172.16.0.0/12 -j RETURN",
            "iptables -t filter -A $QCHAIN -d 192.168.0.0/16 -j RETURN",
            "iptables -t filter -A $QCHAIN -d 169.254.0.0/16 -j RETURN",
            "iptables -t filter -A $QCHAIN -m owner --uid-owner $uid -j RETURN"
        )
        if (rangeOk) {
            l += "iptables -t filter -A $QCHAIN -m owner --uid-owner 0-9999 -j RETURN"
        } else {
            l += "iptables -t filter -A $QCHAIN -m owner --uid-owner 0 -j RETURN"
            l += "iptables -t filter -A $QCHAIN -m owner --uid-owner 1000 -j RETURN"
        }
        // وجهات النفق المقسّم: نترك QUIC يمرّ إلى tun بدل إجباره على TCP داخل النفق
        val safeCidr = Regex("""^\d{1,3}(\.\d{1,3}){3}/\d{1,2}$""")
        for (c in split) {
            if (safeCidr.matches(c)) l += "iptables -t filter -A $QCHAIN -d $c -j RETURN"
        }
        l += "iptables -t filter -A $QCHAIN -p udp --dport 443 -j REJECT --reject-with icmp-port-unreachable"
        RootTools.su(l.joinToString(" ; "))
        return RootTools.su("iptables -t filter -S $QCHAIN | grep -q 'REJECT'").first == 0
    }

    private fun insertHook(): Boolean {
        val ok = RootTools.su("iptables -t nat -C OUTPUT -j $CHAIN 2>/dev/null || iptables -t nat -I OUTPUT 1 -j $CHAIN").first == 0 &&
            RootTools.su("iptables -t nat -C OUTPUT -j $CHAIN").first == 0
        if (!ok) return false
        hookApplied = true
        if (quicReady && prefs.getBoolean("blockQuic", true)) {
            RootTools.su("iptables -t filter -C OUTPUT -j $QCHAIN 2>/dev/null || iptables -t filter -I OUTPUT 1 -j $QCHAIN")
        }
        return true
    }

    private fun removeHook(): Boolean {
        RootTools.su(
            "while iptables -t nat -D OUTPUT -j $CHAIN 2>/dev/null; do :; done ; " +
            "while iptables -t filter -D OUTPUT -j $QCHAIN 2>/dev/null; do :; done"
        )
        hookApplied = false
        return true
    }

    // ====================== مراقب nf_conntrack ======================

    private fun startCtMonitor(): Boolean {
        val chk = RootTools.su("cat /proc/net/nf_conntrack >/dev/null 2>&1 && echo CTOK")
        if (chk.first != 0 || !chk.second.contains("CTOK")) return false
        return spawnCt(true)
    }

    /**
     * عملية روت واحدة دائمة. الوضع المفلتر يقرأ فقط الأسطر التي جانبها المعاكس sport=PORT
     * (اتصالات REDIRECT الخاصة بنا) فيكون التدقيق كل عشر ثانية رخيصاً؛ والكامل كل ربع ثانية.
     */
    private fun spawnCt(filtered: Boolean): Boolean {
        try { ctProc?.destroy() } catch (e: Exception) {}
        return try {
            val src = if (filtered) "grep -F 'sport=$PORT ' /proc/net/nf_conntrack 2>/dev/null"
            else "cat /proc/net/nf_conntrack 2>/dev/null"
            val nap = if (filtered) "0.1" else "0.25"
            val p = ProcessBuilder(
                "su", "-c", "while true; do $src; echo $CT_MARKER; sleep $nap; done"
            ).redirectErrorStream(true).start()
            ctProc = p
            ctFiltered = filtered
            ctLock.withLock { lastDump = "" }
            thread(name = "bond-ct", isDaemon = true) { readLoop(p) }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun readLoop(p: Process) {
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
                    if (ctProc === p) ctLock.withLock { lastDump = chunk }
                    i = sb.indexOf(CT_MARKER)
                }
                if (sb.length > 4_000_000) sb.setLength(0)
            }
        } catch (e: Exception) {
        }
    }

    private fun noteResolveFail() {
        if (!ctFiltered) return
        resolveFails++
        if (resolveFails >= 3) {
            resolveFails = 0
            app.engine.log("🔗 ↻ المراقب المفلتر لم يحلّ الوجهة — التحوّل للوضع الكامل")
            spawnCt(false)
        }
    }

    /**
     * الوجهة الأصلية لاتصال مُحوَّل. صيغة سطر nf_conntrack:
     *   ... src=<الجهاز> dst=<الوجهة> sport=<منفذ العميل> dport=<منفذ الوجهة>
     *       src=127.0.0.1 dst=<الجهاز> sport=PORT dport=<منفذ العميل>
     * منفذ المصدر وحده لا يكفي (يجوز تكراره لوجهتين مختلفتين)، لذا نطابق ثلاث مراتب:
     * صارمة (الطرفان + IP المصدر) → IP المصدر → المنفذ فقط (السلوك السابق كاحتياط). أسطر TIME_WAIT تُتجاهل.
     */
    private fun resolveOriginal(ip: String, port: Int): Pair<String, Int>? {
        val dump = ctLock.withLock { lastDump }
        if (dump.isEmpty()) return null
        val key = "sport=$port "
        val ipEsc = Regex.escape(ip)
        val strict = Regex("src=$ipEsc dst=(\\S+) sport=$port dport=(\\d+) .*sport=$PORT dport=$port")
        val withIp = Regex("src=$ipEsc dst=(\\S+) sport=$port dport=(\\d+)")
        val anyRe = Regex("src=\\S+ dst=(\\S+) sport=$port dport=(\\d+)")

        fun pick(line: String, re: Regex): Pair<String, Int>? {
            val m = re.find(line) ?: return null
            val h = m.groupValues[1]
            val p = m.groupValues[2].toIntOrNull() ?: return null
            if (h.startsWith("127.") || p == PORT || p !in 1..65535) return null   // اتصال الموزّع نفسه
            return h to p
        }

        var loose: Pair<String, Int>? = null
        var any: Pair<String, Int>? = null
        for (line in dump.lineSequence()) {
            if (!line.contains(key) || !line.contains(" tcp ")) continue
            if (line.contains(" TIME_WAIT ") || line.contains(" CLOSE ")) continue
            pick(line, strict)?.let { return it }
            if (loose == null) loose = pick(line, withIp)
            if (any == null) any = pick(line, anyRe)
        }
        return loose ?: any
    }

    // ====================== الموزّع المحلي ======================

    private fun startAcceptLoop(ss: ServerSocket) {
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val c = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (ss.isClosed) break
                    delay(50)
                    continue
                }
                scope.launch(Dispatchers.IO) { handleClient(c) }
            }
        }
    }

    private suspend fun handleClient(client: Socket) {
        var handedOff = false
        try {
            val remote = client.remoteSocketAddress as? InetSocketAddress
            val ip = remote?.address?.hostAddress
            if (remote == null || ip == null) return
            try {
                client.tcpNoDelay = true
                client.keepAlive = true
            } catch (e: Exception) {
            }

            // الوجهة الأصلية: تظهر في الجدول خلال عشر ثانية تقريباً
            var orig: Pair<String, Int>? = null
            var tries = 0
            while (orig == null && tries < 40) {
                orig = resolveOriginal(ip, remote.port)
                if (orig == null) {
                    delay(if (tries < 12) 30L else 70L)
                    tries++
                }
            }
            val (host, port) = orig ?: run {
                noteResolveFail()
                state.update {
                    it.copy(droppedConns = it.droppedConns + 1, lastEvent = "⚠ تعذر تحديد الوجهة الأصلية")
                }
                app.engine.log("🔗 ⚠ تعذر تحديد الوجهة الأصلية ($ip:${remote.port})")
                return
            }
            resolveFails = 0

            val won = connectBest(host, port, orderFor(host))
            if (won == null) {
                state.update {
                    it.copy(droppedConns = it.droppedConns + 1, lastEvent = "✗ فشل الاتصال على الواجهتين")
                }
                app.engine.log("🔗 ✗ فشل الاتصال عبر الواجهتين إلى $host:$port")
                return
            }
            val link = won.link

            // تثبيت الوجهة للشبكة التي خرج منها (للاتصالات القادمة من نفس المضيف)
            val now = System.currentTimeMillis()
            var pin = pins[host]
            if (pin == null || pin.expires <= now) {
                pin = Pin(link.label, now + PIN_TTL_MS)
                pins[host] = pin
            }
            var pinned: Pin? = null
            if (pin.label == link.label) {
                pin.expires = now + PIN_TTL_MS
                pin.active.incrementAndGet()
                pinned = pin
            }
            activeBy.getOrPut(link.label) { AtomicInteger(0) }.incrementAndGet()

            state.update {
                it.copy(
                    activeConns = it.activeConns + 1,
                    connsWifi = if (link.label == "wifi") it.connsWifi + 1 else it.connsWifi,
                    connsCell = if (link.label == "cell") it.connsCell + 1 else it.connsCell
                )
            }
            handedOff = true
            relay(client, won, pinned)
        } catch (e: Exception) {
            // إلغاء أو خطأ: أغلق ما فُتح
        } finally {
            if (!handedOff) client.closeQuietly()
        }
    }

    // ====================== الجدولة وفتح الاتصال ======================

    private fun penalized(label: String): Boolean =
        (penaltyUntil[label] ?: 0L) > System.currentTimeMillis()

    /** الدرجة = السعة ÷ (1 + اتصالات نشطة) ÷ (1 + كمون/400) — مع ضوضاء ±8% لكسر التعادل. */
    private fun score(l: Link): Double {
        val cap = capMbps[l.label] ?: 10.0
        val act = activeBy[l.label]?.get() ?: 0
        val rtt = (rttMs[l.label] ?: -1).let { if (it > 0) it else 300 }
        var s = cap / (1.0 + act) / (1.0 + rtt / 400.0)
        if (penalized(l.label)) s *= 0.05
        return s * (0.92 + 0.16 * rnd.nextDouble())
    }

    private fun rankedLinks(): List<Link> {
        val l = links
        if (l.size <= 1) return l
        return l.sortedByDescending { score(it) }
    }

    private fun orderFor(host: String): List<Link> {
        val base = rankedLinks()
        if (base.size <= 1) return base
        val p = pins[host]
        if (p != null && p.expires > System.currentTimeMillis() && p.active.get() < PIN_SPILL) {
            val pl = base.firstOrNull { it.label == p.label }
            if (pl != null && !penalized(pl.label)) return listOf(pl) + base.filter { it !== pl }
        }
        return base
    }

    private fun noteOk(label: String) {
        failStreak[label]?.set(0)
    }

    private fun noteFail(label: String) {
        val c = failStreak.getOrPut(label) { AtomicInteger(0) }
        if (c.incrementAndGet() >= 3) {
            c.set(0)
            penaltyUntil[label] = System.currentTimeMillis() + 15_000L
            app.engine.log("🔗 ⚠ تعثّر متكرر على $label — خفض أولويتها 15 ثانية")
        }
    }

    /**
     * سباق اتصال: الأفضل درجة يبدأ فوراً، والتالي يبدأ بعد 250ms أو فور فشل السابق،
     * وأول ناجح يفوز (ويُغلق الخاسر). أسوأ حالة انقطاع الشبكتين ≈ 2.5 ثانية (كانت 6).
     *
     * داخل كل مسار: قناة مُشفَّرة إلى مُرحّل كلود فلاير أولاً (إن كانت مفعّلة) ثم اتصال
     * مباشر كاحتياط — فشل القناة ⇐ لا مشكلة: يُجرب المباشر على نفس الشبكة فوراً.
     * الوجهة تُمرَّر بالاسم إلى المُرحّل (الحلّ عند الحافة بلا DNS محلي).
     */
    private suspend fun connectBest(host: String, port: Int, order: List<Link>): Upstream? {
        if (order.isEmpty()) return null
        val useRelay = relayEnabled()
        val winner = CompletableDeferred<Upstream?>()
        val gates = List(order.size) { CompletableDeferred<Unit>() }
        val pending = AtomicInteger(order.size)
        gates[0].complete(Unit)
        for ((i, l) in order.withIndex()) {
            scope.launch(Dispatchers.IO) {
                if (i > 0) {
                    withTimeoutOrNull(250L) { gates[i].await() }
                    if (winner.isCompleted) return@launch
                }
                var up: Upstream? = null
                // 1) القناة المُشفَّرة (اختياري)
                if (useRelay) {
                    val st = try {
                        cf.openStream(l.label, l.net, host, port, 2500L)
                    } catch (e: Exception) {
                        null
                    }
                    if (st != null) {
                        up = Upstream(
                            st.input(), st.output(),
                            onWriteEof = { st.finishWrite() },
                            close = { st.finishWrite(); st.abandon() },
                            link = l
                        )
                    }
                }
                // 2) مباشر كاحتياط (أو المسار الوحيد إن كانت القنوات معطّلة)
                if (up == null) {
                    val s = Socket()
                    var ok = false
                    try {
                        l.net.bindSocket(s)
                        s.tcpNoDelay = true
                        try {
                            s.receiveBufferSize = 524288
                            s.sendBufferSize = 524288
                        } catch (e: Exception) {
                        }
                        s.connect(InetSocketAddress(InetAddress.getByName(host), port), 2500)
                        ok = true
                    } catch (e: Exception) {
                    }
                    if (ok) {
                        up = Upstream(
                            s.inputStream, s.outputStream,
                            onWriteEof = { try { s.shutdownOutput() } catch (e: Exception) {} },
                            close = { s.closeQuietly() },
                            link = l
                        )
                    } else {
                        s.closeQuietly()
                    }
                }
                val wonUp = up
                if (wonUp != null) {
                    noteOk(l.label)
                    if (!winner.complete(wonUp)) {
                        try { wonUp.close() } catch (e: Exception) {}
                    }
                } else {
                    noteFail(l.label)
                    if (i + 1 < gates.size) gates[i + 1].complete(Unit)
                    if (pending.decrementAndGet() == 0) winner.complete(null)
                }
            }
        }
        return winner.await()
    }

    // ====================== التمرير ======================

    /**
     * اتصال صاعد واحد: يُقرأ ويُكتب مباشرة — إمّا عبر الشبكة الفيزيائية (مباشر)
     * أو عبر قناة مُشفَّرة إلى مُرحّل كلود فلاير. الواجهة موحّدة لتمضيض مضخّة واحدة.
     */
    private class Upstream(
        val input: InputStream,
        val output: OutputStream,
        val onWriteEof: () -> Unit,
        val close: () -> Unit,
        val link: Link
    )

    /** هل الدمج المُشفَّر (قنوات كلود فلاير) مفعّل ومهيّأ في الإعدادات؟ */
    private fun relayEnabled(): Boolean =
        prefs.getBoolean("cfRelay", false) &&
            (prefs.getString("cfRelayUrl", "") ?: "").isNotEmpty() &&
            (prefs.getString("cfRelayToken", "") ?: "").isNotEmpty()

    /** تمرير ثنائي الاتجاه بخيطين فقط — آخر خيط ينهي ويغلق ويعدّ. */
    private fun relay(client: Socket, up: Upstream, pin: Pin?) {
        val remaining = AtomicInteger(2)
        val up1 = AtomicLong(0)   // عميل ← وجهة
        val down = AtomicLong(0)  // وجهة ← عميل
        val t0 = System.currentTimeMillis()
        val link = up.link

        fun finish() {
            if (remaining.decrementAndGet() != 0) return
            client.closeQuietly()
            try { up.close() } catch (e: Exception) {}
            pin?.active?.decrementAndGet()
            activeBy[link.label]?.decrementAndGet()
            val bytes = up1.get() + down.get()
            val dur = System.currentTimeMillis() - t0
            if (dur > 1500 && bytes > 200_000) observed(link.label, bytes * 8.0 / dur / 1000.0)
            state.update {
                it.copy(
                    activeConns = (it.activeConns - 1).coerceAtLeast(0),
                    bytesWifi = if (link.label == "wifi") it.bytesWifi + bytes else it.bytesWifi,
                    bytesCell = if (link.label == "cell") it.bytesCell + bytes else it.bytesCell
                )
            }
        }

        thread(name = "bond-up", isDaemon = true) {
            pump(client.getInputStream(), up.output, up.onWriteEof, up1)
            finish()
        }
        thread(name = "bond-down", isDaemon = true) {
            pump(
                up.input, client.getOutputStream(),
                { try { client.shutdownOutput() } catch (e: Exception) {} },
                down
            )
            finish()
        }
    }

    private fun pump(input: InputStream, output: OutputStream, onEof: () -> Unit, counter: AtomicLong) {
        val buf = ByteArray(32768)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                counter.addAndGet(n.toLong())
            }
            try { output.flush() } catch (e: Exception) {}
            try { onEof() } catch (e: Exception) {}
        } catch (e: Exception) {
            // خطأ/RST: أغلق الطرفين لينتهي الخيط الآخر بدل أن يعلق
            try { input.close() } catch (e2: Exception) {}
            try { output.close() } catch (e2: Exception) {}
        }
    }

    /** معدّل فعلي ملاحَظ أعلى من السعة المقدّرة → رفع التقدير. */
    private fun observed(label: String, mbps: Double) {
        val cur = capMbps[label] ?: return
        if (mbps > cur) capMbps[label] = 0.5 * cur + 0.5 * mbps
    }

    // ====================== الواجهات والقياس ======================

    private fun requestCell() {
        if (cellHeld) return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {}
            cm.requestNetwork(req, cb)
            cellCb = cb
            cellHeld = true
        } catch (e: Exception) {
            app.engine.log("🔗 ⚠ تعذّر طلب شبكة الجوال لإبقائها حيّة: ${e.message}")
        }
    }

    private fun releaseCell() {
        val cb = cellCb ?: return
        try { cm.unregisterNetworkCallback(cb) } catch (e: Exception) {}
        cellCb = null
        cellHeld = false
    }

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

    /** كمون فتح TCP عبر شبكة محددة (عنوان رقمي، أقل قيمة من وجهتين مختلفتين). */
    private fun probe(net: Network): Int {
        var best = -1
        for (h in listOf("1.1.1.1", "8.8.8.8")) {
            val s = Socket()
            try {
                net.bindSocket(s)
                val t0 = System.nanoTime()
                s.connect(InetSocketAddress(h, 443), 1500)
                val ms = ((System.nanoTime() - t0) / 1_000_000).toInt().coerceAtLeast(1)
                if (best < 0 || ms < best) best = ms
            } catch (e: Exception) {
            } finally {
                s.closeQuietly()
            }
        }
        return best
    }

    /** قياس سعة تقريبي (تحميل ≈600KB). يُكرر عند تغيّر الشبكة أو كل 15 دقيقة فقط وقت الخمول (توفير الباقة). */
    private fun probeMbps(net: Network): Double? {
        var c: HttpURLConnection? = null
        return try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=600000")
            c = net.openConnection(url) as HttpURLConnection
            c.connectTimeout = 3000
            c.readTimeout = 3000
            var total = 0L
            var t0 = 0L
            val deadline = System.nanoTime() + 4_000_000_000L
            c.inputStream.use { ins ->
                val buf = ByteArray(32768)
                val first = ins.read(buf)
                if (first < 0) return null
                t0 = System.nanoTime()
                while (System.nanoTime() < deadline) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    total += n
                }
            }
            val sec = (System.nanoTime() - t0) / 1e9
            if (total > 40_000 && sec > 0) total * 8 / sec / 1e6 else null
        } catch (e: Exception) {
            null
        } finally {
            try { c?.disconnect() } catch (e: Exception) {}
        }
    }

    private suspend fun measureLinks() {
        refreshLinks()
        val wifi = links.firstOrNull { it.label == "wifi" }
        val cell = links.firstOrNull { it.label == "cell" }
        val w = if (wifi != null) probe(wifi.net) else -1
        val c = if (cell != null) probe(cell.net) else -1
        if (wifi != null) rttMs["wifi"] = w else rttMs.remove("wifi")
        if (cell != null) rttMs["cell"] = c else rttMs.remove("cell")

        for (l in links) {
            val changed = probedNet[l.label] != l.net
            val stale = System.currentTimeMillis() - (lastCapProbe[l.label] ?: 0L) > CAP_REPROBE_MS &&
                state.value.activeConns == 0
            if (changed || stale) {
                val m = probeMbps(l.net)
                probedNet[l.label] = l.net
                lastCapProbe[l.label] = System.currentTimeMillis()
                if (m != null) {
                    capMbps[l.label] = m.coerceAtLeast(0.5)
                    app.engine.log("🔗 سعة ${l.label}: ${"%.1f".format(java.util.Locale.US, m)} Mbps")
                } else if (capMbps[l.label] == null) {
                    capMbps[l.label] = 8.0
                }
            }
        }

        val cw = if (wifi != null) (capMbps["wifi"] ?: 8.0) else 0.0
        val cc = if (cell != null) (capMbps["cell"] ?: 8.0) else 0.0
        val pct = when {
            wifi == null && cell == null -> 0
            wifi == null -> 0
            cell == null -> 100
            w < 0 && c < 0 -> 50
            c < 0 -> 100
            w < 0 -> 0
            else -> (cw * 100 / (cw + cc)).toInt().coerceIn(15, 85)
        }
        state.update {
            it.copy(
                wifiRttMs = if (wifi == null) -1 else w,
                cellRttMs = if (cell == null) -1 else c,
                wifiWeightPct = pct,
                wifiMbps = cw,
                cellMbps = cc
            )
        }
    }

    // ====================== الحلقات الدورية ======================

    private fun startLoops() {
        supervisorJob = scope.launch {
            var tick = 0
            while (isActive) {
                delay(2000)
                tick++
                try {
                    tickPolicy(tick)
                    // مراقب conntrack مات → أعد تشغيله
                    if (ctProc?.isAlive == false) {
                        app.engine.log("🔗 ↻ مراقب الاتصالات توقف — إعادة تشغيله")
                        spawnCt(ctFiltered)
                    }
                    val now = System.currentTimeMillis()
                    pins.entries.removeIf { it.value.expires <= now && it.value.active.get() <= 0 }
                } catch (e: Exception) {
                }
            }
        }
        measureJob = scope.launch {
            while (isActive) {
                try {
                    measureLinks()
                } catch (e: Exception) {
                }
                // أثناء النفق: قياس أهدأ (60s) لتوفير البطارية — والقنوات المُشفَّرة تبقى حيّة
                delay(if (tunnelPolicy() == null) 20_000L else 60_000L)
            }
        }
    }

    /**
     * تطبيق سياسة النفق الحالية (من الحلقة كل ثانيتين + فوراً عند أي تنسيق لحظي):
     *  - نفق كامل → إزالة القواعد فوراً وإيقاف استبقاء شبكة الجوال.
     *  - نفق مقسّم → استمرار الدمج مع استثناء CIDRs النفق من التحويل (يعملان معاً فعلاً).
     *  - لا نفق → استئناف تلقائي + حارس القواعد الدوري.
     */
    private suspend fun tickPolicy(tick: Int) = policyLock.withLock {
        refreshLinks()
        val policy = tunnelPolicy()
        val uid = android.os.Process.myUid()
        when {
            // ---- نفق كامل: الدمج يتوقف كلياً (لا يخرج شيء خارج النفق) ----
            policy != null && policy.isEmpty() -> {
                if (hookApplied) {
                    removeHook()
                    appliedSplit = null
                    releaseCell()
                    state.update {
                        it.copy(
                            mode = "paused", lastEvent = "⏸ توقف مؤقت — نفق VPN نشط",
                            quicBlocked = false, splitCidrs = 0
                        )
                    }
                    app.engine.log("🔗 ⏸ أوقفت الدمج مؤقتاً: نفق نشط (سيُستأنف تلقائياً)")
                }
            }
            // ---- لا نفق: استئناف + حارس القواعد + استبقاء الجوال ----
            policy == null -> {
                if (!hookApplied && rulesReady) {
                    if (insertHook()) {
                        state.update {
                            it.copy(
                                mode = "running", lastEvent = "▶ استئناف الدمج",
                                quicBlocked = quicReady && prefs.getBoolean("blockQuic", true),
                                splitCidrs = 0
                            )
                        }
                        app.engine.log("🔗 ▶ استُئنف الدمج")
                    }
                } else if (hookApplied && tick % 3 == 0) {
                    // حارس القواعد: بعض الرومات/السكربتات تمسح قواعد iptables
                    if (RootTools.su("iptables -t nat -C OUTPUT -j $CHAIN").first != 0) {
                        app.engine.log("🔗 ↻ قاعدة التحويل اختفت — أُعيد تركيبها")
                        if (RootTools.su("iptables -t nat -S $CHAIN | grep -q 'REDIRECT --to-ports $PORT'").first != 0) {
                            applyRules(uid, appliedSplit ?: emptyList())
                            quicReady = try { applyQuicRules(uid, appliedSplit ?: emptyList()) } catch (e: Exception) { false }
                        }
                        insertHook()
                    }
                }
                if (cellCb == null && tick % 15 == 0) requestCell()
            }
            // ---- نفق مقسّم: الدمج يستمر أثناء النفق لبقية الوجهات ----
            else -> {
                if (!hookApplied && rulesReady) insertHook()
                if (hookApplied && appliedSplit != policy) {
                    applyRules(uid, policy)
                    quicReady = try { applyQuicRules(uid, policy) } catch (e: Exception) { false }
                    appliedSplit = policy
                    state.update { it.copy(splitCidrs = policy.size) }
                    app.engine.log("🔗 ▸ نفق مقسّم: ${policy.size} نطاق مستثنى — الدمج يستمر أثناء النفق")
                }
                if (hookApplied && cellCb == null) requestCell()
                if (hookApplied && state.value.mode != "running") {
                    state.update {
                        it.copy(
                            mode = "running",
                            lastEvent = "▶ الدمج يعمل مع النفق المقسّم (${policy.size} نطاق)",
                            quicBlocked = quicReady && prefs.getBoolean("blockQuic", true)
                        )
                    }
                }
            }
        }
        syncRelayChannels()
    }

    /** مزامنة قنوات الدمج المُشفَّر (كلود فلاير) — بلا قنوات أثناء نفق كامل (لا تجاوز للنفق). */
    private fun syncRelayChannels() {
        try {
            val on = prefs.getBoolean("cfRelay", false)
            val u = prefs.getString("cfRelayUrl", "") ?: ""
            val t = prefs.getString("cfRelayToken", "") ?: ""
            if (!on || u.isEmpty() || t.isEmpty()) {
                if (cf.configured) cf.closeAll()
                state.update {
                    it.copy(
                        cfReady = false, cfStreams = 0,
                        cfMsg = if (on) "أدخل رابط المُرحّل ورمز الوصول" else ""
                    )
                }
                return
            }
            cf.configure(u, t)
            val policy = tunnelPolicy()
            if (policy != null && policy.isEmpty()) {
                // نفق كامل: أغلق أي قناة قائمة فعلاً — تركها مفتوحة يعني خروجاً عبر
                // الشبكة الفيزيائية (bindSocket) وتجاوزاً للنفق. ensureChannel يعيد فتحها لاحقاً.
                if (cf.anyHealthy() || cf.streamCount() > 0) cf.closeAll()
                state.update {
                    it.copy(cfReady = false, cfStreams = 0, cfMsg = "⏸ موقوف — نفق كامل")
                }
                return
            }
            for (l in links) cf.ensureChannel(l.label, l.net, scope) { app.engine.log(it) }
            state.update {
                it.copy(
                    cfReady = cf.anyHealthy(), cfMsg = cf.statusText(),
                    cfStreams = cf.streamCount()
                )
            }
        } catch (e: Exception) {
        }
    }

    /**
     * سياسة الدمج بحسب الأنفاق الحالية:
     *  null = لا نفق → الدمج يعمل كاملاً.
     *  فارغة = نفق كامل (0.0.0.0/0) → إيقاف الدمج (لا يخرج شيء خارج النفق).
     *  قائمة CIDRs = نفق مقسّم → يستمر الدمج لبقية الوجهات باستثناء وجهات النفق.
     */
    private fun tunnelPolicy(): List<String>? {
        try {
            if (sources.isNotEmpty()) {
                // نفقنا (wg/ovpn/xray): المقسّم يُعلن عند الاتصال؛ ما دونه نفق كامل (سلوك آمن)
                return wgSplit.ifEmpty { app.engine.splitAllowedIPv4() ?: emptyList() }
            }
            // نفق خارجي (أو نفق اختبار قيد التنفيذ) — أولوية مطلقة
            if (NetUtil.all(cm).any { it.isVpn }) return emptyList()
        } catch (e: Exception) {
            return emptyList() // عند الشك: أوقف الدمج حفاظاً على النفق
        }
        return null
    }
}
