package com.obdscanner.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CoreTest {

    @Test
    fun decodesDtcBytes() {
        assertEquals("P0171", decodeDtc(0x01, 0x71))
        assertEquals("P0420", decodeDtc(0x04, 0x20))
        assertEquals("C0035", decodeDtc(0x40, 0x35))
        assertEquals("B1234", decodeDtc(0x92, 0x34))
        assertEquals("U0100", decodeDtc(0xC1, 0x00))
        assertEquals("P0A80", decodeDtc(0x0A, 0x80))
    }

    @Test
    fun parsesCanPayloadWithCountByte() {
        assertEquals(listOf("P0171", "P0300"), parseDtcPayload(intArrayOf(0x02, 0x01, 0x71, 0x03, 0x00)))
        assertEquals(emptyList(), parseDtcPayload(intArrayOf(0x00)))
    }

    @Test
    fun parsesLegacyPayloadWithPadding() {
        assertEquals(listOf("P0133"), parseDtcPayload(intArrayOf(0x01, 0x33, 0x00, 0x00, 0x00, 0x00)))
    }

    @Test
    fun parsesMultiFrameResponse() {
        val text = "00A\r0: 43 04 01 71 01 74\r1: 03 02 04 20 00 00 00\r\r"
        val msgs = parseMessages(text)
        assertEquals(1, msgs.size)
        assertEquals(10, msgs[0].size)
        assertEquals(listOf("P0171", "P0174", "P0302", "P0420"), parseDtcPayload(msgs[0].copyOfRange(1, 10)))
    }

    @Test
    fun parsesNoSpacesAndMultipleEcus() {
        val msgs = parseMessages("SEARCHING...\r4100BE3FA813\r4100 98 18 80 11\r")
        assertEquals(2, msgs.size)
        assertEquals(0x41, msgs[1][0])
    }

    @Test
    fun ignoresNoData() {
        assertTrue(parseMessages("NO DATA\r").isEmpty())
    }

    @Test
    fun decodesPids() {
        assertEquals(1726.0, Pids.decode(0x0C, intArrayOf(0x1A, 0xF8)))
        assertEquals(90.0, Pids.decode(0x05, intArrayOf(130)))
        val (text, unit) = Pids[0x05]!!.format(90.0, Units.IMPERIAL)
        assertEquals("194" to "°F", text to unit)
    }

    @Test
    fun decodesReadiness() {
        val r = decodeReadiness(intArrayOf(0x83, 0x07, 0x65, 0x04))!!
        assertTrue(r.milOn)
        assertEquals(3, r.dtcCount)
        assertFalse(r.compressionIgnition)
        assertEquals(listOf("Evaporative system"), r.incomplete.map { it.name })
    }

    @Test
    fun databaseHasCorrectO2Numbering() {
        assertEquals("O2 Sensor Heater Circuit Malfunction (Bank 1 Sensor 2)", DtcDatabase.describe("P0141"))
        assertEquals("O2 Sensor Heater Circuit Malfunction (Bank 2 Sensor 2)", DtcDatabase.describe("P0161"))
        assertEquals("Ignition Coil B (Cylinder 2) Primary/Secondary Circuit", DtcDatabase.describe("P0352"))
    }

    @Test
    fun describesUnknownAndManufacturerCodes() {
        val m = DtcAnalyzer.describe("P1456")
        assertTrue(m.manufacturerSpecific)
        val g = DtcAnalyzer.describe("P0302")
        assertEquals(Severity.HIGH, g.severity)
        assertFalse(g.manufacturerSpecific)
        assertEquals(Severity.CRITICAL, DtcAnalyzer.describe("P0217").severity)
    }

    @Test
    fun analysisFindsPatterns() {
        val codes = listOf("P0171", "P0174", "P0302", "P0352", "P0420").map { FoundCode(it, CodeStatus.STORED) }
        val titles = DtcAnalyzer.analyze(codes).map { it.title }
        assertTrue("Both engine banks are lean" in titles, titles.toString())
        assertTrue("Lean condition may be causing the misfire" in titles)
        assertTrue("Cylinder 2: misfire + coil circuit code" in titles)
        assertTrue("Fix misfire/fuel codes before the catalytic converter" in titles)
    }

    @Test
    fun fullScanAgainstSimulator() {
        val scanner = Scanner(Elm327(SimulatorTransport()))
        scanner.connect()
        assertTrue(0x0C in scanner.supportedPids)
        assertTrue(0x5C in scanner.supportedPids)
        val r = scanner.fullScan()
        assertEquals("1HGCM82633A004352", r.vin)
        assertEquals(12.4, r.batteryVolts)
        assertEquals(
            listOf("P0171" to CodeStatus.STORED, "P0174" to CodeStatus.STORED, "P0302" to CodeStatus.STORED,
                "P0420" to CodeStatus.STORED, "P0455" to CodeStatus.PENDING, "P0420" to CodeStatus.PERMANENT),
            r.codes.map { it.code to it.status },
        )
        assertTrue(r.readiness!!.milOn)
        val ff = assertNotNull(r.freezeFrame)
        assertEquals("P0302", ff.triggerCode)
        assertTrue(ff.values.isNotEmpty())
        assertNotNull(scanner.readPid(0x0C))

        val report = buildReport(r)
        assertTrue("P0302 [Stored]" in report)

        assertTrue(scanner.clearCodes())
        val after = scanner.readAllCodes()
        assertEquals(listOf("P0420" to CodeStatus.PERMANENT), after.map { it.code to it.status })
        assertTrue(scanner.readiness()!!.incomplete.size >= 4)
    }
}
