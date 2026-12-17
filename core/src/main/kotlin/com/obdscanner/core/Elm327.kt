package com.obdscanner.core

/** Raised when the adapter link (Bluetooth socket / BLE) fails or times out. */
class TransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Raised when the adapter answers but the vehicle or adapter reports an error. */
class ElmException(message: String) : Exception(message)

/**
 * A byte pipe to an ELM327-compatible adapter. Implemented on Android for
 * Bluetooth Classic (SPP) and Bluetooth Low Energy, plus the demo simulator.
 * All calls are blocking and must be made off the UI thread.
 */
interface ObdTransport {
    fun write(data: ByteArray)

    /** Returns bytes that arrive within [timeoutMs], or an empty array if none. */
    fun read(timeoutMs: Long): ByteArray

    fun clearInput()

    fun close()
}

val OBD_PROTOCOLS = mapOf(
    "0" to "Automatic",
    "1" to "SAE J1850 PWM (Ford)",
    "2" to "SAE J1850 VPW (GM)",
    "3" to "ISO 9141-2",
    "4" to "ISO 14230-4 KWP (5 baud init)",
    "5" to "ISO 14230-4 KWP (fast init)",
    "6" to "ISO 15765-4 CAN (11 bit, 500 kbaud)",
    "7" to "ISO 15765-4 CAN (29 bit, 500 kbaud)",
    "8" to "ISO 15765-4 CAN (11 bit, 250 kbaud)",
    "9" to "ISO 15765-4 CAN (29 bit, 250 kbaud)",
    "A" to "SAE J1939 CAN",
    "B" to "User1 CAN",
    "C" to "User2 CAN",
)

private val VEHICLE_ERRORS = listOf(
    "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS INIT", "BUS BUSY",
    "FB ERROR", "DATA ERROR", "BUFFER FULL", "STOPPED",
)

private val FRAME_LINE = Regex("^([0-9A-F]):([0-9A-F]*)$")
private val LENGTH_LINE = Regex("^[0-9A-F]{3}$")
private val HEX_LINE = Regex("^(?:[0-9A-F]{2})+$")

/**
 * Splits raw ELM327 output (headers off) into OBD messages.
 * Handles single-frame lines and ISO-TP multi-frame output such as:
 * ```
 * 00A
 * 0: 43 04 01 71 01 74
 * 1: 03 00 04 20 00 00 00
 * ```
 * Each message is returned as unsigned byte values (0..255).
 */
fun parseMessages(text: String): List<IntArray> {
    class Msg(val expectedLen: Int?) { val data = ArrayList<Int>() }

    val messages = ArrayList<Msg>()
    var current: Msg? = null
    var pendingLen: Int? = null

    for (raw in text.split('\r', '\n')) {
        val line = raw.trim().uppercase().replace(" ", "")
        if (line.isEmpty() || line.startsWith("SEARCHING")) continue

        val frame = FRAME_LINE.matchEntire(line)
        if (frame != null) {
            val index = frame.groupValues[1].toInt(16)
            val hex = frame.groupValues[2]
            val cur = current
            val full = cur?.expectedLen != null && cur.data.size >= cur.expectedLen
            if (cur == null || (index == 0 && (cur.expectedLen == null || full))) {
                current = Msg(pendingLen).also { messages.add(it) }
                pendingLen = null
            }
            if (hex.length % 2 == 0) current!!.data.addAll(hexToInts(hex))
            continue
        }
        if (LENGTH_LINE.matches(line)) {
            pendingLen = line.toInt(16)
            current = null
            continue
        }
        if (HEX_LINE.matches(line)) {
            current = null
            messages.add(Msg(null).also { it.data.addAll(hexToInts(line)) })
        }
        // Anything else (OK, NO DATA, errors, prompts) is ignored here.
    }

    return messages.map { m ->
        val list = if (m.expectedLen != null) m.data.take(m.expectedLen) else m.data
        list.toIntArray()
    }
}

private fun hexToInts(hex: String): List<Int> = hex.chunked(2).map { it.toInt(16) }

/** Talks the ELM327 AT/OBD command language over an [ObdTransport]. */
class Elm327(
    private val transport: ObdTransport,
    private val log: (direction: String, text: String) -> Unit = { _, _ -> },
) {
    var adapterVersion: String = ""
        private set
    var protocolNumber: String = "?"
        private set
    val protocolName: String get() = OBD_PROTOCOLS[protocolNumber] ?: "Unknown"
    var isCan: Boolean = true
        private set

    @Synchronized
    fun sendRaw(command: String, timeoutMs: Long = 5_000): String {
        transport.clearInput()
        log(">>", command)
        transport.write("$command\r".toByteArray(Charsets.US_ASCII))
        val text = readUntilPrompt(timeoutMs).replace("\u0000", "")
        log("<<", text.trim())
        return text
    }

    private fun readUntilPrompt(timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = StringBuilder()
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw TransportException("Timed out waiting for the OBD2 adapter to respond.")
            val chunk = transport.read(minOf(remaining, 100))
            if (chunk.isNotEmpty()) {
                buf.append(String(chunk, Charsets.ISO_8859_1))
                val prompt = buf.indexOf(">")
                if (prompt >= 0) return buf.substring(0, prompt)
            }
        }
    }

    /** Resets the adapter, configures it, and auto-detects the vehicle protocol. */
    fun initialize(protocol: String = "0") {
        try { // wake up / flush any half-typed command
            transport.write("\r".toByteArray())
            readUntilPrompt(1_500)
        } catch (_: TransportException) {
        }

        val reset = sendRaw("ATZ", 6_000)
        adapterVersion = Regex("ELM327\\s*v?([\\w.]+)", RegexOption.IGNORE_CASE)
            .find(reset)?.let { "ELM327 v${it.groupValues[1]}" }
            ?: reset.lines().lastOrNull { it.isNotBlank() }?.trim().orEmpty()

        // Echo off, linefeeds off, spaces on, headers off, adaptive timing.
        for (cmd in listOf("ATE0", "ATL0", "ATS1", "ATH0", "ATAT1")) sendRaw(cmd)
        sendRaw("ATSP$protocol")

        // First OBD request triggers the protocol search, which can take several seconds.
        val probe = sendRaw("0100", 20_000).uppercase()
        val answered = parseMessages(probe).any { it.size >= 2 && it[0] == 0x41 }
        if (!answered) {
            throw ElmException(
                "The adapter is working, but the vehicle did not answer. " +
                    "Turn the ignition ON (or start the engine) and try again."
            )
        }

        val dp = sendRaw("ATDPN").trim().uppercase()
        protocolNumber = dp.lastOrNull()?.toString() ?: "?"
        isCan = protocolNumber in setOf("6", "7", "8", "9", "A", "B", "C")
    }

    /**
     * Sends an OBD request (e.g. mode 0x01 pid 0x0C) and returns each responding
     * ECU's payload with the response-mode byte (and PID, if given) removed.
     * Returns an empty list for NO DATA.
     */
    fun query(mode: Int, pid: Int? = null, extra: String = "", timeoutMs: Long = 5_000): List<IntArray> {
        val cmd = "%02X".format(mode) + (pid?.let { "%02X".format(it) } ?: "") + extra
        val text = sendRaw(cmd, timeoutMs)
        val responseMode = mode + 0x40
        val result = parseMessages(text).mapNotNull { m ->
            when {
                m.isEmpty() || m[0] != responseMode -> null
                pid == null -> m.copyOfRange(1, m.size)
                m.size >= 2 && m[1] == pid -> m.copyOfRange(2, m.size)
                else -> null
            }
        }
        if (result.isEmpty()) {
            val upper = text.uppercase()
            VEHICLE_ERRORS.firstOrNull { it in upper }?.let {
                throw ElmException("Vehicle communication error ($it). Check the ignition is ON and the adapter is seated.")
            }
        }
        return result
    }
}
