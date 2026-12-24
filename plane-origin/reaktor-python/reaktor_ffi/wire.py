"""RFFI/1 binary RPC transport for Python: Tier 1 (ctypes in-process) + Tier 3 (asyncio multiplexed TCP with 4-mode streaming, KIND_CREDIT, RsDelta)."""

from __future__ import annotations

import asyncio
import collections.abc
import ctypes
import inspect
import struct
from typing import Any, AsyncIterable, AsyncIterator, Callable, Dict, Generic, Optional, Tuple, TypeVar, get_args, get_origin, get_type_hints

from reaktor_struct import RsDelta, Struct

RFFI_MAGIC_LO = 0x52  # 'R'
RFFI_MAGIC_HI = 0x46  # 'F'
RFFI_MAGIC = RFFI_MAGIC_LO | (RFFI_MAGIC_HI << 8)  # 0x4652 little-endian "RF"
RFFI_VERSION = 1
RFFI_HEADER_BYTES = 16
MAX_FRAME_PAYLOAD_BYTES = 16 * 1024 * 1024
MAX_CREDIT_GRANT = 1_048_576

KIND_ASK = 1
KIND_ANSWER = 2
KIND_OPEN = 3
KIND_ITEM = 4
KIND_END = 5
KIND_CANCEL = 6
KIND_CREDIT = 7
KIND_HANDSHAKE = 8
KIND_PING = 9
KIND_PONG = 10
KIND_EVENT = 11

FLAG_NONE = 0x00
FLAG_RS_DELTA = 0x02
FLAG_CLIENT_STREAM = 0x40
FLAG_CREDIT_FLOW = 0x80

OK = 0
ERR_UNKNOWN_OP = 101
ERR_DISCONNECTED = 302
ERR_BAD_STRUCT = 401
ERR_BAD_FRAME = 402


def fnv1a32(text: str) -> int:
    h = 0x811C9DC5
    for b in text.encode("utf-8"):
        h ^= b
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h


def compute_op_id(service_id: str, version: int, method_name: str) -> int:
    return fnv1a32(f"{service_id}@{version}/{method_name}")


def pack_header(kind: int, flags: int, call_id: int, word2: int, payload_len: int) -> bytes:
    ver_kind = ((RFFI_VERSION & 0xF) << 4) | (kind & 0xF)
    w0 = RFFI_MAGIC | (ver_kind << 16) | ((flags & 0xFF) << 24)
    return struct.pack("<IIII", w0, call_id & 0xFFFFFFFF, word2 & 0xFFFFFFFF, payload_len & 0xFFFFFFFF)


def unpack_header(raw: bytes) -> Tuple[int, int, int, int, int]:
    w0, cid, w2, plen = struct.unpack("<IIII", raw)
    if (w0 & 0xFFFF) != RFFI_MAGIC or ((w0 >> 20) & 0xF) != RFFI_VERSION:
        raise ValueError("Invalid RFFI/1 frame header")
    kind = (w0 >> 16) & 0xF
    flags = (w0 >> 24) & 0xFF
    return kind, flags, cid, w2, plen


# ---- Tier 1: ctypes In-Process Native Bridge ----


class InProcRuntime:
    """Zero-serialization Tier 1 bridge calling any librffi_native shared library via ctypes."""

    def __init__(self, lib_path: str, runtime_handle: Optional[int] = None) -> None:
        self._lib = ctypes.CDLL(lib_path)
        self._lib.rffi_runtime_create.restype = ctypes.c_uint64
        self._lib.rffi_runtime_close.argtypes = [ctypes.c_uint64]
        self._lib.rffi_call_sync_len.argtypes = [
            ctypes.c_uint64,
            ctypes.c_uint32,
            ctypes.c_void_p,
            ctypes.c_uint32,
            ctypes.c_void_p,
            ctypes.c_uint32,
        ]
        self._lib.rffi_call_sync_len.restype = ctypes.c_int32
        self._owns = runtime_handle is None
        self.handle = int(self._lib.rffi_runtime_create()) if runtime_handle is None else runtime_handle

    def call_raw(self, op_id: int, req_bytes: bytes, resp_cap: int = 65536) -> bytes:
        in_buf = ctypes.create_string_buffer(req_bytes, len(req_bytes))
        out_buf = ctypes.create_string_buffer(resp_cap)
        n = self._lib.rffi_call_sync_len(self.handle, op_id, in_buf, len(req_bytes), out_buf, resp_cap)
        if n < 0:
            raise RuntimeError(f"RFFI Tier-1 call failed status={-n}")
        return out_buf.raw[:n]

    def close(self) -> None:
        if self._owns and self.handle:
            self._lib.rffi_runtime_close(self.handle)
            self.handle = 0


# ---- Tier 3: asyncio Multiplexed TCP Client & Server ----


class TcpRffiClient:
    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, initial_credits: int = 8) -> None:
        self._reader = reader
        self._writer = writer
        self._tx_lock = asyncio.Lock()
        self._initial_credits = max(1, initial_credits)
        self._next_cid = 0
        self._pending: Dict[int, asyncio.Future] = {}
        self._streams: Dict[int, asyncio.Queue] = {}
        self._closed = False
        self._rx_task = asyncio.create_task(self._read_loop())

    @classmethod
    async def connect(cls, host: str, port: int, initial_credits: int = 8) -> "TcpRffiClient":
        reader, writer = await asyncio.open_connection(host, port)
        return cls(reader, writer, initial_credits=initial_credits)

    def _alloc_cid(self) -> int:
        self._next_cid += 1
        return self._next_cid

    async def _send(self, kind: int, flags: int, cid: int, word2: int, payload: bytes = b"") -> None:
        async with self._tx_lock:
            self._writer.write(pack_header(kind, flags, cid, word2, len(payload)) + payload)
            await self._writer.drain()

    async def _read_loop(self) -> None:
        try:
            while not self._closed:
                hdr = await self._reader.readexactly(RFFI_HEADER_BYTES)
                kind, flags, cid, w2, plen = unpack_header(hdr)
                if plen > MAX_FRAME_PAYLOAD_BYTES:
                    raise ValueError(f"RFFI frame payload {plen} exceeds maximum {MAX_FRAME_PAYLOAD_BYTES}")
                body = await self._reader.readexactly(plen) if plen > 0 else b""
                if kind in (KIND_ANSWER, KIND_PONG):
                    fut = self._pending.pop(cid, None)
                    if fut and not fut.done():
                        if kind == KIND_ANSWER and w2 != OK:
                            fut.set_exception(RuntimeError(f"RFFI error status={w2}"))
                        else:
                            fut.set_result(body)
                elif kind == KIND_ITEM:
                    q = self._streams.get(cid)
                    if q is not None:
                        q.put_nowait(("item", flags, body))
                elif kind == KIND_END:
                    q = self._streams.pop(cid, None)
                    if q is not None:
                        q.put_nowait(("end", w2, body))
                elif kind == KIND_PING:
                    await self._send(KIND_PONG, FLAG_NONE, cid, 0)
        except (asyncio.IncompleteReadError, ConnectionError, asyncio.CancelledError, ValueError):
            pass
        finally:
            self._closed = True
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(ConnectionError("RFFI disconnected"))
            self._pending.clear()
            for q in self._streams.values():
                q.put_nowait(("end", ERR_DISCONNECTED, b""))
            self._streams.clear()

    async def call_raw(self, op_id: int, req_bytes: bytes) -> bytes:
        cid = self._alloc_cid()
        fut = asyncio.get_running_loop().create_future()
        self._pending[cid] = fut
        await self._send(KIND_ASK, FLAG_NONE, cid, op_id, req_bytes)
        return await fut

    async def server_stream_raw(self, op_id: int, req_bytes: bytes, initial_credits: Optional[int] = None) -> AsyncIterator[Tuple[bytes, bool]]:
        credits = self._initial_credits if initial_credits is None else max(1, initial_credits)
        cid = self._alloc_cid()
        q: asyncio.Queue = asyncio.Queue()
        self._streams[cid] = q
        await self._send(KIND_OPEN, FLAG_CREDIT_FLOW, cid, op_id, req_bytes)
        await self._send(KIND_CREDIT, FLAG_NONE, cid, credits)
        last_img: Optional[bytearray] = None
        consumed = 0
        low_water = max(1, credits // 2)
        try:
            while True:
                ev, arg, body = await q.get()
                if ev == "end":
                    if arg != OK:
                        raise RuntimeError(f"RFFI stream failed status={arg}")
                    break
                is_delta = (arg & FLAG_RS_DELTA) != 0
                if is_delta:
                    if last_img is None:
                        raise RuntimeError("Received RS_DELTA without base snapshot")
                    RsDelta.decode(body).apply_in_place(last_img)
                    block = bytes(last_img)
                else:
                    last_img = bytearray(body)
                    block = body
                yield block, is_delta
                consumed += 1
                if consumed >= low_water:
                    await self._send(KIND_CREDIT, FLAG_NONE, cid, consumed)
                    consumed = 0
        finally:
            if cid in self._streams:
                self._streams.pop(cid, None)
                try:
                    await self._send(KIND_CANCEL, FLAG_NONE, cid, 0)
                except Exception:
                    pass

    async def client_stream_raw(self, op_id: int, items: AsyncIterable[bytes]) -> bytes:
        cid = self._alloc_cid()
        fut = asyncio.get_running_loop().create_future()
        self._pending[cid] = fut
        await self._send(KIND_OPEN, FLAG_CLIENT_STREAM, cid, op_id)
        async for it in items:
            await self._send(KIND_ITEM, FLAG_NONE, cid, OK, it)
        await self._send(KIND_END, FLAG_NONE, cid, OK)
        return await fut

    async def bidi_stream_raw(
        self, op_id: int, items: AsyncIterable[bytes], initial_credits: Optional[int] = None
    ) -> AsyncIterator[bytes]:
        credits = self._initial_credits if initial_credits is None else max(1, initial_credits)
        cid = self._alloc_cid()
        q: asyncio.Queue = asyncio.Queue()
        self._streams[cid] = q
        await self._send(KIND_OPEN, FLAG_CLIENT_STREAM | FLAG_CREDIT_FLOW, cid, op_id)
        await self._send(KIND_CREDIT, FLAG_NONE, cid, credits)

        async def _pump() -> None:
            async for it in items:
                await self._send(KIND_ITEM, FLAG_NONE, cid, OK, it)
            await self._send(KIND_END, FLAG_NONE, cid, OK)

        pump_task = asyncio.create_task(_pump())
        consumed = 0
        low_water = max(1, credits // 2)
        try:
            while True:
                ev, arg, body = await q.get()
                if ev == "end":
                    if arg != OK:
                        raise RuntimeError(f"RFFI bidi stream failed status={arg}")
                    break
                yield body
                consumed += 1
                if consumed >= low_water:
                    await self._send(KIND_CREDIT, FLAG_NONE, cid, consumed)
                    consumed = 0
        finally:
            if not pump_task.done():
                pump_task.cancel()
            try:
                await pump_task
            except (asyncio.CancelledError, Exception):
                pass
            if cid in self._streams:
                self._streams.pop(cid, None)
                try:
                    await self._send(KIND_CANCEL, FLAG_NONE, cid, 0)
                except Exception:
                    pass

    async def close(self) -> None:
        self._closed = True
        self._rx_task.cancel()
        self._writer.close()
        try:
            await self._writer.wait_closed()
        except Exception:
            pass


class TcpRffiServer:
    def __init__(self, handlers: Dict[int, Any]) -> None:
        self._handlers = handlers
        self._server: Optional[asyncio.AbstractServer] = None
        self.port: int = 0

    async def start(self, host: str = "127.0.0.1", port: int = 0) -> int:
        self._server = await asyncio.start_server(self._handle_conn, host, port)
        self.port = self._server.sockets[0].getsockname()[1]
        return self.port

    async def _handle_conn(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        tx_lock = asyncio.Lock()

        async def send(kind: int, flags: int, cid: int, w2: int, body: bytes = b"") -> None:
            async with tx_lock:
                writer.write(pack_header(kind, flags, cid, w2, len(body)) + body)
                await writer.drain()

        active_streams: Dict[int, Dict[str, Any]] = {}
        tasks = set()

        async def emit_with_credit(cid: int, st: Dict[str, Any], payload: bytes, flags: int = FLAG_NONE) -> bool:
            if st["cancelled"]:
                return False
            if st["credit_flow"]:
                async with st["credit_cond"]:
                    while st["credits"] <= 0 and not st["cancelled"]:
                        await st["credit_cond"].wait()
                    if st["cancelled"]:
                        return False
                    st["credits"] -= 1
            await send(KIND_ITEM, flags, cid, OK, payload)
            return True

        try:
            while True:
                hdr = await reader.readexactly(RFFI_HEADER_BYTES)
                kind, flags, cid, w2, plen = unpack_header(hdr)
                if plen > MAX_FRAME_PAYLOAD_BYTES:
                    raise ValueError(f"RFFI frame payload {plen} exceeds maximum {MAX_FRAME_PAYLOAD_BYTES}")
                body = await reader.readexactly(plen) if plen > 0 else b""

                if kind == KIND_PING:
                    await send(KIND_PONG, FLAG_NONE, cid, 0)
                elif kind == KIND_CREDIT:
                    st = active_streams.get(cid)
                    if st and w2 > 0:
                        async with st["credit_cond"]:
                            st["credits"] = min(st["credits"] + min(w2, MAX_CREDIT_GRANT), MAX_CREDIT_GRANT)
                            st["credit_cond"].notify_all()
                elif kind == KIND_CANCEL:
                    st = active_streams.pop(cid, None)
                    if st:
                        st["cancelled"] = True
                        async with st["credit_cond"]:
                            st["credit_cond"].notify_all()
                        st["inbound"].put_nowait(None)
                elif kind == KIND_ITEM:
                    st = active_streams.get(cid)
                    if st:
                        st["inbound"].put_nowait(body)
                elif kind == KIND_END:
                    st = active_streams.get(cid)
                    if st:
                        st["inbound"].put_nowait(None)
                elif kind == KIND_ASK:
                    h = self._handlers.get(w2)
                    if h is None:
                        await send(KIND_ANSWER, FLAG_NONE, cid, ERR_UNKNOWN_OP)
                    else:
                        async def run_unary(call_id: int, fn: Any, req: bytes) -> None:
                            try:
                                out = await fn(req) if inspect.iscoroutinefunction(fn) else fn(req)
                                await send(KIND_ANSWER, FLAG_NONE, call_id, OK, out)
                            except Exception:
                                await send(KIND_ANSWER, FLAG_NONE, call_id, ERR_BAD_STRUCT)
                        t = asyncio.create_task(run_unary(cid, h, body))
                        tasks.add(t)
                        t.add_done_callback(tasks.discard)
                elif kind == KIND_OPEN:
                    h = self._handlers.get(w2)
                    if h is None or not isinstance(h, dict):
                        await send(KIND_END, FLAG_NONE, cid, ERR_UNKNOWN_OP)
                        continue
                    credit_flow = (flags & FLAG_CREDIT_FLOW) != 0
                    st = {
                        "credit_flow": credit_flow,
                        "credits": 0 if credit_flow else MAX_CREDIT_GRANT,
                        "credit_cond": asyncio.Condition(),
                        "cancelled": False,
                        "inbound": asyncio.Queue(),
                    }
                    active_streams[cid] = st

                    async def run_stream(call_id: int, spec: Dict[str, Any], state: Dict[str, Any], open_body: bytes) -> None:
                        mode = spec["mode"]
                        try:
                            async def inbound_gen() -> AsyncIterator[bytes]:
                                while True:
                                    item = await state["inbound"].get()
                                    if item is None:
                                        break
                                    yield item

                            if mode == "server_stream":
                                delta_sync = spec.get("delta_sync", False)
                                prev: Optional[bytes] = None
                                async for out_bytes in spec["fn"](open_body):
                                    if delta_sync and prev is not None:
                                        d = RsDelta.diff(prev, out_bytes)
                                        if d is not None:
                                            prev = out_bytes
                                            if not await emit_with_credit(call_id, state, d.encode(), FLAG_RS_DELTA):
                                                break
                                            continue
                                    prev = out_bytes
                                    if not await emit_with_credit(call_id, state, out_bytes, FLAG_NONE):
                                        break
                                if not state["cancelled"]:
                                    await send(KIND_END, FLAG_NONE, call_id, OK)
                            elif mode == "client_stream":
                                ans = await spec["fn"](inbound_gen())
                                if not state["cancelled"]:
                                    await send(KIND_ANSWER, FLAG_NONE, call_id, OK, ans)
                            elif mode == "bidi":
                                async for out_bytes in spec["fn"](inbound_gen()):
                                    if not await emit_with_credit(call_id, state, out_bytes, FLAG_NONE):
                                        break
                                if not state["cancelled"]:
                                    await send(KIND_END, FLAG_NONE, call_id, OK)
                        except Exception:
                            if not state["cancelled"]:
                                if mode == "client_stream":
                                    await send(KIND_ANSWER, FLAG_NONE, call_id, ERR_BAD_STRUCT)
                                else:
                                    await send(KIND_END, FLAG_NONE, call_id, ERR_BAD_STRUCT)
                        finally:
                            active_streams.pop(call_id, None)

                    t = asyncio.create_task(run_stream(cid, h, st, body))
                    tasks.add(t)
                    t.add_done_callback(tasks.discard)
        except (asyncio.IncompleteReadError, ConnectionError, ValueError):
            pass
        finally:
            for st in active_streams.values():
                st["cancelled"] = True
                async with st["credit_cond"]:
                    st["credit_cond"].notify_all()
                st["inbound"].put_nowait(None)
            for t in list(tasks):
                t.cancel()
            writer.close()

    async def close(self) -> None:
        if self._server:
            self._server.close()
            await self._server.wait_closed()


# ---- Consolidated Zero-Annotation Service Helper ----


T = TypeVar("T")


class LiveState(Generic[T]):
    """Type marker indicating an AsyncIterator server stream uses automatic RsDelta diffing."""


def _unwrap_async_iter(tp: Any) -> Tuple[Optional[Any], bool]:
    origin = get_origin(tp)
    if origin is LiveState:
        return get_args(tp)[0], True
    if origin in (AsyncIterator, AsyncIterable, collections.abc.AsyncIterator, collections.abc.AsyncIterable):
        return get_args(tp)[0], False
    return None, False


class Service:
    """Consolidated Service base class: zero extra annotations, auto-derives op_ids and 4-mode codecs from type hints."""

    service_id: str = ""
    version: int = 1

    @staticmethod
    def client(service_cls: type, transport: TcpRffiClient) -> Any:
        sid = service_cls.service_id
        ver = getattr(service_cls, "version", 1)

        class _Proxy:
            pass

        proxy = _Proxy()
        for name, fn in inspect.getmembers(service_cls, predicate=inspect.isfunction):
            if name.startswith("_") or name in ("client", "server"):
                continue
            hints = get_type_hints(fn)
            sig = inspect.signature(fn)
            params = [p for p in sig.parameters.values() if p.name != "self"]
            if not params or "return" not in hints:
                continue
            req_tp = hints[params[0].name]
            ret_tp = hints["return"]
            op_id = compute_op_id(sid, ver, name)
            req_elem, _ = _unwrap_async_iter(req_tp)
            ret_elem, _ = _unwrap_async_iter(ret_tp)

            if req_elem is not None and ret_elem is not None:
                rc = Struct.codec(req_elem)
                oc = Struct.codec(ret_elem)
                async def _bidi(items, _op=op_id, _rc=rc, _oc=oc):
                    async def _enc():
                        async for it in items:
                            yield _rc.encode(it)
                    async for raw in transport.bidi_stream_raw(_op, _enc()):
                        yield _oc.decode(raw)
                setattr(proxy, name, _bidi)
            elif req_elem is not None:
                rc = Struct.codec(req_elem)
                oc = Struct.codec(ret_tp)
                async def _cstream(items, _op=op_id, _rc=rc, _oc=oc):
                    async def _enc():
                        async for it in items:
                            yield _rc.encode(it)
                    return _oc.decode(await transport.client_stream_raw(_op, _enc()))
                setattr(proxy, name, _cstream)
            elif ret_elem is not None:
                rc = Struct.codec(req_tp)
                oc = Struct.codec(ret_elem)
                async def _sstream(req, _op=op_id, _rc=rc, _oc=oc):
                    async for raw, _was_delta in transport.server_stream_raw(_op, _rc.encode(req)):
                        yield _oc.decode(raw)
                setattr(proxy, name, _sstream)
            else:
                rc = Struct.codec(req_tp)
                oc = Struct.codec(ret_tp)
                async def _unary(req, _op=op_id, _rc=rc, _oc=oc):
                    return _oc.decode(await transport.call_raw(_op, _rc.encode(req)))
                setattr(proxy, name, _unary)
        return proxy

    @staticmethod
    def server(impl: Any) -> Dict[int, Any]:
        cls = type(impl)
        sid = cls.service_id
        ver = getattr(cls, "version", 1)
        handlers: Dict[int, Any] = {}
        for name, fn in inspect.getmembers(cls, predicate=inspect.isfunction):
            if name.startswith("_") or name in ("client", "server"):
                continue
            hints = get_type_hints(fn)
            sig = inspect.signature(fn)
            params = [p for p in sig.parameters.values() if p.name != "self"]
            if not params or "return" not in hints:
                continue
            req_tp = hints[params[0].name]
            ret_tp = hints["return"]
            op_id = compute_op_id(sid, ver, name)
            bound = getattr(impl, name)
            req_elem, _ = _unwrap_async_iter(req_tp)
            ret_elem, is_delta = _unwrap_async_iter(ret_tp)

            if req_elem is not None and ret_elem is not None:
                rc = Struct.codec(req_elem)
                oc = Struct.codec(ret_elem)
                async def _bidi_h(raw_in, _b=bound, _rc=rc, _oc=oc):
                    async def _dec():
                        async for b in raw_in:
                            yield _rc.decode(b)
                    async for out in _b(_dec()):
                        yield _oc.encode(out)
                handlers[op_id] = {"mode": "bidi", "fn": _bidi_h}
            elif req_elem is not None:
                rc = Struct.codec(req_elem)
                oc = Struct.codec(ret_tp)
                async def _cs_h(raw_in, _b=bound, _rc=rc, _oc=oc):
                    async def _dec():
                        async for b in raw_in:
                            yield _rc.decode(b)
                    return _oc.encode(await _b(_dec()))
                handlers[op_id] = {"mode": "client_stream", "fn": _cs_h}
            elif ret_elem is not None:
                rc = Struct.codec(req_tp)
                oc = Struct.codec(ret_elem)
                async def _ss_h(raw_req, _b=bound, _rc=rc, _oc=oc):
                    async for out in _b(_rc.decode(raw_req)):
                        yield _oc.encode(out)
                handlers[op_id] = {"mode": "server_stream", "delta_sync": is_delta, "fn": _ss_h}
            else:
                rc = Struct.codec(req_tp)
                oc = Struct.codec(ret_tp)
                async def _u_h(raw_req, _b=bound, _rc=rc, _oc=oc):
                    res = _b(_rc.decode(raw_req))
                    if inspect.isawaitable(res):
                        res = await res
                    return _oc.encode(res)
                handlers[op_id] = _u_h
        return handlers
