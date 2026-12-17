package com.obdscanner.core

/** Converts the two raw bytes of a trouble code into its text form, e.g. 0x01,0x71 -> P0171. */
fun decodeDtc(a: Int, b: Int): String {
    val letter = "PCBU"[(a shr 6) and 0x3]
    val d1 = (a shr 4) and 0x3
    val d2 = a and 0xF
    return "%c%d%X%02X".format(letter, d1, d2, b and 0xFF)
}

/**
 * Parses a mode 03 / 07 / 0A payload. CAN vehicles prefix a count byte
 * (odd-length payload); older protocols send fixed 6-byte groups padded with 0000.
 */
fun parseDtcPayload(payload: IntArray): List<String> {
    val data = if (payload.size % 2 == 1) payload.drop(1) else payload.toList()
    return data.chunked(2)
        .filter { it.size == 2 && (it[0] != 0 || it[1] != 0) }
        .map { decodeDtc(it[0], it[1]) }
}

/** Plain-English descriptions for common generic (SAE) trouble codes. */
object DtcDatabase {
    private val codes = HashMap<String, String>()

    private fun add(code: String, desc: String) { codes[code] = desc }

    private fun bankSensor(bank: Int, sensor: Int) = "Bank $bank Sensor $sensor"

    init {
        // Camshaft timing / VVT
        add("P0010", "Intake Camshaft Position Actuator Circuit (Bank 1)")
        add("P0011", "Intake Camshaft Timing Over-Advanced or System Performance (Bank 1)")
        add("P0012", "Intake Camshaft Timing Over-Retarded (Bank 1)")
        add("P0013", "Exhaust Camshaft Position Actuator Circuit (Bank 1)")
        add("P0014", "Exhaust Camshaft Timing Over-Advanced or System Performance (Bank 1)")
        add("P0015", "Exhaust Camshaft Timing Over-Retarded (Bank 1)")
        add("P0016", "Crankshaft/Camshaft Position Correlation (Bank 1 Sensor A)")
        add("P0017", "Crankshaft/Camshaft Position Correlation (Bank 1 Sensor B)")
        add("P0018", "Crankshaft/Camshaft Position Correlation (Bank 2 Sensor A)")
        add("P0019", "Crankshaft/Camshaft Position Correlation (Bank 2 Sensor B)")
        add("P0020", "Intake Camshaft Position Actuator Circuit (Bank 2)")
        add("P0021", "Intake Camshaft Timing Over-Advanced or System Performance (Bank 2)")
        add("P0022", "Intake Camshaft Timing Over-Retarded (Bank 2)")
        // O2 heater control circuits
        add("P0030", "HO2S Heater Control Circuit (${bankSensor(1, 1)})")
        add("P0031", "HO2S Heater Control Circuit Low (${bankSensor(1, 1)})")
        add("P0032", "HO2S Heater Control Circuit High (${bankSensor(1, 1)})")
        add("P0036", "HO2S Heater Control Circuit (${bankSensor(1, 2)})")
        add("P0037", "HO2S Heater Control Circuit Low (${bankSensor(1, 2)})")
        add("P0038", "HO2S Heater Control Circuit High (${bankSensor(1, 2)})")
        add("P0050", "HO2S Heater Control Circuit (${bankSensor(2, 1)})")
        add("P0051", "HO2S Heater Control Circuit Low (${bankSensor(2, 1)})")
        add("P0052", "HO2S Heater Control Circuit High (${bankSensor(2, 1)})")
        add("P0056", "HO2S Heater Control Circuit (${bankSensor(2, 2)})")
        add("P0057", "HO2S Heater Control Circuit Low (${bankSensor(2, 2)})")
        add("P0058", "HO2S Heater Control Circuit High (${bankSensor(2, 2)})")
        add("P0068", "MAP/MAF - Throttle Position Correlation")
        add("P0087", "Fuel Rail/System Pressure Too Low")
        add("P0088", "Fuel Rail/System Pressure Too High")
        // Air metering
        add("P0100", "Mass or Volume Air Flow (MAF) Circuit Malfunction")
        add("P0101", "Mass or Volume Air Flow (MAF) Circuit Range/Performance")
        add("P0102", "Mass or Volume Air Flow (MAF) Circuit Low Input")
        add("P0103", "Mass or Volume Air Flow (MAF) Circuit High Input")
        add("P0106", "Manifold Absolute Pressure (MAP) Circuit Range/Performance")
        add("P0107", "Manifold Absolute Pressure (MAP) Circuit Low Input")
        add("P0108", "Manifold Absolute Pressure (MAP) Circuit High Input")
        add("P0110", "Intake Air Temperature Sensor Circuit Malfunction")
        add("P0111", "Intake Air Temperature Sensor Circuit Range/Performance")
        add("P0112", "Intake Air Temperature Sensor Circuit Low Input")
        add("P0113", "Intake Air Temperature Sensor Circuit High Input")
        add("P0115", "Engine Coolant Temperature Sensor Circuit Malfunction")
        add("P0116", "Engine Coolant Temperature Sensor Circuit Range/Performance")
        add("P0117", "Engine Coolant Temperature Sensor Circuit Low Input")
        add("P0118", "Engine Coolant Temperature Sensor Circuit High Input")
        add("P0120", "Throttle Position Sensor A Circuit Malfunction")
        add("P0121", "Throttle Position Sensor A Circuit Range/Performance")
        add("P0122", "Throttle Position Sensor A Circuit Low Input")
        add("P0123", "Throttle Position Sensor A Circuit High Input")
        add("P0125", "Insufficient Coolant Temperature for Closed Loop Fuel Control")
        add("P0128", "Coolant Thermostat (Coolant Temperature Below Thermostat Regulating Temperature)")
        // O2 sensors
        val o2Suffix = listOf(
            "Circuit Malfunction", "Circuit Low Voltage", "Circuit High Voltage",
            "Circuit Slow Response", "Circuit No Activity Detected", "Heater Circuit Malfunction",
        )
        val o2Bases = listOf(130 to (1 to 1), 136 to (1 to 2), 150 to (2 to 1), 156 to (2 to 2))
        for ((base, bs) in o2Bases) {
            o2Suffix.forEachIndexed { i, s ->
                add("P0%03d".format(base + i), "O2 Sensor $s (${bankSensor(bs.first, bs.second)})")
            }
        }
        // Fuel trim
        add("P0170", "Fuel Trim Malfunction (Bank 1)")
        add("P0171", "System Too Lean (Bank 1)")
        add("P0172", "System Too Rich (Bank 1)")
        add("P0173", "Fuel Trim Malfunction (Bank 2)")
        add("P0174", "System Too Lean (Bank 2)")
        add("P0175", "System Too Rich (Bank 2)")
        add("P0190", "Fuel Rail Pressure Sensor Circuit Malfunction")
        add("P0191", "Fuel Rail Pressure Sensor Circuit Range/Performance")
        add("P0192", "Fuel Rail Pressure Sensor Circuit Low Input")
        add("P0193", "Fuel Rail Pressure Sensor Circuit High Input")
        // Injectors
        add("P0200", "Injector Circuit Malfunction")
        for (cyl in 1..12) add("P02%02d".format(cyl), "Injector Circuit Malfunction - Cylinder $cyl")
        add("P0217", "Engine Coolant Over-Temperature Condition")
        add("P0218", "Transmission Fluid Over-Temperature Condition")
        add("P0219", "Engine Overspeed Condition")
        add("P0220", "Throttle Position Sensor B Circuit Malfunction")
        add("P0221", "Throttle Position Sensor B Circuit Range/Performance")
        add("P0222", "Throttle Position Sensor B Circuit Low Input")
        add("P0223", "Throttle Position Sensor B Circuit High Input")
        add("P0230", "Fuel Pump Primary Circuit Malfunction")
        add("P0234", "Turbocharger/Supercharger Overboost Condition")
        add("P0299", "Turbocharger/Supercharger Underboost Condition")
        // Misfire
        add("P0300", "Random/Multiple Cylinder Misfire Detected")
        for (cyl in 1..12) add("P03%02d".format(cyl), "Cylinder $cyl Misfire Detected")
        add("P0316", "Misfire Detected on Startup (First 1000 Revolutions)")
        // Knock / crank / cam sensors
        add("P0325", "Knock Sensor 1 Circuit Malfunction (Bank 1)")
        add("P0326", "Knock Sensor 1 Circuit Range/Performance (Bank 1)")
        add("P0327", "Knock Sensor 1 Circuit Low Input (Bank 1)")
        add("P0328", "Knock Sensor 1 Circuit High Input (Bank 1)")
        add("P0330", "Knock Sensor 2 Circuit Malfunction (Bank 2)")
        add("P0332", "Knock Sensor 2 Circuit Low Input (Bank 2)")
        add("P0333", "Knock Sensor 2 Circuit High Input (Bank 2)")
        add("P0335", "Crankshaft Position Sensor A Circuit Malfunction")
        add("P0336", "Crankshaft Position Sensor A Circuit Range/Performance")
        add("P0339", "Crankshaft Position Sensor A Circuit Intermittent")
        add("P0340", "Camshaft Position Sensor A Circuit Malfunction (Bank 1)")
        add("P0341", "Camshaft Position Sensor A Circuit Range/Performance (Bank 1)")
        add("P0344", "Camshaft Position Sensor A Circuit Intermittent (Bank 1)")
        add("P0345", "Camshaft Position Sensor A Circuit Malfunction (Bank 2)")
        // Ignition coils
        for (cyl in 1..12) add("P03%02d".format(50 + cyl), "Ignition Coil ${('A' + cyl - 1)} (Cylinder $cyl) Primary/Secondary Circuit")
        // EGR / secondary air
        add("P0400", "Exhaust Gas Recirculation (EGR) Flow Malfunction")
        add("P0401", "Exhaust Gas Recirculation (EGR) Flow Insufficient Detected")
        add("P0402", "Exhaust Gas Recirculation (EGR) Flow Excessive Detected")
        add("P0403", "Exhaust Gas Recirculation (EGR) Circuit Malfunction")
        add("P0404", "Exhaust Gas Recirculation (EGR) Circuit Range/Performance")
        add("P0405", "Exhaust Gas Recirculation (EGR) Sensor A Circuit Low")
        add("P0410", "Secondary Air Injection System Malfunction")
        add("P0411", "Secondary Air Injection System Incorrect Flow Detected")
        // Catalyst
        add("P0420", "Catalyst System Efficiency Below Threshold (Bank 1)")
        add("P0421", "Warm Up Catalyst Efficiency Below Threshold (Bank 1)")
        add("P0430", "Catalyst System Efficiency Below Threshold (Bank 2)")
        add("P0431", "Warm Up Catalyst Efficiency Below Threshold (Bank 2)")
        // EVAP
        add("P0440", "Evaporative Emission (EVAP) System Malfunction")
        add("P0441", "Evaporative Emission (EVAP) System Incorrect Purge Flow")
        add("P0442", "Evaporative Emission (EVAP) System Leak Detected (Small Leak)")
        add("P0443", "Evaporative Emission (EVAP) Purge Control Valve Circuit")
        add("P0446", "Evaporative Emission (EVAP) Vent Control Circuit Malfunction")
        add("P0449", "Evaporative Emission (EVAP) Vent Valve/Solenoid Circuit Malfunction")
        add("P0451", "Evaporative Emission (EVAP) Pressure Sensor Range/Performance")
        add("P0452", "Evaporative Emission (EVAP) Pressure Sensor Low Input")
        add("P0453", "Evaporative Emission (EVAP) Pressure Sensor High Input")
        add("P0455", "Evaporative Emission (EVAP) System Leak Detected (Large Leak / No Flow)")
        add("P0456", "Evaporative Emission (EVAP) System Leak Detected (Very Small Leak)")
        add("P0457", "Evaporative Emission (EVAP) System Leak Detected (Fuel Cap Loose/Off)")
        add("P0496", "Evaporative Emission (EVAP) System High Purge Flow")
        add("P0460", "Fuel Level Sensor Circuit Malfunction")
        add("P0461", "Fuel Level Sensor Circuit Range/Performance")
        add("P0462", "Fuel Level Sensor Circuit Low Input")
        add("P0463", "Fuel Level Sensor Circuit High Input")
        add("P0480", "Cooling Fan 1 Control Circuit Malfunction")
        // Speed / idle
        add("P0500", "Vehicle Speed Sensor Malfunction")
        add("P0501", "Vehicle Speed Sensor Range/Performance")
        add("P0505", "Idle Air Control System Malfunction")
        add("P0506", "Idle Control System RPM Lower Than Expected")
        add("P0507", "Idle Control System RPM Higher Than Expected")
        add("P0520", "Engine Oil Pressure Sensor/Switch Circuit Malfunction")
        add("P0521", "Engine Oil Pressure Sensor/Switch Range/Performance")
        add("P0522", "Engine Oil Pressure Sensor/Switch Low Voltage")
        add("P0523", "Engine Oil Pressure Sensor/Switch High Voltage")
        add("P0524", "Engine Oil Pressure Too Low")
        add("P0530", "A/C Refrigerant Pressure Sensor Circuit Malfunction")
        add("P0562", "System Voltage Low")
        add("P0563", "System Voltage High")
        add("P0571", "Brake Switch A Circuit Malfunction")
        // Computer
        add("P0600", "Serial Communication Link Malfunction")
        add("P0601", "Internal Control Module Memory Check Sum Error")
        add("P0602", "Control Module Programming Error")
        add("P0603", "Internal Control Module Keep Alive Memory (KAM) Error")
        add("P0604", "Internal Control Module Random Access Memory (RAM) Error")
        add("P0606", "Control Module Processor Fault")
        // Transmission
        add("P0700", "Transmission Control System Malfunction (MIL Request)")
        add("P0705", "Transmission Range Sensor Circuit Malfunction (PRNDL Input)")
        add("P0715", "Input/Turbine Speed Sensor Circuit Malfunction")
        add("P0720", "Output Speed Sensor Circuit Malfunction")
        add("P0730", "Incorrect Gear Ratio")
        add("P0731", "Gear 1 Incorrect Ratio")
        add("P0732", "Gear 2 Incorrect Ratio")
        add("P0733", "Gear 3 Incorrect Ratio")
        add("P0734", "Gear 4 Incorrect Ratio")
        add("P0740", "Torque Converter Clutch Circuit Malfunction")
        add("P0741", "Torque Converter Clutch Circuit Performance or Stuck Off")
        add("P0750", "Shift Solenoid A Malfunction")
        add("P0755", "Shift Solenoid B Malfunction")
        add("P0760", "Shift Solenoid C Malfunction")
        add("P0841", "Transmission Fluid Pressure Sensor/Switch A Circuit Range/Performance")
        add("P0A80", "Replace Hybrid Battery Pack")
        // P2xxx
        add("P2096", "Post Catalyst Fuel Trim System Too Lean (Bank 1)")
        add("P2097", "Post Catalyst Fuel Trim System Too Rich (Bank 1)")
        add("P2101", "Throttle Actuator Control Motor Circuit Range/Performance")
        add("P2111", "Throttle Actuator Control System - Stuck Open")
        add("P2112", "Throttle Actuator Control System - Stuck Closed")
        add("P2119", "Throttle Actuator Control Throttle Body Range/Performance")
        add("P2135", "Throttle/Pedal Position Sensor A/B Voltage Correlation")
        add("P2138", "Throttle/Pedal Position Sensor D/E Voltage Correlation")
        add("P2187", "System Too Lean at Idle (Bank 1)")
        add("P2188", "System Too Rich at Idle (Bank 1)")
        add("P2189", "System Too Lean at Idle (Bank 2)")
        add("P2195", "O2 Sensor Signal Stuck Lean (Bank 1 Sensor 1)")
        add("P2196", "O2 Sensor Signal Stuck Rich (Bank 1 Sensor 1)")
        add("P2270", "O2 Sensor Signal Stuck Lean (Bank 1 Sensor 2)")
        add("P2271", "O2 Sensor Signal Stuck Rich (Bank 1 Sensor 2)")
        add("P2A00", "O2 Sensor Circuit Range/Performance (Bank 1 Sensor 1)")
        // Network
        add("U0001", "High Speed CAN Communication Bus")
        add("U0073", "Control Module Communication Bus A Off")
        add("U0100", "Lost Communication With ECM/PCM A")
        add("U0101", "Lost Communication With TCM (Transmission)")
        add("U0121", "Lost Communication With ABS Control Module")
        add("U0140", "Lost Communication With Body Control Module")
        add("U0151", "Lost Communication With Restraints (Airbag) Control Module")
        add("U0155", "Lost Communication With Instrument Panel Cluster")
        // Chassis
        add("C0035", "Left Front Wheel Speed Sensor Circuit")
        add("C0040", "Right Front Wheel Speed Sensor Circuit")
        add("C0045", "Left Rear Wheel Speed Sensor Circuit")
        add("C0050", "Right Rear Wheel Speed Sensor Circuit")
    }

    fun describe(code: String): String? = codes[code.uppercase()]

    val size: Int get() = codes.size
}
