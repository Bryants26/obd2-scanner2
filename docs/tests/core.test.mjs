// Run with: node --test docs/tests
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  decodeDtc, parseDtcPayload, parseMessages, decodePid, formatPid, PID_BY_ID, decodeReadiness,
  describeFromDb, describeCode, analyze, Severity, CodeStatus, Scanner, Elm327, SimulatorTransport, buildReport,
} from '../obd-core.js';

test('decodes DTC bytes', () => {
  assert.equal(decodeDtc(0x01, 0x71), 'P0171');
  assert.equal(decodeDtc(0x40, 0x35), 'C0035');
  assert.equal(decodeDtc(0x92, 0x34), 'B1234');
  assert.equal(decodeDtc(0xC1, 0x00), 'U0100');
  assert.equal(decodeDtc(0x0A, 0x80), 'P0A80');
});

test('parses CAN and legacy payloads', () => {
  assert.deepEqual(parseDtcPayload([0x02, 0x01, 0x71, 0x03, 0x00]), ['P0171', 'P0300']);
  assert.deepEqual(parseDtcPayload([0x00]), []);
  assert.deepEqual(parseDtcPayload([0x01, 0x33, 0, 0, 0, 0]), ['P0133']);
});

test('parses multi-frame and multi-ECU responses', () => {
  const m = parseMessages('00A\r0: 43 04 01 71 01 74\r1: 03 02 04 20 00 00 00\r\r');
  assert.equal(m.length, 1);
  assert.deepEqual(parseDtcPayload(m[0].slice(1)), ['P0171', 'P0174', 'P0302', 'P0420']);
  assert.equal(parseMessages('SEARCHING...\r4100BE3FA813\r4100 98 18 80 11\r').length, 2);
  assert.equal(parseMessages('NO DATA\r').length, 0);
});

test('decodes PIDs and readiness', () => {
  assert.equal(decodePid(0x0C, [0x1A, 0xF8]), 1726);
  assert.deepEqual(formatPid(PID_BY_ID[0x05], 90, true), ['194', '°F']);
  const r = decodeReadiness([0x83, 0x07, 0x65, 0x04]);
  assert.ok(r.milOn);
  assert.equal(r.dtcCount, 3);
  assert.deepEqual(r.incomplete.map((x) => x.name), ['Evaporative system']);
});

test('database and descriptions', () => {
  assert.equal(describeFromDb('P0141'), 'O2 Sensor Heater Circuit Malfunction (Bank 1 Sensor 2)');
  assert.equal(describeFromDb('P0352'), 'Ignition Coil B (Cylinder 2) Primary/Secondary Circuit');
  assert.ok(describeCode('P1456').manufacturerSpecific);
  assert.equal(describeCode('P0302').severity, Severity.HIGH);
  assert.equal(describeCode('P0217').severity, Severity.CRITICAL);
});

test('analysis finds patterns', () => {
  const codes = ['P0171', 'P0174', 'P0302', 'P0352', 'P0420'].map((code) => ({ code, status: CodeStatus.STORED }));
  const titles = analyze(codes).map((x) => x.title);
  for (const t of ['Both engine banks are lean', 'Lean condition may be causing the misfire',
    'Cylinder 2: misfire + coil circuit code', 'Fix misfire/fuel codes before the catalytic converter']) {
    assert.ok(titles.includes(t), t);
  }
});

test('full scan against the demo car', async () => {
  const s = new Scanner(new Elm327(new SimulatorTransport()));
  await s.connect();
  assert.ok(s.supportedPids.has(0x0C) && s.supportedPids.has(0x5C));
  const r = await s.fullScan();
  assert.equal(r.vin, '1HGCM82633A004352');
  assert.equal(r.batteryVolts, 12.4);
  assert.deepEqual(r.codes.map((c) => [c.code, c.status.label]), [
    ['P0171', 'Stored'], ['P0174', 'Stored'], ['P0302', 'Stored'], ['P0420', 'Stored'], ['P0455', 'Pending'], ['P0420', 'Permanent']]);
  assert.ok(r.readiness.milOn);
  assert.equal(r.freezeFrame.triggerCode, 'P0302');
  assert.ok(r.freezeFrame.values.length > 0);
  assert.ok((await s.readPid(0x0C)) != null);
  assert.ok(buildReport(r).includes('P0302 [Stored]'));
  assert.ok(await s.clearCodes());
  assert.deepEqual((await s.readAllCodes()).map((c) => [c.code, c.status.label]), [['P0420', 'Permanent']]);
  assert.ok((await s.readiness()).incomplete.length >= 4);
});
