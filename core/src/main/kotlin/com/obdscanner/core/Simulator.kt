package com.obdscanner.core

import kotlin.math.sin

/**
 * A pretend ELM327 + car (CAN protocol) for Demo mode and tests.
 * It has a lean condition on both banks, a cylinder 2 misfire and a weak catalytic converter.
 */
class SimulatorTransport : ObdTransport {
    private val out = StringBuilder()
    private val pending = StringBuilder()
    private val start = System.currentTimeMillis()

    var stored = mutableListOf("P0171", "P0174", "P0302", "P0420")
    var pendingCodes = mutableListOf("P0455")
    var permanent = mutableListOf("P0420")
    private var monitorsReset = false
    private var spaces = true

    private val pidValues: Map<Int, () -> IntArray> = mapOf(
        0x04 to { intArrayOf(wave(60, 30)) },
        0x05 to { intArrayOf(40 + 90) }, // 90 °C
        0x06 to { intArrayOf(128 + wave(14, 6)) },
        0x07 to { intArrayOf(128 + 18) }, // +14% LTFT: lean
        0x08 to { intArrayOf(128 + wave(12, 6)) },
        0x09 to { intArrayOf(128 + 17) },
        0x0B to { intArrayOf(wave(35, 10)) },
        0x0C to { val rpm = (750 + wave(900, 650)) * 4; intArrayOf(rpm shr 8, rpm and 0xFF) },
        0x0D to { intArrayOf(wave(55, 30)) },
        0x0E to { intArrayOf(128 + 24) },
        0x0F to { intArrayOf(40 + 32) },
        0x10 to { val maf = wave(900, 500); intArrayOf(maf shr 8, maf and 0xFF) },
        0x11 to { intArrayOf(wave(45, 25)) },
        0x1F to { val s = ((System.currentTimeMillis() - start) / 1000).toInt(); intArrayOf(s shr 8, s and 0xFF) },
        0x2F to { intArrayOf(158) },
        0x33 to { intArrayOf(101) },
        0x42 to { val mv = 14_100 + wave(0, 150); intArrayOf(mv shr 8, mv and 0xFF) },
        0x46 to { intArrayOf(40 + 29) },
        0x5C to { intArrayOf(40 + 98) },
    )

    private fun wave(center: Int, amplitude: Int): Int {
        val t = (System.currentTimeMillis() - start) / 1000.0
        return (center + amplitude * sin(t / 2.5)).toInt().coerceIn(0, 65535)
    }

    override fun write(data: ByteArray) {
        synchronized(this) {
            pending.append(String(data, Charsets.US_ASCII))
            while (true) {
                val cr = pending.indexOf("\r")
                if (cr < 0) break
                val cmd = pending.substring(0, cr).trim().uppercase().replace(" ", "")
                pending.delete(0, cr + 1)
                val reply = if (cmd.isEmpty()) "" else handle(cmd)
                out.append(reply).append("\r\r>")
            }
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        synchronized(this) {
            if (out.isNotEmpty()) {
                val bytes = out.toString().toByteArray(Charsets.ISO_8859_1)
                out.clear()
                return bytes
            }
        }
        Thread.sleep(minOf(timeoutMs, 5))
        return ByteArray(0)
    }

    override fun clearInput() { synchronized(this) { out.clear() } }

    override fun close() {}

    private fun hex(bytes: List<Int>) = bytes.joinToString(if (spaces) " " else "") { "%02X".format(it) }

    /** Formats like a real ELM327 on CAN with headers off (multi-frame when > 7 bytes). */
    private fun can(bytes: List<Int>): String {
        if (bytes.size <= 7) return hex(bytes)
        val sb = StringBuilder("%03X".format(bytes.size))
        var index = 0
        var pos = 0
        while (pos < bytes.size) {
            val n = if (index == 0) 6 else 7
            val chunk = bytes.subList(pos, minOf(pos + n, bytes.size)).toMutableList()
            while (index > 0 && chunk.size < 7) chunk += 0x00
            sb.append("\r").append("%X: ".format(index % 16)).append(hex(chunk))
            pos += n
            index++
        }
        return sb.toString()
    }

    private fun encode(code: String): List<Int> {
        val letter = "PCBU".indexOf(code[0])
        val a = (letter shl 6) or (code[1].digitToInt() shl 4) or code[2].digitToInt(16)
        return listOf(a, code.substring(3).toInt(16))
    }

    private fun supportMask(base: Int): List<Int> {
        var mask = 0L
        for (pid in pidValues.keys + listOf(0x01, 0x20, 0x40)) {
            if (pid in base + 1..base + 32) mask = mask or (1L shl (31 - (pid - base - 1)))
        }
        return listOf(24, 16, 8, 0).map { ((mask shr it) and 0xFF).toInt() }
    }

    private fun handle(cmd: String): String {
        if (cmd.startsWith("AT")) {
            return when {
                cmd == "ATZ" || cmd == "ATWS" -> "ELM327 v1.5"
                cmd == "ATI" -> "ELM327 v1.5"
                cmd == "ATRV" -> "12.4V"
                cmd == "ATDPN" -> "A6"
                cmd == "ATDP" -> "AUTO, ISO 15765-4 (CAN 11/500)"
                cmd == "ATS0" -> { spaces = false; "OK" }
                cmd == "ATS1" -> { spaces = true; "OK" }
                else -> "OK"
            }
        }
        if (!cmd.all { it.isDigit() || it in 'A'..'F' } || cmd.length < 2) return "?"
        val mode = cmd.substring(0, 2).toInt(16)
        val pid = if (cmd.length >= 4) cmd.substring(2, 4).toInt(16) else null
        return when (mode) {
            0x01 -> mode01(pid)
            0x02 -> mode02(pid)
            0x03 -> dtcs(0x43, stored)
            0x07 -> dtcs(0x47, pendingCodes)
            0x0A -> dtcs(0x4A, permanent)
            0x04 -> { stored.clear(); pendingCodes.clear(); monitorsReset = true; "44" }
            0x09 -> if (pid == 0x02) can(listOf(0x49, 0x02, 0x01) + "1HGCM82633A004352".map { it.code }) else "NO DATA"
            else -> "NO DATA"
        }
    }

    private fun dtcs(responseMode: Int, list: List<String>): String =
        can(listOf(responseMode, list.size) + list.flatMap { encode(it) })

    private fun mode01(pid: Int?): String {
        if (pid == null) return "?"
        if (pid in listOf(0x00, 0x20, 0x40)) return can(listOf(0x41, pid) + supportMask(pid))
        if (pid == 0x01) {
            val a = (if (stored.isNotEmpty()) 0x80 else 0) or stored.size
            val b = if (monitorsReset) 0x77 else 0x07 // spark ignition; misfire/fuel/components
            val c = 0x65 // catalyst, evap, O2, O2 heater
            val d = if (monitorsReset) 0x65 else 0x04 // evap incomplete
            return hex(listOf(0x41, 0x01, a, b, c, d))
        }
        val value = pidValues[pid] ?: return "NO DATA"
        return hex(listOf(0x41, pid) + value().toList())
    }

    private fun mode02(pid: Int?): String {
        if (pid == null || monitorsReset) return if (pid == 0x02) hex(listOf(0x42, 0x02, 0x00, 0x00, 0x00)) else "NO DATA"
        if (pid == 0x02) return hex(listOf(0x42, 0x02, 0x00) + encode("P0302"))
        val value = pidValues[pid] ?: return "NO DATA"
        return hex(listOf(0x42, pid, 0x00) + value().toList())
    }
}
