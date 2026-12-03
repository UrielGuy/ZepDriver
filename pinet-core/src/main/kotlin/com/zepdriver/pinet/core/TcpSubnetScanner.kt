package com.zepdriver.pinet.core

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * [SubnetScanner] with plain blocking sockets on a short-lived thread pool
 * (plain sockets, not NIO, so that the caller's [SocketFactory] can bind them
 * to a network). IPv4 only: any other [InetAddress] yields an empty list.
 *
 * @param bannerTimeoutMs how long an accepting host gets to send its `SSH-` line.
 * @param parallelism connects in flight at once. A /24 at the defaults takes
 *   about a second, a /22 about four.
 */
class TcpSubnetScanner(
    private val bannerTimeoutMs: Int = 800,
    private val parallelism: Int = 128,
) : SubnetScanner {

    override fun scan(
        local: InetAddress,
        prefixLength: Int,
        port: Int,
        socketFactory: SocketFactory?,
        connectTimeoutMs: Int,
    ): List<SshCandidate> {
        val targets = hostAddresses(local, prefixLength)
        if (targets.isEmpty()) return emptyList()
        val factory = socketFactory ?: SocketFactory.getDefault()
        val pool = Executors.newFixedThreadPool(minOf(parallelism, targets.size)) { task ->
            Thread(task, "pinet-scan").apply { isDaemon = true }
        }
        try {
            val probes = targets.map { address ->
                pool.submit(Callable { probe(factory, address, port, connectTimeoutMs) })
            }
            return probes.mapNotNull {
                try {
                    it.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return emptyList()
                } catch (_: Exception) {
                    null
                }
            }
        } finally {
            pool.shutdownNow()
            // Workers only ever block in bounded socket calls; no need to wait for them.
            pool.awaitTermination(0, TimeUnit.MILLISECONDS)
        }
    }

    private fun probe(factory: SocketFactory, address: InetAddress, port: Int, connectTimeoutMs: Int): SshCandidate? {
        val socket = try {
            factory.createSocket()
        } catch (_: IOException) {
            return null
        }
        socket.use {
            try {
                it.connect(InetSocketAddress(address, port), connectTimeoutMs)
            } catch (_: IOException) {
                return null
            }
            val banner = try {
                readBanner(it)
            } catch (_: IOException) {
                null
            }
            return SshCandidate(address, banner)
        }
    }

    /** The first line starting with `SSH-`; a server may send other lines before it (RFC 4253 §4.2). */
    private fun readBanner(socket: java.net.Socket): String? {
        val deadline = System.nanoTime() + bannerTimeoutMs * 1_000_000L
        val input = socket.getInputStream()
        val line = StringBuilder()
        var total = 0
        while (total < MAX_BANNER_BYTES) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            socket.soTimeout = left.toInt().coerceAtLeast(1)
            val c = input.read()
            if (c < 0) return null
            total++
            if (c == '\n'.code) {
                val text = line.toString()
                if (text.startsWith("SSH-")) return text
                line.setLength(0)
            } else if (c != '\r'.code && line.length < MAX_LINE) {
                // Keep it printable: this string is shown to the user.
                line.append(if (c in 0x20..0x7e) c.toChar() else '?')
            }
        }
        return null
    }

    internal companion object {
        const val MAX_BANNER_BYTES = 2048
        const val MAX_LINE = 255

        /** Host addresses of the subnet, ascending, without [local]. Empty unless [local] is IPv4. */
        internal fun hostAddresses(local: InetAddress, prefixLength: Int): List<InetAddress> {
            if (local !is Inet4Address || prefixLength !in 0..32) return emptyList()
            // Anything wider than a /22 would be thousands of connects; the
            // Pi on a tethering link is always in our own /24 anyway.
            val prefix = if (prefixLength < 22) 24 else prefixLength
            val self = local.address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            val size = 1L shl (32 - prefix)
            val network = self and (size - 1).inv()
            // /31 (point to point) and /32 have no network or broadcast address to skip.
            val range = if (prefix >= 31) network until network + size else network + 1 until network + size - 1
            return range.filter { it != self }.map {
                InetAddress.getByAddress(
                    byteArrayOf((it shr 24).toByte(), (it shr 16).toByte(), (it shr 8).toByte(), it.toByte()),
                )
            }
        }
    }
}
