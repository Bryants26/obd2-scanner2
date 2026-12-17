package com.obdscanner.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FreezeFrame(val triggerCode: String, val values: List<Pair<PidDef, Double>>)

data class ScanResult(
    val timestamp: Date,
    val vin: String?,
    val adapter: String,
    val protocol: String,
    val batteryVolts: Double?,
    val codes: List<FoundCode>,
    val readiness: Readiness?,
    val freezeFrame: FreezeFrame?,
    val insights: List<Insight>,
)

/** High-level diagnostic operations on top of [Elm327]. Call from a background thread. */
class Scanner(val elm: Elm327) {
    var supportedPids: Set<Int> = emptySet()
        private set

    fun connect() {
        elm.initialize()
        supportedPids = try { readSupportedPids() } catch (_: Exception) { emptySet() }
    }

    fun batteryVoltage(): Double? = try {
        Regex("(\\d+(?:\\.\\d+)?)\\s*V", RegexOption.IGNORE_CASE).find(elm.sendRaw("ATRV"))
            ?.groupValues?.get(1)?.toDouble()
    } catch (_: Exception) { null }

    fun readSupportedPids(): Set<Int> {
        val supported = HashSet<Int>()
        var base = 0x00
        while (base <= 0xE0) {
            val msgs = elm.query(0x01, base)
            if (msgs.isEmpty()) break
            var mask = 0L
            for (m in msgs) if (m.size >= 4) {
                mask = mask or ((m[0].toLong() shl 24) or (m[1].toLong() shl 16) or (m[2].toLong() shl 8) or m[3].toLong())
            }
            for (i in 0 until 32) if (mask and (1L shl (31 - i)) != 0L) supported += base + i + 1
            if ((base + 0x20) !in supported) break
            base += 0x20
        }
        return supported
    }

    fun readCodes(mode: Int): List<String> =
        elm.query(mode, timeoutMs = 8_000).flatMap { parseDtcPayload(it) }.distinct()

    fun readAllCodes(): List<FoundCode> {
        val result = ArrayList<FoundCode>()
        readCodes(0x03).forEach { result += FoundCode(it, CodeStatus.STORED) }
        readCodes(0x07).forEach { c -> if (result.none { it.code == c }) result += FoundCode(c, CodeStatus.PENDING) }
        // Mode 0A (permanent) is only on 2010+ vehicles; older cars simply don't answer.
        try { readCodes(0x0A).forEach { result += FoundCode(it, CodeStatus.PERMANENT) } } catch (_: ElmException) { }
        return result
    }

    /** Erases stored/pending codes, freeze frame and readiness status (mode 04). */
    fun clearCodes(): Boolean {
        val text = elm.sendRaw("04", 8_000)
        return parseMessages(text).any { it.isNotEmpty() && it[0] == 0x44 }
    }

    fun readiness(): Readiness? {
        val msgs = elm.query(0x01, 0x01).mapNotNull { decodeReadiness(it) }
        if (msgs.isEmpty()) return null
        // With several ECUs answering, use the engine ECU (the one with the most monitors) and merge MIL/count.
        val main = msgs.maxBy { r -> r.monitors.count { it.available } }
        return main.copy(milOn = msgs.any { it.milOn }, dtcCount = msgs.sumOf { it.dtcCount })
    }

    fun readPid(pid: Int): Double? {
        val payload = elm.query(0x01, pid).firstOrNull() ?: return null
        return Pids.decode(pid, payload)
    }

    fun freezeFrame(): FreezeFrame? {
        val dtcPayload = try { elm.query(0x02, 0x02, "00").firstOrNull() } catch (_: ElmException) { null } ?: return null
        // payload = [frame, A, B]
        if (dtcPayload.size < 3 || (dtcPayload[1] == 0 && dtcPayload[2] == 0)) return null
        val code = decodeDtc(dtcPayload[1], dtcPayload[2])
        val values = ArrayList<Pair<PidDef, Double>>()
        for (pid in Pids.freezeFramePids) {
            if (supportedPids.isNotEmpty() && pid !in supportedPids) continue
            val p = try { elm.query(0x02, pid, "00").firstOrNull() } catch (_: ElmException) { null } ?: continue
            if (p.size < 2) continue
            val v = Pids.decode(pid, p.copyOfRange(1, p.size)) ?: continue
            values += Pids[pid]!! to v
        }
        return FreezeFrame(code, values)
    }

    fun vin(): String? {
        val msgs = try { elm.query(0x09, 0x02, timeoutMs = 8_000) } catch (_: ElmException) { return null }
        if (msgs.isEmpty()) return null
        val text = msgs.flatMap { it.drop(1) }
            .filter { it in 0x30..0x39 || it in 0x41..0x5A }
            .map { it.toChar() }
            .joinToString("")
        return if (text.length >= 17) text.takeLast(17) else text.ifEmpty { null }
    }

    /** Reads everything needed for a full diagnostic report. */
    fun fullScan(): ScanResult {
        val volts = batteryVoltage()
        val codes = readAllCodes()
        val readiness = try { readiness() } catch (_: ElmException) { null }
        val freeze = freezeFrame()
        return ScanResult(
            timestamp = Date(),
            vin = vin(),
            adapter = elm.adapterVersion,
            protocol = elm.protocolName,
            batteryVolts = volts,
            codes = codes,
            readiness = readiness,
            freezeFrame = freeze,
            insights = DtcAnalyzer.analyze(codes, readiness, volts),
        )
    }
}

/** Plain-text report suitable for sharing by text message or email. */
fun buildReport(r: ScanResult, units: Units = Units.IMPERIAL): String = buildString {
    val time = SimpleDateFormat("MMM d, yyyy h:mm a", Locale.US).format(r.timestamp)
    appendLine("OBD2 DIAGNOSTIC REPORT")
    appendLine("Date: $time")
    appendLine("VIN: ${r.vin ?: "not reported"}")
    appendLine("Protocol: ${r.protocol}")
    if (r.adapter.isNotBlank()) appendLine("Adapter: ${r.adapter}")
    r.batteryVolts?.let { appendLine("Battery: %.1f V".format(it)) }
    r.readiness?.let { appendLine("Check Engine light: ${if (it.milOn) "ON" else "OFF"}") }
    appendLine()
    appendLine("TROUBLE CODES (${r.codes.size})")
    if (r.codes.isEmpty()) appendLine("  None found")
    for (c in r.codes) {
        val i = c.info
        appendLine("- ${i.code} [${c.status.label}] - ${i.description}")
        appendLine("    Severity: ${i.severity.label}. ${i.severity.meaning}")
        appendLine("    System: ${i.system}")
        appendLine("    Likely causes: ${i.causes.joinToString("; ")}")
        appendLine("    What to do: ${i.advice}")
    }
    appendLine()
    if (r.insights.isNotEmpty()) {
        appendLine("ANALYSIS")
        r.insights.forEach { appendLine("* [${it.severity.label}] ${it.title}: ${it.detail}") }
        appendLine()
    }
    r.freezeFrame?.let { f ->
        appendLine("FREEZE FRAME (conditions when ${f.triggerCode} was set)")
        f.values.forEach { (def, v) ->
            val (text, unit) = def.format(v, units)
            appendLine("  ${def.name}: $text $unit")
        }
        appendLine()
    }
    r.readiness?.let { rd ->
        appendLine("EMISSIONS READINESS MONITORS")
        rd.monitors.filter { it.available }.forEach {
            appendLine("  ${it.name}: ${if (it.complete) "Complete" else "NOT complete"}")
        }
        appendLine()
    }
    appendLine("Note: this report is informational. Have a qualified mechanic confirm before making repairs.")
}
