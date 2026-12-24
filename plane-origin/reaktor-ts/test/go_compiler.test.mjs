import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import {
  compileForStaticHermes,
  compileTypeScriptFiles,
  resolveGoTscBinary,
} from "../packages/compiler/src/index.ts";
import { createReaktorBundlerPlugin } from "../packages/compiler/src/unplugin.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");
const scoreAppTs = path.join(__dirname, "score_app.ts");

test("resolves the native Go TypeScript 7 compiler binary", () => {
  const tscBin = resolveGoTscBinary(rootDir);
  const version = execFileSync(process.execPath, [tscBin, "--version"], { encoding: "utf8" }).trim();
  assert.match(version, /^Version 7\./, `Expected TypeScript 7 Go compiler, got: ${version}`);
});

test("compileForStaticHermes emits typed layout constants via Go compiler", () => {
  const outDir = fs.mkdtempSync(path.join(os.tmpdir(), "reaktor-tsgo-shermes-"));
  try {
    const res = compileForStaticHermes([scoreAppTs], outDir, {
      structImportPath: "../packages/struct/src/index.js",
    });
    assert.equal(res.emitSkipped, false, JSON.stringify(res.diagnostics));
    assert.equal(res.diagnostics.length, 0);
    const js = fs.readFileSync(path.join(outDir, "test", "score_app.js"), "utf8");
    assert.match(js, /__reaktor_shermes_typed = true/);
    assert.match(js, /__sh_layout_ScoreReq/);
    assert.match(js, /__rstruct_codec_ScoreReq/);
  } finally {
    fs.rmSync(outDir, { recursive: true, force: true });
  }
});

test("createReaktorBundlerPlugin transforms Struct and Service macros with Go tsgo API", () => {
  const plugin = createReaktorBundlerPlugin({
    cwd: rootDir,
    structImportPath: "../packages/struct/src/index.js",
  });
  try {
    const src = fs.readFileSync(scoreAppTs, "utf8");
    const result = plugin.transform(src, scoreAppTs);
    assert.ok(result !== null, "Expected plugin transform output");
    assert.match(result.code, /import \* as __rs from "\.\.\/packages\/struct\/src\/index\.js";/);
    assert.match(result.code, /__rstruct_codec_ScoreReq/);
    assert.match(result.code, /__rstruct_codec_ScoreResp/);
    assert.match(result.code, /__rs\.Struct\.encode\(resp\)/);
    assert.ok(!result.code.includes("Struct.codec<ScoreReq>()"), "Macro call must be lowered");
    assert.ok(!result.code.includes("Service.client<ScoreService>"), "Service.client macro must be lowered");
    assert.ok(!result.code.includes("Service.server<ScoreService>"), "Service.server macro must be lowered");
  } finally {
    plugin.close();
  }
});

test("Go compiler rejects semantic TypeScript errors before macro emit", () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "reaktor-tsgo-diag-"));
  try {
    const badFile = path.join(tmpDir, "bad.ts");
    fs.writeFileSync(badFile, "export const broken: number = 'not-a-number';\n", "utf8");
    const res = compileTypeScriptFiles([badFile], path.join(tmpDir, "out"));
    assert.equal(res.emitSkipped, true);
    assert.ok(res.diagnostics.length > 0, "Expected semantic diagnostic from Go compiler");
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("createReaktorBundlerPlugin analyzes live in-memory bundler code via virtual FS overlay (TS-1)", () => {
  const plugin = createReaktorBundlerPlugin({
    cwd: rootDir,
    structImportPath: "../packages/struct/src/index.js",
  });
  try {
    // 1. Supply modified in-memory code for an existing file on disk (added field).
    const diskSrc = fs.readFileSync(scoreAppTs, "utf8");
    const upstreamTransformed = diskSrc.replace(
      "export interface ScoreReq extends Struct {",
      "export interface ScoreReq extends Struct {\n  overlayField: number;",
    );
    assert.notEqual(upstreamTransformed, diskSrc, "Test fixture must differ from disk");
    const res = plugin.transform(upstreamTransformed, scoreAppTs);
    assert.ok(res !== null, "Expected transform result for modified in-memory code");
    assert.match(res.code, /"overlayField"/, "Macro lowering must see in-memory overlay, not stale disk text");

    // 2. Supply a pure virtual file path that does not exist on disk at all.
    const virtualPath = path.join(__dirname, "__virtual_only_reaktor_test__.ts");
    const virtualSrc = [
      `import { Struct, type i32 } from "../packages/struct/src/index.ts";`,
      `export interface VirtualMsg extends Struct { seq: i32; }`,
      `export const codec = Struct.codec<VirtualMsg>();`,
      "",
    ].join("\n");
    const vRes = plugin.transform(virtualSrc, virtualPath);
    assert.ok(vRes !== null, "Expected transform result for pure virtual module");
    assert.match(vRes.code, /__rstruct_codec_VirtualMsg/);
    assert.ok(!vRes.code.includes("Struct.codec<VirtualMsg>()"));
  } finally {
    plugin.close();
  }
});

test("compileTypeScriptFiles preserves consumer tsconfig emit options and reports exact TSFILE outputs (TS-2/TS-3)", () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "reaktor-tsgo-cfg-"));
  try {
    fs.symlinkSync(path.join(rootDir, "node_modules"), path.join(tmpDir, "node_modules"), "dir");
    const outDir = path.join(tmpDir, "dist");
    const consumerTsconfig = path.join(tmpDir, "tsconfig.consumer.json");
    fs.writeFileSync(
      consumerTsconfig,
      JSON.stringify(
        {
          extends: path.join(rootDir, "tsconfig.json"),
          compilerOptions: {
            sourceMap: true,
          },
          files: [scoreAppTs],
          include: [],
        },
        null,
        2,
      ),
      "utf8",
    );
    const res = compileTypeScriptFiles([scoreAppTs], outDir, {
      tsconfig: consumerTsconfig,
      structImportPath: "../packages/struct/src/index.js",
    });
    assert.equal(res.emitSkipped, false, JSON.stringify(res.diagnostics));
    assert.ok(Array.isArray(res.emittedFiles) && res.emittedFiles.length > 0);
    // Consumer sourceMap: true must be preserved by tsgo emit AND reported verbatim by --listEmittedFiles.
    const hasJs = res.emittedFiles.some((f) => f.endsWith(path.join("test", "score_app.js")));
    const hasMap = res.emittedFiles.some((f) => f.endsWith(path.join("test", "score_app.js.map")));
    assert.ok(hasJs, `Expected score_app.js in emittedFiles: ${JSON.stringify(res.emittedFiles)}`);
    assert.ok(hasMap, `Expected score_app.js.map in emittedFiles (consumer sourceMap preserved): ${JSON.stringify(res.emittedFiles)}`);
    for (const f of res.emittedFiles) {
      assert.ok(fs.existsSync(f), `Reported emitted file must exist on disk: ${f}`);
    }
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
