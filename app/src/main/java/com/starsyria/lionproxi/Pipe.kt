package com.starsyria.lionproxi

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor

fun copyStream(i: InputStream, o: OutputStream) {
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

/** Bidirectional copy between a client socket and an upstream socket; closes both when done. */
fun pipeSockets(pool: Executor, c: Socket, cin: InputStream, up: Socket) {
    c.soTimeout = 300000
    up.soTimeout = 300000
    val done = CountDownLatch(2)
    pool.execute {
        copyStream(cin, up.getOutputStream())
        try { up.shutdownOutput() } catch (_: Exception) {}
        done.countDown()
    }
    copyStream(up.getInputStream(), c.getOutputStream())
    try { c.shutdownOutput() } catch (_: Exception) {}
    done.countDown()
    try { done.await() } catch (_: InterruptedException) {}
    closeQuiet(up)
    closeQuiet(c)
}
