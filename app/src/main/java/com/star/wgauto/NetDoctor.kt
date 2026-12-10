package com.star.wgauto

import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.random.Random

/**
 * أدوات تشخيص دقيقة تكمّل Probes (دون تغيير سلوكه الحالي):
 *
 * 1) DNS صارم: يفحص رمز الرد (RCODE) فلا يُحتسب SERVFAIL/REFUSED نجاحاً، ويكشف اختطاف NXDOMAIN،
 *    ويقيس زمن الحل المخزَّن وغير المخزَّن معاً (ما تراه التطبيقات فعلاً).
 * 2) اختبار الرد الكبير (EDNS0 + DNSSEC): ينجح الصغير ويفشل الكبير = تجزئة UDP/MTU.
 * 3) اكتشاف MTU المسار بلا روت وبلا ICMP: استعلامات DNS مبطَّنة (EDNS padding) بعلم DF؛
 *    الاعتماد على وصول الرد لا على رسائل ICMP التي تحجبها شبكات الجوال غالباً.
 * 4) اختبار ضغط التحميل عبر النفق: يكشف تعثّر الحزم الكبيرة (MTU أعلى من المسار).
 */
object NetDoctor {

    private val benchDomains = listOf(
        "cloudflare.com", "google.com", "wikipedia.org", "amazon.com", "github.com", "microsoft.com"
    )

    class Reply(val ms: Long, val rcode: Int, val answers: Int, val truncated: Boolean, val size: Int)

    // ---------------------------------------------------------------- DNS wire
    private fun buildQuery(
        name: String, qtype: Int = 1, ednsSize: Int = 0, dnssecOk: Boolean = false, padTo: Int = 0
    ): ByteArray {
        val bos = ByteArrayOutputStream()
        val id = Random.nextInt(0, 65535)
        bos.write(id shr 8); bos.write(id and 0xff)
        bos.write(0x01); bos.write(0x00)                  // RD
        bos.write(0); bos.write(1)                        // QDCOUNT
        bos.write(0); bos.write(0)                        // ANCOUNT
        bos.write(0); bos.write(0)                        // NSCOUNT
        bos.write(0); bos.write(if (ednsSize > 0) 1 else 0) // ARCOUNT
        for (label in name.trimEnd('.').split('.')) {
            if (label.isEmpty()) continue
            bos.write(label.length)
            bos.write(label.toByteArray())
        }
        bos.write(0)
        bos.write(qtype shr 8); bos.write(qtype and 0xff)
        bos.write(0); bos.write(1)                        // IN
        if (ednsSize > 0) {
            val base = bos.size()
            var optLen = 0
            if (padTo > 0) {
                val pad = padTo - (base + 11 + 4)
                if (pad >= 0) optLen = 4 + pad
            }
            bos.write(0)                                  // root
            bos.write(0); bos.write(41)                   // OPT
            bos.write(ednsSize shr 8); bos.write(ednsSize and 0xff)
            bos.write(0); bos.write(0)                    // ext-rcode, version
            bos.write(if (dnssecOk) 0x80 else 0); bos.write(0)
            bos.write(optLen shr 8); bos.write(optLen and 0xff)
            if (optLen > 0) {
                val pl = optLen - 4
                bos.write(0); bos.write(12)               // option: padding (RFC 7830)
                bos.write(pl shr 8); bos.write(pl and 0xff)
                repeat(pl) { bos.write(0) }
            }
        }
        return bos.toByteArray()
    }

    /** DF=1: لا تجزئة. إن فشل ضبطه نعيد false فلا نثق بنتيجة الفحص. */
    private fun setDf(s: DatagramSocket): Boolean {
        return try {
            val pfd = ParcelFileDescriptor.fromDatagramSocket(s)
            try {
                // IP_MTU_DISCOVER = 10 ، IP_PMTUDISC_DO = 2 (قيم لينكس)
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_IP, 10, 2)
                try {
                    Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_IPV6, 23, 2)
                } catch (e: Throwable) {
                }
                true
            } finally {
                try { pfd.close() } catch (e: Exception) {}
            }
        } catch (e: Throwable) {
            false
        }
    }

    private fun exchange(
        server: String, q: ByteArray, timeoutMs: Int, network: Network?, df: Boolean = false
    ): Reply? {
        val s = DatagramSocket()
        try {
            network?.bindSocket(s)
            if (df && !setDf(s)) return null
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(server)
            val t0 = System.nanoTime()
            s.send(DatagramPacket(q, q.size, addr, 53))
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            s.receive(pkt)
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (pkt.length < 12 || buf[0] != q[0] || buf[1] != q[1]) return null
            val flags2 = buf[2].toInt() and 0xff
            val rcode = buf[3].toInt() and 0x0f
            val an = ((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff)
            return Reply(ms, rcode, an, (flags2 and 0x02) != 0, pkt.length)
        } catch (e: Exception) {
            return null
        } finally {
            try { s.close() } catch (e: Exception) {}
        }
    }

    // ---------------------------------------------------------------- DNS صارم
    /**
     * قياس UDP/53 بمعايير صارمة:
     *  - اسم حقيقي يجب أن يُحل (NOERROR + جواب) وإلا الخادم مرفوض.
     *  - اسم عشوائي تحت example.com يجب ألا يعيد عنواناً (اختطاف NXDOMAIN) وإلا مرفوض.
     *  - العينات: غير مخزَّنة (أسماء فريدة) + مخزَّنة (اسم مكرر)، ولا يُحتسب إلا NOERROR/NXDOMAIN.
     */
    fun dnsUdpStrict(server: String, network: Network?, attempts: Int = 7): Stat? {
        val ctl = exchange(server, buildQuery("cloudflare.com"), 1500, network)
            ?: exchange(server, buildQuery("cloudflare.com"), 1500, network)
            ?: return null
        if (ctl.rcode != 0 || ctl.answers == 0) return null

        val nx = exchange(
            server, buildQuery("nx${Random.nextInt(100000, 999999)}.example.com"), 1500, network
        )
        if (nx != null && nx.rcode == 0 && nx.answers > 0) return null

        val t = ArrayList<Long>()
        for (i in 0 until attempts) {
            val cached = i % 2 == 1
            val name = if (cached) "cloudflare.com"
            else "w${Random.nextInt(100000, 999999)}.${benchDomains[i % benchDomains.size]}"
            val r = exchange(server, buildQuery(name), 1500, network)
            if (r != null && (r.rcode == 0 || r.rcode == 3)) t.add(r.ms)
        }
        return Probes.stat(t, attempts)
    }

    /** نفس واجهة Probes.dnsMeasure لكن UDP صارم؛ DoT/DoH كما هي. */
    fun dnsMeasure(d: DnsServer, network: Network?, encrypted: Boolean): DnsMeasure {
        val udp = dnsUdpStrict(d.primary, network)
        val useEnc = encrypted && d.dot.isNotEmpty()
        val dot = if (useEnc) Probes.dnsDot(d.primary, d.dot, network) else null
        val doh = if (useEnc) Probes.dnsDoh(d.primary, d.dot, network) else null
        return DnsMeasure(udp, dot, doh)
    }

    /**
     * true = رد كبير (DNSKEY + DNSSEC) وصل؛ false = الصغير يمر والكبير لا (تجزئة UDP/MTU)؛
     * null = غير حاسم (الخادم لا يجيب أصلاً).
     */
    fun dnsLargeOk(server: String, network: Network?): Boolean? {
        val small = exchange(server, buildQuery("cloudflare.com"), 1500, network) ?: return null
        if (small.rcode != 0) return null
        val q = buildQuery("org", 48, 4096, true)
        val big = exchange(server, q, 2000, network) ?: exchange(server, q, 2500, network)
        return big != null
    }

    // ---------------------------------------------------------------- MTU المسار
    private fun passes(server: String, ipSize: Int, network: Network?): Boolean {
        val q = buildQuery("cloudflare.com", 1, 4096, false, ipSize - 28)
        repeat(2) {
            if (exchange(server, q, 600, network, df = true) != null) return true
        }
        return false
    }

    /**
     * أكبر حزمة IP (بالبايت) تصل بلا تجزئة عبر الشبكة المحددة (إلى خادم DNS عام).
     * null = تعذّر القياس (لا رد أساسي أو تعذّر ضبط DF).
     * ملاحظة: يقيس اتجاه الصادر، وهو عنق الزجاجة الشائع (GTP/PPPoE/نفق المشغّل).
     */
    fun pathMtuDns(network: Network?): Int? {
        for (srv in listOf("1.1.1.1", "8.8.8.8")) {
            exchange(srv, buildQuery("cloudflare.com", 1, 1232), 1200, network) ?: continue
            if (passes(srv, 576, network).not()) continue   // DF لا يعمل أو الخادم يرفض المبطَّن
            if (passes(srv, 1500, network)) return 1500
            var lo = 576
            var hi = 1499
            while (hi - lo > 4) {
                val mid = (lo + hi + 1) / 2
                if (passes(srv, mid, network)) lo = mid else hi = mid - 1
            }
            return lo
        }
        return null
    }

    /** WireGuard يضيف 60 بايت (IPv4) أو 80 (IPv6/اسم مضيف احتياطاً) فوق الحزمة. */
    fun tunnelMtuFromPath(pathMtu: Int, endpointHost: String): Int {
        val v4 = Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(endpointHost)
        val overhead = if (v4) 60 else 80
        return (pathMtu - overhead).coerceIn(1000, 1440)
    }

    // ---------------------------------------------------------------- تحميل عبر النفق
    /**
     * true = وصل المحتوى كاملاً؛ false = بدأ الاستلام ثم تعثّر (علامة MTU أكبر من المسار)؛
     * null = غير حاسم (لم يصل أي بايت: ربما الموقع محجوب).
     */
    fun stressDownload(network: Network?, bytes: Int = 120_000, timeoutMs: Int = 5000): Boolean? {
        var c: HttpURLConnection? = null
        var got = 0L
        try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=$bytes")
            c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            c.inputStream.use { ins ->
                val buf = ByteArray(16384)
                while (System.nanoTime() < deadline) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    got += n
                }
            }
        } catch (e: Exception) {
            // نكمل بما وصل
        } finally {
            try { c?.disconnect() } catch (e: Exception) {}
        }
        return when {
            got >= bytes * 0.98 -> true
            got > 0 -> false
            else -> null
        }
    }

    /** سرعة تحميل سريعة (≈500KB) للمقارنة بين المرشحين. null = لم تُقَس. */
    fun quickMbps(network: Network?, bytes: Int = 500_000, maxMs: Long = 2200): Double? {
        var c: HttpURLConnection? = null
        try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=$bytes")
            c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            c.connectTimeout = 3500
            c.readTimeout = 3500
            var total = 0L
            var t0 = 0L
            c.inputStream.use { ins ->
                val buf = ByteArray(16384)
                val first = ins.read(buf)
                if (first < 0) return null
                t0 = System.nanoTime()
                while ((System.nanoTime() - t0) / 1_000_000 < maxMs) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    total += n
                }
            }
            val sec = (System.nanoTime() - t0) / 1e9
            return if (total > 30_000 && sec > 0) total * 8 / sec / 1e6 else null
        } catch (e: Exception) {
            return null
        } finally {
            try { c?.disconnect() } catch (e: Exception) {}
        }
    }
}
