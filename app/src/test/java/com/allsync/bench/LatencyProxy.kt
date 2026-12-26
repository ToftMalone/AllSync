package com.allsync.bench

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Relais TCP vers 127.0.0.1:[target] qui retarde chaque octet de [oneWayMs], dans chaque sens, sans limiter le débit. */
class LatencyProxy(private val target: Int, private val oneWayMs: Long) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val a = runCatching { server.accept() }.getOrNull() ?: break
                val b = Socket("127.0.0.1", target)
                for (s in listOf(a, b)) {
                    s.tcpNoDelay = true
                    sockets += s
                }
                pipe(a, b)
                pipe(b, a)
            }
        }
    }

    private fun pipe(from: Socket, to: Socket) {
        val queue = LinkedBlockingQueue<Pair<Long, ByteArray>>()
        thread(isDaemon = true) {
            runCatching {
                val input = from.getInputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    queue += System.nanoTime() + oneWayMs * 1_000_000 to buf.copyOf(n)
                }
            }
            queue += System.nanoTime() + oneWayMs * 1_000_000 to ByteArray(0)
        }
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val (at, bytes) = queue.take()
                    val wait = at - System.nanoTime()
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    if (bytes.isEmpty()) break
                    to.getOutputStream().write(bytes)
                }
            }
            runCatching { to.close() }
        }
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }
}
