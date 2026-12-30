import {
  Elm327, Scanner, SimulatorTransport, CodeStatus, PIDS, PID_BY_ID, formatPid, buildReport,
} from './obd-core.js';
import { WebBleTransport, WebSerialTransport, bleSupported, serialSupported } from './transports.js';

const $ = (id) => document.getElementById(id);
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const sevClass = (s) => 'sev-' + s.label.toLowerCase();

const state = {
  transport: null,
  scanner: null,
  connectedName: '',
  result: null,
  busy: false,
  live: false,
  liveValues: {},
  imperial: true,
};

// ---------------------------------------------------------------- UI helpers

function showTab(name) {
  document.querySelectorAll('.tab').forEach((t) => t.classList.toggle('active', t.dataset.tab === name));
  document.querySelectorAll('.panel').forEach((p) => { p.hidden = p.id !== 'tab-' + name; });
  window.scrollTo(0, 0);
}
document.querySelectorAll('.tab').forEach((t) => t.addEventListener('click', () => showTab(t.dataset.tab)));

function setBusy(text) {
  state.busy = !!text;
  $('busy').hidden = !text;
  $('busy-text').textContent = text || '';
  refreshButtons();
}

function refreshButtons() {
  const c = !!state.scanner;
  $('btn-read').disabled = !c || state.busy;
  $('btn-clear').disabled = !c || state.busy;
  $('btn-share').disabled = !state.result;
  $('btn-live').disabled = !c || (state.busy && !state.live);
  $('btn-live').textContent = state.live ? 'Stop' : 'Start live data';
  $('btn-live').classList.toggle('danger', state.live);
  $('btn-send').disabled = !c;
  $('btn-ble').disabled = state.busy || !bleSupported();
  $('btn-serial').disabled = state.busy;
  $('btn-demo').disabled = state.busy;
  $('btn-disconnect').hidden = !c;
  $('conn-status').textContent = c ? `Connected: ${state.connectedName}` : 'Not connected';
  $('conn-dot').classList.toggle('on', c);
}

/** Simple modal. buttons: [{label, cls, value}] → resolves with the chosen value. */
function dialog(html, buttons = [{ label: 'OK', cls: 'primary', value: true }]) {
  const d = $('dialog');
  $('dialog-body').innerHTML = html;
  const actions = $('dialog-actions');
  actions.innerHTML = '';
  return new Promise((resolve) => {
    buttons.forEach((b) => {
      const el = document.createElement('button');
      el.className = 'btn ' + (b.cls || 'outline');
      el.textContent = b.label;
      el.onclick = () => { d.close(); resolve(b.value); };
      actions.appendChild(el);
    });
    d.onclose = () => resolve(undefined);
    d.showModal();
  });
}
const alertMsg = (text) => dialog(`<p>${esc(text)}</p>`);

const logEl = $('log');
function addLog(dir, text) {
  const t = new Date().toLocaleTimeString('en-US', { hour12: false });
  logEl.textContent += `${t} ${dir} ${text.replace(/\r/g, ' | ')}\n`;
  if (logEl.textContent.length > 60000) logEl.textContent = logEl.textContent.slice(-50000);
  logEl.scrollTop = logEl.scrollHeight;
}

// ---------------------------------------------------------------- connect

async function connect(kind) {
  if (state.busy) return;
  await disconnect(true);
  const transport = kind === 'demo' ? new SimulatorTransport() : kind === 'serial' ? new WebSerialTransport() : new WebBleTransport();
  try {
    if (transport.connect) {
      setBusy('Waiting for you to pick the adapter…');
      await transport.connect();
    }
    const name = kind === 'demo' ? 'Demo car' : transport.name;
    setBusy(`Connecting to ${name}… (this can take up to 20 seconds)`);
    const scanner = new Scanner(new Elm327(transport, addLog));
    await scanner.connect();
    state.transport = transport;
    state.scanner = scanner;
    state.connectedName = name;
    renderStatus();
    renderLive();
    await fullScan();
    showTab('codes');
  } catch (e) {
    try { await transport.close(); } catch (_) { /* ignore */ }
    setBusy(null);
    await alertMsg(e.message || 'Connection failed.');
  }
  setBusy(null);
}

async function disconnect(silent = false) {
  stopLive();
  if (state.transport) { try { await state.transport.close(); } catch (_) { /* ignore */ } }
  state.transport = null;
  state.scanner = null;
  state.connectedName = '';
  state.liveValues = {};
  refreshButtons();
  renderLive();
  if (!silent) alertMsg('Disconnected.');
}

$('btn-ble').onclick = () => connect('ble');
$('btn-serial').onclick = () => connect('serial');
$('btn-demo').onclick = () => connect('demo');
$('btn-disconnect').onclick = () => disconnect();

// ---------------------------------------------------------------- codes

async function fullScan() {
  if (!state.scanner) return;
  stopLive();
  setBusy('Reading trouble codes and analyzing…');
  try {
    state.result = await state.scanner.fullScan();
    renderCodes();
    renderStatus();
  } catch (e) {
    setBusy(null);
    await alertMsg('Scan failed: ' + e.message);
  }
  setBusy(null);
}

$('btn-read').onclick = fullScan;

$('btn-clear').onclick = async () => {
  const ok = await dialog(
    '<h3>Clear trouble codes?</h3><p>This turns off the Check Engine light and erases stored codes and freeze-frame data. '
    + 'It also resets the emissions readiness monitors, so the car will NOT pass an emissions inspection until it has been driven for several days.\n\n'
    + 'For best results: engine OFF, key ON.\n\nClearing codes does not fix the problem; they will return if the fault is still there.</p>',
    [{ label: 'Cancel', value: false }, { label: 'Clear codes', cls: 'danger', value: true }],
  );
  if (!ok) return;
  stopLive();
  setBusy('Clearing codes…');
  try {
    const confirmed = await state.scanner.clearCodes();
    if (!confirmed) await alertMsg('The car did not confirm the clear. Make sure the engine is OFF with the key ON.');
  } catch (e) {
    await alertMsg('Clear failed: ' + e.message);
  }
  setBusy(null);
  await fullScan();
};

$('btn-share').onclick = async () => {
  if (!state.result) return;
  const text = buildReport(state.result, state.imperial);
  const title = 'OBD2 diagnostic report' + (state.result.vin ? ` - ${state.result.vin}` : '');
  if (navigator.share) {
    try { await navigator.share({ title, text }); return; } catch (e) { if (e.name === 'AbortError') return; }
  }
  try {
    await navigator.clipboard.writeText(text);
    alertMsg('Report copied. Paste it into a text message or email.');
  } catch (_) {
    dialog(`<h3>Report</h3><textarea class="input" style="width:100%;height:50vh" readonly>${esc(text)}</textarea>`);
  }
};

function renderCodes() {
  const r = state.result;
  const el = $('codes-content');
  if (!r) { el.innerHTML = '<p class="muted">Connect to a vehicle to read trouble codes.</p>'; return; }
  const mil = r.readiness ? r.readiness.milOn : null;
  const count = (s) => r.codes.filter((c) => c.status === s).length;
  let html = `<div class="card summary"><div class="pad">
    <div class="mil"><span class="dot" style="background:${mil === true ? 'var(--high)' : mil === false ? 'var(--low)' : '#9e9e9e'}"></span>
      Check Engine light: ${mil === true ? 'ON' : mil === false ? 'OFF' : 'unknown'}</div>
    <div class="counts">${count(CodeStatus.STORED)} stored · ${count(CodeStatus.PENDING)} pending · ${count(CodeStatus.PERMANENT)} permanent</div>
    ${r.vin ? `<div class="meta">VIN: ${esc(r.vin)}</div>` : ''}
    ${r.batteryVolts != null ? `<div class="meta">Battery: ${r.batteryVolts.toFixed(1)} V</div>` : ''}
  </div></div>`;
  if (r.insights.length) {
    html += '<h3>Analysis</h3>';
    for (const i of r.insights) {
      html += `<div class="card insight" style="background:color-mix(in srgb, var(--${i.severity.label.toLowerCase()}) 10%, white)">
        <div class="title"><span class="badge ${sevClass(i.severity)}">${i.severity.label.toUpperCase()}</span>${esc(i.title)}</div>
        <p>${esc(i.detail)}</p></div>`;
    }
  }
  html += `<h3>Trouble codes (${r.codes.length})</h3>`;
  for (const c of r.codes) {
    const i = c.info;
    html += `<div class="card code" tabindex="0">
      <div class="stripe ${sevClass(i.severity)}"></div>
      <div class="body">
        <div class="head"><span class="id">${esc(i.code)}</span>
          <span class="badge ${sevClass(i.severity)}">${i.severity.label.toUpperCase()}</span>
          <span class="chip">${c.status.label}</span></div>
        <div class="desc">${esc(i.description)}</div>
        <div class="tap">Tap for causes and advice</div>
        <div class="more">
          <div style="color:var(--${i.severity.label.toLowerCase()});font-weight:600">${esc(i.severity.meaning)}</div>
          <div style="margin-top:4px">${c.status.label}: ${esc(c.status.explanation)}</div>
          <div style="margin-top:4px">System: ${esc(i.system)}${i.manufacturerSpecific ? ' (manufacturer-specific)' : ''}</div>
          <h4>Likely causes</h4><ul>${i.causes.map((x) => `<li>${esc(x)}</li>`).join('')}</ul>
          <h4>What to do</h4><div>${esc(i.advice)}</div>
        </div>
      </div></div>`;
  }
  el.innerHTML = html;
  el.querySelectorAll('.code').forEach((card) => {
    const toggle = () => card.classList.toggle('open');
    card.addEventListener('click', toggle);
    card.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggle(); } });
  });
  refreshButtons();
}

// ---------------------------------------------------------------- live data

function livePids() {
  const sup = state.scanner?.supportedPids;
  return PIDS.filter((p) => !sup || !sup.size || sup.has(p.pid));
}

function renderLive() {
  const el = $('live-content');
  if (!state.scanner) { el.innerHTML = '<p class="muted">Connect to a vehicle first.</p>'; refreshButtons(); return; }
  el.innerHTML = '<div class="list">' + livePids().map((p) => {
    const v = state.liveValues[p.pid];
    let val = '<span class="val" style="color:#9e9e9e">--</span>';
    if (v != null) { const [t, u] = formatPid(p, v, state.imperial); val = `<span class="val">${t} <small>${esc(u)}</small></span>`; }
    return `<div class="li" id="pid-${p.pid}"><span>${esc(p.name)}</span>${val}</div>`;
  }).join('') + '</div>';
  refreshButtons();
}

function updateLiveRow(pid) {
  const row = $('pid-' + pid);
  const v = state.liveValues[pid];
  if (!row || v == null) return;
  const [t, u] = formatPid(PID_BY_ID[pid], v, state.imperial);
  row.querySelector('.val').outerHTML = `<span class="val">${t} <small>${esc(u)}</small></span>`;
}

async function startLive() {
  if (!state.scanner || state.live || state.busy) return;
  state.live = true;
  refreshButtons();
  renderLive();
  let failures = 0;
  while (state.live && state.scanner) {
    for (const p of livePids()) {
      if (!state.live) break;
      try {
        const v = await state.scanner.readPid(p.pid);
        if (v != null) { state.liveValues[p.pid] = v; updateLiveRow(p.pid); }
        failures = 0;
      } catch (e) {
        if (++failures >= 5) { stopLive(); alertMsg('Live data stopped: ' + e.message); break; }
      }
    }
  }
}

function stopLive() {
  state.live = false;
  refreshButtons();
}

$('btn-live').onclick = () => (state.live ? stopLive() : startLive());
document.querySelectorAll('input[name=units]').forEach((r) => r.addEventListener('change', () => {
  state.imperial = document.querySelector('input[name=units]:checked').value === 'imperial';
  renderLive();
  renderStatus();
}));

// ---------------------------------------------------------------- status

function renderStatus() {
  const r = state.result;
  const s = state.scanner;
  const row = (k, v) => `<div class="li"><span>${esc(k)}</span><b>${esc(v)}</b></div>`;
  let html = '<h3>Vehicle</h3><div class="list">'
    + row('VIN', r?.vin || '—')
    + row('Protocol', s ? s.elm.protocolName : '—')
    + row('Adapter', s?.elm.adapterVersion || '—')
    + row('Battery', r?.batteryVolts != null ? `${r.batteryVolts.toFixed(1)} V` : '—')
    + row('Live sensors supported', s ? String(livePids().length) : '—')
    + '</div>';
  html += '<h3>Emissions readiness monitors</h3>';
  const rd = r?.readiness;
  if (!rd) html += '<p class="hint">Read codes to see readiness.</p>';
  else {
    html += `<p class="hint">${rd.incomplete.length
      ? `${rd.incomplete.length} monitor(s) not complete. Most states allow at most 1 incomplete on 2001+ vehicles.`
      : 'All supported monitors are complete - ready for an OBD emissions test.'}</p><div class="list">`
      + rd.monitors.filter((m) => m.available).map((m) => `<div class="li"><span>${esc(m.name)}</span>
        <span class="${m.complete ? 'ok' : 'bad'}">${m.complete ? 'Complete' : 'Not complete'}</span></div>`).join('')
      + '</div>';
  }
  html += '<h3>Freeze frame</h3>';
  const ff = r?.freezeFrame;
  if (!ff) html += '<p class="hint">No freeze frame stored.</p>';
  else {
    html += `<p class="hint">Conditions when ${esc(ff.triggerCode)} was set:</p><div class="list">`
      + ff.values.map(({ def, value }) => { const [t, u] = formatPid(def, value, state.imperial); return row(def.name, `${t} ${u}`); }).join('')
      + '</div>';
  }
  $('status-content').innerHTML = html;
}

// ---------------------------------------------------------------- raw commands

$('raw-form').onsubmit = async (e) => {
  e.preventDefault();
  const cmd = $('raw-cmd').value.trim().toUpperCase();
  if (!cmd || !state.scanner) return;
  $('raw-cmd').value = '';
  try { await state.scanner.elm.sendRaw(cmd, 10000); } catch (err) { addLog('!!', err.message); }
};

// ---------------------------------------------------------------- text size

const TEXT_SIZES = [17, 20, 23, 26, 30];
const DEFAULT_TEXT_SIZE = 20;

function currentTextSize() {
  const saved = Number(localStorage.getItem('textSize'));
  return TEXT_SIZES.includes(saved) ? saved : DEFAULT_TEXT_SIZE;
}

function applyTextSize(size) {
  document.documentElement.style.setProperty('--text-size', size + 'px');
  try { localStorage.setItem('textSize', String(size)); } catch (_) { /* private mode */ }
  $('text-smaller').disabled = size === TEXT_SIZES[0];
  $('text-larger').disabled = size === TEXT_SIZES[TEXT_SIZES.length - 1];
}

function stepTextSize(dir) {
  const i = TEXT_SIZES.indexOf(currentTextSize());
  applyTextSize(TEXT_SIZES[Math.max(0, Math.min(TEXT_SIZES.length - 1, i + dir))]);
}

$('text-smaller').onclick = () => stepTextSize(-1);
$('text-larger').onclick = () => stepTextSize(1);
applyTextSize(currentTextSize());

// ---------------------------------------------------------------- startup

(function init() {
  if (serialSupported()) $('serial-block').hidden = false;
  const warn = $('browser-warning');
  const samsung = /SamsungBrowser/i.test(navigator.userAgent);
  const ios = /iPhone|iPad|iPod/i.test(navigator.userAgent);
  if (!bleSupported()) {
    warn.hidden = false;
    warn.innerHTML = ios
      ? '<b>iPhone/iPad browsers can\'t use Bluetooth adapters.</b> You can still try the demo car.'
      : samsung
        ? '<b>Samsung Internet can\'t use Bluetooth adapters.</b> Open this page in <b>Google Chrome</b>. You can still try the demo car here.'
        : '<b>This browser can\'t use Bluetooth adapters.</b> Open this page in <b>Google Chrome</b>. You can still try the demo car.';
  } else if (!window.isSecureContext) {
    warn.hidden = false;
    warn.textContent = 'Bluetooth only works when this page is opened over https.';
  }
  refreshButtons();
  renderStatus();
  if ('serviceWorker' in navigator && location.protocol === 'https:') {
    navigator.serviceWorker.register('sw.js').catch(() => {});
  }
}());
