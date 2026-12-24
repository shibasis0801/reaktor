"use strict";

// Static Hermes (-typed -O) Tier-1 reaktor-ffi benchmark & parity verification.
// Compiles directly to native C/LLVM calling rffi_call_sync_len over c_ptr (zero JSI boxing!).

(function () {
  const _now_ns = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_now_ns(): c_double { throw 0; });
  const _alloc = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_alloc(bytes: c_int): c_ptr { throw 0; });
  const _free = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_free(p: c_ptr): void {});
  const _init = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_init(): c_int { throw 0; });
  const _close = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_close(): void {});
  const _write_rstr4 = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_write_rstr4(dst: c_ptr, cap: c_int, a: c_int, b: c_int, c: c_int, d: c_int): c_int { throw 0; });
  const _call_sync = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_call_sync(op_id: c_int, req: c_ptr, req_len: c_int, resp: c_ptr, resp_cap: c_int): c_int { throw 0; });
  const _fill_batch = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_fill_batch(req_slab: c_ptr, count: c_int, a: c_int, b: c_int, c: c_int, d: c_int): c_int { throw 0; });
  const _batch_64 = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_batch_64(req_slab: c_ptr, resp_slab: c_ptr, count: c_int): c_int { throw 0; });
  const _read_i64_lo = $SHBuiltin.extern_c({ include: "rffi_shermes.h" }, function rffi_sh_read_i64_lo(base: c_ptr, off: c_int): c_int { throw 0; });

  if (_init() !== 0) {
    print("FAIL: rffi_sh_init");
    return;
  }

  const req = _alloc(128);
  const resp = _alloc(128);
  const reqLen: number = _write_rstr4(req, 128, 10, 20, 30, 40);

  // Correctness check
  const n0: number = _call_sync(2, req, reqLen, resp, 128);
  const v0: number = _read_i64_lo(resp, 64);
  if (n0 !== 72 || v0 !== 100) {
    print("FAIL: expected 72/100 got " + String(n0) + "/" + String(v0));
    return;
  }

  // Warmup
  let sink: number = 0;
  for (let i = 0; i < 50000; i++) {
    const r = _call_sync(2, req, reqLen, resp, 128);
    sink = (sink + _read_i64_lo(resp, 64) + r) | 0;
  }

  // 1. Direct Static Hermes -typed c_ptr -> C++23 rffi_call_sync_len
  const ITERS: number = 1000000;
  let t0: number = _now_ns();
  let chk1: number = 0;
  for (let i = 0; i < ITERS; i++) {
    const r = _call_sync(2, req, reqLen, resp, 128);
    chk1 = (chk1 + _read_i64_lo(resp, 64) + r) | 0;
  }
  let t1: number = _now_ns();
  const rffiNs: number = (t1 - t0) / ITERS;

  // 2. Static Hermes -typed -> C++23 rffi_batch_call (64 items)
  const batchReq = _alloc(64 * 96);
  const batchResp = _alloc(64 * 80);
  _fill_batch(batchReq, 64, 10, 20, 30, 40);
  const BATCH_ITERS: number = 50000;
  const b0: number = _now_ns();
  let chk2: number = 0;
  for (let i = 0; i < BATCH_ITERS; i++) {
    chk2 = (chk2 + _batch_64(batchReq, batchResp, 64)) | 0;
  }
  const b1: number = _now_ns();
  const batchPerCallNs: number = (b1 - b0) / (BATCH_ITERS * 64);

  // 3. Legacy JS JSON stringify + parse round-trip baseline (simulating JSI JSON string bridge)
  const JSON_ITERS: number = 200000;
  const obj = { a: 10, b: 20, c: 30, d: 40 };
  let j0: number = _now_ns();
  let chk3: number = 0;
  for (let i = 0; i < JSON_ITERS; i++) {
    const s = JSON.stringify(obj);
    const parsed: any = JSON.parse(s);
    const out = JSON.stringify({ sum: (parsed.a | 0) + (parsed.b | 0) + (parsed.c | 0) + (parsed.d | 0) });
    const res: any = JSON.parse(out);
    chk3 = (chk3 + (res.sum | 0)) | 0;
  }
  let j1: number = _now_ns();
  const jsonNs: number = (j1 - j0) / JSON_ITERS;

  print("SHERMES_TIER1 rffi_cptr_ns=" + rffiNs.toFixed(2) +
        " batch64_ns=" + batchPerCallNs.toFixed(2) +
        " json_jsi_ns=" + jsonNs.toFixed(2) +
        " speedup=" + (jsonNs / rffiNs).toFixed(1) + "x" +
        " chk1=" + String(chk1) + " chk2=" + String(chk2) + " chk3=" + String(chk3) + " sink=" + String(sink));

  _free(batchResp);
  _free(batchReq);
  _free(resp);
  _free(req);
  _close();
})();
