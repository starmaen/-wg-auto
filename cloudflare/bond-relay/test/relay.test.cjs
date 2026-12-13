const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

// Run the actual Worker implementation, replacing only Cloudflare's socket factory.
const source = fs.readFileSync(path.join(__dirname, '../worker.js'), 'utf8')
  .replace('import { connect } from "cloudflare:sockets";', '')
  .replace('export default {', 'globalThis.worker = {');
const tick = () => new Promise(resolve => setImmediate(resolve));
function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}
function harness({ connectFailure = false } = {}) {
  const sockets = [];
  class FakeSocket {
    constructor() {
      this.opening = deferred(); this.opened = this.opening.promise;
      this.closed = false; this.read = deferred();
      this.readable = { getReader: () => ({ read: () => this.read.promise }) };
      this.writable = { getWriter: () => ({
        abort: async () => {}, close: async () => {}, write: async () => {}
      }) };
    }
    async close() { this.closed = true; this.read.resolve({ done: true }); }
  }
  const context = { connect: () => { if (connectFailure) throw new Error('rejected'); const s = new FakeSocket(); sockets.push(s); return s; }, TextEncoder, TextDecoder, URL, Response, Uint8Array, Promise };
  vm.runInNewContext(source + '\nglobalThis.startChannel = serveChannel;', context);
  const listeners = {};
  const ws = {
    sent: [], addEventListener: (kind, cb) => { listeners[kind] = cb; },
    send(data) { this.sent.push(Array.from(data)); },
    frame(id, flags, payload = '') {
      const bytes = new Uint8Array([id >> 8, id & 255, flags, ...new TextEncoder().encode(payload)]);
      listeners.message({ data: bytes.buffer });
    },
    close() { listeners.close(); }
  };
  context.startChannel(ws);
  return { ws, sockets };
}

test('ack is sent only after a real upstream connection succeeds', async () => {
  const {ws, sockets} = harness();
  ws.frame(5, 1, 'example.com:443');
  assert.equal(ws.sent.length, 0);
  sockets[0].opening.resolve({}); await tick();
  assert.deepEqual(ws.sent[0].slice(0, 3), [0, 5, 3]);
  ws.close();
});

test('failed upstream produces reset, not a successful ack', async () => {
  const {ws, sockets} = harness();
  ws.frame(5, 1, 'example.com:443');
  sockets[0].opening.reject(new Error('connection refused')); await tick();
  assert.deepEqual(ws.sent.map(x => x[2]), [16]);
  assert.equal(sockets[0].closed, true);
});

test('reset while opening cannot resurrect the old stream', async () => {
  const {ws, sockets} = harness();
  ws.frame(5, 1, 'example.com:443');
  ws.frame(5, 16);
  sockets[0].opening.resolve({}); await tick();
  assert.equal(ws.sent.length, 0);
  assert.equal(sockets[0].closed, true);
});

test('late failure from old stream cannot close a new stream with the same id', async () => {
  const {ws, sockets} = harness();
  ws.frame(5, 1, 'example.com:443');
  ws.frame(5, 16);
  ws.frame(5, 1, 'example.org:443');
  sockets[0].opening.reject(new Error('late')); await tick();
  assert.equal(sockets[1].closed, false);
  sockets[1].opening.resolve({}); await tick();
  assert.deepEqual(ws.sent.map(x => x[2]), [3]);
  ws.close();
});

test('closing a channel while a socket opens does not send ack', async () => {
  const {ws, sockets} = harness();
  ws.frame(5, 1, 'example.com:443');
  ws.close();
  sockets[0].opening.resolve({}); await tick();
  assert.equal(ws.sent.length, 0);
  assert.equal(sockets[0].closed, true);
});

test('a late read completion cannot delete a replacement stream', async () => {
  const {ws, sockets} = harness();
  ws.frame(5, 1, 'example.com:443');
  sockets[0].opening.resolve({}); await tick();
  sockets[0].close = async () => { sockets[0].closed = true; };
  ws.frame(5, 16);
  ws.frame(5, 1, 'example.org:443');
  sockets[1].opening.resolve({}); await tick();
  sockets[0].read.resolve({ done: true }); await tick();
  ws.frame(5, 16); await tick();
  assert.equal(sockets[1].closed, true);
  assert.deepEqual(ws.sent.map(x => x[2]), [3, 3]);
});

test('health response is public but relay rejects a wrong or unset token', async () => {
  const source = fs.readFileSync(path.join(__dirname, '../worker.js'), 'utf8')
    .replace('import { connect } from "cloudflare:sockets";', '')
    .replace('export default {', 'globalThis.worker = {');
  const context = { TextEncoder, TextDecoder, URL, Response, Uint8Array };
  vm.runInNewContext(source, context);
  const req = (url, token) => ({ url, headers: new Headers(token ? {'X-Bond-Token': token} : {}) });
  assert.equal((await context.worker.fetch(req('https://relay.test/health'), {})).status, 200);
  assert.equal((await context.worker.fetch(req('https://relay.test/m'), {})).status, 500);
  assert.equal((await context.worker.fetch(req('https://relay.test/m', 'wrong'), { BOND_TOKEN: 'test' })).status, 403);
});

test('a synchronously rejected socket sends reset instead of hanging', async () => {
  const {ws} = harness({ connectFailure: true });
  ws.frame(5, 1, 'example.com:443');
  await tick();
  assert.deepEqual(ws.sent.map(x => x[2]), [16]);
});
