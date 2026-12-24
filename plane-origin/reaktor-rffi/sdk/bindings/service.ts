// RFFI/1.1 opaque unary payloads. Regenerate with generate.py.
// BEGIN RFD1
export const ServiceHash = 0xf28e90691cccd775n
export const ContractHash = 0xbc83468f523923aan
export const Op_echo = 0x05abc90f
export const Op_timed = 0x2c49abb9
export const Op_Ze7Za9Zba = 0x76c57594
export const Op_watch = 0x7bd149ad
const supported = new Set<number>([Op_echo, Op_Ze7Za9Zba])
// END RFD1

export class RemoteFailure extends Error {
    readonly status: number
    constructor(status: number) {
        super("RFFI status " + status)
        this.status = status
    }
}

function check(ok: boolean) {
    if (!ok) throw new RangeError("invalid RFFI contract or envelope")
}

function requireOp(op: number) {
    if (!supported.has(op)) throw new Error("unsupported RFFI operation or required capability")
}

export class Binding {
    readonly #limit: number
    constructor(service: bigint, contract: bigint, limit: number) {
        check(service === ServiceHash && contract === ContractHash)
        check(Number.isInteger(limit) && limit >= 64 && limit <= 16777216)
        this.#limit = limit
    }

    #encode(kind: number, call: number, value: number, payload: Uint8Array) {
        check(Number.isInteger(call) && call > 0 && call <= 0xffffffff)
        check(payload instanceof Uint8Array && payload.byteLength <= this.#limit - 16)
        const bytes = new Uint8Array(16 + payload.byteLength)
        const view = new DataView(bytes.buffer)
        bytes.set([0x52, 0x46, kind, 0])
        view.setUint32(4, call, true)
        view.setUint32(8, value, true)
        view.setUint32(12, payload.byteLength, true)
        bytes.set(payload, 16)
        return bytes
    }

    #decode(kind: number, call: number, frame: Uint8Array) {
        check(frame instanceof Uint8Array && frame.byteLength >= 16 && frame.byteLength <= this.#limit)
        const view = new DataView(frame.buffer, frame.byteOffset, frame.byteLength)
        check(view.getUint32(0, true) === (0x4652 | (kind << 16)))
        check(call !== 0 && view.getUint32(4, true) === call && view.getUint32(12, true) === frame.byteLength - 16)
        return view.getUint32(8, true)
    }

    request(op: number, call: number, payload: Uint8Array) {
        requireOp(op)
        return this.#encode(0x11, call, op, payload)
    }
    readRequest(op: number, call: number, frame: Uint8Array) {
        requireOp(op)
        check(this.#decode(0x11, call, frame) === op)
        return Uint8Array.from(frame.subarray(16))
    }
    answer(call: number, payload: Uint8Array) {
        return this.#encode(0x12, call, 0, payload)
    }
    readAnswer(call: number, frame: Uint8Array) {
        const status = this.#decode(0x12, call, frame)
        if (status !== 0) throw new RemoteFailure(status)
        return Uint8Array.from(frame.subarray(16))
    }
}
