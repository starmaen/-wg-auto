package com.starsyria.lionproxi

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Local proxy server for hotspot clients. Speaks SOCKS5 and HTTP(S) proxy on one port and forwards
 * everything to the upstream (paid) SOCKS5 proxy. Only private-LAN clients are accepted.
 */
class ProxyRelay(private val port: Int, private val profile: () -> ProxyProfile?) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        running = true
        pool.execute {
            while (running) {
                try {
                    val c = ss.accept()
                    pool.execute { handle(c) }
                } catch (e: IOException) {
                    if (!running) break
                }
            }
        }
    }

    fun stop() {
        running = false
        closeQuiet(server)
        pool.shutdownNow()
    }

    private fun isLan(a: InetAddress): Boolean {
        if (a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress) return true
        val b = a.address
        return b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc // IPv6 ULA
    }

    private fun handle(c: Socket) {
        var up: Socket? = null
        try {
            if (!isLan(c.inetAddress)) { closeQuiet(c); return }
            c.tcpNoDelay = true
            c.soTimeout = 20000
            val inp = BufferedInputStream(c.getInputStream())
            val out = c.getOutputStream()
            val first = inp.read()
            if (first < 0) { closeQuiet(c); return }
            val p = profile()
            if (p == null) { closeQuiet(c); return }
            up = if (first == 5) socks(inp, out, p) else http(first, inp, out, p)
            if (up == null) { closeQuiet(c); return }
            c.soTimeout = 300000
            up.soTimeout = 300000
            pipe(c, inp, up)
        } catch (e: Exception) {
            closeQuiet(up); closeQuiet(c)
        }
    }

    private fun socks(inp: InputStream, out: OutputStream, p: ProxyProfile): Socket? {
        val n = inp.read()
        inp.readN(n)
        out.write(byteArrayOf(5, 0)); out.flush()
        val h = inp.readN(4)
        if (h[0].toInt() != 5 || h[1].toInt() != 1) { socksReply(out, 7); return null }
        val host = when (h[3].toInt()) {
            1 -> InetAddress.getByAddress(inp.readN(4)).hostAddress
            3 -> String(inp.readN(inp.read()))
            4 -> InetAddress.getByAddress(inp.readN(16)).hostAddress
            else -> { socksReply(out, 8); return null }
        } ?: return null
        val port = (inp.read() shl 8) or inp.read()
        val up = try {
            Socks5Client.connect(p, host, port)
        } catch (e: Exception) {
            socksReply(out, 5); return null
        }
        socksReply(out, 0)
        return up
    }

    private fun socksReply(out: OutputStream, code: Int) {
        out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
    }

    private fun http(first: Int, inp: InputStream, out: OutputStream, p: ProxyProfile): Socket? {
        val buf = ByteArrayOutputStream()
        buf.write(first)
        while (buf.size() < 16384) {
            val b = inp.read()
            if (b < 0) return null
            buf.write(b)
            val a = buf.toByteArray()
            val n = a.size
            if (n >= 4 && a[n - 4].toInt() == 13 && a[n - 3].toInt() == 10 && a[n - 2].toInt() == 13 && a[n - 1].toInt() == 10) break
        }
        val lines = buf.toString("ISO-8859-1").split("\r\n")
        val parts = lines[0].split(" ")
        if (parts.size < 3) return null
        val method = parts[0]
        val target = parts[1]
        val ver = parts[2]
        try {
            if (method.equals("CONNECT", true)) {
                val i = target.lastIndexOf(':')
                val host = if (i > 0) target.substring(0, i) else target
                val port = if (i > 0) target.substring(i + 1).toInt() else 443
                val up = Socks5Client.connect(p, host, port)
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()); out.flush()
                return up
            }
            var rest = target
            var hostHeader: String? = null
            if (rest.startsWith("http://", true)) {
                rest = rest.substring(7)
                val slash = rest.indexOf('/')
                hostHeader = if (slash >= 0) rest.substring(0, slash) else rest
                rest = if (slash >= 0) rest.substring(slash) else "/"
            } else {
                hostHeader = lines.firstOrNull { it.startsWith("Host:", true) }?.substringAfter(':')?.trim()
            }
            val hp = hostHeader ?: throw IOException("no host")
            val ci = hp.lastIndexOf(':')
            val host = if (ci > 0) hp.substring(0, ci) else hp
            val port = if (ci > 0) hp.substring(ci + 1).toInt() else 80
            val up = Socks5Client.connect(p, host, port)
            val sb = StringBuilder("$method $rest $ver\r\n")
            lines.drop(1).filter {
                it.isNotEmpty() && !it.startsWith("Proxy-", true) && !it.startsWith("Connection:", true) && !it.startsWith("Keep-Alive", true)
            }.forEach { sb.append(it).append("\r\n") }
            sb.append("Connection: close\r\n\r\n")
            up.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            up.getOutputStream().flush()
            return up
        } catch (e: Exception) {
            try { out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush() } catch (_: Exception) {}
            return null
        }
    }

    private fun pipe(c: Socket, cin: InputStream, up: Socket) {
        val done = CountDownLatch(2)
        pool.execute {
            copy(cin, up.getOutputStream())
            try { up.shutdownOutput() } catch (_: Exception) {}
            done.countDown()
        }
        copy(up.getInputStream(), c.getOutputStream())
        try { c.shutdownOutput() } catch (_: Exception) {}
        done.countDown()
        try { done.await() } catch (_: InterruptedException) {}
        closeQuiet(up); closeQuiet(c)
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                o.flush()
            }
        } catch (_: Exception) {
        }
    }
}
