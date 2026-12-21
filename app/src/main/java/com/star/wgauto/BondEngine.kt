package com.star.wgauto

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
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

/** إحصاءات شبكة واحدة (واي فاي / SIM1 / SIM2 …) كما تظهر في تبويب الدمج. */
data class LinkStat(
    val label: String,          // wifi / sim1 / sim2 / cell …
    val title: String,          // الاسم المعروض
    val iface: String,          // مثل wlan0 / rmnet_data1
    val wifi: Boolean,
    val enabled: Boolean,       // مشاركة في الدمج (يتحكم بها المستخدم)
    val roaming: Boolean,       // تجوال
    val rttMs: Int,             // -1 = غير متاحة
    val capMbps: Double,        // السرعة الفعلية المقدّرة (أعلى من القياس والملاحظة الحيّة)
    val liveMbps: Double,       // الحمل الحي الآن
    val sharePct: Int,          // حصتها من التوزيع بحسب السرعة
    val active: Int,            // اتصالات نشطة عليها الآن
    val conns: Long,            // إجمالي الاتصالات التي خرجت منها
    val bytes: Long,            // إجمالي الحجم الذي مرّ عبرها
    val down: Boolean = false   // متوقفة فعلياً (انقطعت) — الاتصالات تحوّلت لغيرها
)

/** حالة خدمة الدمج كما تظهر في تبويب الدمج والإشعار. */
data class BondState(
    val mode: String = "off",           // off / starting / running / paused / error
    val errorMsg: String = "",
    val wifiIface: String = "",         // مثل wlan0
    val cellIface: String = "",         // أول شبكة جوال (توافق قديم)
    val wifiRttMs: Int = -1,
    val cellRttMs: Int = -1,
    val wifiWeightPct: Int = 0,         // مجموع حصة الواي فاي (0-100)
    val activeConns: Int = 0,           // اتصالات داخل الموزّع الآن
    val connsWifi: Long = 0,
    val connsCell: Long = 0,            // مجموع كل شبكات الجوال
    val bytesWifi: Long = 0,
    val bytesCell: Long = 0,
    val droppedConns: Long = 0,         // فشلت على كل الواجهات
    val lastEvent: String = "",
    val startedAt: Long = 0,
    val wifiMbps: Double = 0.0,
    val cellMbps: Double = 0.0,         // مجموع سعات شبكات الجوال المفعّلة
    /** هل حجب UDP/443 (QUIC) مفعّل ليرجع التطبيق إلى TCP الذي يمر بالدمج. */
    val quicBlocked: Boolean = false,
    /** عدد نطاقات النفق المقسّم المستثناة من التحويل (0 = لا استثناءات/نفق كامل). */
    val splitCidrs: Int = 0,
    /** الدمج المُشفَّر عبر مُرحّل كلود فلاير: هل قناة واحدة على الأقل جاهزة. */
    val cfReady: Boolean = false,
    val cfMsg: String = "",
    val cfStreams: Int = 0,
    /** كل الشبكات المكتشفة (واي فاي + كل شريحة جوال) بإحصاءاتها. */
    val links: List<LinkStat> = emptyList()
)

/**
 * SmartBond — دمج عدد غير محدود من الشبكات (واي فاي + شريحة/شريحتا جوال) على مستوى الاتصال.
 *
 * الفكرة العملية (بلا سيرفر خارجي وبلا MPTCP):
 * 1) الروت يحوّل (REDIRECT) اتصالات TCP الجديدة إلى موزّع محلي 127.0.0.1:PORT.
 * 2) الوجهة الأصلية تُقرأ من nf_conntrack عبر عملية روت دائمة واحدة.
 * 3) الجدولة بالسرعة الحقيقية: لكل شبكة سعة = max(قياس متعدد التدفقات، ذروة المعدّل الحي الملاحَظ)،
 *    والدرجة = السعة × تفضيل ÷ (1 + اتصالات نشطة) × (1 − نصف الاستغلال الحالي).
 * 4) ثبات الوجهة (affinity) 45 ثانية لنفس المضيف مع تدفّق للشبكات الأخرى عند التحميلات المتعددة.
 * 5) فتح الاتصال بسباق (happy eyeballs) عبر كل الشبكات: الأفضل أولاً ثم البدائل بفاصل 250ms.
 * 6) QUIC: حجب UDP/443 لتطبيقات المستخدم فيعود كروم/يوتيوب إلى TCP المشمول بالدمج.
 * 7) حارس استقرار، وطلب شبكة كل شريحة (TelephonyNetworkSpecifier) حتى لا يسقطها أندرويد.
 * 8) مع VPN: مرور النفق (‎-o tun+‎ ومقابس protect) لا يدخل الموزّع أبداً فيبقى داخل VPN؛
 *    والدمج لا يتوقف مع VPN خارجي ويعمل لما يخرج خارجه فقط (تطبيقات مستثناة/نفق مقسّم).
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
        private const val STALL_MS = 3_500L          // صمت اتصالات الشبكة قبل الشك بها
        private const val PROBE_TIMEOUT_MS = 1_500
        private const val HEALTHY_RECHECK_MS = 6_000L
        private const val RECOVER_EVERY_MS = 1_500L
        private const val DOWN_BASE_MS = 20_000L     // بعدها تُجرَّب الشبكة من جديد ولو لم ينجح الفحص
        private const val DOWN_MAX_MS = 180_000L
        private const val PIN_SPILL = 4            // بعد هذا العدد من الاتصالات لنفس المضيف يبدأ التدفّق
        private const val CAP_REPROBE_MS = 20 * 60_000L      // شبكة الجوال: توفيراً للباقة
        private const val WIFI_REPROBE_MS = 5 * 60_000L      // الواي فاي: أخف تكلفة فيُقاس أكثر
        private const val FORCE_REPROBE_MS = 30 * 60_000L    // حتى مع الانشغال

        /** مصادر الأنفاق النشطة (wg/ovpn/xray) — الدمج يستسلم لأي مصدر حيّ فوراً. */
        private val sources: MutableSet<String> =
            java.util.Collections.synchronizedSet(mutableSetOf<String>())
        /** CIDRs نفق WireGuard المقسّم المعلن عند الاتصال (فارغة = نفق كامل أو غير معروف). */
        @Volatile private var wgSplit: List<String> = emptyList()
        /** نسخة المحرك الجارية — لاستقبال التنسيق اللحظي من محرّكات الأنفاق. */
        @Volatile private var inst: BondEngine? = null

        /**
         * تنسيق لحظي بين محرّكات الأنفاق والدمج.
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

        /** تفعيل/تعطيل مشاركة شبكة معيّنة (واي فاي أو إحدى الشريحتين) في الدمج. */
        fun setLinkEnabled(ctx: Context, label: String, on: Boolean) {
            ctx.applicationContext.getSharedPreferences("wgauto_bond", Context.MODE_PRIVATE)
                .edit().putBoolean("off_$label", !on).apply()
            val i = inst ?: return
            i.scope.launch {
                try {
                    i.refreshLinks()
                    i.publishLinks()
                } catch (e: Exception) {}
            }
        }

        /** إعادة قياس السرعة الفعلية لكل الشبكات الآن (يستهلك بضعة ميغابايت من كل شبكة). */
        fun remeasureNow() {
            val i = inst ?: return
            i.forceProbe = true
            i.scope.launch {
                try { i.measureLinks() } catch (e: Exception) {}
            }
        }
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
    private var rateJob: Job? = null
    @Volatile private var ctProc: Process? = null
    /** أقرب وقت مسموح فيه بإعادة تشغيل مراقب conntrack (كل تشغيل = عملية su جديدة = إشعار روت). */
    @Volatile private var ctNextRespawn = 0L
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
    /** يمنع تداخل جولتي قياس (الحلقة الدورية + زر القياس اليدوي). */
    private val measureLock = Mutex()
    @Volatile private var forceProbe = false

    // ---------- الواجهات ومقاييسها ----------
    private data class Link(
        val label: String,
        val net: Network,
        val iface: String,
        val title: String,
        val roaming: Boolean
    )

    /** شريحة جوال لها طلب شبكة مستقل (TelephonyNetworkSpecifier). */
    private class Sim(val subId: Int, val slot: Int, val name: String) {
        @Volatile var net: Network? = null
        @Volatile var cb: ConnectivityManager.NetworkCallback? = null
    }
    private val sims = ConcurrentHashMap<Int, Sim>()

    /** كل الشبكات المكتشفة (بما فيها المعطّلة من المستخدم). */
    @Volatile private var allLinks: List<Link> = emptyList()
    /** الشبكات المشاركة فعلاً في الدمج. */
    @Volatile private var links: List<Link> = emptyList()
    @Volatile private var wifiBias = 1.0

    private val activeBy = ConcurrentHashMap<String, AtomicInteger>()
    private val connsBy = ConcurrentHashMap<String, AtomicLong>()
    /** عدّاد حجم حي لكل شبكة (يُغذّي مقياس السرعة الحية). */
    private val linkBytes = ConcurrentHashMap<String, AtomicLong>()
    private val liveMbps = ConcurrentHashMap<String, Double>()
    private val peakMbps = ConcurrentHashMap<String, Double>()
    /** آخر قياس سعة مباشر (متعدد التدفقات). */
    private val capMbps = ConcurrentHashMap<String, Double>()
    private val rttMs = ConcurrentHashMap<String, Int>()
    private val penaltyUntil = ConcurrentHashMap<String, Long>()
    private val failStreak = ConcurrentHashMap<String, AtomicInteger>()
    private val probedNet = ConcurrentHashMap<String, Network>()
    private val lastCapProbe = ConcurrentHashMap<String, Long>()

    // ---------- التحويل الفوري عند سقوط شبكة (failover) ----------
    /** شبكة اعتُبرت ميتة: لا اتصالات جديدة عليها، وكل اتصالاتها الجارية أُغلقت لتعيد التطبيقات المحاولة على غيرها. */
    private class Down(val since: Long, val net: Network, val expiresAt: Long)
    private val linkDown = ConcurrentHashMap<String, Down>()
    private val downStreak = ConcurrentHashMap<String, Int>()
    private val probing = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val nextProbeAt = ConcurrentHashMap<String, Long>()
    private val nextRecoverAt = ConcurrentHashMap<String, Long>()
    private var watchJob: Job? = null
    private var physCb: ConnectivityManager.NetworkCallback? = null

    /** اتصال حيّ داخل الموزّع — نسجّله لنعرف أيّها صامت ونقطعه فور موت شبكته. */
    private class Flow(
        val link: Link, val client: Socket, val up: Upstream,
        val host: String, val port: Int
    ) {
        val startNs = System.nanoTime()
        @Volatile var lastRx = startNs
        fun kill() {
            try { client.setSoLinger(true, 0) } catch (e: Exception) {}   // RST: التطبيق يعيد المحاولة فوراً
            try { client.close() } catch (e: Exception) {}
            try { up.close() } catch (e: Exception) {}
        }
    }
    private val flows: MutableSet<Flow> = java.util.Collections.newSetFromMap(ConcurrentHashMap<Flow, Boolean>())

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
                // صلاحية قراءة الشرائح (تُمنح بالروت بلا نافذة) لاكتشاف الشريحة الثانية
                grantPhoneState()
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
                // 5) إبقاء شبكات الجوال (كل الشرائح) حيّة + القياس والحارس
                requestCell()
                syncSims()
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
                            live && externalVpnActive() -> "▶ الدمج يعمل — VPN نشط (مروره داخل النفق)"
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
                    "🔗 ▶ الدمج يعمل: جدولة بالسرعة الحقيقية لاتصالات TCP بين كل الشبكات المتاحة" +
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
     * إعادة محاولة تلقائية تصاعدية (30 ثوانٍ ← 5 دقائق كحد أقصى) ما دام مفتاح الدمج مفعّلاً.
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
        try { rateJob?.cancel() } catch (e: Exception) {}
        try { watchJob?.cancel() } catch (e: Exception) {}
        physCb?.let { try { cm.unregisterNetworkCallback(it) } catch (e: Exception) {} }
        physCb = null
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
        allLinks = emptyList()
        lastDump = ""
        pins.clear()
        activeBy.clear()
        connsBy.clear()
        linkBytes.clear()
        liveMbps.clear()
        peakMbps.clear()
        penaltyUntil.clear()
        failStreak.clear()
        probedNet.clear()
        lastCapProbe.clear()
        for (f in flows.toList()) f.kill()
        flows.clear()
        linkDown.clear()
        downStreak.clear()
        probing.clear()
        nextProbeAt.clear()
        nextRecoverAt.clear()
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
            // مرور VPN (أي نفق tun+) يبقى داخل النفق ولا يمرّ عبر الموزّع
            "iptables -t nat -A $CHAIN -o tun+ -j RETURN",
            // المقابس المحميّة من VPN (VpnService.protect) تخرج كما هي — أهمها مقبس النفق نفسه
            "iptables -t nat -A $CHAIN -m mark --mark 0x20000/0x20000 -j RETURN",
            "iptables -t nat -A $CHAIN -m mark --mark 0x40000000/0x40000000 -j RETURN",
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
            "iptables -t filter -A $QCHAIN -o tun+ -j RETURN",
            "iptables -t filter -A $QCHAIN -m mark --mark 0x20000/0x20000 -j RETURN",
            "iptables -t filter -A $QCHAIN -m mark --mark 0x40000000/0x40000000 -j RETURN",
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
     * الوجهة الأصلية لاتصال مُحوَّل. صيغة سطر nf_conntrack:
     *   ... src=<الجهاز> dst=<الوجهة> sport=<منفذ العميل> dport=<منفذ الوجهة>
     *       src=127.0.0.1 dst=<الجهاز> sport=PORT dport=<منفذ العميل>
     * نطابق ثلاث مراتب: صارمة → IP المصدر → المنفذ فقط. أسطر TIME_WAIT تُتجاهل.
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
                    it.copy(droppedConns = it.droppedConns + 1, lastEvent = "✗ فشل الاتصال على كل الشبكات")
                }
                app.engine.log("🔗 ✗ فشل الاتصال عبر كل الشبكات إلى $host:$port")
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
            connsBy.getOrPut(link.label) { AtomicLong(0) }.incrementAndGet()

            state.update { it.copy(activeConns = it.activeConns + 1) }
            handedOff = true
            relay(client, won, pinned, host, port)
        } catch (e: Exception) {
            // إلغاء أو خطأ: أغلق ما فُتح
        } finally {
            if (!handedOff) client.closeQuietly()
        }
    }

    // ====================== الجدولة وفتح الاتصال ======================

    private fun penalized(label: String): Boolean =
        (penaltyUntil[label] ?: 0L) > System.currentTimeMillis()

    /** تفضيل المستخدم للواي فاي (الباقة الأكبر/الأرخص). باقي الشبكات = 1. */
    private fun biasOf(label: String): Double =
        if (label.startsWith("wifi")) wifiBias else 1.0

    /**
     * السعة الفعلية المقدّرة (Mbps): أعلى من القياس المباشر الأخير ومن ذروة المعدّل الحي الملاحَظ.
     * الذروة الحية حدّ أدنى مضمون (لا يمكن أن تتجاوز الشبكة سعتها)، والقياس المباشر يملأ الفراغ وقت الخمول.
     */
    private fun capOf(label: String): Double {
        val probe = capMbps[label] ?: 10.0
        val pk = peakMbps[label] ?: 0.0
        return if (pk > probe) pk else probe
    }

    /**
     * الدرجة = السعة × التفضيل × (1 − نصف الاستغلال الحي) ÷ (1 + اتصالات نشطة) ÷ (1 + كمون/1000)
     * مع ضوضاء ±8% لكسر التعادل. الكمون عامل ثانوي خفيف؛ السرعة هي الأساس.
     */
    private fun score(l: Link): Double {
        val cap = capOf(l.label)
        val act = activeBy[l.label]?.get() ?: 0
        val rtt = (rttMs[l.label] ?: -1).let { if (it > 0) it else 300 }
        val util = ((liveMbps[l.label] ?: 0.0) / cap).coerceIn(0.0, 1.0)
        var s = cap * biasOf(l.label) * (1.0 - 0.5 * util) / (1.0 + act) / (1.0 + rtt / 1000.0)
        if (penalized(l.label)) s *= 0.05
        return s * (0.92 + 0.16 * rnd.nextDouble())
    }

    private fun isDown(label: String): Boolean = linkDown.containsKey(label)

    private fun rankedLinks(): List<Link> {
        val all = links
        // الشبكات الميتة تُستبعد كلياً؛ لو ماتت كلها نجرّب الكل (قد تكون إنذاراً كاذباً)
        val l = all.filter { !isDown(it.label) }.ifEmpty { all }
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
        downStreak.remove(label)
    }

    private fun noteFail(label: String) {
        val c = failStreak.getOrPut(label) { AtomicInteger(0) }
        if (c.incrementAndGet() >= 3) {
            c.set(0)
            penaltyUntil[label] = System.currentTimeMillis() + 15_000L
            app.engine.log("🔗 ⚠ تعثّر متكرر على $label — خفض أولويتها 15 ثانية")
            checkLinkAsync(label, emptyList())
        }
    }

    /**
     * سباق اتصال عبر N شبكات: الأفضل درجة يبدأ فوراً، والتالي يبدأ بعد 250ms أو فور فشل السابق،
     * وأول ناجح يفوز (ويُغلق الخاسر).
     *
     * داخل كل مسار: قناة مُشفَّرة إلى مُرحّل كلود فلاير أولاً (إن كانت مفعّلة) ثم اتصال
     * مباشر كاحتياط على نفس الشبكة.
     */
    private suspend fun connectBest(host: String, port: Int, order: List<Link>): Upstream? {
        if (order.isEmpty()) return null
        val useRelay = relayEnabled() && !externalVpnActive()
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
    private fun relay(client: Socket, up: Upstream, pin: Pin?, host: String, port: Int) {
        val remaining = AtomicInteger(2)
        val up1 = AtomicLong(0)   // عميل ← وجهة
        val down = AtomicLong(0)  // وجهة ← عميل
        val link = up.link
        // عدّاد الشبكة الحي: يُغذّي مقياس السرعة الحقيقية فيرى الاتصالات الجارية لا المنتهية فقط
        val meter = linkBytes.getOrPut(link.label) { AtomicLong(0) }
        val flow = Flow(link, client, up, host, port)
        flows.add(flow)

        fun finish() {
            if (remaining.decrementAndGet() != 0) return
            flows.remove(flow)
            client.closeQuietly()
            try { up.close() } catch (e: Exception) {}
            pin?.active?.decrementAndGet()
            activeBy[link.label]?.decrementAndGet()
            state.update { it.copy(activeConns = (it.activeConns - 1).coerceAtLeast(0)) }
        }

        thread(name = "bond-up", isDaemon = true) {
            pump(client.getInputStream(), up.output, up.onWriteEof, up1, meter, null)
            finish()
        }
        thread(name = "bond-down", isDaemon = true) {
            pump(
                up.input, client.getOutputStream(),
                { try { client.shutdownOutput() } catch (e: Exception) {} },
                down, meter, flow
            )
            finish()
        }
    }

    private fun pump(
        input: InputStream, output: OutputStream, onEof: () -> Unit,
        counter: AtomicLong, meter: AtomicLong, rxFlow: Flow?
    ) {
        val buf = ByteArray(32768)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                counter.addAndGet(n.toLong())
                meter.addAndGet(n.toLong())
                if (rxFlow != null) rxFlow.lastRx = System.nanoTime()
            }
            try { output.flush() } catch (e: Exception) {}
            try { onEof() } catch (e: Exception) {}
        } catch (e: Exception) {
            // خطأ/RST: أغلق الطرفين لينتهي الخيط الآخر بدل أن يعلق
            try { input.close() } catch (e2: Exception) {}
            try { output.close() } catch (e2: Exception) {}
        }
    }

    // ====================== الواجهات (واي فاي + كل شريحة) ======================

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
        for (s in sims.values) {
            val c = s.cb ?: continue
            try { cm.unregisterNetworkCallback(c) } catch (e: Exception) {}
        }
        sims.clear()
        val cb = cellCb ?: return
        try { cm.unregisterNetworkCallback(cb) } catch (e: Exception) {}
        cellCb = null
        cellHeld = false
    }

    /** منح READ_PHONE_STATE بالروت (بلا نافذة) ليستطيع التطبيق معرفة الشريحتين النشطتين. */
    private fun grantPhoneState() {
        try {
            if (ctx.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                RootTools.su("pm grant ${ctx.packageName} android.permission.READ_PHONE_STATE")
            }
        } catch (e: Exception) {
        }
    }

    /**
     * لكل شريحة نشطة طلب شبكة مستقل عبر TelephonyNetworkSpecifier؛ هكذا تحصل على كائن Network
     * خاص بها (ولو لم تكن شريحة البيانات الافتراضية) فيمكن ربط الاتصالات بها عبر bindSocket.
     * يتطلب الجهاز دعم بيانات الشريحتين معاً — وإلا لن يصل رد الشريحة الثانية فتُتجاهل بهدوء.
     */
    private fun syncSims() {
        if (Build.VERSION.SDK_INT < 29) return
        val subs: List<SubscriptionInfo> = try {
            val sm = ctx.getSystemService(SubscriptionManager::class.java)
            sm?.activeSubscriptionInfoList ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val ids = subs.map { it.subscriptionId }.toSet()
        for ((id, s) in sims.entries.toList()) {
            if (id in ids) continue
            val c = s.cb
            if (c != null) {
                try { cm.unregisterNetworkCallback(c) } catch (e: Exception) {}
            }
            sims.remove(id)
        }
        for (si in subs) {
            val id = si.subscriptionId
            if (sims.containsKey(id)) continue
            val sim = Sim(id, si.simSlotIndex, (si.carrierName ?: "").toString())
            try {
                val spec = if (Build.VERSION.SDK_INT >= 31) {
                    TelephonyNetworkSpecifier.Builder().setSubscriptionId(id).build()
                } else {
                    val ctor = TelephonyNetworkSpecifier::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
                    ctor.isAccessible = true
                    ctor.newInstance(id) as TelephonyNetworkSpecifier
                }
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(spec)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        sim.net = network
                    }

                    override fun onLost(network: Network) {
                        if (sim.net == network) sim.net = null
                        killFlowsOnNet(network, "فُقدت شبكة SIM")
                    }
                }
                cm.requestNetwork(req, cb)
                sim.cb = cb
                sims[id] = sim
                app.engine.log("🔗 📡 طلب شبكة SIM${sim.slot + 1} ${sim.name}")
            } catch (e: Exception) {
                app.engine.log("🔗 ⚠ تعذّر طلب شبكة SIM${sim.slot + 1}: ${e.message}")
            }
        }
    }

    private fun refreshLinks() {
        val out = ArrayList<Link>(4)
        try {
            val seen = HashSet<Network>()
            var wifiN = 0
            var cellN = 0
            for (i in NetUtil.all(cm)) {
                if (i.isVpn || i.iface.isBlank()) continue
                val caps = cm.getNetworkCapabilities(i.network) ?: continue
                if (!seen.add(i.network)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    wifiN++
                    out += Link(
                        if (wifiN == 1) "wifi" else "wifi$wifiN",
                        i.network, i.iface,
                        if (wifiN == 1) "واي فاي" else "واي فاي $wifiN",
                        false
                    )
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    val sim = sims.values.firstOrNull { it.net == i.network }
                    val roam = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
                    val label: String
                    val title: String
                    if (sim != null) {
                        label = "sim${sim.slot + 1}"
                        title = "SIM${sim.slot + 1}" + (if (sim.name.isNotBlank()) " ${sim.name}" else "")
                    } else {
                        cellN++
                        label = if (cellN == 1) "cell" else "cell$cellN"
                        title = if (cellN == 1) "بيانات الجوال" else "بيانات الجوال $cellN"
                    }
                    if (out.any { it.label == label }) continue
                    out += Link(label, i.network, i.iface, title + (if (roam) " 🌍" else ""), roam)
                }
            }
        } catch (e: Exception) {
        }
        out.sortBy { (if (it.label.startsWith("wifi")) "0" else "1") + it.label }
        try {
            wifiBias = prefs.getFloat("wifiBias", 1.0f).toDouble().coerceIn(0.25, 4.0)
        } catch (e: Exception) {
            wifiBias = 1.0
        }
        allLinks = out
        links = out.filter { !prefs.getBoolean("off_${it.label}", false) }
        // شبكة اختفت أو عادت بكائن Network جديد = فرصة جديدة (لا نحمّلها حكم الشبكة القديمة)
        for ((k, d) in linkDown.entries.toList()) {
            val cur = out.firstOrNull { it.label == k }
            if (cur == null || cur.net != d.net) linkDown.remove(k)
        }
    }

    private fun round1(x: Double): Double = Math.round(x * 10.0) / 10.0

    /** يبني إحصاءات كل الشبكات (السرعة المقدّرة، الحمل الحي، الحصة…) ويدفعها إلى الواجهة. */
    private fun publishLinks() {
        val all = allLinks
        val en = links
        val weights = HashMap<String, Double>()
        for (l in en) {
            val down = (rttMs[l.label] ?: 0) < 0 || isDown(l.label)
            weights[l.label] = if (down) 0.0 else capOf(l.label) * biasOf(l.label)
        }
        val tot = weights.values.sum()
        val stats = all.map { l ->
            val on = en.any { it.label == l.label }
            LinkStat(
                label = l.label,
                title = l.title,
                iface = l.iface,
                wifi = l.label.startsWith("wifi"),
                enabled = on,
                roaming = l.roaming,
                rttMs = rttMs[l.label] ?: -1,
                capMbps = round1(capOf(l.label)),
                liveMbps = round1(liveMbps[l.label] ?: 0.0),
                sharePct = if (on && tot > 0.0) Math.round((weights[l.label] ?: 0.0) * 100.0 / tot).toInt() else 0,
                active = activeBy[l.label]?.get() ?: 0,
                conns = connsBy[l.label]?.get() ?: 0L,
                bytes = linkBytes[l.label]?.get() ?: 0L,
                down = isDown(l.label)
            )
        }
        val wifiStats = stats.filter { it.wifi }
        val cellStats = stats.filter { !it.wifi }
        state.update {
            it.copy(
                links = stats,
                wifiIface = wifiStats.firstOrNull()?.iface ?: "",
                cellIface = cellStats.firstOrNull()?.iface ?: "",
                wifiRttMs = wifiStats.firstOrNull { s -> s.enabled }?.rttMs ?: -1,
                cellRttMs = cellStats.firstOrNull { s -> s.enabled }?.rttMs ?: -1,
                wifiWeightPct = wifiStats.sumOf { s -> s.sharePct },
                wifiMbps = wifiStats.sumOf { s -> if (s.enabled) s.capMbps else 0.0 },
                cellMbps = cellStats.sumOf { s -> if (s.enabled) s.capMbps else 0.0 },
                connsWifi = wifiStats.sumOf { s -> s.conns },
                connsCell = cellStats.sumOf { s -> s.conns },
                bytesWifi = wifiStats.sumOf { s -> s.bytes },
                bytesCell = cellStats.sumOf { s -> s.bytes }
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

    /**
     * قياس سرعة حقيقي متعدد التدفقات: 3 تحميلات متوازية، يُهمَل أول 0.4 ثانية (بدء TCP البطيء)
     * ثم يُحسب المعدّل المجمّع. تدفق واحد يظلم الشبكات عالية الكمون (كالتجوال)، وهذا لا يفعل.
     * التكلفة القصوى: ~9MB على الواي فاي و~4.5MB على الجوال، ولا تتكرر إلا عند تغيّر الشبكة أو الخمول.
     */
    private fun probeMbps(net: Network, wifi: Boolean): Double? {
        val perStream = if (wifi) 3_000_000 else 1_500_000
        val t0 = System.nanoTime()
        val warm = 400_000_000L
        val deadline = t0 + 3_800_000_000L
        val counted = AtomicLong(0)
        val everything = AtomicLong(0)
        val lastRead = AtomicLong(t0)
        val ths = (0 until 3).map { idx ->
            thread(name = "bond-speed-$idx", isDaemon = true) {
                var c: HttpURLConnection? = null
                try {
                    val url = URL("https://speed.cloudflare.com/__down?bytes=$perStream")
                    c = net.openConnection(url) as HttpURLConnection
                    c.connectTimeout = 3000
                    c.readTimeout = 3000
                    c.inputStream.use { ins ->
                        val buf = ByteArray(32768)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            val now = System.nanoTime()
                            everything.addAndGet(n.toLong())
                            if (now - t0 >= warm) counted.addAndGet(n.toLong())
                            lastRead.updateAndGet { cur -> if (now > cur) now else cur }
                            if (now >= deadline) break
                        }
                    }
                } catch (e: Exception) {
                } finally {
                    try { c?.disconnect() } catch (e: Exception) {}
                }
            }
        }
        for (t in ths) {
            try { t.join(6000) } catch (e: Exception) {}
        }
        val endNs = lastRead.get()
        val winNs = endNs - (t0 + warm)
        val cnt = counted.get()
        if (cnt >= 80_000 && winNs >= 200_000_000L) {
            return cnt * 8.0 / (winNs / 1e9) / 1e6
        }
        val all = everything.get()
        val totNs = endNs - t0
        if (all >= 100_000 && totNs > 0) {
            return all * 8.0 / (totNs / 1e9) / 1e6
        }
        return null
    }

    private suspend fun measureLinks() {
        measureLock.withLock {
            // VPN خارجي: لا نُرسل أي قياس عبر الشبكات الفيزيائية (كان سيخرج خارج النفق)
            if (externalVpnActive()) return@withLock
            refreshLinks()
            val cur = links
            val curLabels = cur.map { it.label }.toSet()
            for (k in rttMs.keys.toList()) {
                if (k !in curLabels) rttMs.remove(k)
            }
            for (l in cur) rttMs[l.label] = probe(l.net)

            val nowMs = System.currentTimeMillis()
            val force = forceProbe
            forceProbe = false
            for (l in cur) {
                if ((rttMs[l.label] ?: -1) < 0) continue
                val wifi = l.label.startsWith("wifi")
                val changed = probedNet[l.label] != l.net || force
                val age = nowMs - (lastCapProbe[l.label] ?: 0L)
                val idle = state.value.activeConns == 0
                val staleIdle = idle && age > (if (wifi) WIFI_REPROBE_MS else CAP_REPROBE_MS)
                val staleForce = age > FORCE_REPROBE_MS
                if (changed || staleIdle || staleForce) {
                    val m = probeMbps(l.net, wifi)
                    probedNet[l.label] = l.net
                    lastCapProbe[l.label] = System.currentTimeMillis()
                    if (m != null) {
                        capMbps[l.label] = m.coerceAtLeast(0.5)
                        app.engine.log("🔗 سرعة ${l.label}: ${"%.1f".format(java.util.Locale.US, m)} Mbps")
                    } else if (capMbps[l.label] == null) {
                        capMbps[l.label] = 8.0
                    }
                }
            }
            publishLinks()
        }
    }

    // ====================== التحويل الفوري عند سقوط شبكة ======================


    /** إغلاق كل الاتصالات الجارية على شبكة بعينها — التطبيق يستقبل RST ويعيد المحاولة عبر شبكة حيّة. */
    private fun killFlowsOnNet(net: Network, why: String) {
        var n = 0
        for (f in flows.toList()) if (f.link.net == net) { f.kill(); n++ }
        if (n > 0) app.engine.log("🔗 ✂ $why — أُغلق $n اتصال ليعيد التطبيق المحاولة على شبكة عاملة")
    }

    private fun markDown(l: Link, why: String) {
        val now = System.currentTimeMillis()
        val streak = (downStreak[l.label] ?: 0) + 1
        val ttl = (DOWN_BASE_MS shl (streak - 1).coerceAtMost(4)).coerceAtMost(DOWN_MAX_MS)
        if (linkDown.putIfAbsent(l.label, Down(now, l.net, now + ttl)) != null) return
        downStreak[l.label] = streak
        var n = 0
        for (f in flows.toList()) if (f.link.label == l.label) { f.kill(); n++ }
        app.engine.log("🔗 ⛔ ${l.title} توقفت ($why) — الاتصالات الجديدة تذهب لبقية الشبكات" +
            (if (n > 0) " • أُغلق $n اتصال معلّق فيعيد التطبيق المحاولة فوراً" else ""))
        state.update { it.copy(lastEvent = "⛔ ${l.title} توقفت — التحويل لبقية الشبكات") }
        // نبلغ أندرويد أن الشبكة سيئة ليسرّع تحويل الشبكة الافتراضية (DNS وتطبيقات النظام)
        reportBad(l.net)
        publishLinks()
    }

    @Suppress("DEPRECATION")
    private fun reportBad(net: Network) {
        try { cm.reportNetworkConnectivity(net, false) } catch (e: Exception) {}
    }

    private fun markUp(l: Link, why: String) {
        if (linkDown.remove(l.label) == null) return
        downStreak.remove(l.label)
        penaltyUntil.remove(l.label)
        failStreak[l.label]?.set(0)
        app.engine.log("🔗 ✅ ${l.title} عادت ($why)")
        publishLinks()
    }

    /** هل تمر بيانات فعلاً عبر هذه الشبكة؟ اتصال TCP متوازٍ إلى وجهات الاتصالات الصامتة + 1.1.1.1 + 8.8.8.8. */
    private suspend fun linkAlive(net: Network, extra: List<Pair<String, Int>>): Boolean {
        val targets = (extra + listOf("1.1.1.1" to 443, "8.8.8.8" to 443)).distinct().take(5)
        val ok = CompletableDeferred<Boolean>()
        val left = AtomicInteger(targets.size)
        for ((h, p) in targets) {
            scope.launch(Dispatchers.IO) {
                val s = Socket()
                var good = false
                try {
                    net.bindSocket(s)
                    s.connect(InetSocketAddress(h, p), PROBE_TIMEOUT_MS)
                    good = true
                } catch (e: Exception) {
                } finally {
                    s.closeQuietly()
                }
                if (good) ok.complete(true) else if (left.decrementAndGet() == 0) ok.complete(false)
            }
        }
        return ok.await()
    }

    /** فحص مؤكَّد (محاولتان) ثم الحكم: ميتة → markDown، سليمة → تأجيل الفحص التالي. */
    private fun checkLinkAsync(label: String, extra: List<Pair<String, Int>>) {
        val l = links.firstOrNull { it.label == label } ?: return
        if (isDown(label) || !probing.add("c$label")) return
        scope.launch {
            try {
                var alive = linkAlive(l.net, extra)
                if (!alive) {
                    delay(400)
                    alive = linkAlive(l.net, extra)
                }
                if (alive) nextProbeAt[label] = System.currentTimeMillis() + HEALTHY_RECHECK_MS
                else markDown(l, "لا تمرّر بيانات")
            } catch (e: Exception) {
            } finally {
                probing.remove("c$label")
            }
        }
    }

    /** أحداث أندرويد الفورية: سقوط الشبكة (واي فاي انقطع/ابتعد) أو ظهور شبكة جديدة. */
    private fun registerPhysicalCallback() {
        if (physCb != null) return
        try {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    scope.launch {
                        killFlowsOnNet(network, "سقطت شبكة")
                        refreshLinks()
                        publishLinks()
                    }
                }

                override fun onAvailable(network: Network) {
                    scope.launch { refreshLinks(); publishLinks() }
                }
            }
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                cb
            )
            physCb = cb
        } catch (e: Exception) {
            app.engine.log("🔗 ⚠ تعذّر تسجيل مراقب سقوط الشبكات: ${e.message}")
        }
    }

    /**
     * حارس كل ثانية:
     *  - شبكة لها اتصالات حيّة ولم يصل منها بايت ≥ 3.5 ثانية → فحص مؤكَّد؛ فإن ماتت أُغلقت اتصالاتها.
     *  - شبكة ميتة → فحص استرجاع كل 1.5 ثانية، وتُجرَّب من جديد بعد مهلة متصاعدة ولو لم ينجح الفحص.
     */
    private suspend fun watchLoop() {
        while (currentCoroutineContext().isActive) {
            delay(1000)
            try {
                if (externalVpnActive()) continue    // لا فحوص خارج نفق VPN خارجي
                val nowMs = System.currentTimeMillis()
                val nowNs = System.nanoTime()
                for (l in links) {
                    val label = l.label
                    val d = linkDown[label]
                    if (d != null) {
                        if (nowMs >= d.expiresAt) { markUp(l, "إعادة تجربة"); continue }
                        if (nowMs >= (nextRecoverAt[label] ?: 0L) && probing.add("r$label")) {
                            nextRecoverAt[label] = nowMs + RECOVER_EVERY_MS
                            scope.launch {
                                try {
                                    if (linkAlive(l.net, emptyList())) markUp(l, "عادت تمرّر بيانات")
                                } catch (e: Exception) {
                                } finally {
                                    probing.remove("r$label")
                                }
                            }
                        }
                        continue
                    }
                    val mine = flows.filter { it.link.label == label }
                    if (mine.isEmpty()) continue
                    val lastAct = mine.maxOf { maxOf(it.lastRx, it.startNs) }
                    val silentMs = (nowNs - lastAct) / 1_000_000
                    if (silentMs >= STALL_MS && nowMs >= (nextProbeAt[label] ?: 0L)) {
                        val dests = mine.sortedBy { it.lastRx }.map { it.host to it.port }.distinct().take(2)
                        checkLinkAsync(label, dests)
                    }
                }
            } catch (e: Exception) {
            }
        }
    }

    // ====================== الحلقات الدورية ======================

    private fun startLoops() {
        registerPhysicalCallback()
        watchJob = scope.launch { watchLoop() }
        supervisorJob = scope.launch {
            var tick = 0
            while (isActive) {
                delay(2000)
                tick++
                try {
                    tickPolicy(tick)
                    // إعادة اكتشاف الشرائح كل 30 ثانية (إدخال/إزالة شريحة) — فقط والدمج فعّال
                    if (tick % 15 == 3 && hookApplied) syncSims()
                    // مراقب conntrack مات → أعد تشغيله
                    if (ctProc?.isAlive == false && System.currentTimeMillis() >= ctNextRespawn) {
                        // مهلة 60 ثانية بين المحاولات: لو ظلّ يموت فور تشغيله لا يغرق الشاشة بإشعارات الروت
                        ctNextRespawn = System.currentTimeMillis() + 60_000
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
                    if (!externalVpnActive()) measureLinks()
                } catch (e: Exception) {
                }
                // أثناء النفق الداخلي: قياس أهدأ (60s) لتوفير البطارية
                delay(if (tunnelPolicy() == null) 20_000L else 60_000L)
            }
        }
        // مقياس السرعة الحية: يقيس المعدّل الفعلي لكل شبكة كل ثانية من عدّادات التمرير
        rateJob = scope.launch {
            val last = HashMap<String, Long>()
            var lastT = System.nanoTime()
            var n = 0
            while (isActive) {
                delay(1000)
                val now = System.nanoTime()
                val dt = ((now - lastT) / 1e9).coerceAtLeast(0.2)
                lastT = now
                for ((label, ctr) in linkBytes) {
                    val cur = ctr.get()
                    val prev = last[label] ?: cur
                    last[label] = cur
                    val inst = (cur - prev) * 8.0 / dt / 1e6
                    val r = 0.5 * (liveMbps[label] ?: 0.0) + 0.5 * inst
                    liveMbps[label] = r
                    val pk = peakMbps[label] ?: 0.0
                    // الذروة ترتفع فوراً وتتلاشى ببطء (≈ نصف خلال دقيقتين ونصف) فلا تثبت قيمة قديمة
                    peakMbps[label] = if (r >= pk) r else pk * 0.995
                }
                n++
                if (n % 2 == 0) {
                    try { publishLinks() } catch (e: Exception) {}
                }
            }
        }
    }

    /**
     * تطبيق سياسة النفق الحالية (من الحلقة كل ثانيتين + فوراً عند أي تنسيق لحظي):
     *  - نفق كامل → إزالة القواعد فوراً وإيقاف استبقاء شبكات الجوال.
     *  - نفق مقسّم → استمرار الدمج مع استثناء CIDRs النفق من التحويل.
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
                    val hookMissing = RootTools.su("iptables -t nat -C OUTPUT -j $CHAIN").first != 0
                    val tunRuleMissing = RootTools.su("iptables -t nat -S $CHAIN | grep -q -- '-o tun+'").first != 0
                    if (hookMissing || tunRuleMissing) {
                        app.engine.log("🔗 ↻ قاعدة التحويل اختفت — أُعيد تركيبها")
                        val chainOk = RootTools.su(
                            "iptables -t nat -S $CHAIN | grep -q 'REDIRECT --to-ports $PORT' && " +
                                "iptables -t nat -S $CHAIN | grep -q -- '-o tun+'"
                        ).first == 0
                        if (!chainOk) {
                            applyRules(uid, appliedSplit ?: emptyList())
                            quicReady = try { applyQuicRules(uid, appliedSplit ?: emptyList()) } catch (e: Exception) { false }
                        }
                        insertHook()
                    }
                }
                // VPN خارجي: لا نوقف الدمج — قاعدة ‎-o tun+ تُبقي مرور VPN داخل النفق،
                // والدمج يخدم فقط ما يخرج خارجه (تطبيقات مستثناة من VPN أو نفق مقسّم)
                val extVpn = externalVpnActive()
                val vpnNote = "🔒 VPN نشط — مروره داخل النفق، والدمج لما يخرج خارجه"
                if (extVpn && state.value.lastEvent != vpnNote) {
                    state.update { it.copy(lastEvent = vpnNote) }
                } else if (!extVpn && state.value.lastEvent.startsWith("🔒 VPN")) {
                    state.update { it.copy(lastEvent = "▶ الدمج يعمل") }
                }
                if (cellCb == null && tick % 15 == 0) {
                    requestCell()
                    syncSims()
                }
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
                if (hookApplied && cellCb == null) {
                    requestCell()
                    syncSims()
                }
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
            val extVpn = externalVpnActive()
            if ((policy != null && policy.isEmpty()) || extVpn) {
                // نفق كامل أو VPN خارجي: أغلق أي قناة قائمة فعلاً — تركها مفتوحة يعني
                // خروج اتصال عبر الشبكة الفيزيائية (bindSocket) خارج النفق.
                // ensureChannel يعيد فتحها لاحقاً.
                if (cf.anyHealthy() || cf.streamCount() > 0) cf.closeAll()
                state.update {
                    it.copy(
                        cfReady = false, cfStreams = 0,
                        cfMsg = if (extVpn) "⏸ موقوف — VPN نشط (لا اتصال خارج النفق)" else "⏸ موقوف — نفق كامل"
                    )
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

    /** هل هناك VPN خارجي نشط (تطبيق آخر)؟ نفقنا الداخلي يُدار عبر sources. */
    private fun externalVpnActive(): Boolean =
        sources.isEmpty() && try {
            NetUtil.all(cm).any { it.isVpn }
        } catch (e: Exception) {
            false
        }

    /**
     * سياسة النفق الداخلي فقط (wg/ovpn/xray):
     *  null = لا نفق داخلي → الدمج يعمل كاملاً.
     *  فارغة = نفق داخلي كامل (0.0.0.0/0) → إيقاف الدمج (كل المرور داخل النفق).
     *  قائمة CIDRs = نفق داخلي مقسّم → يستمر الدمج لبقية الوجهات باستثناء وجهات النفق.
     *
     * VPN الخارجي لا يوقف الدمج: قاعدة iptables ‎-o tun+‎ (ومقابس protect المحميّة)
     * تُبقي مرور VPN داخل النفق، فلا يخرج شيء خارجه، والدمج يخدم الباقي فقط.
     */
    private fun tunnelPolicy(): List<String>? {
        return try {
            if (sources.isNotEmpty()) {
                // نفقنا (wg/ovpn/xray): المقسّم يُعلن عند الاتصال؛ ما دونه نفق كامل (سلوك آمن)
                wgSplit.ifEmpty { app.engine.splitAllowedIPv4() ?: emptyList() }
            } else null
        } catch (e: Exception) {
            emptyList() // عند الشك: أوقف الدمج حفاظاً على النفق
        }
    }
}
