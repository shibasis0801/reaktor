// @reaktor/ffi — Browser/Worker/Hermes/Node-portable RFFI/1 binary wire framing, FNV-1a opId,
// 4-mode streaming + KIND_CREDIT flow control, 1-RTT promise pipelining (FLAG_PIPELINED),
// RsDelta LiveState patching, Binary WebSocket transport, Hermes JSI adapter, and compile-time macros.
// ZERO Node.js built-in imports: safe for Chrome, Safari, Firefox, WebWorkers, Cloudflare Workers, and Hermes.

import { RsDelta } from "../../struct/src/index.ts";

export interface Service<Id extends string = string, Version extends number = 1> {
  readonly __reaktorServiceId?: Id;
  readonly __reaktorServiceVersion?: Version;
}

export const RffiProtocol = {
  MAGIC_LO: 0x52, // 'R'
  MAGIC_HI: 0x46, // 'F'
  VERSION: 1,
  HEADER_BYTES: 16,
  PROMISE_REF_BYTES: 8,
  KIND_ASK: 0x1,
  KIND_ANSWER: 0x2,
  KIND_OPEN: 0x3,
  KIND_ITEM: 0x4,
  KIND_END: 0x5,
  KIND_CANCEL: 0x6,
  KIND_CREDIT: 0x7,
  KIND_HANDSHAKE: 0x8,
  KIND_PING: 0x9,
  KIND_PONG: 0xa,
  KIND_EVENT: 0xb,
  FLAG_NONE: 0x00,
  FLAG_PREVERIFIED: 0x01,
  FLAG_RS_DELTA: 0x02,
  FLAG_HAS_DEADLINE: 0x04,
  FLAG_PIPELINED: 0x08,
  FLAG_STRUCT_BLOCK: 0x10,
  FLAG_NAMED_OP: 0x20,
  FLAG_CLIENT_STREAM: 0x40,
  FLAG_CREDIT_FLOW: 0x80,
  OK: 0,
  ERR_REJECTED: 100,
  ERR_UNKNOWN_OP: 101,
  ERR_INVALID_ARG: 102,
  ERR_PIPELINE_BROKEN: 103,
  ERR_UNAVAILABLE: 200,
  ERR_CLOSED: 201,
  ERR_BUFFER_TOO_SMALL: 204,
  ERR_CONTRACT_DRIFT: 400,
} as const;

const utf8 = new TextEncoder();

/**
 * The 32-bit FNV-1a opId of `value`'s UTF-8 bytes, bit-identical to Kotlin's `fnv1a32`, C++ `rffi_fnv1a32` and
 * the Python wire hash. TextEncoder writes a lone surrogate as U+FFFD, the same rule the other languages apply,
 * so every string has one id everywhere. ASCII ids are unchanged from the older UTF-16 code-unit hash.
 */
export function fnv1a32(value: string): number {
  let hash = 0x811c9dc5;
  for (const byte of utf8.encode(value)) {
    hash = Math.imul(hash ^ byte, 0x01000193);
  }
  return hash >>> 0;
}

const EMPTY_BYTES = new Uint8Array(0);

export function encodeFrame(
  kind: number,
  flags: number,
  callId: number,
  opIdOrStatus: number,
  payload: Uint8Array = EMPTY_BYTES,
): Uint8Array {
  const out = new Uint8Array(RffiProtocol.HEADER_BYTES + payload.length);
  const dv = new DataView(out.buffer);
  out[0] = RffiProtocol.MAGIC_LO;
  out[1] = RffiProtocol.MAGIC_HI;
  out[2] = ((RffiProtocol.VERSION & 0x0f) << 4) | (kind & 0x0f);
  out[3] = flags & 0xff;
  dv.setUint32(4, callId >>> 0, true);
  dv.setUint32(8, opIdOrStatus >>> 0, true);
  dv.setUint32(12, payload.length >>> 0, true);
  if (payload.length > 0) out.set(payload, RffiProtocol.HEADER_BYTES);
  return out;
}

export function encodePromiseRef(parentCallId: number, extractOffset = 0xffff, extractLen = 0): Uint8Array {
  const ref = new Uint8Array(RffiProtocol.PROMISE_REF_BYTES);
  const dv = new DataView(ref.buffer);
  dv.setUint32(0, parentCallId >>> 0, true);
  dv.setUint16(4, extractOffset & 0xffff, true);
  dv.setUint16(6, extractLen & 0xffff, true);
  return ref;
}

export interface RffiFrame {
  kind: number;
  flags: number;
  callId: number;
  opIdOrStatus: number;
  payload: Uint8Array;
}

export const MAX_FRAME_PAYLOAD_BYTES = 16 * 1024 * 1024;
export const MAX_CREDIT_GRANT = 1_048_576;

export class RffiFrameDecoder {
  private buf: Uint8Array = EMPTY_BYTES;
  private readonly maxPayloadBytes: number;
  private readonly zeroCopySingleFrame: boolean;

  constructor(maxPayloadBytes: number = MAX_FRAME_PAYLOAD_BYTES, zeroCopySingleFrame = false) {
    this.maxPayloadBytes = maxPayloadBytes;
    this.zeroCopySingleFrame = zeroCopySingleFrame;
  }

  feed(chunk: Uint8Array, onFrame: (f: RffiFrame) => void): void {
    if (chunk.length === 0) return;
    const maxBuffered = RffiProtocol.HEADER_BYTES + this.maxPayloadBytes;
    if (this.buf.length + chunk.length > maxBuffered * 2) {
      this.buf = EMPTY_BYTES;
      throw new Error("RFFI frame buffer exceeded maximum allowed size");
    }

    // Zero-copy fast path when no partial tail is buffered (common case for WebSocket / Worker messages).
    let src: Uint8Array;
    const ownedSingleChunk = this.buf.length === 0;
    if (ownedSingleChunk) {
      src = chunk;
    } else {
      const merged = new Uint8Array(this.buf.length + chunk.length);
      merged.set(this.buf, 0);
      merged.set(chunk, this.buf.length);
      src = merged;
    }

    let pos = 0;
    const dv = new DataView(src.buffer, src.byteOffset, src.byteLength);
    while (src.length - pos >= RffiProtocol.HEADER_BYTES) {
      if (src[pos] !== RffiProtocol.MAGIC_LO || src[pos + 1] !== RffiProtocol.MAGIC_HI) {
        this.buf = EMPTY_BYTES;
        throw new Error("Invalid RFFI frame magic");
      }
      const version = (src[pos + 2] >>> 4) & 0x0f;
      if (version !== RffiProtocol.VERSION) {
        this.buf = EMPTY_BYTES;
        throw new Error("Unsupported RFFI frame version");
      }
      const kind = src[pos + 2] & 0x0f;
      const flags = src[pos + 3];
      const callId = dv.getUint32(pos + 4, true);
      const opIdOrStatus = dv.getUint32(pos + 8, true);
      const payloadLen = dv.getUint32(pos + 12, true);
      if (payloadLen > this.maxPayloadBytes) {
        this.buf = EMPTY_BYTES;
        throw new Error(`RFFI frame payload ${payloadLen} exceeds max ${this.maxPayloadBytes}`);
      }
      const frameLen = RffiProtocol.HEADER_BYTES + payloadLen;
      if (src.length - pos < frameLen) break;
      const payload = payloadLen === 0
        ? EMPTY_BYTES
        : (this.zeroCopySingleFrame && ownedSingleChunk && pos === 0 && frameLen === src.length)
        ? src.subarray(RffiProtocol.HEADER_BYTES, frameLen)
        : src.slice(pos + RffiProtocol.HEADER_BYTES, pos + frameLen);
      onFrame({ kind, flags, callId, opIdOrStatus, payload });
      pos += frameLen;
    }
    this.buf = pos === src.length ? EMPTY_BYTES : src.slice(pos);
  }
}

export class AsyncQueue<T> implements AsyncIterable<T> {
  private items: T[] = [];
  private waiters: Array<{ resolve: (r: IteratorResult<T>) => void; reject: (e: Error) => void }> = [];
  private closed = false;
  private error: Error | null = null;

  push(item: T): void {
    if (this.closed) return;
    const w = this.waiters.shift();
    if (w) w.resolve({ value: item, done: false });
    else this.items.push(item);
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    while (this.waiters.length > 0) this.waiters.shift()!.resolve({ value: undefined as unknown as T, done: true });
  }

  fail(err: Error): void {
    if (this.closed) return;
    this.closed = true;
    this.error = err;
    while (this.waiters.length > 0) this.waiters.shift()!.reject(err);
  }

  [Symbol.asyncIterator](): AsyncIterator<T> {
    return {
      next: () => {
        if (this.items.length > 0) return Promise.resolve({ value: this.items.shift()!, done: false });
        if (this.error) {
          const e = this.error;
          this.error = null;
          return Promise.reject(e);
        }
        if (this.closed) return Promise.resolve({ value: undefined as unknown as T, done: true });
        return new Promise((resolve, reject) => this.waiters.push({ resolve, reject }));
      },
    };
  }
}

class CreditGate {
  private credits: number;
  private waiters: Array<() => void> = [];
  cancelled = false;

  constructor(initial: number) {
    this.credits = initial;
  }

  grant(delta: number): void {
    this.credits += delta;
    while (this.credits > 0 && this.waiters.length > 0) {
      this.credits--;
      this.waiters.shift()!();
    }
  }

  cancel(): void {
    this.cancelled = true;
    while (this.waiters.length > 0) this.waiters.shift()!();
  }

  async acquire(): Promise<boolean> {
    if (this.cancelled) return false;
    if (this.credits > 0) {
      this.credits--;
      return true;
    }
    await new Promise<void>((resolve) => this.waiters.push(resolve));
    return !this.cancelled;
  }
}

export interface RffiTransport {
  callRaw(opId: number, reqBytes: Uint8Array): Promise<Uint8Array>;
  callPipelineRaw?(opIds: readonly number[], firstReqBytes: Uint8Array): Promise<Uint8Array>;
  serverStreamRaw(opId: number, reqBytes: Uint8Array, initialCredits?: number): AsyncIterable<Uint8Array>;
  clientStreamRaw(opId: number, reqs: AsyncIterable<Uint8Array>): Promise<Uint8Array>;
  bidiStreamRaw(opId: number, reqs: AsyncIterable<Uint8Array>, initialCredits?: number): AsyncIterable<Uint8Array>;
  close(): void;
}

export type RffiUnaryHandler = (reqBytes: Uint8Array) => Promise<Uint8Array> | Uint8Array;
export type RffiStreamHandlerEntry =
  | RffiUnaryHandler
  | { kind: "server_stream"; deltaSync?: boolean; handle: (reqBytes: Uint8Array) => AsyncIterable<Uint8Array> }
  | { kind: "client_stream"; handle: (reqs: AsyncIterable<Uint8Array>) => Promise<Uint8Array> }
  | { kind: "bidi"; handle: (reqs: AsyncIterable<Uint8Array>) => AsyncIterable<Uint8Array> };

export type RffiHandlerMap = Map<number, RffiStreamHandlerEntry>;

/**
 * Shared multiplexed binary RFFI/1 client base used identically across TCP (`TcpRffiClient`),
 * Binary WebSocket (`WsRffiTransport`), WebTransport (`WebTransportRffiTransport`), and WebWorkers.
 * Supports unary, 1-RTT promise pipelining (`FLAG_PIPELINED`), 4-mode streaming, real `KIND_CREDIT`
 * backpressure windowing, `KIND_CANCEL`, and `FLAG_RS_DELTA` live state patching.
 */
export class MultiplexedRffiClient implements RffiTransport {
  private nextCallId = 1;
  private pending = new Map<number, { resolve: (b: Uint8Array) => void; reject: (e: Error) => void }>();
  private streams = new Map<number, AsyncQueue<{ payload: Uint8Array; flags: number }>>();
  private readonly writeRaw: (frame: Uint8Array) => void;
  private readonly sendFrameOverride?: (
    kind: number,
    flags: number,
    callId: number,
    opIdOrStatus: number,
    payload: Uint8Array,
  ) => void;
  private readonly closeRaw: () => void;

  constructor(
    writeRaw: (frame: Uint8Array) => void,
    closeRaw: () => void,
    sendFrameOverride?: (
      kind: number,
      flags: number,
      callId: number,
      opIdOrStatus: number,
      payload: Uint8Array,
    ) => void,
  ) {
    this.writeRaw = writeRaw;
    this.closeRaw = closeRaw;
    this.sendFrameOverride = sendFrameOverride;
  }

  protected nextId(): number {
    return this.nextCallId++;
  }

  protected registerPending(
    callId: number,
    resolve: (b: Uint8Array) => void,
    reject: (e: Error) => void,
  ): void {
    this.pending.set(callId, { resolve, reject });
  }

  protected sendFrame(
    kind: number,
    flags: number,
    callId: number,
    opIdOrStatus: number,
    payload: Uint8Array = EMPTY_BYTES,
  ): void {
    if (this.sendFrameOverride) {
      this.sendFrameOverride(kind, flags, callId, opIdOrStatus, payload);
    } else {
      this.writeRaw(encodeFrame(kind, flags, callId, opIdOrStatus, payload));
    }
  }

  onFrame(frame: RffiFrame): void {
    if (frame.kind === RffiProtocol.KIND_ANSWER) {
      const entry = this.pending.get(frame.callId);
      if (!entry) return;
      this.pending.delete(frame.callId);
      if (frame.opIdOrStatus !== RffiProtocol.OK) {
        entry.reject(new Error(`RFFI call failed with status=${frame.opIdOrStatus}`));
      } else {
        entry.resolve(frame.payload);
      }
    } else if (frame.kind === RffiProtocol.KIND_ITEM) {
      this.streams.get(frame.callId)?.push({ payload: frame.payload, flags: frame.flags });
    } else if (frame.kind === RffiProtocol.KIND_END) {
      const q = this.streams.get(frame.callId);
      if (!q) return;
      this.streams.delete(frame.callId);
      if (frame.opIdOrStatus !== RffiProtocol.OK) {
        q.fail(new Error(`RFFI stream ended with status=${frame.opIdOrStatus}`));
      } else {
        q.close();
      }
    } else if (frame.kind === RffiProtocol.KIND_PING) {
      this.sendFrame(RffiProtocol.KIND_PONG, 0, frame.callId, 0, frame.payload);
    }
  }

  onError(err: Error): void {
    for (const [, p] of this.pending) p.reject(err);
    this.pending.clear();
    for (const [, q] of this.streams) q.fail(err);
    this.streams.clear();
  }

  callRaw(opId: number, reqBytes: Uint8Array): Promise<Uint8Array> {
    const callId = this.nextCallId++;
    return new Promise((resolve, reject) => {
      this.pending.set(callId, { resolve, reject });
      this.sendFrame(RffiProtocol.KIND_ASK, 0, callId, opId, reqBytes);
    });
  }

  /**
   * 1-RTT Cap'n Proto-style promise-pipelined call chain (`FLAG_PIPELINED` + 8-byte `rffi_promise_ref_t`).
   * Coalesces all hops into a single binary write so an N-hop chain completes in 1 network RTT.
   */
  callPipelineRaw(opIds: readonly number[], firstReqBytes: Uint8Array): Promise<Uint8Array> {
    if (opIds.length === 0) return Promise.reject(new Error("opIds must not be empty"));
    const callIds: number[] = [];
    const frames: Uint8Array[] = [];
    let totalLen = 0;
    for (let i = 0; i < opIds.length; i++) {
      const cid = this.nextCallId++;
      callIds.push(cid);
      const frame = i === 0
        ? encodeFrame(RffiProtocol.KIND_ASK, RffiProtocol.FLAG_NONE, cid, opIds[i], firstReqBytes)
        : encodeFrame(
            RffiProtocol.KIND_ASK,
            RffiProtocol.FLAG_PIPELINED,
            cid,
            opIds[i],
            encodePromiseRef(callIds[i - 1]),
          );
      frames.push(frame);
      totalLen += frame.length;
    }
    const coalesced = new Uint8Array(totalLen);
    let pos = 0;
    for (const f of frames) {
      coalesced.set(f, pos);
      pos += f.length;
    }
    const finalCallId = callIds[callIds.length - 1];
    return new Promise((resolve, reject) => {
      this.pending.set(finalCallId, { resolve, reject });
      this.writeRaw(coalesced);
    });
  }

  async *serverStreamRaw(opId: number, reqBytes: Uint8Array, initialCredits = 8): AsyncIterable<Uint8Array> {
    const callId = this.nextCallId++;
    const q = new AsyncQueue<{ payload: Uint8Array; flags: number }>();
    this.streams.set(callId, q);
    const flags = initialCredits > 0 ? RffiProtocol.FLAG_CREDIT_FLOW : 0;
    this.sendFrame(RffiProtocol.KIND_OPEN, flags, callId, opId, reqBytes);
    if (initialCredits > 0) {
      this.sendFrame(RffiProtocol.KIND_CREDIT, 0, callId, initialCredits);
    }
    const lowWater = Math.max(1, initialCredits >> 1);
    let consumed = 0;
    let lastImage: Uint8Array | null = null;
    try {
      for await (const item of q) {
        let block: Uint8Array;
        if ((item.flags & RffiProtocol.FLAG_RS_DELTA) !== 0) {
          if (!lastImage) throw new Error("Received RS_DELTA without initial snapshot");
          RsDelta.decode(item.payload).applyInPlace(lastImage);
          block = lastImage.slice();
        } else {
          lastImage = item.payload.slice();
          block = lastImage;
        }
        yield block;
        if (initialCredits > 0) {
          consumed++;
          if (consumed >= lowWater) {
            this.sendFrame(RffiProtocol.KIND_CREDIT, 0, callId, consumed);
            consumed = 0;
          }
        }
      }
    } finally {
      if (this.streams.delete(callId)) {
        this.sendFrame(RffiProtocol.KIND_CANCEL, 0, callId, 0);
      }
    }
  }

  async clientStreamRaw(opId: number, reqs: AsyncIterable<Uint8Array>): Promise<Uint8Array> {
    const callId = this.nextCallId++;
    const answerPromise = new Promise<Uint8Array>((resolve, reject) => {
      this.pending.set(callId, { resolve, reject });
    });
    this.sendFrame(RffiProtocol.KIND_OPEN, RffiProtocol.FLAG_CLIENT_STREAM, callId, opId);
    for await (const chunk of reqs) {
      this.sendFrame(RffiProtocol.KIND_ITEM, 0, callId, RffiProtocol.OK, chunk);
    }
    this.sendFrame(RffiProtocol.KIND_END, 0, callId, RffiProtocol.OK);
    return answerPromise;
  }

  async *bidiStreamRaw(opId: number, reqs: AsyncIterable<Uint8Array>, initialCredits = 8): AsyncIterable<Uint8Array> {
    const callId = this.nextCallId++;
    const q = new AsyncQueue<{ payload: Uint8Array; flags: number }>();
    this.streams.set(callId, q);
    const flags = RffiProtocol.FLAG_CLIENT_STREAM | (initialCredits > 0 ? RffiProtocol.FLAG_CREDIT_FLOW : 0);
    this.sendFrame(RffiProtocol.KIND_OPEN, flags, callId, opId);
    if (initialCredits > 0) {
      this.sendFrame(RffiProtocol.KIND_CREDIT, 0, callId, initialCredits);
    }
    const pump = (async () => {
      for await (const chunk of reqs) {
        this.sendFrame(RffiProtocol.KIND_ITEM, 0, callId, RffiProtocol.OK, chunk);
      }
      this.sendFrame(RffiProtocol.KIND_END, 0, callId, RffiProtocol.OK);
    })();
    const lowWater = Math.max(1, initialCredits >> 1);
    let consumed = 0;
    try {
      for await (const item of q) {
        yield item.payload;
        if (initialCredits > 0) {
          consumed++;
          if (consumed >= lowWater) {
            this.sendFrame(RffiProtocol.KIND_CREDIT, 0, callId, consumed);
            consumed = 0;
          }
        }
      }
      await pump;
    } finally {
      if (this.streams.delete(callId)) {
        this.sendFrame(RffiProtocol.KIND_CANCEL, 0, callId, 0);
      }
    }
  }

  close(): void {
    this.closeRaw();
  }
}

interface PipelinedResult {
  status: number;
  payload: Uint8Array;
}

/**
 * Shared RFFI/1 connection handler serving unary + 1-RTT `FLAG_PIPELINED` promise chains +
 * 4-mode streaming + `KIND_CREDIT` + `RsDelta` across TCP, WebSocket, WebTransport, and WebWorkers.
 */
export class RffiServerSession {
  private readonly handlers: RffiHandlerMap;
  private readonly sendFrameFn: (
    kind: number,
    flags: number,
    callId: number,
    opIdOrStatus: number,
    payload?: Uint8Array,
  ) => void;
  private readonly gates = new Map<number, CreditGate>();
  private readonly inbounds = new Map<number, AsyncQueue<Uint8Array>>();
  private readonly pipelineResults = new Map<number, PipelinedResult | Promise<PipelinedResult>>();
  private activeAsyncOps = 0;

  constructor(
    handlers: RffiHandlerMap,
    writeRaw: (frame: Uint8Array) => void,
    sendFrame?: (
      kind: number,
      flags: number,
      callId: number,
      opIdOrStatus: number,
      payload?: Uint8Array,
    ) => void,
  ) {
    this.handlers = handlers;
    this.sendFrameFn = sendFrame ??
      ((kind, flags, callId, opIdOrStatus, payload = EMPTY_BYTES) => {
        writeRaw(encodeFrame(kind, flags, callId, opIdOrStatus, payload));
      });
  }

  get hasPendingAsync(): boolean {
    return this.activeAsyncOps > 0 || this.inbounds.size > 0 || this.gates.size > 0;
  }

  private recordPipelineResult(callId: number, entry: PipelinedResult | Promise<PipelinedResult>): void {
    this.pipelineResults.set(callId, entry);
    if (this.pipelineResults.size > 1024) {
      const oldest = this.pipelineResults.keys().next().value;
      if (oldest !== undefined) this.pipelineResults.delete(oldest);
    }
  }

  handleFrame(frame: RffiFrame): void {
    if (frame.kind === RffiProtocol.KIND_PING) {
      this.sendFrameFn(RffiProtocol.KIND_PONG, 0, frame.callId, 0, frame.payload);
      return;
    }
    if (frame.kind === RffiProtocol.KIND_CREDIT) {
      if (frame.opIdOrStatus > 0) {
        this.gates.get(frame.callId)?.grant(Math.min(frame.opIdOrStatus, MAX_CREDIT_GRANT));
      }
      return;
    }
    if (frame.kind === RffiProtocol.KIND_CANCEL) {
      this.gates.get(frame.callId)?.cancel();
      this.gates.delete(frame.callId);
      this.inbounds.get(frame.callId)?.close();
      this.inbounds.delete(frame.callId);
      return;
    }
    if (frame.kind === RffiProtocol.KIND_ITEM) {
      this.inbounds.get(frame.callId)?.push(frame.payload);
      return;
    }
    if (frame.kind === RffiProtocol.KIND_END) {
      this.inbounds.get(frame.callId)?.close();
      this.inbounds.delete(frame.callId);
      return;
    }
    if (frame.kind === RffiProtocol.KIND_ASK) {
      this.handleAsk(frame);
      return;
    }
    if (frame.kind === RffiProtocol.KIND_OPEN) {
      this.handleOpen(frame);
    }
  }

  private handleAsk(frame: RffiFrame): void {
    const isPipelined = (frame.flags & RffiProtocol.FLAG_PIPELINED) !== 0;
    const h = this.handlers.get(frame.opIdOrStatus >>> 0);

    // Zero-Promise synchronous fast path for non-pipelined unary handlers.
    if (!isPipelined) {
      if (!h || typeof h !== "function") {
        this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_UNKNOWN_OP);
        this.recordPipelineResult(frame.callId, { status: RffiProtocol.ERR_UNKNOWN_OP, payload: EMPTY_BYTES });
        return;
      }
      try {
        const result = h(frame.payload);
        if (result && typeof (result as PromiseLike<Uint8Array>).then === "function") {
          this.activeAsyncOps++;
          const execPromise = (result as Promise<Uint8Array>).then(
            (resp): PipelinedResult => {
              this.activeAsyncOps--;
              this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.OK, resp);
              return { status: RffiProtocol.OK, payload: resp };
            },
            (): PipelinedResult => {
              this.activeAsyncOps--;
              this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_REJECTED);
              return { status: RffiProtocol.ERR_REJECTED, payload: EMPTY_BYTES };
            },
          );
          this.recordPipelineResult(frame.callId, execPromise);
        } else {
          const resp = result as Uint8Array;
          this.recordPipelineResult(frame.callId, { status: RffiProtocol.OK, payload: resp });
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.OK, resp);
        }
      } catch {
        this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_REJECTED);
        this.recordPipelineResult(frame.callId, { status: RffiProtocol.ERR_REJECTED, payload: EMPTY_BYTES });
      }
      return;
    }

    this.activeAsyncOps++;
    const execPromise: Promise<PipelinedResult> = (async () => {
      try {
        if (frame.payload.length < RffiProtocol.PROMISE_REF_BYTES) {
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_CONTRACT_DRIFT);
          return { status: RffiProtocol.ERR_CONTRACT_DRIFT, payload: EMPTY_BYTES };
        }
        const dv = new DataView(frame.payload.buffer, frame.payload.byteOffset, frame.payload.byteLength);
        const parentCallId = dv.getUint32(0, true);
        const extractOffset = dv.getUint16(4, true);
        const extractLen = dv.getUint16(6, true);
        const parentEntry = this.pipelineResults.get(parentCallId);
        if (!parentEntry) {
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_PIPELINE_BROKEN);
          return { status: RffiProtocol.ERR_PIPELINE_BROKEN, payload: EMPTY_BYTES };
        }
        const parentRes = await parentEntry;
        if (parentRes.status !== RffiProtocol.OK) {
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_PIPELINE_BROKEN);
          return { status: RffiProtocol.ERR_PIPELINE_BROKEN, payload: EMPTY_BYTES };
        }
        let inputPayload: Uint8Array;
        if (extractOffset === 0xffff) {
          inputPayload = parentRes.payload;
        } else if (extractOffset + extractLen <= parentRes.payload.length) {
          inputPayload = parentRes.payload.subarray(extractOffset, extractOffset + extractLen);
        } else {
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_CONTRACT_DRIFT);
          return { status: RffiProtocol.ERR_CONTRACT_DRIFT, payload: EMPTY_BYTES };
        }

        if (!h || typeof h !== "function") {
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_UNKNOWN_OP);
          return { status: RffiProtocol.ERR_UNKNOWN_OP, payload: EMPTY_BYTES };
        }
        try {
          const resp = await h(inputPayload);
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.OK, resp);
          return { status: RffiProtocol.OK, payload: resp };
        } catch {
          this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_REJECTED);
          return { status: RffiProtocol.ERR_REJECTED, payload: EMPTY_BYTES };
        }
      } finally {
        this.activeAsyncOps--;
      }
    })();

    this.recordPipelineResult(frame.callId, execPromise);
  }

  private handleOpen(frame: RffiFrame): void {
    const h = this.handlers.get(frame.opIdOrStatus >>> 0);
    if (!h || typeof h === "function") {
      this.sendFrameFn(RffiProtocol.KIND_END, 0, frame.callId, RffiProtocol.ERR_UNKNOWN_OP);
      return;
    }
    const creditFlow = (frame.flags & RffiProtocol.FLAG_CREDIT_FLOW) !== 0;
    const gate = new CreditGate(creditFlow ? 0 : 1_000_000);
    this.gates.set(frame.callId, gate);

    if (h.kind === "server_stream") {
      (async () => {
        try {
          let prev: Uint8Array | null = null;
          for await (const item of h.handle(frame.payload)) {
            if (!(await gate.acquire())) return;
            const delta = h.deltaSync && prev ? RsDelta.diff(prev, item) : null;
            prev = item;
            if (delta) {
              this.sendFrameFn(RffiProtocol.KIND_ITEM, RffiProtocol.FLAG_RS_DELTA, frame.callId, RffiProtocol.OK, delta.encode());
            } else {
              this.sendFrameFn(RffiProtocol.KIND_ITEM, 0, frame.callId, RffiProtocol.OK, item);
            }
          }
          if (!gate.cancelled) this.sendFrameFn(RffiProtocol.KIND_END, 0, frame.callId, RffiProtocol.OK);
        } catch {
          if (!gate.cancelled) this.sendFrameFn(RffiProtocol.KIND_END, 0, frame.callId, RffiProtocol.ERR_REJECTED);
        } finally {
          this.gates.delete(frame.callId);
        }
      })();
    } else if (h.kind === "client_stream") {
      const q = new AsyncQueue<Uint8Array>();
      this.inbounds.set(frame.callId, q);
      (async () => {
        try {
          const ans = await h.handle(q);
          if (!gate.cancelled) this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.OK, ans);
        } catch {
          if (!gate.cancelled) this.sendFrameFn(RffiProtocol.KIND_ANSWER, 0, frame.callId, RffiProtocol.ERR_REJECTED);
        } finally {
          this.gates.delete(frame.callId);
          this.inbounds.delete(frame.callId);
        }
      })();
    } else if (h.kind === "bidi") {
      const q = new AsyncQueue<Uint8Array>();
      this.inbounds.set(frame.callId, q);
      (async () => {
        try {
          for await (const out of h.handle(q)) {
            if (!(await gate.acquire())) return;
            this.sendFrameFn(RffiProtocol.KIND_ITEM, 0, frame.callId, RffiProtocol.OK, out);
          }
          if (!gate.cancelled) this.sendFrameFn(RffiProtocol.KIND_END, 0, frame.callId, RffiProtocol.OK);
        } catch {
          if (!gate.cancelled) this.sendFrameFn(RffiProtocol.KIND_END, 0, frame.callId, RffiProtocol.ERR_REJECTED);
        } finally {
          this.gates.delete(frame.callId);
          this.inbounds.delete(frame.callId);
        }
      })();
    }
  }

  close(): void {
    for (const gate of this.gates.values()) gate.cancel();
    this.gates.clear();
    for (const q of this.inbounds.values()) q.close();
    this.inbounds.clear();
    this.pipelineResults.clear();
  }
}

export interface BinaryWebSocketLike {
  binaryType?: string;
  send(data: Uint8Array): void;
  close(): void;
  addEventListener?: (event: string, listener: (ev: { data?: unknown; message?: string }) => void) => void;
}

/**
 * Binary WebSocket RFFI/1 Transport (`WsRffiTransport`) — works with standard Chrome / Safari /
 * Firefox / Node 22 / Cloudflare Workers / PartySocket binary WebSockets, bit-compatible with
 * Kotlin `BinarySocketLink` & `BinarySocketSession`.
 *
 * Automatically sets `ws.binaryType = "arraybuffer"` so Chrome delivers zero-copy `ArrayBuffer`s
 * instead of `Blob`s, handles `Blob` fallback if needed, and rejects pending calls on `close`/`error`.
 */
export class WsRffiTransport extends MultiplexedRffiClient {
  private readonly decoder = new RffiFrameDecoder(MAX_FRAME_PAYLOAD_BYTES, true);

  constructor(ws: BinaryWebSocketLike) {
    super(
      (frame) => ws.send(frame),
      () => ws.close(),
    );
    try {
      if ("binaryType" in ws) ws.binaryType = "arraybuffer";
    } catch {
      // Ignore read-only binaryType on custom WebSocket shims.
    }
    ws.addEventListener?.("message", (ev) => {
      const data = ev.data;
      if (data instanceof ArrayBuffer) {
        this.feedChunk(new Uint8Array(data));
      } else if (ArrayBuffer.isView(data)) {
        this.feedChunk(new Uint8Array(data.buffer, data.byteOffset, data.byteLength));
      } else if (typeof Blob !== "undefined" && data instanceof Blob) {
        data.arrayBuffer()
          .then((ab) => this.feedChunk(new Uint8Array(ab)))
          .catch((err) => this.onError(err instanceof Error ? err : new Error(String(err))));
      }
    });
    ws.addEventListener?.("error", (ev) => {
      this.onError(new Error(ev?.message ?? "RFFI WebSocket error"));
    });
    ws.addEventListener?.("close", () => {
      this.onError(new Error("RFFI WebSocket connection closed"));
    });
  }

  private feedChunk(bytes: Uint8Array): void {
    try {
      this.decoder.feed(bytes, (f) => this.onFrame(f));
    } catch (err) {
      this.onError(err instanceof Error ? err : new Error(String(err)));
    }
  }

  feedBinaryMessage(bytes: Uint8Array): void {
    this.feedChunk(bytes);
  }
}

/**
 * Tier-1 Hermes V1 JSI adapter (`globalThis.ReaktorFFI.callBinary`).
 */
export class HermesRffiTransport implements RffiTransport {
  private readonly respCap: number;
  constructor(respCap = 65536) {
    this.respCap = respCap;
  }

  async callRaw(opId: number, reqBytes: Uint8Array): Promise<Uint8Array> {
    const bridge = (globalThis as Record<string, unknown>).ReaktorFFI as
      | { callBinary(op: number, req: ArrayBuffer, reqLen: number, resp: ArrayBuffer, respCap: number): number }
      | undefined;
    if (!bridge) throw new Error("Hermes ReaktorFFI bridge not installed");
    const reqAb = reqBytes.byteOffset === 0 && reqBytes.byteLength === reqBytes.buffer.byteLength && reqBytes.buffer instanceof ArrayBuffer
      ? reqBytes.buffer
      : reqBytes.slice().buffer;
    const respAb = new ArrayBuffer(this.respCap);
    const n: number = bridge.callBinary(opId >>> 0, reqAb, reqBytes.byteLength, respAb, this.respCap);
    if (n < 0) throw new Error(`Hermes ReaktorFFI error status=${-n}`);
    return new Uint8Array(respAb, 0, n);
  }

  async *serverStreamRaw(): AsyncIterable<Uint8Array> {
    throw new Error("serverStreamRaw not implemented on HermesRffiTransport");
  }
  async clientStreamRaw(): Promise<Uint8Array> {
    throw new Error("clientStreamRaw not implemented on HermesRffiTransport");
  }
  async *bidiStreamRaw(): AsyncIterable<Uint8Array> {
    throw new Error("bidiStreamRaw not implemented on HermesRffiTransport");
  }

  close(): void {}
}

// ---- Unified `Service` Entry Point (Declaration-Merged with `interface Service`) ----
// Rewritten at compile time by `@reaktor/compiler` into zero-reflection RFFI/1 clients & servers.

export const Service = {
  client<S extends Service>(_transport: RffiTransport): S {
    throw new Error("Service.client<S>() must be transformed at compile time by @reaktor/compiler");
  },
  server<S extends Service>(_impl: S): RffiHandlerMap {
    throw new Error("Service.server<S>() must be transformed at compile time by @reaktor/compiler");
  },
};
