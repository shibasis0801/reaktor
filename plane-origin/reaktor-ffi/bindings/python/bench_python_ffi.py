import ctypes
import json
import os
import struct
import sys
import time

sys.path.insert(0, os.environ.get("RFFI_PYEXT_DIR", "."))
import rffi_pyext  # noqa: E402


def make_rstr_block(vals):
    buf = bytearray(64 + len(vals) * 8)
    struct.pack_into("<IHHIIII", buf, 0, 0x52535452, 4, 64, 0, len(buf), 64, 0)
    struct.pack_into("<I", buf, 24, 64)
    struct.pack_into("<I", buf, 32, len(vals) * 8)
    for i, v in enumerate(vals):
        struct.pack_into("<q", buf, 64 + i * 8, v)
    return buf


def main():
    rt = rffi_pyext.runtime_create()
    req = make_rstr_block([10, 20, 30, 40])
    resp = bytearray(128)
    n = rffi_pyext.call_sync(rt, 2, req, resp)
    assert n == 72, f"unexpected len {n}"
    val = struct.unpack_from("<q", resp, 64)[0]
    assert val == 100, f"unexpected val {val}"

    # Warmup
    for _ in range(10_000):
        rffi_pyext.call_sync(rt, 2, req, resp)

    # 1. Py_buffer + METH_FASTCALL single call
    iters = 300_000
    t0 = time.perf_counter_ns()
    chk1 = 0
    for _ in range(iters):
        r = rffi_pyext.call_sync(rt, 2, req, resp)
        chk1 += r
    t1 = time.perf_counter_ns()
    pybuf_ns = (t1 - t0) / iters

    # 2. Py_buffer batched call (64 items)
    batch_n = 64
    req_slab = bytearray(req) * batch_n
    resp_slab = bytearray(batch_n * 80)
    b_iters = 20_000
    t0 = time.perf_counter_ns()
    for _ in range(b_iters):
        rc = rffi_pyext.batch_call_uniform(rt, 2, batch_n, 96, req_slab, resp_slab)
        assert rc == 0
    t1 = time.perf_counter_ns()
    batch_ns = (t1 - t0) / (b_iters * batch_n)
    assert struct.unpack_from("<q", resp_slab, 64)[0] == 100

    # 3. ctypes baseline
    lib = ctypes.CDLL(os.environ["RFFI_NATIVE_LIB"])
    lib.rffi_call_sync_len.argtypes = [
        ctypes.c_uint64, ctypes.c_uint32, ctypes.c_char_p, ctypes.c_uint32, ctypes.c_char_p, ctypes.c_uint32
    ]
    lib.rffi_call_sync_len.restype = ctypes.c_int32
    c_req = bytes(req)
    c_resp = ctypes.create_string_buffer(128)
    c_iters = 100_000
    t0 = time.perf_counter_ns()
    chk_c = 0
    for _ in range(c_iters):
        chk_c += lib.rffi_call_sync_len(rt, 2, c_req, 96, c_resp, 128)
    t1 = time.perf_counter_ns()
    ctypes_ns = (t1 - t0) / c_iters

    # 4. JSON serialize/deserialize baseline
    obj = {"a": 10, "b": 20, "c": 30, "d": 40}
    j_iters = 100_000
    t0 = time.perf_counter_ns()
    chk_j = 0
    for _ in range(j_iters):
        raw = json.dumps(obj)
        d = json.loads(raw)
        out = json.dumps({"sum": d["a"] + d["b"] + d["c"] + d["d"]})
        chk_j += json.loads(out)["sum"]
    t1 = time.perf_counter_ns()
    json_ns = (t1 - t0) / j_iters

    print(
        f"PYTHON_TIER1 pybuf_ns={pybuf_ns:.2f} batch64_ns={batch_ns:.2f} "
        f"ctypes_ns={ctypes_ns:.2f} json_ns={json_ns:.2f} "
        f"speedup_vs_json={json_ns/pybuf_ns:.1f}x batch_speedup={json_ns/batch_ns:.1f}x "
        f"chk={chk1}:{chk_c}:{chk_j}"
    )
    rffi_pyext.runtime_close(rt)


if __name__ == "__main__":
    main()
