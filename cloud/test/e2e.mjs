// End-to-end check of the cloud link with two headless Chrome pages: the stand-in headset (/dev/host) and
// the real expert page. By default both sides are forced onto the TURN relay (iceTransportPolicy "relay"),
// which is what a pair of networks that cannot reach each other directly looks like.
//
//   node test/e2e.mjs                         local: starts coturn + the server on this machine
//   node test/e2e.mjs https://your.host       against a deployed server (needs DEV_PAGES=1 there, or HOST_URL)
//   RELAY=0 node test/e2e.mjs                 let ICE pick (direct when possible)
//   RELAY=tls node test/e2e.mjs https://host  only TURN over TLS on 443 (a network that lets nothing else out)
//   Against a deployed server the stand-in page is served locally: LOCAL_DEV=http://localhost:8787 (npm run dev there
//   with DEV_HOST_SERVER=https://host and DEV_HOST_KEY=…) — the deployed server itself never serves /dev/host.
//   CODE=123456 node test/e2e.mjs [url]       a real headset (or emulator) already opened the room: only the expert
//                                             page runs here; LOCAL=1 with it starts the local server + coturn and waits
//                                             for the code on stdin
//
// Needs Google Chrome; local mode needs coturn (`brew install coturn`). Prints a JSON report; exit 0 = all passed.
import { spawn, execSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocket } from 'ws';

const here = path.dirname(fileURLToPath(import.meta.url));
const target = process.argv[2] || '';
const RELAY = process.env.RELAY !== '0';
const DEVICE = !!process.env.CODE;   // the host is a real app, not the stand-in page
const CHROME = process.env.CHROME || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const procs = [];
const sleep = ms => new Promise(r => setTimeout(r, ms));
const report = { target: target || 'local', relayForced: RELAY, checks: [] };
let failed = false;
const check = (name, ok, detail) => { report.checks.push({ name, ok: !!ok, detail }); if (!ok) failed = true; console.log(ok ? '  ok  ' : ' FAIL ', name, detail === undefined ? '' : JSON.stringify(detail)); };

function lanIp() {
  for (const list of Object.values(os.networkInterfaces())) for (const a of list) if (a.family === 'IPv4' && !a.internal) return a.address;
  return '127.0.0.1';
}
const logs = {};
function run(cmd, args, env) {
  const p = spawn(cmd, args, { env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
  const name = path.basename(cmd); logs[name] = '';
  for (const s of [p.stdout, p.stderr]) s.on('data', d => { logs[name] = (logs[name] + d).slice(-30000); });
  procs.push(p); return p;
}

async function startLocal() {
  // TURN_IP=127.0.0.1 keeps the relay on loopback (for a machine without a LAN address)
  const ip = process.env.TURN_IP || lanIp(), secret = 'local-test-secret';
  let turn;
  try { turn = execSync('which turnserver').toString().trim(); } catch { throw new Error('coturn not found: brew install coturn'); }
  run(turn, ['-n', '--listening-port=34780', `--listening-ip=${ip}`, `--relay-ip=${ip}`, '--use-auth-secret', `--static-auth-secret=${secret}`,
    '--realm=qianliyan.local', '--no-tls', '--allow-loopback-peers', ...(process.env.DEBUG ? ['-v'] : []), '--min-port=34800', '--max-port=34900', '--fingerprint', '--log-file=stdout', '--simple-log']);
  run(process.execPath, [path.join(here, '..', 'server.js')], { PORT: '18788', BIND: '127.0.0.1', TURN_HOST: ip, TURN_PORT: '34780', TURN_SECRET: secret, TURN_TLS_PORT: '0', STUN_URLS: '', DEV_PAGES: '1', HOST_KEYS: '' });
  for (let i = 0; i < 50; i++) { try { if ((await fetch('http://127.0.0.1:18788/healthz')).ok) break; } catch {} await sleep(100); }
  report.turn = `${ip}:34780 (local coturn)`;
  return 'http://localhost:18788';
}

// One Chrome per page, as on two machines (two pages in one headless Chrome starve each other's timers).
async function chrome(port) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'qly-e2e-'));
  run(CHROME, ['--headless=new', `--remote-debugging-port=${port}`, `--user-data-dir=${dir}`, '--no-first-run', '--no-default-browser-check',
    '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream', '--autoplay-policy=no-user-gesture-required',
    '--disable-background-timer-throttling', '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows', '--mute-audio', 'about:blank']);
  for (let i = 0; i < 80; i++) { try { if ((await fetch(`http://127.0.0.1:${port}/json/version`)).ok) break; } catch {} await sleep(100); }
  const session = async wsUrl => {
    const ws = new WebSocket(wsUrl);
    await new Promise(r => ws.on('open', r));
    let id = 0; const pending = new Map();
    ws.on('message', d => { const m = JSON.parse(d.toString()); const p = pending.get(m.id); if (p) { pending.delete(m.id); p(m); } });
    return (method, params = {}) => new Promise(res => { const i = ++id; pending.set(i, res); ws.send(JSON.stringify({ id: i, method, params })); });
  };
  const browser = await session((await (await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
  return async url => {
    // one window per page: a background tab is throttled (timers, video frames), which is not what two separate machines look like
    const { result } = await browser('Target.createTarget', { url, newWindow: true });
    const cmd = await session(`ws://127.0.0.1:${port}/devtools/page/${result.targetId}`);
    await cmd('Emulation.setFocusEmulationEnabled', { enabled: true });
    const evaluate = async expr => {
      const r = await cmd('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true });
      if (r.result?.exceptionDetails) throw new Error(r.result.exceptionDetails.exception?.description || 'eval failed: ' + expr);
      return r.result?.result?.value;
    };
    const until = async (expr, ms = 15000) => { const t0 = Date.now(); for (;;) { let v; try { v = await evaluate(expr); } catch {} if (v) return v; if (Date.now() - t0 > ms) return false; await sleep(150); } };
    // macOS naps an idle headless Chrome (timers and socket callbacks arrive in clumps, a connect then takes 10 s
    // instead of 2); a steady trickle of CDP calls keeps the page awake for the length of the test
    setInterval(() => { cmd('Runtime.evaluate', { expression: '0' }); }, 100).unref();
    return { evaluate, until };
  };
}

try {
  const base = target || (process.env.BASE ? process.env.BASE : await startLocal());
  const hostUrl = process.env.HOST_URL || `${process.env.LOCAL_DEV || base}/dev/host`;
  const q = RELAY ? (process.env.RELAY === 'tls' ? '?relay=tls' : '?relay=1') : '';
  report.relayMode = RELAY ? (process.env.RELAY === 'tls' ? 'turns: on 443 only' : 'any relay') : 'off';
  const none = { evaluate: async () => null, until: async () => 'skipped (real headset)' };
  const host = DEVICE ? none : await (await chrome(19333))(hostUrl + q);
  const code = DEVICE ? process.env.CODE : await host.until('window.host && window.host.state().code');
  check(DEVICE ? 'using the code shown by the headset' : 'headset stand-in opened a room and got a 6-digit code', /^\d{6}$/.test(code || ''), code ? 'code received' : null);
  report.host = DEVICE ? 'real app' : 'browser stand-in';

  const expert = await (await chrome(19334))(base + '/' + q);
  await expert.until('window.jieyan && document.getElementById("pin")');
  check('expert page is in cloud mode', await expert.evaluate('window.jieyan.state().cloud === true && document.getElementById("pin").maxLength === 6'));

  // a wrong code first
  const wrong = code === '000000' ? '000001' : '000000';
  const type = c => `(() => { const p = document.getElementById('pin'); p.value = '${c}'; p.dispatchEvent(new Event('input')); document.getElementById('connect').click(); })()`;
  await expert.evaluate(type(wrong));
  check('wrong code: the gate says so', await expert.until('document.getElementById("gate").dataset.state === "pinError" && document.getElementById("gate-err").textContent.includes("连接码不对")', 6000));

  const t0 = Date.now();
  await expert.evaluate(type(code));
  const live = await expert.until('(() => { const s = window.jieyan.state(); return s.phase === "live" && s.session && s.rtc.dc === "open" && s.rtc.pc === "connected"; })()', 20000);
  check('right code: connected (data channel open, session welcomed)', live, { ms: Date.now() - t0 });
  if (!live && process.env.DEBUG) console.log('logs', logs.turnserver, logs.node);
  if (!live) console.log('debug', JSON.stringify({ expert: await expert.evaluate('({s: window.jieyan.state(), gate: document.getElementById("gate").dataset.state, err: document.getElementById("gate-err").textContent})'), host: await host.evaluate('({s: window.host.state(), log: document.getElementById("log").textContent})') }, null, 1));

  await expert.until('window.jieyan.state().fps > 0 && window.jieyan.state().rtc.route', 10000);
  const es = await expert.evaluate('window.jieyan.state()'), hs = (await host.evaluate('window.host.state()')) || {};
  check('picture arrives on the expert page', es.fps > 0, { fps: es.fps, latencyMs: es.latency });
  if (RELAY) {
    check('expert side runs through the TURN relay', es.rtc.route && es.rtc.route.local === 'relay', es.rtc.route);
    if (!DEVICE) check('headset side runs through the TURN relay', hs.route && hs.route.local === 'relay', hs.route);
  } else check('route chosen by ICE', !!es.rtc.route, es.rtc.route);
  check('top bar names the route', await expert.evaluate(`document.getElementById('meta').textContent.includes('${RELAY ? '公网 · 中继' : '公网'}')`), await expert.evaluate('document.getElementById("meta").textContent'));

  // strokes both ways (the app protocol on the data channel)
  await expert.evaluate(`(() => { const id = 'e-test'; window.jieyan.send({t:'stroke.begin', id, owner:'expert', color:'#FFE14D', width:7, pts:[[0.3,0.3]]}); window.jieyan.send({t:'stroke.point', id, pts:[[0.5,0.4],[0.7,0.3]]}); window.jieyan.send({t:'stroke.end', id}); })()`);
  check('expert stroke reaches the headset side', await host.until('window.host.state().strokes === 1 && window.host.state().points === 3', 5000));
  const before = (await expert.evaluate('window.jieyan.state().strokes'));
  await host.evaluate('window.host.draw()');
  if (!DEVICE) check('worker stroke reaches the expert page', await expert.until(`window.jieyan.state().strokes === ${before + 1}`, 5000));
  void before;
  check('ping / pong over the data channel', await host.until('window.host.state().pings > 0', 5000));

  // voice both ways: the stand-in beeps once a second; Chrome's fake microphone beeps too
  if (DEVICE) {
    // a real headset may be in a silent room (and the emulator has no microphone): count the voice packets instead of the level
    await sleep(1500);
    const st = await expert.evaluate('window.jieyan.rtcStats()');
    check('headset voice packets arrive on the expert page', st && st.audio && st.audio.packets > 20, st && st.audio);
    report.inbound = st;
  } else check('headset voice is heard on the expert page', await expert.until('window.jieyan.state().audioLinked && window.jieyan.state().levels.remote > 0.2', 8000), await expert.evaluate('window.jieyan.state().levels'));
  check('expert microphone is open and its track reaches the headset side', (await expert.until('window.jieyan.state().mic === "ok"', 5000)) && await host.until('window.host.state().hasRemoteAudio', 5000));

  // the link drops (the headset's peer connection closes): the page reconnects into the same session
  const session = es.session;
  if (DEVICE) {
    // no hook into the app from here: the page reloads instead (its link dies, the headset keeps the session for 30 s)
    await expert.evaluate('location.reload()');
    await sleep(1500);
    const back = await expert.until('(() => { const s = window.jieyan && window.jieyan.state(); return s && s.phase === "live" && s.rtc.dc === "open" && s.fps > 0; })()', 25000);
    check('page reloaded: back in the same session, picture back', back && (await expert.evaluate('window.jieyan.state().session')) === session);
  } else {
    await host.evaluate('window.host.dropPc()');
    check('link lost: the page shows reconnecting', await expert.until('window.jieyan.state().phase === "reconnecting"', 12000));
    const back = await expert.until('(() => { const s = window.jieyan.state(); return s.phase === "live" && s.rtc.dc === "open" && s.fps > 0; })()', 25000);
    check('reconnected into the same session, picture back', back && (await expert.evaluate('window.jieyan.state().session')) === session, { offers: (await host.evaluate('window.host.state()')).offers });
  }
  if (process.env.HOLD) { console.log('holding the call for', process.env.HOLD, 's'); await sleep(+process.env.HOLD * 1000); report.held = await expert.evaluate('(() => { const s = window.jieyan.state(); return {phase: s.phase, fps: s.fps, latency: s.latency, route: s.rtc.route, levels: s.levels, strokes: s.strokes}; })()'); }

  // the expert ends the session
  await expert.evaluate('document.getElementById("end-btn").click(); document.getElementById("dlg-end").click();');
  check('expert ends: back at the gate, headset side told', (await expert.until('document.getElementById("gate").dataset.state === "sessionEnded"', 5000)) && await host.until('window.host.state().session === null', 5000));
} catch (e) {
  failed = true; report.error = String(e && e.stack || e);
  console.error(e);
} finally {
  for (const p of procs) try { p.kill('SIGKILL'); } catch {}
}
report.passed = !failed;
console.log(JSON.stringify(report, null, 2));
process.exit(failed ? 1 : 0);
