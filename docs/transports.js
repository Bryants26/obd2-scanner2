// Browser connections to ELM327 adapters.
import { BufferedTransport, TransportError } from './obd-core.js';

const uuid16 = (n) => `0000${n.toString(16).padStart(4, '0')}-0000-1000-8000-00805f9b34fb`;

// UART-style services used by BLE OBD2 adapters. Web Bluetooth can only open services listed here.
const BLE_SERVICES = [
  uuid16(0xfff0), // most ELM327 BLE clones, Veepeak
  uuid16(0xffe0), // HM-10 style modules
  uuid16(0x18f0), // Vgate iCar Pro BLE, Konnwei
  'e7810a71-73ae-499d-8c15-faa9aef0c3f2', // Vgate / vLinker
  '6e400001-b5a3-f393-e0a9-e50e24dcca9e', // Nordic UART
];

export const bleSupported = () => !!(navigator.bluetooth && navigator.bluetooth.requestDevice);
export const serialSupported = () => !!(navigator.serial && navigator.serial.requestPort);

/** Bluetooth Low Energy adapter via Web Bluetooth (Chrome on Android, Windows, Mac, ChromeOS). */
export class WebBleTransport extends BufferedTransport {
  async connect() {
    if (!bleSupported()) {
      throw new TransportError('This browser cannot use Bluetooth. Open this page in Google Chrome (not Samsung Internet).');
    }
    let device;
    try {
      device = await navigator.bluetooth.requestDevice({ acceptAllDevices: true, optionalServices: BLE_SERVICES });
    } catch (e) {
      throw new TransportError(e.name === 'NotFoundError' ? 'No adapter was selected.' : `Bluetooth error: ${e.message}`);
    }
    this.device = device;
    this.name = device.name || 'BLE adapter';
    device.addEventListener('gattserverdisconnected', () => this.markClosed());
    const server = await device.gatt.connect();

    let notifyChar = null;
    let writeChar = null;
    for (const svcUuid of BLE_SERVICES) {
      let svc;
      try { svc = await server.getPrimaryService(svcUuid); } catch (_) { continue; }
      const chars = await svc.getCharacteristics();
      notifyChar = chars.find((c) => c.properties.notify || c.properties.indicate) || null;
      writeChar = chars.find((c) => c.properties.write || c.properties.writeWithoutResponse) || null;
      if (notifyChar && writeChar) break;
    }
    if (!notifyChar || !writeChar) {
      device.gatt.disconnect();
      throw new TransportError(`"${this.name}" doesn't look like a supported BLE OBD2 adapter. If it is a Classic (paired, PIN 1234) adapter, it will only work with the Android app.`);
    }
    this.writeChar = writeChar;
    notifyChar.addEventListener('characteristicvaluechanged', (ev) => {
      const v = ev.target.value;
      this.push(new Uint8Array(v.buffer, v.byteOffset, v.byteLength));
    });
    await notifyChar.startNotifications();
  }

  async write(bytes) {
    if (this.closed) throw new TransportError('Bluetooth connection lost.');
    for (let i = 0; i < bytes.length; i += 20) {
      const chunk = bytes.slice(i, i + 20);
      if (this.writeChar.properties.writeWithoutResponse) await this.writeChar.writeValueWithoutResponse(chunk);
      else await this.writeChar.writeValueWithResponse(chunk);
    }
  }

  close() {
    try { if (this.device?.gatt?.connected) this.device.gatt.disconnect(); } catch (_) { /* ignore */ }
  }
}

/**
 * Classic Bluetooth (SPP) or USB adapter via Web Serial. Works on desktop Chrome/Edge;
 * on Android it only appears if this Chrome version supports Bluetooth serial ports.
 */
export class WebSerialTransport extends BufferedTransport {
  async connect() {
    if (!serialSupported()) throw new TransportError('This browser does not support serial (Classic Bluetooth) adapters.');
    const SPP = '00001101-0000-1000-8000-00805f9b34fb';
    try {
      this.port = await navigator.serial.requestPort({ allowedBluetoothServiceClassIds: [SPP] });
    } catch (e) {
      throw new TransportError(e.name === 'NotFoundError' ? 'No adapter was selected.' : `Serial error: ${e.message}`);
    }
    this.name = 'Serial adapter';
    await this.port.open({ baudRate: 38400 });
    this.writer = this.port.writable.getWriter();
    this.reader = this.port.readable.getReader();
    (async () => {
      try {
        for (;;) {
          const { value, done } = await this.reader.read();
          if (done) break;
          if (value) this.push(value);
        }
      } catch (_) { /* port closed */ }
      this.markClosed();
    })();
  }

  async write(bytes) {
    if (this.closed) throw new TransportError('Connection lost.');
    await this.writer.write(bytes);
  }

  async close() {
    try { await this.reader?.cancel(); } catch (_) { /* ignore */ }
    try { this.writer?.releaseLock(); } catch (_) { /* ignore */ }
    try { await this.port?.close(); } catch (_) { /* ignore */ }
  }
}
