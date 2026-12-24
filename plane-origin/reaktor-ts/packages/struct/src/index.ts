// @reaktor/struct — Rev 4 RKSTRUCT runtime, zero-copy StructBlock, and compile-time macro markers.
// Bit-compatible with Kotlin Core B (reaktor-struct) and C++26 Core A (reaktor_struct).

export interface Struct {
  readonly __reaktorStruct?: true;
}

export interface InternedStruct extends Struct {
  readonly __reaktorInterned?: true;
}

export interface TiledStruct extends Struct {
  readonly __reaktorTiled?: true;
}

export type i8 = number & { readonly __rkind?: "i8" };
export type i16 = number & { readonly __rkind?: "i16" };
export type i32 = number & { readonly __rkind?: "i32" };
export type i64 = bigint & { readonly __rkind?: "i64" };
export type u8 = number & { readonly __rkind?: "u8" };
export type u16 = number & { readonly __rkind?: "u16" };
export type u32 = number & { readonly __rkind?: "u32" };
export type u64 = bigint & { readonly __rkind?: "u64" };
export type f32 = number & { readonly __rkind?: "f32" };
export type f64 = number & { readonly __rkind?: "f64" };
export type Duration = bigint & { readonly __rkind?: "duration" };
export type Bytes = Uint8Array;
export interface Variant<Tag extends string = string> extends Struct {
  readonly $case?: Tag;
}

export const StructSpec = {
  MAGIC_BYTES: new Uint8Array([82, 75, 83, 84, 82, 85, 67, 84]), // RKSTRUCT
  SHAPE_DESC_MAGIC: new Uint8Array([82, 83, 68, 49]), // RSD1
  MAJOR_VERSION: 0,
  MINOR_VERSION: 1,
  ALIGN_UNIT: 8,
  STR_INLINE_MAX: 12,
  STR_PREFIX_BYTES: 8,
  ANY_STR_INLINE_MAX: 8,
  HDR_SIZE_BYTES: 64,
  HDR_OFF_MAGIC: 0,
  HDR_OFF_MAJOR: 8,
  HDR_OFF_MINOR: 10,
  HDR_OFF_FEATURES: 12,
  HDR_OFF_IMAGE_LENGTH: 16,
  HDR_OFF_ROOT_ANY: 24,
  HDR_OFF_SHAPE_COUNT: 40,
  HDR_OFF_SHAPE_TABLE_REF: 44,
  HDR_OFF_DIGEST: 48,
  SHAPE_SIZE_BYTES: 32,
  SHAPE_OFF_FINGERPRINT: 0,
  SHAPE_OFF_ROW_SIZE: 8,
  SHAPE_OFF_FIELD_COUNT: 12,
  SHAPE_OFF_OPTIONAL_COUNT: 14,
  SHAPE_OFF_PRESENCE_OFFSET: 16,
  SHAPE_OFF_FIELDS_REF: 20,
  SHAPE_OFF_NAME_REF: 24,
  SHAPE_OFF_NAME_LENGTH: 28,
  SHAPE_OFF_ALIGNMENT_POW2: 30,
  SHAPE_OFF_FLAGS: 31,
  FIELD_SIZE_BYTES: 16,
  FIELD_OFF_NAME_REF: 0,
  FIELD_OFF_NAME_LENGTH: 4,
  FIELD_OFF_KIND: 6,
  FIELD_OFF_ELEMENT_KIND: 7,
  FIELD_OFF_OFFSET: 8,
  FIELD_OFF_AUX: 12,
  FIELD_OFF_PRESENCE: 14,
  ARR_SIZE_BYTES: 8,
  ARR_OFF_LENGTH: 0,
  ARR_OFF_CAPACITY: 4,
  FEAT_CANONICAL_DIGEST: 1,
  FEAT_TILED_64: 2,
  FEAT_STRING_INTERN_POOL: 4,
  FEAT_RS_DELTA: 8,
  FEAT_KNOWN_MASK: 15,
  SFLAG_NO_HEAP_REFS: 1,
  SFLAG_TILED_LAYOUT: 2,
  SFLAG_UNION: 4,
  SFLAG_KNOWN_MASK: 7,
  MAX_SHAPES: 65535,
  MAX_OPTIONAL_FIELDS: 4096,
  MAX_IMAGE_BYTES: 64 * 1024 * 1024,
  MAX_DEPTH: 64,
} as const;

export const SlotKind = {
  NONE: 0,
  BOOL: 1,
  I8: 2,
  I16: 3,
  I32: 4,
  I64: 5,
  U8: 6,
  U16: 7,
  U32: 8,
  U64: 9,
  F32: 10,
  F64: 11,
  STR: 12,
  BYTES: 13,
  STRUCT: 14,
  REF: 15,
  ARRAY: 16,
  FIXED_ARRAY: 17,
  MAP: 18,
  ANY: 19,
  UNION: 20,
} as const;

export type SlotKindCode = (typeof SlotKind)[keyof typeof SlotKind];

export interface FieldDef {
  name: string;
  kind: number;
  elemKind: number;
  offset: number;
  aux: number;
  presence: number;
}

export interface ShapeDef {
  name: string;
  rowSize: number;
  alignment: number;
  flags: number;
  optionalCount: number;
  presenceOffset: number;
  fingerprint: bigint;
  fields: FieldDef[];
}

export interface StructCodec<T> {
  readonly schema: ShapeDef;
  readonly fingerprint: bigint;
  readonly features: number;
  registerShapes(builder: BlockBuilder): number;
  writeRow(builder: BlockBuilder, rowOff: number, value: T): void;
  readRow(image: Uint8Array, dv: DataView, rowOff: number, shapes: ShapeDef[]): T;
  encode(value: T): Uint8Array;
  decode(bytes: Uint8Array, offset?: number, length?: number): T;
  encodeList(items: readonly T[]): Uint8Array;
  decodeList(bytes: Uint8Array, offset?: number, length?: number): T[];
}

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

export function alignUp(v: number, a: number): number {
  return (v + (a - 1)) & ~(a - 1);
}

export function alignToPow2(a: number): number {
  let p = 0;
  while ((1 << p) < a && p < 6) p++;
  return p;
}

export function compareUnsignedUtf8(a: string, b: string): number {
  const lenA = a.length;
  const lenB = b.length;
  let ia = 0;
  let ib = 0;
  while (ia < lenA && ib < lenB) {
    const ca = a.charCodeAt(ia);
    const cb = b.charCodeAt(ib);
    if (ca === cb) {
      ia++;
      ib++;
      continue;
    }
    if (ca < 0xd800 && cb < 0xd800) {
      return ca - cb;
    }
    const cpa = a.codePointAt(ia)!;
    const cpb = b.codePointAt(ib)!;
    if (cpa !== cpb) return cpa - cpb;
    ia += cpa > 0xffff ? 2 : 1;
    ib += cpb > 0xffff ? 2 : 1;
  }
  return (lenA - ia) - (lenB - ib);
}

export function isScalarKind(kind: number): boolean {
  return kind >= 1 && kind <= 11;
}

export function slotSizeAlign(
  kind: number,
  elemKind: number,
  aux: number,
  shapes: readonly ShapeDef[],
): { size: number; align: number } {
  switch (kind) {
    case SlotKind.BOOL:
    case SlotKind.I8:
    case SlotKind.U8:
      return { size: 1, align: 1 };
    case SlotKind.I16:
    case SlotKind.U16:
      return { size: 2, align: 2 };
    case SlotKind.I32:
    case SlotKind.U32:
    case SlotKind.F32:
    case SlotKind.REF:
    case SlotKind.ARRAY:
    case SlotKind.MAP:
      return { size: 4, align: 4 };
    case SlotKind.I64:
    case SlotKind.U64:
    case SlotKind.F64:
      return { size: 8, align: 8 };
    case SlotKind.STR:
    case SlotKind.BYTES:
    case SlotKind.ANY:
      return { size: 16, align: 8 };
    case SlotKind.UNION:
      return { size: 8, align: 4 };
    case SlotKind.STRUCT: {
      const s = shapes[aux - 1];
      return { size: s.rowSize, align: s.alignment };
    }
    case SlotKind.FIXED_ARRAY: {
      const es = slotSizeAlign(elemKind, 0, 0, shapes);
      return { size: es.size * aux, align: es.align };
    }
    default:
      throw new Error(`Unsupported SlotKind ${kind}`);
  }
}

export function mapEntryLayout(
  valKind: number,
  valShapeId: number,
  shapes: readonly ShapeDef[],
): { valOff: number; entrySize: number; entryAlign: number } {
  const vsa = slotSizeAlign(valKind, 0, valShapeId, shapes);
  const valOff = alignUp(16, vsa.align);
  const entryAlign = Math.max(8, vsa.align);
  const entrySize = alignUp(valOff + vsa.size, entryAlign);
  return { valOff, entrySize, entryAlign };
}

export function finalizeLayout(shape: ShapeDef, allShapes: readonly ShapeDef[]): ShapeDef {
  if ((shape.flags & StructSpec.SFLAG_UNION) !== 0) {
    for (const f of shape.fields) f.offset = 0;
    shape.fields.sort((a, b) => compareUnsignedUtf8(a.name, b.name));
    shape.optionalCount = 0;
    shape.presenceOffset = 0;
    shape.alignment = 4;
    shape.rowSize = 8;
    shape.flags &= ~StructSpec.SFLAG_NO_HEAP_REFS;
    return shape;
  }
  let maxAlign = Math.max(1, shape.alignment || 1);
  let hasHeapRefs = false;
  let optCount = 0;

  const order = shape.fields.map((f, idx) => {
    const sa = slotSizeAlign(f.kind, f.elemKind, f.aux, allShapes);
    if (sa.align > maxAlign) maxAlign = sa.align;
    if (
      f.kind === SlotKind.STR ||
      f.kind === SlotKind.BYTES ||
      f.kind === SlotKind.REF ||
      f.kind === SlotKind.ARRAY ||
      f.kind === SlotKind.MAP ||
      f.kind === SlotKind.ANY ||
      f.kind === SlotKind.UNION
    ) {
      hasHeapRefs = true;
    } else if (f.kind === SlotKind.STRUCT && f.aux >= 1 && f.aux <= allShapes.length) {
      if ((allShapes[f.aux - 1].flags & StructSpec.SFLAG_NO_HEAP_REFS) === 0) {
        hasHeapRefs = true;
      }
    }
    if ((f.presence & 0x7fff) > 0) optCount++;
    return { idx, size: sa.size, align: sa.align };
  });

  order.sort((a, b) => (b.align !== a.align ? b.align - a.align : a.idx - b.idx));

  let cur = 0;
  for (const item of order) {
    cur = alignUp(cur, item.align);
    shape.fields[item.idx].offset = cur;
    cur += item.size;
  }

  shape.optionalCount = optCount;
  if (optCount > 0) {
    shape.presenceOffset = cur;
    cur += (optCount + 7) >>> 3;
  } else {
    shape.presenceOffset = 0;
  }

  shape.alignment = maxAlign;
  shape.rowSize = alignUp(Math.max(1, cur), maxAlign);
  shape.flags = !hasHeapRefs
    ? shape.flags | StructSpec.SFLAG_NO_HEAP_REFS
    : shape.flags & ~StructSpec.SFLAG_NO_HEAP_REFS;

  shape.fields.sort((a, b) => compareUnsignedUtf8(a.name, b.name));
  return shape;
}

// ---- Synchronous Pure-TS SHA-256 (works identically in Node, Workers, Browsers, Hermes, Deno) ----

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

const SHA256_W = new Uint32Array(64);
const SHA256_TAIL = new Uint8Array(128);
const SHA256_TAIL_DV = new DataView(SHA256_TAIL.buffer);
const ZERO_16 = new Uint8Array(16);

function sha256Chunks(chunks: ReadonlyArray<{ data: Uint8Array; off: number; len: number }>): Uint8Array {
  let h0 = 0x6a09e667, h1 = 0xbb67ae85, h2 = 0x3c6ef372, h3 = 0xa54ff53a;
  let h4 = 0x510e527f, h5 = 0x9b05688c, h6 = 0x1f83d9ab, h7 = 0x5be0cd19;

  const compress = (src: Uint8Array, off: number): void => {
    const w = SHA256_W;
    for (let i = 0; i < 16; i++) {
      const p = off + (i << 2);
      w[i] = ((src[p] << 24) | (src[p + 1] << 16) | (src[p + 2] << 8) | src[p + 3]) >>> 0;
    }
    for (let i = 16; i < 64; i++) {
      const w15 = w[i - 15];
      const w2 = w[i - 2];
      const s0 = ((w15 >>> 7) | (w15 << 25)) ^ ((w15 >>> 18) | (w15 << 14)) ^ (w15 >>> 3);
      const s1 = ((w2 >>> 17) | (w2 << 15)) ^ ((w2 >>> 19) | (w2 << 13)) ^ (w2 >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }
    let a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7;
    for (let i = 0; i < 64; i++) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const ch = (e & f) ^ (~e & g);
      const t1 = (h + S1 + ch + SHA256_K[i] + w[i]) >>> 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const t2 = (S0 + maj) >>> 0;
      h = g; g = f; f = e; e = (d + t1) >>> 0;
      d = c; c = b; b = a; a = (t1 + t2) >>> 0;
    }
    h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0;
    h4 = (h4 + e) >>> 0; h5 = (h5 + f) >>> 0; h6 = (h6 + g) >>> 0; h7 = (h7 + h) >>> 0;
  };

  let tailLen = 0;
  let totalBytes = 0;
  for (let c = 0; c < chunks.length; c++) {
    const { data, off, len } = chunks[c];
    totalBytes += len;
    let pos = off;
    const end = off + len;
    if (tailLen > 0) {
      const take = Math.min(64 - tailLen, end - pos);
      SHA256_TAIL.set(data.subarray(pos, pos + take), tailLen);
      tailLen += take;
      pos += take;
      if (tailLen === 64) {
        compress(SHA256_TAIL, 0);
        tailLen = 0;
      }
    }
    while (pos + 64 <= end) {
      compress(data, pos);
      pos += 64;
    }
    if (pos < end) {
      const rem = end - pos;
      SHA256_TAIL.set(data.subarray(pos, end), 0);
      tailLen = rem;
    }
  }

  SHA256_TAIL[tailLen++] = 0x80;
  const padBlocks = tailLen > 56 ? 128 : 64;
  SHA256_TAIL.fill(0, tailLen, padBlocks - 8);
  const hiBits = Math.floor(totalBytes / 0x20000000);
  const loBits = (totalBytes << 3) >>> 0;
  SHA256_TAIL_DV.setUint32(padBlocks - 8, hiBits >>> 0, false);
  SHA256_TAIL_DV.setUint32(padBlocks - 4, loBits, false);
  compress(SHA256_TAIL, 0);
  if (padBlocks === 128) compress(SHA256_TAIL, 64);

  const out = new Uint8Array(32);
  const odv = new DataView(out.buffer);
  odv.setUint32(0, h0, false); odv.setUint32(4, h1, false);
  odv.setUint32(8, h2, false); odv.setUint32(12, h3, false);
  odv.setUint32(16, h4, false); odv.setUint32(20, h5, false);
  odv.setUint32(24, h6, false); odv.setUint32(28, h7, false);
  return out;
}

export function sha256(data: Uint8Array, len: number = data.length): Uint8Array {
  return sha256Chunks([{ data, off: 0, len }]);
}

export function blockDigest128(image: Uint8Array, imgLen: number = image.length): Uint8Array {
  if (imgLen >= StructSpec.HDR_SIZE_BYTES) {
    const chunks: Array<{ data: Uint8Array; off: number; len: number }> = [
      { data: image, off: 0, len: StructSpec.HDR_OFF_DIGEST },
      { data: ZERO_16, off: 0, len: 16 },
    ];
    if (imgLen > StructSpec.HDR_SIZE_BYTES) {
      chunks.push({ data: image, off: StructSpec.HDR_SIZE_BYTES, len: imgLen - StructSpec.HDR_SIZE_BYTES });
    }
    return sha256Chunks(chunks).subarray(0, 16);
  }
  return sha256(image, imgLen).subarray(0, 16);
}

/**
 * Minimum payload size (bytes) at which WebCrypto `crypto.subtle.digest` beats synchronous pure-TS
 * SHA-256 (calibrated on V8/BoringSSL: pure-TS takes ~2 us at 64 B vs ~11 us WebCrypto IPC).
 */
const WEBCRYPTO_SHA256_THRESHOLD = 1024;

/**
 * Hardware-accelerated async SHA-256 via WebCrypto `crypto.subtle.digest` (Chrome BoringSSL / Workers / Node 22)
 * for payloads >= 1 KB, using zero-overhead synchronous pure-TS SHA-256 for small payloads (< 1 KB)
 * or runtimes without `crypto.subtle` (e.g. headless Hermes).
 */
export async function sha256Async(data: Uint8Array, len: number = data.length): Promise<Uint8Array> {
  const subtle = globalThis.crypto?.subtle;
  if (subtle && len >= WEBCRYPTO_SHA256_THRESHOLD) {
    const slice = data.byteOffset === 0 && len === data.byteLength && data.buffer instanceof ArrayBuffer
      ? data
      : data.slice(0, len);
    const digest = await subtle.digest("SHA-256", slice as BufferSource);
    return new Uint8Array(digest);
  }
  return sha256(data, len);
}

export async function blockDigest128Async(image: Uint8Array, imgLen: number = image.length): Promise<Uint8Array> {
  const subtle = globalThis.crypto?.subtle;
  if (subtle && imgLen >= WEBCRYPTO_SHA256_THRESHOLD) {
    const digestAlreadyZero = imgLen < StructSpec.HDR_SIZE_BYTES ||
      bytesAllZero(image, StructSpec.HDR_OFF_DIGEST, 16);
    if (digestAlreadyZero && image.byteOffset === 0 && imgLen === image.byteLength && image.buffer instanceof ArrayBuffer) {
      const digest = await subtle.digest("SHA-256", image as BufferSource);
      return new Uint8Array(digest, 0, 16);
    }
    const tmp = new Uint8Array(imgLen);
    tmp.set(image.subarray(0, imgLen), 0);
    if (imgLen >= StructSpec.HDR_SIZE_BYTES) {
      tmp.fill(0, StructSpec.HDR_OFF_DIGEST, StructSpec.HDR_OFF_DIGEST + 16);
    }
    const digest = await subtle.digest("SHA-256", tmp);
    return new Uint8Array(digest, 0, 16);
  }
  return blockDigest128(image, imgLen);
}

export async function verifyBlockAsync(bytes: Uint8Array): Promise<{ ok: boolean; error?: string }> {
  const structural = verifyBlock(bytes, false);
  if (!structural.ok) return structural;
  const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const features = dv.getUint32(StructSpec.HDR_OFF_FEATURES, true);
  if ((features & StructSpec.FEAT_CANONICAL_DIGEST) !== 0) {
    const imgLen = Number(dv.getBigUint64(StructSpec.HDR_OFF_IMAGE_LENGTH, true));
    const expected = await blockDigest128Async(bytes, imgLen);
    for (let i = 0; i < 16; i++) {
      if (bytes[StructSpec.HDR_OFF_DIGEST + i] !== expected[i]) {
        return { ok: false, error: "ERR_DIGEST_MISMATCH" };
      }
    }
  }
  return { ok: true };
}

export function encodeCanonicalDescription(shapes: readonly ShapeDef[], rootShapeId: number): Uint8Array {
  const idToNum = new Map<number, number>();
  const order: number[] = [];
  const assign = (sid: number): number => {
    const existing = idToNum.get(sid);
    if (existing !== undefined) return existing;
    const num = order.length + 1;
    idToNum.set(sid, num);
    order.push(sid);
    return num;
  };

  assign(rootShapeId);
  for (let i = 0; i < order.length; i++) {
    const s = shapes[order[i] - 1];
    for (const f of s.fields) {
      const usesShape =
        f.kind === SlotKind.STRUCT ||
        f.kind === SlotKind.REF ||
        f.kind === SlotKind.UNION ||
        ((f.kind === SlotKind.ARRAY || f.kind === SlotKind.MAP) &&
          (f.elemKind === SlotKind.STRUCT || f.elemKind === SlotKind.REF || f.elemKind === SlotKind.UNION));
      if (usesShape && f.aux >= 1 && f.aux <= shapes.length) assign(f.aux);
    }
  }

  const chunks: number[] = [];
  const pushU8 = (v: number) => chunks.push(v & 0xff);
  const pushU16 = (v: number) => { chunks.push(v & 0xff, (v >>> 8) & 0xff); };
  const pushU32 = (v: number) => {
    chunks.push(v & 0xff, (v >>> 8) & 0xff, (v >>> 16) & 0xff, (v >>> 24) & 0xff);
  };

  for (const b of StructSpec.SHAPE_DESC_MAGIC) pushU8(b);
  pushU16(order.length);
  for (const sid of order) {
    const s = shapes[sid - 1];
    const nb = textEncoder.encode(s.name);
    pushU16(nb.length);
    for (const b of nb) pushU8(b);
    pushU32(s.rowSize);
    pushU8(alignToPow2(s.alignment));
    pushU8(s.flags);
    pushU16(s.optionalCount);
    pushU32(s.presenceOffset);
    pushU16(s.fields.length);
    for (const f of s.fields) {
      const fnb = textEncoder.encode(f.name);
      pushU16(fnb.length);
      for (const b of fnb) pushU8(b);
      pushU8(f.kind);
      pushU8(f.elemKind);
      pushU32(f.offset);
      const usesShape =
        f.kind === SlotKind.STRUCT ||
        f.kind === SlotKind.REF ||
        f.kind === SlotKind.UNION ||
        ((f.kind === SlotKind.ARRAY || f.kind === SlotKind.MAP) &&
          (f.elemKind === SlotKind.STRUCT || f.elemKind === SlotKind.REF || f.elemKind === SlotKind.UNION));
      pushU16(usesShape ? (idToNum.get(f.aux) ?? f.aux) : f.aux);
      pushU16(f.presence);
    }
  }
  return new Uint8Array(chunks);
}

export function computeShapeFingerprint(shapes: readonly ShapeDef[], rootShapeId: number): bigint {
  const desc = encodeCanonicalDescription(shapes, rootShapeId);
  const h = sha256(desc, desc.length);
  const dv = new DataView(h.buffer, h.byteOffset, h.byteLength);
  return dv.getBigUint64(0, true);
}

export function readStr16(image: Uint8Array, dv: DataView, slotOff: number): string {
  const n = dv.getUint32(slotOff, true);
  if (n === 0) return "";
  const at = n <= StructSpec.STR_INLINE_MAX ? slotOff + 4 : dv.getUint32(slotOff + 12, true) * 8;
  // Fast inline ASCII path avoids crossing into native TextDecoder for short keys/tags (<= 24 bytes).
  if (n <= 24) {
    let acc = 0;
    for (let i = 0; i < n; i++) acc |= image[at + i];
    if (acc < 0x80) {
      let s = "";
      for (let i = 0; i < n; i++) s += String.fromCharCode(image[at + i]);
      return s;
    }
  }
  return textDecoder.decode(image.subarray(at, at + n));
}

export function readBytes16(image: Uint8Array, dv: DataView, slotOff: number): Uint8Array {
  const n = dv.getUint32(slotOff, true);
  if (n <= StructSpec.STR_INLINE_MAX) {
    return image.slice(slotOff + 4, slotOff + 4 + n);
  }
  const at = dv.getUint32(slotOff + 12, true) * 8;
  return image.slice(at, at + n);
}

export class BlockBuilder {
  private buf: Uint8Array;
  private dv: DataView;
  private cursor: number = StructSpec.HDR_SIZE_BYTES;
  private shapesWritten = false;
  readonly shapes: ShapeDef[] = [];
  readonly features: number;
  private internPool = new Map<string, { len: number; prefix: Uint8Array; ref: number }>();

  constructor(features: number = StructSpec.FEAT_CANONICAL_DIGEST, initialCap = 1024) {
    this.features = features;
    this.buf = new Uint8Array(Math.max(initialCap, StructSpec.HDR_SIZE_BYTES));
    this.dv = new DataView(this.buf.buffer);
    this.buf.set(StructSpec.MAGIC_BYTES, StructSpec.HDR_OFF_MAGIC);
    this.dv.setUint16(StructSpec.HDR_OFF_MAJOR, StructSpec.MAJOR_VERSION, true);
    this.dv.setUint16(StructSpec.HDR_OFF_MINOR, StructSpec.MINOR_VERSION, true);
    this.dv.setUint32(StructSpec.HDR_OFF_FEATURES, features, true);
  }

  private ensureCapacity(needed: number): void {
    if (needed <= this.buf.length) return;
    let cap = this.buf.length;
    while (cap < needed) cap *= 2;
    const next = new Uint8Array(cap);
    next.set(this.buf, 0);
    this.buf = next;
    this.dv = new DataView(this.buf.buffer);
  }

  addShape(shape: ShapeDef): number {
    this.shapes.push(shape);
    return this.shapes.length;
  }

  addFinalizedShape(name: string, fields: FieldDef[]): number {
    const s: ShapeDef = {
      name,
      rowSize: 0,
      alignment: 1,
      flags: 0,
      optionalCount: 0,
      presenceOffset: 0,
      fingerprint: 0n,
      fields: fields.map((f) => ({ ...f })),
    };
    finalizeLayout(s, this.shapes);
    return this.addShape(s);
  }

  allocHeap(size: number, align = 8): number {
    const a = Math.max(8, align);
    const off = alignUp(this.cursor, a);
    const end = alignUp(off + size, 8);
    this.ensureCapacity(end);
    this.buf.fill(0, this.cursor, end);
    this.cursor = end;
    return off;
  }

  private allocHeapForCopy(size: number, align = 8): number {
    const a = Math.max(8, align);
    const off = alignUp(this.cursor, a);
    const payloadEnd = off + size;
    const end = alignUp(payloadEnd, 8);
    this.ensureCapacity(end);
    if (off > this.cursor) this.buf.fill(0, this.cursor, off);
    if (end > payloadEnd) this.buf.fill(0, payloadEnd, end);
    this.cursor = end;
    return off;
  }

  writeShapeTable(): void {
    if (this.shapesWritten) return;
    this.shapesWritten = true;
    const sc = this.shapes.length;
    this.dv.setUint32(StructSpec.HDR_OFF_SHAPE_COUNT, sc, true);
    if (sc === 0) {
      this.dv.setUint32(StructSpec.HDR_OFF_SHAPE_TABLE_REF, 0, true);
      return;
    }

    for (let sid = 1; sid <= sc; sid++) {
      this.shapes[sid - 1].fingerprint = computeShapeFingerprint(this.shapes, sid);
    }

    const tableOff = this.allocHeap(sc * StructSpec.SHAPE_SIZE_BYTES, 8);
    this.dv.setUint32(StructSpec.HDR_OFF_SHAPE_TABLE_REF, tableOff >>> 3, true);

    for (let i = 0; i < sc; i++) {
      const s = this.shapes[i];
      const nb = textEncoder.encode(s.name);
      let nameRef = 0;
      if (nb.length > 0) {
        const noff = this.allocHeap(nb.length, 8);
        this.buf.set(nb, noff);
        nameRef = noff >>> 3;
      }

      let fieldsRef = 0;
      if (s.fields.length > 0) {
        const foff = this.allocHeap(s.fields.length * StructSpec.FIELD_SIZE_BYTES, 8);
        fieldsRef = foff >>> 3;
        for (let j = 0; j < s.fields.length; j++) {
          const f = s.fields[j];
          const fnb = textEncoder.encode(f.name);
          const fnoff = this.allocHeap(fnb.length, 8);
          this.buf.set(fnb, fnoff);
          const fe = foff + j * StructSpec.FIELD_SIZE_BYTES;
          this.dv.setUint32(fe + StructSpec.FIELD_OFF_NAME_REF, fnoff >>> 3, true);
          this.dv.setUint16(fe + StructSpec.FIELD_OFF_NAME_LENGTH, fnb.length, true);
          this.buf[fe + StructSpec.FIELD_OFF_KIND] = f.kind;
          this.buf[fe + StructSpec.FIELD_OFF_ELEMENT_KIND] = f.elemKind;
          this.dv.setUint32(fe + StructSpec.FIELD_OFF_OFFSET, f.offset, true);
          this.dv.setUint16(fe + StructSpec.FIELD_OFF_AUX, f.aux, true);
          this.dv.setUint16(fe + StructSpec.FIELD_OFF_PRESENCE, f.presence, true);
        }
      }

      const sh = tableOff + i * StructSpec.SHAPE_SIZE_BYTES;
      this.dv.setBigUint64(sh + StructSpec.SHAPE_OFF_FINGERPRINT, s.fingerprint, true);
      this.dv.setUint32(sh + StructSpec.SHAPE_OFF_ROW_SIZE, s.rowSize, true);
      this.dv.setUint16(sh + StructSpec.SHAPE_OFF_FIELD_COUNT, s.fields.length, true);
      this.dv.setUint16(sh + StructSpec.SHAPE_OFF_OPTIONAL_COUNT, s.optionalCount, true);
      this.dv.setUint32(sh + StructSpec.SHAPE_OFF_PRESENCE_OFFSET, s.presenceOffset, true);
      this.dv.setUint32(sh + StructSpec.SHAPE_OFF_FIELDS_REF, fieldsRef, true);
      this.dv.setUint32(sh + StructSpec.SHAPE_OFF_NAME_REF, nameRef, true);
      this.dv.setUint16(sh + StructSpec.SHAPE_OFF_NAME_LENGTH, nb.length, true);
      this.buf[sh + StructSpec.SHAPE_OFF_ALIGNMENT_POW2] = alignToPow2(s.alignment);
      this.buf[sh + StructSpec.SHAPE_OFF_FLAGS] = s.flags;
    }
  }

  writeStr16(slotOff: number, value: string): void {
    const strLen = value.length;
    this.ensureCapacity(slotOff + 16);
    if (strLen === 0) {
      this.buf.fill(0, slotOff, slotOff + 16);
      return;
    }

    // 1. Check intern pool BEFORE allocating or UTF-8 encoding!
    const useIntern = (this.features & StructSpec.FEAT_STRING_INTERN_POOL) !== 0;
    if (useIntern) {
      const cached = this.internPool.get(value);
      if (cached) {
        this.dv.setUint32(slotOff, cached.len, true);
        this.buf.set(cached.prefix, slotOff + 4);
        this.dv.setUint32(slotOff + 12, cached.ref, true);
        return;
      }
    }

    // 2. Fast zero-allocation ASCII path (covers 95%+ of identifiers, IDs, URLs, and tags).
    let ascii = true;
    for (let i = 0; i < strLen; i++) {
      if (value.charCodeAt(i) >= 0x80) {
        ascii = false;
        break;
      }
    }
    if (ascii) {
      this.dv.setUint32(slotOff, strLen, true);
      if (strLen <= StructSpec.STR_INLINE_MAX) {
        for (let i = 0; i < strLen; i++) this.buf[slotOff + 4 + i] = value.charCodeAt(i);
        if (strLen < StructSpec.STR_INLINE_MAX) {
          this.buf.fill(0, slotOff + 4 + strLen, slotOff + 16);
        }
        return;
      }
      const at = this.allocHeapForCopy(strLen, 8);
      for (let i = 0; i < strLen; i++) this.buf[at + i] = value.charCodeAt(i);
      const ref = at >>> 3;
      for (let i = 0; i < StructSpec.STR_PREFIX_BYTES; i++) this.buf[slotOff + 4 + i] = this.buf[at + i];
      this.dv.setUint32(slotOff + 12, ref, true);
      if (useIntern) {
        this.internPool.set(value, {
          len: strLen,
          prefix: this.buf.slice(at, at + StructSpec.STR_PREFIX_BYTES),
          ref,
        });
      }
      return;
    }

    // 3. Non-ASCII UTF-8 path.
    const bytes = textEncoder.encode(value);
    const n = bytes.length;
    this.dv.setUint32(slotOff, n, true);
    if (n <= StructSpec.STR_INLINE_MAX) {
      this.buf.set(bytes, slotOff + 4);
      if (n < StructSpec.STR_INLINE_MAX) {
        this.buf.fill(0, slotOff + 4 + n, slotOff + 16);
      }
      return;
    }
    const at = this.allocHeapForCopy(n, 8);
    this.buf.set(bytes, at);
    const prefix = bytes.subarray(0, StructSpec.STR_PREFIX_BYTES);
    const ref = at >>> 3;
    this.buf.set(prefix, slotOff + 4);
    this.dv.setUint32(slotOff + 12, ref, true);
    if (useIntern) {
      this.internPool.set(value, { len: n, prefix: new Uint8Array(prefix), ref });
    }
  }

  writeBytes16(slotOff: number, bytes: Uint8Array): void {
    const n = bytes.length;
    this.ensureCapacity(slotOff + 16);
    this.dv.setUint32(slotOff, n, true);
    if (n <= StructSpec.STR_INLINE_MAX) {
      if (n > 0) this.buf.set(bytes, slotOff + 4);
      if (n < StructSpec.STR_INLINE_MAX) {
        this.buf.fill(0, slotOff + 4 + n, slotOff + 16);
      }
      return;
    }
    const at = this.allocHeapForCopy(n, 8);
    this.buf.set(bytes, at);
    this.buf.set(bytes.subarray(0, StructSpec.STR_PREFIX_BYTES), slotOff + 4);
    this.dv.setUint32(slotOff + 12, at >>> 3, true);
  }

  allocArray(length: number, elemSize: number, elemAlign: number, capacity: number = length): [number, number] {
    const cap = Math.max(length, capacity);
    const ea = Math.max(8, elemAlign);
    const elem0 = alignUp(this.cursor + StructSpec.ARR_SIZE_BYTES, ea);
    const hdr = elem0 - StructSpec.ARR_SIZE_BYTES;
    const end = alignUp(elem0 + cap * elemSize, 8);
    this.ensureCapacity(end);
    this.buf.fill(0, this.cursor, end);
    this.dv.setUint32(hdr + StructSpec.ARR_OFF_LENGTH, length, true);
    this.dv.setUint32(hdr + StructSpec.ARR_OFF_CAPACITY, cap, true);
    this.cursor = end;
    return [elem0, elem0 >>> 3];
  }

  setPresenceBit(rowOff: number, presenceOffset: number, bitIndex: number): void {
    const pOff = rowOff + presenceOffset + (bitIndex >>> 3);
    this.buf[pOff] |= 1 << (bitIndex & 7);
  }

  putBool(off: number, v: boolean): void { this.buf[off] = v ? 1 : 0; }
  putI8(off: number, v: number): void { this.dv.setInt8(off, v); }
  putU8(off: number, v: number): void { this.buf[off] = v & 0xff; }
  putI16(off: number, v: number): void { this.dv.setInt16(off, v, true); }
  putU16(off: number, v: number): void { this.dv.setUint16(off, v, true); }
  putI32(off: number, v: number): void { this.dv.setInt32(off, v, true); }
  putU32(off: number, v: number): void { this.dv.setUint32(off, v, true); }
  putI64(off: number, v: bigint): void { this.dv.setBigInt64(off, BigInt(v), true); }
  putU64(off: number, v: bigint): void { this.dv.setBigUint64(off, BigInt(v), true); }
  putF32(off: number, v: number): void { this.dv.setFloat32(off, v, true); }
  putF64(off: number, v: number): void { this.dv.setFloat64(off, v, true); }

  setRootRef(shapeId: number, rowRef: number): void {
    const r = StructSpec.HDR_OFF_ROOT_ANY;
    this.buf.fill(0, r, r + 16);
    this.buf[r] = SlotKind.REF;
    this.dv.setUint16(r + 2, shapeId, true);
    this.dv.setUint32(r + 8, rowRef, true);
  }

  setRootUnion(unionShapeId: number, tag: number, rowRef: number): void {
    const r = StructSpec.HDR_OFF_ROOT_ANY;
    this.buf.fill(0, r, r + 16);
    this.buf[r] = SlotKind.UNION;
    this.dv.setUint16(r + 2, unionShapeId, true);
    this.dv.setUint32(r + 8, tag, true);
    this.dv.setUint32(r + 12, rowRef, true);
  }

  writeUnionSlot(slotOff: number, tag: number, rowRef: number): void {
    this.ensureCapacity(slotOff + 8);
    this.dv.setUint32(slotOff, tag, true);
    this.dv.setUint32(slotOff + 4, rowRef, true);
  }

  reserveShape(name: string, flags = 0): number {
    this.shapes.push({
      name,
      rowSize: 0,
      alignment: 1,
      flags,
      optionalCount: 0,
      presenceOffset: 0,
      fingerprint: 0n,
      fields: [],
    });
    return this.shapes.length;
  }

  finalizeReservedShape(shapeId: number, fields: FieldDef[]): void {
    const s = this.shapes[shapeId - 1];
    s.fields = fields;
    finalizeLayout(s, this.shapes);
  }

  copyAnyFrom(srcImg: Uint8Array, srcAnyOff: number, srcShapes: readonly ShapeDef[], dstAnyOff: number): void {
    const srcDv = new DataView(srcImg.buffer, srcImg.byteOffset, srcImg.byteLength);
    const sidMap = new Int32Array(srcShapes.length + 1);
    for (let i = 0; i < srcShapes.length; i++) {
      sidMap[i + 1] = this.reserveShape(srcShapes[i].name, srcShapes[i].flags);
    }
    for (let i = 0; i < srcShapes.length; i++) {
      const s = srcShapes[i];
      const ds = this.shapes[sidMap[i + 1] - 1];
      ds.rowSize = s.rowSize;
      ds.alignment = s.alignment;
      ds.flags = s.flags;
      ds.optionalCount = s.optionalCount;
      ds.presenceOffset = s.presenceOffset;
      ds.fields = s.fields.map((f) => {
        const usesShape =
          f.kind === SlotKind.STRUCT || f.kind === SlotKind.REF || f.kind === SlotKind.UNION ||
          ((f.kind === SlotKind.ARRAY || f.kind === SlotKind.MAP) &&
            (f.elemKind === SlotKind.STRUCT || f.elemKind === SlotKind.REF || f.elemKind === SlotKind.UNION));
        return { ...f, aux: usesShape && f.aux >= 1 && f.aux <= srcShapes.length ? sidMap[f.aux] : f.aux };
      });
    }
    this.copyAnySlotImpl(srcImg, srcDv, srcAnyOff, srcShapes, sidMap, dstAnyOff);
  }

  private copyAnySlotImpl(
    src: Uint8Array, srcDv: DataView, srcAnyOff: number,
    srcShapes: readonly ShapeDef[], sidMap: Int32Array, dstAnyOff: number,
  ): void {
    this.ensureCapacity(dstAnyOff + 16);
    this.buf.fill(0, dstAnyOff, dstAnyOff + 16);
    const k = src[srcAnyOff];
    const ek = src[srcAnyOff + 1];
    const srcSid = srcDv.getUint16(srcAnyOff + 2, true);
    const alen = srcDv.getUint32(srcAnyOff + 4, true);
    if (k === SlotKind.NONE) return;
    if (isScalarKind(k)) {
      this.buf.set(src.subarray(srcAnyOff, srcAnyOff + 16), dstAnyOff);
      return;
    }
    if (k === SlotKind.STR || k === SlotKind.BYTES) {
      this.buf[dstAnyOff] = k;
      this.dv.setUint32(dstAnyOff + 4, alen, true);
      if (alen <= StructSpec.ANY_STR_INLINE_MAX) {
        if (alen > 0) this.buf.set(src.subarray(srcAnyOff + 8, srcAnyOff + 8 + alen), dstAnyOff + 8);
      } else {
        const sat = srcDv.getUint32(srcAnyOff + 12, true) * 8;
        const dat = this.allocHeap(alen, 8);
        this.buf.set(src.subarray(sat, sat + alen), dat);
        this.buf.set(src.subarray(sat, sat + 4), dstAnyOff + 8);
        this.dv.setUint32(dstAnyOff + 12, dat >>> 3, true);
      }
      return;
    }
    if (k === SlotKind.REF) {
      const dsid = sidMap[srcSid];
      const srow = srcDv.getUint32(srcAnyOff + 8, true) * 8;
      const s = srcShapes[srcSid - 1];
      const drow = this.allocHeap(s.rowSize, s.alignment);
      this.copyRowImpl(src, srcDv, srow, srcSid, srcShapes, sidMap, drow);
      this.buf[dstAnyOff] = SlotKind.REF;
      this.dv.setUint16(dstAnyOff + 2, dsid, true);
      this.dv.setUint32(dstAnyOff + 8, drow >>> 3, true);
      return;
    }
    if (k === SlotKind.UNION) {
      const dsid = sidMap[srcSid];
      const tag = srcDv.getUint32(srcAnyOff + 8, true);
      const svarSid = srcShapes[srcSid - 1].fields[tag - 1].aux;
      const srow = srcDv.getUint32(srcAnyOff + 12, true) * 8;
      const vs = srcShapes[svarSid - 1];
      const drow = this.allocHeap(vs.rowSize, vs.alignment);
      this.copyRowImpl(src, srcDv, srow, svarSid, srcShapes, sidMap, drow);
      this.buf[dstAnyOff] = SlotKind.UNION;
      this.dv.setUint16(dstAnyOff + 2, dsid, true);
      this.dv.setUint32(dstAnyOff + 8, tag, true);
      this.dv.setUint32(dstAnyOff + 12, drow >>> 3, true);
      return;
    }
    if (k === SlotKind.ARRAY || k === SlotKind.MAP) {
      const dsid = srcSid >= 1 && srcSid <= srcShapes.length ? sidMap[srcSid] : 0;
      const sref = srcDv.getUint32(srcAnyOff + 8, true) * 8;
      const dref = k === SlotKind.ARRAY
        ? this.copyArrayImpl(src, srcDv, sref, ek, srcSid, srcShapes, sidMap)
        : this.copyMapImpl(src, srcDv, sref, ek, srcSid, srcShapes, sidMap);
      this.buf[dstAnyOff] = k;
      this.buf[dstAnyOff + 1] = ek;
      this.dv.setUint16(dstAnyOff + 2, dsid, true);
      this.dv.setUint32(dstAnyOff + 8, dref, true);
    }
  }

  private copyRowImpl(
    src: Uint8Array, srcDv: DataView, srcRowOff: number, srcSid: number,
    srcShapes: readonly ShapeDef[], sidMap: Int32Array, dstRowOff: number,
  ): void {
    const s = srcShapes[srcSid - 1];
    if (s.optionalCount > 0) {
      const pb = (s.optionalCount + 7) >>> 3;
      this.buf.set(src.subarray(srcRowOff + s.presenceOffset, srcRowOff + s.presenceOffset + pb), dstRowOff + s.presenceOffset);
    }
    for (const f of s.fields) {
      const opt1 = f.presence & 0x7fff;
      if (opt1 > 0 && !isFieldPresent(src, srcRowOff, s.presenceOffset, opt1 - 1)) continue;
      this.copySlotImpl(src, srcDv, srcRowOff + f.offset, f.kind, f.elemKind, f.aux, srcShapes, sidMap, dstRowOff + f.offset);
    }
  }

  private copySlotImpl(
    src: Uint8Array, srcDv: DataView, srcOff: number, kind: number, elemKind: number, srcAux: number,
    srcShapes: readonly ShapeDef[], sidMap: Int32Array, dstOff: number,
  ): void {
    if (isScalarKind(kind)) {
      const sa = slotSizeAlign(kind, 0, 0, srcShapes);
      this.buf.set(src.subarray(srcOff, srcOff + sa.size), dstOff);
    } else if (kind === SlotKind.FIXED_ARRAY) {
      const sa = slotSizeAlign(kind, elemKind, srcAux, srcShapes);
      this.buf.set(src.subarray(srcOff, srcOff + sa.size), dstOff);
    } else if (kind === SlotKind.STR) {
      this.writeStr16(dstOff, readStr16(src, srcDv, srcOff));
    } else if (kind === SlotKind.BYTES) {
      this.writeBytes16(dstOff, readBytes16(src, srcDv, srcOff));
    } else if (kind === SlotKind.STRUCT) {
      this.copyRowImpl(src, srcDv, srcOff, srcAux, srcShapes, sidMap, dstOff);
    } else if (kind === SlotKind.REF) {
      const sref = srcDv.getUint32(srcOff, true);
      if (sref !== 0) {
        const s = srcShapes[srcAux - 1];
        const drow = this.allocHeap(s.rowSize, s.alignment);
        this.copyRowImpl(src, srcDv, sref * 8, srcAux, srcShapes, sidMap, drow);
        this.dv.setUint32(dstOff, drow >>> 3, true);
      }
    } else if (kind === SlotKind.UNION) {
      const tag = srcDv.getUint32(srcOff, true);
      const sref = srcDv.getUint32(srcOff + 4, true);
      if (tag > 0 && sref !== 0) {
        const svarSid = srcShapes[srcAux - 1].fields[tag - 1].aux;
        const vs = srcShapes[svarSid - 1];
        const drow = this.allocHeap(vs.rowSize, vs.alignment);
        this.copyRowImpl(src, srcDv, sref * 8, svarSid, srcShapes, sidMap, drow);
        this.writeUnionSlot(dstOff, tag, drow >>> 3);
      }
    } else if (kind === SlotKind.ARRAY) {
      const sref = srcDv.getUint32(srcOff, true);
      if (sref !== 0) this.dv.setUint32(dstOff, this.copyArrayImpl(src, srcDv, sref * 8, elemKind, srcAux, srcShapes, sidMap), true);
    } else if (kind === SlotKind.MAP) {
      const sref = srcDv.getUint32(srcOff, true);
      if (sref !== 0) this.dv.setUint32(dstOff, this.copyMapImpl(src, srcDv, sref * 8, elemKind, srcAux, srcShapes, sidMap), true);
    } else if (kind === SlotKind.ANY) {
      this.copyAnySlotImpl(src, srcDv, srcOff, srcShapes, sidMap, dstOff);
    }
  }

  private copyArrayImpl(
    src: Uint8Array, srcDv: DataView, srcElem0: number, elemKind: number, srcSid: number,
    srcShapes: readonly ShapeDef[], sidMap: Int32Array,
  ): number {
    const len = srcDv.getUint32(srcElem0 - StructSpec.ARR_SIZE_BYTES, true);
    const sa = slotSizeAlign(elemKind, 0, srcSid, srcShapes);
    const [dstElem0, dstRef] = this.allocArray(len, sa.size, sa.align, len);
    for (let i = 0; i < len; i++) {
      this.copySlotImpl(src, srcDv, srcElem0 + i * sa.size, elemKind, 0, srcSid, srcShapes, sidMap, dstElem0 + i * sa.size);
    }
    return dstRef;
  }

  private copyMapImpl(
    src: Uint8Array, srcDv: DataView, srcElem0: number, valKind: number, srcSid: number,
    srcShapes: readonly ShapeDef[], sidMap: Int32Array,
  ): number {
    const len = srcDv.getUint32(srcElem0 - StructSpec.ARR_SIZE_BYTES, true);
    const ml = mapEntryLayout(valKind, srcSid, srcShapes);
    const [dstElem0, dstRef] = this.allocArray(len, ml.entrySize, ml.entryAlign, len);
    for (let i = 0; i < len; i++) {
      const soff = srcElem0 + i * ml.entrySize;
      const doff = dstElem0 + i * ml.entrySize;
      this.writeStr16(doff, readStr16(src, srcDv, soff));
      this.copySlotImpl(src, srcDv, soff + ml.valOff, valKind, 0, srcSid, srcShapes, sidMap, doff + ml.valOff);
    }
    return dstRef;
  }

  getRawUint32(off: number): number { return this.dv.getUint32(off, true); }

  setRootArray(elemKind: number, shapeId: number, arrayRef: number): void {
    const r = StructSpec.HDR_OFF_ROOT_ANY;
    this.buf.fill(0, r, r + 16);
    this.buf[r] = SlotKind.ARRAY;
    this.buf[r + 1] = elemKind;
    this.dv.setUint16(r + 2, shapeId, true);
    this.dv.setUint32(r + 8, arrayRef, true);
  }

  finish(): Uint8Array {
    if (!this.shapesWritten) this.writeShapeTable();
    const finalLen = alignUp(this.cursor, 8);
    this.ensureCapacity(finalLen);
    if (finalLen > this.cursor) {
      this.buf.fill(0, this.cursor, finalLen);
      this.cursor = finalLen;
    }
    this.dv.setBigUint64(StructSpec.HDR_OFF_IMAGE_LENGTH, BigInt(finalLen), true);
    if ((this.features & StructSpec.FEAT_CANONICAL_DIGEST) !== 0) {
      const d128 = blockDigest128(this.buf, finalLen);
      this.buf.set(d128, StructSpec.HDR_OFF_DIGEST);
    } else {
      this.buf.fill(0, StructSpec.HDR_OFF_DIGEST, StructSpec.HDR_OFF_DIGEST + 16);
    }
    return this.buf.slice(0, finalLen);
  }

  /**
   * Hardware-accelerated async finalization using WebCrypto `crypto.subtle.digest` for blocks >= 1 KB
   * (zero extra full-buffer copy because the digest slot is zeroed before hashing).
   */
  async finishAsync(): Promise<Uint8Array> {
    if (!this.shapesWritten) this.writeShapeTable();
    const finalLen = alignUp(this.cursor, 8);
    this.ensureCapacity(finalLen);
    if (finalLen > this.cursor) {
      this.buf.fill(0, this.cursor, finalLen);
      this.cursor = finalLen;
    }
    this.dv.setBigUint64(StructSpec.HDR_OFF_IMAGE_LENGTH, BigInt(finalLen), true);
    this.buf.fill(0, StructSpec.HDR_OFF_DIGEST, StructSpec.HDR_OFF_DIGEST + 16);
    const out = this.buf.slice(0, finalLen);
    if ((this.features & StructSpec.FEAT_CANONICAL_DIGEST) !== 0) {
      const d128 = await blockDigest128Async(out, finalLen);
      out.set(d128, StructSpec.HDR_OFF_DIGEST);
    }
    return out;
  }
}

const strictUtf8Decoder = new TextDecoder("utf-8", { fatal: true });

function bytesAllZero(bytes: Uint8Array, off: number, len: number): boolean {
  let acc = 0;
  const end = off + len;
  for (let i = off; i < end; i++) {
    acc |= bytes[i];
  }
  return acc === 0;
}

function isValidUtf8Fast(bytes: Uint8Array, off: number, len: number): boolean {
  let acc = 0;
  const end = off + len;
  for (let i = off; i < end; i++) {
    acc |= bytes[i];
  }
  if (acc < 0x80) return true;
  try {
    strictUtf8Decoder.decode(bytes.subarray(off, end));
    return true;
  } catch {
    return false;
  }
}

function validArrayOrMapElem(elemKind: number): boolean {
  return (
    (elemKind >= SlotKind.BOOL && elemKind <= SlotKind.BYTES) ||
    elemKind === SlotKind.STRUCT ||
    elemKind === SlotKind.REF ||
    elemKind === SlotKind.ANY ||
    elemKind === SlotKind.UNION
  );
}

function checkStr16Bounds(bytes: Uint8Array, dv: DataView, off: number, imgLen: number, isStr: boolean): string | null {
  if (off < 0 || off + 16 > imgLen) return "ERR_OUT_OF_BOUNDS";
  const len = dv.getUint32(off, true);
  if (len <= StructSpec.STR_INLINE_MAX) {
    if (len < StructSpec.STR_INLINE_MAX) {
      let pad = 0;
      for (let i = off + 4 + len, end = off + 16; i < end; i++) pad |= bytes[i];
      if (pad !== 0) return "ERR_NONZERO_PADDING";
    }
    if (isStr && len > 0 && !isValidUtf8Fast(bytes, off + 4, len)) {
      return "ERR_INVALID_UTF8";
    }
    return null;
  }
  const ref = dv.getUint32(off + 12, true);
  const base = ref * 8;
  const padded = alignUp(len, 8);
  if (ref === 0 || base < StructSpec.HDR_SIZE_BYTES || base > imgLen || padded > imgLen - base) {
    return "ERR_OUT_OF_BOUNDS";
  }
  if (padded > len) {
    let pad = 0;
    for (let i = base + len, end = base + padded; i < end; i++) pad |= bytes[i];
    if (pad !== 0) return "ERR_NONZERO_PADDING";
  }
  if (isStr && !isValidUtf8Fast(bytes, base, len)) {
    return "ERR_INVALID_UTF8";
  }
  return null;
}

interface ShapeVerifyPlan {
  readonly rowSize: number;
  readonly presenceOffset: number;
  readonly isTrivial: boolean;
  readonly checkFields: readonly FieldDef[];
}

export function verifyBlock(bytes: Uint8Array, verifyDigest = true): { ok: boolean; error?: string } {
  if (bytes.length < StructSpec.HDR_SIZE_BYTES) return { ok: false, error: "ERR_BAD_LENGTH" };
  for (let i = 0; i < 8; i++) {
    if (bytes[i] !== StructSpec.MAGIC_BYTES[i]) return { ok: false, error: "ERR_BAD_MAGIC" };
  }
  const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const major = dv.getUint16(StructSpec.HDR_OFF_MAJOR, true);
  if (major !== StructSpec.MAJOR_VERSION) return { ok: false, error: "ERR_UNSUPPORTED_VERSION" };
  const features = dv.getUint32(StructSpec.HDR_OFF_FEATURES, true);
  if ((features & ~StructSpec.FEAT_KNOWN_MASK) !== 0) return { ok: false, error: "ERR_UNKNOWN_FEATURE" };
  const imgLenBig = dv.getBigUint64(StructSpec.HDR_OFF_IMAGE_LENGTH, true);
  if (
    imgLenBig < BigInt(StructSpec.HDR_SIZE_BYTES) ||
    (imgLenBig & 7n) !== 0n ||
    imgLenBig > BigInt(bytes.length) ||
    imgLenBig > BigInt(StructSpec.MAX_IMAGE_BYTES)
  ) {
    return { ok: false, error: "ERR_BAD_LENGTH" };
  }
  const imgLen = Number(imgLenBig);
  if ((features & StructSpec.FEAT_CANONICAL_DIGEST) !== 0) {
    if (verifyDigest) {
      const expected = blockDigest128(bytes, imgLen);
      for (let i = 0; i < 16; i++) {
        if (bytes[StructSpec.HDR_OFF_DIGEST + i] !== expected[i]) {
          return { ok: false, error: "ERR_DIGEST_MISMATCH" };
        }
      }
    }
  } else if (!bytesAllZero(bytes, StructSpec.HDR_OFF_DIGEST, 16)) {
    return { ok: false, error: "ERR_NONZERO_RESERVED" };
  }

  let shapes: ShapeDef[];
  try {
    shapes = parseShapes(bytes.subarray(0, imgLen));
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : "ERR_BAD_SHAPE_TABLE" };
  }

  // Detect inline STRUCT cycles across shapes
  const color = new Uint8Array(shapes.length);
  const hasCycle = (sid: number): boolean => {
    color[sid - 1] = 1;
    for (const f of shapes[sid - 1].fields) {
      if (f.kind === SlotKind.STRUCT) {
        if (f.aux < 1 || f.aux > shapes.length) return false;
        if (color[f.aux - 1] === 1) return true;
        if (color[f.aux - 1] === 0 && hasCycle(f.aux)) return true;
      }
    }
    color[sid - 1] = 2;
    return false;
  };
  for (let sid = 1; sid <= shapes.length; sid++) {
    if (color[sid - 1] === 0 && hasCycle(sid)) return { ok: false, error: "ERR_SHAPE_CYCLE" };
  }

  // Validate shape layouts and field bounds
  for (const s of shapes) {
    if ((s.flags & StructSpec.SFLAG_UNION) !== 0) {
      if (s.rowSize !== 8 || s.alignment !== 4 || s.optionalCount !== 0 || s.fields.length === 0) {
        return { ok: false, error: "ERR_INVALID_SHAPE" };
      }
      for (const f of s.fields) {
        if (
          f.kind !== SlotKind.REF || f.elemKind !== SlotKind.NONE || f.offset !== 0 || f.presence !== 0 ||
          f.aux < 1 || f.aux > shapes.length || (shapes[f.aux - 1].flags & StructSpec.SFLAG_UNION) !== 0
        ) {
          return { ok: false, error: "ERR_INVALID_SHAPE" };
        }
      }
      continue;
    }
    const presBytes = (s.optionalCount + 7) >>> 3;
    if (presBytes > 0 && (s.presenceOffset < 0 || s.presenceOffset + presBytes > s.rowSize)) {
      return { ok: false, error: "ERR_INVALID_SHAPE" };
    }
    for (const f of s.fields) {
      if (f.kind === SlotKind.NONE || f.kind > SlotKind.UNION) return { ok: false, error: "ERR_INVALID_SHAPE" };
      if ((f.kind === SlotKind.ARRAY || f.kind === SlotKind.MAP) && !validArrayOrMapElem(f.elemKind)) {
        return { ok: false, error: "ERR_INVALID_SHAPE" };
      }
      if ((f.kind === SlotKind.STRUCT || f.kind === SlotKind.REF) && (f.aux < 1 || f.aux > shapes.length)) {
        return { ok: false, error: "ERR_INVALID_SHAPE" };
      }
      if (f.kind === SlotKind.UNION && (f.aux < 1 || f.aux > shapes.length || (shapes[f.aux - 1].flags & StructSpec.SFLAG_UNION) === 0)) {
        return { ok: false, error: "ERR_INVALID_SHAPE" };
      }
      if ((f.kind === SlotKind.ARRAY || f.kind === SlotKind.MAP) && (f.elemKind === SlotKind.STRUCT || f.elemKind === SlotKind.REF || f.elemKind === SlotKind.UNION)) {
        if (f.aux < 1 || f.aux > shapes.length) return { ok: false, error: "ERR_INVALID_SHAPE" };
      }
      const sa = slotSizeAlign(f.kind, f.elemKind, f.aux, shapes);
      if (sa.align > s.alignment || f.offset < 0 || f.offset % sa.align !== 0 || f.offset + sa.size > s.rowSize) {
        return { ok: false, error: "ERR_INVALID_SHAPE" };
      }
    }
  }

  // Precompute per-shape verification plans (skipping numeric scalars I8..F64 and trivial inline structs).
  const plans: Array<ShapeVerifyPlan | undefined> = new Array(shapes.length);
  const buildPlan = (sid: number): ShapeVerifyPlan => {
    const existing = plans[sid - 1];
    if (existing) return existing;
    const s = shapes[sid - 1];
    if ((s.flags & StructSpec.SFLAG_UNION) !== 0) {
      const p: ShapeVerifyPlan = { rowSize: s.rowSize, presenceOffset: 0, isTrivial: false, checkFields: s.fields };
      plans[sid - 1] = p;
      return p;
    }
    const checkFields: FieldDef[] = [];
    for (let j = 0; j < s.fields.length; j++) {
      const f = s.fields[j];
      if (f.kind >= SlotKind.I8 && f.kind <= SlotKind.F64) continue;
      if (f.kind === SlotKind.FIXED_ARRAY && f.elemKind >= SlotKind.I8 && f.elemKind <= SlotKind.F64) continue;
      if (f.kind === SlotKind.STRUCT && buildPlan(f.aux).isTrivial) continue;
      checkFields.push(f);
    }
    const p: ShapeVerifyPlan = {
      rowSize: s.rowSize,
      presenceOffset: s.presenceOffset,
      isTrivial: checkFields.length === 0,
      checkFields,
    };
    plans[sid - 1] = p;
    return p;
  };
  for (let sid = 1; sid <= shapes.length; sid++) buildPlan(sid);

  // Recursive bounded verification of values starting at root ANY
  const verifySlot = (kind: number, elemKind: number, aux: number, off: number, depth: number): string | null => {
    if (depth > StructSpec.MAX_DEPTH) return "ERR_MAX_DEPTH";
    if (kind === SlotKind.NONE) return null;
    if (kind === SlotKind.BOOL) return bytes[off] <= 1 ? null : "ERR_INVALID_VALUE";
    if (kind >= SlotKind.I8 && kind <= SlotKind.F64) return null;
    if (kind === SlotKind.STR) return checkStr16Bounds(bytes, dv, off, imgLen, true);
    if (kind === SlotKind.BYTES) return checkStr16Bounds(bytes, dv, off, imgLen, false);
    if (kind === SlotKind.STRUCT) return verifyRow(aux, off, depth + 1);
    if (kind === SlotKind.FIXED_ARRAY) {
      if (elemKind === SlotKind.BOOL) {
        for (let i = 0; i < aux; i++) {
          if (bytes[off + i] > 1) return "ERR_INVALID_VALUE";
        }
      }
      return null;
    }
    if (kind === SlotKind.REF) {
      const ref = dv.getUint32(off, true);
      if (ref === 0) return null;
      const target = ref * 8;
      const s = shapes[aux - 1];
      if (!s || target < StructSpec.HDR_SIZE_BYTES || target + s.rowSize > imgLen) return "ERR_OUT_OF_BOUNDS";
      return verifyRow(aux, target, depth + 1);
    }
    if (kind === SlotKind.UNION) {
      const s = shapes[aux - 1];
      if (!s) return "ERR_INVALID_SHAPE";
      const tag = dv.getUint32(off, true);
      const ref = dv.getUint32(off + 4, true);
      if (tag === 0 || tag > s.fields.length) return "ERR_INVALID_VALUE";
      const armSid = s.fields[tag - 1].aux;
      const arm = shapes[armSid - 1];
      const target = ref * 8;
      if (!arm || ref === 0 || target < StructSpec.HDR_SIZE_BYTES || target + arm.rowSize > imgLen) return "ERR_OUT_OF_BOUNDS";
      return verifyRow(armSid, target, depth + 1);
    }
    if (kind === SlotKind.ARRAY || kind === SlotKind.MAP) {
      const ref = dv.getUint32(off, true);
      if (ref === 0) return null;
      const elemBase = ref * 8;
      if (elemBase < StructSpec.HDR_SIZE_BYTES + StructSpec.ARR_SIZE_BYTES || elemBase > imgLen) return "ERR_OUT_OF_BOUNDS";
      const count = dv.getUint32(elemBase - 8, true);
      if (kind === SlotKind.ARRAY) {
        const sa = slotSizeAlign(elemKind, 0, aux, shapes);
        const total = count * sa.size;
        if (!Number.isSafeInteger(total) || total < 0 || elemBase + total > imgLen) return "ERR_OUT_OF_BOUNDS";
        if (elemKind === SlotKind.STRUCT) {
          const elemPlan = plans[aux - 1]!;
          if (!elemPlan.isTrivial) {
            if (depth + 2 > StructSpec.MAX_DEPTH) return "ERR_MAX_DEPTH";
            const stride = elemPlan.rowSize;
            const cf = elemPlan.checkFields;
            const cfLen = cf.length;
            const presOff = elemPlan.presenceOffset;
            for (let i = 0, rowOff = elemBase; i < count; i++, rowOff += stride) {
              for (let j = 0; j < cfLen; j++) {
                const f = cf[j];
                const opt1 = f.presence & 0x7fff;
                if (opt1 > 0 && ((bytes[rowOff + presOff + ((opt1 - 1) >>> 3)] >>> ((opt1 - 1) & 7)) & 1) === 0) continue;
                const foff = rowOff + f.offset;
                const fk = f.kind;
                if (fk === SlotKind.BOOL) {
                  if (bytes[foff] > 1) return "ERR_INVALID_VALUE";
                } else if (fk === SlotKind.STR) {
                  const err = checkStr16Bounds(bytes, dv, foff, imgLen, true);
                  if (err) return err;
                } else if (fk === SlotKind.BYTES) {
                  const err = checkStr16Bounds(bytes, dv, foff, imgLen, false);
                  if (err) return err;
                } else {
                  const err = verifySlot(fk, f.elemKind, f.aux, foff, depth + 2);
                  if (err) return err;
                }
              }
            }
          }
        } else if (elemKind === SlotKind.STR) {
          for (let i = 0, eo = elemBase; i < count; i++, eo += 16) {
            const err = checkStr16Bounds(bytes, dv, eo, imgLen, true);
            if (err) return err;
          }
        } else if (elemKind === SlotKind.BYTES) {
          for (let i = 0, eo = elemBase; i < count; i++, eo += 16) {
            const err = checkStr16Bounds(bytes, dv, eo, imgLen, false);
            if (err) return err;
          }
        } else if (elemKind === SlotKind.BOOL) {
          for (let i = 0; i < count; i++) {
            if (bytes[elemBase + i] > 1) return "ERR_INVALID_VALUE";
          }
        } else if (elemKind > SlotKind.F64) {
          for (let i = 0; i < count; i++) {
            const err = verifySlot(elemKind, 0, aux, elemBase + i * sa.size, depth + 1);
            if (err) return err;
          }
        }
      } else {
        const ml = mapEntryLayout(elemKind, aux, shapes);
        const total = count * ml.entrySize;
        if (!Number.isSafeInteger(total) || total < 0 || elemBase + total > imgLen) return "ERR_OUT_OF_BOUNDS";
        for (let i = 0; i < count; i++) {
          const eo = elemBase + i * ml.entrySize;
          const kerr = checkStr16Bounds(bytes, dv, eo, imgLen, true);
          if (kerr) return kerr;
          const verr = verifySlot(elemKind, 0, aux, eo + ml.valOff, depth + 1);
          if (verr) return verr;
        }
      }
      return null;
    }
    if (kind === SlotKind.ANY) return verifyAny(off, depth + 1);
    return null;
  };

  const verifyRow = (sid: number, rowOff: number, depth: number): string | null => {
    if (depth > StructSpec.MAX_DEPTH) return "ERR_MAX_DEPTH";
    if (sid < 1 || sid > shapes.length) return "ERR_INVALID_SHAPE";
    const plan = plans[sid - 1]!;
    if (rowOff < StructSpec.HDR_SIZE_BYTES || rowOff + plan.rowSize > imgLen) return "ERR_OUT_OF_BOUNDS";
    if (plan.isTrivial) return null;
    const cf = plan.checkFields;
    const presOff = plan.presenceOffset;
    for (let j = 0; j < cf.length; j++) {
      const f = cf[j];
      const opt1 = f.presence & 0x7fff;
      if (opt1 > 0 && ((bytes[rowOff + presOff + ((opt1 - 1) >>> 3)] >>> ((opt1 - 1) & 7)) & 1) === 0) continue;
      const foff = rowOff + f.offset;
      const fk = f.kind;
      if (fk === SlotKind.BOOL) {
        if (bytes[foff] > 1) return "ERR_INVALID_VALUE";
      } else if (fk === SlotKind.STR) {
        const err = checkStr16Bounds(bytes, dv, foff, imgLen, true);
        if (err) return err;
      } else if (fk === SlotKind.BYTES) {
        const err = checkStr16Bounds(bytes, dv, foff, imgLen, false);
        if (err) return err;
      } else {
        const err = verifySlot(fk, f.elemKind, f.aux, foff, depth + 1);
        if (err) return err;
      }
    }
    return null;
  };

  const verifyAny = (anyOff: number, depth: number): string | null => {
    if (depth > StructSpec.MAX_DEPTH) return "ERR_MAX_DEPTH";
    if (anyOff < 0 || anyOff + 16 > imgLen) return "ERR_OUT_OF_BOUNDS";
    const kind = bytes[anyOff];
    const elemKind = bytes[anyOff + 1];
    const aux = dv.getUint16(anyOff + 2, true);
    if (kind === SlotKind.NONE) return null;
    if (kind === SlotKind.STRUCT || kind === SlotKind.REF) {
      if (aux < 1 || aux > shapes.length) return "ERR_INVALID_SHAPE";
      const ref = dv.getUint32(anyOff + 8, true);
      const target = ref * 8;
      if (ref === 0 || target < StructSpec.HDR_SIZE_BYTES || target + shapes[aux - 1].rowSize > imgLen) {
        return "ERR_OUT_OF_BOUNDS";
      }
      return verifyRow(aux, target, depth + 1);
    }
    if (kind === SlotKind.UNION) {
      if (aux < 1 || aux > shapes.length || (shapes[aux - 1].flags & StructSpec.SFLAG_UNION) === 0) {
        return "ERR_INVALID_SHAPE";
      }
      return verifySlot(SlotKind.UNION, 0, aux, anyOff + 8, depth + 1);
    }
    if (kind === SlotKind.ARRAY || kind === SlotKind.MAP) {
      return verifySlot(kind, elemKind, aux, anyOff + 8, depth + 1);
    }
    if (kind === SlotKind.STR || kind === SlotKind.BYTES) {
      const len = dv.getUint32(anyOff + 4, true);
      if (len > StructSpec.ANY_STR_INLINE_MAX) {
        const ref = dv.getUint32(anyOff + 12, true);
        const base = ref * 8;
        const padded = alignUp(len, 8);
        if (ref === 0 || base < StructSpec.HDR_SIZE_BYTES || base > imgLen || padded > imgLen - base) {
          return "ERR_OUT_OF_BOUNDS";
        }
        if (kind === SlotKind.STR && !isValidUtf8Fast(bytes, base, len)) return "ERR_INVALID_UTF8";
      } else if (kind === SlotKind.STR && len > 0) {
        if (!isValidUtf8Fast(bytes, anyOff + 8, len)) return "ERR_INVALID_UTF8";
      }
    }
    return null;
  };

  const rootErr = verifyAny(StructSpec.HDR_OFF_ROOT_ANY, 0);
  if (rootErr) return { ok: false, error: rootErr };
  return { ok: true };
}

export function parseShapes(bytes: Uint8Array): ShapeDef[] {
  if (bytes.length < StructSpec.HDR_SIZE_BYTES) throw new Error("ERR_BAD_LENGTH");
  const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const sc = dv.getUint32(StructSpec.HDR_OFF_SHAPE_COUNT, true);
  const sref = dv.getUint32(StructSpec.HDR_OFF_SHAPE_TABLE_REF, true);
  if (sc === 0) {
    if (sref !== 0) throw new Error("ERR_BAD_SHAPE_TABLE");
    return [];
  }
  if (sc > StructSpec.MAX_SHAPES) throw new Error("ERR_BAD_SHAPE_TABLE");
  const soff = sref * 8;
  const sbytes = sc * StructSpec.SHAPE_SIZE_BYTES;
  if (sref === 0 || soff < StructSpec.HDR_SIZE_BYTES || soff > bytes.length || sbytes > bytes.length - soff) {
    throw new Error("ERR_BAD_SHAPE_TABLE");
  }
  const shapes: ShapeDef[] = [];
  for (let i = 0; i < sc; i++) {
    const sh = soff + i * StructSpec.SHAPE_SIZE_BYTES;
    const fp = dv.getBigUint64(sh + StructSpec.SHAPE_OFF_FINGERPRINT, true);
    const rowSize = dv.getUint32(sh + StructSpec.SHAPE_OFF_ROW_SIZE, true);
    const fc = dv.getUint16(sh + StructSpec.SHAPE_OFF_FIELD_COUNT, true);
    const optCount = dv.getUint16(sh + StructSpec.SHAPE_OFF_OPTIONAL_COUNT, true);
    const presOff = dv.getUint32(sh + StructSpec.SHAPE_OFF_PRESENCE_OFFSET, true);
    const fref = dv.getUint32(sh + StructSpec.SHAPE_OFF_FIELDS_REF, true);
    const nref = dv.getUint32(sh + StructSpec.SHAPE_OFF_NAME_REF, true);
    const nlen = dv.getUint16(sh + StructSpec.SHAPE_OFF_NAME_LENGTH, true);
    const apow = bytes[sh + StructSpec.SHAPE_OFF_ALIGNMENT_POW2];
    const flags = bytes[sh + StructSpec.SHAPE_OFF_FLAGS];
    if (apow > 6) throw new Error("ERR_INVALID_SHAPE");
    const align = 1 << apow;
    if ((flags & ~StructSpec.SFLAG_KNOWN_MASK) !== 0) throw new Error("ERR_INVALID_SHAPE");
    if (rowSize === 0 || rowSize > 16_777_216 || rowSize % align !== 0) throw new Error("ERR_INVALID_SHAPE");
    if (optCount > StructSpec.MAX_OPTIONAL_FIELDS) throw new Error("ERR_INVALID_SHAPE");

    let name = "";
    if (nlen > 0) {
      const noff = nref * 8;
      const npad = alignUp(nlen, 8);
      if (nref === 0 || noff < StructSpec.HDR_SIZE_BYTES || noff > bytes.length || npad > bytes.length - noff) {
        throw new Error("ERR_INVALID_SHAPE");
      }
      if (npad > nlen && !bytesAllZero(bytes, noff + nlen, npad - nlen)) throw new Error("ERR_NONZERO_PADDING");
      try {
        name = strictUtf8Decoder.decode(bytes.subarray(noff, noff + nlen));
      } catch {
        throw new Error("ERR_INVALID_UTF8");
      }
    }
    const fields: FieldDef[] = [];
    if (fc > 0) {
      const foff = fref * 8;
      const fbytes = fc * StructSpec.FIELD_SIZE_BYTES;
      if (fref === 0 || foff < StructSpec.HDR_SIZE_BYTES || foff > bytes.length || fbytes > bytes.length - foff) {
        throw new Error("ERR_INVALID_SHAPE");
      }
      for (let j = 0; j < fc; j++) {
        const fe = foff + j * StructSpec.FIELD_SIZE_BYTES;
        const fnref = dv.getUint32(fe + StructSpec.FIELD_OFF_NAME_REF, true);
        const fnlen = dv.getUint16(fe + StructSpec.FIELD_OFF_NAME_LENGTH, true);
        if (fnlen === 0) throw new Error("ERR_INVALID_SHAPE");
        const fnoff = fnref * 8;
        const fnpad = alignUp(fnlen, 8);
        if (fnref === 0 || fnoff < StructSpec.HDR_SIZE_BYTES || fnoff > bytes.length || fnpad > bytes.length - fnoff) {
          throw new Error("ERR_INVALID_SHAPE");
        }
        if (fnpad > fnlen && !bytesAllZero(bytes, fnoff + fnlen, fnpad - fnlen)) throw new Error("ERR_NONZERO_PADDING");
        let fname: string;
        try {
          fname = strictUtf8Decoder.decode(bytes.subarray(fnoff, fnoff + fnlen));
        } catch {
          throw new Error("ERR_INVALID_UTF8");
        }
        fields.push({
          name: fname,
          kind: bytes[fe + StructSpec.FIELD_OFF_KIND],
          elemKind: bytes[fe + StructSpec.FIELD_OFF_ELEMENT_KIND],
          offset: dv.getUint32(fe + StructSpec.FIELD_OFF_OFFSET, true),
          aux: dv.getUint16(fe + StructSpec.FIELD_OFF_AUX, true),
          presence: dv.getUint16(fe + StructSpec.FIELD_OFF_PRESENCE, true),
        });
      }
    }
    shapes.push({
      name,
      rowSize,
      alignment: align,
      flags,
      optionalCount: optCount,
      presenceOffset: presOff,
      fingerprint: fp,
      fields,
    });
  }
  return shapes;
}

export function createGeneratedCodec<T>(
  features: number,
  registerShapesFn: (b: BlockBuilder) => number,
  writeRowFn: (b: BlockBuilder, rowOff: number, value: T) => void,
  readRowFn: (img: Uint8Array, dv: DataView, rowOff: number, shapes: ShapeDef[]) => T,
): StructCodec<T> {
  const probe = new BlockBuilder(0, 256);
  const sid = registerShapesFn(probe);
  const schema = probe.shapes[sid - 1];
  const fingerprint = computeShapeFingerprint(probe.shapes, sid);
  schema.fingerprint = fingerprint;

  return {
    schema,
    fingerprint,
    features,
    registerShapes: registerShapesFn,
    writeRow: writeRowFn,
    readRow: readRowFn,
    encode(value: T): Uint8Array {
      const b = new BlockBuilder(features, 256 + schema.rowSize);
      const id = registerShapesFn(b);
      if ((schema.flags & StructSpec.SFLAG_UNION) !== 0) {
        writeRowFn(b, StructSpec.HDR_OFF_ROOT_ANY + 8, value);
        const tag = b.getRawUint32(StructSpec.HDR_OFF_ROOT_ANY + 8);
        const rowRef = b.getRawUint32(StructSpec.HDR_OFF_ROOT_ANY + 12);
        b.setRootUnion(id, tag, rowRef);
      } else {
        const rowOff = b.allocHeap(schema.rowSize, schema.alignment);
        b.setRootRef(id, rowOff >>> 3);
        writeRowFn(b, rowOff, value);
      }
      return b.finish();
    },
    decode(bytes: Uint8Array, offset = 0, length = bytes.length - offset): T {
      const img = offset === 0 && length === bytes.length ? bytes : bytes.subarray(offset, offset + length);
      const v = verifyBlock(img);
      if (!v.ok) throw new Error(`reaktor-struct verify failed for ${schema.name}: ${v.error}`);
      const shapes = parseShapes(img);
      const dv = new DataView(img.buffer, img.byteOffset, img.byteLength);
      if ((schema.flags & StructSpec.SFLAG_UNION) !== 0) {
        return readRowFn(img, dv, StructSpec.HDR_OFF_ROOT_ANY + 8, shapes);
      }
      const rowOff = dv.getUint32(StructSpec.HDR_OFF_ROOT_ANY + 8, true) * 8;
      return readRowFn(img, dv, rowOff, shapes);
    },
    encodeList(items: readonly T[]): Uint8Array {
      const b = new BlockBuilder(features, 256 + items.length * (schema.rowSize + 32));
      const id = registerShapesFn(b);
      const isUnion = (schema.flags & StructSpec.SFLAG_UNION) !== 0;
      const es = isUnion ? 8 : schema.rowSize;
      const ea = isUnion ? 4 : schema.alignment;
      const [elem0, aref] = b.allocArray(items.length, es, ea, items.length);
      b.setRootArray(isUnion ? SlotKind.UNION : SlotKind.STRUCT, id, aref);
      for (let i = 0; i < items.length; i++) {
        writeRowFn(b, elem0 + i * es, items[i]);
      }
      return b.finish();
    },
    decodeList(bytes: Uint8Array, offset = 0, length = bytes.length - offset): T[] {
      const img = offset === 0 && length === bytes.length ? bytes : bytes.subarray(offset, offset + length);
      const v = verifyBlock(img);
      if (!v.ok) throw new Error(`reaktor-struct verify failed for List<${schema.name}>: ${v.error}`);
      const shapes = parseShapes(img);
      const dv = new DataView(img.buffer, img.byteOffset, img.byteLength);
      const elem0 = dv.getUint32(StructSpec.HDR_OFF_ROOT_ANY + 8, true) * 8;
      const count = dv.getUint32(elem0 - StructSpec.ARR_SIZE_BYTES, true);
      const rootSid = dv.getUint16(StructSpec.HDR_OFF_ROOT_ANY + 2, true);
      const isUnion = (schema.flags & StructSpec.SFLAG_UNION) !== 0;
      const stride = isUnion ? 8 : shapes[rootSid - 1].rowSize;
      const out: T[] = new Array(count);
      for (let i = 0; i < count; i++) {
        out[i] = readRowFn(img, dv, elem0 + i * stride, shapes);
      }
      return out;
    },
  };
}

export function isFieldPresent(img: Uint8Array, rowOff: number, presenceOffset: number, bitIndex: number): boolean {
  return ((img[rowOff + presenceOffset + (bitIndex >>> 3)] >>> (bitIndex & 7)) & 1) !== 0;
}

export function writeEmbeddedStruct(b: BlockBuilder, slotOff: number, value: Struct): void {
  const bytes = Struct.encode(value);
  const shapes = parseShapes(bytes);
  b.copyAnyFrom(bytes, StructSpec.HDR_OFF_ROOT_ANY, shapes, slotOff);
}

export function readEmbeddedStruct(img: Uint8Array, slotOff: number, shapes: readonly ShapeDef[]): StructBlock {
  const b = new BlockBuilder(StructSpec.FEAT_CANONICAL_DIGEST, 256);
  b.copyAnyFrom(img, slotOff, shapes, StructSpec.HDR_OFF_ROOT_ANY);
  return StructBlock.open(b.finish(), false);
}

export function findFieldByName(shape: ShapeDef, name: string): FieldDef | undefined {
  const fields = shape.fields;
  let lo = 0, hi = fields.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >>> 1;
    const cmp = compareUnsignedUtf8(fields[mid].name, name);
    if (cmp < 0) lo = mid + 1;
    else if (cmp > 0) hi = mid - 1;
    else return fields[mid];
  }
  return undefined;
}

export function isFieldPresentInShape(img: Uint8Array, rowOff: number, shape: ShapeDef, field: FieldDef | undefined): boolean {
  if (!field) return false;
  const opt1 = field.presence & 0x7fff;
  if (opt1 === 0) return true;
  return isFieldPresent(img, rowOff, shape.presenceOffset, opt1 - 1);
}

export function readWidenedNumber(img: Uint8Array, dv: DataView, off: number, kind: number): number {
  switch (kind) {
    case SlotKind.BOOL: return img[off] !== 0 ? 1 : 0;
    case SlotKind.I8: return dv.getInt8(off);
    case SlotKind.U8: return img[off];
    case SlotKind.I16: return dv.getInt16(off, true);
    case SlotKind.U16: return dv.getUint16(off, true);
    case SlotKind.I32: return dv.getInt32(off, true);
    case SlotKind.U32: return dv.getUint32(off, true);
    case SlotKind.I64: return Number(dv.getBigInt64(off, true));
    case SlotKind.U64: return Number(dv.getBigUint64(off, true));
    case SlotKind.F32: return dv.getFloat32(off, true);
    case SlotKind.F64: return dv.getFloat64(off, true);
    default: throw new Error(`Cannot widen kind ${kind} to number`);
  }
}

export function readWidenedBigInt(img: Uint8Array, dv: DataView, off: number, kind: number): bigint {
  switch (kind) {
    case SlotKind.I8: return BigInt(dv.getInt8(off));
    case SlotKind.U8: return BigInt(img[off]);
    case SlotKind.I16: return BigInt(dv.getInt16(off, true));
    case SlotKind.U16: return BigInt(dv.getUint16(off, true));
    case SlotKind.I32: return BigInt(dv.getInt32(off, true));
    case SlotKind.U32: return BigInt(dv.getUint32(off, true));
    case SlotKind.I64: return dv.getBigInt64(off, true);
    case SlotKind.U64: return dv.getBigUint64(off, true);
    default: throw new Error(`Cannot widen kind ${kind} to bigint`);
  }
}

// ---- Zero-Copy Schema-less StructBlock (FlexBuffers-style reader for arbitrary RKSTRUCT blocks) ----

export class StructValue {
  static readonly NULL = new StructValue(null, "null", SlotKind.NONE, 0, 0, 0, 0);

  private readonly doc: StructBlock | null;
  readonly tag: "null" | "scalar" | "str" | "bytes" | "row" | "array" | "map";
  readonly kind: number;
  readonly elemKind: number;
  readonly shapeId: number;
  readonly offset: number;
  readonly countOrLen: number;

  constructor(
    doc: StructBlock | null,
    tag: "null" | "scalar" | "str" | "bytes" | "row" | "array" | "map",
    kind: number,
    elemKind: number,
    shapeId: number,
    offset: number,
    countOrLen: number,
  ) {
    this.doc = doc;
    this.tag = tag;
    this.kind = kind;
    this.elemKind = elemKind;
    this.shapeId = shapeId;
    this.offset = offset;
    this.countOrLen = countOrLen;
  }

  get isNull(): boolean { return this.tag === "null"; }
  get shapeName(): string | undefined {
    return this.tag === "row" && this.doc ? this.doc.shapes[this.shapeId - 1]?.name : undefined;
  }
  get shapeFingerprint(): bigint {
    return this.tag === "row" && this.doc ? (this.doc.shapes[this.shapeId - 1]?.fingerprint ?? 0n) : 0n;
  }
  get size(): number {
    if (!this.doc) return 0;
    if (this.tag === "array" || this.tag === "map") return this.countOrLen;
    if (this.tag === "row") return this.doc.shapes[this.shapeId - 1].fields.length;
    return 0;
  }
  get keys(): string[] {
    if (!this.doc) return [];
    if (this.tag === "row") return this.doc.shapes[this.shapeId - 1].fields.map((f) => f.name);
    if (this.tag === "map") {
      const ml = mapEntryLayout(this.elemKind, this.shapeId, this.doc.shapes);
      const out: string[] = [];
      for (let i = 0; i < this.countOrLen; i++) {
        out.push(readStr16(this.doc.bytes, this.doc.dv, this.offset + i * ml.entrySize));
      }
      return out;
    }
    return [];
  }

  private findField(name: string): FieldDef | undefined {
    if (!this.doc || this.tag !== "row") return undefined;
    const fields = this.doc.shapes[this.shapeId - 1].fields;
    let lo = 0, hi = fields.length - 1;
    while (lo <= hi) {
      const mid = (lo + hi) >>> 1;
      const cmp = compareUnsignedUtf8(fields[mid].name, name);
      if (cmp < 0) lo = mid + 1;
      else if (cmp > 0) hi = mid - 1;
      else return fields[mid];
    }
    return undefined;
  }

  has(fieldName: string): boolean {
    if (!this.doc) return false;
    if (this.tag === "row") {
      const s = this.doc.shapes[this.shapeId - 1];
      const f = this.findField(fieldName);
      if (!f) return false;
      const opt1 = f.presence & 0x7fff;
      return opt1 === 0 || isFieldPresent(this.doc.bytes, this.offset, s.presenceOffset, opt1 - 1);
    }
    if (this.tag === "map") return this.keys.includes(fieldName);
    return false;
  }

  get(key: string | number): StructValue {
    if (!this.doc) return StructValue.NULL;
    if (typeof key === "number") {
      if (this.tag !== "array" || key < 0 || key >= this.countOrLen) return StructValue.NULL;
      const sa = slotSizeAlign(this.elemKind, 0, this.shapeId, this.doc.shapes);
      return this.doc.decodeSlot(this.elemKind, 0, this.shapeId, this.offset + key * sa.size);
    }
    if (this.tag === "row") {
      const s = this.doc.shapes[this.shapeId - 1];
      const f = this.findField(key);
      if (!f) return StructValue.NULL;
      const opt1 = f.presence & 0x7fff;
      if (opt1 > 0 && !isFieldPresent(this.doc.bytes, this.offset, s.presenceOffset, opt1 - 1)) {
        return StructValue.NULL;
      }
      return this.doc.decodeSlot(f.kind, f.elemKind, f.aux, this.offset + f.offset);
    }
    if (this.tag === "map") {
      const ml = mapEntryLayout(this.elemKind, this.shapeId, this.doc.shapes);
      for (let i = 0; i < this.countOrLen; i++) {
        const eoff = this.offset + i * ml.entrySize;
        if (readStr16(this.doc.bytes, this.doc.dv, eoff) === key) {
          return this.doc.decodeSlot(this.elemKind, 0, this.shapeId, eoff + ml.valOff);
        }
      }
    }
    return StructValue.NULL;
  }

  asBoolean(): boolean {
    if (!this.doc || this.tag !== "scalar" || this.kind !== SlotKind.BOOL) throw new Error("Not a BOOL");
    return this.doc.bytes[this.offset] !== 0;
  }

  asBigInt(): bigint {
    if (!this.doc || this.tag !== "scalar") throw new Error("Not a scalar");
    switch (this.kind) {
      case SlotKind.I8: return BigInt(this.doc.dv.getInt8(this.offset));
      case SlotKind.U8: return BigInt(this.doc.bytes[this.offset]);
      case SlotKind.I16: return BigInt(this.doc.dv.getInt16(this.offset, true));
      case SlotKind.U16: return BigInt(this.doc.dv.getUint16(this.offset, true));
      case SlotKind.I32: return BigInt(this.doc.dv.getInt32(this.offset, true));
      case SlotKind.U32: return BigInt(this.doc.dv.getUint32(this.offset, true));
      case SlotKind.I64: return this.doc.dv.getBigInt64(this.offset, true);
      case SlotKind.U64: return this.doc.dv.getBigUint64(this.offset, true);
      default: throw new Error(`Cannot read kind ${this.kind} as bigint`);
    }
  }

  asNumber(): number {
    if (!this.doc || this.tag !== "scalar") throw new Error("Not a scalar");
    if (this.kind === SlotKind.F32) return this.doc.dv.getFloat32(this.offset, true);
    if (this.kind === SlotKind.F64) return this.doc.dv.getFloat64(this.offset, true);
    return Number(this.asBigInt());
  }

  asString(): string {
    if (!this.doc || this.tag !== "str") throw new Error("Not a STR");
    if ((this.countOrLen & 0x80000000) !== 0) {
      const len = this.countOrLen & 0x7fffffff;
      if (len <= StructSpec.ANY_STR_INLINE_MAX) {
        return textDecoder.decode(this.doc.bytes.subarray(this.offset + 8, this.offset + 8 + len));
      }
      const at = this.doc.dv.getUint32(this.offset + 12, true) * 8;
      return textDecoder.decode(this.doc.bytes.subarray(at, at + len));
    }
    return readStr16(this.doc.bytes, this.doc.dv, this.offset);
  }

  asBytes(): Uint8Array {
    if (!this.doc || this.tag !== "bytes") throw new Error("Not BYTES");
    if ((this.countOrLen & 0x80000000) !== 0) {
      const len = this.countOrLen & 0x7fffffff;
      if (len <= StructSpec.ANY_STR_INLINE_MAX) {
        return this.doc.bytes.slice(this.offset + 8, this.offset + 8 + len);
      }
      const at = this.doc.dv.getUint32(this.offset + 12, true) * 8;
      return this.doc.bytes.slice(at, at + len);
    }
    return readBytes16(this.doc.bytes, this.doc.dv, this.offset);
  }

  toObject(): unknown {
    if (!this.doc || this.tag === "null") return null;
    if (this.tag === "scalar") {
      if (this.kind === SlotKind.BOOL) return this.asBoolean();
      return this.asNumber();
    }
    if (this.tag === "str") return this.asString();
    if (this.tag === "bytes") return Array.from(this.asBytes());
    if (this.tag === "array") {
      const out: unknown[] = [];
      for (let i = 0; i < this.countOrLen; i++) out.push(this.get(i).toObject());
      return out;
    }
    if (this.tag === "row") {
      const obj: Record<string, unknown> = {};
      for (const f of this.doc.shapes[this.shapeId - 1].fields) {
        obj[f.name] = this.get(f.name).toObject();
      }
      return obj;
    }
    if (this.tag === "map") {
      const obj: Record<string, unknown> = {};
      for (const k of this.keys) obj[k] = this.get(k).toObject();
      return obj;
    }
    return null;
  }

  toJson(): string {
    return JSON.stringify(this.toObject());
  }
}

export class StructBlock implements Struct {
  readonly __reaktorStruct?: true;
  readonly bytes: Uint8Array;
  readonly dv: DataView;
  readonly shapes: ShapeDef[];
  readonly root: StructValue;

  private constructor(bytes: Uint8Array, shapes: ShapeDef[]) {
    this.bytes = bytes;
    this.dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    this.shapes = shapes;
    this.root = this.decodeAnySlot(StructSpec.HDR_OFF_ROOT_ANY);
  }

  static open(bytes: Uint8Array, verify = true): StructBlock {
    if (verify) {
      const v = verifyBlock(bytes);
      if (!v.ok) throw new Error(`StructBlock verification failed: ${v.error}`);
    }
    return new StructBlock(bytes, parseShapes(bytes));
  }

  get(key: string | number): StructValue { return this.root.get(key); }
  toJson(): string { return this.root.toJson(); }

  decodeAnySlot(off: number): StructValue {
    const kind = this.bytes[off];
    const elemKind = this.bytes[off + 1];
    const sid = this.dv.getUint16(off + 2, true);
    const alen = this.dv.getUint32(off + 4, true);
    if (kind === SlotKind.NONE) return StructValue.NULL;
    if (isScalarKind(kind)) return new StructValue(this, "scalar", kind, 0, 0, off + 8, 0);
    if (kind === SlotKind.STR) return new StructValue(this, "str", kind, 0, 0, off, alen | 0x80000000);
    if (kind === SlotKind.BYTES) return new StructValue(this, "bytes", kind, 0, 0, off, alen | 0x80000000);
    if (kind === SlotKind.REF) {
      const rowOff = this.dv.getUint32(off + 8, true) * 8;
      return new StructValue(this, "row", SlotKind.STRUCT, 0, sid, rowOff, 0);
    }
    if (kind === SlotKind.UNION) {
      const tag = this.dv.getUint32(off + 8, true);
      const ref = this.dv.getUint32(off + 12, true);
      if (tag === 0 || ref === 0) return StructValue.NULL;
      const varSid = this.shapes[sid - 1].fields[tag - 1].aux;
      return new StructValue(this, "row", SlotKind.STRUCT, 0, varSid, ref * 8, 0);
    }
    if (kind === SlotKind.ARRAY) {
      const e0 = this.dv.getUint32(off + 8, true) * 8;
      const len = this.dv.getUint32(e0 - StructSpec.ARR_SIZE_BYTES, true);
      return new StructValue(this, "array", SlotKind.ARRAY, elemKind, sid, e0, len);
    }
    if (kind === SlotKind.MAP) {
      const e0 = this.dv.getUint32(off + 8, true) * 8;
      const len = this.dv.getUint32(e0 - StructSpec.ARR_SIZE_BYTES, true);
      return new StructValue(this, "map", SlotKind.MAP, elemKind, sid, e0, len);
    }
    return StructValue.NULL;
  }

  decodeSlot(kind: number, elemKind: number, aux: number, slotOff: number): StructValue {
    if (kind === SlotKind.NONE) return StructValue.NULL;
    if (isScalarKind(kind)) return new StructValue(this, "scalar", kind, 0, 0, slotOff, 0);
    if (kind === SlotKind.STR) return new StructValue(this, "str", kind, 0, 0, slotOff, 0);
    if (kind === SlotKind.BYTES) return new StructValue(this, "bytes", kind, 0, 0, slotOff, 0);
    if (kind === SlotKind.STRUCT) return new StructValue(this, "row", kind, 0, aux, slotOff, 0);
    if (kind === SlotKind.REF) {
      const ref = this.dv.getUint32(slotOff, true);
      return ref === 0 ? StructValue.NULL : new StructValue(this, "row", SlotKind.STRUCT, 0, aux, ref * 8, 0);
    }
    if (kind === SlotKind.ARRAY) {
      const ref = this.dv.getUint32(slotOff, true);
      if (ref === 0) return StructValue.NULL;
      const e0 = ref * 8;
      const len = this.dv.getUint32(e0 - StructSpec.ARR_SIZE_BYTES, true);
      return new StructValue(this, "array", kind, elemKind, aux, e0, len);
    }
    if (kind === SlotKind.FIXED_ARRAY) {
      return new StructValue(this, "array", kind, elemKind, 0, slotOff, aux);
    }
    if (kind === SlotKind.MAP) {
      const ref = this.dv.getUint32(slotOff, true);
      if (ref === 0) return StructValue.NULL;
      const e0 = ref * 8;
      const len = this.dv.getUint32(e0 - StructSpec.ARR_SIZE_BYTES, true);
      return new StructValue(this, "map", kind, elemKind, aux, e0, len);
    }
    if (kind === SlotKind.ANY) return this.decodeAnySlot(slotOff);
    if (kind === SlotKind.UNION) {
      const tag = this.dv.getUint32(slotOff, true);
      const ref = this.dv.getUint32(slotOff + 4, true);
      if (tag === 0 || ref === 0) return StructValue.NULL;
      const varSid = this.shapes[aux - 1].fields[tag - 1].aux;
      return new StructValue(this, "row", SlotKind.STRUCT, 0, varSid, ref * 8, 0);
    }
    return StructValue.NULL;
  }
}

// ---- Unified `Struct` Entry Point (Declaration-Merged with `interface Struct`) ----
// Typed methods (`codec`, `encode`, `decode`, `encodeList`, `decodeList`) are rewritten at compile
// time by `@reaktor/compiler` into zero-reflection Rev 4 codecs; `open` works schema-lessly at runtime.

export const Struct = {
  codec<T extends Struct>(): StructCodec<T> {
    throw new Error("Struct.codec<T>() must be transformed at compile time by @reaktor/compiler");
  },
  encode<T extends Struct>(value: T): Uint8Array {
    if (value instanceof StructBlock) return value.bytes;
    throw new Error("Struct.encode<T>() must be transformed at compile time by @reaktor/compiler");
  },
  decode<T extends Struct>(_input: Uint8Array | Struct): T {
    throw new Error("Struct.decode<T>() must be transformed at compile time by @reaktor/compiler");
  },
  encodeList<T extends Struct>(_items: T[]): Uint8Array {
    throw new Error("Struct.encodeList<T>() must be transformed at compile time by @reaktor/compiler");
  },
  decodeList<T extends Struct>(_bytes: Uint8Array): T[] {
    throw new Error("Struct.decodeList<T>() must be transformed at compile time by @reaktor/compiler");
  },
  open(bytes: Uint8Array, verify = true): StructBlock {
    return StructBlock.open(bytes, verify);
  },
  build(shapeName: string, fields: Record<string, unknown>, features: number = StructSpec.FEAT_CANONICAL_DIGEST): StructBlock {
    const b = new BlockBuilder(features, 256);
    const buildShape = (name: string, obj: Record<string, unknown>): [number, FieldDef[], [string, unknown][]] => {
      const entries = Object.entries(obj).filter(([, v]) => v !== undefined && v !== null);
      const defs: FieldDef[] = [];
      for (const [k, v] of entries) {
        if (typeof v === "boolean") defs.push({ name: k, kind: SlotKind.BOOL, elemKind: 0, offset: 0, aux: 0, presence: 0 });
        else if (typeof v === "bigint") defs.push({ name: k, kind: SlotKind.I64, elemKind: 0, offset: 0, aux: 0, presence: 0 });
        else if (typeof v === "number") defs.push({ name: k, kind: Number.isInteger(v) ? SlotKind.I32 : SlotKind.F64, elemKind: 0, offset: 0, aux: 0, presence: 0 });
        else if (typeof v === "string") defs.push({ name: k, kind: SlotKind.STR, elemKind: 0, offset: 0, aux: 0, presence: 0 });
        else if (v instanceof Uint8Array) defs.push({ name: k, kind: SlotKind.BYTES, elemKind: 0, offset: 0, aux: 0, presence: 0 });
        else if (v instanceof StructBlock) defs.push({ name: k, kind: SlotKind.ANY, elemKind: 0, offset: 0, aux: 0, presence: 0 });
        else if (typeof v === "object") {
          const [subSid] = buildShape(`${name}_${k}`, v as Record<string, unknown>);
          defs.push({ name: k, kind: SlotKind.STRUCT, elemKind: 0, offset: 0, aux: subSid, presence: 0 });
        }
      }
      const sid = b.addFinalizedShape(name, defs);
      return [sid, b.shapes[sid - 1].fields, entries];
    };
    const writeObj = (rowOff: number, sid: number, obj: Record<string, unknown>) => {
      const sh = b.shapes[sid - 1];
      for (const f of sh.fields) {
        const v = obj[f.name];
        const off = rowOff + f.offset;
        if (f.kind === SlotKind.BOOL) b.putBool(off, Boolean(v));
        else if (f.kind === SlotKind.I32) b.putI32(off, Number(v));
        else if (f.kind === SlotKind.I64) b.putI64(off, BigInt(v as bigint));
        else if (f.kind === SlotKind.F64) b.putF64(off, Number(v));
        else if (f.kind === SlotKind.STR) b.writeStr16(off, String(v));
        else if (f.kind === SlotKind.BYTES) b.writeBytes16(off, v as Uint8Array);
        else if (f.kind === SlotKind.ANY) writeEmbeddedStruct(b, off, v as StructBlock);
        else if (f.kind === SlotKind.STRUCT) writeObj(off, f.aux, v as Record<string, unknown>);
      }
    };
    const [rootSid] = buildShape(shapeName, fields);
    const rootShape = b.shapes[rootSid - 1];
    const rowOff = b.allocHeap(rootShape.rowSize, rootShape.alignment);
    b.setRootRef(rootSid, rowOff >>> 3);
    writeObj(rowOff, rootSid, fields);
    return StructBlock.open(b.finish(), false);
  },
};

// ---- RsDelta: Word-level in-place binary state diffing & patching (bit-compatible with Kotlin/C++) ----

const DELTA_MAGIC = new Uint8Array([82, 83, 68, 76, 84, 65, 48, 49]); // "RSDLTA01"

export interface DeltaPatchEntry {
  offset8b: number;
  bytes: Uint8Array;
}

export class RsDelta {
  readonly baseDigest: Uint8Array;
  readonly newDigest: Uint8Array;
  readonly patches: DeltaPatchEntry[];

  constructor(baseDigest: Uint8Array, newDigest: Uint8Array, patches: DeltaPatchEntry[]) {
    this.baseDigest = baseDigest;
    this.newDigest = newDigest;
    this.patches = patches;
  }

  static diff(oldImg: Uint8Array, newImg: Uint8Array): RsDelta | null {
    if (oldImg.length !== newImg.length || oldImg.length < StructSpec.HDR_SIZE_BYTES || (oldImg.length & 7) !== 0) {
      return null;
    }
    for (let i = 0; i < StructSpec.HDR_OFF_DIGEST; i++) {
      if (oldImg[i] !== newImg[i]) return null;
    }
    const oldDv = new DataView(oldImg.buffer, oldImg.byteOffset, oldImg.byteLength);
    const newDv = new DataView(newImg.buffer, newImg.byteOffset, newImg.byteLength);
    const wordsEq = (off: number): boolean =>
      oldDv.getUint32(off, true) === newDv.getUint32(off, true) &&
      oldDv.getUint32(off + 4, true) === newDv.getUint32(off + 4, true);
    const patches: DeltaPatchEntry[] = [];
    let pos: number = StructSpec.HDR_SIZE_BYTES;
    let totalBytes = 44;
    while (pos < newImg.length) {
      if (wordsEq(pos)) { pos += 8; continue; }
      const start = pos;
      while (pos < newImg.length && pos - start < 65520 && !wordsEq(pos)) pos += 8;
      const chunk = newImg.slice(start, pos);
      totalBytes += 6 + chunk.length;
      if (totalBytes >= newImg.length) return null;
      patches.push({ offset8b: start >>> 3, bytes: chunk });
    }
    return new RsDelta(blockDigest128(oldImg, oldImg.length), blockDigest128(newImg, newImg.length), patches);
  }

  encode(): Uint8Array {
    let size = 44;
    for (const p of this.patches) size += 6 + p.bytes.length;
    const out = new Uint8Array(size);
    const dv = new DataView(out.buffer);
    out.set(DELTA_MAGIC, 0);
    out.set(this.baseDigest, 8);
    out.set(this.newDigest, 24);
    dv.setUint32(40, this.patches.length, true);
    let pos = 44;
    for (const p of this.patches) {
      dv.setUint32(pos, p.offset8b, true);
      dv.setUint16(pos + 4, p.bytes.length, true);
      pos += 6;
      out.set(p.bytes, pos);
      pos += p.bytes.length;
    }
    return out;
  }

  static decode(data: Uint8Array): RsDelta {
    if (data.length < 44) throw new Error("ERR_INVALID_DELTA");
    for (let i = 0; i < 8; i++) if (data[i] !== DELTA_MAGIC[i]) throw new Error("ERR_INVALID_DELTA");
    const dv = new DataView(data.buffer, data.byteOffset, data.byteLength);
    const baseDigest = data.slice(8, 24);
    const newDigest = data.slice(24, 40);
    const cnt = dv.getUint32(40, true);
    if (cnt > Math.floor((data.length - 44) / 6)) throw new Error("ERR_INVALID_DELTA");
    const patches: DeltaPatchEntry[] = [];
    let pos = 44;
    for (let i = 0; i < cnt; i++) {
      if (pos + 6 > data.length) throw new Error("ERR_INVALID_DELTA");
      const off8 = dv.getUint32(pos, true);
      const plen = dv.getUint16(pos + 4, true);
      pos += 6;
      if (pos + plen > data.length) throw new Error("ERR_INVALID_DELTA");
      patches.push({ offset8b: off8, bytes: data.slice(pos, pos + plen) });
      pos += plen;
    }
    if (pos !== data.length) throw new Error("ERR_INVALID_DELTA");
    return new RsDelta(baseDigest, newDigest, patches);
  }

  applyInPlace(image: Uint8Array): void {
    const cur = blockDigest128(image, image.length);
    for (let i = 0; i < 16; i++) if (cur[i] !== this.baseDigest[i]) throw new Error("ERR_DIGEST_MISMATCH (base)");
    for (const p of this.patches) {
      const off = p.offset8b * 8;
      if (off < StructSpec.HDR_SIZE_BYTES || off + p.bytes.length > image.length) throw new Error("ERR_INVALID_DELTA");
      image.set(p.bytes, off);
    }
    const after = blockDigest128(image, image.length);
    for (let i = 0; i < 16; i++) if (after[i] !== this.newDigest[i]) throw new Error("ERR_DIGEST_MISMATCH (after)");
    const dv = new DataView(image.buffer, image.byteOffset, image.byteLength);
    if ((dv.getUint32(StructSpec.HDR_OFF_FEATURES, true) & StructSpec.FEAT_CANONICAL_DIGEST) !== 0) {
      image.set(after, StructSpec.HDR_OFF_DIGEST);
    }
  }
}

// ---- Chrome / Browser Storage & GPU Helpers (OPFS FileSystemSyncAccessHandle + WebGPU) ----

export interface OpfsFileHandleLike {
  createSyncAccessHandle?: () => Promise<{
    getSize(): number;
    read(buffer: ArrayBufferView, options?: { at?: number }): number;
    write(buffer: ArrayBufferView, options?: { at?: number }): number;
    truncate(newSize: number): void;
    flush(): void;
    close(): void;
  }>;
  getFile(): Promise<{ arrayBuffer(): Promise<ArrayBuffer> }>;
  createWritable(): Promise<{ write(data: Uint8Array): Promise<void>; close(): Promise<void> }>;
}

export interface OpfsDirectoryLike {
  getFileHandle(name: string, options?: { create?: boolean }): Promise<OpfsFileHandleLike>;
}

/**
 * Chrome Origin Private File System (OPFS) persistence for verified Rev 4 `RKSTRUCT` blocks.
 * Automatically uses `FileSystemSyncAccessHandle` in Dedicated WebWorkers for zero-copy synchronous
 * page-aligned binary I/O, falling back to `FileSystemWritableFileStream` on the main thread.
 */
export class OpfsBlockStore {
  private readonly dirPromise: Promise<OpfsDirectoryLike>;

  constructor(rootDir?: OpfsDirectoryLike) {
    this.dirPromise = rootDir
      ? Promise.resolve(rootDir)
      : (globalThis.navigator as unknown as { storage: { getDirectory(): Promise<OpfsDirectoryLike> } }).storage.getDirectory();
  }

  async writeBlock(fileName: string, blockBytes: Uint8Array): Promise<void> {
    const dir = await this.dirPromise;
    const handle = await dir.getFileHandle(fileName, { create: true });
    if (typeof handle.createSyncAccessHandle === "function") {
      const access = await handle.createSyncAccessHandle();
      try {
        access.truncate(0);
        access.write(blockBytes, { at: 0 });
        access.flush();
      } finally {
        access.close();
      }
      return;
    }
    const writable = await handle.createWritable();
    await writable.write(blockBytes);
    await writable.close();
  }

  async readBlock(fileName: string, verify = true): Promise<StructBlock> {
    const dir = await this.dirPromise;
    const handle = await dir.getFileHandle(fileName, { create: false });
    let bytes: Uint8Array;
    if (typeof handle.createSyncAccessHandle === "function") {
      const access = await handle.createSyncAccessHandle();
      try {
        const size = access.getSize();
        bytes = new Uint8Array(size);
        access.read(bytes, { at: 0 });
      } finally {
        access.close();
      }
    } else {
      const file = await handle.getFile();
      bytes = new Uint8Array(await file.arrayBuffer());
    }
    if (verify) {
      const res = await verifyBlockAsync(bytes);
      if (!res.ok) throw new Error(`OPFS StructBlock verification failed: ${res.error}`);
      return StructBlock.open(bytes, false);
    }
    return StructBlock.open(bytes, false);
  }
}

export interface GpuQueueLike {
  writeBuffer(buffer: unknown, bufferOffset: number, data: ArrayBufferView, dataOffset?: number, size?: number): void;
}

export interface GpuDeviceLike {
  queue: GpuQueueLike;
}

/**
 * Zero-repacking upload of an 8-byte-aligned Rev 4 `RKSTRUCT` block (or tiled slice) directly to a
 * Chrome WebGPU `GPUBuffer`. Rev 4's 8-byte alignment satisfies WebGPU's 4-byte `writeBuffer` contract.
 */
export function writeStructToGpuBuffer(
  device: GpuDeviceLike,
  gpuBuffer: unknown,
  blockBytes: Uint8Array,
  dstByteOffset = 0,
  srcByteOffset = 0,
  byteLength: number = blockBytes.byteLength - srcByteOffset,
): void {
  if ((dstByteOffset & 3) !== 0 || (byteLength & 3) !== 0) {
    throw new Error(`WebGPU writeBuffer requires 4-byte aligned offset/length (got dst=${dstByteOffset}, len=${byteLength})`);
  }
  device.queue.writeBuffer(gpuBuffer, dstByteOffset, blockBytes, srcByteOffset, byteLength);
}

export type GpuPacking = "STD140" | "STD430" | "WGSL_STORAGE";
export type GpuAlignBytes = 16 | 64 | 256;

export interface GpuLayoutOptions {
  align?: GpuAlignBytes;
  packing?: GpuPacking;
}

/**
 * Finalizes a Rev 4 `ShapeDef` for zero-repack GPU buffer upload (`16` std140 vec4, `64` SIMD/cache-line,
 * or `256` WebGPU dynamic UBO offset alignment). Wire alignment stays bounded at Rev 4's 64-byte limit
 * while `rowSize` is padded to an exact multiple of `align`.
 */
export function finalizeGpuLayout(
  shape: ShapeDef,
  allShapes: readonly ShapeDef[] = [],
  options: GpuLayoutOptions = {},
): ShapeDef & { gpuAlign: GpuAlignBytes; gpuPacking: GpuPacking } {
  const align = options.align ?? 16;
  const packing = options.packing ?? "STD140";
  if (align !== 16 && align !== 64 && align !== 256) {
    throw new Error(`@GpuLayout align must be 16, 64, or 256 (got ${align})`);
  }
  const finalized = finalizeLayout(shape, allShapes);
  if ((finalized.flags & StructSpec.SFLAG_NO_HEAP_REFS) === 0) {
    throw new Error(`GPU struct '${finalized.name}' must not contain heap references`);
  }
  finalized.alignment = Math.max(finalized.alignment, Math.min(align, 64));
  finalized.rowSize = alignUp(finalized.rowSize, align);
  return Object.assign(finalized, { gpuAlign: align, gpuPacking: packing });
}

function gpuScalarInfo(kind: number): { glsl: string; wgsl: string; cpp: string; bytes: number } {
  switch (kind) {
    case SlotKind.F32: return { glsl: "float", wgsl: "f32", cpp: "float", bytes: 4 };
    case SlotKind.I32: return { glsl: "int", wgsl: "i32", cpp: "int32_t", bytes: 4 };
    case SlotKind.U32: return { glsl: "uint", wgsl: "u32", cpp: "uint32_t", bytes: 4 };
    case SlotKind.I64: return { glsl: "uvec2", wgsl: "vec2<u32>", cpp: "int64_t", bytes: 8 };
    case SlotKind.U64: return { glsl: "uvec2", wgsl: "vec2<u32>", cpp: "uint64_t", bytes: 8 };
    case SlotKind.F64: return { glsl: "uvec2", wgsl: "vec2<u32>", cpp: "double", bytes: 8 };
    default: return { glsl: "uint", wgsl: "u32", cpp: "uint32_t", bytes: 4 };
  }
}

export function emitGlslStruct(
  shape: ShapeDef & { gpuAlign?: number; gpuPacking?: GpuPacking },
): string {
  const align = shape.gpuAlign ?? Math.max(16, shape.alignment);
  const qualifier = shape.gpuPacking === "STD140" ? "std140" : "std430";
  const sorted = [...shape.fields].sort((a, b) => a.offset - b.offset);
  const lines = [
    `// Generated by @reaktor/struct (@GpuLayout align=${align}, ${qualifier})`,
    `struct ${shape.name} {`,
  ];
  let cursor = 0, pad = 0;
  for (const f of sorted) {
    while (cursor + 4 <= f.offset) {
      lines.push(`    uint _pad${pad++}; // @offset ${cursor}`);
      cursor += 4;
    }
    const t = gpuScalarInfo(f.kind);
    lines.push(`    ${t.glsl} ${f.name}; // @offset ${f.offset}`);
    cursor = f.offset + t.bytes;
  }
  while (cursor < shape.rowSize) {
    lines.push(`    uint _pad${pad++}; // @offset ${cursor}`);
    cursor += 4;
  }
  lines.push(`};`, `// layout(${qualifier}) readonly buffer ${shape.name}Buffer { ${shape.name} items[]; };`);
  return lines.join("\n");
}

export function emitWgslStruct(
  shape: ShapeDef & { gpuAlign?: number },
): string {
  const align = shape.gpuAlign ?? Math.max(16, shape.alignment);
  const sorted = [...shape.fields].sort((a, b) => a.offset - b.offset);
  const lines = [
    `// Generated by @reaktor/struct (@GpuLayout align=${align}, stride=${shape.rowSize})`,
    `struct ${shape.name} {`,
  ];
  let cursor = 0, pad = 0;
  for (const f of sorted) {
    while (cursor + 4 <= f.offset) {
      lines.push(`    @size(4) _pad${pad++}: u32, // @offset ${cursor}`);
      cursor += 4;
    }
    const t = gpuScalarInfo(f.kind);
    const alignAttr = f.offset === 0 && align >= 16 ? "@align(16) " : "";
    lines.push(`    ${alignAttr}@size(${t.bytes}) ${f.name}: ${t.wgsl}, // @offset ${f.offset}`);
    cursor = f.offset + t.bytes;
  }
  while (cursor < shape.rowSize) {
    lines.push(`    @size(4) _pad${pad++}: u32, // @offset ${cursor}`);
    cursor += 4;
  }
  lines.push(`};`);
  return lines.join("\n");
}

export function emitCpp23GpuStruct(
  shape: ShapeDef & { gpuAlign?: number },
): string {
  const align = shape.gpuAlign ?? Math.max(16, shape.alignment);
  const sorted = [...shape.fields].sort((a, b) => a.offset - b.offset);
  const lines = [
    `// Generated by @reaktor/struct (@GpuLayout align=${align}, stride=${shape.rowSize})`,
    `struct alignas(${align}) ${shape.name} {`,
  ];
  let cursor = 0, pad = 0;
  for (const f of sorted) {
    if (f.offset > cursor) {
      lines.push(`    uint8_t _pad${pad++}[${f.offset - cursor}];`);
    }
    const t = gpuScalarInfo(f.kind);
    lines.push(`    ${t.cpp} ${f.name}; // @offset ${f.offset}`);
    cursor = f.offset + t.bytes;
  }
  if (shape.rowSize > cursor) {
    lines.push(`    uint8_t _pad${pad++}[${shape.rowSize - cursor}];`);
  }
  lines.push(`};`, `static_assert(sizeof(${shape.name}) == ${shape.rowSize});`);
  for (const f of sorted) {
    lines.push(`static_assert(offsetof(${shape.name}, ${f.name}) == ${f.offset});`);
  }
  return lines.join("\n");
}
