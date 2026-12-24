"""Zero-annotation dataclass/typing codec compiler for Reaktor Struct Rev 4.1."""

from __future__ import annotations

import dataclasses
from dataclasses import dataclass, field
import struct
import sys
from typing import (
    Any,
    Dict,
    Generic,
    List,
    NewType,
    Optional,
    Sequence,
    Tuple,
    Type,
    TypeVar,
    Union,
    get_args,
    get_origin,
    get_type_hints,
)

from .wire import (
    BlockBuilder,
    FieldDef,
    ShapeDef,
    SlotKind,
    StructBlock,
    StructSpec,
    StructValue,
    compute_shape_fingerprint,
    finalize_layout,
    is_field_present,
    is_scalar_kind,
    map_entry_layout,
    parse_shapes,
    read_bytes16,
    read_str16,
    slot_size_align,
    verify_block,
)

# Explicit width-pinned scalar type markers matching Kotlin / C++26 / TypeScript bit-for-bit
I8 = NewType("I8", int)
U8 = NewType("U8", int)
I16 = NewType("I16", int)
U16 = NewType("U16", int)
I32 = NewType("I32", int)
U32 = NewType("U32", int)
I64 = NewType("I64", int)
U64 = NewType("U64", int)
F32 = NewType("F32", float)
F64 = NewType("F64", float)
Duration = NewType("Duration", int)  # nanoseconds -> I64

_SCALAR_MAP: Dict[Any, Tuple[int, str]] = {
    bool: (SlotKind.BOOL, "Bool"),
    I8: (SlotKind.I8, "I8"),
    U8: (SlotKind.U8, "U8"),
    I16: (SlotKind.I16, "I16"),
    U16: (SlotKind.U16, "U16"),
    I32: (SlotKind.I32, "I32"),
    U32: (SlotKind.U32, "U32"),
    I64: (SlotKind.I64, "I64"),
    int: (SlotKind.I64, "I64"),
    Duration: (SlotKind.I64, "I64"),
    U64: (SlotKind.U64, "U64"),
    F32: (SlotKind.F32, "F32"),
    F64: (SlotKind.F64, "F64"),
    float: (SlotKind.F64, "F64"),
}

_PACK_FMT: Dict[int, str] = {
    SlotKind.BOOL: "<?",
    SlotKind.I8: "<b",
    SlotKind.U8: "<B",
    SlotKind.I16: "<h",
    SlotKind.U16: "<H",
    SlotKind.I32: "<i",
    SlotKind.U32: "<I",
    SlotKind.I64: "<q",
    SlotKind.U64: "<Q",
    SlotKind.F32: "<f",
    SlotKind.F64: "<d",
}


class Struct:
    """Unified base interface for typed dataclasses AND schema-less dynamic Rev 4.1 Struct blocks."""

    def struct_bytes(self) -> bytes:
        return Struct.encode(self)

    @staticmethod
    def codec(cls_or_type: Any) -> "CompiledCodec":
        return compile_codec(cls_or_type)

    @staticmethod
    def encode(obj: Any) -> bytes:
        if isinstance(obj, StructBlock):
            return obj.raw_bytes
        return compile_codec(type(obj)).encode(obj)

    @staticmethod
    def decode(cls_or_type: Any, data: Union[bytes, bytearray, memoryview]) -> Any:
        return compile_codec(cls_or_type).decode(data)

    @staticmethod
    def fingerprint_of(cls_or_type: Any) -> int:
        return compile_codec(cls_or_type).fingerprint

    @staticmethod
    def open(data: Union[bytes, bytearray, memoryview], verify: bool = True) -> StructBlock:
        return StructBlock(bytes(data), verify=verify)

    @staticmethod
    def build(shape_name: str, **fields: Any) -> StructBlock:
        b = BlockBuilder()

        def emit_shape(name: str, obj: Dict[str, Any]) -> int:
            fdefs: List[FieldDef] = []
            for k, v in obj.items():
                if isinstance(v, bool):
                    fdefs.append(FieldDef(k, SlotKind.BOOL))
                elif isinstance(v, int):
                    fdefs.append(FieldDef(k, SlotKind.I64))
                elif isinstance(v, float):
                    fdefs.append(FieldDef(k, SlotKind.F64))
                elif isinstance(v, str):
                    fdefs.append(FieldDef(k, SlotKind.STR))
                elif isinstance(v, (bytes, bytearray)):
                    fdefs.append(FieldDef(k, SlotKind.BYTES))
                elif isinstance(v, StructBlock):
                    fdefs.append(FieldDef(k, SlotKind.ANY))
                elif isinstance(v, dict):
                    sub_sid = emit_shape(k, v)
                    fdefs.append(FieldDef(k, SlotKind.STRUCT, aux=sub_sid))
            s = ShapeDef(name=name, fields=fdefs)
            finalize_layout(s, b.shapes)
            return b.add_shape(s)

        def write_obj(row_off: int, sid: int, obj: Dict[str, Any]) -> None:
            s = b.shapes[sid - 1]
            for f in s.fields:
                v = obj[f.name]
                off = row_off + f.offset
                if f.kind in _PACK_FMT:
                    struct.pack_into(_PACK_FMT[f.kind], b.buf, off, v)
                elif f.kind == SlotKind.STR:
                    b.write_str16(off, v)
                elif f.kind == SlotKind.BYTES:
                    b.write_bytes16(off, bytes(v))
                elif f.kind == SlotKind.ANY:
                    b.write_embedded_block(off, v.raw_bytes)
                elif f.kind == SlotKind.STRUCT:
                    write_obj(off, f.aux, v)

        root_sid = emit_shape(shape_name, fields)
        rs = b.shapes[root_sid - 1]
        row_off = b.alloc_heap(rs.row_size, rs.alignment)
        b.set_root_ref(root_sid, row_off >> 3)
        write_obj(row_off, root_sid, fields)
        return StructBlock(b.finish(), verify=False)


def _is_optional(tp: Any) -> Tuple[bool, Any]:
    origin = get_origin(tp)
    if origin is Union:
        args = [a for a in get_args(tp) if a is not type(None)]
        if len(args) < len(get_args(tp)):
            if len(args) == 1:
                return True, args[0]
            return True, Union[tuple(args)]  # type: ignore
    return False, tp


def _is_struct_union(tp: Any) -> Optional[List[Any]]:
    origin = get_origin(tp)
    if origin is Union:
        arms = [a for a in get_args(tp) if a is not type(None)]
        if len(arms) >= 2 and all(dataclasses.is_dataclass(get_origin(a) or a) for a in arms):
            return arms
    return None


def _canonical_name(tp: Any) -> str:
    if tp in _SCALAR_MAP:
        return _SCALAR_MAP[tp][1]
    if tp is str:
        return "Str"
    if tp is bytes:
        return "Bytes"
    if tp is Struct or tp is StructBlock:
        return "Struct"
    u_arms = _is_struct_union(tp)
    if u_arms is not None:
        names = sorted((_canonical_name(a) for a in u_arms), key=lambda s: s.encode("utf-8"))
        return "Union<" + "|".join(names) + ">"
    origin = get_origin(tp)
    if origin is not None and dataclasses.is_dataclass(origin):
        args = get_args(tp)
        return origin.__name__ + "_" + "_".join(_canonical_name(a) for a in args)
    if dataclasses.is_dataclass(tp):
        return tp.__name__
    raise TypeError(f"Unsupported Reaktor Struct type: {tp!r}")


def _resolve_hints(tp: Any) -> Tuple[Any, Dict[str, Any]]:
    origin = get_origin(tp)
    raw_cls = origin if (origin is not None and dataclasses.is_dataclass(origin)) else tp
    type_map: Dict[Any, Any] = {}
    if origin is not None:
        params = getattr(origin, "__parameters__", ())
        args = get_args(tp)
        for p, a in zip(params, args):
            type_map[p] = a
    mod = sys.modules.get(raw_cls.__module__)
    ns = dict(vars(mod)) if mod else {}
    ns[raw_cls.__name__] = raw_cls
    raw_hints = get_type_hints(raw_cls, globalns=ns, localns=ns)

    def subst(t: Any) -> Any:
        if t in type_map:
            return type_map[t]
        o = get_origin(t)
        if o is not None:
            new_args = tuple(subst(a) for a in get_args(t))
            if o is Union:
                return Union[new_args]  # type: ignore
            if o is list:
                return List[new_args[0]]  # type: ignore
            if o is dict:
                return Dict[new_args[0], new_args[1]]  # type: ignore
            return o[new_args]
        return t

    return raw_cls, {k: subst(v) for k, v in raw_hints.items()}


@dataclass
class _CompiledField:
    name: str
    optional: bool
    pres_bit1: int
    wire_kind: int
    wire_elem_kind: int
    offset: int
    aux_sid: int
    py_type: Any
    has_default: bool
    default_val: Any
    default_factory: Any
    sub_kind: str  # "scalar", "str", "bytes", "any", "struct", "ref", "union", "array", "map", "generic_map"
    elem_meta: Any = None
    key_meta: Any = None


@dataclass
class _CompiledNode:
    kind: str  # "struct", "union", "map_entry"
    name: str
    shape_id: int
    shape: ShapeDef
    py_cls: Any = None
    fields: List[_CompiledField] = field(default_factory=list)
    variants_sorted: List["_CompiledNode"] = field(default_factory=list)
    key_meta: Any = None
    val_meta: Any = None
    key_offset: int = 0
    val_offset: int = 0


_CODEC_CACHE: Dict[Any, "CompiledCodec"] = {}


def compile_codec(root_tp: Any) -> "CompiledCodec":
    cached = _CODEC_CACHE.get(root_tp)
    if cached is not None:
        return cached

    shapes: List[ShapeDef] = []
    by_key: Dict[str, _CompiledNode] = {}
    visiting: set = set()

    def build_meta(tp: Any, owner_key: str) -> Tuple[str, int, int, int, Any, Any]:
        # Returns (sub_kind, wire_kind, wire_elem_kind, aux_sid, elem_meta, key_meta)
        if tp in _SCALAR_MAP:
            return ("scalar", _SCALAR_MAP[tp][0], 0, 0, None, None)
        if tp is str:
            return ("str", SlotKind.STR, 0, 0, None, None)
        if tp is bytes:
            return ("bytes", SlotKind.BYTES, 0, 0, None, None)
        if tp is Struct or tp is StructBlock:
            return ("any", SlotKind.ANY, 0, 0, None, None)
        origin = get_origin(tp)
        if origin is list or origin is Sequence:
            elem_tp = get_args(tp)[0]
            em = build_meta(elem_tp, owner_key)
            return ("array", SlotKind.ARRAY, em[1], em[3], em, None)
        if origin is dict:
            kt, vt = get_args(tp)
            if kt is str:
                vm = build_meta(vt, owner_key)
                return ("map", SlotKind.MAP, vm[1], vm[3], vm, None)
            entry_node = visit_map_entry(kt, vt)
            return ("generic_map", SlotKind.ARRAY, SlotKind.STRUCT, entry_node.shape_id, entry_node, None)
        u_arms = _is_struct_union(tp)
        if u_arms is not None:
            un = visit_node(tp)
            return ("union", SlotKind.UNION, 0, un.shape_id, un, None)
        raw_cls = origin if (origin is not None and dataclasses.is_dataclass(origin)) else tp
        if dataclasses.is_dataclass(raw_cls):
            cname = _canonical_name(tp)
            if cname in visiting:
                sn = by_key[cname]
                return ("ref", SlotKind.REF, 0, sn.shape_id, sn, None)
            sn = visit_node(tp)
            return ("struct", SlotKind.STRUCT, 0, sn.shape_id, sn, None)
        raise TypeError(f"Unsupported field type in Reaktor Struct: {tp!r}")

    def visit_map_entry(kt: Any, vt: Any) -> _CompiledNode:
        name = f"MapEntry_{_canonical_name(kt)}_{_canonical_name(vt)}"
        if name in by_key:
            return by_key[name]
        s = ShapeDef(name=name)
        shapes.append(s)
        sid = len(shapes)
        node = _CompiledNode(kind="map_entry", name=name, shape_id=sid, shape=s)
        by_key[name] = node
        visiting.add(name)
        km = build_meta(kt, name)
        vm = build_meta(vt, name)
        s.fields = [
            FieldDef("key", km[1], km[2], 0, km[3], 0),
            FieldDef("value", vm[1], vm[2], 0, vm[3], 0),
        ]
        finalize_layout(s, shapes)
        node.key_meta = km
        node.val_meta = vm
        node.key_offset = next(f.offset for f in s.fields if f.name == "key")
        node.val_offset = next(f.offset for f in s.fields if f.name == "value")
        visiting.remove(name)
        return node

    def visit_node(tp: Any) -> _CompiledNode:
        key = _canonical_name(tp)
        if key in by_key:
            return by_key[key]

        u_arms = _is_struct_union(tp)
        if u_arms is not None:
            s = ShapeDef(name=key, flags=StructSpec.SFLAG_UNION)
            shapes.append(s)
            sid = len(shapes)
            node = _CompiledNode(kind="union", name=key, shape_id=sid, shape=s)
            by_key[key] = node
            visiting.add(key)
            arm_nodes = sorted((visit_node(a) for a in u_arms), key=lambda n: n.name.encode("utf-8"))
            node.variants_sorted = arm_nodes
            s.fields = [FieldDef(a.name, SlotKind.REF, 0, 0, a.shape_id, 0) for a in arm_nodes]
            finalize_layout(s, shapes)
            visiting.remove(key)
            return node

        raw_cls, hints = _resolve_hints(tp)
        s = ShapeDef(name=key)
        shapes.append(s)
        sid = len(shapes)
        node = _CompiledNode(kind="struct", name=key, shape_id=sid, shape=s, py_cls=raw_cls)
        by_key[key] = node
        visiting.add(key)

        cfields: List[_CompiledField] = []
        wfields: List[FieldDef] = []
        opt_idx = 0
        for df in dataclasses.fields(raw_cls):
            raw_ft = hints[df.name]
            is_opt, inner_ft = _is_optional(raw_ft)
            # Check if nullable self/cycle ref
            sub_kind, wk, wek, aux, em, km = build_meta(inner_ft, key)
            pbit = 0
            if is_opt:
                opt_idx += 1
                pbit = opt_idx
            has_def = df.default is not dataclasses.MISSING
            def_fac = df.default_factory if df.default_factory is not dataclasses.MISSING else None
            cfields.append(
                _CompiledField(
                    name=df.name,
                    optional=is_opt,
                    pres_bit1=pbit,
                    wire_kind=wk,
                    wire_elem_kind=wek,
                    offset=0,
                    aux_sid=aux,
                    py_type=inner_ft,
                    has_default=has_def,
                    default_val=df.default if has_def else None,
                    default_factory=def_fac,
                    sub_kind=sub_kind,
                    elem_meta=em,
                    key_meta=km,
                )
            )
            wfields.append(FieldDef(df.name, wk, wek, 0, aux, pbit))

        s.fields = wfields
        finalize_layout(s, shapes)
        off_by_name = {f.name: f.offset for f in s.fields}
        for cf in cfields:
            cf.offset = off_by_name[cf.name]
        node.fields = cfields
        visiting.remove(key)
        return node

    root_node = visit_node(root_tp)
    for idx, s in enumerate(shapes):
        s.fingerprint = compute_shape_fingerprint(idx + 1, shapes)

    codec = CompiledCodec(root_node, shapes, list(by_key.values()))
    _CODEC_CACHE[root_tp] = codec
    return codec


class CompiledCodec:
    def __init__(self, root: _CompiledNode, shapes: List[ShapeDef], all_nodes: List[_CompiledNode]) -> None:
        self.root = root
        self.shapes = shapes
        self.nodes_by_sid: Dict[int, _CompiledNode] = {n.shape_id: n for n in all_nodes}
        self.fingerprint = root.shape.fingerprint

    def _clone_shapes(self) -> List[ShapeDef]:
        return [
            ShapeDef(
                name=s.name,
                fields=[FieldDef(f.name, f.kind, f.elem_kind, f.offset, f.aux, f.presence) for f in s.fields],
                row_size=s.row_size,
                alignment=s.alignment,
                flags=s.flags,
                optional_count=s.optional_count,
                presence_offset=s.presence_offset,
                fingerprint=s.fingerprint,
            )
            for s in self.shapes
        ]

    def encode(self, value: Any) -> bytes:
        b = BlockBuilder()
        b.shapes = self._clone_shapes()
        if self.root.kind == "union":
            tag, vnode = self._find_variant(self.root, value)
            vrow = b.alloc_heap(vnode.shape.row_size, vnode.shape.alignment)
            b.set_root_union(self.root.shape_id, tag, vrow >> 3)
            self._write_struct(b, vrow, vnode, value)
        else:
            row_off = b.alloc_heap(self.root.shape.row_size, self.root.shape.alignment)
            b.set_root_ref(self.root.shape_id, row_off >> 3)
            self._write_struct(b, row_off, self.root, value)
        return b.finish()

    def _find_variant(self, unode: _CompiledNode, value: Any) -> Tuple[int, _CompiledNode]:
        vcls = type(value)
        for idx, arm in enumerate(unode.variants_sorted):
            if arm.py_cls is vcls:
                return idx + 1, arm
        raise TypeError(f"Value of type {vcls} is not a variant of {unode.name}")

    def _write_struct(self, b: BlockBuilder, row_off: int, node: _CompiledNode, obj: Any) -> None:
        for cf in node.fields:
            val = getattr(obj, cf.name)
            if cf.optional:
                if val is None:
                    continue
                b.set_presence(row_off, node.shape.presence_offset, cf.pres_bit1 - 1)
            self._write_slot(b, row_off + cf.offset, cf.sub_kind, cf.wire_kind, cf.aux_sid, cf.elem_meta, val)

    def _write_slot(self, b: BlockBuilder, off: int, sub_kind: str, wk: int, aux_sid: int, elem_meta: Any, val: Any) -> None:
        if sub_kind == "scalar":
            struct.pack_into(_PACK_FMT[wk], b.buf, off, val)
        elif sub_kind == "str":
            b.write_str16(off, val)
        elif sub_kind == "bytes":
            b.write_bytes16(off, val)
        elif sub_kind == "any":
            raw = val.raw_bytes if isinstance(val, StructBlock) else Struct.encode(val)
            b.write_embedded_block(off, raw)
        elif sub_kind == "struct":
            self._write_struct(b, off, self.nodes_by_sid[aux_sid], val)
        elif sub_kind == "ref":
            if val is not None:
                tn = self.nodes_by_sid[aux_sid]
                trow = b.alloc_heap(tn.shape.row_size, tn.shape.alignment)
                self._write_struct(b, trow, tn, val)
                struct.pack_into("<I", b.buf, off, trow >> 3)
        elif sub_kind == "union":
            un = self.nodes_by_sid[aux_sid]
            tag, vnode = self._find_variant(un, val)
            vrow = b.alloc_heap(vnode.shape.row_size, vnode.shape.alignment)
            self._write_struct(b, vrow, vnode, val)
            struct.pack_into("<II", b.buf, off, tag, vrow >> 3)
        elif sub_kind == "array":
            em = elem_meta
            esz, eal = slot_size_align(em[1], 0, em[3], b.shapes)
            elem0, ref = b.alloc_array(len(val), esz, eal, len(val))
            for i, it in enumerate(val):
                self._write_slot(b, elem0 + i * esz, em[0], em[1], em[3], em[4], it)
            struct.pack_into("<I", b.buf, off, ref)
        elif sub_kind == "map":
            vm = elem_meta
            voff, esz, eal = map_entry_layout(vm[1], vm[3], b.shapes)
            items = sorted(val.items(), key=lambda kv: kv[0].encode("utf-8"))
            elem0, ref = b.alloc_array(len(items), esz, eal, len(items))
            for i, (k, v) in enumerate(items):
                eoff = elem0 + i * esz
                b.write_str16(eoff, k)
                self._write_slot(b, eoff + voff, vm[0], vm[1], vm[3], vm[4], v)
            struct.pack_into("<I", b.buf, off, ref)
        elif sub_kind == "generic_map":
            en: _CompiledNode = elem_meta
            esz, eal = en.shape.row_size, en.shape.alignment
            items = list(val.items())
            elem0, ref = b.alloc_array(len(items), esz, eal, len(items))
            km = en.key_meta
            vm = en.val_meta
            for i, (k, v) in enumerate(items):
                eoff = elem0 + i * esz
                self._write_slot(b, eoff + en.key_offset, km[0], km[1], km[3], km[4], k)
                self._write_slot(b, eoff + en.val_offset, vm[0], vm[1], vm[3], vm[4], v)
            struct.pack_into("<I", b.buf, off, ref)

    def decode(self, data: Union[bytes, bytearray, memoryview]) -> Any:
        verify_block(data)
        mv = memoryview(data)
        in_shapes = parse_shapes(mv)
        r = StructSpec.HDR_OFF_ROOT_ANY
        rk = mv[r]
        rsid = struct.unpack_from("<H", mv, r + 2)[0]
        if self.root.kind == "union":
            tag, ref = struct.unpack_from("<II", mv, r + 8)
            in_union = in_shapes[rsid - 1]
            vname = in_union.fields[tag - 1].name
            in_vsid = in_union.fields[tag - 1].aux
            target_arm = next(a for a in self.root.variants_sorted if a.name == vname)
            return self._read_struct(mv, ref * 8, target_arm, in_shapes, in_vsid)
        ref = struct.unpack_from("<I", mv, r + 8)[0]
        return self._read_struct(mv, ref * 8, self.root, in_shapes, rsid)

    def _read_struct(self, mv: memoryview, row_off: int, node: _CompiledNode, in_shapes: List[ShapeDef], in_sid: int) -> Any:
        in_s = in_shapes[in_sid - 1]
        fast = in_s.fingerprint == node.shape.fingerprint
        kwargs: Dict[str, Any] = {}
        if fast:
            for cf in node.fields:
                if cf.optional and not is_field_present(mv, row_off, node.shape.presence_offset, cf.pres_bit1 - 1):
                    kwargs[cf.name] = None
                    continue
                kwargs[cf.name] = self._read_slot(
                    mv, row_off + cf.offset, cf.sub_kind, cf.wire_kind, cf.aux_sid, cf.elem_meta, in_shapes, cf.wire_kind, cf.aux_sid
                )
        else:
            in_by_name = {f.name: f for f in in_s.fields}
            for cf in node.fields:
                inf = in_by_name.get(cf.name)
                present = False
                if inf is not None:
                    opt1 = inf.presence & 0x7FFF
                    present = opt1 == 0 or is_field_present(mv, row_off, in_s.presence_offset, opt1 - 1)
                if not present:
                    if cf.has_default:
                        kwargs[cf.name] = cf.default_val
                    elif cf.default_factory is not None:
                        kwargs[cf.name] = cf.default_factory()
                    elif cf.optional:
                        kwargs[cf.name] = None
                    else:
                        kwargs[cf.name] = self._zero_value(cf)
                else:
                    assert inf is not None
                    kwargs[cf.name] = self._read_slot(
                        mv, row_off + inf.offset, cf.sub_kind, cf.wire_kind, cf.aux_sid, cf.elem_meta, in_shapes, inf.kind, inf.aux
                    )
        return node.py_cls(**kwargs)

    def _zero_value(self, cf: _CompiledField) -> Any:
        if cf.sub_kind == "scalar":
            return False if cf.wire_kind == SlotKind.BOOL else (0.0 if cf.wire_kind in (SlotKind.F32, SlotKind.F64) else 0)
        if cf.sub_kind == "str":
            return ""
        if cf.sub_kind == "bytes":
            return b""
        if cf.sub_kind == "array":
            return []
        if cf.sub_kind in ("map", "generic_map"):
            return {}
        return None

    def _read_slot(
        self,
        mv: memoryview,
        off: int,
        sub_kind: str,
        target_wk: int,
        aux_sid: int,
        elem_meta: Any,
        in_shapes: List[ShapeDef],
        in_wk: int,
        in_aux: int,
    ) -> Any:
        if sub_kind == "scalar":
            v = struct.unpack_from(_PACK_FMT[in_wk], mv, off)[0]
            if target_wk in (SlotKind.F32, SlotKind.F64):
                return float(v)
            if target_wk == SlotKind.BOOL:
                return bool(v)
            return int(v)
        if sub_kind == "str":
            return read_str16(mv, off)
        if sub_kind == "bytes":
            return read_bytes16(mv, off)
        if sub_kind == "any":
            # Extract embedded ANY slot into a standalone StructBlock
            b = BlockBuilder()
            sid_map: Dict[int, int] = {}
            for i, s in enumerate(in_shapes):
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
                sid_map[i + 1] = b.add_shape(copy_s)
            b._copy_any(bytes(mv), off, in_shapes, sid_map, StructSpec.HDR_OFF_ROOT_ANY)
            return StructBlock(b.finish(), verify=False)
        if sub_kind == "struct":
            return self._read_struct(mv, off, self.nodes_by_sid[aux_sid], in_shapes, in_aux)
        if sub_kind == "ref":
            ref = struct.unpack_from("<I", mv, off)[0]
            if ref == 0:
                return None
            return self._read_struct(mv, ref * 8, self.nodes_by_sid[aux_sid], in_shapes, in_aux)
        if sub_kind == "union":
            tag, ref = struct.unpack_from("<II", mv, off)
            un = self.nodes_by_sid[aux_sid]
            in_un = in_shapes[in_aux - 1]
            vname = in_un.fields[tag - 1].name
            in_vsid = in_un.fields[tag - 1].aux
            target_arm = next(a for a in un.variants_sorted if a.name == vname)
            return self._read_struct(mv, ref * 8, target_arm, in_shapes, in_vsid)
        if sub_kind == "array":
            ref = struct.unpack_from("<I", mv, off)[0]
            if ref == 0:
                return []
            elem0 = ref * 8
            ln = struct.unpack_from("<I", mv, elem0 - StructSpec.ARR_SIZE)[0]
            em = elem_meta
            esz, _ = slot_size_align(em[1], 0, in_aux, in_shapes)
            return [
                self._read_slot(mv, elem0 + i * esz, em[0], em[1], em[3], em[4], in_shapes, em[1], in_aux)
                for i in range(ln)
            ]
        if sub_kind == "map":
            ref = struct.unpack_from("<I", mv, off)[0]
            if ref == 0:
                return {}
            elem0 = ref * 8
            ln = struct.unpack_from("<I", mv, elem0 - StructSpec.ARR_SIZE)[0]
            vm = elem_meta
            voff, esz, _ = map_entry_layout(vm[1], in_aux, in_shapes)
            out: Dict[str, Any] = {}
            for i in range(ln):
                eoff = elem0 + i * esz
                k = read_str16(mv, eoff)
                out[k] = self._read_slot(mv, eoff + voff, vm[0], vm[1], vm[3], vm[4], in_shapes, vm[1], in_aux)
            return out
        if sub_kind == "generic_map":
            ref = struct.unpack_from("<I", mv, off)[0]
            if ref == 0:
                return {}
            elem0 = ref * 8
            ln = struct.unpack_from("<I", mv, elem0 - StructSpec.ARR_SIZE)[0]
            en: _CompiledNode = elem_meta
            in_es = in_shapes[in_aux - 1]
            esz = in_es.row_size
            km = en.key_meta
            vm = en.val_meta
            kf = next(f for f in in_es.fields if f.name == "key")
            vf = next(f for f in in_es.fields if f.name == "value")
            out2: Dict[Any, Any] = {}
            for i in range(ln):
                eoff = elem0 + i * esz
                k = self._read_slot(mv, eoff + kf.offset, km[0], km[1], km[3], km[4], in_shapes, kf.kind, kf.aux)
                v = self._read_slot(mv, eoff + vf.offset, vm[0], vm[1], vm[3], vm[4], in_shapes, vf.kind, vf.aux)
                out2[k] = v
            return out2
        raise TypeError(f"Unhandled sub_kind {sub_kind}")
