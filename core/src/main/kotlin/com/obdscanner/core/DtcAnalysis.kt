package com.obdscanner.core

enum class Severity(val label: String, val meaning: String) {
    LOW("Low", "Not urgent. Fix when convenient; usually emissions-related."),
    MODERATE("Moderate", "Have it checked soon. May hurt fuel economy, drivability, or inspection."),
    HIGH("High", "Repair soon. Continued driving can damage expensive parts."),
    CRITICAL("Critical", "Stop driving as soon as it is safe. Risk of engine damage or safety issue."),
}

enum class CodeStatus(val label: String, val explanation: String) {
    STORED("Stored", "Confirmed fault. This is what turns on the Check Engine light."),
    PENDING("Pending", "Seen once. Becomes a stored code if it happens again on another drive."),
    PERMANENT("Permanent", "Cannot be erased by a scanner. Clears itself after the car re-tests and confirms the repair."),
}

data class DtcInfo(
    val code: String,
    val description: String,
    val system: String,
    val category: String,
    val manufacturerSpecific: Boolean,
    val severity: Severity,
    val causes: List<String>,
    val advice: String,
)

data class FoundCode(val code: String, val status: CodeStatus) {
    val info: DtcInfo by lazy { DtcAnalyzer.describe(code) }
}

data class Insight(val title: String, val detail: String, val severity: Severity)

private class Knowledge(val severity: Severity, val causes: List<String>, val advice: String)

object DtcAnalyzer {

    private fun num(code: String): Int? = code.substring(1).toIntOrNull()

    private fun inRange(code: String, letter: Char, from: Int, to: Int): Boolean {
        if (code.length != 5 || code[0] != letter) return false
        val n = num(code) ?: return false
        return n in from..to
    }

    /** Cylinder number for a misfire (P0301-P0312), coil (P0351-P0362) or injector (P0201-P0212) code. */
    fun cylinderOf(code: String): Int? = when {
        inRange(code, 'P', 301, 312) -> num(code)!! - 300
        inRange(code, 'P', 351, 362) -> num(code)!! - 350
        inRange(code, 'P', 201, 212) -> num(code)!! - 200
        else -> null
    }

    fun isMisfire(code: String) = inRange(code, 'P', 300, 316)
    fun isLean(code: String) = code in setOf("P0171", "P0174", "P2187", "P2189")
    fun isRich(code: String) = code in setOf("P0172", "P0175", "P2188")
    fun isCatalyst(code: String) = inRange(code, 'P', 420, 434)
    fun isEvap(code: String) = inRange(code, 'P', 440, 457) || code == "P0496"
    fun isO2Heater(code: String) = inRange(code, 'P', 30, 38) || inRange(code, 'P', 50, 58) ||
        code in setOf("P0135", "P0141", "P0155", "P0161")
    fun isO2Sensor(code: String) = inRange(code, 'P', 130, 167) || code in setOf("P2195", "P2196", "P2270", "P2271", "P2A00")
    fun isCamCrank(code: String) = inRange(code, 'P', 10, 22) || inRange(code, 'P', 335, 349)
    fun isTransmission(code: String) = code.length == 5 && code.startsWith("P0") && code[2] in "789"

    private fun knowledge(code: String): Knowledge? {
        return when {
            code == "P0171" || code == "P0174" || code == "P2187" || code == "P2189" -> Knowledge(
                Severity.MODERATE,
                listOf(
                    "Vacuum leak (cracked hose, PCV valve/hose, intake gasket)",
                    "Dirty or failing mass air flow (MAF) sensor",
                    "Weak fuel pump, clogged fuel filter, or low fuel pressure",
                    "Exhaust leak ahead of the front O2 sensor",
                ),
                "Engine is getting too much air or too little fuel. Inspect for vacuum leaks and clean the MAF sensor first; those are the cheapest common fixes.",
            )
            code == "P0172" || code == "P0175" || code == "P2188" -> Knowledge(
                Severity.MODERATE,
                listOf(
                    "Leaking or stuck-open fuel injector",
                    "Fuel pressure too high (bad regulator)",
                    "Dirty/faulty MAF sensor or faulty coolant temp sensor",
                    "EVAP purge valve stuck open",
                ),
                "Engine is running rich. Long-term this can foul spark plugs and damage the catalytic converter.",
            )
            code == "P0300" -> Knowledge(
                Severity.HIGH,
                listOf(
                    "Worn spark plugs or plug wires",
                    "Vacuum leak or lean fuel condition",
                    "Low fuel pressure / clogged injectors",
                    "Low compression or valve problem",
                ),
                "Misfires affect several cylinders, so look for a shared cause (fuel, air, plugs). If the Check Engine light is FLASHING, stop driving: unburned fuel can overheat and destroy the catalytic converter.",
            )
            inRange(code, 'P', 301, 312) -> Knowledge(
                Severity.HIGH,
                listOf(
                    "Worn spark plug in cylinder ${cylinderOf(code)}",
                    "Failing ignition coil for cylinder ${cylinderOf(code)}",
                    "Clogged or failing fuel injector for that cylinder",
                    "Low compression (valve, head gasket, rings)",
                ),
                "Quick test: swap the coil from cylinder ${cylinderOf(code)} with a neighbor, clear codes, and drive. If the misfire moves, replace the coil. If the light is FLASHING, stop driving.",
            )
            code == "P0316" -> Knowledge(
                Severity.HIGH,
                listOf("Moisture in coils/plugs", "Low fuel pressure at start", "Worn spark plugs"),
                "Misfire right after starting. Check plugs, coils and fuel pressure.",
            )
            inRange(code, 'P', 351, 362) -> Knowledge(
                Severity.HIGH,
                listOf("Failed ignition coil", "Damaged coil connector or wiring", "Engine computer coil driver fault (rare)"),
                "Usually leads to a misfire in cylinder ${cylinderOf(code)}. Inspect the connector, then replace the coil.",
            )
            inRange(code, 'P', 200, 212) -> Knowledge(
                Severity.HIGH,
                listOf("Failed fuel injector", "Open/shorted injector wiring or connector", "Blown fuse for injector circuit"),
                "Injector electrical fault. Check the connector and wiring, then the injector resistance.",
            )
            isCatalyst(code) -> Knowledge(
                Severity.MODERATE,
                listOf(
                    "Worn-out catalytic converter",
                    "Faulty downstream (rear) O2 sensor",
                    "Exhaust leak near the O2 sensors",
                    "Earlier misfire or rich condition that damaged the converter",
                ),
                "Will fail an emissions (OBD) inspection. Fix any misfire or fuel trim codes first, then rule out an exhaust leak or bad rear O2 sensor before buying a converter.",
            )
            code == "P0455" || code == "P0457" -> Knowledge(
                Severity.LOW,
                listOf("Gas cap loose, missing, or worn seal", "Disconnected or cracked EVAP hose", "Faulty purge or vent valve"),
                "Tighten or replace the gas cap first (click it 3 times). The code may take a few drive cycles to clear by itself.",
            )
            code == "P0442" || code == "P0456" -> Knowledge(
                Severity.LOW,
                listOf("Gas cap seal worn", "Small crack in EVAP hose or charcoal canister", "Purge or vent valve leaking"),
                "Small fuel-vapor leak. Harmless to drive but will fail an OBD inspection. Start with the gas cap; a smoke test finds the rest.",
            )
            isEvap(code) -> Knowledge(
                Severity.LOW,
                listOf("Purge or vent valve/solenoid fault", "EVAP wiring or connector", "Charcoal canister", "Gas cap"),
                "Fuel vapor system problem. Not harmful to the engine, but it will fail an OBD emissions inspection.",
            )
            isO2Heater(code) -> Knowledge(
                Severity.MODERATE,
                listOf("O2 sensor heater element burned out", "Blown O2 heater fuse", "Damaged wiring near the exhaust"),
                "Replace the O2 sensor named in the code (heater failures are almost always the sensor). Check the fuse first if several heater codes appear together.",
            )
            isO2Sensor(code) -> Knowledge(
                Severity.MODERATE,
                listOf("Aging O2 sensor", "Exhaust leak near the sensor", "Wiring damage", "Actual fuel mixture problem"),
                "Check for exhaust leaks and wiring damage before replacing the sensor.",
            )
            code == "P0128" || code == "P0125" -> Knowledge(
                Severity.LOW,
                listOf("Thermostat stuck open", "Faulty coolant temperature sensor", "Low coolant level"),
                "Engine warms up too slowly. Usually a thermostat. Lower fuel economy and weak cabin heat.",
            )
            code == "P0217" -> Knowledge(
                Severity.CRITICAL,
                listOf("Low coolant / leak", "Failed water pump", "Thermostat stuck closed", "Radiator fan not working", "Blown head gasket"),
                "ENGINE IS OVERHEATING. Pull over and turn the engine off. Do not open the radiator cap while hot.",
            )
            code == "P0524" -> Knowledge(
                Severity.CRITICAL,
                listOf("Low engine oil level", "Worn oil pump or engine bearings", "Wrong oil viscosity", "Faulty oil pressure sensor"),
                "LOW OIL PRESSURE. Stop the engine and check the oil level. Running without oil pressure destroys an engine in minutes.",
            )
            inRange(code, 'P', 520, 523) -> Knowledge(
                Severity.MODERATE,
                listOf("Faulty oil pressure sensor/switch", "Wiring or connector", "Actual low oil pressure"),
                "Check the oil level first, then the sensor and its wiring.",
            )
            code == "P0219" -> Knowledge(Severity.HIGH, listOf("Engine over-revved (missed shift)", "Transmission slipping"), "Engine exceeded safe RPM. Have it checked.")
            code == "P0218" -> Knowledge(
                Severity.HIGH,
                listOf("Low transmission fluid", "Heavy towing in hot weather", "Clogged transmission cooler"),
                "Transmission is overheating. Let it cool and check the fluid.",
            )
            inRange(code, 'P', 335, 339) -> Knowledge(
                Severity.HIGH,
                listOf("Failing crankshaft position sensor", "Damaged sensor wiring", "Damaged reluctor (tone) ring"),
                "A failing crank sensor can make the engine stall or not start. Repair soon.",
            )
            inRange(code, 'P', 340, 349) -> Knowledge(
                Severity.HIGH,
                listOf("Failing camshaft position sensor", "Wiring/connector", "Timing chain or belt problem"),
                "Can cause hard starting or stalling. Repair soon.",
            )
            inRange(code, 'P', 16, 19) -> Knowledge(
                Severity.HIGH,
                listOf("Stretched timing chain or jumped timing belt", "Faulty variable valve timing (VVT) solenoid", "Low or dirty engine oil", "Faulty cam/crank sensor"),
                "Cam and crank are out of sync. Check oil level first; a stretched timing chain must be fixed before it damages the engine.",
            )
            inRange(code, 'P', 10, 22) -> Knowledge(
                Severity.MODERATE,
                listOf("Low or dirty engine oil / wrong viscosity", "Sticking VVT (oil control) solenoid", "Timing chain wear"),
                "Variable valve timing problem. Change the oil with the correct grade first; then test the VVT solenoid.",
            )
            inRange(code, 'P', 100, 103) -> Knowledge(
                Severity.MODERATE,
                listOf("Dirty MAF sensor", "Air leak between MAF and throttle body", "Clogged air filter", "MAF wiring/connector"),
                "Clean the MAF with MAF-specific cleaner and inspect the intake duct for cracks.",
            )
            inRange(code, 'P', 106, 108) -> Knowledge(
                Severity.MODERATE,
                listOf("Faulty MAP sensor", "Cracked MAP vacuum hose", "Wiring/connector"),
                "Check the MAP sensor hose and connector.",
            )
            inRange(code, 'P', 110, 118) -> Knowledge(
                Severity.MODERATE,
                listOf("Unplugged or faulty temperature sensor", "Damaged wiring/connector"),
                "Sensor electrical fault. Check the connector, then replace the sensor.",
            )
            inRange(code, 'P', 120, 123) || inRange(code, 'P', 220, 223) || code in setOf("P2135", "P2138") -> Knowledge(
                Severity.HIGH,
                listOf("Faulty throttle or pedal position sensor", "Dirty electronic throttle body", "Wiring/connector"),
                "May cause reduced power (limp mode) or poor throttle response. Repair soon.",
            )
            code in setOf("P2101", "P2111", "P2112", "P2119") -> Knowledge(
                Severity.HIGH,
                listOf("Dirty or failing electronic throttle body", "Throttle motor wiring", "Carbon buildup"),
                "Car may go into limp mode. Clean or replace the throttle body.",
            )
            code == "P0087" || inRange(code, 'P', 190, 193) || code == "P0230" -> Knowledge(
                Severity.HIGH,
                listOf("Weak fuel pump", "Clogged fuel filter", "Faulty fuel pressure sensor or regulator", "Fuel pump relay/wiring"),
                "Low fuel pressure can cause stalling and no-start. Have fuel pressure tested.",
            )
            code == "P0088" -> Knowledge(Severity.HIGH, listOf("Faulty fuel pressure regulator", "Fuel rail pressure sensor"), "Fuel pressure too high. Have it tested.")
            code == "P0299" -> Knowledge(
                Severity.MODERATE,
                listOf("Boost leak (cracked intercooler hose)", "Wastegate stuck open", "Failing turbocharger"),
                "Low boost = low power. Check intercooler hoses and clamps first.",
            )
            code == "P0234" -> Knowledge(
                Severity.HIGH,
                listOf("Wastegate stuck closed", "Boost control solenoid fault"),
                "Overboost can damage the engine. Avoid hard acceleration until repaired.",
            )
            inRange(code, 'P', 400, 405) -> Knowledge(
                Severity.MODERATE,
                listOf("Carbon-clogged EGR passages", "Stuck or faulty EGR valve", "EGR vacuum/electrical problem"),
                "Clean the EGR valve and passages; replace the valve if it is stuck. Can cause pinging/knock.",
            )
            code == "P0410" || code == "P0411" -> Knowledge(
                Severity.LOW,
                listOf("Failed secondary air pump", "Stuck check valve", "Pump relay/fuse"),
                "Emissions-only system used during cold start. Will fail an OBD inspection.",
            )
            inRange(code, 'P', 325, 334) -> Knowledge(
                Severity.MODERATE,
                listOf("Faulty knock sensor", "Wiring/connector", "Actual engine knock (low-octane fuel)"),
                "Engine may lose some power and fuel economy. Use the recommended fuel grade.",
            )
            inRange(code, 'P', 460, 463) -> Knowledge(
                Severity.LOW,
                listOf("Faulty fuel level sending unit", "Wiring/connector"),
                "Fuel gauge may read wrong. Track mileage between fill-ups until repaired.",
            )
            code == "P0480" -> Knowledge(
                Severity.HIGH,
                listOf("Failed cooling fan relay", "Cooling fan motor", "Fuse or wiring"),
                "Cooling fan may not run, which can overheat the engine in traffic. Watch the temperature gauge.",
            )
            code == "P0500" || code == "P0501" -> Knowledge(
                Severity.MODERATE,
                listOf("Faulty vehicle speed sensor", "Wiring/connector", "ABS wheel speed sensor (on some cars)"),
                "Speedometer, cruise control and shifting may misbehave.",
            )
            inRange(code, 'P', 505, 507) -> Knowledge(
                Severity.LOW,
                listOf("Dirty throttle body or idle air control valve", "Vacuum leak", "PCV valve"),
                "Clean the throttle body and check for vacuum leaks.",
            )
            code == "P0562" -> Knowledge(
                Severity.MODERATE,
                listOf("Weak or failing battery", "Failing alternator", "Loose or corroded battery cables / ground"),
                "Low voltage can set many unrelated codes. Test the battery and charging system before chasing other codes.",
            )
            code == "P0563" -> Knowledge(
                Severity.MODERATE,
                listOf("Faulty alternator voltage regulator", "Poor battery sense wiring"),
                "Overcharging can damage the battery and electronics.",
            )
            code == "P0571" -> Knowledge(
                Severity.MODERATE,
                listOf("Brake light switch out of adjustment or failed", "Wiring"),
                "Brake lights and cruise control may not work correctly. Check the brake lights.",
            )
            inRange(code, 'P', 600, 606) -> Knowledge(
                Severity.HIGH,
                listOf("Engine computer (ECM/PCM) internal fault", "Poor power/ground to the module", "Software needing an update"),
                "Check battery voltage and module grounds; a dealer software update often fixes this.",
            )
            code == "P0700" -> Knowledge(
                Severity.MODERATE,
                listOf("A fault stored in the transmission control module"),
                "This only says the transmission computer has its own code. A scanner that reads the transmission module is needed for details.",
            )
            code in setOf("P0730", "P0731", "P0732", "P0733", "P0734", "P0741") -> Knowledge(
                Severity.HIGH,
                listOf("Low or burnt transmission fluid", "Worn clutches / slipping", "Faulty shift or TCC solenoid", "Valve body problem"),
                "Check the transmission fluid level and condition. Slipping can quickly get worse.",
            )
            isTransmission(code) -> Knowledge(
                Severity.MODERATE,
                listOf("Transmission sensor or solenoid", "Wiring/connector", "Low or dirty fluid"),
                "Check fluid level first. Shifting may be harsh or the car may stay in one gear (limp mode).",
            )
            code == "P0A80" -> Knowledge(
                Severity.HIGH,
                listOf("Weak modules in the hybrid battery pack", "Battery cooling fan blocked/dirty"),
                "Hybrid battery is degrading. Clean the battery cooling fan intake; get a hybrid battery test.",
            )
            code == "P2096" || code == "P2097" -> Knowledge(
                Severity.MODERATE,
                listOf("Exhaust leak", "Rear O2 sensor", "Catalytic converter", "Underlying fuel trim problem"),
                "Fix any lean/rich or misfire code first.",
            )
            code.startsWith("U") -> Knowledge(
                Severity.MODERATE,
                listOf("Weak battery / low voltage", "Corroded connector or ground", "Damaged CAN network wiring", "Failed module"),
                "Modules aren't talking to each other. Check the battery and grounds first; then the module named in the code.",
            )
            inRange(code, 'C', 35, 50) -> Knowledge(
                Severity.MODERATE,
                listOf("Faulty wheel speed sensor", "Damaged sensor wiring near the wheel", "Dirty/cracked tone ring or wheel bearing"),
                "ABS and traction control may be disabled. Normal brakes still work.",
            )
            else -> null
        }
    }

    fun describe(code: String): DtcInfo {
        val c = code.uppercase()
        val system = when (c.firstOrNull()) {
            'P' -> "Powertrain (engine & transmission)"
            'C' -> "Chassis (ABS, steering, suspension)"
            'B' -> "Body (airbags, A/C, lighting, comfort)"
            'U' -> "Network (module communication)"
            else -> "Unknown"
        }
        val d1 = c.getOrNull(1)
        val manufacturer = when (c.firstOrNull()) {
            'P' -> d1 == '1' || (d1 == '3' && (c.getOrNull(2) ?: '0') in "0123")
            else -> d1 == '1' || d1 == '2'
        }
        val category = categoryOf(c)
        val k = knowledge(c)
        val description = DtcDatabase.describe(c)
            ?: if (manufacturer) "Manufacturer-specific code ($category). Look up the exact meaning for your make."
            else "$category fault (generic code; exact description not in the offline database)"

        val defaultSeverity = when {
            c.startsWith("B00") -> Severity.HIGH // airbag/restraint
            category.contains("Misfire") -> Severity.HIGH
            category.contains("Hybrid") -> Severity.HIGH
            category.contains("emission", ignoreCase = true) -> Severity.LOW
            else -> Severity.MODERATE
        }
        return DtcInfo(
            code = c,
            description = description,
            system = system,
            category = category,
            manufacturerSpecific = manufacturer,
            severity = k?.severity ?: defaultSeverity,
            causes = k?.causes ?: defaultCauses(c),
            advice = k?.advice ?: if (manufacturer)
                "This is a manufacturer-specific code. Search the code together with your car's make and model."
            else "Inspect wiring and connectors for the affected system, then test the component named in the code.",
        )
    }

    private fun categoryOf(c: String): String {
        if (c.length < 3) return "Unknown"
        return when (c[0]) {
            'P' -> when (c[2]) {
                '0', '1' -> "Fuel and air metering"
                '2' -> if (c[1] == '0') "Fuel and air metering (injector circuit)" else "Fuel, air and emission controls"
                '3' -> "Ignition system / Misfire"
                '4' -> "Auxiliary emission controls"
                '5' -> "Vehicle speed, idle control and auxiliary inputs"
                '6' -> "Computer and output circuits"
                '7', '8', '9' -> "Transmission"
                'A', 'B', 'C' -> if (c[1] == '0') "Hybrid propulsion" else "Fuel and air metering"
                else -> "Powertrain"
            }
            'C' -> "Chassis"
            'B' -> if (c.startsWith("B00")) "Body - airbag/restraints" else "Body"
            'U' -> "Network communication"
            else -> "Unknown"
        }
    }

    private fun defaultCauses(c: String): List<String> = when (c.firstOrNull()) {
        'U' -> listOf("Low battery voltage", "Wiring/connector or ground fault", "Faulty control module")
        'B' -> listOf("Wiring/connector fault", "Faulty switch, sensor or actuator", "Body control module")
        'C' -> listOf("Faulty sensor", "Wiring near the wheel/suspension", "ABS module")
        else -> listOf("Faulty sensor or actuator", "Wiring or connector problem", "Mechanical fault in the related system")
    }

    /**
     * Looks across all codes, readiness and battery voltage for patterns
     * that point at a common root cause.
     */
    fun analyze(codes: List<FoundCode>, readiness: Readiness? = null, batteryVolts: Double? = null): List<Insight> {
        val out = ArrayList<Insight>()
        val active = codes.filter { it.status != CodeStatus.PERMANENT }.map { it.code }.toSet()
        val all = codes.map { it.code }.toSet()

        if (codes.isEmpty()) {
            out += Insight(
                "No trouble codes",
                if (readiness?.milOn == true) "The Check Engine light is reported ON but no codes were returned. Some cars keep codes in other modules; try again with the engine running."
                else "No stored, pending or permanent codes were found.",
                Severity.LOW,
            )
        }

        val misfires = active.filter { isMisfire(it) }
        val cylMisfires = misfires.mapNotNull { cylinderOf(it) }
        val lean = active.filter { isLean(it) }
        val rich = active.filter { isRich(it) }

        if ("P0217" in active || "P0524" in active) {
            out += Insight(
                "Stop driving",
                "A critical engine-protection code is present (${listOf("P0217", "P0524").filter { it in active }.joinToString()}). Turn the engine off and check coolant/oil before driving further.",
                Severity.CRITICAL,
            )
        }
        if (("P0171" in lean && "P0174" in lean) || ("P2187" in lean && "P2189" in lean)) {
            out += Insight(
                "Both engine banks are lean",
                "When both sides of a V6/V8 run lean, the cause is something they share: a vacuum leak (PCV hose, intake gasket), a dirty MAF sensor, or low fuel pressure. It is rarely an O2 sensor.",
                Severity.MODERATE,
            )
        }
        if ("P0172" in rich && "P0175" in rich) {
            out += Insight(
                "Both engine banks are rich",
                "Shared cause likely: high fuel pressure, faulty MAF, leaking purge valve, or a faulty coolant temperature sensor.",
                Severity.MODERATE,
            )
        }
        if (lean.isNotEmpty() && misfires.isNotEmpty()) {
            out += Insight(
                "Lean condition may be causing the misfire",
                "A lean fuel mixture can make cylinders misfire. Fix the lean code (${lean.joinToString()}) first, then re-check the misfire.",
                Severity.HIGH,
            )
        }
        if (cylMisfires.size >= 2 || ("P0300" in misfires && cylMisfires.isNotEmpty())) {
            out += Insight(
                "Multiple cylinders misfiring",
                "Misfires in cylinders ${cylMisfires.sorted().joinToString()} point to a shared cause (fuel delivery, vacuum leak, worn plugs) rather than one bad coil.",
                Severity.HIGH,
            )
        }
        for (cyl in cylMisfires) {
            val coil = "P03%02d".format(50 + cyl)
            val injector = "P02%02d".format(cyl)
            if (coil in active) out += Insight(
                "Cylinder $cyl: misfire + coil circuit code",
                "$coil together with the cylinder $cyl misfire strongly suggests the ignition coil for cylinder $cyl.",
                Severity.HIGH,
            )
            if (injector in active) out += Insight(
                "Cylinder $cyl: misfire + injector circuit code",
                "$injector together with the misfire points to the fuel injector (or its wiring) on cylinder $cyl.",
                Severity.HIGH,
            )
        }
        val cats = all.filter { isCatalyst(it) }
        if (cats.isNotEmpty() && (misfires.isNotEmpty() || rich.isNotEmpty())) {
            out += Insight(
                "Fix misfire/fuel codes before the catalytic converter",
                "Misfires and rich running overheat and damage the converter. Repair those first, drive a few days, then see if ${cats.joinToString()} returns before replacing the converter.",
                Severity.MODERATE,
            )
        }
        val o2Heaters = active.filter { isO2Heater(it) }
        if (o2Heaters.size >= 2) {
            out += Insight(
                "Several O2 heater codes",
                "Multiple O2 sensor heaters failing at once usually means a shared fuse, relay, or wiring problem, not several bad sensors.",
                Severity.MODERATE,
            )
        }
        val network = active.filter { it.startsWith("U") }
        val lowVolts = batteryVolts != null && batteryVolts < 12.0
        if (network.size >= 2 || (network.isNotEmpty() && ("P0562" in active || lowVolts))) {
            out += Insight(
                "Communication codes - check the battery first",
                "Multiple network (U) codes, especially with low voltage, are usually caused by a weak battery, a bad ground, or a corroded connector.",
                Severity.MODERATE,
            )
        }
        if (batteryVolts != null) {
            when {
                batteryVolts < 11.8 -> out += Insight(
                    "Low battery voltage (%.1f V)".format(batteryVolts),
                    "Voltage this low can cause false codes and hard starting. Charge or test the battery.",
                    Severity.MODERATE,
                )
                batteryVolts > 15.2 -> out += Insight(
                    "High charging voltage (%.1f V)".format(batteryVolts),
                    "The alternator may be overcharging. Have the charging system tested.",
                    Severity.MODERATE,
                )
            }
        }
        val correlation = all.any { inRange(it, 'P', 16, 19) || inRange(it, 'P', 335, 349) }
        val vvt = all.any { inRange(it, 'P', 10, 15) || inRange(it, 'P', 20, 22) }
        if (correlation && vvt) {
            out += Insight(
                "Timing / oil related pattern",
                "Cam-timing codes together often mean low or dirty oil or a stretched timing chain. Check the oil level and condition first.",
                Severity.HIGH,
            )
        }
        val evap = active.filter { isEvap(it) }
        if (evap.isNotEmpty()) {
            out += Insight(
                "Start with the gas cap",
                "EVAP codes (${evap.joinToString()}) are most often a loose or worn gas cap. Tighten or replace it; the code can take several days of driving to clear.",
                Severity.LOW,
            )
        }
        if ("P0128" in active || "P0125" in active) {
            out += Insight(
                "Thermostat likely stuck open",
                "Engine is not reaching normal temperature. A thermostat replacement usually fixes this and improves fuel economy and heater output.",
                Severity.LOW,
            )
        }
        if (codes.any { it.status == CodeStatus.PENDING } && codes.none { it.status == CodeStatus.STORED }) {
            out += Insight(
                "Only pending codes",
                "Pending codes mean a problem was detected once. Keep an eye on it; if it repeats, it will become stored and turn on the Check Engine light.",
                Severity.LOW,
            )
        }
        if (codes.any { it.status == CodeStatus.PERMANENT }) {
            out += Insight(
                "Permanent codes present",
                "Permanent codes cannot be cleared with a scanner. They erase themselves after the repair is made and the car completes its self-tests over normal driving. They can cause an OBD inspection failure until then.",
                Severity.MODERATE,
            )
        }
        if (readiness != null) {
            val incomplete = readiness.incomplete
            if (incomplete.isNotEmpty()) {
                out += Insight(
                    "${incomplete.size} readiness monitor(s) not complete",
                    "Not ready: ${incomplete.joinToString { it.name }}. This is normal right after codes are cleared or the battery is disconnected. Drive normally for several days (mix of highway and city) before an emissions inspection. Most states allow at most 1 incomplete monitor on 2001+ vehicles.",
                    Severity.LOW,
                )
            } else if (readiness.monitors.any { it.available }) {
                out += Insight("All readiness monitors complete", "The car has finished its emissions self-tests.", Severity.LOW)
            }
        }
        return out.sortedByDescending { it.severity.ordinal }
    }
}
