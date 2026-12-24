// @reaktor/compiler — TypeScript 7 Native Go Compiler (`tsgo` / `typescript/unstable/sync`) Transformer
// Uses the native Go TypeScript 7 typechecker & AST + native Go `tsc` emitter to compile
// `Struct.codec/encode/decode/encodeList/decodeList` and `Service.client/server` into zero-reflection
// Rev 4.1 RKSTRUCT + RFFI/1 code (closed unions, recursive REF graphs, embedded Struct ANY,
// generics, non-String maps, Duration, and schema evolution).

import { execFileSync } from "node:child_process";
import fs from "node:fs";
import { createRequire } from "node:module";
import os from "node:os";
import path from "node:path";
import {
  API,
  SignatureKind,
  SymbolFlags,
  TypeFlags,
  type Checker,
  type Diagnostic,
  type Project,
  type Symbol as TsSymbol,
  type Type as TsType,
  type TypeReference,
} from "typescript/unstable/sync";
import {
  isCallExpression,
  isIdentifier,
  isImportDeclaration,
  isPropertyAccessExpression,
  skipTrivia,
  type CallExpression,
  type Expression,
  type Node,
  type SourceFile,
} from "typescript/unstable/ast";
import {
  SlotKind,
  StructSpec,
  compareUnsignedUtf8,
  computeShapeFingerprint,
  finalizeLayout,
  slotSizeAlign,
  mapEntryLayout,
  type FieldDef,
  type ShapeDef,
} from "../../struct/src/index.ts";
import { fnv1a32 } from "../../ffi/src/index.ts";

type AnalyzedKind =
  | { tag: "scalar"; kindCode: number; size: number; align: number }
  | { tag: "duration" }
  | { tag: "str" }
  | { tag: "bytes" }
  | { tag: "any" }
  | { tag: "enum"; name: string }
  | { tag: "struct"; key: string; isRef: boolean }
  | { tag: "union"; key: string }
  | { tag: "array"; elem: AnalyzedKind }
  | { tag: "map"; val: AnalyzedKind }
  | { tag: "generic_map"; keyKind: AnalyzedKind; valKind: AnalyzedKind; entryKey: string };

interface AnalyzedField {
  name: string;
  optional: boolean;
  presenceBit1Based: number;
  kind: AnalyzedKind;
  offset: number;
  auxKey?: string;
}

interface AnalyzedNodeBase {
  kind: "struct" | "union" | "map_entry";
  key: string;
  name: string;
  shape: ShapeDef;
  shapeId: number;
  compileIdx: number;
  features: number;
}

interface AnalyzedStruct extends AnalyzedNodeBase {
  kind: "struct";
  fields: AnalyzedField[];
}

interface AnalyzedUnion extends AnalyzedNodeBase {
  kind: "union";
  variantsSorted: AnalyzedStruct[];
}

interface AnalyzedMapEntry extends AnalyzedNodeBase {
  kind: "map_entry";
  keyKind: AnalyzedKind;
  valKind: AnalyzedKind;
  keyOffset: number;
  valOffset: number;
}

type AnalyzedNode = AnalyzedStruct | AnalyzedUnion | AnalyzedMapEntry;

interface TextEdit {
  start: number;
  end: number;
  text: string;
}

export interface ReaktorDiagnostic {
  code: number;
  messageText: string;
  file?: string;
  pos?: number;
  length?: number;
}

export interface ReaktorEmitResult {
  emitSkipped: boolean;
  diagnostics: readonly ReaktorDiagnostic[];
  emittedFiles?: readonly string[];
}

export interface ReaktorCompilerOptions {
  structImportPath?: string;
  staticHermes?: boolean;
  tsconfig?: string;
  skipTypeCheck?: boolean;
}

export interface TransformSourceResult {
  code: string;
  changed: boolean;
}

function wireKindOf(k: AnalyzedKind): number {
  switch (k.tag) {
    case "scalar": return k.kindCode;
    case "duration": return SlotKind.I64;
    case "str": return SlotKind.STR;
    case "bytes": return SlotKind.BYTES;
    case "any": return SlotKind.ANY;
    case "enum": return SlotKind.I32;
    case "struct": return k.isRef ? SlotKind.REF : SlotKind.STRUCT;
    case "union": return SlotKind.UNION;
    case "array": return SlotKind.ARRAY;
    case "map": return SlotKind.MAP;
    case "generic_map": return SlotKind.ARRAY;
  }
}

function wireElemKindOf(k: AnalyzedKind): number {
  if (k.tag === "array") return wireKindOf(k.elem);
  if (k.tag === "map") return wireKindOf(k.val);
  if (k.tag === "generic_map") return SlotKind.STRUCT;
  return SlotKind.NONE;
}

function auxTargetKeyOf(k: AnalyzedKind): string | undefined {
  if (k.tag === "struct") return k.key;
  if (k.tag === "union") return k.key;
  if (k.tag === "array") return auxTargetKeyOf(k.elem);
  if (k.tag === "map") return auxTargetKeyOf(k.val);
  if (k.tag === "generic_map") return k.entryKey;
  return undefined;
}

function requireType(type: TsType | undefined, context: string): TsType {
  if (!type) throw new Error(`@reaktor/compiler: failed to resolve TypeScript type for ${context}`);
  return type;
}

function hasMarkerProperty(checker: Checker, type: TsType, propName: string): boolean {
  if (checker.getPropertyOfType(type, propName) !== undefined) return true;
  if (type.isUnionType()) {
    const nonNull = type.getTypes().filter((t) => !(t.flags & (TypeFlags.Undefined | TypeFlags.Null)));
    return nonNull.length > 0 && nonNull.every((t) => checker.getPropertyOfType(t, propName) !== undefined);
  }
  return false;
}

function isBareStructType(type: TsType): boolean {
  const n = type.getSymbol()?.name;
  return n === "Struct" || n === "StructBlock";
}

function extractBrand(checker: Checker, type: TsType): string | undefined {
  if (type.isIntersectionType()) {
    for (const part of type.getTypes()) {
      const p = checker.getPropertyOfType(part, "__rkind");
      if (p) {
        const pt = checker.getTypeOfSymbol(p);
        const nonUndef = pt ? checker.getNonNullableType(pt) : undefined;
        if (nonUndef?.isStringLiteralType()) return nonUndef.value;
      }
    }
  }
  const p = checker.getPropertyOfType(type, "__rkind");
  if (p) {
    const pt = checker.getTypeOfSymbol(p);
    const nonUndef = pt ? checker.getNonNullableType(pt) : undefined;
    if (nonUndef?.isStringLiteralType()) return nonUndef.value;
  }
  return undefined;
}

function isStructUnion(type: TsType): TsType[] | null {
  if (!type.isUnionType()) return null;
  const arms = type.getTypes().filter((t) => !(t.flags & (TypeFlags.Undefined | TypeFlags.Null)));
  if (arms.length < 2) return null;
  if (arms.every((t) => (t.flags & TypeFlags.BooleanLiteral) !== 0)) return null;
  if (arms.every((t) => (t.flags & (TypeFlags.EnumLiteral | TypeFlags.EnumLike)) !== 0)) return null;
  if (arms.every((t) => (t.flags & TypeFlags.Object) !== 0 && !isBareStructType(t))) {
    return arms;
  }
  return null;
}

function unwrapOptionalType(checker: Checker, type: TsType): { inner: TsType; optional: boolean } {
  if (type.isUnionType()) {
    const unionTypes = type.getTypes();
    const nonNull = unionTypes.filter(
      (t) => !(t.flags & TypeFlags.Undefined) && !(t.flags & TypeFlags.Null),
    );
    if (nonNull.length < unionTypes.length) {
      if (nonNull.length === 1) return { inner: nonNull[0], optional: true };
      if (nonNull.every((t) => (t.flags & TypeFlags.BooleanLiteral) !== 0)) {
        return { inner: checker.getBooleanType(), optional: true };
      }
      const firstSym = nonNull[0]?.getSymbol();
      if (firstSym && (firstSym.flags & SymbolFlags.EnumMember)) {
        const parentEnum = firstSym.getParent();
        const enumType = parentEnum ? checker.getTypeOfSymbol(parentEnum) : undefined;
        if (enumType) return { inner: enumType, optional: true };
      }
      // Optional union of structs (e.g. UiEvent | undefined)
      if (nonNull.length >= 2 && nonNull.every((t) => (t.flags & TypeFlags.Object) !== 0)) {
        const nonNullable = checker.getNonNullableType(type);
        if (nonNullable) return { inner: nonNullable, optional: true };
      }
    }
  }
  return { inner: type, optional: false };
}

function canonicalTypeName(checker: Checker, type: TsType): string {
  const brand = extractBrand(checker, type);
  if (brand) {
    switch (brand) {
      case "i8": return "I8";
      case "u8": return "U8";
      case "i16": return "I16";
      case "u16": return "U16";
      case "i32": return "I32";
      case "u32": return "U32";
      case "i64": case "duration": return "I64";
      case "u64": return "U64";
      case "f32": return "F32";
      case "f64": return "F64";
    }
  }
  if (type.flags & TypeFlags.BooleanLike) return "Bool";
  if (type.flags & TypeFlags.BigIntLike) return "I64";
  if (type.flags & TypeFlags.NumberLike) return "F64";
  if (type.flags & TypeFlags.StringLike) return "Str";
  if (isBareStructType(type)) return "Struct";
  const symName = type.getSymbol()?.name ?? type.getAliasSymbol()?.name ?? "";
  if (symName === "Uint8Array") return "Bytes";

  const unionArms = isStructUnion(type);
  if (unionArms) {
    const names = unionArms.map((a) => canonicalTypeName(checker, a)).sort(compareUnsignedUtf8);
    return `Union<${names.join("|")}>`;
  }

  const baseName = type.getSymbol()?.name ?? type.getAliasSymbol()?.name ?? checker.typeToString(type);
  const typeArgs = type.isTypeReference() ? checker.getTypeArguments(type) : [];
  if (typeArgs.length > 0 && baseName !== "Array" && baseName !== "ReadonlyArray" && baseName !== "Map") {
    return `${baseName}_${typeArgs.map((a) => canonicalTypeName(checker, a)).join("_")}`;
  }
  return baseName;
}

interface ClosureResult {
  reserveOrder: AnalyzedNode[];
  finalizeOrder: AnalyzedNode[];
  root: AnalyzedNode;
  byKey: Map<string, AnalyzedNode>;
}

function analyzeStructClosure(checker: Checker, rootType: TsType): ClosureResult {
  if (!hasMarkerProperty(checker, rootType, "__reaktorStruct")) {
    throw new Error(
      `Type '${checker.typeToString(rootType)}' must extend Struct to be compiled by @reaktor/compiler`,
    );
  }

  const reserveOrder: AnalyzedNode[] = [];
  const finalizeOrder: AnalyzedNode[] = [];
  const byKey = new Map<string, AnalyzedNode>();
  const shapes: ShapeDef[] = [];
  const visiting = new Set<string>();

  function resolveKind(type: TsType, owner: string, fieldName: string, allowRef: boolean): AnalyzedKind {
    const brand = extractBrand(checker, type);
    if (brand) {
      switch (brand) {
        case "i8": return { tag: "scalar", kindCode: SlotKind.I8, size: 1, align: 1 };
        case "u8": return { tag: "scalar", kindCode: SlotKind.U8, size: 1, align: 1 };
        case "i16": return { tag: "scalar", kindCode: SlotKind.I16, size: 2, align: 2 };
        case "u16": return { tag: "scalar", kindCode: SlotKind.U16, size: 2, align: 2 };
        case "i32": return { tag: "scalar", kindCode: SlotKind.I32, size: 4, align: 4 };
        case "u32": return { tag: "scalar", kindCode: SlotKind.U32, size: 4, align: 4 };
        case "i64": return { tag: "scalar", kindCode: SlotKind.I64, size: 8, align: 8 };
        case "u64": return { tag: "scalar", kindCode: SlotKind.U64, size: 8, align: 8 };
        case "f32": return { tag: "scalar", kindCode: SlotKind.F32, size: 4, align: 4 };
        case "f64": return { tag: "scalar", kindCode: SlotKind.F64, size: 8, align: 8 };
        case "duration": return { tag: "duration" };
      }
    }

    if (type.flags & TypeFlags.BooleanLike) {
      return { tag: "scalar", kindCode: SlotKind.BOOL, size: 1, align: 1 };
    }
    if (type.flags & TypeFlags.BigIntLike) {
      return { tag: "scalar", kindCode: SlotKind.I64, size: 8, align: 8 };
    }
    if (type.flags & TypeFlags.EnumLike) {
      return { tag: "enum", name: type.getSymbol()?.name ?? "Enum" };
    }
    if (type.isUnionType() && type.getTypes().every((t) => (t.flags & TypeFlags.EnumLiteral) !== 0)) {
      return { tag: "enum", name: type.getSymbol()?.name ?? "Enum" };
    }
    if (type.flags & TypeFlags.NumberLike) {
      return { tag: "scalar", kindCode: SlotKind.F64, size: 8, align: 8 };
    }
    if (type.flags & TypeFlags.StringLike) {
      return { tag: "str" };
    }
    if (isBareStructType(type)) {
      return { tag: "any" };
    }

    const symName = type.getSymbol()?.name ?? type.getAliasSymbol()?.name ?? "";
    if (symName === "Uint8Array") return { tag: "bytes" };

    if (checker.isArrayType(type) || symName === "ReadonlyArray") {
      const typeArgs = checker.getTypeArguments(type as TypeReference);
      const elem = resolveKind(typeArgs[0], owner, `${fieldName}[]`, true);
      return { tag: "array", elem };
    }

    if (symName === "Map") {
      const typeArgs = checker.getTypeArguments(type as TypeReference);
      const kt = typeArgs[0];
      const vt = typeArgs[1];
      const val = resolveKind(vt, owner, `${fieldName}{}`, true);
      if (kt.flags & TypeFlags.StringLike) {
        return { tag: "map", val };
      }
      const keyKind = resolveKind(kt, owner, `${fieldName}.key`, false);
      const entryName = `MapEntry_${canonicalTypeName(checker, kt)}_${canonicalTypeName(checker, vt)}`;
      const entryKey = `__mapentry:${entryName}`;
      if (!byKey.has(entryKey)) {
        const entryShape: ShapeDef = {
          name: entryName,
          rowSize: 0,
          alignment: 1,
          flags: 0,
          optionalCount: 0,
          presenceOffset: 0,
          fingerprint: 0n,
          fields: [
            {
              name: "key",
              kind: wireKindOf(keyKind),
              elemKind: wireElemKindOf(keyKind),
              offset: 0,
              aux: auxTargetKeyOf(keyKind) ? byKey.get(auxTargetKeyOf(keyKind)!)!.shapeId : 0,
              presence: 0,
            },
            {
              name: "value",
              kind: wireKindOf(val),
              elemKind: wireElemKindOf(val),
              offset: 0,
              aux: auxTargetKeyOf(val) ? byKey.get(auxTargetKeyOf(val)!)!.shapeId : 0,
              presence: 0,
            },
          ],
        };
        finalizeLayout(entryShape, shapes);
        shapes.push(entryShape);
        const shapeId = shapes.length;
        const entryNode: AnalyzedMapEntry = {
          kind: "map_entry",
          key: entryKey,
          name: entryName,
          shape: entryShape,
          shapeId,
          compileIdx: shapeId - 1,
          features: StructSpec.FEAT_CANONICAL_DIGEST,
          keyKind,
          valKind: val,
          keyOffset: entryShape.fields.find((f) => f.name === "key")!.offset,
          valOffset: entryShape.fields.find((f) => f.name === "value")!.offset,
        };
        reserveOrder.push(entryNode);
        finalizeOrder.push(entryNode);
        byKey.set(entryKey, entryNode);
      }
      return { tag: "generic_map", keyKind, valKind: val, entryKey };
    }

    const strIndex = checker
      .getIndexInfosOfType(type)
      .find((info) => (info.keyType.flags & TypeFlags.StringLike) !== 0)?.valueType;
    if (strIndex && checker.getPropertiesOfType(type).length === 0) {
      return { tag: "map", val: resolveKind(strIndex, owner, `${fieldName}{}`, true) };
    }

    const unionArms = isStructUnion(type);
    if (unionArms) {
      const u = visitNode(type);
      return { tag: "union", key: u.key };
    }

    if (type.flags & TypeFlags.Object) {
      const targetKey = canonicalTypeName(checker, type);
      if (visiting.has(targetKey)) {
        if (!allowRef) {
          throw new Error(
            `Direct non-nullable value cycle detected at ${owner}.${fieldName} -> ${targetKey}; make it optional or an array.`,
          );
        }
        return { tag: "struct", key: targetKey, isRef: true };
      }
      const nested = visitNode(type);
      return { tag: "struct", key: nested.key, isRef: false };
    }

    throw new Error(`Unsupported TS type '${checker.typeToString(type)}' on ${owner}.${fieldName}`);
  }

  function visitNode(type: TsType): AnalyzedNode {
    const key = canonicalTypeName(checker, type);
    const existing = byKey.get(key);
    if (existing) return existing;

    const unionArms = isStructUnion(type);
    if (unionArms) {
      const shape: ShapeDef = {
        name: key,
        rowSize: 8,
        alignment: 4,
        flags: StructSpec.SFLAG_UNION,
        optionalCount: 0,
        presenceOffset: 0,
        fingerprint: 0n,
        fields: [],
      };
      shapes.push(shape);
      const shapeId = shapes.length;
      const node: AnalyzedUnion = {
        kind: "union",
        key,
        name: key,
        shape,
        shapeId,
        compileIdx: shapeId - 1,
        features: StructSpec.FEAT_CANONICAL_DIGEST,
        variantsSorted: [],
      };
      reserveOrder.push(node);
      byKey.set(key, node);
      visiting.add(key);

      const arms = unionArms
        .map((a) => visitNode(a) as AnalyzedStruct)
        .sort((a, b) => compareUnsignedUtf8(a.name, b.name));
      node.variantsSorted = arms;
      shape.fields = arms.map((arm) => ({
        name: arm.name,
        kind: SlotKind.REF,
        elemKind: SlotKind.NONE,
        offset: 0,
        aux: arm.shapeId,
        presence: 0,
      }));
      finalizeLayout(shape, shapes);

      visiting.delete(key);
      finalizeOrder.push(node);
      return node;
    }

    const shape: ShapeDef = {
      name: key,
      rowSize: 0,
      alignment: 1,
      flags: 0,
      optionalCount: 0,
      presenceOffset: 0,
      fingerprint: 0n,
      fields: [],
    };
    shapes.push(shape);
    const shapeId = shapes.length;

    let features: number = StructSpec.FEAT_CANONICAL_DIGEST;
    if (hasMarkerProperty(checker, type, "__reaktorInterned")) features |= StructSpec.FEAT_STRING_INTERN_POOL;
    if (hasMarkerProperty(checker, type, "__reaktorTiled")) features |= StructSpec.FEAT_TILED_64;

    const fields: AnalyzedField[] = [];
    const analyzed: AnalyzedStruct = {
      kind: "struct",
      key,
      name: key,
      fields,
      shape,
      shapeId,
      compileIdx: shapeId - 1,
      features,
    };
    reserveOrder.push(analyzed);
    byKey.set(key, analyzed);
    visiting.add(key);

    const props = checker
      .getPropertiesOfType(type)
      .filter((p) => !p.name.startsWith("__reaktor") && p.name !== "$case" && p.name !== "__variant");
    const wireFields: FieldDef[] = [];
    let optIdx = 0;

    for (const prop of props) {
      const rawPropType = requireType(checker.getTypeOfSymbol(prop), `${key}.${prop.name}`);
      const isOptDecl = (prop.flags & SymbolFlags.Optional) !== 0;
      const unwrapped = unwrapOptionalType(checker, rawPropType);
      const optional = isOptDecl || unwrapped.optional;
      const kind = resolveKind(unwrapped.inner, key, prop.name, optional);
      const presenceBit = optional ? ++optIdx : 0;
      const auxKey = auxTargetKeyOf(kind);
      const auxShapeId = auxKey ? byKey.get(auxKey)!.shapeId : 0;

      fields.push({
        name: prop.name,
        optional,
        presenceBit1Based: presenceBit,
        kind,
        offset: 0,
        auxKey,
      });
      wireFields.push({
        name: prop.name,
        kind: wireKindOf(kind),
        elemKind: wireElemKindOf(kind),
        offset: 0,
        aux: auxShapeId,
        presence: presenceBit,
      });
    }

    shape.fields = wireFields;
    finalizeLayout(shape, shapes);
    for (const f of fields) {
      f.offset = shape.fields.find((wf) => wf.name === f.name)!.offset;
    }

    visiting.delete(key);
    finalizeOrder.push(analyzed);
    return analyzed;
  }

  const root = visitNode(rootType);
  for (const n of reserveOrder) {
    n.shape.fingerprint = computeShapeFingerprint(shapes, n.shapeId);
  }
  return { reserveOrder, finalizeOrder, root, byKey };
}

function generateCodecExpressionCode(closure: ClosureResult): string {
  const { reserveOrder, finalizeOrder, root, byKey } = closure;
  const shapes = reserveOrder.map((s) => s.shape);

  function fnSuffix(node: AnalyzedNode): string {
    return `${node.compileIdx}`;
  }

  function emitWriteValue(kind: AnalyzedKind, slotExpr: string, valExpr: string): string {
    switch (kind.tag) {
      case "scalar":
        switch (kind.kindCode) {
          case SlotKind.BOOL: return `b.putBool(${slotExpr}, Boolean(${valExpr}));`;
          case SlotKind.I8: return `b.putI8(${slotExpr}, ${valExpr});`;
          case SlotKind.U8: return `b.putU8(${slotExpr}, ${valExpr});`;
          case SlotKind.I16: return `b.putI16(${slotExpr}, ${valExpr});`;
          case SlotKind.U16: return `b.putU16(${slotExpr}, ${valExpr});`;
          case SlotKind.I32: return `b.putI32(${slotExpr}, ${valExpr});`;
          case SlotKind.U32: return `b.putU32(${slotExpr}, ${valExpr});`;
          case SlotKind.I64: return `b.putI64(${slotExpr}, BigInt(${valExpr}));`;
          case SlotKind.U64: return `b.putU64(${slotExpr}, BigInt(${valExpr}));`;
          case SlotKind.F32: return `b.putF32(${slotExpr}, ${valExpr});`;
          case SlotKind.F64: return `b.putF64(${slotExpr}, ${valExpr});`;
          default: throw new Error(`Unsupported scalar ${kind.kindCode}`);
        }
      case "duration": return `b.putI64(${slotExpr}, BigInt(${valExpr}));`;
      case "str": return `b.writeStr16(${slotExpr}, ${valExpr});`;
      case "bytes": return `b.writeBytes16(${slotExpr}, ${valExpr});`;
      case "any": return `__rs.writeEmbeddedStruct(b, ${slotExpr}, ${valExpr});`;
      case "enum": return `b.putI32(${slotExpr}, ${valExpr});`;
      case "struct": {
        const sub = byKey.get(kind.key) as AnalyzedStruct;
        if (kind.isRef) {
          return `{ const _rr = b.allocHeap(${sub.shape.rowSize}, ${sub.shape.alignment}); b.putU32(${slotExpr}, _rr >>> 3); write_${fnSuffix(sub)}(b, _rr, ${valExpr}); }`;
        }
        return `write_${fnSuffix(sub)}(b, ${slotExpr}, ${valExpr});`;
      }
      case "union": {
        const u = byKey.get(kind.key) as AnalyzedUnion;
        return `write_${fnSuffix(u)}(b, ${slotExpr}, ${valExpr});`;
      }
      case "array": {
        const ek = wireKindOf(kind.elem);
        const auxKey = auxTargetKeyOf(kind.elem);
        const aux = auxKey ? byKey.get(auxKey)!.shapeId : 0;
        const sa = slotSizeAlign(ek, 0, aux, shapes);
        const body = emitWriteValue(kind.elem, `_e0 + _i * ${sa.size}`, `_arr[_i]`);
        return `{ const _arr = ${valExpr}; const [_e0, _ref] = b.allocArray(_arr.length, ${sa.size}, ${sa.align}, _arr.length); b.putU32(${slotExpr}, _ref); for (let _i = 0; _i < _arr.length; _i++) { ${body} } }`;
      }
      case "map": {
        const vk = wireKindOf(kind.val);
        const auxKey = auxTargetKeyOf(kind.val);
        const aux = auxKey ? byKey.get(auxKey)!.shapeId : 0;
        const ml = mapEntryLayout(vk, aux, shapes);
        const body = emitWriteValue(kind.val, `_eo + ${ml.valOff}`, `_v`);
        return `{ const _m = ${valExpr}; const _entries = _m instanceof Map ? Array.from(_m.entries()) : Object.entries(_m); const [_e0, _ref] = b.allocArray(_entries.length, ${ml.entrySize}, ${ml.entryAlign}, _entries.length); b.putU32(${slotExpr}, _ref); for (let _i = 0; _i < _entries.length; _i++) { const [_k, _v] = _entries[_i]; const _eo = _e0 + _i * ${ml.entrySize}; b.writeStr16(_eo, _k); ${body} } }`;
      }
      case "generic_map": {
        const entry = byKey.get(kind.entryKey) as AnalyzedMapEntry;
        const kBody = emitWriteValue(kind.keyKind, `_eo + ${entry.keyOffset}`, `_k`);
        const vBody = emitWriteValue(kind.valKind, `_eo + ${entry.valOffset}`, `_v`);
        return `{ const _m = ${valExpr}; const _entries = _m instanceof Map ? Array.from(_m.entries()) : Object.entries(_m); const [_e0, _ref] = b.allocArray(_entries.length, ${entry.shape.rowSize}, ${entry.shape.alignment}, _entries.length); b.putU32(${slotExpr}, _ref); for (let _i = 0; _i < _entries.length; _i++) { const [_k, _v] = _entries[_i]; const _eo = _e0 + _i * ${entry.shape.rowSize}; ${kBody} ${vBody} } }`;
      }
    }
  }

  function emitReadValueFast(kind: AnalyzedKind, slotExpr: string): string {
    switch (kind.tag) {
      case "scalar":
        switch (kind.kindCode) {
          case SlotKind.BOOL: return `(img[${slotExpr}] !== 0)`;
          case SlotKind.I8: return `dv.getInt8(${slotExpr})`;
          case SlotKind.U8: return `img[${slotExpr}]`;
          case SlotKind.I16: return `dv.getInt16(${slotExpr}, true)`;
          case SlotKind.U16: return `dv.getUint16(${slotExpr}, true)`;
          case SlotKind.I32: return `dv.getInt32(${slotExpr}, true)`;
          case SlotKind.U32: return `dv.getUint32(${slotExpr}, true)`;
          case SlotKind.I64: return `dv.getBigInt64(${slotExpr}, true)`;
          case SlotKind.U64: return `dv.getBigUint64(${slotExpr}, true)`;
          case SlotKind.F32: return `dv.getFloat32(${slotExpr}, true)`;
          case SlotKind.F64: return `dv.getFloat64(${slotExpr}, true)`;
          default: throw new Error(`Unsupported scalar ${kind.kindCode}`);
        }
      case "duration": return `dv.getBigInt64(${slotExpr}, true)`;
      case "str": return `__rs.readStr16(img, dv, ${slotExpr})`;
      case "bytes": return `__rs.readBytes16(img, dv, ${slotExpr})`;
      case "any": return `__rs.readEmbeddedStruct(img, ${slotExpr}, shapes)`;
      case "enum": return `dv.getInt32(${slotExpr}, true)`;
      case "struct": {
        const sub = byKey.get(kind.key) as AnalyzedStruct;
        const targetOff = kind.isRef ? `(dv.getUint32(${slotExpr}, true) * 8)` : slotExpr;
        return `read_${fnSuffix(sub)}(img, dv, ${targetOff}, shapes, ${sub.shapeId})`;
      }
      case "union": {
        const u = byKey.get(kind.key) as AnalyzedUnion;
        return `read_${fnSuffix(u)}(img, dv, ${slotExpr}, shapes, ${u.shapeId})`;
      }
      case "array": {
        const ek = wireKindOf(kind.elem);
        const auxKey = auxTargetKeyOf(kind.elem);
        const aux = auxKey ? byKey.get(auxKey)!.shapeId : 0;
        const sa = slotSizeAlign(ek, 0, aux, shapes);
        const elemExpr = emitReadValueFast(kind.elem, `_e0 + _i * ${sa.size}`);
        return `(() => { const _e0 = dv.getUint32(${slotExpr}, true) * 8; const _n = dv.getUint32(_e0 - 8, true); const _out = new Array(_n); for (let _i = 0; _i < _n; _i++) _out[_i] = ${elemExpr}; return _out; })()`;
      }
      case "map": {
        const vk = wireKindOf(kind.val);
        const auxKey = auxTargetKeyOf(kind.val);
        const aux = auxKey ? byKey.get(auxKey)!.shapeId : 0;
        const ml = mapEntryLayout(vk, aux, shapes);
        const valExpr = emitReadValueFast(kind.val, `_eo + ${ml.valOff}`);
        return `(() => { const _e0 = dv.getUint32(${slotExpr}, true) * 8; const _n = dv.getUint32(_e0 - 8, true); const _out = {}; for (let _i = 0; _i < _n; _i++) { const _eo = _e0 + _i * ${ml.entrySize}; const _k = __rs.readStr16(img, dv, _eo); if (_k === "__proto__" || _k === "constructor" || _k === "prototype") throw new Error("ERR_FORBIDDEN_MAP_KEY"); Object.defineProperty(_out, _k, { value: ${valExpr}, enumerable: true, writable: true, configurable: true }); } return _out; })()`;
      }
      case "generic_map": {
        const entry = byKey.get(kind.entryKey) as AnalyzedMapEntry;
        const kExpr = emitReadValueFast(kind.keyKind, `_eo + ${entry.keyOffset}`);
        const vExpr = emitReadValueFast(kind.valKind, `_eo + ${entry.valOffset}`);
        return `(() => { const _e0 = dv.getUint32(${slotExpr}, true) * 8; const _n = dv.getUint32(_e0 - 8, true); const _out = new Map(); for (let _i = 0; _i < _n; _i++) { const _eo = _e0 + _i * ${entry.shape.rowSize}; _out.set(${kExpr}, ${vExpr}); } return _out; })()`;
      }
    }
  }

  function emitReadValueEvolved(kind: AnalyzedKind, slotExpr: string, fdVar: string): string {
    switch (kind.tag) {
      case "scalar":
        if (kind.kindCode === SlotKind.BOOL) return `(img[${slotExpr}] !== 0)`;
        if (kind.kindCode === SlotKind.I64 || kind.kindCode === SlotKind.U64) {
          return `__rs.readWidenedBigInt(img, dv, ${slotExpr}, ${fdVar}.kind)`;
        }
        return `__rs.readWidenedNumber(img, dv, ${slotExpr}, ${fdVar}.kind)`;
      case "struct": {
        const sub = byKey.get(kind.key) as AnalyzedStruct;
        const targetOff = kind.isRef ? `(dv.getUint32(${slotExpr}, true) * 8)` : slotExpr;
        return `read_${fnSuffix(sub)}(img, dv, ${targetOff}, shapes, ${fdVar}.aux)`;
      }
      case "union": {
        const u = byKey.get(kind.key) as AnalyzedUnion;
        return `read_${fnSuffix(u)}(img, dv, ${slotExpr}, shapes, ${fdVar}.aux)`;
      }
      case "array": {
        const elemExpr = kind.elem.tag === "struct"
          ? `read_${fnSuffix(byKey.get(kind.elem.key)!)}(img, dv, ${kind.elem.isRef ? "dv.getUint32(_e0 + _i * _sa.size, true) * 8" : "_e0 + _i * _sa.size"}, shapes, ${fdVar}.aux)`
          : kind.elem.tag === "union"
          ? `read_${fnSuffix(byKey.get(kind.elem.key)!)}(img, dv, _e0 + _i * _sa.size, shapes, ${fdVar}.aux)`
          : emitReadValueFast(kind.elem, `_e0 + _i * _sa.size`);
        return `(() => { const _sa = __rs.slotSizeAlign(${fdVar}.elemKind, 0, ${fdVar}.aux, shapes); const _e0 = dv.getUint32(${slotExpr}, true) * 8; const _n = dv.getUint32(_e0 - 8, true); const _out = new Array(_n); for (let _i = 0; _i < _n; _i++) _out[_i] = ${elemExpr}; return _out; })()`;
      }
      case "map": {
        const valExpr = kind.val.tag === "struct"
          ? `read_${fnSuffix(byKey.get(kind.val.key)!)}(img, dv, ${kind.val.isRef ? "dv.getUint32(_eo + _ml.valOff, true) * 8" : "_eo + _ml.valOff"}, shapes, ${fdVar}.aux)`
          : kind.val.tag === "union"
          ? `read_${fnSuffix(byKey.get(kind.val.key)!)}(img, dv, _eo + _ml.valOff, shapes, ${fdVar}.aux)`
          : emitReadValueFast(kind.val, `_eo + _ml.valOff`);
        return `(() => { const _ml = __rs.mapEntryLayout(${fdVar}.elemKind, ${fdVar}.aux, shapes); const _e0 = dv.getUint32(${slotExpr}, true) * 8; const _n = dv.getUint32(_e0 - 8, true); const _out = {}; for (let _i = 0; _i < _n; _i++) { const _eo = _e0 + _i * _ml.entrySize; const _k = __rs.readStr16(img, dv, _eo); if (_k === "__proto__" || _k === "constructor" || _k === "prototype") throw new Error("ERR_FORBIDDEN_MAP_KEY"); Object.defineProperty(_out, _k, { value: ${valExpr}, enumerable: true, writable: true, configurable: true }); } return _out; })()`;
      }
      default:
        return emitReadValueFast(kind, slotExpr);
    }
  }

  const regLines: string[] = [];
  for (const n of reserveOrder) {
    regLines.push(`const sid_${fnSuffix(n)} = b.reserveShape(${JSON.stringify(n.name)}, ${n.shape.flags});`);
  }
  for (const n of finalizeOrder) {
    let fieldSpecs = "";
    if (n.kind === "struct") {
      fieldSpecs = n.fields
        .map((f) => {
          const auxExpr = f.auxKey ? `sid_${fnSuffix(byKey.get(f.auxKey)!)}` : "0";
          return `{ name: ${JSON.stringify(f.name)}, kind: ${wireKindOf(f.kind)}, elemKind: ${wireElemKindOf(f.kind)}, offset: 0, aux: ${auxExpr}, presence: ${f.presenceBit1Based} }`;
        })
        .join(", ");
    } else if (n.kind === "union") {
      fieldSpecs = n.variantsSorted
        .map((arm) => `{ name: ${JSON.stringify(arm.name)}, kind: ${SlotKind.REF}, elemKind: 0, offset: 0, aux: sid_${fnSuffix(arm)}, presence: 0 }`)
        .join(", ");
    } else {
      const kAux = auxTargetKeyOf(n.keyKind) ? `sid_${fnSuffix(byKey.get(auxTargetKeyOf(n.keyKind)!)!)}` : "0";
      const vAux = auxTargetKeyOf(n.valKind) ? `sid_${fnSuffix(byKey.get(auxTargetKeyOf(n.valKind)!)!)}` : "0";
      fieldSpecs = `{ name: "key", kind: ${wireKindOf(n.keyKind)}, elemKind: ${wireElemKindOf(n.keyKind)}, offset: 0, aux: ${kAux}, presence: 0 }, { name: "value", kind: ${wireKindOf(n.valKind)}, elemKind: ${wireElemKindOf(n.valKind)}, offset: 0, aux: ${vAux}, presence: 0 }`;
    }
    regLines.push(`b.finalizeReservedShape(sid_${fnSuffix(n)}, [${fieldSpecs}]);`);
  }

  const writeFns: string[] = [];
  const readFns: string[] = [];

  for (const n of reserveOrder) {
    if (n.kind === "map_entry") continue;
    const sfx = fnSuffix(n);
    if (n.kind === "struct") {
      const wLines = n.fields.map((f) => {
        const valExpr = `v[${JSON.stringify(f.name)}]`;
        const slotExpr = `rowOff + ${f.offset}`;
        if (f.optional) {
          return `if (${valExpr} !== undefined && ${valExpr} !== null) { b.setPresenceBit(rowOff, ${n.shape.presenceOffset}, ${f.presenceBit1Based - 1}); ${emitWriteValue(f.kind, slotExpr, valExpr)} }`;
        }
        return emitWriteValue(f.kind, slotExpr, valExpr);
      });
      writeFns.push(`function write_${sfx}(b, rowOff, v) { ${wLines.join(" ")} }`);

      const rFastProps = n.fields.map((f) => {
        const slotExpr = `rowOff + ${f.offset}`;
        const expr = f.optional
          ? `(__rs.isFieldPresent(img, rowOff, ${n.shape.presenceOffset}, ${f.presenceBit1Based - 1}) ? ${emitReadValueFast(f.kind, slotExpr)} : undefined)`
          : emitReadValueFast(f.kind, slotExpr);
        return `${JSON.stringify(f.name)}: ${expr}`;
      });
      const rEvoProps = n.fields.map((f, idx) => {
        const fdv = `_f${idx}`;
        const readEv = emitReadValueEvolved(f.kind, `rowOff + ${fdv}.offset`, fdv);
        return `(() => { const ${fdv} = __rs.findFieldByName(_sh, ${JSON.stringify(f.name)}); return __rs.isFieldPresentInShape(img, rowOff, _sh, ${fdv}) ? ${readEv} : undefined; })()`;
      });
      const rEvoObj = n.fields.map((f, idx) => `${JSON.stringify(f.name)}: ${rEvoProps[idx]}`).join(", ");
      readFns.push(
        `function read_${sfx}(img, dv, rowOff, shapes, wireSid) { const _sh = shapes[wireSid - 1]; if (_sh && _sh.fingerprint === ${n.shape.fingerprint.toString()}n) { return { ${rFastProps.join(", ")} }; } return { ${rEvoObj} }; }`,
      );
    } else if (n.kind === "union") {
      const caseBranches = n.variantsSorted.map((arm, idx) => {
        const tag = idx + 1;
        return `if (_tagHint === ${JSON.stringify(arm.name)}) { const _r = b.allocHeap(${arm.shape.rowSize}, ${arm.shape.alignment}); write_${fnSuffix(arm)}(b, _r, v); b.writeUnionSlot(slotOff, ${tag}, _r >>> 3); return; }`;
      });
      const structuralOrder = n.variantsSorted
        .map((arm, idx) => ({ arm, tag: idx + 1, req: arm.fields.filter((f) => !f.optional).map((f) => f.name) }))
        .sort((a, b) => b.req.length - a.req.length);
      const structBranches = structuralOrder.map(({ arm, tag, req }) => {
        const cond = req.length === 0
          ? "true"
          : req.map((k) => `(${JSON.stringify(k)} in v)`).join(" && ");
        return `if (${cond}) { const _r = b.allocHeap(${arm.shape.rowSize}, ${arm.shape.alignment}); write_${fnSuffix(arm)}(b, _r, v); b.writeUnionSlot(slotOff, ${tag}, _r >>> 3); return; }`;
      });
      writeFns.push(
        `function write_${sfx}(b, slotOff, v) { const _tagHint = v.$case ?? v.__variant; ${caseBranches.join(" ")} ${structBranches.join(" ")} throw new Error("Unknown union variant for ${n.name}"); }`,
      );

      const readCases = n.variantsSorted.map((arm) => {
        return `if (_aname === ${JSON.stringify(arm.name)}) return { $case: ${JSON.stringify(arm.name)}, ...read_${fnSuffix(arm)}(img, dv, _r, shapes, _armSid) };`;
      });
      readFns.push(
        `function read_${sfx}(img, dv, slotOff, shapes, wireSid) { const _tag = dv.getUint32(slotOff, true); const _r = dv.getUint32(slotOff + 4, true) * 8; const _uf = shapes[wireSid - 1].fields[_tag - 1]; const _aname = _uf.name; const _armSid = _uf.aux; ${readCases.join(" ")} throw new Error("Unknown union variant " + _aname); }`,
      );
    }
  }

  const rootSfx = fnSuffix(root);
  return `(() => {
    ${writeFns.join("\n    ")}
    ${readFns.join("\n    ")}
    return __rs.createGeneratedCodec(${root.features}, (b) => { ${regLines.join(" ")} return sid_${rootSfx}; }, write_${rootSfx}, (img, dv, rowOff, shapes) => read_${rootSfx}(img, dv, rowOff, shapes, dv.getUint16(26, true)));
  })()`;
}

function extractServiceMeta(checker: Checker, svcType: TsType): { id: string; version: number } {
  const idProp = checker.getPropertyOfType(svcType, "__reaktorServiceId");
  const verProp = checker.getPropertyOfType(svcType, "__reaktorServiceVersion");
  if (!idProp) {
    throw new Error(`Service interface '${checker.typeToString(svcType)}' must extend Service<Id, Version>`);
  }
  const idRaw = requireType(checker.getTypeOfSymbol(idProp), "__reaktorServiceId");
  const idType = checker.getNonNullableType(idRaw);
  if (!idType?.isStringLiteralType()) {
    throw new Error(`Service '${checker.typeToString(svcType)}' must specify a string literal service id`);
  }
  let version = 1;
  if (verProp) {
    const verRaw = checker.getTypeOfSymbol(verProp);
    const verType = verRaw ? checker.getNonNullableType(verRaw) : undefined;
    if (verType?.isNumberLiteralType()) version = verType.value;
  }
  return { id: idType.value, version };
}

function unwrapPromiseType(checker: Checker, type: TsType): TsType {
  if (type.getSymbol()?.name === "Promise" && type.isTypeReference()) {
    const args = checker.getTypeArguments(type);
    if (args.length > 0) return args[0];
  }
  return type;
}

function isDeclaredIn(symbol: TsSymbol | undefined, sourceFile: SourceFile): boolean {
  if (symbol === undefined || (symbol.flags & SymbolFlags.Alias) !== 0) return false;
  const normalizedFile = sourceFile.fileName.replace(/\\/g, "/").toLowerCase();
  const normalizedPath = sourceFile.path?.replace(/\\/g, "/").toLowerCase();
  return symbol.declarations.some((decl) => {
    const declPath = decl.path.replace(/\\/g, "/").toLowerCase();
    return declPath === normalizedFile || (normalizedPath !== undefined && declPath === normalizedPath);
  });
}

function unwrapAsyncIterableType(checker: Checker, type: TsType): TsType | null {
  const sym = type.getSymbol()?.name;
  if ((sym === "AsyncIterable" || sym === "AsyncIterableIterator" || sym === "AsyncGenerator") && type.isTypeReference()) {
    const args = checker.getTypeArguments(type);
    if (args.length > 0) return args[0];
  }
  return null;
}

function applyTextEdits(source: string, rangeStart: number, rangeEnd: number, edits: readonly TextEdit[]): string {
  if (edits.length === 0) return source.slice(rangeStart, rangeEnd);
  const sorted = [...edits].sort((a, b) => a.start - b.start);
  let out = "";
  let cursor = rangeStart;
  for (const edit of sorted) {
    if (edit.start < cursor) {
      throw new Error(`@reaktor/compiler: overlapping rewrite edits at ${edit.start} < ${cursor}`);
    }
    out += source.slice(cursor, edit.start) + edit.text;
    cursor = edit.end;
  }
  out += source.slice(cursor, rangeEnd);
  return out;
}

/**
 * Rewrites a single TypeScript source file using the native Go TypeScript 7 (`tsgo`) checker & AST.
 */
export function transformSourceFileWithTsGo(
  project: Project,
  sourceFile: SourceFile,
  options: ReaktorCompilerOptions = {},
): TransformSourceResult {
  const text = sourceFile.text;
  if (text.includes("export function createGeneratedCodec")) {
    return { code: text, changed: false };
  }

  const checker = project.checker;
  const structImportPath = options.structImportPath ?? "@reaktor/struct";
  let needsRuntimeImport = false;
  const codecDecls: string[] = [];
  const shermesDecls: string[] = [];
  const codecVarByType = new Map<string, string>();
  const shermesEmittedKeys = new Set<string>();

  function ensureCodecVar(type: TsType): string {
    const key = canonicalTypeName(checker, type);
    const existing = codecVarByType.get(key);
    if (existing) return existing;
    const closure = analyzeStructClosure(checker, type);
    const varName = `__rstruct_codec_${key.replace(/[^A-Za-z0-9_]/g, "_")}`;
    const code = generateCodecExpressionCode(closure);
    codecDecls.push(`const ${varName} = ${code};`);
    if (options.staticHermes) {
      for (const node of closure.reserveOrder) {
        if (node.kind !== "struct" || shermesEmittedKeys.has(node.key)) continue;
        shermesEmittedKeys.add(node.key);
        const safe = node.name.replace(/[^A-Za-z0-9_]/g, "_");
        const fieldEntries = node.fields
          .map((f) => `${JSON.stringify(f.name)}: { offset: ${f.offset}, kind: ${wireKindOf(f.kind)} }`)
          .join(", ");
        shermesDecls.push(
          `const __sh_layout_${safe} = Object.freeze({ name: ${JSON.stringify(node.name)}, rowSize: ${node.shape.rowSize}, alignment: ${node.shape.alignment}, fields: Object.freeze({ ${fieldEntries} }) });`,
        );
      }
    }
    codecVarByType.set(key, varName);
    needsRuntimeImport = true;
    return varName;
  }

  function codecExprForType(type: TsType): string {
    if (isBareStructType(type)) {
      needsRuntimeImport = true;
      return `({ encode: (v) => __rs.Struct.encode(v), decode: (b) => __rs.Struct.open(b) })`;
    }
    return ensureCodecVar(type);
  }

  function renderExpression(expr: Expression): string {
    const start = skipTrivia(text, expr.pos);
    const end = expr.end;
    if (isCallExpression(expr)) {
      const rewritten = tryRewriteCall(expr);
      if (rewritten !== null) return rewritten;
    }
    const innerEdits: TextEdit[] = [];
    collectEdits(expr, innerEdits);
    return applyTextEdits(text, start, end, innerEdits);
  }

  function tryRewriteCall(node: CallExpression): string | null {
    if (!isPropertyAccessExpression(node.expression)) return null;
    const target = node.expression.expression;
    const targetSym = checker.getSymbolAtLocation(target);
    const targetName = isDeclaredIn(targetSym, sourceFile)
      ? undefined
      : (targetSym?.name ?? (isIdentifier(target) ? target.text : ""));
    const methodName = node.expression.name.text;

    if (targetName === "Struct") {
      if (methodName === "codec" && node.typeArguments?.length === 1) {
        const t = requireType(checker.getTypeFromTypeNode(node.typeArguments[0]), "Struct.codec<T>");
        return ensureCodecVar(t);
      }
      if (methodName === "encode" && node.arguments.length === 1) {
        const t = requireType(
          node.typeArguments?.length === 1
            ? checker.getTypeFromTypeNode(node.typeArguments[0])
            : checker.getTypeAtLocation(node.arguments[0]),
          "Struct.encode",
        );
        const argCode = renderExpression(node.arguments[0]);
        if (isBareStructType(t)) {
          needsRuntimeImport = true;
          return `__rs.Struct.encode(${argCode})`;
        }
        const v = ensureCodecVar(t);
        return `${v}.encode(${argCode})`;
      }
      if (methodName === "decode" && node.typeArguments?.length === 1 && node.arguments.length >= 1) {
        const t = requireType(checker.getTypeFromTypeNode(node.typeArguments[0]), "Struct.decode<T>");
        const argType = requireType(checker.getTypeAtLocation(node.arguments[0]), "Struct.decode arg");
        const argCode = renderExpression(node.arguments[0]);
        const bytesExpr = isBareStructType(argType) ? `__rs.Struct.encode(${argCode})` : argCode;
        if (isBareStructType(t)) {
          needsRuntimeImport = true;
          return isBareStructType(argType) ? argCode : `__rs.Struct.open(${bytesExpr})`;
        }
        const v = ensureCodecVar(t);
        return `${v}.decode(${bytesExpr})`;
      }
      if (methodName === "encodeList" && node.arguments.length === 1) {
        const t = node.typeArguments?.length === 1
          ? requireType(checker.getTypeFromTypeNode(node.typeArguments[0]), "Struct.encodeList<T>")
          : checker.getTypeArguments(requireType(checker.getTypeAtLocation(node.arguments[0]), "Struct.encodeList arg") as TypeReference)[0];
        const v = ensureCodecVar(t);
        const argCode = renderExpression(node.arguments[0]);
        return `${v}.encodeList(${argCode})`;
      }
      if (methodName === "decodeList" && node.typeArguments?.length === 1 && node.arguments.length >= 1) {
        const t = requireType(checker.getTypeFromTypeNode(node.typeArguments[0]), "Struct.decodeList<T>");
        const v = ensureCodecVar(t);
        const argsCode = node.arguments.map(renderExpression).join(", ");
        return `${v}.decodeList(${argsCode})`;
      }
    }

    if (targetName === "Service") {
      if (methodName === "client" && node.typeArguments?.length === 1 && node.arguments.length === 1) {
        const svcType = requireType(checker.getTypeFromTypeNode(node.typeArguments[0]), "Service.client<S>");
        const meta = extractServiceMeta(checker, svcType);
        const transportCode = renderExpression(node.arguments[0]);
        const methods: string[] = [];
        for (const prop of checker.getPropertiesOfType(svcType)) {
          if (prop.name.startsWith("__reaktor")) continue;
          const propType = checker.getTypeOfSymbol(prop);
          if (!propType) continue;
          const sigs = checker.getSignaturesOfType(propType, SignatureKind.Call);
          if (sigs.length === 0) continue;
          const sig = sigs[0];
          const params = sig.getParameters();
          if (params.length === 0) continue;
          const rawReqType = requireType(checker.getTypeOfSymbol(params[0]), `${prop.name} req`);
          const rawRetType = requireType(checker.getReturnTypeOfSignature(sig), `${prop.name} ret`);
          const reqStreamElem = unwrapAsyncIterableType(checker, rawReqType);
          const retStreamElem = unwrapAsyncIterableType(checker, rawRetType);
          const opId = fnv1a32(`${meta.id}@${meta.version}/${prop.name}`);

          if (reqStreamElem && retStreamElem) {
            const reqExpr = codecExprForType(reqStreamElem);
            const respExpr = codecExprForType(retStreamElem);
            methods.push(
              `async *${prop.name}(reqs) { async function* _enc() { for await (const _r of reqs) yield ${reqExpr}.encode(_r); } for await (const _raw of _t.bidiStreamRaw(${opId}, _enc())) yield ${respExpr}.decode(_raw); }`,
            );
          } else if (reqStreamElem) {
            const reqExpr = codecExprForType(reqStreamElem);
            const respExpr = codecExprForType(unwrapPromiseType(checker, rawRetType));
            methods.push(
              `async ${prop.name}(reqs) { async function* _enc() { for await (const _r of reqs) yield ${reqExpr}.encode(_r); } const _raw = await _t.clientStreamRaw(${opId}, _enc()); return ${respExpr}.decode(_raw); }`,
            );
          } else if (retStreamElem) {
            const reqExpr = codecExprForType(rawReqType);
            const respExpr = codecExprForType(retStreamElem);
            methods.push(
              `async *${prop.name}(req) { for await (const _raw of _t.serverStreamRaw(${opId}, ${reqExpr}.encode(req))) yield ${respExpr}.decode(_raw); }`,
            );
          } else {
            const reqExpr = codecExprForType(rawReqType);
            const respExpr = codecExprForType(unwrapPromiseType(checker, rawRetType));
            methods.push(
              `async ${prop.name}(req) { const _raw = await _t.callRaw(${opId}, ${reqExpr}.encode(req)); return ${respExpr}.decode(_raw); }`,
            );
          }
        }
        return `((_t) => ({ ${methods.join(", ")} }))(${transportCode})`;
      }

      if (methodName === "server" && node.typeArguments?.length === 1 && node.arguments.length === 1) {
        const svcType = requireType(checker.getTypeFromTypeNode(node.typeArguments[0]), "Service.server<S>");
        const meta = extractServiceMeta(checker, svcType);
        const implCode = renderExpression(node.arguments[0]);
        const entries: string[] = [];
        for (const prop of checker.getPropertiesOfType(svcType)) {
          if (prop.name.startsWith("__reaktor")) continue;
          const propType = checker.getTypeOfSymbol(prop);
          if (!propType) continue;
          const sigs = checker.getSignaturesOfType(propType, SignatureKind.Call);
          if (sigs.length === 0) continue;
          const sig = sigs[0];
          const params = sig.getParameters();
          if (params.length === 0) continue;
          const rawReqType = requireType(checker.getTypeOfSymbol(params[0]), `${prop.name} req`);
          const rawRetType = requireType(checker.getReturnTypeOfSignature(sig), `${prop.name} ret`);
          const reqStreamElem = unwrapAsyncIterableType(checker, rawReqType);
          const retStreamElem = unwrapAsyncIterableType(checker, rawRetType);
          const opId = fnv1a32(`${meta.id}@${meta.version}/${prop.name}`);

          if (reqStreamElem && retStreamElem) {
            const reqExpr = codecExprForType(reqStreamElem);
            const respExpr = codecExprForType(retStreamElem);
            entries.push(
              `[${opId}, { kind: "bidi", handle: async function*(_inStream) { async function* _dec() { for await (const _b of _inStream) yield ${reqExpr}.decode(_b); } for await (const _out of _impl.${prop.name}(_dec())) yield ${respExpr}.encode(_out); } }]`,
            );
          } else if (reqStreamElem) {
            const reqExpr = codecExprForType(reqStreamElem);
            const respExpr = codecExprForType(unwrapPromiseType(checker, rawRetType));
            entries.push(
              `[${opId}, { kind: "client_stream", handle: async (_inStream) => { async function* _dec() { for await (const _b of _inStream) yield ${reqExpr}.decode(_b); } return ${respExpr}.encode(await _impl.${prop.name}(_dec())); } }]`,
            );
          } else if (retStreamElem) {
            const reqExpr = codecExprForType(rawReqType);
            const respExpr = codecExprForType(retStreamElem);
            entries.push(
              `[${opId}, { kind: "server_stream", handle: async function*(_bytes) { for await (const _out of _impl.${prop.name}(${reqExpr}.decode(_bytes))) yield ${respExpr}.encode(_out); } }]`,
            );
          } else {
            const reqExpr = codecExprForType(rawReqType);
            const respExpr = codecExprForType(unwrapPromiseType(checker, rawRetType));
            entries.push(
              `[${opId}, async (_bytes) => ${respExpr}.encode(await _impl.${prop.name}(${reqExpr}.decode(_bytes)))]`,
            );
          }
        }
        return `((_impl) => new Map([${entries.join(", ")}]))(${implCode})`;
      }
    }

    return null;
  }

  function collectEdits(node: Node, edits: TextEdit[]): void {
    node.forEachChild((child) => {
      if (isCallExpression(child)) {
        const rewritten = tryRewriteCall(child);
        if (rewritten !== null) {
          edits.push({ start: skipTrivia(text, child.pos), end: child.end, text: rewritten });
          return;
        }
      }
      collectEdits(child, edits);
    });
  }

  const edits: TextEdit[] = [];
  collectEdits(sourceFile, edits);

  if (!needsRuntimeImport && codecDecls.length === 0 && edits.length === 0) {
    return { code: text, changed: false };
  }

  let insertPos = 0;
  for (const stmt of sourceFile.statements) {
    if (isImportDeclaration(stmt)) insertPos = stmt.end;
    else break;
  }

  const importLine = `import * as __rs from ${JSON.stringify(structImportPath)};`;
  const headerLines: string[] = options.staticHermes
    ? [importLine, "const __reaktor_shermes_typed = true;", ...shermesDecls, ...codecDecls]
    : [importLine, ...codecDecls];
  const headerBlock = `\n${headerLines.join("\n")}\n`;

  const prefix = applyTextEdits(text, 0, insertPos, edits.filter((e) => e.end <= insertPos));
  const suffix = applyTextEdits(text, insertPos, text.length, edits.filter((e) => e.start >= insertPos));
  const strictPrefix = options.staticHermes && !prefix.trimStart().startsWith('"use strict"') && !prefix.trimStart().startsWith("'use strict'")
    ? `"use strict";\n`
    : "";

  return {
    code: `${strictPrefix}${prefix}${headerBlock}${suffix}`,
    changed: true,
  };
}

/** Resolves the native Go TypeScript 7 (`tsgo`) CLI binary. */
export function resolveGoTscBinary(fromDir = process.cwd()): string {
  const localRequire = createRequire(path.join(fromDir, "package.json"));
  const selfRequire = createRequire(import.meta.url);
  const candidates = [
    () => localRequire.resolve("typescript-native/package.json"),
    () => localRequire.resolve("typescript/package.json"),
    () => selfRequire.resolve("typescript-native/package.json"),
    () => selfRequire.resolve("typescript/package.json"),
  ];
  for (const resolvePkg of candidates) {
    try {
      const pkgPath = resolvePkg();
      const pkg = JSON.parse(fs.readFileSync(pkgPath, "utf8")) as { version?: string };
      const major = Number.parseInt((pkg.version ?? "0").split(".")[0], 10);
      if (major >= 7) {
        const bin = path.join(path.dirname(pkgPath), "bin", "tsc");
        if (fs.existsSync(bin)) return bin;
      }
    } catch {
      // Try next candidate
    }
  }
  throw new Error("@reaktor/compiler requires TypeScript 7+ native Go compiler (`typescript@7` or `typescript-native`)");
}

function commonDirectory(filePaths: readonly string[]): string {
  const dirs = filePaths.map((f) => path.dirname(path.resolve(f)).split(path.sep));
  let prefix = dirs[0] ?? [];
  for (let i = 1; i < dirs.length; i++) {
    let j = 0;
    while (j < prefix.length && j < dirs[i].length && prefix[j] === dirs[i][j]) j++;
    prefix = prefix.slice(0, j);
  }
  const joined = prefix.join(path.sep);
  return joined || path.sep;
}

function toReaktorDiagnostic(d: Diagnostic): ReaktorDiagnostic {
  const start = d.pos;
  const end = (d as { end?: number }).end;
  return {
    code: d.code,
    messageText: d.text,
    file: d.fileName,
    pos: start,
    length: start !== undefined && end !== undefined ? Math.max(0, end - start) : undefined,
  };
}

function findNodeModulesDir(startDir: string): string | undefined {
  let cur = path.resolve(startDir);
  while (true) {
    const candidate = path.join(cur, "node_modules");
    if (fs.existsSync(candidate)) return candidate;
    const parent = path.dirname(cur);
    if (parent === cur) return undefined;
    cur = parent;
  }
}

/**
 * Emits a Static Hermes (`shermes -typed`) typed module wrapper around compiled codecs,
 * pinning fixed-offset `DataView` / `Uint8Array` views and avoiding dynamic property lookup
 * so Static Hermes compiles struct codecs directly to native C/LLVM machine code.
 */
export function compileForStaticHermes(
  entryFiles: string[],
  outDir: string,
  options: Omit<ReaktorCompilerOptions, "staticHermes"> = {},
): ReaktorEmitResult {
  return compileTypeScriptFiles(entryFiles, outDir, { ...options, staticHermes: true });
}

/**
 * Compiles TypeScript entry files with the native Go TypeScript 7 compiler (`tsgo`):
 * 1. Type-checks original source files via the Go compiler's synchronous API (`typescript/unstable/sync`).
 * 2. Expands `Struct.*` and `Service.*` macros via Go `Checker` type closure analysis.
 * 3. Emits JavaScript to `outDir` using the native Go `tsc` binary.
 */
export function compileTypeScriptFiles(
  entryFiles: string[],
  outDir: string,
  options: ReaktorCompilerOptions = {},
): ReaktorEmitResult {
  if (entryFiles.length === 0) {
    return { emitSkipped: false, diagnostics: [], emittedFiles: [] };
  }
  const absEntries = entryFiles.map((f) => path.resolve(f));
  const absOutDir = path.resolve(outDir);
  const cwd = commonDirectory(absEntries);

  const api = new API({ cwd });
  let diagnostics: ReaktorDiagnostic[] = [];
  const transformedByFile = new Map<string, string>();
  const allLocalSourceFiles = new Set<string>(absEntries);
  let resolvedTsconfigPath: string | undefined = options.tsconfig ? path.resolve(options.tsconfig) : undefined;

  try {
    const snapshot = options.tsconfig
      ? api.updateSnapshot({ openProjects: [path.resolve(options.tsconfig)] })
      : api.updateSnapshot({ openFiles: absEntries });
    try {
      const seenProjects = new Set<Project>();
      for (const entry of absEntries) {
        const project = options.tsconfig
          ? snapshot.getProject(path.resolve(options.tsconfig)) ?? snapshot.getDefaultProjectForFile(entry)
          : snapshot.getDefaultProjectForFile(entry);
        if (!project) {
          throw new Error(`@reaktor/compiler: Go TypeScript compiler did not resolve a project for ${entry}`);
        }
        seenProjects.add(project);
        if (!resolvedTsconfigPath && project.configFileName && fs.existsSync(project.configFileName)) {
          resolvedTsconfigPath = path.resolve(project.configFileName);
        }
      }

      for (const project of seenProjects) {
        const localFiles = project.program
          .getSourceFileNames()
          .filter((f) => !f.includes(`${path.sep}node_modules${path.sep}`) && !f.endsWith(".d.ts"));
        for (const file of localFiles) {
          allLocalSourceFiles.add(path.resolve(file));
          if (!options.skipTypeCheck) {
            const fileDiags = [
              ...project.program.getSyntacticDiagnostics(file),
              ...project.program.getSemanticDiagnostics(file),
            ];
            for (const d of fileDiags) diagnostics.push(toReaktorDiagnostic(d));
          }
        }
        if (diagnostics.length > 0) continue;

        for (const file of localFiles) {
          const sf = project.program.getSourceFile(file);
          if (!sf) continue;
          const res = transformSourceFileWithTsGo(project, sf, options);
          if (res.changed) transformedByFile.set(path.resolve(file), res.code);
        }
      }
    } finally {
      snapshot.dispose();
    }
  } finally {
    api.close();
  }

  if (diagnostics.length > 0) {
    return { emitSkipped: true, diagnostics };
  }

  const localList = Array.from(allLocalSourceFiles);
  const rootDir = commonDirectory(localList);
  const stageDir = fs.mkdtempSync(path.join(os.tmpdir(), "reaktor-tsgo-"));
  try {
    const nodeModules = findNodeModulesDir(rootDir);
    if (nodeModules) {
      fs.symlinkSync(nodeModules, path.join(stageDir, "node_modules"), "dir");
    }
    for (const absFile of localList) {
      const rel = path.relative(rootDir, absFile);
      const stagedPath = path.join(stageDir, rel);
      fs.mkdirSync(path.dirname(stagedPath), { recursive: true });
      const rewritten = transformedByFile.get(absFile);
      if (rewritten !== undefined) {
        fs.writeFileSync(stagedPath, rewritten, "utf8");
      } else {
        fs.copyFileSync(absFile, stagedPath);
      }
    }

    const stagedEntries = absEntries.map((f) => path.relative(rootDir, f));
    const tsconfigPath = path.join(stageDir, "tsconfig.reaktor.json");
    const stagedConfig: Record<string, unknown> = {
      ...(resolvedTsconfigPath ? { extends: resolvedTsconfigPath } : {}),
      compilerOptions: {
        ...(resolvedTsconfigPath
          ? {}
          : {
              target: "ES2022",
              module: "ESNext",
              moduleResolution: "Bundler",
              strict: true,
              esModuleInterop: true,
            }),
        noEmit: false,
        emitDeclarationOnly: false,
        // Stage 1 already ran strict semantic & syntactic diagnostics against the consumer's
        // tsconfig via tsgo's Checker; Stage 2 lowers Struct/Service macros to runtime JS codegen,
        // so Stage 3 preserves the consumer's emit options (target, module, jsx, sourceMap, etc.)
        // while skipping re-typechecking of the lowered runtime codec helpers.
        noCheck: true,
        skipLibCheck: true,
        rootDir: ".",
        outDir: absOutDir,
        rewriteRelativeImportExtensions: true,
        listEmittedFiles: true,
      },
      files: stagedEntries,
      include: [],
      exclude: [],
    };
    fs.writeFileSync(tsconfigPath, JSON.stringify(stagedConfig, null, 2), "utf8");

    const tscBin = resolveGoTscBinary(rootDir);
    const stdout = execFileSync(process.execPath, [tscBin, "--project", tsconfigPath], {
      cwd: stageDir,
      encoding: "utf8",
      stdio: "pipe",
    });

    const emittedFiles = stdout
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.startsWith("TSFILE:"))
      .map((line) => path.resolve(line.slice("TSFILE:".length).trim()));
    return { emitSkipped: false, diagnostics: [], emittedFiles };
  } catch (err) {
    const stderr = (err as { stderr?: Buffer | string; stdout?: Buffer | string }).stderr?.toString() ?? "";
    const stdout = (err as { stdout?: Buffer | string }).stdout?.toString() ?? "";
    const detail = (stderr || stdout || (err instanceof Error ? err.message : String(err))).trim();
    return {
      emitSkipped: true,
      diagnostics: [{ code: -1, messageText: `tsgo emit failed: ${detail}` }],
    };
  } finally {
    fs.rmSync(stageDir, { recursive: true, force: true });
  }
}
