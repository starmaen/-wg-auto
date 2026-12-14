package com.starsyria.lionproxi

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.Executors

/**
 * Transparent proxy for hotspot clients (root mode): iptables REDIRECTs their TCP here and the original
 * destination is recovered with SO_ORIGINAL_DST. DNS (UDP 53) is answered over the proxy via DNS-over-TCP.
 */
class TransparentRelay(
    private val tcpPort: Int,
    private val dnsPort: Int,
    private val profile: () -> ProxyProfile?,
) {
    private var server: ServerSocket? = null
    private var dns: DatagramSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(tcpPort))
        val ds = DatagramSocket(null)
        ds.reuseAddress = true
        ds.bind(InetSocketAddress(dnsPort))
        server = ss
        dns = ds
        running = true
        pool.execute { acceptLoop(ss) }
        pool.execute { dnsLoop(ds) }
    }

    fun stop() {
        running = false
        closeQuiet(server)
        dns?.close()
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            try {
                val c = ss.accept()
                pool.execute { handle(c) }
            } catch (e: IOException) {
                if (!running) break
            }
        }
    }

    private fun handle(c: Socket) {
        var up: Socket? = null
        try {
            c.tcpNoDelay = true
            val pf = ParcelFileDescriptor.fromSocket(c)
            val dst = try { Native.origDst(pf.fd) } finally { closeQuiet(pf) }
            if (dst == null) { closeQuiet(c); return }
            val i = dst.lastIndexOf(':')
            val host = dst.substring(0, i)
            val port = dst.substring(i + 1).toInt()
            if (port == tcpPort) { closeQuiet(c); return } // never loop into ourselves
            val p = profile()
            if (p == null) { closeQuiet(c); return }
            up = Socks5Client.connect(p, host, port, 10000)
            pipeSockets(pool, c, c.getInputStream(), up)
        } catch (e: Throwable) {
            closeQuiet(up)
            closeQuiet(c)
        }
    }

    private fun dnsLoop(ds: DatagramSocket) {
        val buf = ByteArray(2048)
        while (running) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                ds.receive(pkt)
                val q = pkt.data.copyOfRange(0, pkt.length)
                val from = pkt.socketAddress
                pool.execute { answer(ds, q, from) }
            } catch (e: IOException) {
                if (!running) break
            }
        }
    }

    private fun answer(ds: DatagramSocket, q: ByteArray, to: SocketAddress) {
        val p = profile() ?: return
        try {
            val s = Socks5Client.connect(p, "1.1.1.1", 53, 8000)
            try {
                s.soTimeout = 8000
                val o = s.getOutputStream()
                o.write(byteArrayOf((q.size shr 8).toByte(), q.size.toByte()))
                o.write(q)
                o.flush()
                val i = s.getInputStream()
                val h = i.readN(2)
                val len = ((h[0].toInt() and 0xff) shl 8) or (h[1].toInt() and 0xff)
                val r = i.readN(len)
                ds.send(DatagramPacket(r, r.size, to))
            } finally {
                closeQuiet(s)
            }
        } catch (_: Exception) {
        }
    }
}
