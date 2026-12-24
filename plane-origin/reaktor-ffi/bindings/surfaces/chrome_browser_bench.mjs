#!/usr/bin/env node
/**
 * Real Google Chrome (Headless Chromium via Playwright) all-3-tier reaktor-ffi benchmark:
 *   - Browser Tier 1: Chrome V8 JS <-> Emscripten Wasm linear-memory rffi_call_sync_len / batch64 vs JSON
 *   - Browser Tier 2: Chrome Main Thread <-> Dedicated Web Worker over SharedArrayBuffer + Atomics ring
 *                     vs postMessage JSON & Structured Clone (64 B .. 1 MB)
 *   - Browser Tier 3: Chrome Binary WebSocket (16B RFFI/1 frame + 5-hop 1-RTT Promise Pipelining)
 *                     vs JSON WebSocket (5 sequential hops) & fetch() HTTP/1.1 JSON (5 sequential hops)
 */
import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const wasmDir = process.argv[2];
if (!wasmDir || !fs.existsSync(path.join(wasmDir, 'rffi_wasm_mod.js'))) {
  console.error('Usage: node chrome_browser_bench.mjs <dir_with_rffi_wasm_mod.js_and_wasm>');
  process.exit(2);
}

// Resolve Playwright from PLAYWRIGHT_PATH env var or standard module resolution
const pwPath = process.env.PLAYWRIGHT_PATH || 'playwright';
const { chromium } = require(pwPath);

// ---- Pure Node RFC 6455 WebSocket server supporting BOTH RFFI/1 Binary (op 10..14 + 1-RTT Pipelining) & JSON ----
function chainStep(opId, xBig) {
  const mask = (1n << 64n) - 1n;
  switch (opId) {
    case 10: return (xBig * 31n + 7n) & mask;
    case 11: return (xBig ^ 0x9E3779B97F4A7C15n) & mask;
    case 12: return (xBig * 131n + 17n) & mask;
    case 13: return ((xBig >> 3n) + 1024n) & mask;
    case 14: return (xBig ^ 0xA5A5A5A55A5A5A5An) & mask;
    default: return (xBig + 1n) & mask;
  }
}

function encodeWsFrame(opcode, payloadBuf) {
  const len = payloadBuf.length;
  let hdr;
  if (len < 126) {
    hdr = Buffer.allocUnsafe(2);
    hdr[0] = 0x80 | opcode;
    hdr[1] = len;
  } else if (len < 65536) {
    hdr = Buffer.allocUnsafe(4);
    hdr[0] = 0x80 | opcode;
    hdr[1] = 126;
    hdr.writeUInt16BE(len, 2);
  } else {
    hdr = Buffer.allocUnsafe(10);
    hdr[0] = 0x80 | opcode;
    hdr[1] = 127;
    hdr.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([hdr, payloadBuf]);
}

function attachWsHandler(server) {
  server.on('upgrade', (req, socket) => {
    const key = req.headers['sec-websocket-key'];
    const accept = crypto.createHash('sha1')
      .update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11')
      .digest('base64');
    socket.write(
      'HTTP/1.1 101 Switching Protocols\r\n' +
      'Upgrade: websocket\r\n' +
      'Connection: Upgrade\r\n' +
      `Sec-WebSocket-Accept: ${accept}\r\n\r\n`
    );
    socket.setNoDelay(true);

    let rx = Buffer.alloc(0);
    const promises = new Map();

    socket.on('data', (chunk) => {
      rx = Buffer.concat([rx, chunk]);
      while (rx.length >= 2) {
        const b0 = rx[0];
        const b1 = rx[1];
        const opcode = b0 & 0x0F;
        const masked = (b1 & 0x80) !== 0;
        let payloadLen = b1 & 0x7F;
        let off = 2;
        if (payloadLen === 126) {
          if (rx.length < 4) return;
          payloadLen = rx.readUInt16BE(2);
          off = 4;
        } else if (payloadLen === 127) {
          if (rx.length < 10) return;
          payloadLen = Number(rx.readBigUInt64BE(2));
          off = 10;
        }
        const need = off + (masked ? 4 : 0) + payloadLen;
        if (rx.length < need) return;

        let maskKey = null;
        if (masked) {
          maskKey = rx.subarray(off, off + 4);
          off += 4;
        }
        const payload = Buffer.allocUnsafe(payloadLen);
        rx.copy(payload, 0, off, off + payloadLen);
        if (masked) {
          for (let i = 0; i < payloadLen; i++) payload[i] ^= maskKey[i & 3];
        }
        rx = rx.subarray(need);

        if (opcode === 0x8) {
          socket.end();
          return;
        }
        if (opcode === 0x1) {
          // JSON text WebSocket frame (single hop)
          const msg = JSON.parse(payload.toString('utf8'));
          const out = chainStep(msg.op, BigInt(msg.x));
          const reply = Buffer.from(JSON.stringify({ id: msg.id, y: out.toString() }));
          socket.write(encodeWsFrame(0x1, reply));
        } else if (opcode === 0x2) {
          // Binary RFFI/1 frame(s): supports coalesced 1-RTT Promise Pipeline in one binary message!
          let pos = 0;
          const outChunks = [];
          while (pos + 16 <= payload.length) {
            const w0 = payload.readUInt32LE(pos);
            const flags = (w0 >>> 24) & 0xFF;
            const callId = payload.readUInt32LE(pos + 4);
            const opId = payload.readUInt32LE(pos + 8);
            const plen = payload.readUInt32LE(pos + 12);
            const body = payload.subarray(pos + 16, pos + 16 + plen);
            pos += 16 + plen;

            let xVal;
            if ((flags & 0x08) !== 0) {
              // RFFI_FLAG_PIPELINED: splice parent call's resolved result in O(1)
              const parentId = body.readUInt32LE(0);
              xVal = promises.get(parentId) ?? 0n;
            } else {
              xVal = body.readBigUInt64LE(0);
            }
            const yVal = chainStep(opId, xVal);
            promises.set(callId, yVal);

            const frame = Buffer.allocUnsafe(24);
            frame.writeUInt32LE(0x00124652, 0); // 'R','F',ver=1|ANSWER=2,flags=0
            frame.writeUInt32LE(callId, 4);
            frame.writeUInt32LE(0, 8);          // RFFI_OK
            frame.writeUInt32LE(8, 12);
            frame.writeBigUInt64LE(yVal, 16);
            outChunks.push(frame);
          }
          // Coalesce all replies of the pipeline flight into ONE binary WebSocket frame!
          socket.write(encodeWsFrame(0x2, Buffer.concat(outChunks)));
        }
      }
    });
  });
}

// ---- Embedded Worker + Benchmark HTML Page ----
const workerJs = `
self.onmessage = function(ev) {
  const d = ev.data;
  if (d && d.kind === 'sab_init') {
    const ctrl = new Int32Array(d.sab, 0, 16);
    const dataU8 = new Uint8Array(d.sab, 64);
    const dataDv = new DataView(d.sab, 64);
    // Notify ready
    Atomics.store(ctrl, 2, 1);
    Atomics.notify(ctrl, 2, 1);
    while (true) {
      // Wait for req_seq > resp_seq (tight spin then Atomics.wait)
      let reqSeq = Atomics.load(ctrl, 0);
      const curResp = Atomics.load(ctrl, 1);
      if (reqSeq === curResp) {
        let spins = 0;
        while ((reqSeq = Atomics.load(ctrl, 0)) === curResp && spins < 4096) spins++;
        if (reqSeq === curResp) {
          Atomics.wait(ctrl, 0, curResp);
          reqSeq = Atomics.load(ctrl, 0);
        }
      }
      if (reqSeq < 0) break;
      const len = Atomics.load(ctrl, 3);
      // Zero-copy RSTR header/tail sample (exact mirror of C++ op_verify_in_place!)
      const magic = dataDv.getUint32(0, true);
      const head = dataDv.getUint32(64, true);
      const tail = dataDv.getUint32(len - 8, true);
      Atomics.store(ctrl, 4, (magic === 0x52535452) ? ((len ^ head ^ tail) | 0) : -1);
      Atomics.store(ctrl, 1, reqSeq);
      Atomics.notify(ctrl, 1, 1);
    }
    return;
  }
  if (d && d.kind === 'json') {
    const obj = JSON.parse(d.text);
    const len = obj.d.length;
    self.postMessage({ id: d.id, text: JSON.stringify({ s: len ^ obj.d.charCodeAt(0) ^ obj.d.charCodeAt(len - 1) }) });
    return;
  }
  if (d && d.kind === 'clone') {
    const u8 = d.buf;
    const dv = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
    const res = dv.getUint32(64, true) ^ dv.getUint32(u8.byteLength - 8, true) ^ u8.byteLength;
    self.postMessage({ id: d.id, res });
    return;
  }
};
`;

const indexHtml = `<!doctype html>
<html>
<head><meta charset="utf-8"><title>reaktor-ffi Chrome Benchmark</title></head>
<body>
<script src="/rffi_wasm_mod.js"></script>
<script>
function makeStruct(totalBytes) {
  const n = Math.max(96, (totalBytes + 7) & ~7);
  const ab = new ArrayBuffer(n);
  const dv = new DataView(ab);
  dv.setUint32(0, 0x52535452, true);
  dv.setUint8(4, 4);
  dv.setUint16(6, 64, true);
  dv.setUint32(12, n, true);
  dv.setUint32(16, 64, true);
  dv.setUint32(24, 64, true);
  dv.setUint32(32, n - 64, true);
  const words = (n - 64) >> 3;
  for (let i = 0; i < words; i++) {
    dv.setUint32(64 + i * 8, ((i & 3) + 1) * 11, true);
    dv.setUint32(64 + i * 8 + 4, 0, true);
  }
  return new Uint8Array(ab);
}

window.runAllChromeBenchmarks = async function() {
  const results = { userAgent: navigator.userAgent, crossOriginIsolated };

  // =========================================================================
  // BROWSER TIER 1: Chrome V8 JS <-> Emscripten Wasm (Zero-Copy Linear Memory vs JSON)
  // =========================================================================
  const mod = await RffiWasmModule();
  if (mod._rffi_wasm_init() !== 0) throw new Error('rffi_wasm_init failed');
  const reqPtr = mod._rffi_wasm_alloc(64 * 96);
  const respPtr = mod._rffi_wasm_alloc(64 * 72);
  const block96 = makeStruct(96);
  for (let b = 0; b < 64; b++) {
    mod.HEAPU8.set(block96, reqPtr + b * 96);
  }
  const heapDv = new DataView(mod.HEAPU8.buffer);

  // Warmup
  for (let i = 0; i < 20000; i++) mod._rffi_wasm_call(2, reqPtr, 96, respPtr, 128);

  const t1Iters = 1000000;
  let acc = 0;
  let t0 = performance.now();
  for (let i = 0; i < t1Iters; i++) {
    const n = mod._rffi_wasm_call(2, reqPtr, 96, respPtr, 128);
    if (n !== 72) throw new Error('Wasm T1 bad len ' + n);
    acc += heapDv.getUint32(respPtr + 64, true);
  }
  let t1 = performance.now();
  if (acc !== t1Iters * 110) throw new Error('Wasm T1 checksum mismatch');
  const wasmSingleNs = ((t1 - t0) * 1e6) / t1Iters;

  // Wasm Batch-64 amortized/call
  const batches = 20000;
  for (let w = 0; w < 500; w++) mod._rffi_wasm_batch(2, 64, 96, reqPtr, 72, respPtr);
  acc = 0;
  t0 = performance.now();
  for (let i = 0; i < batches; i++) {
    const ok = mod._rffi_wasm_batch(2, 64, 96, reqPtr, 72, respPtr);
    if (ok !== 64) throw new Error('Wasm batch bad ok ' + ok);
    acc += heapDv.getUint32(respPtr + 63 * 72 + 64, true);
  }
  t1 = performance.now();
  if (acc !== batches * 110) throw new Error('Wasm batch checksum mismatch');
  const wasmBatchNs = ((t1 - t0) * 1e6) / (batches * 64);

  // Wasm JSON string round-trip baseline (JSON.stringify -> UTF8 into Wasm -> reduce -> UTF8 out -> JSON.parse)
  const jsonIters = 200000;
  const jsonObj = { words: [11, 22, 33, 44] };
  const enc = new TextEncoder();
  const dec = new TextDecoder();
  acc = 0;
  t0 = performance.now();
  for (let i = 0; i < jsonIters; i++) {
    const s = JSON.stringify(jsonObj);
    const bytes = enc.encode(s);
    mod.HEAPU8.set(bytes, reqPtr);
    const outLen = mod._rffi_wasm_json_reduce(reqPtr, bytes.length, respPtr, 128);
    const outStr = dec.decode(mod.HEAPU8.subarray(respPtr, respPtr + outLen));
    acc += JSON.parse(outStr).sum;
  }
  t1 = performance.now();
  if (acc !== jsonIters * 110) throw new Error('Wasm JSON checksum mismatch');
  const wasmJsonNs = ((t1 - t0) * 1e6) / jsonIters;

  results.tier1 = {
    chrome_wasm_rffi_ns: wasmSingleNs,
    chrome_wasm_batch64_ns: wasmBatchNs,
    chrome_wasm_json_ns: wasmJsonNs,
    speedup: wasmJsonNs / wasmSingleNs,
    speedup_batch: wasmJsonNs / wasmBatchNs,
  };

  // =========================================================================
  // BROWSER TIER 2: Chrome Main Thread <-> Dedicated Web Worker (SAB+Atomics vs postMessage)
  // =========================================================================
  const worker = new Worker('/worker.js');
  const sab = new SharedArrayBuffer(64 + 2 * 1024 * 1024);
  const ctrl = new Int32Array(sab, 0, 16);
  const sabU8 = new Uint8Array(sab, 64);
  worker.postMessage({ kind: 'sab_init', sab });
  while (Atomics.load(ctrl, 2) !== 1) await new Promise(r => setTimeout(r, 1));

  // Separate worker for postMessage JSON & structured-clone baselines
  const msgWorker = new Worker('/worker.js');
  const pending = new Map();
  msgWorker.onmessage = (ev) => {
    const fn = pending.get(ev.data.id);
    if (fn) { pending.delete(ev.data.id); fn(ev.data); }
  };
  let nextMsgId = 1;
  function sendMsg(payload) {
    return new Promise((resolve) => {
      const id = nextMsgId++;
      payload.id = id;
      pending.set(id, resolve);
      msgWorker.postMessage(payload);
    });
  }

  const t2Sizes = [64, 4096, 65536, 262144, 1048576];
  const sabIters = [5000, 5000, 3000, 2000, 1500];
  const pmIters  = [500, 500, 250, 150, 80];
  results.tier2 = [];
  let seq = 0;

  for (let sIdx = 0; sIdx < t2Sizes.length; sIdx++) {
    const sz = t2Sizes[sIdx];
    const blk = makeStruct(sz);
    sabU8.set(blk, 0);
    Atomics.store(ctrl, 3, blk.byteLength);

    // Warmup SAB
    for (let w = 0; w < 50; w++) {
      seq++;
      Atomics.store(ctrl, 0, seq);
      Atomics.notify(ctrl, 0, 1);
      while (Atomics.load(ctrl, 1) !== seq) {}
    }

    const nSab = sabIters[sIdx];
    let sabAcc = 0;
    t0 = performance.now();
    for (let i = 0; i < nSab; i++) {
      seq++;
      Atomics.store(ctrl, 0, seq);
      Atomics.notify(ctrl, 0, 1);
      while (Atomics.load(ctrl, 1) !== seq) {}
      sabAcc += Atomics.load(ctrl, 4);
    }
    t1 = performance.now();
    const sabUs = ((t1 - t0) * 1000) / nSab;

    // postMessage Structured Clone (Uint8Array copy across worker boundary)
    const nPm = pmIters[sIdx];
    for (let w = 0; w < 10; w++) await sendMsg({ kind: 'clone', buf: blk });
    t0 = performance.now();
    for (let i = 0; i < nPm; i++) {
      await sendMsg({ kind: 'clone', buf: blk });
    }
    t1 = performance.now();
    const pmCloneUs = ((t1 - t0) * 1000) / nPm;

    // postMessage JSON string (stringify + postMessage + parse on both ends)
    const jsonStrObj = { d: 'x'.repeat(sz) };
    for (let w = 0; w < 10; w++) await sendMsg({ kind: 'json', text: JSON.stringify(jsonStrObj) });
    t0 = performance.now();
    for (let i = 0; i < nPm; i++) {
      const r = await sendMsg({ kind: 'json', text: JSON.stringify(jsonStrObj) });
      JSON.parse(r.text);
    }
    t1 = performance.now();
    const pmJsonUs = ((t1 - t0) * 1000) / nPm;

    results.tier2.push({
      bytes: sz,
      sab_zc_us: sabUs,
      pm_clone_us: pmCloneUs,
      pm_json_us: pmJsonUs,
      speedup_vs_json: pmJsonUs / sabUs,
      sabAcc,
    });
  }
  Atomics.store(ctrl, 0, -1);
  Atomics.notify(ctrl, 0, 1);
  worker.terminate();
  msgWorker.terminate();

  // =========================================================================
  // BROWSER TIER 3: Chrome Binary WebSocket RFFI/1 + 1-RTT Pipelining vs JSON WS & HTTP fetch()
  // =========================================================================
  const ws = new WebSocket('ws://' + location.host + '/rffi');
  ws.binaryType = 'arraybuffer';
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });

  function wsSendAndRecv(data) {
    return new Promise((resolve) => {
      ws.onmessage = (ev) => resolve(ev.data);
      ws.send(data);
    });
  }

  const ops = [10, 11, 12, 13, 14];
  const t3Iters = 400;

  // Build reusable 5-hop coalesced RFFI/1 binary pipeline packet (24 + 4*24 = 120 bytes)
  const pipePacket = new ArrayBuffer(120);
  const pipeDv = new DataView(pipePacket);
  function fillPipeline(baseId, seedLo) {
    for (let h = 0; h < 5; h++) {
      const off = h * 24;
      const flags = (h === 0) ? 0x00 : 0x08; // RFFI_FLAG_PIPELINED
      pipeDv.setUint32(off, 0x00114652 | (flags << 24), true);
      pipeDv.setUint32(off + 4, baseId + h, true);
      pipeDv.setUint32(off + 8, ops[h], true);
      pipeDv.setUint32(off + 12, 8, true);
      if (h === 0) {
        pipeDv.setUint32(off + 16, seedLo, true);
        pipeDv.setUint32(off + 20, 0, true);
      } else {
        pipeDv.setUint32(off + 16, baseId + h - 1, true); // parent_call_id
        pipeDv.setUint16(off + 20, 0xFFFF, true);
        pipeDv.setUint16(off + 22, 0, true);
      }
    }
  }

  // Warmup WS
  for (let w = 0; w < 20; w++) {
    fillPipeline(1000 + w * 10, 42);
    await wsSendAndRecv(pipePacket);
  }

  // 3a. JSON WebSocket 5-hop sequential
  let seqFinal = '';
  t0 = performance.now();
  for (let i = 0; i < t3Iters; i++) {
    let cur = '42';
    for (let h = 0; h < 5; h++) {
      const txt = await wsSendAndRecv(JSON.stringify({ id: i * 5 + h, op: ops[h], x: cur }));
      cur = JSON.parse(txt).y;
    }
    seqFinal = cur;
  }
  t1 = performance.now();
  const wsJsonSeq5Us = ((t1 - t0) * 1000) / t3Iters;

  // 3b. Binary RFFI/1 WebSocket 5-hop 1-RTT Promise Pipeline
  let pipeFinal = 0n;
  t0 = performance.now();
  for (let i = 0; i < t3Iters; i++) {
    fillPipeline(100000 + i * 10, 42);
    const respAb = await wsSendAndRecv(pipePacket);
    const rdv = new DataView(respAb);
    pipeFinal = rdv.getBigUint64(4 * 24 + 16, true);
  }
  t1 = performance.now();
  if (pipeFinal.toString() !== seqFinal) {
    throw new Error('Browser WS pipeline mismatch: ' + pipeFinal + ' vs ' + seqFinal);
  }
  const wsBinPipe5Us = ((t1 - t0) * 1000) / t3Iters;

  // 3c. HTTP/1.1 fetch() JSON 5-hop sequential
  const fetchIters = 100;
  for (let w = 0; w < 5; w++) {
    await fetch('/rpc', { method: 'POST', body: JSON.stringify({ op: 10, x: '42' }) }).then(r => r.json());
  }
  t0 = performance.now();
  for (let i = 0; i < fetchIters; i++) {
    let cur = '42';
    for (let h = 0; h < 5; h++) {
      const r = await fetch('/rpc', { method: 'POST', body: JSON.stringify({ op: ops[h], x: cur }) });
      cur = (await r.json()).y;
    }
  }
  t1 = performance.now();
  const httpFetchSeq5Us = ((t1 - t0) * 1000) / fetchIters;

  ws.close();
  results.tier3 = {
    ws_bin_pipe5_us: wsBinPipe5Us,
    ws_json_seq5_us: wsJsonSeq5Us,
    http_fetch_seq5_us: httpFetchSeq5Us,
    speedup_vs_ws_json: wsJsonSeq5Us / wsBinPipe5Us,
    speedup_vs_http: httpFetchSeq5Us / wsBinPipe5Us,
  };
  return results;
};
</script>
</body>
</html>
`;

// ---- Start COOP/COEP HTTP + Binary WebSocket server on ephemeral loopback port ----
const server = http.createServer((req, res) => {
  // Enable SharedArrayBuffer in Chrome via COOP + COEP headers
  res.setHeader('Cross-Origin-Opener-Policy', 'same-origin');
  res.setHeader('Cross-Origin-Embedder-Policy', 'require-corp');
  if (req.url === '/') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(indexHtml);
  } else if (req.url === '/worker.js') {
    res.writeHead(200, { 'Content-Type': 'application/javascript; charset=utf-8' });
    res.end(workerJs);
  } else if (req.url === '/rffi_wasm_mod.js') {
    res.writeHead(200, { 'Content-Type': 'application/javascript; charset=utf-8' });
    res.end(fs.readFileSync(path.join(wasmDir, 'rffi_wasm_mod.js')));
  } else if (req.url === '/rffi_wasm_mod.wasm') {
    res.writeHead(200, { 'Content-Type': 'application/wasm' });
    res.end(fs.readFileSync(path.join(wasmDir, 'rffi_wasm_mod.wasm')));
  } else if (req.url === '/rpc' && req.method === 'POST') {
    let body = '';
    req.on('data', (c) => (body += c));
    req.on('end', () => {
      const msg = JSON.parse(body);
      const y = chainStep(msg.op, BigInt(msg.x));
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ y: y.toString() }));
    });
  } else {
    res.writeHead(404);
    res.end('not found');
  }
});
attachWsHandler(server);

await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const { port } = server.address();

const browser = await chromium.launch({
  executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  headless: true,
});
try {
  const page = await browser.newPage();
  page.on('console', (m) => { if (m.type() === 'error') console.error('[CHROME]', m.text()); });
  page.on('pageerror', (e) => console.error('[CHROME PAGEERR]', e));
  await page.goto(`http://127.0.0.1:${port}/`, { waitUntil: 'load' });
  const r = await page.evaluate(() => window.runAllChromeBenchmarks());
  console.log('CHROME_UA=' + r.userAgent + ' crossOriginIsolated=' + r.crossOriginIsolated);
  console.log(
    `CHROME_TIER1 wasm_rffi_ns=${r.tier1.chrome_wasm_rffi_ns.toFixed(2)} ` +
    `wasm_batch64_ns=${r.tier1.chrome_wasm_batch64_ns.toFixed(2)} ` +
    `wasm_json_ns=${r.tier1.chrome_wasm_json_ns.toFixed(2)} ` +
    `speedup=${r.tier1.speedup.toFixed(1)}x speedup_batch=${r.tier1.speedup_batch.toFixed(1)}x`
  );
  for (const row of r.tier2) {
    console.log(
      `CHROME_TIER2 bytes=${row.bytes} sab_zc_us=${row.sab_zc_us.toFixed(2)} ` +
      `pm_clone_us=${row.pm_clone_us.toFixed(2)} pm_json_us=${row.pm_json_us.toFixed(2)} ` +
      `vs_pm_json=${row.speedup_vs_json.toFixed(1)}x`
    );
  }
  console.log(
    `CHROME_TIER3 ws_bin_pipe5_us=${r.tier3.ws_bin_pipe5_us.toFixed(2)} ` +
    `ws_json_seq5_us=${r.tier3.ws_json_seq5_us.toFixed(2)} ` +
    `http_fetch_seq5_us=${r.tier3.http_fetch_seq5_us.toFixed(2)} ` +
    `vs_ws_json=${r.tier3.speedup_vs_ws_json.toFixed(2)}x ` +
    `vs_http=${r.tier3.speedup_vs_http.toFixed(2)}x`
  );
} finally {
  await browser.close();
  server.close();
}
