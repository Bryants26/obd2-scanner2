package com.obdscanner.core

import kotlin.math.roundToInt

enum class Units { IMPERIAL, METRIC }

/** A mode 01 sensor value: [decode] receives the data bytes A, B, C... */
class PidDef(
    val pid: Int,
    val name: String,
    val unit: String,
    val bytes: Int,
    val decode: (IntArray) -> Double,
) {
    fun format(value: Double, units: Units): Pair<String, String> {
        var v = value
        var u = unit
        if (units == Units.IMPERIAL) {
            when (unit) {
                "°C" -> { v = value * 9 / 5 + 32; u = "°F" }
                "km/h" -> { v = value * 0.621371; u = "mph" }
                "kPa" -> { v = value * 0.145038; u = "psi" }
            }
        }
        val text = when {
            u == "rpm" || u == "s" || u == "°F" || u == "°C" || u == "mph" || u == "km/h" -> v.roundToInt().toString()
            u == "V" -> "%.2f".format(v)
            else -> "%.1f".format(v)
        }
        return text to u
    }
}

private fun word(d: IntArray) = d[0] * 256.0 + d[1]

object Pids {
    val all: List<PidDef> = listOf(
        PidDef(0x0C, "Engine RPM", "rpm", 2) { word(it) / 4 },
        PidDef(0x0D, "Vehicle speed", "km/h", 1) { it[0].toDouble() },
        PidDef(0x05, "Coolant temperature", "°C", 1) { it[0] - 40.0 },
        PidDef(0x04, "Engine load", "%", 1) { it[0] * 100.0 / 255 },
        PidDef(0x11, "Throttle position", "%", 1) { it[0] * 100.0 / 255 },
        PidDef(0x06, "Short term fuel trim B1", "%", 1) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x07, "Long term fuel trim B1", "%", 1) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x08, "Short term fuel trim B2", "%", 1) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x09, "Long term fuel trim B2", "%", 1) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x0B, "Intake manifold pressure", "kPa", 1) { it[0].toDouble() },
        PidDef(0x0F, "Intake air temperature", "°C", 1) { it[0] - 40.0 },
        PidDef(0x10, "Mass air flow", "g/s", 2) { word(it) / 100 },
        PidDef(0x0E, "Timing advance", "°", 1) { it[0] / 2.0 - 64 },
        PidDef(0x2F, "Fuel level", "%", 1) { it[0] * 100.0 / 255 },
        PidDef(0x42, "Control module voltage", "V", 2) { word(it) / 1000 },
        PidDef(0x46, "Ambient air temperature", "°C", 1) { it[0] - 40.0 },
        PidDef(0x5C, "Engine oil temperature", "°C", 1) { it[0] - 40.0 },
        PidDef(0x33, "Barometric pressure", "kPa", 1) { it[0].toDouble() },
        PidDef(0x1F, "Run time since start", "s", 2) { word(it) },
    )

    private val byPid = all.associateBy { it.pid }

    operator fun get(pid: Int): PidDef? = byPid[pid]

    fun decode(pid: Int, data: IntArray): Double? {
        val def = byPid[pid] ?: return null
        if (data.size < def.bytes) return null
        return def.decode(data)
    }

    /** PIDs saved in a freeze frame that we show to the user. */
    val freezeFramePids = listOf(0x05, 0x0C, 0x0D, 0x04, 0x06, 0x07, 0x0B, 0x11, 0x0F)
}

data class MonitorStatus(val name: String, val available: Boolean, val complete: Boolean)

data class Readiness(
    val milOn: Boolean,
    val dtcCount: Int,
    val compressionIgnition: Boolean,
    val monitors: List<MonitorStatus>,
) {
    val incomplete: List<MonitorStatus> get() = monitors.filter { it.available && !it.complete }
}

/** Decodes mode 01 PID 01 (monitor status since DTCs cleared): bytes A B C D. */
fun decodeReadiness(p: IntArray): Readiness? {
    if (p.size < 4) return null
    val (a, b, c, d) = p
    val diesel = b and 0x08 != 0
    val monitors = ArrayList<MonitorStatus>()
    val common = listOf("Misfire", "Fuel system", "Comprehensive components")
    common.forEachIndexed { i, name ->
        monitors += MonitorStatus(name, b and (1 shl i) != 0, b and (1 shl (i + 4)) == 0)
    }
    val names = if (diesel) {
        listOf("NMHC catalyst", "NOx/SCR aftertreatment", null, "Boost pressure", null, "Exhaust gas sensor", "PM filter", "EGR/VVT system")
    } else {
        listOf("Catalyst", "Heated catalyst", "Evaporative system", "Secondary air system", "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "EGR/VVT system")
    }
    names.forEachIndexed { i, name ->
        if (name != null) monitors += MonitorStatus(name, c and (1 shl i) != 0, d and (1 shl i) == 0)
    }
    return Readiness(a and 0x80 != 0, a and 0x7F, diesel, monitors)
}
