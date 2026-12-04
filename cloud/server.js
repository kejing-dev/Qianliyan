// 千里眼 Qianliyan cloud: pairing + WebRTC signalling + the expert page, for use across networks.
//
// The headset (host) and the expert page (guest) both dial OUT to this server over wss, so neither needs
// an open port. The server pairs them by a 6-digit code, hands both the ICE servers (STUN + TURN with
// short-lived credentials) and forwards SDP / ICE between them. Media and the app's JSON protocol then run
// peer to peer over WebRTC (directly when the networks allow it, through the TURN relay otherwise). No
// picture, voice or stroke passes through this process.
//
//   GET  /            expert page (app/src/main/assets/expert.html, switched to cloud mode)
//   GET  /healthz     liveness
//   GET  /info        {cloud:true, codeLength}
//   WS   /signal      see "wire" below
//
// wire (JSON text frames, `t` is the type):
//   host  -> server : host{key?, resume?}                 server -> host : room{code, resume, ice, ttl}
//   guest -> server : join{code, resume?}                 server -> guest: joined{resume, ice} | reject{reason}
//   server -> host  : peer{on:true|false}                 (the guest arrived / left)
//   server -> guest : peer{on:false}                      (the host left; the room stays for HOST_GRACE_MS)
//   either -> other : offer | answer | candidate | restart   (forwarded untouched)
//   either -> server: ice{}                               server -> same : ice{ice}   (fresh TURN credentials)
//   reject reasons  : code | locked | busy | key | full | gone
//
// Configuration: environment variables, see .env.example. Secrets (TURN_SECRET, HOST_KEYS) never go to git.

import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';

const here = path.dirname(fileURLToPath(import.meta.url));

const env = (k, d) => (process.env[k] === undefined || process.env[k] === '' ? d : process.env[k]);
const PORT = +env('PORT', 8787);
const BIND = env('BIND', '127.0.0.1');
const TRUST_PROXY = env('TRUST_PROXY', '0') === '1';
const EXPERT_PAGE = env('EXPERT_PAGE', path.join(here, '..', 'app', 'src', 'main', 'assets', 'expert.html'));
const DEV_PAGES = env('DEV_PAGES', '0') === '1';
const CODE_LENGTH = 6;

// ICE: STUN_URLS is a comma list; TURN_HOST + TURN_SECRET switch the relay on (coturn `use-auth-secret`).
const STUN_URLS = env('STUN_URLS', 'stun:stun.l.google.com:19302').split(',').map(s => s.trim()).filter(Boolean);
const TURN_HOST = env('TURN_HOST', '');
const TURN_SECRET = env('TURN_SECRET', '');
const TURN_PORT = +env('TURN_PORT', 3478);
const TURN_TLS_PORT = +env('TURN_TLS_PORT', 0); // 0 = no turns: URL
const TURN_TTL_S = +env('TURN_TTL_S', 4 * 3600);

// Optional shared keys a host must present (comma list). Empty = anyone may open a room.
const HOST_KEYS = env('HOST_KEYS', '').split(',').map(s => s.trim()).filter(Boolean);

const MAX_ROOMS = +env('MAX_ROOMS', 200);
const MAX_ROOMS_PER_IP = +env('MAX_ROOMS_PER_IP', 8);     // one site's headsets share an address; a flood from one does not fill the server
const HOST_GRACE_MS = +env('HOST_GRACE_MS', 60_000);   // a host that dropped may take its room back
const ROOM_IDLE_MS = +env('ROOM_IDLE_MS', 12 * 3600_000);
const WRONG_TRIES = 8, WRONG_WINDOW_MS = 5 * 60_000;
const MAX_MESSAGE = 64 * 1024;
const FORWARDED = new Set(['offer', 'answer', 'candidate', 'restart']);

/** code -> {code, ip, host, guest, hostResume, guestResume, hostGoneAt, touched} */
const rooms = new Map();
/** ip -> {n, since} wrong codes */
const wrong = new Map();

const log = (...a) => console.log(new Date().toISOString(), ...a);
const token = () => crypto.randomBytes(18).toString('base64url');

function iceServers() {
  const list = [];
  if (STUN_URLS.length) list.push({ urls: STUN_URLS });
  if (TURN_HOST && TURN_SECRET) {
    // coturn REST credentials: username = expiry (unix s), credential = base64(HMAC-SHA1(secret, username))
    const username = String(Math.floor(Date.now() / 1000) + TURN_TTL_S);
    const credential = crypto.createHmac('sha1', TURN_SECRET).update(username).digest('base64');
    const urls = [`turn:${TURN_HOST}:${TURN_PORT}?transport=udp`, `turn:${TURN_HOST}:${TURN_PORT}?transport=tcp`];
    if (TURN_TLS_PORT) urls.push(`turns:${TURN_HOST}:${TURN_TLS_PORT}?transport=tcp`);
    list.push({ urls, username, credential });
  }
  return list;
}

function newCode() {
  for (let i = 0; i < 50; i++) {
    const code = String(crypto.randomInt(0, 10 ** CODE_LENGTH)).padStart(CODE_LENGTH, '0');
    if (!rooms.has(code)) return code;
  }
  return null;
}

const send = (ws, o) => { if (ws && ws.readyState === 1) ws.send(JSON.stringify(o)); };
const ipOf = req => (TRUST_PROXY && req.headers['x-forwarded-for'] ? String(req.headers['x-forwarded-for']).split(',')[0].trim() : req.socket.remoteAddress) || '?';

function locked(ip) {
  const w = wrong.get(ip);
  if (!w) return false;
  if (Date.now() - w.since > WRONG_WINDOW_MS) { wrong.delete(ip); return false; }
  return w.n >= WRONG_TRIES;
}
function countWrong(ip) {
  const w = wrong.get(ip);
  if (!w || Date.now() - w.since > WRONG_WINDOW_MS) wrong.set(ip, { n: 1, since: Date.now() });
  else w.n++;
}

function closeRoom(room, why) {
  if (rooms.get(room.code) !== room) return;
  rooms.delete(room.code);
  send(room.guest, { t: 'peer', on: false, gone: true });
  for (const ws of [room.host, room.guest]) if (ws) { ws.room = null; try { ws.close(1000, why); } catch {} }
  log('room closed', room.code, why);
}

function onHost(ws, m) {
  if (HOST_KEYS.length && !HOST_KEYS.includes(String(m.key || ''))) { send(ws, { t: 'reject', reason: 'key' }); return; }
  // a host coming back after a network blip takes its room (and its code) back
  let room = [...rooms.values()].find(r => m.resume && r.hostResume === m.resume);
  if (room) {
    if (room.host && room.host !== ws) { room.host.room = null; try { room.host.close(1000, 'replaced'); } catch {} }
  } else {
    if (rooms.size >= MAX_ROOMS) { send(ws, { t: 'reject', reason: 'full' }); return; }
    let mine = 0; for (const r of rooms.values()) if (r.ip === ws.ip) mine++;
    if (mine >= MAX_ROOMS_PER_IP) { send(ws, { t: 'reject', reason: 'full' }); return; }
    const code = newCode();
    if (!code) { send(ws, { t: 'reject', reason: 'full' }); return; }
    room = { code, ip: ws.ip, host: null, guest: null, hostResume: token(), guestResume: null, hostGoneAt: 0, touched: Date.now() };
    rooms.set(code, room);
    log('room opened', code, 'rooms=' + rooms.size);
  }
  room.host = ws; room.hostGoneAt = 0; room.touched = Date.now();
  ws.room = room; ws.role = 'host';
  send(ws, { t: 'room', code: room.code, resume: room.hostResume, ice: iceServers(), ttl: TURN_TTL_S });
  if (room.guest) { send(ws, { t: 'peer', on: true }); send(room.guest, { t: 'peer', on: true }); }
}

function onJoin(ws, m) {
  if (locked(ws.ip)) { send(ws, { t: 'reject', reason: 'locked' }); return; }
  const room = rooms.get(String(m.code || ''));
  if (!room) { countWrong(ws.ip); send(ws, { t: 'reject', reason: locked(ws.ip) ? 'locked' : 'code' }); return; }
  const same = m.resume && room.guestResume && m.resume === room.guestResume;
  if (room.guest && room.guest.readyState === 1 && !same) { send(ws, { t: 'reject', reason: 'busy' }); return; }
  if (room.guest && room.guest !== ws) { room.guest.room = null; try { room.guest.close(1000, 'replaced'); } catch {} }
  room.guest = ws; room.guestResume = same ? room.guestResume : token(); room.touched = Date.now();
  ws.room = room; ws.role = 'guest';
  send(ws, { t: 'joined', resume: room.guestResume, ice: iceServers(), host: !!(room.host && room.host.readyState === 1) });
  send(room.host, { t: 'peer', on: true });
  log('guest joined', room.code);
}

function onMessage(ws, raw) {
  let m;
  try { m = JSON.parse(raw); } catch { return; }
  if (!m || typeof m.t !== 'string') return;
  const room = ws.room;
  if (!room) {
    if (m.t === 'host') onHost(ws, m);
    else if (m.t === 'join') onJoin(ws, m);
    return;
  }
  room.touched = Date.now();
  if (m.t === 'ice') { send(ws, { t: 'ice', ice: iceServers() }); return; }
  if (m.t === 'close' && ws.role === 'host') { closeRoom(room, 'host closed'); return; }
  if (FORWARDED.has(m.t)) send(ws.role === 'host' ? room.guest : room.host, m);
}

function onClose(ws) {
  const room = ws.room;
  if (!room) return;
  ws.room = null;
  if (ws.role === 'host' && room.host === ws) {
    room.host = null; room.hostGoneAt = Date.now();
    send(room.guest, { t: 'peer', on: false });
  } else if (ws.role === 'guest' && room.guest === ws) {
    room.guest = null;
    send(room.host, { t: 'peer', on: false });
    log('guest left', room.code);
  }
}

// ---------------- http ----------------
let pageCache = null, pageMtime = 0;
function expertPage() {
  const st = fs.statSync(EXPERT_PAGE);
  if (!pageCache || st.mtimeMs !== pageMtime) {
    const html = fs.readFileSync(EXPERT_PAGE, 'utf8');
    // the same file the headset serves on the LAN; this one line switches it to cloud mode
    pageCache = html.replace('<head>', `<head><script>window.QLY_CLOUD=${JSON.stringify({ codeLength: CODE_LENGTH })};</script>`);
    pageMtime = st.mtimeMs;
  }
  return pageCache;
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://x');
  const sec = { 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer' };
  if (req.method !== 'GET' && req.method !== 'HEAD') { res.writeHead(405, sec).end(); return; }
  if (url.pathname === '/healthz') { res.writeHead(200, { ...sec, 'Content-Type': 'application/json' }).end('{"status":"ok"}'); return; }
  if (url.pathname === '/info') {
    res.writeHead(200, { ...sec, 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      .end(JSON.stringify({ cloud: true, codeLength: CODE_LENGTH, turn: !!(TURN_HOST && TURN_SECRET) }));
    return;
  }
  if (url.pathname === '/' || url.pathname === '/j') {
    try {
      res.writeHead(200, { ...sec, 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-cache',
        'Permissions-Policy': 'microphone=(self)' }).end(expertPage());
    } catch (e) { res.writeHead(500, sec).end('expert page missing'); log('page error', String(e)); }
    return;
  }
  if (DEV_PAGES && url.pathname === '/dev/host') {
    // DEV_HOST_SERVER / DEV_HOST_KEY: let the stand-in open its room on another (deployed) server
    const dev = { server: env('DEV_HOST_SERVER', ''), key: env('DEV_HOST_KEY', '') };
    res.writeHead(200, { ...sec, 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' })
      .end(fs.readFileSync(path.join(here, 'dev', 'fake-host.html'), 'utf8').replace('<head>', `<head><script>window.QLY_DEV=${JSON.stringify(dev)};</script>`));
    return;
  }
  res.writeHead(404, sec).end('not found');
});

const wss = new WebSocketServer({ noServer: true, maxPayload: MAX_MESSAGE });
server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url, 'http://x');
  if (url.pathname !== '/signal') { socket.destroy(); return; }
  wss.handleUpgrade(req, socket, head, ws => {
    ws.ip = ipOf(req); ws.alive = true; ws.room = null; ws.role = null;
    ws.on('pong', () => { ws.alive = true; });
    ws.on('message', (data, isBinary) => { if (!isBinary) onMessage(ws, data.toString()); });
    ws.on('close', () => onClose(ws));
    ws.on('error', () => {});
  });
});

// heartbeat (a dead socket is dropped within 40 s) + room sweep
setInterval(() => {
  for (const ws of wss.clients) { if (!ws.alive) { ws.terminate(); continue; } ws.alive = false; try { ws.ping(); } catch {} }
  const now = Date.now();
  for (const room of [...rooms.values()]) {
    if (!room.host && now - room.hostGoneAt > HOST_GRACE_MS) closeRoom(room, 'host gone');
    else if (now - room.touched > ROOM_IDLE_MS) closeRoom(room, 'idle');
  }
  for (const [ip, w] of wrong) if (now - w.since > WRONG_WINDOW_MS) wrong.delete(ip);
}, 20_000).unref();

server.listen(PORT, BIND, () => {
  log(`qianliyan cloud on http://${BIND}:${PORT}  turn=${TURN_HOST && TURN_SECRET ? TURN_HOST : 'off'}  hostKeys=${HOST_KEYS.length}  page=${EXPERT_PAGE}`);
});

for (const sig of ['SIGINT', 'SIGTERM']) process.on(sig, () => { server.close(); for (const ws of wss.clients) ws.terminate(); process.exit(0); });
