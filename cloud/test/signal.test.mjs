// Signalling rules, without a browser:  npm test
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import path from 'node:path';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { WebSocket } from 'ws';

const here = path.dirname(fileURLToPath(import.meta.url));
const PORT = 18787;
let proc;

before(async () => {
  proc = spawn(process.execPath, [path.join(here, '..', 'server.js')], {
    env: { ...process.env, PORT: String(PORT), BIND: '127.0.0.1', TURN_HOST: 'turn.test', TURN_SECRET: 's3cret', TURN_TLS_PORT: '5349', HOST_KEYS: 'k1,k2', HOST_GRACE_MS: '400', MAX_ROOMS_PER_IP: '6' },
    stdio: 'ignore',
  });
  for (let i = 0; i < 50; i++) {
    try { const r = await fetch(`http://127.0.0.1:${PORT}/healthz`); if (r.ok) return; } catch {}
    await new Promise(r => setTimeout(r, 100));
  }
  throw new Error('server did not start');
});
after(() => proc && proc.kill());

function client() {
  const ws = new WebSocket(`ws://127.0.0.1:${PORT}/signal`);
  const queue = [], waiters = [];
  ws.on('message', d => { const m = JSON.parse(d.toString()); const w = waiters.shift(); if (w) w(m); else queue.push(m); });
  return {
    ws,
    opened: new Promise(r => ws.on('open', r)),
    send: o => ws.send(JSON.stringify(o)),
    next: (ms = 1500) => queue.length ? Promise.resolve(queue.shift()) : new Promise((res, rej) => {
      const t = setTimeout(() => rej(new Error('no message')), ms);
      waiters.push(m => { clearTimeout(t); res(m); });
    }),
    close: () => ws.close(),
  };
}
async function host(key = 'k1', resume) { const c = client(); await c.opened; c.send({ t: 'host', key, resume }); return [c, await c.next()]; }
async function join(code, resume) { const c = client(); await c.opened; c.send({ t: 'join', code, resume }); return [c, await c.next()]; }

test('a host gets a 6-digit code and TURN credentials; the key is checked', async () => {
  const [bad, rej] = await host('nope');
  assert.deepEqual(rej, { t: 'reject', reason: 'key' });
  bad.close();
  const [h, room] = await host();
  assert.equal(room.t, 'room');
  assert.match(room.code, /^\d{6}$/);
  const turn = room.ice.find(s => s.username);
  assert.ok(turn.urls.includes('turn:turn.test:3478?transport=udp'));
  assert.ok(turn.urls.includes('turns:turn.test:5349?transport=tcp'));
  assert.ok(+turn.username > Date.now() / 1000, 'username is the expiry time');
  assert.equal(typeof turn.credential, 'string');
  h.close();
});

test('wrong code is rejected; right code joins; SDP and ICE are forwarded both ways', async () => {
  const [h, room] = await host();
  const [w, rej] = await join('000000' === room.code ? '000001' : '000000');
  assert.deepEqual(rej, { t: 'reject', reason: 'code' });
  w.close();
  const [g, joined] = await join(room.code);
  assert.equal(joined.t, 'joined'); assert.equal(joined.host, true); assert.ok(joined.ice.length);
  assert.deepEqual(await h.next(), { t: 'peer', on: true });
  g.send({ t: 'restart' });
  assert.deepEqual(await h.next(), { t: 'restart' });
  h.send({ t: 'offer', sdp: 'v=0' });
  assert.deepEqual(await g.next(), { t: 'offer', sdp: 'v=0' });
  g.send({ t: 'answer', sdp: 'v=1' });
  assert.deepEqual(await h.next(), { t: 'answer', sdp: 'v=1' });
  g.send({ t: 'candidate', candidate: { candidate: 'x' } });
  assert.equal((await h.next()).t, 'candidate');
  // messages that are not part of the protocol are not forwarded
  g.send({ t: 'host' }); g.send({ t: 'ice' });
  assert.equal((await g.next()).t, 'ice');
  await assert.rejects(h.next(200));
  h.close(); g.close();
});

test('one expert at a time; the same expert may come back with its resume token', async () => {
  const [h, room] = await host();
  const [g1, j1] = await join(room.code);
  await h.next();
  const [g2, busy] = await join(room.code);
  assert.deepEqual(busy, { t: 'reject', reason: 'busy' });
  g2.close();
  const [g3, j3] = await join(room.code, j1.resume);
  assert.equal(j3.t, 'joined'); assert.equal(j3.resume, j1.resume);
  h.close(); g1.close(); g3.close();
});

test('a host that drops keeps its code for the grace time, then the room closes', async () => {
  const [h, room] = await host();
  const [g] = await join(room.code);
  await h.next();
  h.close();
  assert.deepEqual(await g.next(), { t: 'peer', on: false });
  const [h2, room2] = await host('k2', room.resume);
  assert.equal(room2.code, room.code);
  assert.deepEqual(await h2.next(), { t: 'peer', on: true });
  assert.deepEqual(await g.next(), { t: 'peer', on: true });
  h2.send({ t: 'close' });
  assert.deepEqual(await g.next(), { t: 'peer', on: false, gone: true });
  const [late, rej] = await join(room.code);
  assert.equal(rej.reason, 'code');
  late.close();
});

test('too many wrong codes lock the address out', async () => {
  let last;
  for (let i = 0; i < 12; i++) { const [c, m] = await join('99999' + (i % 10)); last = m; c.close(); if (m.reason === 'locked') break; }
  assert.equal(last.reason, 'locked');
});

test('one address cannot open rooms without end', async () => {
  const open = []; let last;
  for (let i = 0; i < 9; i++) { const [c, m] = await host(); open.push(c); last = m; if (m.t === 'reject') break; }
  assert.deepEqual(last, { t: 'reject', reason: 'full' });
  for (const c of open) c.close();
});
