import { performance } from "node:perf_hooks";
import createModule from "./rffi_wasm_out.mjs";

const mod = await createModule();
if (mod._rffi_wasm_init() !== 0) throw new Error("rffi_wasm_init failed");

const reqPtr = mod._rffi_wasm_alloc(128);
const respPtr = mod._rffi_wasm_alloc(128);

// Build verified 96 B reaktor-struct Rev 4 block directly inside WebAssembly.Memory!
const dv = new DataView(mod.HEAPU8.buffer);
dv.setUint32(reqPtr + 0, 0x52535452, true);
mod.HEAPU8[reqPtr + 4] = 4;
mod.HEAPU8[reqPtr + 6] = 64;
dv.setUint32(reqPtr + 12, 96, true);
dv.setUint32(reqPtr + 16, 64, true);
dv.setUint32(reqPtr + 24, 64, true);
dv.setUint32(reqPtr + 32, 32, true);
dv.setBigInt64(reqPtr + 64, 10n, true);
dv.setBigInt64(reqPtr + 72, 20n, true);
dv.setBigInt64(reqPtr + 80, 30n, true);
dv.setBigInt64(reqPtr + 88, 40n, true);

const n0 = mod._rffi_wasm_call(2, reqPtr, 96, respPtr, 128);
const v0 = dv.getBigInt64(respPtr + 64, true);
if (n0 !== 72 || v0 !== 100n) throw new Error(`Bad wasm resp ${n0}/${v0}`);

// Warmup
for (let i = 0; i < 50_000; i++) mod._rffi_wasm_call(2, reqPtr, 96, respPtr, 128);

// 1. Direct linear-memory WebAssembly.Memory zero-copy reaktor-ffi call
const ITERS = 1_000_000;
const t0 = performance.now();
let chk1 = 0;
for (let i = 0; i < ITERS; i++) {
  const n = mod._rffi_wasm_call(2, reqPtr, 96, respPtr, 128);
  chk1 = (chk1 + dv.getInt32(respPtr + 64, true) + n) | 0;
}
const wasmLinearNs = ((performance.now() - t0) * 1e6) / ITERS;

// 2. JSON TextEncoder/TextDecoder + Wasm copy baseline
const enc = new TextEncoder();
const dec = new TextDecoder();
const obj = { a: 10, b: 20, c: 30, d: 40 };
const J_ITERS = 200_000;
const j0 = performance.now();
let chk2 = 0;
for (let i = 0; i < J_ITERS; i++) {
  const bytes = enc.encode(JSON.stringify(obj));
  mod.HEAPU8.set(bytes, reqPtr);
  const str = dec.decode(mod.HEAPU8.subarray(reqPtr, reqPtr + bytes.length));
  const parsed = JSON.parse(str);
  const out = enc.encode(JSON.stringify({ sum: parsed.a + parsed.b + parsed.c + parsed.d }));
  mod.HEAPU8.set(out, respPtr);
  const res = JSON.parse(dec.decode(mod.HEAPU8.subarray(respPtr, respPtr + out.length)));
  chk2 = (chk2 + res.sum) | 0;
}
const wasmJsonNs = ((performance.now() - j0) * 1e6) / J_ITERS;

console.log(
  `WASM_TIER1 wasm_linear_ns=${wasmLinearNs.toFixed(2)} wasm_json_ns=${wasmJsonNs.toFixed(2)} speedup=${(wasmJsonNs / wasmLinearNs).toFixed(1)}x chk=${chk1}:${chk2}`
);

mod._rffi_wasm_free(respPtr);
mod._rffi_wasm_free(reqPtr);
