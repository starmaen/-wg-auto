package com.star.wgauto

import android.net.Network
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/*
 * SmartBond Relay — قنوات مُشفَّرة عبر مُرحّل Cloudflare Workers (بلا VPS وبلا اشتراك).
 *
 * البنية:
 *   تطبيقات ← (REDIRECT/DNS) ← موزّع الدمج ← قناة WebSocket مُشفَّرة (bindSocket إلى
 *   الواي فاي) ──┐
 *               ├─► مُرحّل على حافة كلود فلاير ──► الوجهة الحقيقية (TCP)
 *   قناة ثانية (bindSocket إلى بيانات الجوال) ─┘
 *
 * بروتوكول الإطار (WS binary): [id:u16 BE][flags:u8][payload…]
 *   SYN=0x01 فتح تدفّق (payload = "host:port") · ACK=0x02 تأكيد · DATA=0x04 ·
 *   FIN=0x08 نصف إغلاق · RST=0x10 إلغاء.
 * قناة واحدة تحمل عدة تدفقات (mux) — عدد القنوات قليل فيُستهلك طلبات أقل (حد مجاني 100k/يوم).
 *
 * ملاحظات صدق تقني:
 *   - التجميع على مستوى الاتصالات المتوازنة (كالدمج المباشر)؛ اتصال واحد يمرّ عبر قناة واحدة.
 *   - الخروج من المُرحّل = IP حافة كلود فلاير (تشفير TLS كامل من التطبيق إلى الحافة).
 *   - أثناء نفق كامل تُغلق القنوات (ربطها بالشبكة الفيزيائية يعني تجاوز النفق — لا نريده).
 */

private const val FLAG_SYN = 0x01
private const val FLAG_ACK = 0x02
private const val FLAG_DATA = 0x04
private const val FLAG_FIN = 0x08
private const val FLAG_RST = 0x10

/** تدفّق واحد عبر قناة مُشفَّرة — يُقرأ ويُكتب كأنه Socket. */
class CfStream internal constructor(
    val id: Int,
    private val ch: CfChannel
) {
    /** الوجهة ← تطبيق (ينتهي بـ EOF عند إغلاق الوجهة أو موت القناة). */
    internal val src: PipedInputStream
    internal val srcSink: PipedOutputStream
    private val out = CfStreamOut()
    @Volatile internal var abandoned = false
    @Volatile private var finSent = false

    init {
        src = PipedInputStream(65536)
        srcSink = PipedOutputStream(src)
    }

    fun input(): InputStream = src
    fun output(): OutputStream = out

    /** نصف إغلاق: أخبر الوجهة أننا أنهينا الكتابة (FIN). */
    internal fun finishWrite() {
        if (finSent || abandoned) return
        finSent = true
        ch.sendFrame(id, FLAG_FIN, ByteArray(0))
    }

    /** إهمال متأخر: بيانات الوجهة الواردة بعد انتهاء المضخّة تُلقى بدل أن تسدّ الأنبوب. */
    internal fun abandon() {
        abandoned = true
    }

    /** إلغاء فوري عند خطأ (RST) + إغلاق محلي. */
    internal fun reset() {
        abandoned = true
        ch.sendFrame(id, FLAG_RST, ByteArray(0))
        ch.forget(id)
        try { srcSink.close() } catch (e: Exception) {}
    }

    /** نهاية القراءة (EOF) من جهة الوجهة. */
    internal fun remoteEof() {
        try { srcSink.close() } catch (e: Exception) {}
    }

    private inner class CfStreamOut : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (abandoned) throw IOException("التدفّق مهجور")
            if (len <= 0) return
            if (!ch.sendFrame(id, FLAG_DATA, b.copyOfRange(off, off + len))) {
                throw IOException("القناة المُشفَّرة مغلقة")
            }
        }

        override fun flush() {}

        override fun close() {
            finishWrite()
        }
    }
}

/** قناة WebSocket واحدة إلى المُرحّل — تحمل عدة تدفقات عبر [CfStream]. */
internal class CfChannel(
    val linkLabel: String,
    val net: Network,
    private val url: String,
    private val token: String,
    private val onLog: (String) -> Unit
) {
    @Volatile var healthy = false
        private set
    private var ws: WebSocket? = null
    private var client: OkHttpClient? = null
    private var openLatch: CountDownLatch? = null
    private val lifecycleLock = Any()
    private var closed = false
    private val streams = ConcurrentHashMap<Int, CfStream>()
    private val awaiting = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
    private val idLock = Any()
    private var idSeq = 1

    /** يفتح القناة وينتظر جهوزيتها — استدعاء من خيط خلفي فقط. */
    fun open(timeoutMs: Long = 10_000L): Boolean {
        val c = OkHttpClient.Builder()
            .socketFactory(object : SocketFactory() {
                private fun bound(): Socket {
                    val s = Socket()
                    try {
                        net.bindSocket(s) // Never fall back to the default network.
                        return s
                    } catch (e: Exception) {
                        try { s.close() } catch (_: Exception) {}
                        throw e
                    }
                }
                override fun createSocket(): Socket = bound()
                override fun createSocket(host: String?, port: Int): Socket = bound()
                override fun createSocket(
                    host: String?, port: Int, localHost: InetAddress?, localPort: Int
                ): Socket = bound()
                override fun createSocket(host: InetAddress?, port: Int): Socket = bound()
                override fun createSocket(
                    address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int
                ): Socket = bound()
            })
            // DNS عبر الشبكة نفسها (bindSocket وحده لا يكفي لتسمية الأسماء)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return listOf(net.getByName(hostname))
                }
            })
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)    // قناة طويلة الأمد
            .writeTimeout(0, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS)  // بقاء NAT + كشف انقطاع الرابط
            .build()
        client = c
        val opened = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        openLatch = latch
        val req = Request.Builder().url(url).header("X-Bond-Token", token).build()
        val l = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lifecycleLock) {
                    if (closed) {
                        webSocket.cancel()
                    } else {
                        opened.set(true)
                        healthy = true
                    }
                }
                latch.countDown()
                if (opened.get()) onLog("🔗🔐 قناة $linkLabel جاهزة")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onFrame(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try { webSocket.close(1000, null) } catch (e: Exception) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()   // لئلا يبقى open() عالقاً بعد فشل مبكر
                die("أُغلقت ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                latch.countDown()
                die(t.message ?: "فشل القناة")
            }
        }
        synchronized(lifecycleLock) {
            if (closed) {
                c.dispatcher.executorService.shutdown()
                return false
            }
            ws = c.newWebSocket(req, l)
        }
        val ok = try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: Exception) { false }
        if (!ok || !opened.get()) {
            try { ws?.cancel() } catch (e: Exception) {}
            healthy = false
            return false
        }
        return true
    }

    /** موت القناة: إنهاء كل التدفقات المحلية بـ EOF لتمضيض المضخّات بلا تعليق. */
    private fun die(msg: String) {
        val was = healthy
        healthy = false
        for ((_, d) in awaiting) d.complete(false)
        awaiting.clear()
        for ((_, st) in streams) {
            try { st.srcSink.close() } catch (e: Exception) {}
        }
        streams.clear()
        if (was) onLog("🔗 ⚠ انقطعت قناة $linkLabel: $msg")
    }

    fun close() {
        synchronized(lifecycleLock) {
            closed = true
            healthy = false
            openLatch?.countDown()
            try { ws?.cancel() } catch (e: Exception) {}
        }
        try { client?.connectionPool?.evictAll() } catch (e: Exception) {}
        try { client?.dispatcher?.executorService?.shutdown() } catch (e: Exception) {}
        for ((_, d) in awaiting) d.complete(false)
        awaiting.clear()
        for ((_, st) in streams) {
            try { st.srcSink.close() } catch (e: Exception) {}
        }
        streams.clear()
    }

    fun onFrame(b: ByteArray) {
        if (b.size < 3) return
        val id = ((b[0].toInt() and 0xff) shl 8) or (b[1].toInt() and 0xff)
        val flags = b[2].toInt()

        // تأكيد فتح تدفّق
        if (flags and FLAG_SYN != 0 && flags and FLAG_ACK != 0) {
            awaiting.remove(id)?.complete(true)
            return
        }
        val st = streams[id] ?: return
        if (flags and FLAG_RST != 0) {
            awaiting.remove(id)?.complete(false)
            streams.remove(id)
            try { st.srcSink.close() } catch (e: Exception) {}
            return
        }
        if (flags and FLAG_DATA != 0 && b.size > 3 && !st.abandoned) {
            try {
                // حجب خلفي حقيقي: يكتبي أنبوبه ممتلئاً ⇒ يُبطئ قراءة القناة كلها
                st.srcSink.write(b, 3, b.size - 3)
            } catch (e: Exception) {
                // القارئ أغلق (انتهت المضخّة) — نلغي التدفّق بدل سدّ القناة
                sendFrame(id, FLAG_RST, ByteArray(0))
                streams.remove(id)
                return
            }
        }
        if (flags and FLAG_FIN != 0) {
            streams.remove(id)
            try { st.srcSink.close() } catch (e: Exception) {}
        }
    }

    private fun allocId(): Int = synchronized(idLock) {
        for (n in 0 until 65535) {
            val id = idSeq
            idSeq = if (idSeq >= 65535) 1 else idSeq + 1
            if (!streams.containsKey(id) && !awaiting.containsKey(id)) return id
        }
        -1
    }

    /** يفتح تدفقاً جديداً وينتظر تأكيد المُرحّل (أو فشله). */
    suspend fun openStream(host: String, port: Int, timeoutMs: Long): CfStream? {
        if (!healthy) return null
        val id = allocId()
        if (id < 0) return null
        val st = CfStream(id, this)
        streams[id] = st
        val d = CompletableDeferred<Boolean>()
        awaiting[id] = d
        if (!sendFrame(id, FLAG_SYN, "$host:$port".toByteArray(Charsets.UTF_8))) {
            awaiting.remove(id)
            streams.remove(id)
            return null
        }
        val ok = withTimeoutOrNull(timeoutMs) { d.await() } == true
        if (!ok) {
            awaiting.remove(id)
            if (streams.remove(id) != null) sendFrame(id, FLAG_RST, ByteArray(0))
            try { st.srcSink.close() } catch (e: Exception) {}
            return null
        }
        return st
    }

    fun sendFrame(id: Int, flags: Int, payload: ByteArray): Boolean {
        val w = ws ?: return false
        val buf = ByteArray(3 + payload.size)
        buf[0] = ((id shr 8) and 0xff).toByte()
        buf[1] = (id and 0xff).toByte()
        buf[2] = flags.toByte()
        System.arraycopy(payload, 0, buf, 3, payload.size)
        return try { w.send(buf.toByteString()) } catch (e: Exception) { false }
    }

    fun forget(id: Int) {
        streams.remove(id)
        awaiting.remove(id)
    }

    fun streamCount(): Int = streams.size
}

/** إدارة قنوات المُرحّل: قناة لكل شبكة (واي فاي/بيانات) مع إعادة بناء تلقائية. */
class CfRelay {
    @Volatile private var url = ""
    @Volatile private var token = ""
    private val lock = Any()
    private var generation = 0L
    private val channels = ConcurrentHashMap<String, CfChannel>()
    private val pending = mutableMapOf<String, CfChannel>()

    val configured: Boolean get() = url.isNotEmpty() && token.isNotEmpty()

    /** تغيير الإعدادات يبطل القنوات الحالية والقنوات التي لم تنتهِ من الفتح بعد. */
    fun configure(rawUrl: String, rawToken: String): Boolean {
        val u = secureRelayUrl(rawUrl)
        val t = rawToken.trim()
        synchronized(lock) {
            val changed = u != url || t != token
            if (changed) closeAllLocked()
            url = u
            token = t
            return changed
        }
    }

    /** يضمن وجود قناة سليمة للشبكة المعطاة دون السماح لفتح متأخر بعد الإيقاف. */
    fun ensureChannel(linkLabel: String, net: Network, scope: CoroutineScope, onLog: (String) -> Unit) {
        val ch: CfChannel
        val startedAt: Long
        synchronized(lock) {
            if (!configured) return
            val cur = channels[linkLabel]
            if (cur != null && cur.healthy && cur.net == net) return
            if (cur != null) {
                channels.remove(linkLabel, cur)
                cur.close()
            }
            val old = pending[linkLabel]
            if (old != null && old.net == net) return
            if (old != null) old.close()
            ch = CfChannel(linkLabel, net, url, token, onLog)
            pending[linkLabel] = ch
            startedAt = generation
        }
        scope.launch(Dispatchers.IO) {
            try {
                val opened = ch.open(10_000L)
                synchronized(lock) {
                    if (opened && generation == startedAt && pending[linkLabel] === ch && configured) {
                        pending.remove(linkLabel)
                        channels[linkLabel] = ch
                    } else {
                        if (pending[linkLabel] === ch) pending.remove(linkLabel)
                        ch.close()
                        if (!opened && generation == startedAt) onLog("🔗 ⚠ تعذّر فتح قناة $linkLabel إلى المُرحّل")
                    }
                }
            } catch (e: Exception) {
                synchronized(lock) {
                    if (pending[linkLabel] === ch) pending.remove(linkLabel)
                    ch.close()
                    if (generation == startedAt) onLog("🔗 ⚠ تعذّر فتح قناة $linkLabel")
                }
            }
        }
    }

    /** يفتح تدفقاً عبر الشبكة المعطاة؛ الفشل لا يجيز تجاوز التشفير. */
    suspend fun openStream(
        linkLabel: String, net: Network, host: String, port: Int, timeoutMs: Long
    ): CfStream? {
        if (!configured) return null
        val ch = channels[linkLabel] ?: return null
        if (!ch.healthy || ch.net != net) return null
        return try {
            ch.openStream(host, port, timeoutMs)
        } catch (e: Exception) {
            null
        }
    }

    fun anyHealthy(): Boolean = channels.values.any { it.healthy }
    fun streamCount(): Int = channels.values.sumOf { it.streamCount() }

    fun statusText(): String {
        if (!configured) return ""
        if (channels.isEmpty()) return "⏳ لا قناة جاهزة بعد؛ لن يُستخدم الاتصال المباشر"
        val h = channels.values.count { it.healthy }
        return if (h == 0) "⚠ لا توجد قناة جاهزة؛ لن يُستخدم الاتصال المباشر"
        else "🔐 $h قناة مُشفَّرة جاهزة • ${streamCount()} تدفّق"
    }

    fun closeAll() {
        synchronized(lock) { closeAllLocked() }
    }

    private fun closeAllLocked() {
        generation++
        for (ch in pending.values) ch.close()
        pending.clear()
        for (ch in channels.values) ch.close()
        channels.clear()
    }
}
