"""Pure-Python Rev 4.1 RKSTRUCT wire format, verifier, canonical fingerprinting, schema-less reader/builder, and RsDelta."""

from __future__ import annotations

import ctypes
import hashlib
import os
import struct
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Tuple, Union

_U16 = struct.Struct("<H").unpack_from
_U32 = struct.Struct("<I").unpack_from
_U32_2 = struct.Struct("<II").unpack_from
_U64 = struct.Struct("<Q").unpack_from
_I32 = struct.Struct("<i").unpack_from
_F64 = struct.Struct("<d").unpack_from
_ZERO_BYTES: Tuple[bytes, ...] = tuple(b"\x00" * i for i in range(17))


class SlotKind:
    NONE = 0
    BOOL = 1
    I8 = 2
    I16 = 3
    I32 = 4
    I64 = 5
    U8 = 6
    U16 = 7
    U32 = 8
    U64 = 9
    F32 = 10
    F64 = 11
    STR = 12
    BYTES = 13
    STRUCT = 14
    REF = 15
    ARRAY = 16
    FIXED_ARRAY = 17
    MAP = 18
    ANY = 19
    UNION = 20


class StructSpec:
    MAGIC = b"RKSTRUCT"
    SHAPE_DESC_MAGIC = b"RSD1"
    DELTA_MAGIC = b"RSDLTA01"
    MAJOR_VERSION = 0
    MINOR_VERSION = 1
    HDR_SIZE = 64
    HDR_OFF_FEATURES = 12
    HDR_OFF_IMAGE_LEN = 16
    HDR_OFF_ROOT_ANY = 24
    HDR_OFF_SHAPE_COUNT = 40
    HDR_OFF_SHAPE_TABLE_REF = 44
    HDR_OFF_DIGEST = 48
    SHAPE_SIZE = 32
    FIELD_SIZE = 16
    ARR_SIZE = 8
    STR_INLINE_MAX = 12
    STR_PREFIX_BYTES = 8
    ANY_STR_INLINE_MAX = 8
    ANY_STR_PREFIX_BYTES = 4
    FEAT_CANONICAL_DIGEST = 1
    FEAT_TILED_64 = 2
    FEAT_STRING_INTERN_POOL = 4
    FEAT_RS_DELTA = 8
    FEAT_KNOWN_MASK = 15
    SFLAG_NO_HEAP_REFS = 1
    SFLAG_TILED_LAYOUT = 2
    SFLAG_UNION = 4
    SFLAG_KNOWN_MASK = 7
    MAX_SHAPES = 65535
    MAX_OPTIONAL_FIELDS = 4096
    MAX_IMAGE_BYTES = 64 * 1024 * 1024
    MAX_DEPTH = 64


SCALAR_SIZE_ALIGN: Dict[int, Tuple[int, int]] = {
    SlotKind.BOOL: (1, 1),
    SlotKind.I8: (1, 1),
    SlotKind.U8: (1, 1),
    SlotKind.I16: (2, 2),
    SlotKind.U16: (2, 2),
    SlotKind.I32: (4, 4),
    SlotKind.U32: (4, 4),
    SlotKind.F32: (4, 4),
    SlotKind.I64: (8, 8),
    SlotKind.U64: (8, 8),
    SlotKind.F64: (8, 8),
}


def align_up(v: int, align: int) -> int:
    if align <= 1:
        return v
    return (v + align - 1) & ~(align - 1)


def is_scalar_kind(kind: int) -> bool:
    return SlotKind.BOOL <= kind <= SlotKind.F64


def slot_size_align(kind: int, elem_kind: int, aux: int, shapes: Sequence["ShapeDef"]) -> Tuple[int, int]:
    if kind in SCALAR_SIZE_ALIGN:
        return SCALAR_SIZE_ALIGN[kind]
    if kind in (SlotKind.STR, SlotKind.BYTES, SlotKind.ANY):
        return (16, 8)
    if kind == SlotKind.STRUCT:
        s = shapes[aux - 1]
        return (s.row_size, s.alignment)
    if kind in (SlotKind.ARRAY, SlotKind.MAP, SlotKind.REF):
        return (4, 4)
    if kind == SlotKind.UNION:
        return (8, 4)
    if kind == SlotKind.FIXED_ARRAY:
        es, ea = slot_size_align(elem_kind, 0, 0, shapes)
        return (es * aux, ea)
    return (0, 1)


def map_entry_layout(val_kind: int, val_aux: int, shapes: Sequence["ShapeDef"]) -> Tuple[int, int, int]:
    vs, va = slot_size_align(val_kind, 0, val_aux, shapes)
    entry_align = max(8, va)
    val_off = align_up(16, va)
    entry_size = align_up(val_off + vs, entry_align)
    return (val_off, entry_size, entry_align)


@dataclass
class FieldDef:
    name: str
    kind: int
    elem_kind: int = 0
    offset: int = 0
    aux: int = 0
    presence: int = 0


@dataclass
class ShapeDef:
    name: str
    fields: List[FieldDef] = field(default_factory=list)
    row_size: int = 0
    alignment: int = 1
    flags: int = 0
    optional_count: int = 0
    presence_offset: int = 0
    fingerprint: int = 0


def finalize_layout(shape: ShapeDef, shapes: Sequence[ShapeDef]) -> None:
    if (shape.flags & StructSpec.SFLAG_UNION) != 0:
        for f in shape.fields:
            f.offset = 0
        shape.fields.sort(key=lambda f: f.name.encode("utf-8"))
        shape.row_size = 8
        shape.alignment = 4
        shape.optional_count = 0
        shape.presence_offset = 0
        shape.flags &= ~StructSpec.SFLAG_NO_HEAP_REFS
        return

    indexed = list(enumerate(shape.fields))
    metas = []
    max_align = max(1, shape.alignment)
    has_heap_refs = False
    opt_count = 0
    for idx, f in indexed:
        sz, al = slot_size_align(f.kind, f.elem_kind, f.aux, shapes)
        if al > max_align:
            max_align = al
        if f.kind in (SlotKind.STR, SlotKind.BYTES, SlotKind.REF, SlotKind.ARRAY, SlotKind.MAP, SlotKind.ANY, SlotKind.UNION):
            has_heap_refs = True
        elif f.kind == SlotKind.STRUCT and 1 <= f.aux <= len(shapes):
            if (shapes[f.aux - 1].flags & StructSpec.SFLAG_NO_HEAP_REFS) == 0:
                has_heap_refs = True
        if (f.presence & 0x7FFF) > 0:
            opt_count += 1
        metas.append((idx, f, sz, al))

    # Desc alignment, tie-break declaration order (identical to Kotlin/C++/TS!)
    metas.sort(key=lambda m: (-m[3], m[0]))
    off = 0
    for _, f, sz, al in metas:
        off = align_up(off, al)
        f.offset = off
        off += sz

    shape.optional_count = opt_count
    if opt_count > 0:
        shape.presence_offset = off
        off += (opt_count + 7) // 8
    else:
        shape.presence_offset = 0

    shape.alignment = max_align
    shape.row_size = align_up(max(1, off), max_align)
    if not has_heap_refs:
        shape.flags |= StructSpec.SFLAG_NO_HEAP_REFS
    else:
        shape.flags &= ~StructSpec.SFLAG_NO_HEAP_REFS
    # Sort fields by unsigned UTF-8 name AFTER assigning offsets!
    shape.fields.sort(key=lambda f: f.name.encode("utf-8"))


def compute_shape_fingerprint(shape_id: int, shapes: Sequence[ShapeDef]) -> int:
    id_to_num: Dict[int, int] = {}
    order: List[int] = []

    def assign(sid: int) -> int:
        if sid not in id_to_num:
            id_to_num[sid] = len(order) + 1
            order.append(sid)
        return id_to_num[sid]

    def uses_shape(f: FieldDef) -> bool:
        return f.kind in (SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION) or (
            f.kind in (SlotKind.ARRAY, SlotKind.MAP)
            and f.elem_kind in (SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION)
        )

    assign(shape_id)
    idx = 0
    while idx < len(order):
        s = shapes[order[idx] - 1]
        for f in s.fields:
            if uses_shape(f) and 1 <= f.aux <= len(shapes):
                assign(f.aux)
        idx += 1

    out = bytearray()
    out.extend(StructSpec.SHAPE_DESC_MAGIC)
    out.extend(struct.pack("<H", len(order)))
    for sid in order:
        s = shapes[sid - 1]
        nb = s.name.encode("utf-8")
        apow = 0
        a = s.alignment
        while a > 1:
            a >>= 1
            apow += 1
        out.extend(struct.pack("<H", len(nb)))
        out.extend(nb)
        out.extend(struct.pack("<IBBHIH", s.row_size, apow, s.flags, s.optional_count, s.presence_offset, len(s.fields)))
        for f in s.fields:
            fn = f.name.encode("utf-8")
            aux = id_to_num.get(f.aux, f.aux) if uses_shape(f) else f.aux
            out.extend(struct.pack("<H", len(fn)))
            out.extend(fn)
            out.extend(struct.pack("<BBIHH", f.kind, f.elem_kind, f.offset, aux, f.presence))

    digest = hashlib.sha256(out).digest()
    return struct.unpack_from("<Q", digest, 0)[0]


def block_digest128(data: Union[bytes, bytearray, memoryview], length: Optional[int] = None) -> bytes:
    mv = memoryview(data)
    n = len(mv) if length is None else length
    h = hashlib.sha256()
    if n >= StructSpec.HDR_SIZE:
        h.update(mv[: StructSpec.HDR_OFF_DIGEST])
        h.update(b"\x00" * 16)
        if n > StructSpec.HDR_SIZE:
            h.update(mv[StructSpec.HDR_SIZE : n])
    else:
        h.update(mv[:n])
    return h.digest()[:16]


def read_str16(buf: Union[bytes, bytearray, memoryview], off: int) -> str:
    ln = struct.unpack_from("<I", buf, off)[0]
    if ln <= StructSpec.STR_INLINE_MAX:
        return bytes(buf[off + 4 : off + 4 + ln]).decode("utf-8")
    ref = struct.unpack_from("<I", buf, off + 12)[0]
    base = ref * 8
    return bytes(buf[base : base + ln]).decode("utf-8")


def read_bytes16(buf: Union[bytes, bytearray, memoryview], off: int) -> bytes:
    ln = struct.unpack_from("<I", buf, off)[0]
    if ln <= StructSpec.STR_INLINE_MAX:
        return bytes(buf[off + 4 : off + 4 + ln])
    ref = struct.unpack_from("<I", buf, off + 12)[0]
    base = ref * 8
    return bytes(buf[base : base + ln])


def is_field_present(buf: Union[bytes, bytearray, memoryview], row_off: int, pres_off: int, bit0: int) -> bool:
    return (buf[row_off + pres_off + (bit0 >> 3)] & (1 << (bit0 & 7))) != 0


def _bytes_all_zero(mv: memoryview, off: int, length: int) -> bool:
    if length <= 0:
        return True
    if length <= 16:
        return mv[off : off + length] == _ZERO_BYTES[length]
    return mv[off : off + length] == (b"\x00" * length)


def _valid_array_or_map_elem(elem_kind: int) -> bool:
    return (
        SlotKind.BOOL <= elem_kind <= SlotKind.BYTES
        or elem_kind in (SlotKind.STRUCT, SlotKind.REF, SlotKind.ANY, SlotKind.UNION)
    )


def _check_str16_bounds(
    mv: memoryview,
    off: int,
    img_len: int,
    is_str: bool,
    raw_buf: Optional[Union[bytes, bytearray]] = None,
) -> None:
    if off < 0 or off + 16 > img_len:
        raise ValueError("ERR_OUT_OF_BOUNDS")
    ln = _U32(mv, off)[0]
    if ln <= StructSpec.STR_INLINE_MAX:
        pad = StructSpec.STR_INLINE_MAX - ln
        if pad > 0 and mv[off + 4 + ln : off + 16] != _ZERO_BYTES[pad]:
            raise ValueError("ERR_NONZERO_PADDING")
        if is_str and ln > 0:
            try:
                if raw_buf is not None:
                    raw_buf[off + 4 : off + 4 + ln].decode("utf-8")
                else:
                    bytes(mv[off + 4 : off + 4 + ln]).decode("utf-8")
            except UnicodeDecodeError as exc:
                raise ValueError("ERR_INVALID_UTF8") from exc
        return
    ref = _U32(mv, off + 12)[0]
    base = ref * 8
    padded = (ln + 7) & ~7
    if ref == 0 or base < StructSpec.HDR_SIZE or base > img_len or padded > img_len - base:
        raise ValueError("ERR_OUT_OF_BOUNDS")
    if padded > ln and mv[base + ln : base + padded] != _ZERO_BYTES[padded - ln]:
        raise ValueError("ERR_NONZERO_PADDING")
    if is_str:
        try:
            if raw_buf is not None:
                raw_buf[base : base + ln].decode("utf-8")
            else:
                bytes(mv[base : base + ln]).decode("utf-8")
        except UnicodeDecodeError as exc:
            raise ValueError("ERR_INVALID_UTF8") from exc


class _CRsError(ctypes.Structure):
    _fields_ = [
        ("code", ctypes.c_int32),
        ("byte_offset", ctypes.c_uint64),
        ("field_name", ctypes.c_char * 128),
        ("message", ctypes.c_char * 256),
    ]


def _buffer_addr_and_len(data: Union[bytes, bytearray, memoryview]) -> Tuple[int, int, Any]:
    """Returns `(raw_ptr_int, byte_len, keepalive_owner)` without copying `bytes` or `bytearray`."""
    if isinstance(data, bytes):
        cptr = ctypes.c_char_p(data)
        addr = ctypes.cast(cptr, ctypes.c_void_p).value or 0
        return addr, len(data), (data, cptr)
    if isinstance(data, bytearray):
        n = len(data)
        if n == 0:
            return 0, 0, data
        arr = (ctypes.c_uint8 * n).from_buffer(data)
        return ctypes.addressof(arr), n, (data, arr)
    mv = memoryview(data)
    n = mv.nbytes
    if n == 0:
        return 0, 0, mv
    if mv.c_contiguous and not mv.readonly:
        arr = (ctypes.c_uint8 * n).from_buffer(mv)
        return ctypes.addressof(arr), n, (mv, arr)
    b = mv.tobytes()
    cptr = ctypes.c_char_p(b)
    addr = ctypes.cast(cptr, ctypes.c_void_p).value or 0
    return addr, n, (b, cptr)


class NativeStructLib:
    """Optional `ctypes` bridge into native C++23 `libReaktorStruct` for SIMD verification and scans."""

    def __init__(self, path: str) -> None:
        self.path = path
        lib = ctypes.CDLL(path)
        self._lib = lib

        self._rs_verify_bytes = lib.rs_verify_bytes
        self._rs_verify_bytes.argtypes = [
            ctypes.c_void_p,
            ctypes.c_uint64,
            ctypes.c_void_p,
            ctypes.POINTER(_CRsError),
        ]
        self._rs_verify_bytes.restype = ctypes.c_int32

        self._rs_sum_f64_i32_strided = getattr(lib, "rs_sum_f64_i32_strided", None)
        if self._rs_sum_f64_i32_strided is not None:
            self._rs_sum_f64_i32_strided.argtypes = [
                ctypes.c_void_p,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_uint32,
            ]
            self._rs_sum_f64_i32_strided.restype = ctypes.c_double

        self._rs_count_filter_u8_i32 = getattr(lib, "rs_count_filter_u8_i32", None)
        if self._rs_count_filter_u8_i32 is not None:
            self._rs_count_filter_u8_i32.argtypes = [
                ctypes.c_void_p,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_int32,
            ]
            self._rs_count_filter_u8_i32.restype = ctypes.c_uint64

        self._rs_count_str16_eq = getattr(lib, "rs_count_str16_eq", None)
        if self._rs_count_str16_eq is not None:
            self._rs_count_str16_eq.argtypes = [
                ctypes.c_void_p,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.c_uint64,
                ctypes.c_uint64,
            ]
            self._rs_count_str16_eq.restype = ctypes.c_uint64

    def verify_bytes(self, data: Union[bytes, bytearray, memoryview]) -> None:
        addr, n, _keepalive = _buffer_addr_and_len(data)
        err = _CRsError()
        st = self._rs_verify_bytes(addr, n, None, ctypes.byref(err))
        if st != 0:
            msg = err.message.decode("utf-8", errors="replace").strip()
            raise ValueError(msg or f"ERR_NATIVE_VERIFY_{st}")

    def sum_f64_i32_strided(
        self,
        data: Union[bytes, bytearray, memoryview],
        rows_off: int,
        count: int,
        stride: int,
        f64_off: int,
        i32_off: int,
    ) -> float:
        if self._rs_sum_f64_i32_strided is None:
            raise RuntimeError("rs_sum_f64_i32_strided not exported by native library")
        addr, n, _keepalive = _buffer_addr_and_len(data)
        if rows_off < 0 or rows_off + count * stride > n:
            raise ValueError("ERR_OUT_OF_BOUNDS")
        return float(self._rs_sum_f64_i32_strided(addr + rows_off, count, stride, f64_off, i32_off))

    def count_filter_u8_i32(
        self,
        data: Union[bytes, bytearray, memoryview],
        rows_off: int,
        count: int,
        stride: int,
        u8_off: int,
        i32_off: int,
        gt_threshold: int,
    ) -> int:
        if self._rs_count_filter_u8_i32 is None:
            raise RuntimeError("rs_count_filter_u8_i32 not exported by native library")
        addr, n, _keepalive = _buffer_addr_and_len(data)
        if rows_off < 0 or rows_off + count * stride > n:
            raise ValueError("ERR_OUT_OF_BOUNDS")
        return int(self._rs_count_filter_u8_i32(addr + rows_off, count, stride, u8_off, i32_off, gt_threshold))

    def count_str16_eq(
        self,
        data: Union[bytes, bytearray, memoryview],
        rows_off: int,
        count: int,
        stride: int,
        str_off: int,
        k0: int,
        k1: int,
    ) -> int:
        if self._rs_count_str16_eq is None:
            raise RuntimeError("rs_count_str16_eq not exported by native library")
        addr, n, _keepalive = _buffer_addr_and_len(data)
        if rows_off < 0 or rows_off + count * stride > n:
            raise ValueError("ERR_OUT_OF_BOUNDS")
        return int(self._rs_count_str16_eq(addr + rows_off, count, stride, str_off, k0, k1))


_NATIVE_LIB: Optional[NativeStructLib] = None
_NATIVE_AUTOPROBED: bool = False


def load_native_library(path: Optional[str] = None) -> Optional[NativeStructLib]:
    """Loads (or disables, with `path=''`) the optional C++23 `libReaktorStruct` accelerator."""
    global _NATIVE_LIB, _NATIVE_AUTOPROBED
    _NATIVE_AUTOPROBED = True
    if path == "":
        _NATIVE_LIB = None
        return None
    target = path or os.environ.get("REAKTOR_STRUCT_NATIVE_LIB")
    if not target:
        return _NATIVE_LIB
    _NATIVE_LIB = NativeStructLib(target)
    return _NATIVE_LIB


def get_native_library() -> Optional[NativeStructLib]:
    """Returns the loaded `NativeStructLib`, auto-probing `REAKTOR_STRUCT_NATIVE_LIB` once."""
    global _NATIVE_LIB, _NATIVE_AUTOPROBED
    if not _NATIVE_AUTOPROBED:
        _NATIVE_AUTOPROBED = True
        env_path = os.environ.get("REAKTOR_STRUCT_NATIVE_LIB")
        if env_path and os.path.exists(env_path):
            try:
                _NATIVE_LIB = NativeStructLib(env_path)
            except OSError:
                _NATIVE_LIB = None
    return _NATIVE_LIB


def sum_f64_i32_strided(
    data: Union[bytes, bytearray, memoryview],
    rows_off: int,
    count: int,
    stride: int,
    f64_off: int,
    i32_off: int,
    *,
    use_native: Optional[bool] = None,
) -> float:
    lib = get_native_library() if use_native is not False else None
    if lib is not None and lib._rs_sum_f64_i32_strided is not None:
        return lib.sum_f64_i32_strided(data, rows_off, count, stride, f64_off, i32_off)
    mv = memoryview(data)
    acc = 0.0
    f64_u = _F64
    i32_u = _I32
    end = rows_off + count * stride
    for off in range(rows_off, end, stride):
        acc += f64_u(mv, off + f64_off)[0] + i32_u(mv, off + i32_off)[0]
    return acc


def count_filter_u8_i32(
    data: Union[bytes, bytearray, memoryview],
    rows_off: int,
    count: int,
    stride: int,
    u8_off: int,
    i32_off: int,
    gt_threshold: int,
    *,
    use_native: Optional[bool] = None,
) -> int:
    lib = get_native_library() if use_native is not False else None
    if lib is not None and lib._rs_count_filter_u8_i32 is not None:
        return lib.count_filter_u8_i32(data, rows_off, count, stride, u8_off, i32_off, gt_threshold)
    mv = memoryview(data)
    i32_u = _I32
    hits = 0
    end = rows_off + count * stride
    for off in range(rows_off, end, stride):
        if mv[off + u8_off] != 0 and i32_u(mv, off + i32_off)[0] > gt_threshold:
            hits += 1
    return hits


def count_str16_eq(
    data: Union[bytes, bytearray, memoryview],
    rows_off: int,
    count: int,
    stride: int,
    str_off: int,
    k0: int,
    k1: int,
    *,
    use_native: Optional[bool] = None,
) -> int:
    lib = get_native_library() if use_native is not False else None
    if lib is not None and lib._rs_count_str16_eq is not None:
        return lib.count_str16_eq(data, rows_off, count, stride, str_off, k0, k1)
    mv = memoryview(data)
    u64_u = _U64
    hits = 0
    end = rows_off + count * stride
    for off in range(rows_off + str_off, end + str_off, stride):
        if u64_u(mv, off)[0] == k0 and u64_u(mv, off + 8)[0] == k1:
            hits += 1
    return hits


def parse_shapes(data: Union[bytes, bytearray, memoryview]) -> List[ShapeDef]:
    mv = memoryview(data)
    n = len(mv)
    if n < StructSpec.HDR_SIZE:
        raise ValueError("ERR_BAD_LENGTH")
    count = struct.unpack_from("<I", mv, StructSpec.HDR_OFF_SHAPE_COUNT)[0]
    table_ref = struct.unpack_from("<I", mv, StructSpec.HDR_OFF_SHAPE_TABLE_REF)[0]
    if count == 0:
        if table_ref != 0:
            raise ValueError("ERR_BAD_SHAPE_TABLE")
        return []
    if count > StructSpec.MAX_SHAPES:
        raise ValueError("ERR_BAD_SHAPE_TABLE")
    base = table_ref * 8
    table_bytes = count * StructSpec.SHAPE_SIZE
    if table_ref == 0 or base < StructSpec.HDR_SIZE or base > n or table_bytes > n - base:
        raise ValueError("ERR_BAD_SHAPE_TABLE")
    shapes: List[ShapeDef] = []
    for i in range(count):
        so = base + i * StructSpec.SHAPE_SIZE
        fp, row_size, fcnt, ocnt, poff, fref, nref, nlen, apow, sflags = struct.unpack_from("<QIHHIIIHBB", mv, so)
        if apow > 6:
            raise ValueError("ERR_INVALID_SHAPE")
        align = 1 << apow
        if (sflags & ~StructSpec.SFLAG_KNOWN_MASK) != 0:
            raise ValueError("ERR_INVALID_SHAPE")
        if row_size == 0 or row_size > 16_777_216 or (row_size % align) != 0:
            raise ValueError("ERR_INVALID_SHAPE")
        if ocnt > StructSpec.MAX_OPTIONAL_FIELDS:
            raise ValueError("ERR_INVALID_SHAPE")
        sname = ""
        if nlen > 0:
            noff = nref * 8
            npad = align_up(nlen, 8)
            if nref == 0 or noff < StructSpec.HDR_SIZE or noff > n or npad > n - noff:
                raise ValueError("ERR_INVALID_SHAPE")
            if npad > nlen and not _bytes_all_zero(mv, noff + nlen, npad - nlen):
                raise ValueError("ERR_NONZERO_PADDING")
            try:
                sname = bytes(mv[noff : noff + nlen]).decode("utf-8")
            except UnicodeDecodeError as exc:
                raise ValueError("ERR_INVALID_UTF8") from exc
        fields: List[FieldDef] = []
        if fcnt > 0:
            fbase = fref * 8
            fbytes = fcnt * StructSpec.FIELD_SIZE
            if fref == 0 or fbase < StructSpec.HDR_SIZE or fbase > n or fbytes > n - fbase:
                raise ValueError("ERR_INVALID_SHAPE")
            for j in range(fcnt):
                fo = fbase + j * StructSpec.FIELD_SIZE
                fnref, fnlen, fkind, felem, foff, faux, fpres = struct.unpack_from("<IHBBIHH", mv, fo)
                if fnlen == 0:
                    raise ValueError("ERR_INVALID_SHAPE")
                fnoff = fnref * 8
                fnpad = align_up(fnlen, 8)
                if fnref == 0 or fnoff < StructSpec.HDR_SIZE or fnoff > n or fnpad > n - fnoff:
                    raise ValueError("ERR_INVALID_SHAPE")
                if fnpad > fnlen and not _bytes_all_zero(mv, fnoff + fnlen, fnpad - fnlen):
                    raise ValueError("ERR_NONZERO_PADDING")
                try:
                    fname = bytes(mv[fnoff : fnoff + fnlen]).decode("utf-8")
                except UnicodeDecodeError as exc:
                    raise ValueError("ERR_INVALID_UTF8") from exc
                fields.append(FieldDef(fname, fkind, felem, foff, faux, fpres))
        shapes.append(
            ShapeDef(
                name=sname,
                fields=fields,
                row_size=row_size,
                alignment=align,
                flags=sflags,
                optional_count=ocnt,
                presence_offset=poff,
                fingerprint=fp,
            )
        )
    return shapes


def verify_block(data: Union[bytes, bytearray, memoryview], *, use_native: Optional[bool] = None) -> None:
    if use_native is not False:
        native = get_native_library()
        if native is not None:
            native.verify_bytes(data)
            return

    raw_buf = data if isinstance(data, (bytes, bytearray)) else None
    mv = memoryview(data)
    n = len(mv)
    if n < StructSpec.HDR_SIZE or (n & 7) != 0 or n > StructSpec.MAX_IMAGE_BYTES:
        raise ValueError("ERR_BAD_LENGTH")
    if (raw_buf[:8] if raw_buf is not None else bytes(mv[:8])) != StructSpec.MAGIC:
        raise ValueError("ERR_BAD_MAGIC")
    major = _U16(mv, 8)[0]
    if major != StructSpec.MAJOR_VERSION:
        raise ValueError("ERR_UNSUPPORTED_VERSION")
    features = _U32(mv, StructSpec.HDR_OFF_FEATURES)[0]
    if (features & ~StructSpec.FEAT_KNOWN_MASK) != 0:
        raise ValueError("ERR_UNKNOWN_FEATURE")
    img_len = _U64(mv, StructSpec.HDR_OFF_IMAGE_LEN)[0]
    if img_len < StructSpec.HDR_SIZE or (img_len & 7) != 0 or img_len > n or img_len > StructSpec.MAX_IMAGE_BYTES:
        raise ValueError("ERR_BAD_LENGTH")
    if (features & StructSpec.FEAT_CANONICAL_DIGEST) != 0:
        expected = block_digest128(mv, img_len)
        if mv[StructSpec.HDR_OFF_DIGEST : StructSpec.HDR_OFF_DIGEST + 16] != expected:
            raise ValueError("ERR_DIGEST_MISMATCH")
    elif mv[StructSpec.HDR_OFF_DIGEST : StructSpec.HDR_OFF_DIGEST + 16] != _ZERO_BYTES[16]:
        raise ValueError("ERR_NONZERO_RESERVED")

    shapes = parse_shapes(mv[:img_len])
    color = [0] * len(shapes)

    def _has_cycle(sid: int) -> bool:
        color[sid - 1] = 1
        for f in shapes[sid - 1].fields:
            if f.kind == SlotKind.STRUCT:
                if f.aux < 1 or f.aux > len(shapes):
                    return False
                if color[f.aux - 1] == 1:
                    return True
                if color[f.aux - 1] == 0 and _has_cycle(f.aux):
                    return True
        color[sid - 1] = 2
        return False

    for sid in range(1, len(shapes) + 1):
        if color[sid - 1] == 0 and _has_cycle(sid):
            raise ValueError("ERR_SHAPE_CYCLE")

    for s in shapes:
        if (s.flags & StructSpec.SFLAG_UNION) != 0:
            if s.row_size != 8 or s.alignment != 4 or s.optional_count != 0 or not s.fields:
                raise ValueError("ERR_INVALID_SHAPE")
            for f in s.fields:
                if (
                    f.kind != SlotKind.REF or f.elem_kind != SlotKind.NONE or f.offset != 0 or f.presence != 0
                    or f.aux < 1 or f.aux > len(shapes) or (shapes[f.aux - 1].flags & StructSpec.SFLAG_UNION) != 0
                ):
                    raise ValueError("ERR_INVALID_SHAPE")
            continue
        pres_bytes = (s.optional_count + 7) >> 3
        if pres_bytes > 0 and (s.presence_offset < 0 or s.presence_offset + pres_bytes > s.row_size):
            raise ValueError("ERR_INVALID_SHAPE")
        for f in s.fields:
            if f.kind == SlotKind.NONE or f.kind > SlotKind.UNION:
                raise ValueError("ERR_INVALID_SHAPE")
            if f.kind in (SlotKind.ARRAY, SlotKind.MAP) and not _valid_array_or_map_elem(f.elem_kind):
                raise ValueError("ERR_INVALID_SHAPE")
            if f.kind in (SlotKind.STRUCT, SlotKind.REF) and (f.aux < 1 or f.aux > len(shapes)):
                raise ValueError("ERR_INVALID_SHAPE")
            if f.kind == SlotKind.UNION and (f.aux < 1 or f.aux > len(shapes) or (shapes[f.aux - 1].flags & StructSpec.SFLAG_UNION) == 0):
                raise ValueError("ERR_INVALID_SHAPE")
            if f.kind in (SlotKind.ARRAY, SlotKind.MAP) and f.elem_kind in (SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION):
                if f.aux < 1 or f.aux > len(shapes):
                    raise ValueError("ERR_INVALID_SHAPE")
            fsize, falign = slot_size_align(f.kind, f.elem_kind, f.aux, shapes)
            if falign > s.alignment or f.offset < 0 or (f.offset % falign) != 0 or f.offset + fsize > s.row_size:
                raise ValueError("ERR_INVALID_SHAPE")

    # Precompute per-shape verification plans: skip numeric scalars (I8..F64) and trivial inline structs.
    # Plan tuple: (row_size, presence_offset, is_trivial, check_fields_tuple)
    # where each check_field is (kind, elem_kind, aux, offset, opt1).
    plans: List[Optional[Tuple[int, int, bool, Tuple[Tuple[int, int, int, int, int], ...]]]] = [None] * len(shapes)

    def _build_plan(sid: int) -> Tuple[int, int, bool, Tuple[Tuple[int, int, int, int, int], ...]]:
        existing = plans[sid - 1]
        if existing is not None:
            return existing
        s = shapes[sid - 1]
        if (s.flags & StructSpec.SFLAG_UNION) != 0:
            p = (s.row_size, 0, False, tuple((f.kind, f.elem_kind, f.aux, f.offset, 0) for f in s.fields))
            plans[sid - 1] = p
            return p
        cfs: List[Tuple[int, int, int, int, int]] = []
        for f in s.fields:
            fk = f.kind
            if SlotKind.I8 <= fk <= SlotKind.F64:
                continue
            if fk == SlotKind.FIXED_ARRAY and SlotKind.I8 <= f.elem_kind <= SlotKind.F64:
                continue
            if fk == SlotKind.STRUCT and _build_plan(f.aux)[2]:
                continue
            cfs.append((fk, f.elem_kind, f.aux, f.offset, f.presence & 0x7FFF))
        p = (s.row_size, s.presence_offset, len(cfs) == 0, tuple(cfs))
        plans[sid - 1] = p
        return p

    for sid in range(1, len(shapes) + 1):
        _build_plan(sid)

    u32 = _U32
    u32_2 = _U32_2
    zeros = _ZERO_BYTES
    hdr_size = StructSpec.HDR_SIZE
    inline_max = StructSpec.STR_INLINE_MAX

    def _verify_str16_fast(off: int, is_str: bool) -> None:
        ln = u32(mv, off)[0]
        if ln <= inline_max:
            pad = inline_max - ln
            if pad > 0 and mv[off + 4 + ln : off + 16] != zeros[pad]:
                raise ValueError("ERR_NONZERO_PADDING")
            if is_str and ln > 0:
                try:
                    if raw_buf is not None:
                        raw_buf[off + 4 : off + 4 + ln].decode("utf-8")
                    else:
                        bytes(mv[off + 4 : off + 4 + ln]).decode("utf-8")
                except UnicodeDecodeError as exc:
                    raise ValueError("ERR_INVALID_UTF8") from exc
            return
        ref = u32(mv, off + 12)[0]
        base = ref * 8
        padded = (ln + 7) & ~7
        if ref == 0 or base < hdr_size or base > img_len or padded > img_len - base:
            raise ValueError("ERR_OUT_OF_BOUNDS")
        if padded > ln and mv[base + ln : base + padded] != zeros[padded - ln]:
            raise ValueError("ERR_NONZERO_PADDING")
        if is_str:
            try:
                if raw_buf is not None:
                    raw_buf[base : base + ln].decode("utf-8")
                else:
                    bytes(mv[base : base + ln]).decode("utf-8")
            except UnicodeDecodeError as exc:
                raise ValueError("ERR_INVALID_UTF8") from exc

    def _verify_slot(kind: int, elem_kind: int, aux: int, off: int, depth: int) -> None:
        if depth > StructSpec.MAX_DEPTH:
            raise ValueError("ERR_MAX_DEPTH")
        if kind == SlotKind.NONE or (SlotKind.I8 <= kind <= SlotKind.F64):
            return
        if kind == SlotKind.BOOL:
            if mv[off] > 1:
                raise ValueError("ERR_INVALID_VALUE")
            return
        if kind == SlotKind.STR:
            if off < 0 or off + 16 > img_len:
                raise ValueError("ERR_OUT_OF_BOUNDS")
            _verify_str16_fast(off, True)
            return
        if kind == SlotKind.BYTES:
            if off < 0 or off + 16 > img_len:
                raise ValueError("ERR_OUT_OF_BOUNDS")
            _verify_str16_fast(off, False)
            return
        if kind == SlotKind.STRUCT:
            _verify_row(aux, off, depth + 1)
            return
        if kind == SlotKind.FIXED_ARRAY:
            if elem_kind == SlotKind.BOOL:
                for k in range(off, off + aux):
                    if mv[k] > 1:
                        raise ValueError("ERR_INVALID_VALUE")
            return
        if kind == SlotKind.REF:
            ref = u32(mv, off)[0]
            if ref == 0:
                return
            target = ref * 8
            if aux < 1 or aux > len(shapes) or target < hdr_size or target + shapes[aux - 1].row_size > img_len:
                raise ValueError("ERR_OUT_OF_BOUNDS")
            _verify_row(aux, target, depth + 1)
            return
        if kind == SlotKind.UNION:
            if aux < 1 or aux > len(shapes):
                raise ValueError("ERR_INVALID_SHAPE")
            s = shapes[aux - 1]
            tag, ref = u32_2(mv, off)
            if tag == 0 or tag > len(s.fields):
                raise ValueError("ERR_INVALID_VALUE")
            arm_sid = s.fields[tag - 1].aux
            target = ref * 8
            if ref == 0 or arm_sid < 1 or arm_sid > len(shapes) or target < hdr_size or target + shapes[arm_sid - 1].row_size > img_len:
                raise ValueError("ERR_OUT_OF_BOUNDS")
            _verify_row(arm_sid, target, depth + 1)
            return
        if kind in (SlotKind.ARRAY, SlotKind.MAP):
            ref = u32(mv, off)[0]
            if ref == 0:
                return
            elem_base = ref * 8
            if elem_base < hdr_size + StructSpec.ARR_SIZE or elem_base > img_len:
                raise ValueError("ERR_OUT_OF_BOUNDS")
            cnt = u32(mv, elem_base - 8)[0]
            if kind == SlotKind.ARRAY:
                esize, _ = slot_size_align(elem_kind, 0, aux, shapes)
                if elem_base + cnt * esize > img_len:
                    raise ValueError("ERR_OUT_OF_BOUNDS")
                if elem_kind == SlotKind.STRUCT:
                    elem_plan = plans[aux - 1]
                    assert elem_plan is not None
                    row_sz, pres_off, is_triv, check_fields = elem_plan
                    if not is_triv:
                        if depth + 2 > StructSpec.MAX_DEPTH:
                            raise ValueError("ERR_MAX_DEPTH")
                        end_row = elem_base + cnt * row_sz
                        for row_off in range(elem_base, end_row, row_sz):
                            for fk, fek, faux, foff, opt1 in check_fields:
                                if opt1 > 0 and (mv[row_off + pres_off + ((opt1 - 1) >> 3)] & (1 << ((opt1 - 1) & 7))) == 0:
                                    continue
                                slot_off = row_off + foff
                                if fk == SlotKind.BOOL:
                                    if mv[slot_off] > 1:
                                        raise ValueError("ERR_INVALID_VALUE")
                                elif fk == SlotKind.STR:
                                    _verify_str16_fast(slot_off, True)
                                elif fk == SlotKind.BYTES:
                                    _verify_str16_fast(slot_off, False)
                                else:
                                    _verify_slot(fk, fek, faux, slot_off, depth + 2)
                elif elem_kind == SlotKind.STR:
                    for eo in range(elem_base, elem_base + cnt * 16, 16):
                        _verify_str16_fast(eo, True)
                elif elem_kind == SlotKind.BYTES:
                    for eo in range(elem_base, elem_base + cnt * 16, 16):
                        _verify_str16_fast(eo, False)
                elif elem_kind == SlotKind.BOOL:
                    for eo in range(elem_base, elem_base + cnt):
                        if mv[eo] > 1:
                            raise ValueError("ERR_INVALID_VALUE")
                elif elem_kind > SlotKind.F64:
                    for i in range(cnt):
                        _verify_slot(elem_kind, 0, aux, elem_base + i * esize, depth + 1)
            else:
                val_off, entry_size, _ = map_entry_layout(elem_kind, aux, shapes)
                if elem_base + cnt * entry_size > img_len:
                    raise ValueError("ERR_OUT_OF_BOUNDS")
                for i in range(cnt):
                    eo = elem_base + i * entry_size
                    _verify_str16_fast(eo, True)
                    _verify_slot(elem_kind, 0, aux, eo + val_off, depth + 1)
            return
        if kind == SlotKind.ANY:
            _verify_any(off, depth + 1)

    def _verify_row(sid: int, row_off: int, depth: int) -> None:
        if depth > StructSpec.MAX_DEPTH:
            raise ValueError("ERR_MAX_DEPTH")
        if sid < 1 or sid > len(shapes):
            raise ValueError("ERR_INVALID_SHAPE")
        plan = plans[sid - 1]
        assert plan is not None
        row_sz, pres_off, is_triv, check_fields = plan
        if row_off < hdr_size or row_off + row_sz > img_len:
            raise ValueError("ERR_OUT_OF_BOUNDS")
        if is_triv:
            return
        for fk, fek, faux, foff, opt1 in check_fields:
            if opt1 > 0 and (mv[row_off + pres_off + ((opt1 - 1) >> 3)] & (1 << ((opt1 - 1) & 7))) == 0:
                continue
            slot_off = row_off + foff
            if fk == SlotKind.BOOL:
                if mv[slot_off] > 1:
                    raise ValueError("ERR_INVALID_VALUE")
            elif fk == SlotKind.STR:
                _verify_str16_fast(slot_off, True)
            elif fk == SlotKind.BYTES:
                _verify_str16_fast(slot_off, False)
            else:
                _verify_slot(fk, fek, faux, slot_off, depth + 1)

    def _verify_any(any_off: int, depth: int) -> None:
        if depth > StructSpec.MAX_DEPTH:
            raise ValueError("ERR_MAX_DEPTH")
        if any_off < 0 or any_off + 16 > img_len:
            raise ValueError("ERR_OUT_OF_BOUNDS")
        kind = mv[any_off]
        elem_kind = mv[any_off + 1]
        aux = _U16(mv, any_off + 2)[0]
        if kind == SlotKind.NONE:
            return
        if kind in (SlotKind.STRUCT, SlotKind.REF):
            if aux < 1 or aux > len(shapes):
                raise ValueError("ERR_INVALID_SHAPE")
            ref = u32(mv, any_off + 8)[0]
            target = ref * 8
            if ref == 0 or target < hdr_size or target + shapes[aux - 1].row_size > img_len:
                raise ValueError("ERR_OUT_OF_BOUNDS")
            _verify_row(aux, target, depth + 1)
        elif kind == SlotKind.UNION:
            if aux < 1 or aux > len(shapes) or (shapes[aux - 1].flags & StructSpec.SFLAG_UNION) == 0:
                raise ValueError("ERR_INVALID_SHAPE")
            _verify_slot(SlotKind.UNION, 0, aux, any_off + 8, depth + 1)
        elif kind in (SlotKind.ARRAY, SlotKind.MAP):
            _verify_slot(kind, elem_kind, aux, any_off + 8, depth + 1)
        elif kind in (SlotKind.STR, SlotKind.BYTES):
            ln = u32(mv, any_off + 4)[0]
            if ln > StructSpec.ANY_STR_INLINE_MAX:
                ref = u32(mv, any_off + 12)[0]
                base = ref * 8
                padded = (ln + 7) & ~7
                if ref == 0 or base < hdr_size or base > img_len or padded > img_len - base:
                    raise ValueError("ERR_OUT_OF_BOUNDS")
                if kind == SlotKind.STR:
                    try:
                        if raw_buf is not None:
                            raw_buf[base : base + ln].decode("utf-8")
                        else:
                            bytes(mv[base : base + ln]).decode("utf-8")
                    except UnicodeDecodeError as exc:
                        raise ValueError("ERR_INVALID_UTF8") from exc
            elif kind == SlotKind.STR and ln > 0:
                try:
                    if raw_buf is not None:
                        raw_buf[any_off + 8 : any_off + 8 + ln].decode("utf-8")
                    else:
                        bytes(mv[any_off + 8 : any_off + 8 + ln]).decode("utf-8")
                except UnicodeDecodeError as exc:
                    raise ValueError("ERR_INVALID_UTF8") from exc

    _verify_any(StructSpec.HDR_OFF_ROOT_ANY, 0)


class BlockBuilder:
    def __init__(self, features: int = StructSpec.FEAT_CANONICAL_DIGEST, initial_capacity: int = 256) -> None:
        self.features = features
        self.buf = bytearray(max(initial_capacity, StructSpec.HDR_SIZE))
        self.cursor = StructSpec.HDR_SIZE
        self.shapes: List[ShapeDef] = []
        self._shapes_written = False
        self._intern: Dict[bytes, int] = {}
        self.buf[0:8] = StructSpec.MAGIC
        struct.pack_into("<HHI", self.buf, 8, StructSpec.MAJOR_VERSION, StructSpec.MINOR_VERSION, features)

    def _ensure(self, needed: int) -> None:
        if needed <= len(self.buf):
            return
        cap = len(self.buf)
        while cap < needed:
            cap *= 2
        self.buf.extend(b"\x00" * (cap - len(self.buf)))

    def alloc_heap(self, size: int, align: int = 8) -> int:
        eff_align = max(8, align)
        pos = align_up(self.cursor, eff_align)
        end = pos + size
        self._ensure(end)
        self.buf[self.cursor : end] = b"\x00" * (end - self.cursor)
        self.cursor = end
        return pos

    def alloc_array(self, length: int, elem_size: int, elem_align: int, capacity: Optional[int] = None) -> Tuple[int, int]:
        cap = length if capacity is None else max(length, capacity)
        ea = max(8, elem_align)
        elem0 = align_up(self.cursor + StructSpec.ARR_SIZE, ea)
        hdr = elem0 - StructSpec.ARR_SIZE
        end = align_up(elem0 + cap * elem_size, 8)
        self._ensure(end)
        self.buf[self.cursor : end] = b"\x00" * (end - self.cursor)
        struct.pack_into("<II", self.buf, hdr, length, cap)
        self.cursor = end
        return elem0, elem0 >> 3

    def write_raw_bytes_heap(self, raw: bytes) -> int:
        if (self.features & StructSpec.FEAT_STRING_INTERN_POOL) != 0:
            cached = self._intern.get(raw)
            if cached is not None:
                return cached
        pos = self.alloc_heap(max(1, len(raw)), 8)
        if raw:
            self.buf[pos : pos + len(raw)] = raw
        ref = pos >> 3
        if (self.features & StructSpec.FEAT_STRING_INTERN_POOL) != 0:
            self._intern[raw] = ref
        return ref

    def write_str16(self, slot_off: int, s: str) -> None:
        raw = s.encode("utf-8")
        ln = len(raw)
        self._ensure(slot_off + 16)
        self.buf[slot_off : slot_off + 16] = b"\x00" * 16
        struct.pack_into("<I", self.buf, slot_off, ln)
        if ln <= StructSpec.STR_INLINE_MAX:
            if ln > 0:
                self.buf[slot_off + 4 : slot_off + 4 + ln] = raw
        else:
            self.buf[slot_off + 4 : slot_off + 12] = raw[:8]
            ref = self.write_raw_bytes_heap(raw)
            struct.pack_into("<I", self.buf, slot_off + 12, ref)

    def write_bytes16(self, slot_off: int, raw: bytes) -> None:
        ln = len(raw)
        self._ensure(slot_off + 16)
        self.buf[slot_off : slot_off + 16] = b"\x00" * 16
        struct.pack_into("<I", self.buf, slot_off, ln)
        if ln <= StructSpec.STR_INLINE_MAX:
            if ln > 0:
                self.buf[slot_off + 4 : slot_off + 4 + ln] = raw
        else:
            self.buf[slot_off + 4 : slot_off + 12] = raw[:8]
            ref = self.write_raw_bytes_heap(raw)
            struct.pack_into("<I", self.buf, slot_off + 12, ref)

    def set_presence(self, row_off: int, pres_off: int, bit0: int) -> None:
        self.buf[row_off + pres_off + (bit0 >> 3)] |= 1 << (bit0 & 7)

    def add_shape(self, shape: ShapeDef) -> int:
        self.shapes.append(shape)
        return len(self.shapes)

    def set_root_ref(self, shape_id: int, row_ref: int) -> None:
        r = StructSpec.HDR_OFF_ROOT_ANY
        self.buf[r : r + 16] = b"\x00" * 16
        self.buf[r] = SlotKind.REF
        struct.pack_into("<H", self.buf, r + 2, shape_id)
        struct.pack_into("<I", self.buf, r + 8, row_ref)

    def set_root_union(self, union_shape_id: int, tag1: int, variant_row_ref: int) -> None:
        r = StructSpec.HDR_OFF_ROOT_ANY
        self.buf[r : r + 16] = b"\x00" * 16
        self.buf[r] = SlotKind.UNION
        struct.pack_into("<H", self.buf, r + 2, union_shape_id)
        struct.pack_into("<II", self.buf, r + 8, tag1, variant_row_ref)

    def set_root_array(self, elem_kind: int, shape_id: int, array_ref: int) -> None:
        r = StructSpec.HDR_OFF_ROOT_ANY
        self.buf[r : r + 16] = b"\x00" * 16
        self.buf[r] = SlotKind.ARRAY
        self.buf[r + 1] = elem_kind
        struct.pack_into("<H", self.buf, r + 2, shape_id)
        struct.pack_into("<I", self.buf, r + 8, array_ref)

    def write_embedded_block(self, dst_any_off: int, src_bytes: bytes) -> None:
        src_shapes = parse_shapes(src_bytes)
        sid_map: Dict[int, int] = {}
        # Reserve copies of all shapes from embedded block
        for i, s in enumerate(src_shapes):
            copy_s = ShapeDef(
                name=s.name,
                fields=[FieldDef(f.name, f.kind, f.elem_kind, f.offset, f.aux, f.presence) for f in s.fields],
                row_size=s.row_size,
                alignment=s.alignment,
                flags=s.flags,
                optional_count=s.optional_count,
                presence_offset=s.presence_offset,
                fingerprint=s.fingerprint,
            )
            sid_map[i + 1] = self.add_shape(copy_s)
        # Remap aux references
        for old_sid, new_sid in sid_map.items():
            ns = self.shapes[new_sid - 1]
            for f in ns.fields:
                if f.kind in (SlotKind.STRUCT, SlotKind.UNION, SlotKind.REF):
                    f.aux = sid_map[f.aux]
                elif f.kind in (SlotKind.ARRAY, SlotKind.MAP) and f.elem_kind in (SlotKind.STRUCT, SlotKind.UNION, SlotKind.REF):
                    f.aux = sid_map[f.aux]
        self._copy_any(src_bytes, StructSpec.HDR_OFF_ROOT_ANY, src_shapes, sid_map, dst_any_off)

    def _copy_any(self, src: bytes, src_any_off: int, src_shapes: List[ShapeDef], sid_map: Dict[int, int], dst_any_off: int) -> None:
        k = src[src_any_off]
        ek = src[src_any_off + 1]
        src_sid = struct.unpack_from("<H", src, src_any_off + 2)[0]
        self._ensure(dst_any_off + 16)
        self.buf[dst_any_off : dst_any_off + 16] = b"\x00" * 16
        if k == SlotKind.NONE or is_scalar_kind(k):
            self.buf[dst_any_off : dst_any_off + 16] = src[src_any_off : src_any_off + 16]
            return
        if k in (SlotKind.STR, SlotKind.BYTES):
            ln = struct.unpack_from("<I", src, src_any_off + 4)[0]
            self.buf[dst_any_off] = k
            struct.pack_into("<I", self.buf, dst_any_off + 4, ln)
            if ln <= StructSpec.ANY_STR_INLINE_MAX:
                self.buf[dst_any_off + 8 : dst_any_off + 8 + ln] = src[src_any_off + 8 : src_any_off + 8 + ln]
            else:
                sref = struct.unpack_from("<I", src, src_any_off + 12)[0]
                raw = src[sref * 8 : sref * 8 + ln]
                dref = self.write_raw_bytes_heap(raw)
                self.buf[dst_any_off + 8 : dst_any_off + 12] = raw[:4]
                struct.pack_into("<I", self.buf, dst_any_off + 12, dref)
            return
        if k in (SlotKind.REF, SlotKind.STRUCT):
            dsid = sid_map[src_sid]
            srow = struct.unpack_from("<I", src, src_any_off + 8)[0] * 8
            sdef = src_shapes[src_sid - 1]
            drow = self.alloc_heap(sdef.row_size, sdef.alignment)
            self._copy_row(src, srow, src_sid, src_shapes, sid_map, drow)
            self.buf[dst_any_off] = SlotKind.REF
            struct.pack_into("<H", self.buf, dst_any_off + 2, dsid)
            struct.pack_into("<I", self.buf, dst_any_off + 8, drow >> 3)
            return
        if k == SlotKind.UNION:
            dsid = sid_map[src_sid]
            tag = struct.unpack_from("<I", src, src_any_off + 8)[0]
            srow = struct.unpack_from("<I", src, src_any_off + 12)[0] * 8
            svar_sid = src_shapes[src_sid - 1].fields[tag - 1].aux
            vs = src_shapes[svar_sid - 1]
            drow = self.alloc_heap(vs.row_size, vs.alignment)
            self._copy_row(src, srow, svar_sid, src_shapes, sid_map, drow)
            self.buf[dst_any_off] = SlotKind.UNION
            struct.pack_into("<H", self.buf, dst_any_off + 2, dsid)
            struct.pack_into("<II", self.buf, dst_any_off + 8, tag, drow >> 3)
            return
        if k in (SlotKind.ARRAY, SlotKind.MAP):
            dsid = sid_map.get(src_sid, 0)
            sref = struct.unpack_from("<I", src, src_any_off + 8)[0] * 8
            dref = (
                self._copy_array(src, sref, ek, src_sid, src_shapes, sid_map)
                if k == SlotKind.ARRAY
                else self._copy_map(src, sref, ek, src_sid, src_shapes, sid_map)
            )
            self.buf[dst_any_off] = k
            self.buf[dst_any_off + 1] = ek
            struct.pack_into("<H", self.buf, dst_any_off + 2, dsid)
            struct.pack_into("<I", self.buf, dst_any_off + 8, dref)

    def _copy_row(self, src: bytes, srow: int, src_sid: int, src_shapes: List[ShapeDef], sid_map: Dict[int, int], drow: int) -> None:
        s = src_shapes[src_sid - 1]
        if s.optional_count > 0:
            pb = (s.optional_count + 7) // 8
            self.buf[drow + s.presence_offset : drow + s.presence_offset + pb] = src[
                srow + s.presence_offset : srow + s.presence_offset + pb
            ]
        for f in s.fields:
            opt1 = f.presence & 0x7FFF
            if opt1 > 0 and not is_field_present(src, srow, s.presence_offset, opt1 - 1):
                continue
            self._copy_slot(src, srow + f.offset, f.kind, f.elem_kind, f.aux, src_shapes, sid_map, drow + f.offset)

    def _copy_slot(
        self, src: bytes, soff: int, kind: int, ek: int, src_aux: int, src_shapes: List[ShapeDef], sid_map: Dict[int, int], doff: int
    ) -> None:
        if is_scalar_kind(kind):
            sz, _ = slot_size_align(kind, 0, 0, src_shapes)
            self.buf[doff : doff + sz] = src[soff : soff + sz]
        elif kind == SlotKind.FIXED_ARRAY:
            sz, _ = slot_size_align(kind, ek, src_aux, src_shapes)
            self.buf[doff : doff + sz] = src[soff : soff + sz]
        elif kind == SlotKind.STR:
            self.write_str16(doff, read_str16(src, soff))
        elif kind == SlotKind.BYTES:
            self.write_bytes16(doff, read_bytes16(src, soff))
        elif kind == SlotKind.STRUCT:
            self._copy_row(src, soff, src_aux, src_shapes, sid_map, doff)
        elif kind == SlotKind.REF:
            sref = struct.unpack_from("<I", src, soff)[0]
            if sref != 0:
                s = src_shapes[src_aux - 1]
                drow = self.alloc_heap(s.row_size, s.alignment)
                self._copy_row(src, sref * 8, src_aux, src_shapes, sid_map, drow)
                struct.pack_into("<I", self.buf, doff, drow >> 3)
        elif kind == SlotKind.UNION:
            tag, sref = struct.unpack_from("<II", src, soff)
            if tag > 0 and sref != 0:
                svar_sid = src_shapes[src_aux - 1].fields[tag - 1].aux
                vs = src_shapes[svar_sid - 1]
                drow = self.alloc_heap(vs.row_size, vs.alignment)
                self._copy_row(src, sref * 8, svar_sid, src_shapes, sid_map, drow)
                struct.pack_into("<II", self.buf, doff, tag, drow >> 3)
        elif kind == SlotKind.ARRAY:
            sref = struct.unpack_from("<I", src, soff)[0]
            if sref != 0:
                dref = self._copy_array(src, sref * 8, ek, src_aux, src_shapes, sid_map)
                struct.pack_into("<I", self.buf, doff, dref)
        elif kind == SlotKind.MAP:
            sref = struct.unpack_from("<I", src, soff)[0]
            if sref != 0:
                dref = self._copy_map(src, sref * 8, ek, src_aux, src_shapes, sid_map)
                struct.pack_into("<I", self.buf, doff, dref)
        elif kind == SlotKind.ANY:
            self._copy_any(src, soff, src_shapes, sid_map, doff)

    def _copy_array(self, src: bytes, selem0: int, ek: int, src_sid: int, src_shapes: List[ShapeDef], sid_map: Dict[int, int]) -> int:
        ln = struct.unpack_from("<I", src, selem0 - StructSpec.ARR_SIZE)[0]
        esz, eal = slot_size_align(ek, 0, src_sid, src_shapes)
        delem0, dref = self.alloc_array(ln, esz, eal, ln)
        for i in range(ln):
            self._copy_slot(src, selem0 + i * esz, ek, 0, src_sid, src_shapes, sid_map, delem0 + i * esz)
        return dref

    def _copy_map(self, src: bytes, selem0: int, vk: int, src_sid: int, src_shapes: List[ShapeDef], sid_map: Dict[int, int]) -> int:
        ln = struct.unpack_from("<I", src, selem0 - StructSpec.ARR_SIZE)[0]
        voff, esz, eal = map_entry_layout(vk, src_sid, src_shapes)
        delem0, dref = self.alloc_array(ln, esz, eal, ln)
        for i in range(ln):
            soff = selem0 + i * esz
            doff = delem0 + i * esz
            self.write_str16(doff, read_str16(src, soff))
            self._copy_slot(src, soff + voff, vk, 0, src_sid, src_shapes, sid_map, doff + voff)
        return dref

    def write_shape_table(self) -> None:
        if self._shapes_written:
            return
        self._shapes_written = True
        for i, s in enumerate(self.shapes):
            if s.fingerprint == 0:
                s.fingerprint = compute_shape_fingerprint(i + 1, self.shapes)

        name_refs: List[int] = []
        field_refs: List[int] = []
        for s in self.shapes:
            nb = s.name.encode("utf-8")
            name_refs.append(self.write_raw_bytes_heap(nb) if nb else 0)
            if s.fields:
                fn_refs = [self.write_raw_bytes_heap(f.name.encode("utf-8")) for f in s.fields]
                foff = self.alloc_heap(len(s.fields) * StructSpec.FIELD_SIZE, 8)
                for idx, f in enumerate(s.fields):
                    fn_len = len(f.name.encode("utf-8"))
                    struct.pack_into(
                        "<IHBBIHH",
                        self.buf,
                        foff + idx * StructSpec.FIELD_SIZE,
                        fn_refs[idx],
                        fn_len,
                        f.kind,
                        f.elem_kind,
                        f.offset,
                        f.aux,
                        f.presence,
                    )
                field_refs.append(foff >> 3)
            else:
                field_refs.append(0)

        table_off = self.alloc_heap(len(self.shapes) * StructSpec.SHAPE_SIZE, 8) if self.shapes else 0
        for i, s in enumerate(self.shapes):
            apow = 0
            a = s.alignment
            while a > 1:
                a >>= 1
                apow += 1
            nb = s.name.encode("utf-8")
            struct.pack_into(
                "<QIHHIIIHBB",
                self.buf,
                table_off + i * StructSpec.SHAPE_SIZE,
                s.fingerprint,
                s.row_size,
                len(s.fields),
                s.optional_count,
                s.presence_offset,
                field_refs[i],
                name_refs[i],
                len(nb),
                apow,
                s.flags,
            )

        struct.pack_into("<II", self.buf, StructSpec.HDR_OFF_SHAPE_COUNT, len(self.shapes), table_off >> 3 if self.shapes else 0)

    def finish(self) -> bytes:
        if not self._shapes_written:
            self.write_shape_table()
        final_len = align_up(self.cursor, 8)
        self._ensure(final_len)
        if final_len > self.cursor:
            self.buf[self.cursor : final_len] = b"\x00" * (final_len - self.cursor)
            self.cursor = final_len
        struct.pack_into("<Q", self.buf, StructSpec.HDR_OFF_IMAGE_LEN, final_len)
        if (self.features & StructSpec.FEAT_CANONICAL_DIGEST) != 0:
            d128 = block_digest128(self.buf, final_len)
            self.buf[StructSpec.HDR_OFF_DIGEST : StructSpec.HDR_OFF_DIGEST + 16] = d128
        else:
            self.buf[StructSpec.HDR_OFF_DIGEST : StructSpec.HDR_OFF_DIGEST + 16] = b"\x00" * 16
        return bytes(self.buf[:final_len])


# ---- Schema-less zero-copy reader (memoryview) ----


class StructValue:
    def __init__(self, mv: memoryview, shapes: List[ShapeDef], kind: int, off: int, elem_kind: int = 0, aux: int = 0) -> None:
        self._mv = mv
        self._shapes = shapes
        self.kind = kind
        self._off = off
        self._elem_kind = elem_kind
        self._aux = aux

    @property
    def is_null(self) -> bool:
        return self.kind == SlotKind.NONE

    @property
    def shape_name(self) -> Optional[str]:
        if self.kind in (SlotKind.STRUCT, SlotKind.REF, SlotKind.UNION) and 1 <= self._aux <= len(self._shapes):
            return self._shapes[self._aux - 1].name
        return None

    def as_bool(self) -> bool:
        return self._mv[self._off] != 0

    def as_int(self) -> int:
        fmt = {
            SlotKind.I8: "<b", SlotKind.U8: "<B",
            SlotKind.I16: "<h", SlotKind.U16: "<H",
            SlotKind.I32: "<i", SlotKind.U32: "<I",
            SlotKind.I64: "<q", SlotKind.U64: "<Q",
        }.get(self.kind)
        if fmt is None:
            raise TypeError(f"Slot kind {self.kind} is not integer")
        return struct.unpack_from(fmt, self._mv, self._off)[0]

    def as_float(self) -> float:
        if self.kind == SlotKind.F32:
            return struct.unpack_from("<f", self._mv, self._off)[0]
        if self.kind == SlotKind.F64:
            return struct.unpack_from("<d", self._mv, self._off)[0]
        return float(self.as_int())

    def as_str(self) -> str:
        return read_str16(self._mv, self._off)

    def as_bytes(self) -> bytes:
        return read_bytes16(self._mv, self._off)

    def _row_offset(self) -> Tuple[int, ShapeDef]:
        if self.kind == SlotKind.STRUCT:
            return self._off, self._shapes[self._aux - 1]
        if self.kind == SlotKind.REF:
            ref = struct.unpack_from("<I", self._mv, self._off)[0]
            return ref * 8, self._shapes[self._aux - 1]
        raise TypeError(f"Value of kind {self.kind} is not a struct row")

    def has(self, name: str) -> bool:
        row_off, s = self._row_offset()
        for f in s.fields:
            if f.name == name:
                opt1 = f.presence & 0x7FFF
                return opt1 == 0 or is_field_present(self._mv, row_off, s.presence_offset, opt1 - 1)
        return False

    def __getitem__(self, key: Union[str, int]) -> "StructValue":
        if isinstance(key, str):
            row_off, s = self._row_offset()
            for f in s.fields:
                if f.name == key:
                    opt1 = f.presence & 0x7FFF
                    if opt1 > 0 and not is_field_present(self._mv, row_off, s.presence_offset, opt1 - 1):
                        return StructValue(self._mv, self._shapes, SlotKind.NONE, 0)
                    return self._wrap_slot(row_off + f.offset, f.kind, f.elem_kind, f.aux)
            return StructValue(self._mv, self._shapes, SlotKind.NONE, 0)
        if self.kind == SlotKind.ARRAY:
            elem0 = self._off
            esz, _ = slot_size_align(self._elem_kind, 0, self._aux, self._shapes)
            return self._wrap_slot(elem0 + key * esz, self._elem_kind, 0, self._aux)
        raise TypeError("Index access only valid on struct or array")

    def __len__(self) -> int:
        if self.kind in (SlotKind.ARRAY, SlotKind.MAP):
            return struct.unpack_from("<I", self._mv, self._off - StructSpec.ARR_SIZE)[0]
        if self.kind in (SlotKind.STRUCT, SlotKind.REF):
            _, s = self._row_offset()
            return len(s.fields)
        return 0

    def _wrap_slot(self, off: int, kind: int, ek: int, aux: int) -> "StructValue":
        if kind == SlotKind.REF:
            ref = struct.unpack_from("<I", self._mv, off)[0]
            if ref == 0:
                return StructValue(self._mv, self._shapes, SlotKind.NONE, 0)
            return StructValue(self._mv, self._shapes, SlotKind.STRUCT, ref * 8, 0, aux)
        if kind == SlotKind.ARRAY:
            ref = struct.unpack_from("<I", self._mv, off)[0]
            if ref == 0:
                return StructValue(self._mv, self._shapes, SlotKind.NONE, 0)
            return StructValue(self._mv, self._shapes, SlotKind.ARRAY, ref * 8, ek, aux)
        if kind == SlotKind.MAP:
            ref = struct.unpack_from("<I", self._mv, off)[0]
            if ref == 0:
                return StructValue(self._mv, self._shapes, SlotKind.NONE, 0)
            return StructValue(self._mv, self._shapes, SlotKind.MAP, ref * 8, ek, aux)
        if kind == SlotKind.ANY:
            ak = self._mv[off]
            aek = self._mv[off + 1]
            asid = struct.unpack_from("<H", self._mv, off + 2)[0]
            if ak in (SlotKind.REF, SlotKind.STRUCT):
                ref = struct.unpack_from("<I", self._mv, off + 8)[0]
                return StructValue(self._mv, self._shapes, SlotKind.STRUCT, ref * 8, 0, asid)
            if ak == SlotKind.UNION:
                tag, ref = struct.unpack_from("<II", self._mv, off + 8)
                vsid = self._shapes[asid - 1].fields[tag - 1].aux
                return StructValue(self._mv, self._shapes, SlotKind.STRUCT, ref * 8, 0, vsid)
            return StructValue(self._mv, self._shapes, ak, off + 8, aek, asid)
        if kind == SlotKind.UNION:
            tag, ref = struct.unpack_from("<II", self._mv, off)
            if tag == 0 or ref == 0:
                return StructValue(self._mv, self._shapes, SlotKind.NONE, 0)
            vsid = self._shapes[aux - 1].fields[tag - 1].aux
            return StructValue(self._mv, self._shapes, SlotKind.STRUCT, ref * 8, 0, vsid)
        return StructValue(self._mv, self._shapes, kind, off, ek, aux)

    def to_python(self) -> Any:
        if self.kind == SlotKind.NONE:
            return None
        if self.kind == SlotKind.BOOL:
            return self.as_bool()
        if self.kind in (SlotKind.F32, SlotKind.F64):
            return self.as_float()
        if is_scalar_kind(self.kind):
            return self.as_int()
        if self.kind == SlotKind.STR:
            return self.as_str()
        if self.kind == SlotKind.BYTES:
            return self.as_bytes()
        if self.kind in (SlotKind.STRUCT, SlotKind.REF):
            row_off, s = self._row_offset()
            res: Dict[str, Any] = {}
            for f in s.fields:
                opt1 = f.presence & 0x7FFF
                if opt1 > 0 and not is_field_present(self._mv, row_off, s.presence_offset, opt1 - 1):
                    continue
                res[f.name] = self._wrap_slot(row_off + f.offset, f.kind, f.elem_kind, f.aux).to_python()
            return res
        if self.kind == SlotKind.ARRAY:
            return [self[i].to_python() for i in range(len(self))]
        if self.kind == SlotKind.MAP:
            ln = len(self)
            voff, esz, _ = map_entry_layout(self._elem_kind, self._aux, self._shapes)
            out: Dict[str, Any] = {}
            for i in range(ln):
                eoff = self._off + i * esz
                k = read_str16(self._mv, eoff)
                out[k] = self._wrap_slot(eoff + voff, self._elem_kind, 0, self._aux).to_python()
            return out
        return None


class StructBlock:
    def __init__(self, raw: bytes, verify: bool = True) -> None:
        if verify:
            verify_block(raw)
        self._raw = raw
        self._mv = memoryview(raw)
        self.shapes = parse_shapes(self._mv)

    @property
    def raw_bytes(self) -> bytes:
        return self._raw

    @property
    def root(self) -> StructValue:
        r = StructSpec.HDR_OFF_ROOT_ANY
        k = self._mv[r]
        ek = self._mv[r + 1]
        sid = struct.unpack_from("<H", self._mv, r + 2)[0]
        if k in (SlotKind.REF, SlotKind.STRUCT):
            ref = struct.unpack_from("<I", self._mv, r + 8)[0]
            return StructValue(self._mv, self.shapes, SlotKind.STRUCT, ref * 8, 0, sid)
        if k == SlotKind.UNION:
            tag, ref = struct.unpack_from("<II", self._mv, r + 8)
            vsid = self.shapes[sid - 1].fields[tag - 1].aux
            return StructValue(self._mv, self.shapes, SlotKind.STRUCT, ref * 8, 0, vsid)
        if k == SlotKind.ARRAY:
            ref = struct.unpack_from("<I", self._mv, r + 8)[0]
            return StructValue(self._mv, self.shapes, SlotKind.ARRAY, ref * 8, ek, sid)
        return StructValue(self._mv, self.shapes, k, r + 8, ek, sid)

    def __getitem__(self, key: Union[str, int]) -> StructValue:
        return self.root[key]

    def has(self, name: str) -> bool:
        return self.root.has(name)

    def to_python(self) -> Any:
        return self.root.to_python()


# ---- RsDelta: Word-level in-place binary state diffing & patching (RSDLTA01) ----


@dataclass
class DeltaPatchEntry:
    offset_8b: int
    data: bytes


class RsDelta:
    def __init__(self, base_digest: bytes, new_digest: bytes, patches: List[DeltaPatchEntry]) -> None:
        self.base_digest = base_digest
        self.new_digest = new_digest
        self.patches = patches

    @staticmethod
    def diff(old_img: bytes, new_img: bytes) -> Optional["RsDelta"]:
        n = len(old_img)
        if n != len(new_img) or n < StructSpec.HDR_SIZE or (n & 7) != 0:
            return None
        if old_img[: StructSpec.HDR_OFF_DIGEST] != new_img[: StructSpec.HDR_OFF_DIGEST]:
            return None
        patches: List[DeltaPatchEntry] = []
        pos = StructSpec.HDR_SIZE
        total = 44
        while pos < n:
            if old_img[pos : pos + 8] == new_img[pos : pos + 8]:
                pos += 8
                continue
            start = pos
            while pos < n and (pos - start) < 65520 and old_img[pos : pos + 8] != new_img[pos : pos + 8]:
                pos += 8
            chunk = new_img[start:pos]
            total += 6 + len(chunk)
            if total >= n:
                return None
            patches.append(DeltaPatchEntry(start >> 3, chunk))
        return RsDelta(block_digest128(old_img), block_digest128(new_img), patches)

    def encode(self) -> bytes:
        out = bytearray()
        out.extend(StructSpec.DELTA_MAGIC)
        out.extend(self.base_digest)
        out.extend(self.new_digest)
        out.extend(struct.pack("<I", len(self.patches)))
        for p in self.patches:
            out.extend(struct.pack("<IH", p.offset_8b, len(p.data)))
            out.extend(p.data)
        return bytes(out)

    @staticmethod
    def decode(data: bytes) -> "RsDelta":
        if len(data) < 44 or data[:8] != StructSpec.DELTA_MAGIC:
            raise ValueError("ERR_INVALID_DELTA")
        base_d = data[8:24]
        new_d = data[24:40]
        cnt = struct.unpack_from("<I", data, 40)[0]
        if cnt > (len(data) - 44) // 6:
            raise ValueError("ERR_INVALID_DELTA")
        pos = 44
        patches: List[DeltaPatchEntry] = []
        for _ in range(cnt):
            if pos + 6 > len(data):
                raise ValueError("ERR_INVALID_DELTA")
            off8, plen = struct.unpack_from("<IH", data, pos)
            pos += 6
            if pos + plen > len(data):
                raise ValueError("ERR_INVALID_DELTA")
            patches.append(DeltaPatchEntry(off8, data[pos : pos + plen]))
            pos += plen
        if pos != len(data):
            raise ValueError("ERR_INVALID_DELTA")
        return RsDelta(base_d, new_d, patches)

    def apply_in_place(self, image: bytearray) -> None:
        if block_digest128(image) != self.base_digest:
            raise ValueError("ERR_DIGEST_MISMATCH (base)")
        for p in self.patches:
            off = p.offset_8b * 8
            if off < StructSpec.HDR_SIZE or off + len(p.data) > len(image):
                raise ValueError("ERR_INVALID_DELTA")
            image[off : off + len(p.data)] = p.data
        after = block_digest128(image)
        if after != self.new_digest:
            raise ValueError("ERR_DIGEST_MISMATCH (after)")
        features = struct.unpack_from("<I", image, StructSpec.HDR_OFF_FEATURES)[0]
        if (features & StructSpec.FEAT_CANONICAL_DIGEST) != 0:
            image[StructSpec.HDR_OFF_DIGEST : StructSpec.HDR_OFF_DIGEST + 16] = after
