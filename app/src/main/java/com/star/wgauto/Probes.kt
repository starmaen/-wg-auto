package com.star.wgauto

import android.net.Network
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * فحوصات الشبكة وفق معايير القياس المعتمدة: الوسيط (median) والتذبذب (jitter) ونسبة الفقد (loss).
 * المعامل network يربط الاتصال بشبكة محددة (مثلاً الشبكة الأصلية متجاوزاً أي VPN، أو واجهة الـ VPN نفسها).
 */
object Probes {

    private val ifaceRe = Regex("[A-Za-z0-9_.-]{1,15}")
    private val ipRe = Regex("[0-9a-fA-F:.]{7,45}")

    /** نطاقات ذات خوادم أسماء موثوقة وموزّعة عالمياً لقياس الاستعلامات. */
    private val benchDomains = listOf(
        "cloudflare.com", "google.com", "wikipedia.org", "amazon.com", "github.com", "microsoft.com"
    )

    // ---------- endpoint ----------
    fun parseEndpoint(text: String): Pair<String, Int>? {
        var inPeer = false
        for (raw in text.lines()) {
            val line = raw.substringBefore('#').trim()
            if (line.startsWith("[")) {
                inPeer = line.equals("[Peer]", ignoreCase = true)
                continue
            }
            if (inPeer && line.substringBefore("=").trim().equals("endpoint", ignoreCase = true)) {
                val v = line.substringAfter("=").trim()
                return if (v.startsWith("[") && v.contains("]")) {
                    v.substring(1, v.indexOf(']')) to (v.substringAfter("]:", "").toIntOrNull() ?: 51820)
                } else {
                    v.substringBeforeLast(":") to (v.substringAfterLast(":").toIntOrNull() ?: 51820)
                }
            }
        }
        return null
    }

    // ---------- الإحصاء ----------
    /** الوسيط + التذبذب (متوسط الانحراف) + نسبة الفقد. null إن لم تنجح أي عينة. */
    fun stat(samples: List<Long>, attempts: Int): Stat? {
        if (samples.isEmpty() || attempts <= 0) return null
        val sorted = samples.sorted()
        val median = sorted[sorted.size / 2].toInt()
        val mean = samples.average()
        val jitter = samples.map { Math.abs(it - mean) }.average().toInt()
        val loss = ((attempts - samples.size) * 100) / attempts
        return Stat(median, jitter, loss)
    }

    // ---------- DNS: أدوات ----------
    private fun nonceName(domain: String) = "w${Random.nextInt(100000, 999999)}.$domain"

    private fun buildQuery(name: String): ByteArray {
        val bos = ByteArrayOutputStream()
        val id = Random.nextInt(0, 65535)
        bos.write(id shr 8); bos.write(id and 0xff)
        bos.write(0x01); bos.write(0x00)          // flags: RD
        bos.write(0); bos.write(1)                // QDCOUNT
        repeat(6) { bos.write(0) }                // AN/NS/AR
        for (label in name.split('.')) {
            bos.write(label.length)
            bos.write(label.toByteArray())
        }
        bos.write(0)
        bos.write(0); bos.write(1)                // QTYPE A
        bos.write(0); bos.write(1)                // QCLASS IN
        return bos.toByteArray()
    }

    private fun sameId(resp: ByteArray, q: ByteArray) = resp.size >= 2 && resp[0] == q[0] && resp[1] == q[1]

    // ---------- DNS عبر UDP/53 ----------
    private fun udpOnce(server: String, name: String, timeoutMs: Int, network: Network?): Long? = try {
        val q = buildQuery(name)
        DatagramSocket().use { s ->
            network?.bindSocket(s)
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(server)
            val t0 = System.nanoTime()
            s.send(DatagramPacket(q, q.size, addr, 53))
            val buf = ByteArray(1500)
            s.receive(DatagramPacket(buf, buf.size))
            if (sameId(buf, q)) (System.nanoTime() - t0) / 1_000_000 else null
        }
    } catch (e: Exception) {
        null
    }

    /** استعلامات بأسماء فريدة (غير مخزّنة مؤقتاً) لقياس زمن الحل الحقيقي لا مجرد زمن الذهاب والإياب. */
    fun dnsUdp(server: String, network: Network?, attempts: Int = 6): Stat? {
        val t = ArrayList<Long>()
        var fails = 0
        for (i in 0 until attempts) {
            val r = udpOnce(server, nonceName(benchDomains[i % benchDomains.size]), 1500, network)
            if (r != null) t.add(r) else {
                fails++
                if (t.isEmpty() && fails >= 2) return null   // لا استجابة أصلاً
            }
        }
        return stat(t, attempts)
    }

    // ---------- DNS المشفّر: DoT وDoH ----------
    /** مصافحة TLS مربوطة بشبكة مع SNI صريح — تُستخدم أيضاً لتجاوز DNS النظام المحجوب. */
    fun tls(ip: String, host: String, port: Int, network: Network?, timeoutMs: Int): SSLSocket? = try {
        val raw = Socket()
        network?.bindSocket(raw)
        raw.connect(InetSocketAddress(ip, port), timeoutMs)
        raw.soTimeout = timeoutMs
        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
        ssl.startHandshake()
        if (HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
            ssl
        } else {
            ssl.close()
            null
        }
    } catch (e: Exception) {
        null
    }

    /** DNS-over-TLS (منفذ 853). العينات بعد إتمام المصافحة، كما يعمل Private DNS في أندرويد. */
    fun dnsDot(ip: String, host: String, network: Network?, attempts: Int = 5): Stat? {
        val s = tls(ip, host, 853, network, 2500) ?: return null
        val t = ArrayList<Long>()
        try {
            val out = s.outputStream
            val ins = s.inputStream
            for (i in 0 until attempts) {
                val q = buildQuery(nonceName(benchDomains[i % benchDomains.size]))
                val t0 = System.nanoTime()
                out.write(byteArrayOf((q.size shr 8).toByte(), q.size.toByte()))
                out.write(q)
                out.flush()
                val hi = ins.read()
                val lo = ins.read()
                if (hi < 0 || lo < 0) break
                val len = (hi shl 8) or lo
                val buf = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = ins.read(buf, got, len - got)
                    if (n < 0) break
                    got += n
                }
                if (got == len && sameId(buf, q)) t.add((System.nanoTime() - t0) / 1_000_000) else break
            }
        } catch (e: Exception) {
            // نكتفي بما جُمع
        } finally {
            try { s.close() } catch (e: Exception) { }
        }
        return stat(t, attempts)
    }

    /** DNS-over-HTTPS (منفذ 443، مسار /dns-query). */
    fun dnsDoh(ip: String, host: String, network: Network?, attempts: Int = 5): Stat? {
        val s = tls(ip, host, 443, network, 2500) ?: return null
        val t = ArrayList<Long>()
        try {
            val out = s.outputStream
            val ins = BufferedInputStream(s.inputStream)
            for (i in 0 until attempts) {
                val q = buildQuery(nonceName(benchDomains[i % benchDomains.size]))
                val req = ("POST /dns-query HTTP/1.1\r\nHost: $host\r\n" +
                    "Content-Type: application/dns-message\r\nAccept: application/dns-message\r\n" +
                    "Content-Length: ${q.size}\r\nConnection: keep-alive\r\n\r\n").toByteArray()
                val t0 = System.nanoTime()
                out.write(req)
                out.write(q)
                out.flush()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) {
                    val c = ins.read()
                    if (c < 0 || head.length > 8192) throw IOException("header")
                    head.append(c.toChar())
                }
                val h = head.toString()
                val len = h.lines().firstOrNull { it.startsWith("content-length:", true) }
                    ?.substringAfter(":")?.trim()?.toIntOrNull() ?: throw IOException("len")
                val body = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = ins.read(body, got, len - got)
                    if (n < 0) throw IOException("body")
                    got += n
                }
                val ok200 = h.startsWith("HTTP/1.1 200") || h.startsWith("HTTP/2 200")
                if (ok200 && sameId(body, q)) t.add((System.nanoTime() - t0) / 1_000_000) else break
            }
        } catch (e: Exception) {
            // نكتفي بما جُمع
        } finally {
            try { s.close() } catch (e: Exception) { }
        }
        return stat(t, attempts)
    }

    /** قياس خادم DNS بالبروتوكولات الثلاثة (المشفّر فقط إن طُلب وكان للخادم مضيف DoT/DoH). */
    fun dnsMeasure(d: DnsServer, network: Network?, encrypted: Boolean): DnsMeasure {
        val udp = dnsUdp(d.primary, network)
        val useEnc = encrypted && d.dot.isNotEmpty()
        val dot = if (useEnc) dnsDot(d.primary, d.dot, network) else null
        val doh = if (useEnc) dnsDoh(d.primary, d.dot, network) else null
        return DnsMeasure(udp, dot, doh)
    }

    /**
     * حلّ اسم مضيف عبر خادم DNS عام محدد مباشرة (يتجاوز DNS النظام المحجوب أو البطيء).
     * يُستخدم لتسجيل WARP حين يفشل `api.cloudflareclient.com` في الحل عبر النظام.
     * يعيد أول سجل A أو null.
     */
    fun queryAVia(serverIp: String, name: String, network: Network?, timeoutMs: Int = 3000): InetAddress? {
        return try {
            val q = buildQuery(name)
            DatagramSocket().use { s ->
                network?.bindSocket(s)
                s.soTimeout = timeoutMs
                val addr = InetAddress.getByName(serverIp)
                s.send(DatagramPacket(q, q.size, addr, 53))
                val buf = ByteArray(1500)
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                val resp = buf.copyOf(pkt.length)
                if (!sameId(resp, q)) return null
                parseFirstA(resp, q.size)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun parseFirstA(resp: ByteArray, qLen: Int): InetAddress? {
        try {
            if (resp.size < 12) return null
            val anCount = ((resp[6].toInt() and 0xff) shl 8) or (resp[7].toInt() and 0xff)
            if (anCount == 0) return null
            var off = qLen
            repeat(anCount) {
                if (off + 10 > resp.size) return null
                off = if (resp[off].toInt() and 0xC0 == 0xC0) {
                    off + 2
                } else {
                    var o = off
                    while (o < resp.size && resp[o] != 0.toByte()) {
                        val l = resp[o].toInt() and 0xff
                        if (l == 0 || l > 63) return null
                        o += 1 + l
                        if (o >= resp.size) return null
                    }
                    o + 1
                }
                if (off + 10 > resp.size) return null
                val type = ((resp[off].toInt() and 0xff) shl 8) or (resp[off + 1].toInt() and 0xff)
                val rdLen = ((resp[off + 8].toInt() and 0xff) shl 8) or (resp[off + 9].toInt() and 0xff)
                off += 10
                if (off + rdLen > resp.size) return null
                if (type == 1 && rdLen == 4) return InetAddress.getByAddress(resp.copyOfRange(off, off + 4))
                off += rdLen
            }
        } catch (e: Exception) {
        }
        return null
    }

    /**
     * طلب POST JSON عبر TLS مربوط بشبكة معينة مع SNI صريح —
     * يعمل حتى لو كان DNS النظام محجوباً (بعد حلّ العنوان عبر queryAVia).
     * يعيد (رمز الحالة، نص الرد) أو null.
     */
    fun httpsPostTls(
        ip: InetAddress, sniHost: String, port: Int, path: String, json: String,
        extraHeaders: Map<String, String>, network: Network?, timeoutMs: Int = 10000
    ): Pair<Int, String>? {
        val s = try {
            tls(ip.hostAddress ?: return null, sniHost, port, network, timeoutMs) ?: return null
        } catch (e: Exception) {
            return null
        }
        return try {
            s.soTimeout = timeoutMs
            val out = s.outputStream
            val body = json.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder()
            sb.append("POST ").append(path).append(" HTTP/1.1\r\n")
            sb.append("Host: ").append(sniHost).append("\r\n")
            sb.append("Content-Type: application/json\r\n")
            sb.append("Content-Length: ").append(body.size).append("\r\n")
            sb.append("Connection: close\r\n")
            for ((k, v) in extraHeaders) sb.append(k).append(": ").append(v).append("\r\n")
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.write(body)
            out.flush()
            val ins = BufferedInputStream(s.inputStream)
            val statusLine = readLineRaw(ins) ?: return null
            val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: return null
            val headers = HashMap<String, String>()
            while (true) {
                val l = readLineRaw(ins) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull()
            val raw = if (len != null && len in 1..500000) {
                val b = ByteArray(len)
                var got = 0
                while (got < len) {
                    val n = ins.read(b, got, len - got)
                    if (n < 0) break
                    got += n
                }
                String(b, 0, got, Charsets.UTF_8)
            } else {
                val bos = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                try {
                    s.soTimeout = 3000
                    while (total < 300000) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        bos.write(buf, 0, n)
                        total += n
                    }
                } catch (e: Exception) {
                }
                bos.toString("UTF-8")
            }
            code to raw
        } catch (e: Exception) {
            null
        } finally {
            try {
                s.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun readLineRaw(ins: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = try {
                ins.read()
            } catch (e: Exception) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) break
        }
        return sb.toString()
    }

    /** أداء محلّل DNS الحالي في النظام (خط الأساس للمقارنة العادلة قبل أي تغيير). */
    fun systemResolveStat(network: Network?, attempts: Int = 4): Stat? {
        val t = ArrayList<Long>()
        for (i in 0 until attempts) {
            val name = nonceName(benchDomains[i % benchDomains.size])
            val out = AtomicLong(-1)
            val th = Thread {
                val t0 = System.nanoTime()
                try {
                    if (network != null) network.getAllByName(name) else InetAddress.getAllByName(name)
                } catch (e: UnknownHostException) {
                    // NXDOMAIN: وصلنا جواب صحيح (الاسم عشوائي)، أما المهلة فتتجاوز 2.8 ثانية
                } catch (e: Exception) {
                    return@Thread
                }
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (ms < 2800) out.set(ms)
            }
            th.start()
            th.join(3000)
            if (out.get() >= 0) t.add(out.get())
        }
        return stat(t, attempts)
    }

    // ---------- زمن الاتصال ----------
    private fun connectTime(host: String, port: Int, timeoutMs: Int, network: Network?): Int? = try {
        Socket().use { s ->
            network?.bindSocket(s)
            val t0 = System.nanoTime()
            s.connect(InetSocketAddress(host, port), timeoutMs)
            ((System.nanoTime() - t0) / 1_000_000).toInt()
        }
    } catch (e: Exception) {
        null
    }

    /** زمن اتصال TCP بعدة وجهات: وسيط وتذبذب وفقد (ما يقيسه أي فحص جودة شبكة). */
    fun tcpStat(network: Network?, attempts: Int = 6): Stat? {
        val hosts = listOf("1.1.1.1", "8.8.8.8")
        val t = ArrayList<Long>()
        for (i in 0 until attempts) {
            connectTime(hosts[i % hosts.size], 443, 1500, network)?.let { t.add(it.toLong()) }
        }
        return stat(t, attempts)
    }

    fun tcpLatency(network: Network? = null): Int? = tcpStat(network, 4)?.median

    /**
     * اختبار سريع لمرور البيانات: يحاول عدة وجهات لمدة قصيرة، وعند أول نجاح يأخذ أفضل قياسين.
     * مرّر network لربطه بواجهة الـ VPN، وإلا فسيُقاس المسار الافتراضي (وقد لا يكون النفق).
     */
    fun quickAlive(network: Network? = null, budgetMs: Long = 5000): Int? {
        val hosts = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "208.67.222.222")
        val t0 = System.nanoTime()
        var i = 0
        var first: Int? = null
        var okHost = hosts[0]
        while (first == null && (System.nanoTime() - t0) / 1_000_000 < budgetMs) {
            val h = hosts[i % hosts.size]
            i++
            first = connectTime(h, 443, 1200, network)
            if (first != null) okHost = h else Thread.sleep(150)
        }
        if (first == null) {
            return udpOnce("1.1.1.1", nonceName("cloudflare.com"), 1000, network)?.toInt()
        }
        var best: Int = first
        repeat(2) {
            connectTime(okHost, 443, 1200, network)?.let { if (it < best) best = it }
        }
        return best
    }

    // ---------- الـ IP الخارجي (دليل أن النفق حقيقي) + أخطاء صريحة ----------
    private fun errText(e: Exception): String =
        e.javaClass.simpleName + (e.message?.let { ": " + it.take(45) } ?: "")

    /** طلب HTTPS إلى صفحة trace. يعيد المعلومات أو نص الخطأ الفعلي (مهلة/رفض/مصافحة...). */
    private fun httpTrace(u: String, network: Network?, timeoutMs: Int = 3500): Pair<ExitInfo?, String> = try {
        val url = URL(u)
        val c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        val t0 = System.nanoTime()
        val text = c.inputStream.bufferedReader().use { it.readText() }
        val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
        c.disconnect()
        val map = text.lines()
            .mapNotNull { l -> l.split("=", limit = 2).takeIf { it.size == 2 } }
            .associate { it[0].trim() to it[1].trim() }
        val ip = map["ip"] ?: text.trim().takeIf { ipRe.matches(it) }
        if (ip != null) Pair(ExitInfo(ip, map["loc"] ?: "", ms), "") else Pair(null, "رد غير متوقع")
    } catch (e: Exception) {
        Pair(null, errText(e))
    }

    /** fast=true: محاولتان سريعتان على بنيتين مختلفتين (تحسباً لحجب 443 على واحدة). fast=false: يجرّب عدة خدمات. */
    fun exitInfo(network: Network?, fast: Boolean = false): ExitInfo? {
        val urls = if (fast) listOf(
            "https://1.1.1.1/cdn-cgi/trace",
            "https://api64.ipify.org"
        ) else listOf(
            "https://1.1.1.1/cdn-cgi/trace",
            "https://www.cloudflare.com/cdn-cgi/trace",
            "https://api64.ipify.org"
        )
        // مهلة مريحة للمسار الكامل، وسريعة للفحص (الامتحان يقيس العشرات).
        for (u in urls) httpTrace(u, network, if (fast) 2500 else 5000).first?.let { return it }
        return null
    }

    /**
     * فحص تصفّح عام: يحاول تحميل صفحة من نطاق مختلف تماماً عن نطاقات التحقق (Cloudflare/Google)
     * ليكشف حالة شائعة مع الخوادم المجانية/المشتركة: تمرّ الحزم الصغيرة (DNS وTCP وحتى Cloudflare)
     * بينما تحجب بعض المواقع الأخرى IP الخروج نفسه بصفته عنوان VPN معروفاً.
     */
    fun generalBrowsingOk(network: Network?): Boolean =
        httpTrace("https://www.wikipedia.org", network, 4000).first != null ||
            httpsFetchOk(network, 4000)

    /** فحص تصفّح سريع عبر النفق: HTTPS بالعنوان المباشر. */
    fun httpsAlive(network: Network?): Int? = httpTrace("https://1.1.1.1/cdn-cgi/trace", network, 3000).first?.ms

    /**
     * زمن HTTPS الموحَّد للعرض: نفس المرجع دائماً (1.1.1.1) ومتوسط عدة محاولات،
     * حتى يقارَن بعدل مع زمن TCP بدل الاعتماد على محاولة واحدة قد تتضمن بطء DNS/TLS الأول.
     */
    fun httpsLatencyAvg(network: Network?, tries: Int = 3): Int? {
        val t = ArrayList<Int>()
        repeat(tries) { httpTrace("https://1.1.1.1/cdn-cgi/trace", network, 3000).first?.ms?.let { t.add(it) } }
        return if (t.isEmpty()) null else t.average().toInt()
    }

    /** حلّ اسم فعلي عبر DNS الخاص بالشبكة/النفق (ما تستخدمه التطبيقات فعلاً). */
    private fun resolveOnce(network: Network?, name: String): Pair<Int?, String> {
        val out = AtomicLong(-1)
        var err = "مهلة"
        val th = Thread {
            val t0 = System.nanoTime()
            try {
                if (network != null) network.getAllByName(name) else InetAddress.getAllByName(name)
                out.set((System.nanoTime() - t0) / 1_000_000)
            } catch (e: Exception) {
                err = errText(e)
            }
        }
        th.start()
        th.join(3500)
        return if (out.get() >= 0) Pair(out.get().toInt(), "") else Pair(null, err)
    }

    /** حزمة IP بحجم معيّن بدون تجزئة عبر المسار الافتراضي (يمرّ بالنفق إن كان هو الافتراضي لهذا التطبيق). */
    fun dfPing(size: Int): Boolean? = ping("1.1.1.1", size, false, false, null)

    fun diagnose(network: Network?): Diag {
        val tcp = connectTime("1.1.1.1", 443, 2000, network) ?: connectTime("8.8.8.8", 443, 2000, network)
        val (dnsMs, dnsErr) = resolveOnce(network, "www.cloudflare.com")
        val ip = httpTrace("https://1.1.1.1/cdn-cgi/trace", network)
        val nm = if (dnsMs != null) httpTrace("https://www.cloudflare.com/cdn-cgi/trace", network)
        else Pair<ExitInfo?, String>(null, "لا DNS")
        return Diag(tcp, dnsMs, dnsErr, ip.first, ip.second, nm.first != null, nm.second, dfPing(1280))
    }

    /**
     * تحقّق حقيقي: طلب صفحة HTTPS كاملة (وليس مجرد اتصال أو أول بايتات).
     * هذا يكشف اختناق أو حجب الحزم الكبيرة عند قيم MTU منخفضة، وهو ما لا يظهره فحص DNS أو TCP وحدهما.
     */
    fun httpsFetchOk(network: Network?, timeoutMs: Int = 5000): Boolean {
        val urls = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204")
        for (u in urls) {
            try {
                val url = URL(u)
                val c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                c.connectTimeout = timeoutMs
                c.readTimeout = timeoutMs
                val code = c.responseCode
                val ok = code in 200..399
                c.disconnect()
                if (ok) return true
            } catch (e: Exception) {
                // نجرّب الرابط التالي
            }
        }
        return false
    }

    // ---------- السرعة ----------
    fun throughputMbps(maxMs: Long = 5000, network: Network? = null): Double? {
        return try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=3000000")
            val c = (if (network != null) network.openConnection(url) else url.openConnection()) as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            var total = 0L
            var t0 = 0L
            c.inputStream.use { ins ->
                val buf = ByteArray(16384)
                val first = ins.read(buf)
                if (first < 0) return null
                t0 = System.nanoTime()          // نبدأ العدّ بعد وصول أول بايتات
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    total += n
                    if ((System.nanoTime() - t0) / 1_000_000 > maxMs) break
                }
            }
            c.disconnect()
            val sec = (System.nanoTime() - t0) / 1e9
            if (total > 0 && sec > 0) total * 8 / sec / 1e6 else null
        } catch (e: Exception) {
            null
        }
    }

    // ---------- MTU ----------
    /** true = مرّت الحزمة، false = فشلت، null = أمر ping غير صالح للاستخدام. */
    /**
     * ping خفيف بحجم حزمة عادي، يعيد زمن الرحلة (ms) من مخرجات الأمر نفسه، أو null إن لم يستجب.
     * لا يستخدم أي واجهة VPN ولا يمسّ النفق الحالي إطلاقاً — يمر عبر المسار الافتراضي للجهاز
     * (عبر النفق الحالي إن كان يوجّه كل الحركة)، فمناسب لفحص خوادم بديلة دون قطع الاتصال العامل.
     */
    fun pingOnce(host: String, timeoutSec: Int = 2): Int? = try {
        val p = ProcessBuilder("sh", "-c", "ping -c 1 -W $timeoutSec $host").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(timeoutSec + 3L, TimeUnit.SECONDS)) {
            p.destroy()
            null
        } else if (p.exitValue() != 0) {
            null
        } else {
            Regex("time[=<]([0-9.]+)").find(out)?.groupValues?.get(1)?.toDoubleOrNull()?.let { Math.round(it).toInt() }
        }
    } catch (e: Exception) {
        null
    }

    private fun ping(host: String, packetSize: Int, ipv6: Boolean, root: Boolean, iface: String?): Boolean? {
        val payload = packetSize - if (ipv6) 48 else 28
        val cmd = "ping ${if (ipv6) "-6 " else ""}${if (iface != null) "-I $iface " else ""}" +
            "-c 1 -W 2 -M do -s $payload $host"
        if (root) return RootTools.rootPing(cmd)   // جلسة روت واحدة بدل su لكل محاولة
        return try {
            val pb = ProcessBuilder("sh", "-c", cmd)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                p.destroy()
                return false
            }
            val low = out.lowercase()
            when {
                p.exitValue() == 0 -> true
                "invalid option" in low || "unknown option" in low || "usage" in low || "not found" in low -> null
                else -> false
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * أكبر حزمة IP (بالبايت) تصل دون تجزئة، بين 1000 و1500 (مؤشر أولي فقط: بعض الشبكات تحجب ICMP الكبير).
     * iface: فحص عبر واجهة محددة (يتطلب روت).
     */
    fun pathMtu(addr: InetAddress, allowRoot: Boolean, iface: String? = null): Int? {
        if (iface != null && !ifaceRe.matches(iface)) return null
        val v6 = addr is Inet6Address
        val host = addr.hostAddress ?: return null
        val modes = when {
            iface != null -> if (allowRoot) listOf(true) else emptyList()
            allowRoot -> listOf(false, true)
            else -> listOf(false)
        }
        for (root in modes) {
            val first = ping(host, 1000, v6, root, iface) ?: continue
            if (!first) continue
            var lo = 576
            var hi = 1500
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (ping(host, mid, v6, root, iface) == true) lo = mid else hi = mid - 1
            }
            return lo
        }
        return null
    }

    /**
     * ⚠ مهمل — لا تستخدمه لاتخاذ قرار: سيرفر WireGuard الحقيقي يتجاهل رسائل
     * المصافحة المزيفة بلا MAC1 صحيح (دفاع ضد التضخيم)، فيعيد دائماً "لا يرد"
     * حتى للسيرفرات السليمة. أُبقيت للدواعي المرجعية فقط.
     * الاختبار الحقيقي الوحيد هو رفع النفق بـ GoBackend.
     */
    @Deprecated("نتائج كاذبة دائماً — استخدم رفع النفق الفعلي بدلاً منه")
    fun wgHandshakeOk(host: String, port: Int, network: Network?, timeoutMs: Int = 2500): Boolean? {
        return try {
            val addr = InetAddress.getByName(host)
            // رسالة Initiation مزيفة (32 بايت نوع + 116 عشوائي) تكفي لاستفزاز رد من أي سيرفر حقيقي
            val msg = ByteArray(148)
            msg[0] = 1
            kotlin.random.Random.nextBytes(msg, 4, msg.size)
            DatagramSocket().use { s ->
                network?.bindSocket(s)
                s.soTimeout = timeoutMs
                val t0 = System.nanoTime()
                s.send(DatagramPacket(msg, msg.size, addr, port))
                val buf = ByteArray(256)
                s.receive(DatagramPacket(buf, buf.size))
                val ms = (System.nanoTime() - t0) / 1_000_000
                // أي رد (حتى خطأ مصافحة) يعني UDP مفتوح والسيرفر حي
                ms < timeoutMs
            }
        } catch (e: java.net.SocketTimeoutException) {
            false
        } catch (e: UnknownHostException) {
            null
        } catch (e: Exception) {
            null
        }
    }
}
