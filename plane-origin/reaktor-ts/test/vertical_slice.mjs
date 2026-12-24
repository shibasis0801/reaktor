import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { compileTypeScriptFiles } from "../packages/compiler/src/index.ts";
import { Struct } from "../packages/struct/src/index.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");
const outDir = path.join(rootDir, "dist-test");
fs.rmSync(outDir, { recursive: true, force: true });

// 1. Compile TypeScript source `test/score_app.ts` using @reaktor/compiler AST transformer!
const scoreAppTs = path.join(__dirname, "score_app.ts");
const emitRes = compileTypeScriptFiles([scoreAppTs], outDir, {
  structImportPath: "../packages/struct/src/index.js",
});
const diags = emitRes.diagnostics ?? [];
if (diags.length > 0) {
  for (const d of diags) console.error("TS DIAG:", d.messageText);
  process.exit(1);
}
assert.equal(emitRes.emitSkipped, false, "TypeScript emit must succeed");

// 2. Load the compiled JS output (ZERO runtime reflection, pure DataView + BlockBuilder!)
const compiledAppPath = path.join(outDir, "test", "score_app.js");
const mod = await import(pathToFileURL(compiledAppPath).href);

// CLI modes for 3-language Kotlin <-> TypeScript <-> C++26 cross-process verification:
const cliMode = process.argv[2];
if (cliMode === "--call-tcp") {
  const port = Number(process.argv[3]);
  const resp = await mod.callScoreServer("127.0.0.1", port, mod.sampleScoreReq());
  console.log("TS_CALL_RESP=" + JSON.stringify(resp));
  process.exit(0);
}
if (cliMode === "--serve-tcp") {
  const port = Number(process.argv[3] ?? "0");
  const srv = await mod.startTsScoreServer(port);
  console.log("READY_PORT=" + srv.boundPort);
  process.stdin.resume();
  await new Promise((r) => process.stdin.once("end", r));
  await srv.close();
  process.exit(0);
}

const reqCodec = mod.getScoreReqCodec();
const respCodec = mod.getScoreRespCodec();
const tsReqFp = "0x" + reqCodec.fingerprint.toString(16).padStart(16, "0");
const tsRespFp = "0x" + respCodec.fingerprint.toString(16).padStart(16, "0");
console.log(`TS_FINGERPRINT_SCOREREQ=${tsReqFp}`);
console.log(`TS_FINGERPRINT_SCORERESP=${tsRespFp}`);

// 3. Round-trip + schema-less DynamicStruct check in TypeScript
const req = mod.sampleScoreReq();
const { bytes, decoded, dynamicJson } = mod.roundTripScoreReq(req);
assert.equal(decoded.userId, 42n);
assert.equal(decoded.weight, 1.5);
assert.equal(decoded.label, "checkout-flow-long-string");
assert.equal(decoded.count, 10);
assert.deepEqual(decoded.tags, ["fast", "verified", "multi-word-tag-string"]);
assert.deepEqual(decoded.primaryTag, { key: "region", priority: 7 });
assert.equal(decoded.scoresByRegion.in, 100.0);
assert.equal(decoded.scoresByRegion.us, 99.5);
assert.equal(decoded.tier, 2);

const dyn = Struct.open(bytes);
assert.equal(dyn.root.shapeName, "ScoreReq");
assert.equal(dyn.get("userId").asBigInt(), 42n);
assert.equal(dyn.get("primaryTag").get("key").asString(), "region");
assert.equal(dyn.get("primaryTag").get("priority").asNumber(), 7);
assert.equal(dyn.get("tags").get(1).asString(), "verified");
assert.ok(dynamicJson.includes('"checkout-flow-long-string"'));

// Optional absent test
const emptyReq = { ...req, primaryTag: undefined, tags: [], scoresByRegion: {} };
const emptyRt = mod.roundTripScoreReq(emptyReq);
assert.equal(emptyRt.decoded.primaryTag, undefined);
const emptyDyn = Struct.open(emptyRt.bytes);
assert.equal(emptyDyn.root.has("primaryTag"), false);
assert.equal(emptyDyn.get("primaryTag").isNull, true);

// 4. TS <-> TS Tier 3 TCP RPC via @reaktor/compiler ffiServer & ffiClient!
const tsServer = await mod.startTsScoreServer(0);
try {
  const rTs = await mod.callScoreServer("127.0.0.1", tsServer.boundPort, req);
  assert.equal(rTs.tag, "ts:checkout-flow-long-string");
  assert.equal(rTs.accepted, true);
  assert.ok(Math.abs(rTs.score - (1.5 * 10 + 7 + 199.5 * 0.01)) < 1e-9);
  const dynJson = await mod.callScoreServerDynamic("127.0.0.1", tsServer.boundPort, bytes);
  assert.ok(dynJson.includes('"tag":"ts:checkout-flow-long-string"'));
  console.log("[PASS] TS <-> TS @reaktor/compiler Struct (typed + bare Struct proxy) + FFI TCP RPC!");

  // 5. LIVE CROSS-LANGUAGE TEST: TypeScript <-> C++26 P2996 binary if present!
  const cppBin = process.env.CPP26_REFLECT_BIN;
  if (cppBin && fs.existsSync(cppBin)) {
    // 5a. Write TS-encoded Rev 4 ScoreReq to disk -> C++26 DynamicStruct & Verifier inspects it!
    const tmpBlock = path.join(outDir, "ts_req.rstruct");
    fs.writeFileSync(tmpBlock, bytes);
    const inspectOut = await runCmd(cppBin, ["--inspect-file", tmpBlock]);
    console.log("CPP26_INSPECT_TS_BLOCK:", inspectOut.trim());
    assert.ok(inspectOut.includes(`FP=${tsReqFp}`), `Fingerprint mismatch: ${inspectOut} vs ${tsReqFp}`);

    // 5b. C++26 client calls TS ffiServer over Tier 3 TCP!
    const cppCallOut = await runCmd(cppBin, ["--call-tcp", String(tsServer.boundPort)]);
    console.log("CPP26_CALLED_TS_SERVER:", cppCallOut.trim());
    assert.ok(cppCallOut.includes('"tag":"ts:checkout-flow-long-string"'));
    assert.ok(cppCallOut.includes('"accepted":true'));

    // 5c. Start C++26 P2996 server -> TS ffiClient calls C++26 over Tier 3 TCP!
    const cppSrv = spawn(cppBin, ["--serve-tcp", "0"], { stdio: ["pipe", "pipe", "inherit"] });
    const cppPort = await new Promise((resolve, reject) => {
      let buf = "";
      cppSrv.stdout.on("data", (d) => {
        buf += d.toString();
        const m = buf.match(/READY_PORT=(\d+)/);
        if (m) resolve(Number(m[1]));
      });
      cppSrv.once("error", reject);
    });
    try {
      const rCpp = await mod.callScoreServer("127.0.0.1", cppPort, req);
      console.log("TS_CALLED_CPP26_SERVER:", rCpp);
      assert.equal(rCpp.tag, "cpp26:checkout-flow-long-string");
      assert.equal(rCpp.accepted, true);
      assert.ok(Math.abs(rCpp.score - (1.5 * 10 + 7 + 199.5 * 0.01)) < 1e-9);
    } finally {
      cppSrv.stdin.end("\n");
      await new Promise((r) => cppSrv.once("exit", r));
    }
    console.log("[PASS] LIVE BIDIRECTIONAL TypeScript (@reaktor/compiler) <-> C++26 (P2996) RPC + BIT-IDENTICAL FINGERPRINT!");
  }
} finally {
  await tsServer.close();
}

function runCmd(cmd, args) {
  return new Promise((resolve, reject) => {
    const p = spawn(cmd, args, { stdio: ["ignore", "pipe", "pipe"] });
    let out = "", err = "";
    p.stdout.on("data", (d) => (out += d.toString()));
    p.stderr.on("data", (d) => (err += d.toString()));
    p.once("exit", (code) => {
      if (code === 0) resolve(out);
      else reject(new Error(`${cmd} ${args.join(" ")} failed (${code}): ${err}`));
    });
  });
}
