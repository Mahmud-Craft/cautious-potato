package com.aura.live.adb

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finds the loopback port Android's Wireless debugging daemon is listening on.
 *
 * This is a passive, read-only probe. It never pairs, never authenticates and
 * never sends a shell request: it opens a loopback TCP connection, sends the
 * documented ADB connect greeting (`CNXN` with a `host::` banner), and checks
 * that the 24-byte reply is a real ADB packet (`STLS` or `CNXN` with a valid
 * inverted-command magic). Nothing on the phone's Wi-Fi or the internet is
 * contacted. Only explicit discover requests or Settings scans run it.
 */
object WirelessAdbDiscovery {

    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453
    private const val ADB_VERSION = 0x01000000
    private const val MAX_DATA = 4096
    private const val EPHEMERAL_FIRST = 30000
    private const val LOW_FIRST = 1024
    private const val LAST_PORT = 65535
    private const val CONNECT_TIMEOUT_MS = 80
    private const val PROBE_CONNECT_MS = 250
    private const val PROBE_READ_MS = 500
    private const val SCAN_BUDGET_MS = 8_000L
    private const val PROBE_BUDGET_MS = 4_000L

    data class Result(
        val endpoints: List<Int>,
        val message: String,
        val success: Boolean
    )

    fun discover(context: Context): Result {
        val system = WirelessAdb.readSystemEnabled(context)
        if (system == false) {
            return Result(
                emptyList(),
                "Wireless debugging is off. Turn it on first, then scan the loopback ADB endpoint.",
                false
            )
        }

        val cached = WirelessAdb.cachedEndpoint(context)
        val cachedPort = cached?.substringAfterLast(':', "")?.toIntOrNull()
        if (cachedPort != null && cachedPort in 1..65535 && handshake(127, cachedPort) != null) {
            return Result(
                listOf(cachedPort),
                "Cached wireless debugging endpoint still answers the ADB handshake: 127.0.0.1:$cachedPort",
                true
            )
        }

        val fromProc = listeningLoopbackPorts()
        val openPorts = if (fromProc.isNotEmpty()) fromProc else scanLoopbackPorts()
        if (openPorts.isEmpty()) {
            return Result(
                emptyList(),
                "No listening loopback port answered. Turn on Wireless debugging in Android settings, then try again. " +
                    "MAX does not pair devices or enter pairing codes.",
                false
            )
        }

        val found = probeCandidates(openPorts)
        if (found.isEmpty()) {
            return Result(
                emptyList(),
                "Saw ${openPorts.size} listening loopback port(s), but none replied with an ADB handshake. " +
                    "Wireless debugging may be off or adbd has not started its port yet.",
                false
            )
        }
        val best = found.first()
        WirelessAdb.rememberEndpoint(context, "127.0.0.1:$best")
        val list = found.joinToString(", ") { "127.0.0.1:$it" }
        return Result(
            found,
            "Found ADB wireless endpoint(s): $list. This only discovers the port; it does not pair or authorize a host.",
            true
        )
    }

    /**
     * Reads Linux's local TCP table when Android allows it. Any listening
     * socket that can be reached on loopback is a candidate. Failure simply
     * falls back to the socket scan.
     */
    private fun listeningLoopbackPorts(): List<Int> {
        val result = ArrayList<Int>()
        for (path in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val file = File(path)
            if (!file.canRead()) continue
            runCatching {
                file.forEachLine { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size < 4 || parts[0] == "sl") return@forEachLine
                    val state = parts[3]
                    if (!state.equals("0A", ignoreCase = true)) return@forEachLine
                    val local = parts[1]
                    val colon = local.lastIndexOf(':')
                    if (colon <= 0) return@forEachLine
                    val port = local.substring(colon + 1).toIntOrNull(16) ?: return@forEachLine
                    if (port in LOW_FIRST..LAST_PORT) result.add(port)
                }
            }
        }
        return result.distinct().sorted()
    }

    /**
     * Fallback: connect to closed loopback ports fails immediately with
     * ECONNREFUSED, so a parallel sweep of the ephemeral range is fast. The
     * low range is only checked when the ephemeral range is completely empty.
     */
    private fun scanLoopbackPorts(): List<Int> {
        val ephemeral = scanRange(EPHEMERAL_FIRST, LAST_PORT)
        return if (ephemeral.isNotEmpty()) ephemeral else scanRange(LOW_FIRST, EPHEMERAL_FIRST - 1)
    }

    private fun scanRange(first: Int, last: Int): List<Int> {
        val open = Collections.synchronizedList(ArrayList<Int>())
        val pool = Executors.newFixedThreadPool(24)
        val count = last - first + 1
        val slice = ((count + 23) / 24).coerceAtLeast(1)
        var start = first
        while (start <= last) {
            val from = start
            val to = minOf(last, start + slice - 1)
            pool.execute {
                for (port in from..to) {
                    if (Thread.currentThread().isInterrupted) return@execute
                    if (portOpen(port)) open.add(port)
                }
            }
            start += slice
        }
        pool.shutdown()
        runCatching { pool.awaitTermination(SCAN_BUDGET_MS, TimeUnit.MILLISECONDS) }
        pool.shutdownNow()
        return synchronized(open) { open.distinct().sorted() }
    }

    private fun portOpen(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
            true
        }
    } catch (error: Exception) {
        false
    }

    private fun probeCandidates(ports: List<Int>): List<Int> {
        if (ports.isEmpty()) return emptyList()
        val found = Collections.synchronizedList(ArrayList<Int>())
        val pool = Executors.newFixedThreadPool(minOf(16, ports.size))
        for (port in ports) {
            pool.execute {
                if (!Thread.currentThread().isInterrupted && handshake(127, port) != null) {
                    found.add(port)
                }
            }
        }
        pool.shutdown()
        runCatching { pool.awaitTermination(PROBE_BUDGET_MS, TimeUnit.MILLISECONDS) }
        pool.shutdownNow()
        return synchronized(found) { found.sorted() }
    }

    /** Returns the reply command name when the port answers as adbd. */
    private fun handshake(octet: Int, port: Int): String? {
        if (octet != 127) return null
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_CONNECT_MS)
                socket.soTimeout = PROBE_READ_MS
                val banner = byteArrayOf(
                    'h'.code.toByte(), 'o'.code.toByte(), 's'.code.toByte(),
                    't'.code.toByte(), ':'.code.toByte(), ':'.code.toByte(), 0
                )
                var checksum = 0
                for (byte in banner) checksum += (byte.toInt() and 0xff)
                val hello = ByteBuffer.allocate(24 + banner.size)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(A_CNXN)
                    .putInt(ADB_VERSION)
                    .putInt(MAX_DATA)
                    .putInt(banner.size)
                    .putInt(checksum)
                    .putInt(A_CNXN.inv())
                    .put(banner)
                    .array()
                socket.getOutputStream().write(hello)
                socket.getOutputStream().flush()
                val header = readFully(socket.getInputStream(), 24) ?: return null
                val reply = ByteBuffer.wrap(header, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
                val command = reply.getInt(0)
                val magic = reply.getInt(20)
                if (magic != command.inv()) return null
                when (command) {
                    A_STLS -> "STLS"
                    A_CNXN -> "CNXN"
                    else -> null
                }
            }
        } catch (error: Exception) {
            null
        }
    }

    private fun readFully(input: InputStream, length: Int): ByteArray? {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return buffer
    }
}
