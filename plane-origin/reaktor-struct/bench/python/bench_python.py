import array
from dataclasses import dataclass
import json
import os
import struct
import sys
import time

# Add official FlatBuffers Python runtime and generated schemas
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "gen", "python"))
sys.path.insert(0, os.path.normpath(os.path.join(ROOT, "..", "..", "..", ".github_modules", "flatbuffers", "python")))

import flatbuffers
from bench.fb import Person as FbPersonMod
from bench.fb import PersonList as FbPersonListMod
import person_pb2
import orjson
import rs_pyext

FIRST_NAMES = [
    "Asha", "Ravi", "Meera", "Kabir", "Ananya", "Vikram", "Ishaan", "Priya",
    "Arjun", "Devika", "Rohan", "Sanjana", "Nikhil", "Tara", "Yusuf", "Zoya",
]

@dataclass(slots=True)
class PersonObj:
    id: int
    score: float
    balance: float
    age: int
    level: int
    active: bool
    name: str
    email: str

class XorShift32:
    __slots__ = ("s",)
    def __init__(self, seed: int):
        self.s = seed & 0xFFFFFFFF
    def next(self) -> int:
        x = self.s
        x = (x ^ ((x << 13) & 0xFFFFFFFF)) & 0xFFFFFFFF
        x = (x ^ (x >> 17)) & 0xFFFFFFFF
        x = (x ^ ((x << 5) & 0xFFFFFFFF)) & 0xFFFFFFFF
        self.s = x
        return x

def make_people(n: int) -> list[PersonObj]:
    rng = XorShift32(42)
    out = []
    for i in range(n):
        r1 = rng.next()
        r2 = rng.next()
        r3 = rng.next()
        r4 = rng.next()
        pid = 1000000000000 + i * 7919
        score = (r1 % 100000) / 1000.0
        balance = (r2 % 10000000) / 100.0
        age = 18 + (r3 % 63)
        level = (r3 >> 8) % 10
        active = ((r3 >> 16) % 10) < 7
        first = FIRST_NAMES[r4 & 15]
        if ((r4 >> 4) & 3) != 0:
            name = f"{first} {chr(65 + ((r4 >> 6) % 26))}"
        else:
            name = first
        lower = chr(ord(first[0]) + 32) + first[1:]
        email = f"{lower}{(r4 >> 12) % 100000}@example.com"
        out.append(PersonObj(pid, score, balance, age, level, active, name, email))
    return out

def make_perm(n: int) -> list[int]:
    perm = list(range(n))
    rng = XorShift32(7)
    for i in range(n, 1, -1):
        j = rng.next() % i
        perm[i - 1], perm[j] = perm[j], perm[i - 1]
    return perm

def id_mix(pid: int) -> int:
    return ((pid & 0xFFFFFFFF) ^ (pid >> 32)) & 0xFFFF

def score_check(s: float) -> int:
    return int(round(s * 1000.0))

RS_ARRAY_HDR = 64
RS_ROWS_OFF = 72
RS_ROW_STRIDE = 72
PACK_HDR = struct.Struct("<8sHHIIQIIIIII")
PACK_ROW_PREFIX = struct.Struct("<qddiiB7x")
PACK_U32 = struct.Struct("<I")
PACK_U64 = struct.Struct("<Q")
PACK_SCORE_AGE = struct.Struct("<d8xi")
PACK_LEVEL_ACTIVE = struct.Struct("<iB")
PACK_ID = struct.Struct("<q")
PACK_STR16_META = struct.Struct("<I8xI")
PACK_STR16_WORDS = struct.Struct("<QQ")
PACK_AGE = struct.Struct("<i")
PACK_SCORE = struct.Struct("<d")

def rs_build(buf: bytearray, src: list[PersonObj]) -> int:
    n = len(src)
    buf[0:RS_ROWS_OFF] = b"\x00" * RS_ROWS_OFF
    buf[0:8] = b"RKSTRUCT"
    struct.pack_into("<IIII", buf, 24, 5, 1, RS_ROWS_OFF >> 3, 0)
    struct.pack_into("<I", buf, 40, 1)
    struct.pack_into("<II", buf, RS_ARRAY_HDR, n, n)

    cur = (RS_ROWS_OFF + n * RS_ROW_STRIDE + 7) & ~7
    off = RS_ROWS_OFF
    pack_row = PACK_ROW_PREFIX.pack_into
    pack_u32 = PACK_U32.pack_into
    for p in src:
        pack_row(buf, off, p.id, p.score, p.balance, p.age, p.level, 1 if p.active else 0)
        nb = p.name.encode("utf-8")
        nl = len(nb)
        if nl <= 12:
            buf[off + 40 : off + 56] = b"\x00" * 16
            pack_u32(buf, off + 40, nl)
            buf[off + 44 : off + 44 + nl] = nb
        else:
            al = (nl + 7) & ~7
            pack_u32(buf, off + 40, nl)
            buf[off + 44 : off + 52] = nb[:8]
            pack_u32(buf, off + 52, cur >> 3)
            buf[cur : cur + nl] = nb
            if al > nl:
                buf[cur + nl : cur + al] = b"\x00" * (al - nl)
            cur += al

        eb = p.email.encode("utf-8")
        el = len(eb)
        if el <= 12:
            buf[off + 56 : off + 72] = b"\x00" * 16
            pack_u32(buf, off + 56, el)
            buf[off + 60 : off + 60 + el] = eb
        else:
            al = (el + 7) & ~7
            pack_u32(buf, off + 56, el)
            buf[off + 60 : off + 68] = eb[:8]
            pack_u32(buf, off + 68, cur >> 3)
            buf[cur : cur + el] = eb
            if al > el:
                buf[cur + el : cur + al] = b"\x00" * (al - el)
            cur += al
        off += RS_ROW_STRIDE
    PACK_U64.pack_into(buf, 16, cur)
    return cur

def rs_verify_py(mv: memoryview, total_bytes: int) -> int:
    if total_bytes < RS_ROWS_OFF or mv[0:8] != b"RKSTRUCT":
        return 1
    if PACK_U64.unpack_from(mv, 16)[0] != total_bytes:
        return 1
    n = PACK_U32.unpack_from(mv, RS_ARRAY_HDR)[0]
    rows_end = RS_ROWS_OFF + n * RS_ROW_STRIDE
    if rows_end > total_bytes:
        return 1
    heap_lo = (rows_end + 7) & ~7
    u32 = PACK_U32.unpack_from
    u64 = PACK_U64.unpack_from
    bad = 0
    off = RS_ROWS_OFF
    for _ in range(n):
        if (u64(mv, off + 32)[0] >> 1) != 0:
            bad = 1
        nl = u32(mv, off + 40)[0]
        if nl > 12:
            at = u32(mv, off + 52)[0] << 3
            if at < heap_lo or at + nl > total_bytes or u64(mv, off + 44)[0] != u64(mv, at)[0]:
                bad = 1
        el = u32(mv, off + 56)[0]
        if el > 12:
            at = u32(mv, off + 68)[0] << 3
            if at < heap_lo or at + el > total_bytes or u64(mv, off + 60)[0] != u64(mv, at)[0]:
                bad = 1
        off += RS_ROW_STRIDE
    return bad

def run_bench(target: str, fmt: str, op: str, n: int, nbytes: int, fn):
    check = fn()
    t0 = time.perf_counter_ns()
    while time.perf_counter_ns() - t0 < 20_000_000:
        fn()
    reps = 1
    while True:
        s = time.perf_counter_ns()
        for _ in range(reps):
            fn()
        if time.perf_counter_ns() - s >= 20_000_000 or reps >= (1 << 18):
            break
        reps <<= 1
    samples = []
    for _ in range(11):
        s = time.perf_counter_ns()
        for _ in range(reps):
            fn()
        samples.append((time.perf_counter_ns() - s) / (reps * n))
    samples.sort()
    print(f"RESULT,{target},python,{fmt},{op},{n},{samples[0]:.3f},{samples[5]:.3f},{nbytes},{check}", flush=True)

def run_size(target: str, n: int):
    src = make_people(n)
    perm = make_perm(n)
    perm_arr = array.array("I", perm)
    key_str = "Asha K"
    key_bytes = struct.pack("<I12s", 6, b"Asha K")
    k0, k1 = PACK_STR16_WORDS.unpack(key_bytes)

    # 1. RAW PYTHON (@dataclass(slots=True))
    nat = [PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email) for p in src]
    est_bytes = n * 96
    run_bench(target, "raw-python", "scan", n, est_bytes,
              lambda: score_check(sum(p.score + p.age for p in nat)))
    run_bench(target, "raw-python", "filter", n, est_bytes,
              lambda: sum(1 for p in nat if p.active and p.level > 5))
    def raw_random():
        c = 0
        for idx in perm:
            p = nat[idx]
            c += ((p.id & 0xFFFFFFFF) ^ (p.id >> 32)) & 0xFFFF
            c += len(p.name) + ord(p.email[0])
        return c
    run_bench(target, "raw-python", "random", n, est_bytes, raw_random)
    run_bench(target, "raw-python", "name_eq", n, est_bytes,
              lambda: sum(1 for p in nat if p.name == key_str))
    def raw_update():
        for p in nat:
            p.age += 1
            p.score += 0.5
        return n
    run_bench(target, "raw-python", "update", n, est_bytes, raw_update)
    run_bench(target, "raw-python", "build", n, est_bytes,
              lambda: len([PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email) for p in src]))

    # 2a. REAKTOR-STRUCT (Pure Python memoryview + struct.unpack_from)
    rs_buf = bytearray(RS_ROWS_OFF + n * 144 + 4096)
    rs_bytes = rs_build(rs_buf, src)
    mv = memoryview(rs_buf)
    if n <= 200000:
        sa_unpack = PACK_SCORE_AGE.unpack_from
        la_unpack = PACK_LEVEL_ACTIVE.unpack_from
        id_unpack = PACK_ID.unpack_from
        sm_unpack = PACK_STR16_META.unpack_from
        sw_unpack = PACK_STR16_WORDS.unpack_from
        age_u, age_p = PACK_AGE.unpack_from, PACK_AGE.pack_into
        sc_u, sc_p = PACK_SCORE.unpack_from, PACK_SCORE.pack_into

        def rs_py_scan():
            s = 0.0
            for off in range(RS_ROWS_OFF, RS_ROWS_OFF + n * RS_ROW_STRIDE, RS_ROW_STRIDE):
                sc, ag = sa_unpack(mv, off + 8)
                s += sc + ag
            return score_check(s)
        def rs_py_filter():
            c = 0
            for off in range(RS_ROWS_OFF, RS_ROWS_OFF + n * RS_ROW_STRIDE, RS_ROW_STRIDE):
                lvl, act = la_unpack(mv, off + 28)
                if act and lvl > 5:
                    c += 1
            return c
        def rs_py_random():
            c = 0
            for idx in perm:
                off = RS_ROWS_OFF + idx * RS_ROW_STRIDE
                pid = id_unpack(mv, off)[0]
                nl = PACK_U32.unpack_from(mv, off + 40)[0]
                el, eref = sm_unpack(mv, off + 56)
                e0 = mv[off + 60] if el <= 12 else mv[eref << 3]
                c += (((pid & 0xFFFFFFFF) ^ (pid >> 32)) & 0xFFFF) + nl + e0
            return c
        def rs_py_name_eq():
            c = 0
            for off in range(RS_ROWS_OFF, RS_ROWS_OFF + n * RS_ROW_STRIDE, RS_ROW_STRIDE):
                w0, w1 = sw_unpack(mv, off + 40)
                if w0 == k0 and w1 == k1:
                    c += 1
            return c
        def rs_py_wire_scan():
            if rs_verify_py(mv, rs_bytes) != 0:
                return 0
            return rs_py_scan()
        def rs_py_update():
            for off in range(RS_ROWS_OFF, RS_ROWS_OFF + n * RS_ROW_STRIDE, RS_ROW_STRIDE):
                age_p(rs_buf, off + 24, age_u(mv, off + 24)[0] + 1)
                sc_p(rs_buf, off + 8, sc_u(mv, off + 8)[0] + 0.5)
            return n

        run_bench(target, "reaktor-struct", "scan", n, rs_bytes, rs_py_scan)
        run_bench(target, "reaktor-struct", "filter", n, rs_bytes, rs_py_filter)
        run_bench(target, "reaktor-struct", "random", n, rs_bytes, rs_py_random)
        run_bench(target, "reaktor-struct", "name_eq", n, rs_bytes, rs_py_name_eq)
        run_bench(target, "reaktor-struct", "verify", n, rs_bytes, lambda: rs_verify_py(mv, rs_bytes))
        run_bench(target, "reaktor-struct", "wire_scan", n, rs_bytes, rs_py_wire_scan)
        run_bench(target, "reaktor-struct", "build", n, rs_bytes, lambda: rs_build(rs_buf, src))
        rs_build(rs_buf, src)
        run_bench(target, "reaktor-struct", "update", n, rs_bytes, rs_py_update)

    # 2b. REAKTOR-STRUCT C-EXT (zero-copy Py_buffer over exact same bytearray!)
    rs_pyext.build(rs_buf, src)
    run_bench(target, "reaktor-struct-cext", "scan", n, rs_bytes, lambda: rs_pyext.scan(rs_buf, n))
    run_bench(target, "reaktor-struct-cext", "filter", n, rs_bytes, lambda: rs_pyext.filter(rs_buf, n))
    run_bench(target, "reaktor-struct-cext", "random", n, rs_bytes, lambda: rs_pyext.random(rs_buf, perm_arr, n))
    run_bench(target, "reaktor-struct-cext", "name_eq", n, rs_bytes, lambda: rs_pyext.name_eq(rs_buf, n, k0, k1))
    run_bench(target, "reaktor-struct-cext", "verify", n, rs_bytes, lambda: rs_pyext.verify(rs_buf, rs_bytes))
    run_bench(target, "reaktor-struct-cext", "wire_scan", n, rs_bytes, lambda: rs_pyext.wire_scan(rs_buf, rs_bytes))
    run_bench(target, "reaktor-struct-cext", "build", n, rs_bytes, lambda: rs_pyext.build(rs_buf, src))
    run_bench(target, "reaktor-struct-cext", "update", n, rs_bytes, lambda: rs_pyext.update(rs_buf, n))

    # 3. FLATBUFFERS (official flatc --python + flatbuffers 25.12.19 Python runtime)
    if n <= 20000:
        def build_fb() -> bytearray:
            b = flatbuffers.Builder(n * 128 + 1024)
            offs = []
            for p in src:
                nm = b.CreateString(p.name)
                em = b.CreateString(p.email)
                FbPersonMod.PersonStart(b)
                FbPersonMod.PersonAddId(b, p.id)
                FbPersonMod.PersonAddScore(b, p.score)
                FbPersonMod.PersonAddBalance(b, p.balance)
                FbPersonMod.PersonAddAge(b, p.age)
                FbPersonMod.PersonAddLevel(b, p.level)
                FbPersonMod.PersonAddActive(b, p.active)
                FbPersonMod.PersonAddName(b, nm)
                FbPersonMod.PersonAddEmail(b, em)
                offs.append(FbPersonMod.PersonEnd(b))
            FbPersonListMod.PersonListStartPeopleVector(b, n)
            for off in reversed(offs):
                b.PrependUOffsetTRelative(off)
            vec = b.EndVector()
            FbPersonListMod.PersonListStart(b)
            FbPersonListMod.PersonListAddPeople(b, vec)
            root = FbPersonListMod.PersonListEnd(b)
            b.Finish(root)
            return b.Output()

        fb_wire = build_fb()
        fb_bytes = len(fb_wire)
        fb_list = FbPersonListMod.PersonList.GetRootAs(fb_wire, 0)

        def fb_scan():
            s = 0.0
            for i in range(n):
                p = fb_list.People(i)
                s += p.Score() + p.Age()
            return score_check(s)
        def fb_filter():
            c = 0
            for i in range(n):
                p = fb_list.People(i)
                if p.Active() and p.Level() > 5:
                    c += 1
            return c
        def fb_random():
            c = 0
            for idx in perm:
                p = fb_list.People(idx)
                pid = p.Id()
                c += (((pid & 0xFFFFFFFF) ^ (pid >> 32)) & 0xFFFF) + len(p.Name()) + p.Email()[0]
            return c
        key_b = b"Asha K"
        def fb_name_eq():
            c = 0
            for i in range(n):
                if fb_list.People(i).Name() == key_b:
                    c += 1
            return c
        def fb_wire_scan():
            l2 = FbPersonListMod.PersonList.GetRootAs(fb_wire, 0)
            s = 0.0
            for i in range(n):
                p = l2.People(i)
                s += p.Score() + p.Age()
            return score_check(s)

        run_bench(target, "flatbuffers", "scan", n, fb_bytes, fb_scan)
        run_bench(target, "flatbuffers", "filter", n, fb_bytes, fb_filter)
        run_bench(target, "flatbuffers", "random", n, fb_bytes, fb_random)
        run_bench(target, "flatbuffers", "name_eq", n, fb_bytes, fb_name_eq)
        run_bench(target, "flatbuffers", "wire_scan", n, fb_bytes, fb_wire_scan)
        run_bench(target, "flatbuffers", "build", n, fb_bytes, lambda: len(build_fb()))

    # 4a. JSON (stdlib C _json)
    src_dicts = [
        {"id": p.id, "score": p.score, "balance": p.balance, "age": p.age,
         "level": p.level, "active": p.active, "name": p.name, "email": p.email}
        for p in src
    ]
    json_str = json.dumps(src_dicts, separators=(",", ":"))
    json_bytes = len(json_str)
    parsed_j = json.loads(json_str)

    run_bench(target, "json", "scan", n, json_bytes,
              lambda: score_check(sum(p["score"] + p["age"] for p in parsed_j)))
    run_bench(target, "json", "filter", n, json_bytes,
              lambda: sum(1 for p in parsed_j if p["active"] and p["level"] > 5))
    def j_random():
        c = 0
        for idx in perm:
            p = parsed_j[idx]
            pid = p["id"]
            c += (((pid & 0xFFFFFFFF) ^ (pid >> 32)) & 0xFFFF) + len(p["name"]) + ord(p["email"][0])
        return c
    run_bench(target, "json", "random", n, json_bytes, j_random)
    run_bench(target, "json", "name_eq", n, json_bytes,
              lambda: sum(1 for p in parsed_j if p["name"] == key_str))
    run_bench(target, "json", "decode", n, json_bytes, lambda: len(json.loads(json_str)))
    run_bench(target, "json", "wire_scan", n, json_bytes,
              lambda: score_check(sum(p["score"] + p["age"] for p in json.loads(json_str))))
    run_bench(target, "json", "build", n, json_bytes,
              lambda: len(json.dumps(src_dicts, separators=(",", ":"))))
    def j_update():
        for p in parsed_j:
            p["age"] += 1
            p["score"] += 0.5
        return n
    run_bench(target, "json", "update", n, json_bytes, j_update)

    # 4b. JSON (orjson 3.13.0 — Rust-backed fastest Python JSON)
    oj_bytes_buf = orjson.dumps(src_dicts)
    oj_bytes = len(oj_bytes_buf)
    run_bench(target, "json-orjson", "decode", n, oj_bytes, lambda: len(orjson.loads(oj_bytes_buf)))
    run_bench(target, "json-orjson", "wire_scan", n, oj_bytes,
              lambda: score_check(sum(p["score"] + p["age"] for p in orjson.loads(oj_bytes_buf))))
    run_bench(target, "json-orjson", "build", n, oj_bytes, lambda: len(orjson.dumps(src_dicts)))

    # 5. PROTOBUF (official protoc 36.2 + Google protobuf 7.36.2 upb C backend)
    def build_pb() -> bytes:
        lst = person_pb2.PersonList()
        for p in src:
            mp = lst.people.add()
            mp.id = p.id
            mp.score = p.score
            mp.balance = p.balance
            mp.age = p.age
            mp.level = p.level
            mp.active = p.active
            mp.name = p.name
            mp.email = p.email
        return lst.SerializeToString()

    pb_wire = build_pb()
    pb_bytes = len(pb_wire)
    pb_parsed = person_pb2.PersonList()
    pb_parsed.ParseFromString(pb_wire)

    run_bench(target, "protobuf", "scan", n, pb_bytes,
              lambda: score_check(sum(p.score + p.age for p in pb_parsed.people)))
    run_bench(target, "protobuf", "filter", n, pb_bytes,
              lambda: sum(1 for p in pb_parsed.people if p.active and p.level > 5))
    def pb_random():
        c = 0
        ppl = pb_parsed.people
        for idx in perm:
            p = ppl[idx]
            pid = p.id
            c += (((pid & 0xFFFFFFFF) ^ (pid >> 32)) & 0xFFFF) + len(p.name) + ord(p.email[0])
        return c
    run_bench(target, "protobuf", "random", n, pb_bytes, pb_random)
    run_bench(target, "protobuf", "name_eq", n, pb_bytes,
              lambda: sum(1 for p in pb_parsed.people if p.name == key_str))
    def pb_decode():
        lst = person_pb2.PersonList()
        lst.ParseFromString(pb_wire)
        return len(lst.people)
    def pb_wire_scan():
        lst = person_pb2.PersonList()
        lst.ParseFromString(pb_wire)
        return score_check(sum(p.score + p.age for p in lst.people))
    def pb_update():
        for p in pb_parsed.people:
            p.age += 1
            p.score += 0.5
        return n
    run_bench(target, "protobuf", "decode", n, pb_bytes, pb_decode)
    run_bench(target, "protobuf", "wire_scan", n, pb_bytes, pb_wire_scan)
    run_bench(target, "protobuf", "build", n, pb_bytes, lambda: len(build_pb()))
    run_bench(target, "protobuf", "update", n, pb_bytes, pb_update)

if __name__ == "__main__":
    target = sys.argv[1] if len(sys.argv) > 1 else "mac-python314"
    sizes = [int(x) for x in sys.argv[2:]] if len(sys.argv) > 2 else [256, 20000, 200000]
    for sz in sizes:
        run_size(target, sz)
