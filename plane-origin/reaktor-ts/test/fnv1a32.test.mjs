// fnv1a32 parity: TypeScript opIds must equal the Kotlin, C++23 and Python ids bit for bit, which hash UTF-8 bytes
// and write a lone surrogate as U+FFFD. The golden rows are reaktor-service's parity vectors, the same rows the
// Kotlin and C++ cores are checked against.

import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { fnv1a32 } from "../packages/ffi/src/index.ts";

const here = path.dirname(fileURLToPath(import.meta.url));
const serviceVectors = path.resolve(here, "../../reaktor-service/parity/vectors.txt");
const strictUtf8 = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

function utf16Fnv(value) {
  let hash = 0x811c9dc5;
  for (let i = 0; i < value.length; i++) hash = Math.imul(hash ^ value.charCodeAt(i), 0x01000193);
  return hash >>> 0;
}

function opIdVectors() {
  return fs
    .readFileSync(serviceVectors, "utf8")
    .split("\n")
    .map((line) => line.match(/^opid (\S+) \| ([0-9a-f]{8})$/))
    .filter(Boolean)
    .map(([, hex, id]) => ({ hex, bytes: Buffer.from(hex === "-" ? "" : hex, "hex"), id: Number.parseInt(id, 16) }));
}

test("known texts hash to the FNV-1a reference values", () => {
  assert.equal(fnv1a32(""), 0x811c9dc5);
  assert.equal(fnv1a32("a"), 0xe40c292c);
  assert.equal(fnv1a32("foobar"), 0xbf9cf968);
});

test("every well-formed opid vector of reaktor-service hashes alike in TypeScript", () => {
  const vectors = opIdVectors();
  assert.ok(vectors.length >= 300, `only ${vectors.length} well-formed opid vectors in ${serviceVectors}`);
  const nonAscii = vectors.filter(({ bytes }) => bytes.some((byte) => byte >= 0x80));
  assert.ok(nonAscii.length >= 100, `only ${nonAscii.length} non-ASCII vectors`);
  for (const { hex, bytes, id } of vectors) {
    assert.equal(fnv1a32(strictUtf8.decode(bytes)), id, `opid ${hex}`);
  }
});

test("non-ASCII names hash their UTF-8 bytes, not UTF-16 code units", () => {
  assert.equal(fnv1a32("café@1/menü"), 0x99fd5eb6);
  assert.equal(fnv1a32("日本語@3/検索"), 0xfddea7e6);
  assert.equal(fnv1a32("chat@1/send 😀"), 0xc6159198);
  assert.notEqual(fnv1a32("café@1/menü"), utf16Fnv("café@1/menü"));
});

test("a lone surrogate hashes as the replacement character", () => {
  assert.equal(fnv1a32("�"), 0x03479c4a);
  assert.equal(fnv1a32("a\uD800b"), fnv1a32("a�b"));
  assert.equal(fnv1a32("\uDC00"), fnv1a32("�"));
  assert.equal(fnv1a32("x\uD83D"), fnv1a32("x�"));
  assert.equal(fnv1a32("\uDC00\uD800"), fnv1a32("��"));
});

test("ASCII ids match the older UTF-16 code-unit hash", () => {
  let seed = 0x5e2c;
  const next = (bound) => {
    seed = (Math.imul(seed, 1103515245) + 12345) >>> 0;
    return seed % bound;
  };
  for (let round = 0; round < 500; round++) {
    const text = String.fromCharCode(...Array.from({ length: next(40) }, () => 0x20 + next(0x5f)));
    assert.equal(fnv1a32(text), utf16Fnv(text), JSON.stringify(text));
  }
});
