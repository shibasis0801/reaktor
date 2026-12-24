// @reaktor/ffi/browser — Chrome / WebWorker / Wasm / WebTransport RFFI/1 transports.
// ZERO Node.js built-in imports.

import {
  MAX_FRAME_PAYLOAD_BYTES,
  MultiplexedRffiClient,
  RffiFrameDecoder,
  RffiProtocol,
  RffiServerSession,
  encodeFrame,
  type RffiFrame,
  type RffiHandlerMap,
  type RffiTransport,
} from "./index.ts";

export * from "./index.ts";

const EMPTY_BYTES = new Uint8Array(0);
const IS_BROWSER_MAIN_THREAD =
  typeof globalThis !== "undefined" && "window" in globalThis && "document" in globalThis;

interface RffiXferEnvelope {
  readonly __rffiXfer: 1;
  readonly kind: number;
  readonly flags: number;
  readonly callId: number;
  readonly opIdOrStatus: number;
  readonly body: ArrayBuffer | null;
  readonly byteOffset: number;
  readonly byteLength: number;
}

function isRffiXferEnvelope(data: unknown): data is RffiXferEnvelope {
  return data !== null && typeof data === "object" && (data as { __rffiXfer?: unknown }).__rffiXfer === 1;
}

export interface MessagePortLike {
  postMessage(message: unknown, transfer?: Transferable[]): void;
  addEventListener(type: "message" | "messageerror", listener: (ev: { data: unknown }) => void): void;
  removeEventListener?(type: "message" | "messageerror", listener: (ev: { data: unknown }) => void): void;
  start?(): void;
  close?(): void;
}

/**
 * SharedArrayBuffer SPSC byte ring buffer for Chrome WebWorker Tier-2 zero-copy IPC
 * using `Atomics.waitAsync` on the browser main thread (never blocking UI) and adaptive burst-spin
 * + `Atomics.waitAsync` in Workers with waitBit-gated `Atomics.notify` (zero wasted futex wakes).
 *
 * Layout inside SharedArrayBuffer:
 *   Int32[0] = writeSeq  (producer advances, Atomics.store + conditional Atomics.notify)
 *   Int32[1] = readSeq   (consumer advances, Atomics.store + conditional Atomics.notify)
 *   Int32[2] = capacity  (data byte capacity, power of 2)
 *   Int32[3] = closed    (0 = open, 1 = closed)
 *   Int32[4] = rxWaiting (0 = consumer active/spinning, 1 = parked in wait/waitAsync)
 *   Int32[5] = txWaiting (0 = producer active, 1 = waiting for ring space)
 *   Bytes[64 .. 64 + capacity) = circular binary RFFI/1 frame stream
 */
export class SharedRingChannel {
  static readonly HEADER_BYTES = 64;
  readonly sab: SharedArrayBuffer;
  private readonly ctrl: Int32Array;
  private readonly data: Uint8Array;
  private readonly dataDv: DataView;
  private readonly hdrScratch = new Uint8Array(RffiProtocol.HEADER_BYTES);
  private readonly hdrScratchDv: DataView;
  private readonly cap: number;
  private readonly mask: number;

  constructor(sab: SharedArrayBuffer, initialize = false) {
    this.sab = sab;
    this.ctrl = new Int32Array(sab, 0, 16);
    const dataBytes = sab.byteLength - SharedRingChannel.HEADER_BYTES;
    if (dataBytes < 1024 || (dataBytes & (dataBytes - 1)) !== 0) {
      throw new Error(`SharedRingChannel data region must be a power of 2 >= 1024 (got ${dataBytes})`);
    }
    this.cap = dataBytes;
    this.mask = dataBytes - 1;
    this.data = new Uint8Array(sab, SharedRingChannel.HEADER_BYTES, dataBytes);
    this.dataDv = new DataView(sab, SharedRingChannel.HEADER_BYTES, dataBytes);
    this.hdrScratchDv = new DataView(this.hdrScratch.buffer);
    if (initialize) {
      Atomics.store(this.ctrl, 0, 0);
      Atomics.store(this.ctrl, 1, 0);
      Atomics.store(this.ctrl, 2, dataBytes);
      Atomics.store(this.ctrl, 3, 0);
      Atomics.store(this.ctrl, 4, 0);
      Atomics.store(this.ctrl, 5, 0);
    }
  }

  static create(dataCapacityPow2 = 262_144): SharedRingChannel {
    const sab = new SharedArrayBuffer(SharedRingChannel.HEADER_BYTES + dataCapacityPow2);
    return new SharedRingChannel(sab, true);
  }

  get isClosed(): boolean {
    return Atomics.load(this.ctrl, 3) !== 0;
  }

  close(): void {
    Atomics.store(this.ctrl, 3, 1);
    Atomics.notify(this.ctrl, 0);
    Atomics.notify(this.ctrl, 1);
  }

  tryWrite(bytes: Uint8Array): boolean {
    if (this.isClosed) return false;
    const len = bytes.length;
    if (len === 0) return true;
    const w = Atomics.load(this.ctrl, 0);
    const r = Atomics.load(this.ctrl, 1);
    const used = (w - r) >>> 0;
    if (len > this.cap - used) return false;
    const start = w & this.mask;
    const first = Math.min(len, this.cap - start);
    this.data.set(first === len ? bytes : bytes.subarray(0, first), start);
    if (first < len) {
      this.data.set(bytes.subarray(first), 0);
    }
    Atomics.store(this.ctrl, 0, (w + len) | 0);
    if (Atomics.load(this.ctrl, 4) !== 0) {
      Atomics.notify(this.ctrl, 0, 1);
    }
    return true;
  }

  /**
   * Writes an RFFI/1 frame header and payload directly into the SharedArrayBuffer ring
   * without allocating or copying through an intermediate `encodeFrame()` buffer.
   */
  tryWriteFrame(
    kind: number,
    flags: number,
    callId: number,
    opIdOrStatus: number,
    payload: Uint8Array = EMPTY_BYTES,
  ): boolean {
    if (this.isClosed) return false;
    const plen = payload.length;
    const total = RffiProtocol.HEADER_BYTES + plen;
    const w = Atomics.load(this.ctrl, 0);
    const r = Atomics.load(this.ctrl, 1);
    const used = (w - r) >>> 0;
    if (total > this.cap - used) return false;

    const start = w & this.mask;
    if (start + RffiProtocol.HEADER_BYTES <= this.cap) {
      this.data[start] = RffiProtocol.MAGIC_LO;
      this.data[start + 1] = RffiProtocol.MAGIC_HI;
      this.data[start + 2] = ((RffiProtocol.VERSION & 0x0f) << 4) | (kind & 0x0f);
      this.data[start + 3] = flags & 0xff;
      this.dataDv.setUint32(start + 4, callId >>> 0, true);
      this.dataDv.setUint32(start + 8, opIdOrStatus >>> 0, true);
      this.dataDv.setUint32(start + 12, plen >>> 0, true);
    } else {
      this.hdrScratch[0] = RffiProtocol.MAGIC_LO;
      this.hdrScratch[1] = RffiProtocol.MAGIC_HI;
      this.hdrScratch[2] = ((RffiProtocol.VERSION & 0x0f) << 4) | (kind & 0x0f);
      this.hdrScratch[3] = flags & 0xff;
      this.hdrScratchDv.setUint32(4, callId >>> 0, true);
      this.hdrScratchDv.setUint32(8, opIdOrStatus >>> 0, true);
      this.hdrScratchDv.setUint32(12, plen >>> 0, true);
      const firstH = this.cap - start;
      this.data.set(this.hdrScratch.subarray(0, firstH), start);
      this.data.set(this.hdrScratch.subarray(firstH), 0);
    }

    if (plen > 0) {
      const pStart = (w + RffiProtocol.HEADER_BYTES) & this.mask;
      const firstP = Math.min(plen, this.cap - pStart);
      this.data.set(firstP === plen ? payload : payload.subarray(0, firstP), pStart);
      if (firstP < plen) {
        this.data.set(payload.subarray(firstP), 0);
      }
    }

    Atomics.store(this.ctrl, 0, (w + total) | 0);
    if (Atomics.load(this.ctrl, 4) !== 0) {
      Atomics.notify(this.ctrl, 0, 1);
    }
    return true;
  }

  readAvailable(): Uint8Array | null {
    const r = Atomics.load(this.ctrl, 1);
    const w = Atomics.load(this.ctrl, 0);
    const avail = (w - r) >>> 0;
    if (avail === 0) return null;
    const out = new Uint8Array(avail);
    const start = r & this.mask;
    const first = Math.min(avail, this.cap - start);
    out.set(this.data.subarray(start, start + first), 0);
    if (first < avail) {
      out.set(this.data.subarray(0, avail - first), first);
    }
    Atomics.store(this.ctrl, 1, (r + avail) | 0);
    if (Atomics.load(this.ctrl, 5) !== 0) {
      Atomics.notify(this.ctrl, 1, 1);
    }
    return out;
  }

  /**
   * Decodes complete RFFI/1 frames directly out of the SharedArrayBuffer ring in a single copy
   * (eliminating `readAvailable()` + `RffiFrameDecoder` double-buffering).
   */
  drainFrames(
    onFrame: (frame: RffiFrame) => void,
    maxPayloadBytes: number = MAX_FRAME_PAYLOAD_BYTES,
  ): number {
    let r = Atomics.load(this.ctrl, 1);
    const w = Atomics.load(this.ctrl, 0);
    let avail = (w - r) >>> 0;
    let count = 0;

    while (avail >= RffiProtocol.HEADER_BYTES) {
      const start = r & this.mask;
      let magicLo: number;
      let magicHi: number;
      let vk: number;
      let flags: number;
      let callId: number;
      let opIdOrStatus: number;
      let payloadLen: number;

      if (start + RffiProtocol.HEADER_BYTES <= this.cap) {
        magicLo = this.data[start];
        magicHi = this.data[start + 1];
        vk = this.data[start + 2];
        flags = this.data[start + 3];
        callId = this.dataDv.getUint32(start + 4, true);
        opIdOrStatus = this.dataDv.getUint32(start + 8, true);
        payloadLen = this.dataDv.getUint32(start + 12, true);
      } else {
        const firstH = this.cap - start;
        this.hdrScratch.set(this.data.subarray(start, this.cap), 0);
        this.hdrScratch.set(this.data.subarray(0, RffiProtocol.HEADER_BYTES - firstH), firstH);
        magicLo = this.hdrScratch[0];
        magicHi = this.hdrScratch[1];
        vk = this.hdrScratch[2];
        flags = this.hdrScratch[3];
        callId = this.hdrScratchDv.getUint32(4, true);
        opIdOrStatus = this.hdrScratchDv.getUint32(8, true);
        payloadLen = this.hdrScratchDv.getUint32(12, true);
      }

      if (magicLo !== RffiProtocol.MAGIC_LO || magicHi !== RffiProtocol.MAGIC_HI) {
        throw new Error("Invalid RFFI frame magic in SharedRingChannel");
      }
      if (((vk >>> 4) & 0x0f) !== RffiProtocol.VERSION) {
        throw new Error("Unsupported RFFI frame version in SharedRingChannel");
      }
      if (payloadLen > maxPayloadBytes) {
        throw new Error(`RFFI frame payload ${payloadLen} exceeds max ${maxPayloadBytes}`);
      }
      const frameLen = RffiProtocol.HEADER_BYTES + payloadLen;
      if (avail < frameLen) break;

      let payload: Uint8Array;
      if (payloadLen === 0) {
        payload = EMPTY_BYTES;
      } else {
        payload = new Uint8Array(payloadLen);
        const pStart = (r + RffiProtocol.HEADER_BYTES) & this.mask;
        const firstP = Math.min(payloadLen, this.cap - pStart);
        payload.set(this.data.subarray(pStart, pStart + firstP), 0);
        if (firstP < payloadLen) {
          payload.set(this.data.subarray(0, payloadLen - firstP), firstP);
        }
      }

      r = (r + frameLen) | 0;
      avail -= frameLen;
      count++;
      Atomics.store(this.ctrl, 1, r);
      if (Atomics.load(this.ctrl, 5) !== 0) {
        Atomics.notify(this.ctrl, 1, 1);
      }
      onFrame({ kind: vk & 0x0f, flags, callId, opIdOrStatus, payload });
    }
    return count;
  }

  /**
   * Non-blocking Chrome main-thread / Worker raw byte pump backed by waitBit-gated `Atomics.waitAsync`.
   */
  async pump(onBytes: (chunk: Uint8Array) => void): Promise<void> {
    const atomicsAny = Atomics as unknown as {
      waitAsync?: (arr: Int32Array, idx: number, val: number) => { async: boolean; value: Promise<string> | string };
    };
    while (!this.isClosed) {
      const chunk = this.readAvailable();
      if (chunk) {
        onBytes(chunk);
        continue;
      }
      Atomics.store(this.ctrl, 4, 1);
      const observedW = Atomics.load(this.ctrl, 0);
      if (observedW !== Atomics.load(this.ctrl, 1) || this.isClosed) {
        Atomics.store(this.ctrl, 4, 0);
        continue;
      }
      if (typeof atomicsAny.waitAsync === "function") {
        const res = atomicsAny.waitAsync(this.ctrl, 0, observedW);
        if (res.async) await res.value;
      } else {
        await new Promise((resolve) => setTimeout(resolve, 1));
      }
      Atomics.store(this.ctrl, 4, 0);
    }
  }

  /**
   * Single-copy RFFI/1 frame pump with waitBit-gated `Atomics.waitAsync` and optional bounded
   * burst-spin (for Worker threads only; always 0 on the browser main thread).
   */
  async pumpFrames(
    onFrame: (frame: RffiFrame) => void,
    options?: { spinIters?: number; canSpin?: () => boolean; onError?: (err: Error) => void },
  ): Promise<void> {
    const atomicsAny = Atomics as unknown as {
      waitAsync?: (arr: Int32Array, idx: number, val: number) => { async: boolean; value: Promise<string> | string };
    };
    const spinIters = options?.spinIters ?? 0;
    const canSpin = options?.canSpin;
    const onError = options?.onError;

    while (!this.isClosed) {
      let drained = 0;
      try {
        drained = this.drainFrames(onFrame);
      } catch (err) {
        onError?.(err instanceof Error ? err : new Error(String(err)));
        return;
      }
      if (drained > 0) {
        if (spinIters > 0 && (!canSpin || canSpin())) {
          let r = Atomics.load(this.ctrl, 1);
          let spun = 0;
          while (spun < spinIters && !this.isClosed) {
            if (Atomics.load(this.ctrl, 0) !== r) {
              try {
                if (this.drainFrames(onFrame) > 0) {
                  if (canSpin && !canSpin()) break;
                  r = Atomics.load(this.ctrl, 1);
                  spun = 0;
                  continue;
                }
              } catch (err) {
                onError?.(err instanceof Error ? err : new Error(String(err)));
                return;
              }
            }
            spun++;
          }
        }
        continue;
      }

      Atomics.store(this.ctrl, 4, 1);
      const observedW = Atomics.load(this.ctrl, 0);
      if (observedW !== Atomics.load(this.ctrl, 1) || this.isClosed) {
        Atomics.store(this.ctrl, 4, 0);
        continue;
      }
      if (typeof atomicsAny.waitAsync === "function") {
        const res = atomicsAny.waitAsync(this.ctrl, 0, observedW);
        if (res.async) await res.value;
      } else {
        await new Promise((resolve) => setTimeout(resolve, 1));
      }
      Atomics.store(this.ctrl, 4, 0);
    }
  }
}

/**
 * Chrome WebWorker / MessagePort Tier-2 RFFI/1 Client.
 *
 * - When `SharedArrayBuffer` rings are passed (COOP/COEP `crossOriginIsolated`), writes frames
 *   directly into shared memory (single copy, waitBit-gated `Atomics.waitAsync`) with zero `postMessage`.
 * - When `crossOriginIsolated` is false, uses a zero-copy `Transferable` envelope (`__rffiXfer`)
 *   avoiding `encodeFrame` + `RffiFrameDecoder` copies (and exposes `callTransferRaw` for true
 *   zero-copy bidirectional ownership handoff).
 */
export class WorkerRffiTransport extends MultiplexedRffiClient {
  private readonly sabPair?: { tx: SharedRingChannel; rx: SharedRingChannel };
  private readonly xferPort?: MessagePortLike;

  private constructor(
    writeRaw: (frame: Uint8Array) => void,
    closeRaw: () => void,
    sendFrameOverride?: (
      kind: number,
      flags: number,
      callId: number,
      opIdOrStatus: number,
      payload: Uint8Array,
    ) => void,
    sabPair?: { tx: SharedRingChannel; rx: SharedRingChannel },
    xferPort?: MessagePortLike,
  ) {
    super(writeRaw, closeRaw, sendFrameOverride);
    this.sabPair = sabPair;
    this.xferPort = xferPort;
  }

  /**
   * Zero-copy ownership-transferring unary RPC over Transferable `MessagePort` / `Worker`.
   * Transfers `reqBytes.buffer` directly without copying (detaching `reqBytes` on Transferable
   * transports; transparently falls back to `callRaw` on `SharedArrayBuffer` transports).
   */
  callTransferRaw(opId: number, reqBytes: Uint8Array): Promise<Uint8Array> {
    if (!this.xferPort) return this.callRaw(opId, reqBytes);
    const callId = this.nextId();
    const port = this.xferPort;
    return new Promise((resolve, reject) => {
      this.registerPending(callId, resolve, reject);
      if (reqBytes.byteLength === 0) {
        const env: RffiXferEnvelope = {
          __rffiXfer: 1,
          kind: RffiProtocol.KIND_ASK,
          flags: 0,
          callId,
          opIdOrStatus: opId >>> 0,
          body: null,
          byteOffset: 0,
          byteLength: 0,
        };
        port.postMessage(env);
        return;
      }
      if (reqBytes.buffer instanceof ArrayBuffer) {
        const ab = reqBytes.buffer;
        const env: RffiXferEnvelope = {
          __rffiXfer: 1,
          kind: RffiProtocol.KIND_ASK,
          flags: 0,
          callId,
          opIdOrStatus: opId >>> 0,
          body: ab,
          byteOffset: reqBytes.byteOffset,
          byteLength: reqBytes.byteLength,
        };
        port.postMessage(env, [ab]);
        return;
      }
      const ab = reqBytes.slice().buffer;
      const env: RffiXferEnvelope = {
        __rffiXfer: 1,
        kind: RffiProtocol.KIND_ASK,
        flags: 0,
        callId,
        opIdOrStatus: opId >>> 0,
        body: ab,
        byteOffset: 0,
        byteLength: reqBytes.byteLength,
      };
      port.postMessage(env, [ab]);
    });
  }

  static overTransferable(port: MessagePortLike): WorkerRffiTransport {
    const decoder = new RffiFrameDecoder(MAX_FRAME_PAYLOAD_BYTES, true);
    const client = new WorkerRffiTransport(
      (frame) => {
        const ab = frame.byteOffset === 0 && frame.byteLength === frame.buffer.byteLength && frame.buffer instanceof ArrayBuffer
          ? frame.buffer
          : frame.slice().buffer;
        port.postMessage(ab, [ab]);
      },
      () => port.close?.(),
      (kind, flags, callId, opIdOrStatus, payload) => {
        if (payload.byteLength === 0) {
          const env: RffiXferEnvelope = {
            __rffiXfer: 1,
            kind,
            flags,
            callId: callId >>> 0,
            opIdOrStatus: opIdOrStatus >>> 0,
            body: null,
            byteOffset: 0,
            byteLength: 0,
          };
          port.postMessage(env);
          return;
        }
        const ab = payload.slice().buffer;
        const env: RffiXferEnvelope = {
          __rffiXfer: 1,
          kind,
          flags,
          callId: callId >>> 0,
          opIdOrStatus: opIdOrStatus >>> 0,
          body: ab,
          byteOffset: 0,
          byteLength: payload.byteLength,
        };
        port.postMessage(env, [ab]);
      },
      undefined,
      port,
    );
    port.addEventListener("message", (ev) => {
      const data = ev.data;
      if (isRffiXferEnvelope(data)) {
        const payload = data.body
          ? new Uint8Array(data.body, data.byteOffset, data.byteLength)
          : EMPTY_BYTES;
        client.onFrame({
          kind: data.kind,
          flags: data.flags,
          callId: data.callId,
          opIdOrStatus: data.opIdOrStatus,
          payload,
        });
        return;
      }
      const bytes = data instanceof ArrayBuffer
        ? new Uint8Array(data)
        : ArrayBuffer.isView(data)
        ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
        : null;
      if (bytes) {
        try {
          decoder.feed(bytes, (f) => client.onFrame(f));
        } catch (err) {
          client.onError(err instanceof Error ? err : new Error(String(err)));
        }
      }
    });
    port.start?.();
    return client;
  }

  static overSharedRing(tx: SharedRingChannel, rx: SharedRingChannel): WorkerRffiTransport {
    const client = new WorkerRffiTransport(
      (frame) => {
        if (!tx.tryWrite(frame)) {
          throw new Error("SharedRingChannel backpressured: increase ring capacity");
        }
      },
      () => {
        tx.close();
        rx.close();
      },
      (kind, flags, callId, opIdOrStatus, payload) => {
        if (!tx.tryWriteFrame(kind, flags, callId, opIdOrStatus, payload)) {
          throw new Error("SharedRingChannel backpressured: increase ring capacity");
        }
      },
      { tx, rx },
    );
    void rx.pumpFrames((f) => client.onFrame(f), {
      spinIters: 0,
      onError: (err) => client.onError(err),
    });
    return client;
  }

  /**
   * Automatically selects SharedArrayBuffer (`Atomics.waitAsync`) when `crossOriginIsolated` and
   * `SharedArrayBuffer` are available, or falls back seamlessly to `Transferable` `ArrayBuffer`s.
   */
  static connectAuto(port: MessagePortLike, ringBytesPow2 = 262_144): WorkerRffiTransport {
    const canSab = typeof SharedArrayBuffer !== "undefined" &&
      ((globalThis as { crossOriginIsolated?: boolean }).crossOriginIsolated !== false);
    if (canSab) {
      const reqRing = SharedRingChannel.create(ringBytesPow2);
      const respRing = SharedRingChannel.create(ringBytesPow2);
      port.postMessage({ __reaktorSabInit: true, reqSab: reqRing.sab, respSab: respRing.sab });
      return WorkerRffiTransport.overSharedRing(reqRing, respRing);
    }
    return WorkerRffiTransport.overTransferable(port);
  }

  get usesSharedArrayBuffer(): boolean {
    return this.sabPair !== undefined;
  }
}

/**
 * Worker-side RFFI/1 server hosting a [RffiHandlerMap] over either SharedArrayBuffer rings
 * (received via `{ __reaktorSabInit, reqSab, respSab }`) or zero-copy Transferable `ArrayBuffer`s.
 */
export class WorkerRffiServer {
  private readonly session: RffiServerSession;
  private readonly decoder = new RffiFrameDecoder(MAX_FRAME_PAYLOAD_BYTES, true);
  private sabTx: SharedRingChannel | null = null;
  private sabRx: SharedRingChannel | null = null;
  private useXferEnvelope = false;

  constructor(port: MessagePortLike, handlers: RffiHandlerMap) {
    this.session = new RffiServerSession(
      handlers,
      (frame) => {
        if (this.sabTx) {
          if (!this.sabTx.tryWrite(frame)) {
            throw new Error("Worker SharedRingChannel response ring full");
          }
          return;
        }
        const ab = frame.byteOffset === 0 && frame.byteLength === frame.buffer.byteLength && frame.buffer instanceof ArrayBuffer
          ? frame.buffer
          : frame.slice().buffer;
        port.postMessage(ab, [ab]);
      },
      (kind, flags, callId, opIdOrStatus, payload = EMPTY_BYTES) => {
        if (this.sabTx) {
          if (!this.sabTx.tryWriteFrame(kind, flags, callId, opIdOrStatus, payload)) {
            throw new Error("Worker SharedRingChannel response ring full");
          }
          return;
        }
        if (this.useXferEnvelope) {
          if (payload.byteLength === 0) {
            const env: RffiXferEnvelope = {
              __rffiXfer: 1,
              kind,
              flags,
              callId: callId >>> 0,
              opIdOrStatus: opIdOrStatus >>> 0,
              body: null,
              byteOffset: 0,
              byteLength: 0,
            };
            port.postMessage(env);
            return;
          }
          if (payload.buffer instanceof ArrayBuffer && payload.byteLength * 2 >= payload.buffer.byteLength) {
            const ab = payload.buffer;
            const env: RffiXferEnvelope = {
              __rffiXfer: 1,
              kind,
              flags,
              callId: callId >>> 0,
              opIdOrStatus: opIdOrStatus >>> 0,
              body: ab,
              byteOffset: payload.byteOffset,
              byteLength: payload.byteLength,
            };
            port.postMessage(env, [ab]);
            return;
          }
          const ab = payload.slice().buffer;
          const env: RffiXferEnvelope = {
            __rffiXfer: 1,
            kind,
            flags,
            callId: callId >>> 0,
            opIdOrStatus: opIdOrStatus >>> 0,
            body: ab,
            byteOffset: 0,
            byteLength: payload.byteLength,
          };
          port.postMessage(env, [ab]);
          return;
        }
        const frame = encodeFrame(kind, flags, callId, opIdOrStatus, payload);
        port.postMessage(frame.buffer, [frame.buffer]);
      },
    );

    port.addEventListener("message", (ev) => {
      const data = ev.data as Record<string, unknown> | ArrayBuffer | ArrayBufferView | null;
      if (isRffiXferEnvelope(data)) {
        this.useXferEnvelope = true;
        const payload = data.body
          ? new Uint8Array(data.body, data.byteOffset, data.byteLength)
          : EMPTY_BYTES;
        this.session.handleFrame({
          kind: data.kind,
          flags: data.flags,
          callId: data.callId,
          opIdOrStatus: data.opIdOrStatus,
          payload,
        });
        return;
      }
      if (data && typeof data === "object" && "__reaktorSabInit" in data) {
        this.sabRx = new SharedRingChannel(data.reqSab as SharedArrayBuffer, false);
        this.sabTx = new SharedRingChannel(data.respSab as SharedArrayBuffer, false);
        void this.sabRx.pumpFrames((f) => this.session.handleFrame(f), {
          spinIters: IS_BROWSER_MAIN_THREAD ? 0 : 8000,
          canSpin: () => !this.session.hasPendingAsync,
        });
        return;
      }
      const bytes = data instanceof ArrayBuffer
        ? new Uint8Array(data)
        : ArrayBuffer.isView(data)
        ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
        : null;
      if (bytes) {
        this.useXferEnvelope = false;
        this.decoder.feed(bytes, (f) => this.session.handleFrame(f));
      }
    });
    port.start?.();
  }

  close(): void {
    this.session.close();
    this.sabRx?.close();
    this.sabTx?.close();
  }
}

export interface WasmRffiExports {
  memory: WebAssembly.Memory;
  rffi_alloc(bytes: number): number;
  rffi_free(ptr: number): void;
  rffi_call_sync_len(rtHandle: bigint | number, opId: number, reqPtr: number, reqLen: number, respPtr: number, respCap: number): number;
}

/**
 * Tier-1 Browser WebAssembly linear-memory transport calling `rffi_call_sync_len` directly inside
 * a Wasm module's `WebAssembly.Memory` (works with both unshared and `SharedArrayBuffer` Wasm memory).
 */
export class WasmRffiTransport implements RffiTransport {
  private readonly exports: WasmRffiExports;
  private readonly rtHandle: bigint | number;
  private readonly respCap: number;
  private readonly reqPtr: number;
  private readonly respPtr: number;
  private readonly reqCap: number;
  private closed = false;

  constructor(exports: WasmRffiExports, rtHandle: bigint | number, reqCap = 65_536, respCap = 65_536) {
    this.exports = exports;
    this.rtHandle = rtHandle;
    this.reqCap = reqCap;
    this.respCap = respCap;
    this.reqPtr = exports.rffi_alloc(reqCap);
    this.respPtr = exports.rffi_alloc(respCap);
  }

  callRawSync(opId: number, reqBytes: Uint8Array): Uint8Array {
    if (this.closed) throw new Error("WasmRffiTransport is closed");
    let reqPtr = this.reqPtr;
    let tempAlloc = false;
    if (reqBytes.length > this.reqCap) {
      reqPtr = this.exports.rffi_alloc(reqBytes.length);
      tempAlloc = true;
    }
    try {
      const memView = new Uint8Array(this.exports.memory.buffer);
      memView.set(reqBytes, reqPtr);
      const written = this.exports.rffi_call_sync_len(
        this.rtHandle,
        opId >>> 0,
        reqPtr,
        reqBytes.length >>> 0,
        this.respPtr,
        this.respCap >>> 0,
      );
      if (written < 0) throw new Error(`Wasm RFFI call failed with status=${-written}`);
      // Re-fetch memory.buffer after Wasm call in case memory.grow() detached the previous ArrayBuffer!
      const freshView = new Uint8Array(this.exports.memory.buffer, this.respPtr, written);
      return freshView.slice();
    } finally {
      if (tempAlloc) this.exports.rffi_free(reqPtr);
    }
  }

  async callRaw(opId: number, reqBytes: Uint8Array): Promise<Uint8Array> {
    return this.callRawSync(opId, reqBytes);
  }

  async *serverStreamRaw(): AsyncIterable<Uint8Array> {
    throw new Error("serverStreamRaw not implemented on WasmRffiTransport");
  }
  async clientStreamRaw(): Promise<Uint8Array> {
    throw new Error("clientStreamRaw not implemented on WasmRffiTransport");
  }
  async *bidiStreamRaw(): AsyncIterable<Uint8Array> {
    throw new Error("bidiStreamRaw not implemented on WasmRffiTransport");
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.exports.rffi_free(this.reqPtr);
    this.exports.rffi_free(this.respPtr);
  }
}

export interface WebTransportBidiStreamLike {
  readable: ReadableStream<Uint8Array>;
  writable: WritableStream<Uint8Array>;
}

export interface WebTransportLike {
  ready: Promise<void>;
  createBidirectionalStream(): Promise<WebTransportBidiStreamLike>;
  close(): void;
}

/**
 * Chrome HTTP/3 QUIC `WebTransport` RFFI/1 transport (zero TCP head-of-line blocking).
 */
export class WebTransportRffiTransport extends MultiplexedRffiClient {
  private constructor(writer: WritableStreamDefaultWriter<Uint8Array>, closeTransport: () => void) {
    super(
      (frame) => {
        void writer.write(frame).catch((err) => {
          this.onError(err instanceof Error ? err : new Error(String(err)));
        });
      },
      () => {
        void writer.close().catch(() => {});
        closeTransport();
      },
    );
  }

  static async connect(transport: WebTransportLike): Promise<WebTransportRffiTransport> {
    await transport.ready;
    const stream = await transport.createBidirectionalStream();
    const writer = stream.writable.getWriter();
    const client = new WebTransportRffiTransport(writer, () => transport.close());
    const decoder = new RffiFrameDecoder();
    const reader = stream.readable.getReader();
    void (async () => {
      try {
        while (true) {
          const { value, done } = await reader.read();
          if (done) break;
          if (value) decoder.feed(value, (f) => client.onFrame(f));
        }
        client.onError(new Error("WebTransport RFFI stream closed"));
      } catch (err) {
        client.onError(err instanceof Error ? err : new Error(String(err)));
      }
    })();
    return client;
  }
}

export { encodeFrame, RffiProtocol };
