package com.aura.live.adb

import com.aura.live.core.AppSettings
import com.aura.live.data.Logs
import java.io.EOFException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Locale

/** One device reported by an adb server. */
data class AdbDevice(val serial: String, val state: String) {
    val isOnline: Boolean get() = state == "device"
}

class AdbException(message: String) : Exception(message)

/**
 * A small, honest adb smart-socket client.
 *
 * MAX talks to an existing adb *server* over TCP using the documented
 * `AAAA`-length protocol: `host:devices`, `host:transport:<serial>` and
 * `shell:<command>`. It does not ship adbd, does not pair with a device, and
 * cannot grant itself privileges it does not already have through that server.
 * The server authenticates with the device; MAX only drives it.
 */
object AdbBridge {

    fun deviceList(settings: AppSettings, timeoutMs: Int = 4_000): List<AdbDevice> =
        AdbClient(settings.safeAdbHost, settings.safeAdbPort).devices(timeoutMs)

    /** Human-readable status used by both the voice tool and Settings. */
    fun status(settings: AppSettings, timeoutMs: Int = 4_000): Pair<String, Boolean> {
        if (!settings.adbEnabled) {
            return "ADB bridge is off. Turn it on in Settings, Privacy and access, ADB bridge." to false
        }
        val where = "${settings.safeAdbHost}:${settings.safeAdbPort}"
        return try {
            val devices = deviceList(settings, timeoutMs)
            val body = if (devices.isEmpty()) {
                "No devices are attached to that server."
            } else {
                devices.joinToString("\n") { "- ${it.serial} (${it.state})" }
            }
            "ADB bridge is on. Server $where.\n$body" to true
        } catch (error: Exception) {
            "ADB bridge cannot reach $where: ${error.message ?: "connection failed"}" to false
        }
    }

    fun shellText(
        settings: AppSettings,
        serial: String,
        command: String,
        timeoutMs: Int = 15_000
    ): Pair<String, Boolean> {
        if (!settings.adbEnabled) {
            return "ADB bridge is off. Turn it on in Settings, Privacy and access, ADB bridge." to false
        }
        return try {
            val clean = AdbGuard.check(command)
            val target = serial.trim().ifBlank {
                deviceList(settings, 4_000).firstOrNull { it.isOnline }?.serial
                    ?: throw AdbException("No online ADB device is attached")
            }
            val output = AdbClient(settings.safeAdbHost, settings.safeAdbPort)
                .shell(target, clean, timeoutMs)
                .trim()
            val body = output.ifBlank { "(no output)" }.take(6_000)
            "[ADB shell on $target]\n$body" to true
        } catch (error: Exception) {
            "${error.message ?: "ADB command failed"}" to false
        }
    }

    fun connectText(settings: AppSettings, address: String): Pair<String, Boolean> {
        if (!settings.adbEnabled) {
            return "ADB bridge is off. Turn it on in Settings, Privacy and access, ADB bridge." to false
        }
        return try {
            val clean = AdbGuard.checkAddress(address)
            val message = AdbClient(settings.safeAdbHost, settings.safeAdbPort)
                .connect(clean)
                .trim()
                .ifBlank { "Connected to $clean" }
            val failed = message.lowercase(Locale.US).let {
                it.startsWith("failed") || it.contains("unable") ||
                    it.contains("cannot") || it.contains("refused")
            }
            message to !failed
        } catch (error: Exception) {
            "${error.message ?: "ADB connect failed"}" to false
        }
    }

    fun disconnectText(settings: AppSettings, address: String): Pair<String, Boolean> {
        if (!settings.adbEnabled) {
            return "ADB bridge is off. Turn it on in Settings, Privacy and access, ADB bridge." to false
        }
        return try {
            val clean = address.trim()
            val message = AdbClient(settings.safeAdbHost, settings.safeAdbPort)
                .disconnect(clean)
                .trim()
                .ifBlank { "Disconnected" }
            message to true
        } catch (error: Exception) {
            "${error.message ?: "ADB disconnect failed"}" to false
        }
    }

    /**
     * Allowlist-only shell guard: the bridge is for a few read-only diagnostic
     * queries, not for a general shell. Only strict `getprop <property>` is
     * accepted. All shell metacharacters and every other command are refused
     * before anything is sent to the adb server.
     */
    object AdbGuard {
        private val PROPERTY_NAME = Regex("^[A-Za-z0-9._-]+$")
        private val SHELL_META = mapOf(
            ';' to "';'",
            '&' to "'&'",
            '|' to "'|'",
            '$' to "'$'",
            '`' to "backtick",
            '>' to "'>'",
            '<' to "'<'",
            '(' to "'('",
            ')' to "')'",
            '\n' to "newline",
            '\r' to "carriage return",
            '\u0000' to "NUL"
        )

        fun checkAddress(address: String): String {
            val clean = address.trim()
            if (clean.isEmpty()) throw AdbException("No ADB address was provided")
            if (clean.length > 120) throw AdbException("ADB address is too long")
            if (!Regex("^[A-Za-z0-9._:\\[\\]-]+$").matches(clean) || !clean.contains(':')) {
                throw AdbException("ADB address must look like host:port")
            }
            return clean
        }

        fun check(command: String): String {
            val clean = command.trim()
            if (clean.isEmpty()) reject("empty command")
            if (clean.length > 500) reject("command is too long")

            val meta = clean.firstNotNullOfOrNull { SHELL_META[it] }
            if (meta != null) reject("shell metacharacter $meta is not allowed")

            val parts = clean.split(Regex("[ \\t]+")).filter { it.isNotEmpty() }
            val name = parts.firstOrNull().orEmpty()
            if (name != "getprop") {
                reject("command '${name.filter { it.isLetterOrDigit() || it in "._-" }.take(32).ifEmpty { "?" }}' is not on the allowlist")
            }
            if (parts.size < 2) reject("getprop requires exactly one property name")
            if (parts.size > 2) reject("getprop accepts only one property name")
            val property = parts[1]
            if (!PROPERTY_NAME.matches(property)) {
                reject("invalid getprop property name")
            }
            return "getprop $property"
        }

        private fun reject(reason: String): Nothing {
            Logs.add("adb", "blocked command: $reason")
            throw AdbException("ADB command blocked by MAX's allowlist guard: $reason")
        }
    }
}

class AdbClient(private val host: String, private val port: Int) {

    fun devices(timeoutMs: Int): List<AdbDevice> = withSocket(timeoutMs) { socket ->
        send(socket, "host:devices")
        expectOkay(socket)
        readPayload(socket).lineSequence()
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                val parts = trimmed.split('\t')
                if (parts.size >= 2) AdbDevice(parts[0], parts[1]) else null
            }
            .toList()
    }

    fun shell(serial: String, command: String, timeoutMs: Int): String =
        withSocket(timeoutMs) { socket ->
            send(socket, "host:transport:$serial")
            expectOkay(socket)
            send(socket, "shell:$command")
            expectOkay(socket)
            readStream(socket, 64_000)
        }

    fun connect(address: String): String = hostCommand("host:connect:$address")

    fun disconnect(address: String): String = hostCommand("host:disconnect:$address")

    private fun hostCommand(request: String): String =
        withSocket(10_000) { socket ->
            send(socket, request)
            expectOkay(socket)
            readPayload(socket)
        }

    private fun <T> withSocket(timeoutMs: Int, block: (Socket) -> T): T {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            return block(socket)
        } catch (error: SocketTimeoutException) {
            throw AdbException("ADB server did not answer in time")
        } catch (error: ConnectException) {
            throw AdbException(
                "Nothing is listening at $host:$port. Start an adb server there or change the address."
            )
        } catch (error: java.net.UnknownHostException) {
            throw AdbException("Unknown ADB host: $host")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun send(socket: Socket, request: String) {
        val bytes = request.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > 0xFFFF) throw AdbException("ADB request is too long")
        val header = String.format(Locale.US, "%04X", bytes.size)
            .toByteArray(StandardCharsets.US_ASCII)
        val out = socket.getOutputStream()
        out.write(header)
        out.write(bytes)
        out.flush()
    }

    private fun expectOkay(socket: Socket) {
        val status = readFully(socket.getInputStream(), 4)
            .toString(StandardCharsets.US_ASCII)
        when (status) {
            "OKAY" -> Unit
            "FAIL" -> {
                val message = runCatching {
                    readPayload(socket)
                }.getOrDefault("ADB request failed")
                throw AdbException(message.ifBlank { "ADB request failed" })
            }
            else -> throw AdbException("Unexpected ADB response: $status")
        }
    }

    private fun readPayload(socket: Socket): String {
        val length = readHexLength(socket.getInputStream())
        if (length == 0) return ""
        return String(readFully(socket.getInputStream(), length), StandardCharsets.UTF_8)
    }

    private fun readHexLength(input: InputStream): Int {
        val raw = readFully(input, 4).toString(StandardCharsets.US_ASCII)
        return raw.toIntOrNull(16) ?: throw AdbException("Bad ADB length: $raw")
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) throw EOFException("ADB stream ended early")
            offset += read
        }
        return buffer
    }

    private fun readStream(socket: Socket, limit: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        try {
            while (out.size() < limit) {
                val read = socket.getInputStream().read(buffer)
                if (read < 0) break
                out.write(buffer, 0, minOf(read, limit - out.size()))
            }
        } catch (_: SocketTimeoutException) {
            // A long-running shell command still has useful output; report it.
        }
        return out.toString("UTF-8")
    }
}
