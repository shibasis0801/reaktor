// Unified TypeScript benchmark for reaktor-struct vs raw-ts vs flatbuffers vs json vs protobuf
// Runs identically on Node (V8), Chrome Browser, iOS JSC, Hermes, Static Hermes, and Wasm linear memory.

// Polyfill TextEncoder / TextDecoder for minimal JS runtimes (Hermes / iOS JSC) before FlatBuffers uses them
if (typeof (globalThis as any).TextDecoder === 'undefined') {
  (globalThis as any).TextDecoder = class {
    decode(bytes?: Uint8Array): string {
      if (!bytes || bytes.length === 0) return '';
      let out = '';
      for (let i = 0; i < bytes.length; i++) out += String.fromCharCode(bytes[i]);
      return out;
    }
  };
}
if (typeof (globalThis as any).TextEncoder === 'undefined') {
  (globalThis as any).TextEncoder = class {
    encode(str: string): Uint8Array {
      const u = new Uint8Array(str.length);
      for (let i = 0; i < str.length; i++) u[i] = str.charCodeAt(i) & 0xff;
      return u;
    }
  };
}

import * as flatbuffers from 'flatbuffers';
import { Person as FbPerson } from '../gen/ts/bench/fb/person';
import { PersonList as FbPersonList } from '../gen/ts/bench/fb/person-list';

// ============================================================================
// High-resolution monotonic clock in nanoseconds
// ============================================================================
declare const performance: { now(): number } | undefined;
declare const process: { hrtime?: { bigint(): bigint }; argv?: string[] } | undefined;
declare const print: ((s: string) => void) | undefined;

function makeNowNs(): () => number {
  if (typeof process !== 'undefined' && process && process.hrtime && typeof process.hrtime.bigint === 'function') {
    const base = process.hrtime.bigint();
    return () => Number(process.hrtime!.bigint() - base);
  }
  if (typeof performance !== 'undefined' && performance && typeof performance.now === 'function') {
    return () => performance.now() * 1e6;
  }
  return () => Date.now() * 1e6;
}
const nowNs = makeNowNs();

// ============================================================================
// Deterministic cross-language PRNG & dataset (100% identical to C++ & Kotlin)
// ============================================================================
class XorShift32 {
  s: number;
  constructor(seed: number) {
    this.s = seed >>> 0;
  }
  next(): number {
    let x = this.s;
    x = (x ^ (x << 13)) >>> 0;
    x = (x ^ (x >>> 17)) >>> 0;
    x = (x ^ (x << 5)) >>> 0;
    this.s = x;
    return x;
  }
}

const FIRST_NAMES = [
  'Asha', 'Ravi', 'Meera', 'Kabir', 'Ananya', 'Vikram', 'Ishaan', 'Priya',
  'Arjun', 'Devika', 'Rohan', 'Sanjana', 'Nikhil', 'Tara', 'Yusuf', 'Zoya',
];

class PersonObj {
  id: number;
  score: number;
  balance: number;
  age: number;
  level: number;
  active: boolean;
  name: string;
  email: string;
  constructor(
    id: number,
    score: number,
    balance: number,
    age: number,
    level: number,
    active: boolean,
    name: string,
    email: string,
  ) {
    this.id = id;
    this.score = score;
    this.balance = balance;
    this.age = age;
    this.level = level;
    this.active = active;
    this.name = name;
    this.email = email;
  }
}

function makePeople(n: number): PersonObj[] {
  const rng = new XorShift32(42);
  const out = new Array<PersonObj>(n);
  for (let i = 0; i < n; i++) {
    const r1 = rng.next();
    const r2 = rng.next();
    const r3 = rng.next();
    const r4 = rng.next();
    const id = 1000000000000 + i * 7919;
    const score = (r1 % 100000) / 1000.0;
    const balance = (r2 % 10000000) / 100.0;
    const age = 18 + (r3 % 63);
    const level = (r3 >>> 8) % 10;
    const active = ((r3 >>> 16) % 10) < 7;
    const first = FIRST_NAMES[r4 & 15];
    let name = first;
    if (((r4 >>> 4) & 3) !== 0) {
      name = first + ' ' + String.fromCharCode(65 + ((r4 >>> 6) % 26));
    }
    const lower = String.fromCharCode(first.charCodeAt(0) + 32) + first.slice(1);
    const email = lower + ((r4 >>> 12) % 100000) + '@example.com';
    out[i] = new PersonObj(id, score, balance, age, level, active, name, email);
  }
  return out;
}

function makePerm(n: number): Int32Array {
  const perm = new Int32Array(n);
  for (let i = 0; i < n; i++) perm[i] = i;
  const rng = new XorShift32(7);
  for (let i = n; i > 1; i--) {
    const j = rng.next() % i;
    const tmp = perm[i - 1];
    perm[i - 1] = perm[j];
    perm[j] = tmp;
  }
  return perm;
}

function idMixFromNumber(id: number): number {
  const lo = id >>> 0;
  const hi = Math.floor(id / 4294967296) >>> 0;
  return (lo ^ hi) & 0xffff;
}

function idMixHalves(lo: number, hi: number): number {
  return ((lo >>> 0) ^ (hi >>> 0)) & 0xffff;
}

function scoreCheck(s: number): number {
  return Math.round(s * 1000.0);
}

// ============================================================================
// reaktor-struct Rev 3 exact layout (paper sections 05-layout & 12-bindings)
// ============================================================================
const RS_ARRAY_HDR = 64;
const RS_ROWS_OFF = 72;
const RS_ROW_STRIDE = 72; // 9 f64s, 18 i32s

class RsBlock {
  buf: ArrayBuffer;
  u8: Uint8Array;
  i32: Int32Array;
  u32: Uint32Array;
  f64: Float64Array;
  top = 0;

  constructor(byteCap: number, backing?: ArrayBuffer) {
    const aligned = (byteCap + 7) & ~7;
    this.buf = backing ?? new ArrayBuffer(aligned);
    this.u8 = new Uint8Array(this.buf);
    this.i32 = new Int32Array(this.buf);
    this.u32 = new Uint32Array(this.buf);
    this.f64 = new Float64Array(this.buf);
  }

  build(src: PersonObj[]): number {
    const n = src.length;
    const rowsBytes = n * RS_ROW_STRIDE;
    const need = RS_ROWS_OFF + rowsBytes + n * 48 + 4096;
    if (this.buf.byteLength < need) {
      this.buf = new ArrayBuffer((need + 7) & ~7);
      this.u8 = new Uint8Array(this.buf);
      this.i32 = new Int32Array(this.buf);
      this.u32 = new Uint32Array(this.buf);
      this.f64 = new Float64Array(this.buf);
    }
    const u8 = this.u8;
    const i32 = this.i32;
    const u32 = this.u32;
    const f64 = this.f64;

    u8.fill(0, 0, RS_ROWS_OFF);
    // "RKSTRUCT"
    u8[0] = 82; u8[1] = 75; u8[2] = 83; u8[3] = 84;
    u8[4] = 82; u8[5] = 85; u8[6] = 67; u8[7] = 84;
    u32[6] = 5; // root tag = array
    u32[7] = 1; // root shape
    u32[8] = RS_ROWS_OFF >>> 3;
    u32[10] = 1; // shapeCount
    u32[RS_ARRAY_HDR >>> 2] = n;
    u32[(RS_ARRAY_HDR >>> 2) + 1] = n;

    let cur = (RS_ROWS_OFF + rowsBytes + 7) & ~7;
    let dBase = RS_ROWS_OFF >>> 3; // f64 index (9 per row)
    let wBase = RS_ROWS_OFF >>> 2; // i32/u32 index (18 per row)
    let bBase = RS_ROWS_OFF;       // byte index (72 per row)

    for (let i = 0; i < n; i++, dBase += 9, wBase += 18, bBase += 72) {
      const p = src[i];
      const id = p.id;
      u32[wBase] = id >>> 0;
      u32[wBase + 1] = Math.floor(id / 4294967296) >>> 0;
      f64[dBase + 1] = p.score;
      f64[dBase + 2] = p.balance;
      i32[wBase + 6] = p.age;
      i32[wBase + 7] = p.level;
      u32[wBase + 8] = p.active ? 1 : 0;
      u32[wBase + 9] = 0;

      // name at offset 40 (wBase + 10)
      const nm = p.name;
      const nlen = nm.length;
      if (nlen <= 12) {
        u32[wBase + 10] = nlen;
        u32[wBase + 11] = 0;
        u32[wBase + 12] = 0;
        u32[wBase + 13] = 0;
        const off = bBase + 44;
        for (let k = 0; k < nlen; k++) u8[off + k] = nm.charCodeAt(k);
      } else {
        const alen = (nlen + 7) & ~7;
        u32[wBase + 10] = nlen;
        const off = bBase + 44;
        for (let k = 0; k < 8; k++) u8[off + k] = nm.charCodeAt(k);
        u32[wBase + 13] = cur >>> 3;
        for (let k = 0; k < nlen; k++) u8[cur + k] = nm.charCodeAt(k);
        for (let k = nlen; k < alen; k++) u8[cur + k] = 0;
        cur += alen;
      }

      // email at offset 56 (wBase + 14)
      const em = p.email;
      const elen = em.length;
      if (elen <= 12) {
        u32[wBase + 14] = elen;
        u32[wBase + 15] = 0;
        u32[wBase + 16] = 0;
        u32[wBase + 17] = 0;
        const off = bBase + 60;
        for (let k = 0; k < elen; k++) u8[off + k] = em.charCodeAt(k);
      } else {
        const alen = (elen + 7) & ~7;
        u32[wBase + 14] = elen;
        const off = bBase + 60;
        for (let k = 0; k < 8; k++) u8[off + k] = em.charCodeAt(k);
        u32[wBase + 17] = cur >>> 3;
        for (let k = 0; k < elen; k++) u8[cur + k] = em.charCodeAt(k);
        for (let k = elen; k < alen; k++) u8[cur + k] = 0;
        cur += alen;
      }
    }
    this.top = cur;
    u32[4] = cur >>> 0;
    u32[5] = Math.floor(cur / 4294967296) >>> 0;
    return cur;
  }

  verify(totalBytes: number): number {
    if (totalBytes < RS_ROWS_OFF) return 1;
    const u8 = this.u8;
    const u32 = this.u32;
    if (u8[0] !== 82 || u8[1] !== 75 || u8[2] !== 83 || u8[3] !== 84) return 1;
    const n = u32[RS_ARRAY_HDR >>> 2];
    const rowsEnd = RS_ROWS_OFF + n * RS_ROW_STRIDE;
    if (rowsEnd > totalBytes) return 1;
    const heapLo = (rowsEnd + 7) & ~7;
    let bad = 0;
    for (let i = 0, w = RS_ROWS_OFF >>> 2; i < n; i++, w += 18) {
      if ((u32[w + 8] >>> 1) !== 0 || u32[w + 9] !== 0) bad = 1;
      const nlen = u32[w + 10];
      if (nlen > 12) {
        const at = u32[w + 13] * 8;
        if (at < heapLo || at + nlen > totalBytes) bad = 1;
        else if (u32[w + 11] !== u32[at >>> 2] || u32[w + 12] !== u32[(at >>> 2) + 1]) bad = 1;
      }
      const elen = u32[w + 14];
      if (elen > 12) {
        const at = u32[w + 17] * 8;
        if (at < heapLo || at + elen > totalBytes) bad = 1;
        else if (u32[w + 15] !== u32[at >>> 2] || u32[w + 16] !== u32[(at >>> 2) + 1]) bad = 1;
      }
    }
    return bad;
  }
}

// ============================================================================
// Wire-exact Proto3 codec matching schema/person.proto (verified byte-exact vs protoc 36.2)
// ============================================================================
const pbF64Buf = new ArrayBuffer(8);
const pbF64View = new Float64Array(pbF64Buf);
const pbU8View = new Uint8Array(pbF64Buf);

function varintSizeU32(v: number): number {
  v = v >>> 0;
  if (v < 0x80) return 1;
  if (v < 0x4000) return 2;
  if (v < 0x200000) return 3;
  if (v < 0x10000000) return 4;
  return 5;
}

function varintSizeU53(v: number): number {
  let n = 1;
  while (v >= 128) {
    v = Math.floor(v / 128);
    n++;
  }
  return n;
}

function writeVarintU32(out: Uint8Array, pos: number, v: number): number {
  v = v >>> 0;
  while (v >= 0x80) {
    out[pos++] = (v & 0x7f) | 0x80;
    v >>>= 7;
  }
  out[pos++] = v;
  return pos;
}

function writeVarintU53(out: Uint8Array, pos: number, v: number): number {
  let lo = v >>> 0;
  let hi = Math.floor(v / 4294967296) >>> 0;
  while (hi > 0 || lo >= 0x80) {
    out[pos++] = (lo & 0x7f) | 0x80;
    lo = ((lo >>> 7) | (hi << 25)) >>> 0;
    hi >>>= 7;
  }
  out[pos++] = lo;
  return pos;
}

function pbEncodePersonList(src: PersonObj[]): Uint8Array {
  const n = src.length;
  const msgSizes = new Int32Array(n);
  let total = 0;
  for (let i = 0; i < n; i++) {
    const p = src[i];
    let sz = 0;
    if (p.id !== 0) sz += 1 + varintSizeU53(p.id);
    if (p.score !== 0) sz += 9;
    if (p.balance !== 0) sz += 9;
    if (p.age !== 0) sz += 1 + varintSizeU32(p.age);
    if (p.level !== 0) sz += 1 + varintSizeU32(p.level);
    if (p.active) sz += 2;
    const nl = p.name.length;
    if (nl > 0) sz += 1 + varintSizeU32(nl) + nl;
    const el = p.email.length;
    if (el > 0) sz += 1 + varintSizeU32(el) + el;
    msgSizes[i] = sz;
    total += 1 + varintSizeU32(sz) + sz;
  }
  const out = new Uint8Array(total);
  let pos = 0;
  for (let i = 0; i < n; i++) {
    const p = src[i];
    out[pos++] = 0x0a; // field 1, length-delimited
    pos = writeVarintU32(out, pos, msgSizes[i]);
    if (p.id !== 0) {
      out[pos++] = 0x08;
      pos = writeVarintU53(out, pos, p.id);
    }
    if (p.score !== 0) {
      out[pos++] = 0x11;
      pbF64View[0] = p.score;
      out[pos++] = pbU8View[0]; out[pos++] = pbU8View[1]; out[pos++] = pbU8View[2]; out[pos++] = pbU8View[3];
      out[pos++] = pbU8View[4]; out[pos++] = pbU8View[5]; out[pos++] = pbU8View[6]; out[pos++] = pbU8View[7];
    }
    if (p.balance !== 0) {
      out[pos++] = 0x19;
      pbF64View[0] = p.balance;
      out[pos++] = pbU8View[0]; out[pos++] = pbU8View[1]; out[pos++] = pbU8View[2]; out[pos++] = pbU8View[3];
      out[pos++] = pbU8View[4]; out[pos++] = pbU8View[5]; out[pos++] = pbU8View[6]; out[pos++] = pbU8View[7];
    }
    if (p.age !== 0) {
      out[pos++] = 0x20;
      pos = writeVarintU32(out, pos, p.age);
    }
    if (p.level !== 0) {
      out[pos++] = 0x28;
      pos = writeVarintU32(out, pos, p.level);
    }
    if (p.active) {
      out[pos++] = 0x30;
      out[pos++] = 1;
    }
    const nm = p.name;
    if (nm.length > 0) {
      out[pos++] = 0x3a;
      pos = writeVarintU32(out, pos, nm.length);
      for (let k = 0; k < nm.length; k++) out[pos++] = nm.charCodeAt(k);
    }
    const em = p.email;
    if (em.length > 0) {
      out[pos++] = 0x42;
      pos = writeVarintU32(out, pos, em.length);
      for (let k = 0; k < em.length; k++) out[pos++] = em.charCodeAt(k);
    }
  }
  return out;
}

function pbDecodePersonList(buf: Uint8Array): PersonObj[] {
  const len = buf.length;
  let pos = 0;
  const res: PersonObj[] = [];
  while (pos < len) {
    const tag = buf[pos++];
    if (tag !== 0x0a) break;
    // varint length
    let msgLen = 0;
    let shift = 0;
    for (;;) {
      const b = buf[pos++];
      msgLen |= (b & 0x7f) << shift;
      if ((b & 0x80) === 0) break;
      shift += 7;
    }
    const end = pos + msgLen;
    let id = 0, score = 0, balance = 0, age = 0, level = 0;
    let active = false;
    let name = '', email = '';
    while (pos < end) {
      const ft = buf[pos++];
      switch (ft) {
        case 0x08: {
          let lo = 0, hi = 0, b = 0;
          b = buf[pos++]; lo = b & 0x7f;
          if (b >= 128) { b = buf[pos++]; lo |= (b & 0x7f) << 7;
          if (b >= 128) { b = buf[pos++]; lo |= (b & 0x7f) << 14;
          if (b >= 128) { b = buf[pos++]; lo |= (b & 0x7f) << 21;
          if (b >= 128) { b = buf[pos++]; lo |= (b & 0x0f) << 28; hi = (b & 0x70) >>> 4;
          if (b >= 128) { b = buf[pos++]; hi |= (b & 0x7f) << 3;
          if (b >= 128) { b = buf[pos++]; hi |= (b & 0x7f) << 10;
          if (b >= 128) { b = buf[pos++]; hi |= (b & 0x7f) << 17;
          if (b >= 128) { b = buf[pos++]; hi |= (b & 0x7f) << 24;
          if (b >= 128) { pos++; } } } } } } } } }
          id = (hi >>> 0) * 4294967296 + (lo >>> 0);
          break;
        }
        case 0x11: {
          pbU8View[0] = buf[pos++]; pbU8View[1] = buf[pos++]; pbU8View[2] = buf[pos++]; pbU8View[3] = buf[pos++];
          pbU8View[4] = buf[pos++]; pbU8View[5] = buf[pos++]; pbU8View[6] = buf[pos++]; pbU8View[7] = buf[pos++];
          score = pbF64View[0];
          break;
        }
        case 0x19: {
          pbU8View[0] = buf[pos++]; pbU8View[1] = buf[pos++]; pbU8View[2] = buf[pos++]; pbU8View[3] = buf[pos++];
          pbU8View[4] = buf[pos++]; pbU8View[5] = buf[pos++]; pbU8View[6] = buf[pos++]; pbU8View[7] = buf[pos++];
          balance = pbF64View[0];
          break;
        }
        case 0x20: {
          let v = 0, sh = 0;
          for (;;) { const b = buf[pos++]; v |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          age = v | 0;
          break;
        }
        case 0x28: {
          let v = 0, sh = 0;
          for (;;) { const b = buf[pos++]; v |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          level = v | 0;
          break;
        }
        case 0x30: {
          active = buf[pos++] !== 0;
          break;
        }
        case 0x3a: {
          let sl = 0, sh = 0;
          for (;;) { const b = buf[pos++]; sl |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          let s = '';
          const se = pos + sl;
          while (pos < se) s += String.fromCharCode(buf[pos++]);
          name = s;
          break;
        }
        case 0x42: {
          let sl = 0, sh = 0;
          for (;;) { const b = buf[pos++]; sl |= (b & 0x7f) << sh; if ((b & 0x80) === 0) break; sh += 7; }
          let s = '';
          const se = pos + sl;
          while (pos < se) s += String.fromCharCode(buf[pos++]);
          email = s;
          break;
        }
      }
    }
    res.push(new PersonObj(id, score, balance, age, level, active, name, email));
  }
  return res;
}

// ============================================================================
// Timing harness
// ============================================================================
let SINK = 0;

function runBench(
  emit: (line: string) => void,
  target: string,
  lang: string,
  fmt: string,
  op: string,
  n: number,
  bytes: number,
  fn: () => number,
  warmupMs = 80,
): void {
  const check = fn();
  let acc = 0;
  const wEnd = nowNs() + warmupMs * 1e6;
  while (nowNs() < wEnd) acc += fn();
  let reps = 1;
  for (;;) {
    const t0 = nowNs();
    for (let r = 0; r < reps; r++) acc += fn();
    if (nowNs() - t0 >= 2e7 || reps >= (1 << 20)) break;
    reps *= 2;
  }
  const samples = new Array<number>(11);
  for (let k = 0; k < 11; k++) {
    const t0 = nowNs();
    for (let r = 0; r < reps; r++) acc += fn();
    samples[k] = (nowNs() - t0) / (reps * n);
  }
  SINK += acc;
  samples.sort((a, b) => a - b);
  emit(
    `RESULT,${target},${lang},${fmt},${op},${n},${samples[0].toFixed(3)},${samples[5].toFixed(3)},${bytes},${check}`,
  );
}

export function runTsBenchmarks(
  target: string,
  sizes: number[],
  emit: (line: string) => void,
  useWasmMem = false,
): void {
  const lang = 'ts';
  const keyStr = 'Asha K';
  // Precompute 4 u32 words of Rev 3 Str16("Asha K")
  const keyBuf = new ArrayBuffer(16);
  const keyU8 = new Uint8Array(keyBuf);
  const keyU32 = new Uint32Array(keyBuf);
  keyU32[0] = keyStr.length;
  for (let i = 0; i < keyStr.length; i++) keyU8[4 + i] = keyStr.charCodeAt(i);
  const kw0 = keyU32[0], kw1 = keyU32[1], kw2 = keyU32[2], kw3 = keyU32[3];

  for (const n of sizes) {
    const src = makePeople(n);
    const perm = makePerm(n);

    // ---- 1. RAW TS (monomorphic objects)
    {
      const nat = src.map(p => new PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email));
      const estBytes = n * 96; // approximate object footprint
      runBench(emit, target, lang, 'raw-ts', 'scan', n, estBytes, () => {
        let s = 0;
        for (let i = 0; i < n; i++) s += nat[i].score + nat[i].age;
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'raw-ts', 'filter', n, estBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) if (nat[i].active && nat[i].level > 5) c++;
        return c;
      });
      runBench(emit, target, lang, 'raw-ts', 'random', n, estBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = nat[perm[i]];
          c += idMixFromNumber(p.id) + p.name.length + p.email.charCodeAt(0);
        }
        return c;
      });
      runBench(emit, target, lang, 'raw-ts', 'name_eq', n, estBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) if (nat[i].name === keyStr) c++;
        return c;
      });
      runBench(emit, target, lang, 'raw-ts', 'update', n, estBytes, () => {
        for (let i = 0; i < n; i++) {
          nat[i].age += 1;
          nat[i].score += 0.5;
        }
        return n;
      });
      runBench(emit, target, lang, 'raw-ts', 'build', n, estBytes, () => {
        const out = new Array<PersonObj>(n);
        for (let i = 0; i < n; i++) {
          const p = src[i];
          out[i] = new PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email);
        }
        return out.length;
      });
    }

    // ---- 2. REAKTOR-STRUCT (Rev 3 TypedArray views, optionally over WebAssembly.Memory!)
    {
      const cap = RS_ROWS_OFF + n * 128 + 4096;
      let backing: ArrayBuffer | undefined = undefined;
      if (useWasmMem && typeof WebAssembly !== 'undefined') {
        const pages = Math.ceil(cap / 65536) + 2;
        backing = new WebAssembly.Memory({ initial: pages }).buffer;
      }
      const rs = new RsBlock(cap, backing);
      const rsBytes = rs.build(src);
      const u8 = rs.u8;
      const i32 = rs.i32;
      const u32 = rs.u32;
      const f64 = rs.f64;

      runBench(emit, target, lang, 'reaktor-struct', 'scan', n, rsBytes, () => {
        let s = 0;
        for (let i = 0, d = (RS_ROWS_OFF >>> 3), w = (RS_ROWS_OFF >>> 2); i < n; i++, d += 9, w += 18) {
          s += f64[d + 1] + i32[w + 6];
        }
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'reaktor-struct', 'filter', n, rsBytes, () => {
        let c = 0;
        for (let i = 0, w = (RS_ROWS_OFF >>> 2); i < n; i++, w += 18) {
          c += ((u32[w + 8] & 0xff) !== 0 && i32[w + 7] > 5) ? 1 : 0;
        }
        return c;
      });
      runBench(emit, target, lang, 'reaktor-struct', 'random', n, rsBytes, () => {
        let c = 0;
        const w0 = RS_ROWS_OFF >>> 2;
        for (let i = 0; i < n; i++) {
          const idx = perm[i];
          const w = w0 + idx * 18;
          const lo = u32[w];
          const hi = u32[w + 1];
          const nlen = u32[w + 10];
          const elen = u32[w + 14];
          const e0 = elen <= 12 ? u8[RS_ROWS_OFF + idx * 72 + 60] : u8[u32[w + 17] * 8];
          c += idMixHalves(lo, hi) + nlen + e0;
        }
        return c;
      });
      runBench(emit, target, lang, 'reaktor-struct', 'name_eq', n, rsBytes, () => {
        let c = 0;
        for (let i = 0, w = (RS_ROWS_OFF >>> 2); i < n; i++, w += 18) {
          if (u32[w + 10] === kw0 && u32[w + 11] === kw1 && u32[w + 12] === kw2 && u32[w + 13] === kw3) c++;
        }
        return c;
      });
      runBench(emit, target, lang, 'reaktor-struct', 'verify', n, rsBytes, () => rs.verify(rsBytes));
      runBench(emit, target, lang, 'reaktor-struct', 'wire_scan', n, rsBytes, () => {
        if (rs.verify(rsBytes) !== 0) return 0;
        let s = 0;
        for (let i = 0, d = (RS_ROWS_OFF >>> 3), w = (RS_ROWS_OFF >>> 2); i < n; i++, d += 9, w += 18) {
          s += f64[d + 1] + i32[w + 6];
        }
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'reaktor-struct', 'build', n, rsBytes, () => rs.build(src));
      rs.build(src);
      runBench(emit, target, lang, 'reaktor-struct', 'update', n, rsBytes, () => {
        for (let i = 0, d = (RS_ROWS_OFF >>> 3), w = (RS_ROWS_OFF >>> 2); i < n; i++, d += 9, w += 18) {
          i32[w + 6] = i32[w + 6] + 1;
          f64[d + 1] = f64[d + 1] + 0.5;
        }
        return n;
      });
    }

    // ---- 3. FLATBUFFERS (official flatc --ts --gen-mutable)
    {
      const buildFb = (): Uint8Array => {
        const builder = new flatbuffers.Builder(n * 128 + 1024);
        const offs = new Array<number>(n);
        for (let i = 0; i < n; i++) {
          const p = src[i];
          const nm = builder.createString(p.name);
          const em = builder.createString(p.email);
          FbPerson.startPerson(builder);
          FbPerson.addId(builder, BigInt(p.id));
          FbPerson.addScore(builder, p.score);
          FbPerson.addBalance(builder, p.balance);
          FbPerson.addAge(builder, p.age);
          FbPerson.addLevel(builder, p.level);
          FbPerson.addActive(builder, p.active);
          FbPerson.addName(builder, nm);
          FbPerson.addEmail(builder, em);
          offs[i] = FbPerson.endPerson(builder);
        }
        const vec = FbPersonList.createPeopleVector(builder, offs);
        FbPersonList.startPersonList(builder);
        FbPersonList.addPeople(builder, vec);
        const root = FbPersonList.endPersonList(builder);
        builder.finish(root);
        return builder.asUint8Array();
      };
      const fbWire = buildFb();
      const fbBytes = fbWire.length;
      const bb = new flatbuffers.ByteBuffer(fbWire);
      const list = FbPersonList.getRootAsPersonList(bb);
      const tmp = new FbPerson();

      runBench(emit, target, lang, 'flatbuffers', 'scan', n, fbBytes, () => {
        let s = 0;
        for (let i = 0; i < n; i++) {
          const p = list.people(i, tmp)!;
          s += p.score() + p.age();
        }
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'flatbuffers', 'filter', n, fbBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = list.people(i, tmp)!;
          if (p.active() && p.level() > 5) c++;
        }
        return c;
      });
      runBench(emit, target, lang, 'flatbuffers', 'random', n, fbBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = list.people(perm[i], tmp)!;
          const idBig = p.id();
          const lo = Number(idBig & 0xffffffffn);
          const hi = Number((idBig >> 32n) & 0xffffffffn);
          const nm = p.name(flatbuffers.Encoding.UTF8_BYTES) as Uint8Array;
          const em = p.email(flatbuffers.Encoding.UTF8_BYTES) as Uint8Array;
          c += idMixHalves(lo, hi) + nm.length + em[0];
        }
        return c;
      });
      runBench(emit, target, lang, 'flatbuffers', 'name_eq', n, fbBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = list.people(i, tmp)!;
          if (p.name() === keyStr) c++;
        }
        return c;
      });
      runBench(emit, target, lang, 'flatbuffers', 'wire_scan', n, fbBytes, () => {
        const b2 = new flatbuffers.ByteBuffer(fbWire);
        const l2 = FbPersonList.getRootAsPersonList(b2);
        let s = 0;
        for (let i = 0; i < n; i++) {
          const p = l2.people(i, tmp)!;
          s += p.score() + p.age();
        }
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'flatbuffers', 'build', n, fbBytes, () => buildFb().length);
      {
        const fbMut = new Uint8Array(fbWire);
        const mbb = new flatbuffers.ByteBuffer(fbMut);
        const mlist = FbPersonList.getRootAsPersonList(mbb);
        runBench(emit, target, lang, 'flatbuffers', 'update', n, fbBytes, () => {
          for (let i = 0; i < n; i++) {
            const p = mlist.people(i, tmp)!;
            p.mutate_age(p.age() + 1);
            p.mutate_score(p.score() + 0.5);
          }
          return n;
        });
      }
    }

    // ---- 4. JSON (native JSON.stringify / JSON.parse)
    {
      const jsonStr = JSON.stringify(src);
      const jsonBytes = jsonStr.length;
      const parsed: PersonObj[] = JSON.parse(jsonStr);

      runBench(emit, target, lang, 'json', 'scan', n, jsonBytes, () => {
        let s = 0;
        for (let i = 0; i < n; i++) s += parsed[i].score + parsed[i].age;
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'json', 'filter', n, jsonBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].active && parsed[i].level > 5) c++;
        return c;
      });
      runBench(emit, target, lang, 'json', 'random', n, jsonBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = parsed[perm[i]];
          c += idMixFromNumber(p.id) + p.name.length + p.email.charCodeAt(0);
        }
        return c;
      });
      runBench(emit, target, lang, 'json', 'name_eq', n, jsonBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].name === keyStr) c++;
        return c;
      });
      runBench(emit, target, lang, 'json', 'decode', n, jsonBytes, () => (JSON.parse(jsonStr) as PersonObj[]).length);
      runBench(emit, target, lang, 'json', 'wire_scan', n, jsonBytes, () => {
        const arr = JSON.parse(jsonStr) as PersonObj[];
        let s = 0;
        for (let i = 0; i < arr.length; i++) s += arr[i].score + arr[i].age;
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'json', 'build', n, jsonBytes, () => JSON.stringify(src).length);
      runBench(emit, target, lang, 'json', 'update', n, jsonBytes, () => {
        for (let i = 0; i < n; i++) {
          parsed[i].age += 1;
          parsed[i].score += 0.5;
        }
        return n;
      });
    }

    // ---- 5. PROTOBUF (wire-exact Proto3 matching person.proto)
    {
      const pbWire = pbEncodePersonList(src);
      const pbBytes = pbWire.length;
      const parsed = pbDecodePersonList(pbWire);

      runBench(emit, target, lang, 'protobuf', 'scan', n, pbBytes, () => {
        let s = 0;
        for (let i = 0; i < n; i++) s += parsed[i].score + parsed[i].age;
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'protobuf', 'filter', n, pbBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].active && parsed[i].level > 5) c++;
        return c;
      });
      runBench(emit, target, lang, 'protobuf', 'random', n, pbBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) {
          const p = parsed[perm[i]];
          c += idMixFromNumber(p.id) + p.name.length + p.email.charCodeAt(0);
        }
        return c;
      });
      runBench(emit, target, lang, 'protobuf', 'name_eq', n, pbBytes, () => {
        let c = 0;
        for (let i = 0; i < n; i++) if (parsed[i].name === keyStr) c++;
        return c;
      });
      runBench(emit, target, lang, 'protobuf', 'decode', n, pbBytes, () => pbDecodePersonList(pbWire).length);
      runBench(emit, target, lang, 'protobuf', 'wire_scan', n, pbBytes, () => {
        const arr = pbDecodePersonList(pbWire);
        let s = 0;
        for (let i = 0; i < arr.length; i++) s += arr[i].score + arr[i].age;
        return scoreCheck(s);
      });
      runBench(emit, target, lang, 'protobuf', 'build', n, pbBytes, () => pbEncodePersonList(src).length);
      runBench(emit, target, lang, 'protobuf', 'update', n, pbBytes, () => {
        for (let i = 0; i < n; i++) {
          parsed[i].age += 1;
          parsed[i].score += 0.5;
        }
        return n;
      });
    }
  }
}

// Expose global entrypoint for Chrome Browser / iOS JSC / Hermes
(globalThis as any).runTsBenchmarks = runTsBenchmarks;

// Auto-run when invoked directly under Node.js or Hermes CLI
if (typeof (globalThis as any).__BENCH_NO_AUTORUN__ === 'undefined') {
  if (typeof process !== 'undefined' && process && Array.isArray(process.argv)) {
    const args = process.argv.slice(2);
    const target = args[0] || 'mac-node-v8';
    const useWasm = target.includes('wasm');
    const sizes = args.length > 1 ? args.slice(1).map(Number) : [256, 20000, 200000];
    runTsBenchmarks(target, sizes, (line) => console.log(line), useWasm);
  } else if (typeof print === 'function' && typeof (globalThis as any).window === 'undefined') {
    const target = (globalThis as any).__BENCH_TARGET__ || 'static-hermes';
    const sizes = (globalThis as any).__BENCH_SIZES__ || [256, 20000];
    runTsBenchmarks(target, sizes, (line) => print(line), false);
  }
}
