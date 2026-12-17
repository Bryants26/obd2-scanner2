// OBD2 diagnostics engine for the browser: ELM327 protocol, trouble code
// decoding, code database, analysis, live data PIDs, readiness and a demo car.
// This mirrors the Android app's Kotlin "core" module.

export class TransportError extends Error {}
export class ElmError extends Error {}

/** Base for byte pipes: subclasses call push() when data arrives and implement write(). */
export class BufferedTransport {
  constructor() {
    this.buf = [];
    this.waiters = [];
    this.closed = false;
  }
  push(bytes) {
    for (const b of bytes) this.buf.push(b);
    const w = this.waiters;
    this.waiters = [];
    w.forEach((r) => r());
  }
  markClosed() {
    this.closed = true;
    this.push([]);
  }
  /** Returns whatever bytes arrive within timeoutMs (possibly empty). */
  async read(timeoutMs) {
    if (!this.buf.length && !this.closed) {
      await new Promise((resolve) => {
        const t = setTimeout(resolve, timeoutMs);
        this.waiters.push(() => { clearTimeout(t); resolve(); });
      });
    }
    if (this.closed && !this.buf.length) throw new TransportError('Bluetooth connection lost.');
    const out = Uint8Array.from(this.buf);
    this.buf = [];
    return out;
  }
  clearInput() { this.buf = []; }
}

export const OBD_PROTOCOLS = {
  0: 'Automatic', 1: 'SAE J1850 PWM (Ford)', 2: 'SAE J1850 VPW (GM)', 3: 'ISO 9141-2',
  4: 'ISO 14230-4 KWP (5 baud init)', 5: 'ISO 14230-4 KWP (fast init)',
  6: 'ISO 15765-4 CAN (11 bit, 500 kbaud)', 7: 'ISO 15765-4 CAN (29 bit, 500 kbaud)',
  8: 'ISO 15765-4 CAN (11 bit, 250 kbaud)', 9: 'ISO 15765-4 CAN (29 bit, 250 kbaud)',
  A: 'SAE J1939 CAN', B: 'User1 CAN', C: 'User2 CAN',
};

const VEHICLE_ERRORS = ['UNABLE TO CONNECT', 'CAN ERROR', 'BUS ERROR', 'BUS INIT', 'BUS BUSY',
  'FB ERROR', 'DATA ERROR', 'BUFFER FULL', 'STOPPED'];

const hexToInts = (hex) => (hex.match(/../g) || []).map((h) => parseInt(h, 16));

/** Splits ELM327 output (headers off) into messages, joining ISO-TP multi-frame responses. */
export function parseMessages(text) {
  const messages = [];
  let current = null;
  let pendingLen = null;
  for (const raw of text.split(/[\r\n]+/)) {
    const line = raw.trim().toUpperCase().replace(/ /g, '');
    if (!line || line.startsWith('SEARCHING')) continue;
    const frame = line.match(/^([0-9A-F]):([0-9A-F]*)$/);
    if (frame) {
      const index = parseInt(frame[1], 16);
      const full = current && current.len != null && current.data.length >= current.len;
      if (!current || (index === 0 && (current.len == null || full))) {
        current = { len: pendingLen, data: [] };
        messages.push(current);
        pendingLen = null;
      }
      if (frame[2].length % 2 === 0) current.data.push(...hexToInts(frame[2]));
      continue;
    }
    if (/^[0-9A-F]{3}$/.test(line)) { pendingLen = parseInt(line, 16); current = null; continue; }
    if (/^([0-9A-F]{2})+$/.test(line)) {
      current = null;
      messages.push({ len: null, data: hexToInts(line) });
    }
  }
  return messages.map((m) => (m.len != null ? m.data.slice(0, m.len) : m.data));
}

export class Elm327 {
  constructor(transport, log = () => {}) {
    this.t = transport;
    this.log = log;
    this.adapterVersion = '';
    this.protocolNumber = '?';
    this.isCan = true;
    this.queue = Promise.resolve();
  }
  get protocolName() { return OBD_PROTOCOLS[this.protocolNumber] || 'Unknown'; }

  /** Commands are serialized: only one is in flight at a time. */
  sendRaw(command, timeoutMs = 5000) {
    const run = async () => {
      this.t.clearInput();
      this.log('>>', command);
      await this.t.write(new TextEncoder().encode(command + '\r'));
      const text = (await this.readUntilPrompt(timeoutMs)).replace(/\0/g, '');
      this.log('<<', text.trim());
      return text;
    };
    const p = this.queue.then(run, run);
    this.queue = p.catch(() => {});
    return p;
  }

  async readUntilPrompt(timeoutMs) {
    const deadline = Date.now() + timeoutMs;
    let s = '';
    for (;;) {
      const remaining = deadline - Date.now();
      if (remaining <= 0) throw new TransportError('Timed out waiting for the OBD2 adapter to respond.');
      const chunk = await this.t.read(Math.min(remaining, 100));
      if (chunk.length) {
        s += String.fromCharCode(...chunk);
        const i = s.indexOf('>');
        if (i >= 0) return s.slice(0, i);
      }
    }
  }

  async initialize(protocol = '0') {
    try {
      await this.t.write(new TextEncoder().encode('\r'));
      await this.readUntilPrompt(1500);
    } catch (_) { /* adapter may not answer a blank line */ }
    const reset = await this.sendRaw('ATZ', 6000);
    const m = reset.match(/ELM327\s*v?([\w.]+)/i);
    this.adapterVersion = m ? `ELM327 v${m[1]}` : (reset.split(/[\r\n]+/).filter((l) => l.trim()).pop() || '').trim();
    for (const c of ['ATE0', 'ATL0', 'ATS1', 'ATH0', 'ATAT1']) await this.sendRaw(c);
    await this.sendRaw('ATSP' + protocol);
    const probe = (await this.sendRaw('0100', 20000)).toUpperCase();
    if (!parseMessages(probe).some((x) => x.length >= 2 && x[0] === 0x41)) {
      throw new ElmError('The adapter is working, but the vehicle did not answer. Turn the ignition ON (or start the engine) and try again.');
    }
    const dp = (await this.sendRaw('ATDPN')).trim().toUpperCase();
    this.protocolNumber = dp.slice(-1) || '?';
    this.isCan = '6789ABC'.includes(this.protocolNumber);
  }

  /** Sends an OBD request and returns each ECU's payload after the mode (and PID) bytes. */
  async query(mode, pid = null, extra = '', timeoutMs = 5000) {
    const h2 = (n) => n.toString(16).toUpperCase().padStart(2, '0');
    const text = await this.sendRaw(h2(mode) + (pid != null ? h2(pid) : '') + extra, timeoutMs);
    const responseMode = mode + 0x40;
    const result = [];
    for (const msg of parseMessages(text)) {
      if (!msg.length || msg[0] !== responseMode) continue;
      if (pid == null) result.push(msg.slice(1));
      else if (msg.length >= 2 && msg[1] === pid) result.push(msg.slice(2));
    }
    if (!result.length) {
      const upper = text.toUpperCase();
      const err = VEHICLE_ERRORS.find((e) => upper.includes(e));
      if (err) throw new ElmError(`Vehicle communication error (${err}). Check the ignition is ON and the adapter is seated.`);
    }
    return result;
  }
}

// ---------------------------------------------------------------- trouble codes

export function decodeDtc(a, b) {
  const letter = 'PCBU'[(a >> 6) & 3];
  return letter + ((a >> 4) & 3) + (a & 0xf).toString(16).toUpperCase() + b.toString(16).toUpperCase().padStart(2, '0');
}

/** CAN payloads start with a count byte (odd length); older protocols use padded 6-byte groups. */
export function parseDtcPayload(payload) {
  const data = payload.length % 2 === 1 ? payload.slice(1) : payload;
  const out = [];
  for (let i = 0; i + 1 < data.length; i += 2) {
    if (data[i] || data[i + 1]) out.push(decodeDtc(data[i], data[i + 1]));
  }
  return out;
}

const DB = {};
const add = (c, d) => { DB[c] = d; };
const pad2 = (n) => String(n).padStart(2, '0');
(() => {
  const bs = (b, s) => `Bank ${b} Sensor ${s}`;
  [['P0010', 'Intake Camshaft Position Actuator Circuit (Bank 1)'],
    ['P0011', 'Intake Camshaft Timing Over-Advanced or System Performance (Bank 1)'],
    ['P0012', 'Intake Camshaft Timing Over-Retarded (Bank 1)'],
    ['P0013', 'Exhaust Camshaft Position Actuator Circuit (Bank 1)'],
    ['P0014', 'Exhaust Camshaft Timing Over-Advanced or System Performance (Bank 1)'],
    ['P0015', 'Exhaust Camshaft Timing Over-Retarded (Bank 1)'],
    ['P0016', 'Crankshaft/Camshaft Position Correlation (Bank 1 Sensor A)'],
    ['P0017', 'Crankshaft/Camshaft Position Correlation (Bank 1 Sensor B)'],
    ['P0018', 'Crankshaft/Camshaft Position Correlation (Bank 2 Sensor A)'],
    ['P0019', 'Crankshaft/Camshaft Position Correlation (Bank 2 Sensor B)'],
    ['P0020', 'Intake Camshaft Position Actuator Circuit (Bank 2)'],
    ['P0021', 'Intake Camshaft Timing Over-Advanced or System Performance (Bank 2)'],
    ['P0022', 'Intake Camshaft Timing Over-Retarded (Bank 2)'],
    ['P0030', `HO2S Heater Control Circuit (${bs(1, 1)})`], ['P0031', `HO2S Heater Control Circuit Low (${bs(1, 1)})`],
    ['P0032', `HO2S Heater Control Circuit High (${bs(1, 1)})`], ['P0036', `HO2S Heater Control Circuit (${bs(1, 2)})`],
    ['P0037', `HO2S Heater Control Circuit Low (${bs(1, 2)})`], ['P0038', `HO2S Heater Control Circuit High (${bs(1, 2)})`],
    ['P0050', `HO2S Heater Control Circuit (${bs(2, 1)})`], ['P0051', `HO2S Heater Control Circuit Low (${bs(2, 1)})`],
    ['P0052', `HO2S Heater Control Circuit High (${bs(2, 1)})`], ['P0056', `HO2S Heater Control Circuit (${bs(2, 2)})`],
    ['P0057', `HO2S Heater Control Circuit Low (${bs(2, 2)})`], ['P0058', `HO2S Heater Control Circuit High (${bs(2, 2)})`],
    ['P0068', 'MAP/MAF - Throttle Position Correlation'],
    ['P0087', 'Fuel Rail/System Pressure Too Low'], ['P0088', 'Fuel Rail/System Pressure Too High'],
    ['P0100', 'Mass or Volume Air Flow (MAF) Circuit Malfunction'], ['P0101', 'Mass or Volume Air Flow (MAF) Circuit Range/Performance'],
    ['P0102', 'Mass or Volume Air Flow (MAF) Circuit Low Input'], ['P0103', 'Mass or Volume Air Flow (MAF) Circuit High Input'],
    ['P0106', 'Manifold Absolute Pressure (MAP) Circuit Range/Performance'], ['P0107', 'Manifold Absolute Pressure (MAP) Circuit Low Input'],
    ['P0108', 'Manifold Absolute Pressure (MAP) Circuit High Input'],
    ['P0110', 'Intake Air Temperature Sensor Circuit Malfunction'], ['P0111', 'Intake Air Temperature Sensor Circuit Range/Performance'],
    ['P0112', 'Intake Air Temperature Sensor Circuit Low Input'], ['P0113', 'Intake Air Temperature Sensor Circuit High Input'],
    ['P0115', 'Engine Coolant Temperature Sensor Circuit Malfunction'], ['P0116', 'Engine Coolant Temperature Sensor Circuit Range/Performance'],
    ['P0117', 'Engine Coolant Temperature Sensor Circuit Low Input'], ['P0118', 'Engine Coolant Temperature Sensor Circuit High Input'],
    ['P0120', 'Throttle Position Sensor A Circuit Malfunction'], ['P0121', 'Throttle Position Sensor A Circuit Range/Performance'],
    ['P0122', 'Throttle Position Sensor A Circuit Low Input'], ['P0123', 'Throttle Position Sensor A Circuit High Input'],
    ['P0125', 'Insufficient Coolant Temperature for Closed Loop Fuel Control'],
    ['P0128', 'Coolant Thermostat (Coolant Temperature Below Thermostat Regulating Temperature)'],
  ].forEach(([c, d]) => add(c, d));
  const o2 = ['Circuit Malfunction', 'Circuit Low Voltage', 'Circuit High Voltage', 'Circuit Slow Response',
    'Circuit No Activity Detected', 'Heater Circuit Malfunction'];
  [[130, 1, 1], [136, 1, 2], [150, 2, 1], [156, 2, 2]].forEach(([base, b, s]) =>
    o2.forEach((t, i) => add('P0' + String(base + i).padStart(3, '0'), `O2 Sensor ${t} (${bs(b, s)})`)));
  [['P0170', 'Fuel Trim Malfunction (Bank 1)'], ['P0171', 'System Too Lean (Bank 1)'], ['P0172', 'System Too Rich (Bank 1)'],
    ['P0173', 'Fuel Trim Malfunction (Bank 2)'], ['P0174', 'System Too Lean (Bank 2)'], ['P0175', 'System Too Rich (Bank 2)'],
    ['P0190', 'Fuel Rail Pressure Sensor Circuit Malfunction'], ['P0191', 'Fuel Rail Pressure Sensor Circuit Range/Performance'],
    ['P0192', 'Fuel Rail Pressure Sensor Circuit Low Input'], ['P0193', 'Fuel Rail Pressure Sensor Circuit High Input'],
    ['P0200', 'Injector Circuit Malfunction'],
  ].forEach(([c, d]) => add(c, d));
  for (let i = 1; i <= 12; i++) {
    add('P02' + pad2(i), `Injector Circuit Malfunction - Cylinder ${i}`);
    add('P03' + pad2(i), `Cylinder ${i} Misfire Detected`);
    add('P03' + pad2(50 + i), `Ignition Coil ${String.fromCharCode(64 + i)} (Cylinder ${i}) Primary/Secondary Circuit`);
  }
  [['P0217', 'Engine Coolant Over-Temperature Condition'], ['P0218', 'Transmission Fluid Over-Temperature Condition'],
    ['P0219', 'Engine Overspeed Condition'], ['P0220', 'Throttle Position Sensor B Circuit Malfunction'],
    ['P0221', 'Throttle Position Sensor B Circuit Range/Performance'], ['P0222', 'Throttle Position Sensor B Circuit Low Input'],
    ['P0223', 'Throttle Position Sensor B Circuit High Input'], ['P0230', 'Fuel Pump Primary Circuit Malfunction'],
    ['P0234', 'Turbocharger/Supercharger Overboost Condition'], ['P0299', 'Turbocharger/Supercharger Underboost Condition'],
    ['P0300', 'Random/Multiple Cylinder Misfire Detected'], ['P0316', 'Misfire Detected on Startup (First 1000 Revolutions)'],
    ['P0325', 'Knock Sensor 1 Circuit Malfunction (Bank 1)'], ['P0326', 'Knock Sensor 1 Circuit Range/Performance (Bank 1)'],
    ['P0327', 'Knock Sensor 1 Circuit Low Input (Bank 1)'], ['P0328', 'Knock Sensor 1 Circuit High Input (Bank 1)'],
    ['P0330', 'Knock Sensor 2 Circuit Malfunction (Bank 2)'], ['P0332', 'Knock Sensor 2 Circuit Low Input (Bank 2)'],
    ['P0333', 'Knock Sensor 2 Circuit High Input (Bank 2)'],
    ['P0335', 'Crankshaft Position Sensor A Circuit Malfunction'], ['P0336', 'Crankshaft Position Sensor A Circuit Range/Performance'],
    ['P0339', 'Crankshaft Position Sensor A Circuit Intermittent'],
    ['P0340', 'Camshaft Position Sensor A Circuit Malfunction (Bank 1)'], ['P0341', 'Camshaft Position Sensor A Circuit Range/Performance (Bank 1)'],
    ['P0344', 'Camshaft Position Sensor A Circuit Intermittent (Bank 1)'], ['P0345', 'Camshaft Position Sensor A Circuit Malfunction (Bank 2)'],
    ['P0400', 'Exhaust Gas Recirculation (EGR) Flow Malfunction'], ['P0401', 'Exhaust Gas Recirculation (EGR) Flow Insufficient Detected'],
    ['P0402', 'Exhaust Gas Recirculation (EGR) Flow Excessive Detected'], ['P0403', 'Exhaust Gas Recirculation (EGR) Circuit Malfunction'],
    ['P0404', 'Exhaust Gas Recirculation (EGR) Circuit Range/Performance'], ['P0405', 'Exhaust Gas Recirculation (EGR) Sensor A Circuit Low'],
    ['P0410', 'Secondary Air Injection System Malfunction'], ['P0411', 'Secondary Air Injection System Incorrect Flow Detected'],
    ['P0420', 'Catalyst System Efficiency Below Threshold (Bank 1)'], ['P0421', 'Warm Up Catalyst Efficiency Below Threshold (Bank 1)'],
    ['P0430', 'Catalyst System Efficiency Below Threshold (Bank 2)'], ['P0431', 'Warm Up Catalyst Efficiency Below Threshold (Bank 2)'],
    ['P0440', 'Evaporative Emission (EVAP) System Malfunction'], ['P0441', 'Evaporative Emission (EVAP) System Incorrect Purge Flow'],
    ['P0442', 'Evaporative Emission (EVAP) System Leak Detected (Small Leak)'], ['P0443', 'Evaporative Emission (EVAP) Purge Control Valve Circuit'],
    ['P0446', 'Evaporative Emission (EVAP) Vent Control Circuit Malfunction'], ['P0449', 'Evaporative Emission (EVAP) Vent Valve/Solenoid Circuit Malfunction'],
    ['P0451', 'Evaporative Emission (EVAP) Pressure Sensor Range/Performance'], ['P0452', 'Evaporative Emission (EVAP) Pressure Sensor Low Input'],
    ['P0453', 'Evaporative Emission (EVAP) Pressure Sensor High Input'],
    ['P0455', 'Evaporative Emission (EVAP) System Leak Detected (Large Leak / No Flow)'],
    ['P0456', 'Evaporative Emission (EVAP) System Leak Detected (Very Small Leak)'],
    ['P0457', 'Evaporative Emission (EVAP) System Leak Detected (Fuel Cap Loose/Off)'],
    ['P0496', 'Evaporative Emission (EVAP) System High Purge Flow'],
    ['P0460', 'Fuel Level Sensor Circuit Malfunction'], ['P0461', 'Fuel Level Sensor Circuit Range/Performance'],
    ['P0462', 'Fuel Level Sensor Circuit Low Input'], ['P0463', 'Fuel Level Sensor Circuit High Input'],
    ['P0480', 'Cooling Fan 1 Control Circuit Malfunction'],
    ['P0500', 'Vehicle Speed Sensor Malfunction'], ['P0501', 'Vehicle Speed Sensor Range/Performance'],
    ['P0505', 'Idle Air Control System Malfunction'], ['P0506', 'Idle Control System RPM Lower Than Expected'],
    ['P0507', 'Idle Control System RPM Higher Than Expected'],
    ['P0520', 'Engine Oil Pressure Sensor/Switch Circuit Malfunction'], ['P0521', 'Engine Oil Pressure Sensor/Switch Range/Performance'],
    ['P0522', 'Engine Oil Pressure Sensor/Switch Low Voltage'], ['P0523', 'Engine Oil Pressure Sensor/Switch High Voltage'],
    ['P0524', 'Engine Oil Pressure Too Low'], ['P0530', 'A/C Refrigerant Pressure Sensor Circuit Malfunction'],
    ['P0562', 'System Voltage Low'], ['P0563', 'System Voltage High'], ['P0571', 'Brake Switch A Circuit Malfunction'],
    ['P0600', 'Serial Communication Link Malfunction'], ['P0601', 'Internal Control Module Memory Check Sum Error'],
    ['P0602', 'Control Module Programming Error'], ['P0603', 'Internal Control Module Keep Alive Memory (KAM) Error'],
    ['P0604', 'Internal Control Module Random Access Memory (RAM) Error'], ['P0606', 'Control Module Processor Fault'],
    ['P0700', 'Transmission Control System Malfunction (MIL Request)'], ['P0705', 'Transmission Range Sensor Circuit Malfunction (PRNDL Input)'],
    ['P0715', 'Input/Turbine Speed Sensor Circuit Malfunction'], ['P0720', 'Output Speed Sensor Circuit Malfunction'],
    ['P0730', 'Incorrect Gear Ratio'], ['P0731', 'Gear 1 Incorrect Ratio'], ['P0732', 'Gear 2 Incorrect Ratio'],
    ['P0733', 'Gear 3 Incorrect Ratio'], ['P0734', 'Gear 4 Incorrect Ratio'],
    ['P0740', 'Torque Converter Clutch Circuit Malfunction'], ['P0741', 'Torque Converter Clutch Circuit Performance or Stuck Off'],
    ['P0750', 'Shift Solenoid A Malfunction'], ['P0755', 'Shift Solenoid B Malfunction'], ['P0760', 'Shift Solenoid C Malfunction'],
    ['P0841', 'Transmission Fluid Pressure Sensor/Switch A Circuit Range/Performance'], ['P0A80', 'Replace Hybrid Battery Pack'],
    ['P2096', 'Post Catalyst Fuel Trim System Too Lean (Bank 1)'], ['P2097', 'Post Catalyst Fuel Trim System Too Rich (Bank 1)'],
    ['P2101', 'Throttle Actuator Control Motor Circuit Range/Performance'], ['P2111', 'Throttle Actuator Control System - Stuck Open'],
    ['P2112', 'Throttle Actuator Control System - Stuck Closed'], ['P2119', 'Throttle Actuator Control Throttle Body Range/Performance'],
    ['P2135', 'Throttle/Pedal Position Sensor A/B Voltage Correlation'], ['P2138', 'Throttle/Pedal Position Sensor D/E Voltage Correlation'],
    ['P2187', 'System Too Lean at Idle (Bank 1)'], ['P2188', 'System Too Rich at Idle (Bank 1)'], ['P2189', 'System Too Lean at Idle (Bank 2)'],
    ['P2195', 'O2 Sensor Signal Stuck Lean (Bank 1 Sensor 1)'], ['P2196', 'O2 Sensor Signal Stuck Rich (Bank 1 Sensor 1)'],
    ['P2270', 'O2 Sensor Signal Stuck Lean (Bank 1 Sensor 2)'], ['P2271', 'O2 Sensor Signal Stuck Rich (Bank 1 Sensor 2)'],
    ['P2A00', 'O2 Sensor Circuit Range/Performance (Bank 1 Sensor 1)'],
    ['U0001', 'High Speed CAN Communication Bus'], ['U0073', 'Control Module Communication Bus A Off'],
    ['U0100', 'Lost Communication With ECM/PCM A'], ['U0101', 'Lost Communication With TCM (Transmission)'],
    ['U0121', 'Lost Communication With ABS Control Module'], ['U0140', 'Lost Communication With Body Control Module'],
    ['U0151', 'Lost Communication With Restraints (Airbag) Control Module'], ['U0155', 'Lost Communication With Instrument Panel Cluster'],
    ['C0035', 'Left Front Wheel Speed Sensor Circuit'], ['C0040', 'Right Front Wheel Speed Sensor Circuit'],
    ['C0045', 'Left Rear Wheel Speed Sensor Circuit'], ['C0050', 'Right Rear Wheel Speed Sensor Circuit'],
  ].forEach(([c, d]) => add(c, d));
})();

export const describeFromDb = (code) => DB[code.toUpperCase()] || null;

// ---------------------------------------------------------------- analysis

export const Severity = {
  LOW: { rank: 0, label: 'Low', meaning: 'Not urgent. Fix when convenient; usually emissions-related.' },
  MODERATE: { rank: 1, label: 'Moderate', meaning: 'Have it checked soon. May hurt fuel economy, drivability, or inspection.' },
  HIGH: { rank: 2, label: 'High', meaning: 'Repair soon. Continued driving can damage expensive parts.' },
  CRITICAL: { rank: 3, label: 'Critical', meaning: 'Stop driving as soon as it is safe. Risk of engine damage or safety issue.' },
};

export const CodeStatus = {
  STORED: { label: 'Stored', explanation: 'Confirmed fault. This is what turns on the Check Engine light.' },
  PENDING: { label: 'Pending', explanation: 'Seen once. Becomes a stored code if it happens again on another drive.' },
  PERMANENT: { label: 'Permanent', explanation: 'Cannot be erased by a scanner. Clears itself after the car re-tests and confirms the repair.' },
};

const num = (c) => parseInt(c.slice(1), 10);
const inRange = (c, letter, from, to) => c.length === 5 && c[0] === letter && /^\d{4}$/.test(c.slice(1)) && num(c) >= from && num(c) <= to;
export const cylinderOf = (c) => (inRange(c, 'P', 301, 312) ? num(c) - 300
  : inRange(c, 'P', 351, 362) ? num(c) - 350 : inRange(c, 'P', 201, 212) ? num(c) - 200 : null);
const isMisfire = (c) => inRange(c, 'P', 300, 316);
const isLean = (c) => ['P0171', 'P0174', 'P2187', 'P2189'].includes(c);
const isRich = (c) => ['P0172', 'P0175', 'P2188'].includes(c);
const isCatalyst = (c) => inRange(c, 'P', 420, 434);
const isEvap = (c) => inRange(c, 'P', 440, 457) || c === 'P0496';
const isO2Heater = (c) => inRange(c, 'P', 30, 38) || inRange(c, 'P', 50, 58) || ['P0135', 'P0141', 'P0155', 'P0161'].includes(c);
const isO2Sensor = (c) => inRange(c, 'P', 130, 167) || ['P2195', 'P2196', 'P2270', 'P2271', 'P2A00'].includes(c);
const isTransmission = (c) => c.length === 5 && c.startsWith('P0') && '789'.includes(c[2]);

const K = (severity, causes, advice) => ({ severity, causes, advice });
const S = Severity;

function knowledge(c) {
  const cyl = cylinderOf(c);
  if (isLean(c)) return K(S.MODERATE, ['Vacuum leak (cracked hose, PCV valve/hose, intake gasket)', 'Dirty or failing mass air flow (MAF) sensor',
    'Weak fuel pump, clogged fuel filter, or low fuel pressure', 'Exhaust leak ahead of the front O2 sensor'],
  'Engine is getting too much air or too little fuel. Inspect for vacuum leaks and clean the MAF sensor first; those are the cheapest common fixes.');
  if (isRich(c)) return K(S.MODERATE, ['Leaking or stuck-open fuel injector', 'Fuel pressure too high (bad regulator)',
    'Dirty/faulty MAF sensor or faulty coolant temp sensor', 'EVAP purge valve stuck open'],
  'Engine is running rich. Long-term this can foul spark plugs and damage the catalytic converter.');
  if (c === 'P0300') return K(S.HIGH, ['Worn spark plugs or plug wires', 'Vacuum leak or lean fuel condition', 'Low fuel pressure / clogged injectors', 'Low compression or valve problem'],
    'Misfires affect several cylinders, so look for a shared cause (fuel, air, plugs). If the Check Engine light is FLASHING, stop driving: unburned fuel can overheat and destroy the catalytic converter.');
  if (inRange(c, 'P', 301, 312)) return K(S.HIGH, [`Worn spark plug in cylinder ${cyl}`, `Failing ignition coil for cylinder ${cyl}`,
    'Clogged or failing fuel injector for that cylinder', 'Low compression (valve, head gasket, rings)'],
  `Quick test: swap the coil from cylinder ${cyl} with a neighbor, clear codes, and drive. If the misfire moves, replace the coil. If the light is FLASHING, stop driving.`);
  if (c === 'P0316') return K(S.HIGH, ['Moisture in coils/plugs', 'Low fuel pressure at start', 'Worn spark plugs'], 'Misfire right after starting. Check plugs, coils and fuel pressure.');
  if (inRange(c, 'P', 351, 362)) return K(S.HIGH, ['Failed ignition coil', 'Damaged coil connector or wiring', 'Engine computer coil driver fault (rare)'],
    `Usually leads to a misfire in cylinder ${cyl}. Inspect the connector, then replace the coil.`);
  if (inRange(c, 'P', 200, 212)) return K(S.HIGH, ['Failed fuel injector', 'Open/shorted injector wiring or connector', 'Blown fuse for injector circuit'],
    'Injector electrical fault. Check the connector and wiring, then the injector resistance.');
  if (isCatalyst(c)) return K(S.MODERATE, ['Worn-out catalytic converter', 'Faulty downstream (rear) O2 sensor', 'Exhaust leak near the O2 sensors',
    'Earlier misfire or rich condition that damaged the converter'],
  'Will fail an emissions (OBD) inspection. Fix any misfire or fuel trim codes first, then rule out an exhaust leak or bad rear O2 sensor before buying a converter.');
  if (c === 'P0455' || c === 'P0457') return K(S.LOW, ['Gas cap loose, missing, or worn seal', 'Disconnected or cracked EVAP hose', 'Faulty purge or vent valve'],
    'Tighten or replace the gas cap first (click it 3 times). The code may take a few drive cycles to clear by itself.');
  if (c === 'P0442' || c === 'P0456') return K(S.LOW, ['Gas cap seal worn', 'Small crack in EVAP hose or charcoal canister', 'Purge or vent valve leaking'],
    'Small fuel-vapor leak. Harmless to drive but will fail an OBD inspection. Start with the gas cap; a smoke test finds the rest.');
  if (isEvap(c)) return K(S.LOW, ['Purge or vent valve/solenoid fault', 'EVAP wiring or connector', 'Charcoal canister', 'Gas cap'],
    'Fuel vapor system problem. Not harmful to the engine, but it will fail an OBD emissions inspection.');
  if (isO2Heater(c)) return K(S.MODERATE, ['O2 sensor heater element burned out', 'Blown O2 heater fuse', 'Damaged wiring near the exhaust'],
    'Replace the O2 sensor named in the code (heater failures are almost always the sensor). Check the fuse first if several heater codes appear together.');
  if (isO2Sensor(c)) return K(S.MODERATE, ['Aging O2 sensor', 'Exhaust leak near the sensor', 'Wiring damage', 'Actual fuel mixture problem'],
    'Check for exhaust leaks and wiring damage before replacing the sensor.');
  if (c === 'P0128' || c === 'P0125') return K(S.LOW, ['Thermostat stuck open', 'Faulty coolant temperature sensor', 'Low coolant level'],
    'Engine warms up too slowly. Usually a thermostat. Lower fuel economy and weak cabin heat.');
  if (c === 'P0217') return K(S.CRITICAL, ['Low coolant / leak', 'Failed water pump', 'Thermostat stuck closed', 'Radiator fan not working', 'Blown head gasket'],
    'ENGINE IS OVERHEATING. Pull over and turn the engine off. Do not open the radiator cap while hot.');
  if (c === 'P0524') return K(S.CRITICAL, ['Low engine oil level', 'Worn oil pump or engine bearings', 'Wrong oil viscosity', 'Faulty oil pressure sensor'],
    'LOW OIL PRESSURE. Stop the engine and check the oil level. Running without oil pressure destroys an engine in minutes.');
  if (inRange(c, 'P', 520, 523)) return K(S.MODERATE, ['Faulty oil pressure sensor/switch', 'Wiring or connector', 'Actual low oil pressure'], 'Check the oil level first, then the sensor and its wiring.');
  if (c === 'P0219') return K(S.HIGH, ['Engine over-revved (missed shift)', 'Transmission slipping'], 'Engine exceeded safe RPM. Have it checked.');
  if (c === 'P0218') return K(S.HIGH, ['Low transmission fluid', 'Heavy towing in hot weather', 'Clogged transmission cooler'], 'Transmission is overheating. Let it cool and check the fluid.');
  if (inRange(c, 'P', 335, 339)) return K(S.HIGH, ['Failing crankshaft position sensor', 'Damaged sensor wiring', 'Damaged reluctor (tone) ring'],
    'A failing crank sensor can make the engine stall or not start. Repair soon.');
  if (inRange(c, 'P', 340, 349)) return K(S.HIGH, ['Failing camshaft position sensor', 'Wiring/connector', 'Timing chain or belt problem'], 'Can cause hard starting or stalling. Repair soon.');
  if (inRange(c, 'P', 16, 19)) return K(S.HIGH, ['Stretched timing chain or jumped timing belt', 'Faulty variable valve timing (VVT) solenoid', 'Low or dirty engine oil', 'Faulty cam/crank sensor'],
    'Cam and crank are out of sync. Check oil level first; a stretched timing chain must be fixed before it damages the engine.');
  if (inRange(c, 'P', 10, 22)) return K(S.MODERATE, ['Low or dirty engine oil / wrong viscosity', 'Sticking VVT (oil control) solenoid', 'Timing chain wear'],
    'Variable valve timing problem. Change the oil with the correct grade first; then test the VVT solenoid.');
  if (inRange(c, 'P', 100, 103)) return K(S.MODERATE, ['Dirty MAF sensor', 'Air leak between MAF and throttle body', 'Clogged air filter', 'MAF wiring/connector'],
    'Clean the MAF with MAF-specific cleaner and inspect the intake duct for cracks.');
  if (inRange(c, 'P', 106, 108)) return K(S.MODERATE, ['Faulty MAP sensor', 'Cracked MAP vacuum hose', 'Wiring/connector'], 'Check the MAP sensor hose and connector.');
  if (inRange(c, 'P', 110, 118)) return K(S.MODERATE, ['Unplugged or faulty temperature sensor', 'Damaged wiring/connector'], 'Sensor electrical fault. Check the connector, then replace the sensor.');
  if (inRange(c, 'P', 120, 123) || inRange(c, 'P', 220, 223) || ['P2135', 'P2138'].includes(c)) return K(S.HIGH,
    ['Faulty throttle or pedal position sensor', 'Dirty electronic throttle body', 'Wiring/connector'], 'May cause reduced power (limp mode) or poor throttle response. Repair soon.');
  if (['P2101', 'P2111', 'P2112', 'P2119'].includes(c)) return K(S.HIGH, ['Dirty or failing electronic throttle body', 'Throttle motor wiring', 'Carbon buildup'],
    'Car may go into limp mode. Clean or replace the throttle body.');
  if (c === 'P0087' || inRange(c, 'P', 190, 193) || c === 'P0230') return K(S.HIGH, ['Weak fuel pump', 'Clogged fuel filter', 'Faulty fuel pressure sensor or regulator', 'Fuel pump relay/wiring'],
    'Low fuel pressure can cause stalling and no-start. Have fuel pressure tested.');
  if (c === 'P0088') return K(S.HIGH, ['Faulty fuel pressure regulator', 'Fuel rail pressure sensor'], 'Fuel pressure too high. Have it tested.');
  if (c === 'P0299') return K(S.MODERATE, ['Boost leak (cracked intercooler hose)', 'Wastegate stuck open', 'Failing turbocharger'], 'Low boost = low power. Check intercooler hoses and clamps first.');
  if (c === 'P0234') return K(S.HIGH, ['Wastegate stuck closed', 'Boost control solenoid fault'], 'Overboost can damage the engine. Avoid hard acceleration until repaired.');
  if (inRange(c, 'P', 400, 405)) return K(S.MODERATE, ['Carbon-clogged EGR passages', 'Stuck or faulty EGR valve', 'EGR vacuum/electrical problem'],
    'Clean the EGR valve and passages; replace the valve if it is stuck. Can cause pinging/knock.');
  if (c === 'P0410' || c === 'P0411') return K(S.LOW, ['Failed secondary air pump', 'Stuck check valve', 'Pump relay/fuse'], 'Emissions-only system used during cold start. Will fail an OBD inspection.');
  if (inRange(c, 'P', 325, 334)) return K(S.MODERATE, ['Faulty knock sensor', 'Wiring/connector', 'Actual engine knock (low-octane fuel)'],
    'Engine may lose some power and fuel economy. Use the recommended fuel grade.');
  if (inRange(c, 'P', 460, 463)) return K(S.LOW, ['Faulty fuel level sending unit', 'Wiring/connector'], 'Fuel gauge may read wrong. Track mileage between fill-ups until repaired.');
  if (c === 'P0480') return K(S.HIGH, ['Failed cooling fan relay', 'Cooling fan motor', 'Fuse or wiring'],
    'Cooling fan may not run, which can overheat the engine in traffic. Watch the temperature gauge.');
  if (c === 'P0500' || c === 'P0501') return K(S.MODERATE, ['Faulty vehicle speed sensor', 'Wiring/connector', 'ABS wheel speed sensor (on some cars)'],
    'Speedometer, cruise control and shifting may misbehave.');
  if (inRange(c, 'P', 505, 507)) return K(S.LOW, ['Dirty throttle body or idle air control valve', 'Vacuum leak', 'PCV valve'], 'Clean the throttle body and check for vacuum leaks.');
  if (c === 'P0562') return K(S.MODERATE, ['Weak or failing battery', 'Failing alternator', 'Loose or corroded battery cables / ground'],
    'Low voltage can set many unrelated codes. Test the battery and charging system before chasing other codes.');
  if (c === 'P0563') return K(S.MODERATE, ['Faulty alternator voltage regulator', 'Poor battery sense wiring'], 'Overcharging can damage the battery and electronics.');
  if (c === 'P0571') return K(S.MODERATE, ['Brake light switch out of adjustment or failed', 'Wiring'], 'Brake lights and cruise control may not work correctly. Check the brake lights.');
  if (inRange(c, 'P', 600, 606)) return K(S.HIGH, ['Engine computer (ECM/PCM) internal fault', 'Poor power/ground to the module', 'Software needing an update'],
    'Check battery voltage and module grounds; a dealer software update often fixes this.');
  if (c === 'P0700') return K(S.MODERATE, ['A fault stored in the transmission control module'],
    'This only says the transmission computer has its own code. A scanner that reads the transmission module is needed for details.');
  if (['P0730', 'P0731', 'P0732', 'P0733', 'P0734', 'P0741'].includes(c)) return K(S.HIGH,
    ['Low or burnt transmission fluid', 'Worn clutches / slipping', 'Faulty shift or TCC solenoid', 'Valve body problem'],
    'Check the transmission fluid level and condition. Slipping can quickly get worse.');
  if (isTransmission(c)) return K(S.MODERATE, ['Transmission sensor or solenoid', 'Wiring/connector', 'Low or dirty fluid'],
    'Check fluid level first. Shifting may be harsh or the car may stay in one gear (limp mode).');
  if (c === 'P0A80') return K(S.HIGH, ['Weak modules in the hybrid battery pack', 'Battery cooling fan blocked/dirty'],
    'Hybrid battery is degrading. Clean the battery cooling fan intake; get a hybrid battery test.');
  if (c === 'P2096' || c === 'P2097') return K(S.MODERATE, ['Exhaust leak', 'Rear O2 sensor', 'Catalytic converter', 'Underlying fuel trim problem'], 'Fix any lean/rich or misfire code first.');
  if (c.startsWith('U')) return K(S.MODERATE, ['Weak battery / low voltage', 'Corroded connector or ground', 'Damaged CAN network wiring', 'Failed module'],
    "Modules aren't talking to each other. Check the battery and grounds first; then the module named in the code.");
  if (inRange(c, 'C', 35, 50)) return K(S.MODERATE, ['Faulty wheel speed sensor', 'Damaged sensor wiring near the wheel', 'Dirty/cracked tone ring or wheel bearing'],
    'ABS and traction control may be disabled. Normal brakes still work.');
  return null;
}

function categoryOf(c) {
  if (c.length < 3) return 'Unknown';
  switch (c[0]) {
    case 'P':
      switch (c[2]) {
        case '0': case '1': return 'Fuel and air metering';
        case '2': return c[1] === '0' ? 'Fuel and air metering (injector circuit)' : 'Fuel, air and emission controls';
        case '3': return 'Ignition system / Misfire';
        case '4': return 'Auxiliary emission controls';
        case '5': return 'Vehicle speed, idle control and auxiliary inputs';
        case '6': return 'Computer and output circuits';
        case '7': case '8': case '9': return 'Transmission';
        case 'A': case 'B': case 'C': return c[1] === '0' ? 'Hybrid propulsion' : 'Fuel and air metering';
        default: return 'Powertrain';
      }
    case 'C': return 'Chassis';
    case 'B': return c.startsWith('B00') ? 'Body - airbag/restraints' : 'Body';
    case 'U': return 'Network communication';
    default: return 'Unknown';
  }
}

function defaultCauses(c) {
  switch (c[0]) {
    case 'U': return ['Low battery voltage', 'Wiring/connector or ground fault', 'Faulty control module'];
    case 'B': return ['Wiring/connector fault', 'Faulty switch, sensor or actuator', 'Body control module'];
    case 'C': return ['Faulty sensor', 'Wiring near the wheel/suspension', 'ABS module'];
    default: return ['Faulty sensor or actuator', 'Wiring or connector problem', 'Mechanical fault in the related system'];
  }
}

export function describeCode(code) {
  const c = code.toUpperCase();
  const system = { P: 'Powertrain (engine & transmission)', C: 'Chassis (ABS, steering, suspension)',
    B: 'Body (airbags, A/C, lighting, comfort)', U: 'Network (module communication)' }[c[0]] || 'Unknown';
  const manufacturerSpecific = c[0] === 'P' ? (c[1] === '1' || (c[1] === '3' && '0123'.includes(c[2] || '0'))) : (c[1] === '1' || c[1] === '2');
  const category = categoryOf(c);
  const k = knowledge(c);
  const description = DB[c] || (manufacturerSpecific
    ? `Manufacturer-specific code (${category}). Look up the exact meaning for your make.`
    : `${category} fault (generic code; exact description not in the offline database)`);
  let defaultSeverity = S.MODERATE;
  if (c.startsWith('B00') || category.includes('Misfire') || category.includes('Hybrid')) defaultSeverity = S.HIGH;
  else if (/emission/i.test(category)) defaultSeverity = S.LOW;
  return {
    code: c, description, system, category, manufacturerSpecific,
    severity: k ? k.severity : defaultSeverity,
    causes: k ? k.causes : defaultCauses(c),
    advice: k ? k.advice : (manufacturerSpecific
      ? "This is a manufacturer-specific code. Search the code together with your car's make and model."
      : 'Inspect wiring and connectors for the affected system, then test the component named in the code.'),
  };
}

/** Looks across all codes, readiness and battery voltage for patterns pointing at a common cause. */
export function analyze(codes, readiness = null, volts = null) {
  const out = [];
  const ins = (title, detail, severity) => out.push({ title, detail, severity });
  const active = new Set(codes.filter((x) => x.status !== CodeStatus.PERMANENT).map((x) => x.code));
  const all = new Set(codes.map((x) => x.code));
  const act = [...active];

  if (!codes.length) {
    ins('No trouble codes', readiness?.milOn
      ? 'The Check Engine light is reported ON but no codes were returned. Some cars keep codes in other modules; try again with the engine running.'
      : 'No stored, pending or permanent codes were found.', S.LOW);
  }
  const misfires = act.filter(isMisfire);
  const cyls = misfires.map(cylinderOf).filter((x) => x != null);
  const lean = act.filter(isLean);
  const rich = act.filter(isRich);

  const crit = ['P0217', 'P0524'].filter((c) => active.has(c));
  if (crit.length) ins('Stop driving', `A critical engine-protection code is present (${crit.join(', ')}). Turn the engine off and check coolant/oil before driving further.`, S.CRITICAL);
  if ((lean.includes('P0171') && lean.includes('P0174')) || (lean.includes('P2187') && lean.includes('P2189'))) {
    ins('Both engine banks are lean', 'When both sides of a V6/V8 run lean, the cause is something they share: a vacuum leak (PCV hose, intake gasket), a dirty MAF sensor, or low fuel pressure. It is rarely an O2 sensor.', S.MODERATE);
  }
  if (rich.includes('P0172') && rich.includes('P0175')) {
    ins('Both engine banks are rich', 'Shared cause likely: high fuel pressure, faulty MAF, leaking purge valve, or a faulty coolant temperature sensor.', S.MODERATE);
  }
  if (lean.length && misfires.length) {
    ins('Lean condition may be causing the misfire', `A lean fuel mixture can make cylinders misfire. Fix the lean code (${lean.join(', ')}) first, then re-check the misfire.`, S.HIGH);
  }
  if (cyls.length >= 2 || (misfires.includes('P0300') && cyls.length)) {
    ins('Multiple cylinders misfiring', `Misfires in cylinders ${[...cyls].sort((a, b) => a - b).join(', ')} point to a shared cause (fuel delivery, vacuum leak, worn plugs) rather than one bad coil.`, S.HIGH);
  }
  for (const cyl of cyls) {
    const coil = 'P03' + pad2(50 + cyl);
    const inj = 'P02' + pad2(cyl);
    if (active.has(coil)) ins(`Cylinder ${cyl}: misfire + coil circuit code`, `${coil} together with the cylinder ${cyl} misfire strongly suggests the ignition coil for cylinder ${cyl}.`, S.HIGH);
    if (active.has(inj)) ins(`Cylinder ${cyl}: misfire + injector circuit code`, `${inj} together with the misfire points to the fuel injector (or its wiring) on cylinder ${cyl}.`, S.HIGH);
  }
  const cats = [...all].filter(isCatalyst);
  if (cats.length && (misfires.length || rich.length)) {
    ins('Fix misfire/fuel codes before the catalytic converter', `Misfires and rich running overheat and damage the converter. Repair those first, drive a few days, then see if ${cats.join(', ')} returns before replacing the converter.`, S.MODERATE);
  }
  if (act.filter(isO2Heater).length >= 2) {
    ins('Several O2 heater codes', 'Multiple O2 sensor heaters failing at once usually means a shared fuse, relay, or wiring problem, not several bad sensors.', S.MODERATE);
  }
  const network = act.filter((c) => c.startsWith('U'));
  const lowVolts = volts != null && volts < 12.0;
  if (network.length >= 2 || (network.length && (active.has('P0562') || lowVolts))) {
    ins('Communication codes - check the battery first', 'Multiple network (U) codes, especially with low voltage, are usually caused by a weak battery, a bad ground, or a corroded connector.', S.MODERATE);
  }
  if (volts != null) {
    if (volts < 11.8) ins(`Low battery voltage (${volts.toFixed(1)} V)`, 'Voltage this low can cause false codes and hard starting. Charge or test the battery.', S.MODERATE);
    else if (volts > 15.2) ins(`High charging voltage (${volts.toFixed(1)} V)`, 'The alternator may be overcharging. Have the charging system tested.', S.MODERATE);
  }
  const corr = [...all].some((c) => inRange(c, 'P', 16, 19) || inRange(c, 'P', 335, 349));
  const vvt = [...all].some((c) => inRange(c, 'P', 10, 15) || inRange(c, 'P', 20, 22));
  if (corr && vvt) ins('Timing / oil related pattern', 'Cam-timing codes together often mean low or dirty oil or a stretched timing chain. Check the oil level and condition first.', S.HIGH);
  const evap = act.filter(isEvap);
  if (evap.length) ins('Start with the gas cap', `EVAP codes (${evap.join(', ')}) are most often a loose or worn gas cap. Tighten or replace it; the code can take several days of driving to clear.`, S.LOW);
  if (active.has('P0128') || active.has('P0125')) {
    ins('Thermostat likely stuck open', 'Engine is not reaching normal temperature. A thermostat replacement usually fixes this and improves fuel economy and heater output.', S.LOW);
  }
  if (codes.some((x) => x.status === CodeStatus.PENDING) && !codes.some((x) => x.status === CodeStatus.STORED)) {
    ins('Only pending codes', 'Pending codes mean a problem was detected once. Keep an eye on it; if it repeats, it will become stored and turn on the Check Engine light.', S.LOW);
  }
  if (codes.some((x) => x.status === CodeStatus.PERMANENT)) {
    ins('Permanent codes present', 'Permanent codes cannot be cleared with a scanner. They erase themselves after the repair is made and the car completes its self-tests over normal driving. They can cause an OBD inspection failure until then.', S.MODERATE);
  }
  if (readiness) {
    const inc = readiness.incomplete;
    if (inc.length) {
      ins(`${inc.length} readiness monitor(s) not complete`, `Not ready: ${inc.map((m) => m.name).join(', ')}. This is normal right after codes are cleared or the battery is disconnected. Drive normally for several days (mix of highway and city) before an emissions inspection. Most states allow at most 1 incomplete monitor on 2001+ vehicles.`, S.LOW);
    } else if (readiness.monitors.some((m) => m.available)) {
      ins('All readiness monitors complete', 'The car has finished its emissions self-tests.', S.LOW);
    }
  }
  // Stable sort: most severe first.
  return out.map((x, i) => [x, i]).sort((a, b) => b[0].severity.rank - a[0].severity.rank || a[1] - b[1]).map((x) => x[0]);
}

// ---------------------------------------------------------------- live data

const word = (d) => d[0] * 256 + d[1];
export const PIDS = [
  [0x0C, 'Engine RPM', 'rpm', 2, (d) => word(d) / 4],
  [0x0D, 'Vehicle speed', 'km/h', 1, (d) => d[0]],
  [0x05, 'Coolant temperature', '°C', 1, (d) => d[0] - 40],
  [0x04, 'Engine load', '%', 1, (d) => (d[0] * 100) / 255],
  [0x11, 'Throttle position', '%', 1, (d) => (d[0] * 100) / 255],
  [0x06, 'Short term fuel trim B1', '%', 1, (d) => ((d[0] - 128) * 100) / 128],
  [0x07, 'Long term fuel trim B1', '%', 1, (d) => ((d[0] - 128) * 100) / 128],
  [0x08, 'Short term fuel trim B2', '%', 1, (d) => ((d[0] - 128) * 100) / 128],
  [0x09, 'Long term fuel trim B2', '%', 1, (d) => ((d[0] - 128) * 100) / 128],
  [0x0B, 'Intake manifold pressure', 'kPa', 1, (d) => d[0]],
  [0x0F, 'Intake air temperature', '°C', 1, (d) => d[0] - 40],
  [0x10, 'Mass air flow', 'g/s', 2, (d) => word(d) / 100],
  [0x0E, 'Timing advance', '°', 1, (d) => d[0] / 2 - 64],
  [0x2F, 'Fuel level', '%', 1, (d) => (d[0] * 100) / 255],
  [0x42, 'Control module voltage', 'V', 2, (d) => word(d) / 1000],
  [0x46, 'Ambient air temperature', '°C', 1, (d) => d[0] - 40],
  [0x5C, 'Engine oil temperature', '°C', 1, (d) => d[0] - 40],
  [0x33, 'Barometric pressure', 'kPa', 1, (d) => d[0]],
  [0x1F, 'Run time since start', 's', 2, (d) => word(d)],
].map(([pid, name, unit, bytes, decode]) => ({ pid, name, unit, bytes, decode }));
export const PID_BY_ID = Object.fromEntries(PIDS.map((p) => [p.pid, p]));
export const FREEZE_FRAME_PIDS = [0x05, 0x0C, 0x0D, 0x04, 0x06, 0x07, 0x0B, 0x11, 0x0F];

export function decodePid(pid, data) {
  const def = PID_BY_ID[pid];
  if (!def || data.length < def.bytes) return null;
  return def.decode(data);
}

/** Returns [text, unit]. Imperial converts °C→°F, km/h→mph, kPa→psi. */
export function formatPid(def, value, imperial = true) {
  let v = value;
  let u = def.unit;
  if (imperial) {
    if (u === '°C') { v = (value * 9) / 5 + 32; u = '°F'; } else if (u === 'km/h') { v = value * 0.621371; u = 'mph'; } else if (u === 'kPa') { v = value * 0.145038; u = 'psi'; }
  }
  const text = ['rpm', 's', '°F', '°C', 'mph', 'km/h'].includes(u) ? String(Math.round(v)) : u === 'V' ? v.toFixed(2) : v.toFixed(1);
  return [text, u];
}

/** Decodes mode 01 PID 01 (A B C D). */
export function decodeReadiness(p) {
  if (p.length < 4) return null;
  const [a, b, c, d] = p;
  const diesel = (b & 0x08) !== 0;
  const monitors = [];
  ['Misfire', 'Fuel system', 'Comprehensive components'].forEach((name, i) =>
    monitors.push({ name, available: (b & (1 << i)) !== 0, complete: (b & (1 << (i + 4))) === 0 }));
  const names = diesel
    ? ['NMHC catalyst', 'NOx/SCR aftertreatment', null, 'Boost pressure', null, 'Exhaust gas sensor', 'PM filter', 'EGR/VVT system']
    : ['Catalyst', 'Heated catalyst', 'Evaporative system', 'Secondary air system', 'A/C refrigerant', 'Oxygen sensor', 'Oxygen sensor heater', 'EGR/VVT system'];
  names.forEach((name, i) => { if (name) monitors.push({ name, available: (c & (1 << i)) !== 0, complete: (d & (1 << i)) === 0 }); });
  return {
    milOn: (a & 0x80) !== 0, dtcCount: a & 0x7f, compressionIgnition: diesel, monitors,
    get incomplete() { return this.monitors.filter((m) => m.available && !m.complete); },
  };
}

// ---------------------------------------------------------------- scanner

export class Scanner {
  constructor(elm) {
    this.elm = elm;
    this.supportedPids = new Set();
  }

  async connect() {
    await this.elm.initialize();
    try { this.supportedPids = await this.readSupportedPids(); } catch (_) { this.supportedPids = new Set(); }
  }

  async batteryVoltage() {
    try {
      const m = (await this.elm.sendRaw('ATRV')).match(/(\d+(?:\.\d+)?)\s*V/i);
      return m ? parseFloat(m[1]) : null;
    } catch (_) { return null; }
  }

  async readSupportedPids() {
    const supported = new Set();
    for (let base = 0; base <= 0xE0; base += 0x20) {
      const msgs = await this.elm.query(0x01, base);
      if (!msgs.length) break;
      let mask = 0;
      for (const m of msgs) if (m.length >= 4) mask = (mask | ((m[0] << 24) | (m[1] << 16) | (m[2] << 8) | m[3])) >>> 0;
      for (let i = 0; i < 32; i++) if (mask & (1 << (31 - i))) supported.add(base + i + 1);
      if (!supported.has(base + 0x20)) break;
    }
    return supported;
  }

  async readCodes(mode) {
    const msgs = await this.elm.query(mode, null, '', 8000);
    return [...new Set(msgs.flatMap(parseDtcPayload))];
  }

  async readAllCodes() {
    const result = [];
    (await this.readCodes(0x03)).forEach((code) => result.push({ code, status: CodeStatus.STORED }));
    (await this.readCodes(0x07)).forEach((code) => { if (!result.some((r) => r.code === code)) result.push({ code, status: CodeStatus.PENDING }); });
    try { (await this.readCodes(0x0A)).forEach((code) => result.push({ code, status: CodeStatus.PERMANENT })); } catch (e) { if (!(e instanceof ElmError)) throw e; }
    result.forEach((r) => { r.info = describeCode(r.code); });
    return result;
  }

  async clearCodes() {
    const text = await this.elm.sendRaw('04', 8000);
    return parseMessages(text).some((m) => m.length && m[0] === 0x44);
  }

  async readiness() {
    const all = (await this.elm.query(0x01, 0x01)).map(decodeReadiness).filter(Boolean);
    if (!all.length) return null;
    const main = all.reduce((best, r) => (r.monitors.filter((m) => m.available).length > best.monitors.filter((m) => m.available).length ? r : best));
    return {
      monitors: main.monitors,
      compressionIgnition: main.compressionIgnition,
      milOn: all.some((r) => r.milOn),
      dtcCount: all.reduce((s, r) => s + r.dtcCount, 0),
      get incomplete() { return this.monitors.filter((m) => m.available && !m.complete); },
    };
  }

  async readPid(pid) {
    const p = (await this.elm.query(0x01, pid))[0];
    return p ? decodePid(pid, p) : null;
  }

  async freezeFrame() {
    let p;
    try { p = (await this.elm.query(0x02, 0x02, '00'))[0]; } catch (e) { return null; }
    if (!p || p.length < 3 || (p[1] === 0 && p[2] === 0)) return null;
    const triggerCode = decodeDtc(p[1], p[2]);
    const values = [];
    for (const pid of FREEZE_FRAME_PIDS) {
      if (this.supportedPids.size && !this.supportedPids.has(pid)) continue;
      let q;
      try { q = (await this.elm.query(0x02, pid, '00'))[0]; } catch (_) { continue; }
      if (!q || q.length < 2) continue;
      const v = decodePid(pid, q.slice(1));
      if (v != null) values.push({ def: PID_BY_ID[pid], value: v });
    }
    return { triggerCode, values };
  }

  async vin() {
    let msgs;
    try { msgs = await this.elm.query(0x09, 0x02, '', 8000); } catch (_) { return null; }
    if (!msgs.length) return null;
    const text = msgs.flatMap((m) => m.slice(1)).filter((b) => (b >= 0x30 && b <= 0x39) || (b >= 0x41 && b <= 0x5A))
      .map((b) => String.fromCharCode(b)).join('');
    return text.length >= 17 ? text.slice(-17) : text || null;
  }

  async fullScan() {
    const batteryVolts = await this.batteryVoltage();
    const codes = await this.readAllCodes();
    let readiness = null;
    try { readiness = await this.readiness(); } catch (e) { if (!(e instanceof ElmError)) throw e; }
    const freezeFrame = await this.freezeFrame();
    const vin = await this.vin();
    return {
      timestamp: new Date(), vin, adapter: this.elm.adapterVersion, protocol: this.elm.protocolName,
      batteryVolts, codes, readiness, freezeFrame, insights: analyze(codes, readiness, batteryVolts),
    };
  }
}

export function buildReport(r, imperial = true) {
  const L = [];
  L.push('OBD2 DIAGNOSTIC REPORT');
  L.push('Date: ' + r.timestamp.toLocaleString('en-US', { dateStyle: 'medium', timeStyle: 'short' }));
  L.push('VIN: ' + (r.vin || 'not reported'));
  L.push('Protocol: ' + r.protocol);
  if (r.adapter) L.push('Adapter: ' + r.adapter);
  if (r.batteryVolts != null) L.push(`Battery: ${r.batteryVolts.toFixed(1)} V`);
  if (r.readiness) L.push('Check Engine light: ' + (r.readiness.milOn ? 'ON' : 'OFF'));
  L.push('', `TROUBLE CODES (${r.codes.length})`);
  if (!r.codes.length) L.push('  None found');
  for (const c of r.codes) {
    const i = c.info;
    L.push(`- ${i.code} [${c.status.label}] - ${i.description}`);
    L.push(`    Severity: ${i.severity.label}. ${i.severity.meaning}`);
    L.push(`    System: ${i.system}`);
    L.push(`    Likely causes: ${i.causes.join('; ')}`);
    L.push(`    What to do: ${i.advice}`);
  }
  if (r.insights.length) {
    L.push('', 'ANALYSIS');
    r.insights.forEach((x) => L.push(`* [${x.severity.label}] ${x.title}: ${x.detail}`));
  }
  if (r.freezeFrame) {
    L.push('', `FREEZE FRAME (conditions when ${r.freezeFrame.triggerCode} was set)`);
    r.freezeFrame.values.forEach(({ def, value }) => { const [t, u] = formatPid(def, value, imperial); L.push(`  ${def.name}: ${t} ${u}`); });
  }
  if (r.readiness) {
    L.push('', 'EMISSIONS READINESS MONITORS');
    r.readiness.monitors.filter((m) => m.available).forEach((m) => L.push(`  ${m.name}: ${m.complete ? 'Complete' : 'NOT complete'}`));
  }
  L.push('', 'Note: this report is informational. Have a qualified mechanic confirm before making repairs.');
  return L.join('\n');
}

// ---------------------------------------------------------------- demo car

/** Pretend ELM327 + car (CAN). Lean on both banks, cylinder 2 misfire, weak catalytic converter. */
export class SimulatorTransport extends BufferedTransport {
  constructor() {
    super();
    this.start = Date.now();
    this.stored = ['P0171', 'P0174', 'P0302', 'P0420'];
    this.pending = ['P0455'];
    this.permanent = ['P0420'];
    this.reset = false;
    this.partial = '';
    const w = (c, a) => Math.max(0, Math.min(65535, Math.trunc(c + a * Math.sin((Date.now() - this.start) / 2500))));
    this.pids = {
      0x04: () => [w(60, 30)], 0x05: () => [130], 0x06: () => [128 + w(14, 6)], 0x07: () => [146],
      0x08: () => [128 + w(12, 6)], 0x09: () => [145], 0x0B: () => [w(35, 10)],
      0x0C: () => { const r = (750 + w(900, 650)) * 4; return [r >> 8, r & 255]; },
      0x0D: () => [w(55, 30)], 0x0E: () => [152], 0x0F: () => [72],
      0x10: () => { const m = w(900, 500); return [m >> 8, m & 255]; }, 0x11: () => [w(45, 25)],
      0x1F: () => { const s = Math.trunc((Date.now() - this.start) / 1000); return [s >> 8, s & 255]; },
      0x2F: () => [158], 0x33: () => [101], 0x42: () => { const v = 14100 + w(0, 150); return [v >> 8, v & 255]; },
      0x46: () => [69], 0x5C: () => [138],
    };
  }

  async write(bytes) {
    this.partial += new TextDecoder().decode(bytes);
    let i;
    while ((i = this.partial.indexOf('\r')) >= 0) {
      const cmd = this.partial.slice(0, i).trim().toUpperCase().replace(/ /g, '');
      this.partial = this.partial.slice(i + 1);
      const reply = cmd ? this.handle(cmd) : '';
      const bytesOut = new TextEncoder().encode(reply + '\r\r>');
      setTimeout(() => this.push(bytesOut), 15); // small delay like a real adapter
    }
  }

  close() {}

  hex(arr) { return arr.map((b) => b.toString(16).toUpperCase().padStart(2, '0')).join(' '); }

  can(bytes) {
    if (bytes.length <= 7) return this.hex(bytes);
    let s = bytes.length.toString(16).toUpperCase().padStart(3, '0');
    for (let pos = 0, idx = 0; pos < bytes.length; idx++) {
      const n = idx === 0 ? 6 : 7;
      const chunk = bytes.slice(pos, pos + n);
      while (idx > 0 && chunk.length < 7) chunk.push(0);
      s += `\r${(idx % 16).toString(16).toUpperCase()}: ${this.hex(chunk)}`;
      pos += n;
    }
    return s;
  }

  encode(code) {
    const a = ('PCBU'.indexOf(code[0]) << 6) | (parseInt(code[1], 10) << 4) | parseInt(code[2], 16);
    return [a, parseInt(code.slice(3), 16)];
  }

  supportMask(base) {
    let mask = 0;
    for (const pid of [...Object.keys(this.pids).map(Number), 0x01, 0x20, 0x40]) {
      if (pid >= base + 1 && pid <= base + 32) mask = (mask | (1 << (31 - (pid - base - 1)))) >>> 0;
    }
    return [24, 16, 8, 0].map((s) => (mask >>> s) & 255);
  }

  handle(cmd) {
    if (cmd.startsWith('AT')) {
      return { ATZ: 'ELM327 v1.5', ATWS: 'ELM327 v1.5', ATI: 'ELM327 v1.5', ATRV: '12.4V', ATDPN: 'A6' }[cmd] || 'OK';
    }
    if (!/^[0-9A-F]+$/.test(cmd) || cmd.length < 2) return '?';
    const mode = parseInt(cmd.slice(0, 2), 16);
    const pid = cmd.length >= 4 ? parseInt(cmd.slice(2, 4), 16) : null;
    const dtcs = (rm, list) => this.can([rm, list.length, ...list.flatMap((c) => this.encode(c))]);
    switch (mode) {
      case 0x01:
        if (pid == null) return '?';
        if ([0x00, 0x20, 0x40].includes(pid)) return this.can([0x41, pid, ...this.supportMask(pid)]);
        if (pid === 0x01) {
          const a = (this.stored.length ? 0x80 : 0) | this.stored.length;
          return this.hex([0x41, 0x01, a, this.reset ? 0x77 : 0x07, 0x65, this.reset ? 0x65 : 0x04]);
        }
        return this.pids[pid] ? this.hex([0x41, pid, ...this.pids[pid]()]) : 'NO DATA';
      case 0x02:
        if (pid === 0x02) return this.hex([0x42, 0x02, 0x00, ...(this.reset ? [0, 0] : this.encode('P0302'))]);
        if (this.reset || !this.pids[pid]) return 'NO DATA';
        return this.hex([0x42, pid, 0x00, ...this.pids[pid]()]);
      case 0x03: return dtcs(0x43, this.stored);
      case 0x07: return dtcs(0x47, this.pending);
      case 0x0A: return dtcs(0x4A, this.permanent);
      case 0x04: this.stored = []; this.pending = []; this.reset = true; return '44';
      case 0x09: return pid === 0x02 ? this.can([0x49, 0x02, 0x01, ...[...'1HGCM82633A004352'].map((ch) => ch.charCodeAt(0))]) : 'NO DATA';
      default: return 'NO DATA';
    }
  }
}
