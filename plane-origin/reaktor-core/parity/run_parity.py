#!/usr/bin/env python3
"""Parity lock for libreaktor_core: the spec oracle, the C11 ABI and both Kotlin cores answer alike."""

import random
import sys
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(MODULE / "parity"))
import dualstack  # noqa: E402

MASK = (1 << 64) - 1
LONG_MAX = (1 << 63) - 1
INT_MAX = (1 << 31) - 1


def units(text):
    raw = text.encode("utf-16-le", "surrogatepass")
    return [int.from_bytes(raw[at:at + 2], "little") for at in range(0, len(raw), 2)]


def hex16(code_units):
    return "".join(f"{unit:04x}" for unit in code_units) or "-"


def hex8(data):
    return data.hex() or "-"


class Oracle:
    def __init__(self, spec):
        self.spec = spec
        self.truths = spec["truthClasses"]
        healthy = set(spec["truthLattice"]["provesHealth"])
        order = [t for t in self.truths if t in healthy] + [t for t in self.truths if t not in healthy]
        self.ranks = [order.index(t) for t in self.truths]
        ids = spec["stableId"]
        self.lanes = [tuple(int(lane[key], 16) for key in ("seed", "addend", "multiplier")) for lane in ids["lanes"]]
        self.most = (int(ids["mostSignificant"]["clear"], 16), int(ids["mostSignificant"]["set"], 16))
        self.least = (int(ids["leastSignificant"]["clear"], 16), int(ids["leastSignificant"]["set"], 16))
        self.node_space = units(ids["nodeNamespace"])
        self.terminator = ord(ids["namespaceTerminator"])
        self.dot = ord(ids["pathSeparator"])
        self.max_counter = spec["clock"]["maxCounter"]

    def rank(self, truth):
        return str(self.ranks[truth]) if 0 <= truth < len(self.truths) else "invalid"

    def join(self, first, second):
        if not (0 <= first < len(self.truths) and 0 <= second < len(self.truths)):
            return "invalid"
        return str(second if self.ranks[second] > self.ranks[first] else first)

    def weakest(self, classes):
        if any(not 0 <= truth < len(self.truths) for truth in classes):
            return "invalid"
        if not classes:
            return str(self.truths.index(self.spec["truthLattice"]["emptyJoin"]))
        return str(max(classes, key=lambda truth: self.ranks[truth]))

    def hash(self, code_units):
        halves = []
        for seed, addend, multiplier in self.lanes:
            value = seed
            for unit in code_units:
                value = ((value ^ ((unit + addend) & MASK)) * multiplier) & MASK
            halves.append(value)
        most = (halves[0] & self.most[0]) | self.most[1]
        least = (halves[1] & self.least[0]) | self.least[1]
        return f"{most:016x}"[:8] + "-" + f"{most:016x}"[8:12] + "-" + f"{most:016x}"[12:] + \
            "-" + f"{least:016x}"[:4] + "-" + f"{least:016x}"[4:]

    def uuid(self, space, name):
        if not space or space[-1] != self.terminator:
            return "invalid"
        return self.hash(space + name)

    def trim(self, code_units):
        start, end = 0, len(code_units)
        while start < end and code_units[start] == self.dot:
            start += 1
        while end > start and code_units[end - 1] == self.dot:
            end -= 1
        return code_units[start:end]

    def node(self, parent, name):
        path, leaf = self.trim(parent), self.trim(name)
        joined = path + [self.dot] + leaf if path and leaf else path + leaf
        return self.hash(self.node_space + joined)

    def valid(self, wall, counter):
        return 0 <= wall <= LONG_MAX and 0 <= counter <= self.max_counter

    def carry(self, wall, counter):
        if counter <= self.max_counter:
            return f"{wall} {counter}"
        return "invalid" if wall == LONG_MAX else f"{wall + 1} 0"

    def next(self, wall, counter, now):
        if not self.valid(wall, counter):
            return "invalid"
        time = max(now, 0)
        return f"{time} 0" if time > wall else self.carry(wall, counter + 1)

    def observe(self, wall, counter, remote_wall, remote_counter, now, drift):
        if not (self.valid(wall, counter) and self.valid(remote_wall, remote_counter)) or drift < 0:
            return "invalid"
        time = max(now, 0)
        if remote_wall > time and remote_wall - time > drift:
            return "rejected"
        top = max(wall, remote_wall, time)
        if top == wall and top == remote_wall:
            return self.carry(top, max(counter, remote_counter) + 1)
        if top == wall:
            return self.carry(top, counter + 1)
        return self.carry(top, remote_counter + 1) if top == remote_wall else f"{top} 0"

    def compare(self, wall, counter, other_wall, other_counter):
        if not (self.valid(wall, counter) and self.valid(other_wall, other_counter)):
            return "invalid"
        left, right = (wall, counter), (other_wall, other_counter)
        return str((left > right) - (left < right))


WORDS = ["app", "session", "feed", "profile", "naïve", "日本", "\U0001F680x", "", ".", "..a.", "x.y"]


def text(rng, lone_surrogates):
    pieces = [rng.choice(WORDS) for _ in range(rng.randrange(0, 4))]
    if lone_surrogates and rng.random() < 0.15:
        pieces.insert(rng.randrange(0, len(pieces) + 1), rng.choice(["\ud800", "\udfff", "\udc00a"]))
    joined = rng.choice([".", "", "/"]).join(pieces)
    return ("." * rng.randrange(0, 3)) + joined + ("." * rng.randrange(0, 2))


def utf8(rng):
    if rng.random() < 0.2:
        return rng.choice([b"\xed\xa0\x80", b"\xc0\xaf", b"\xf4\x90\x80\x80", b"a\x80", b"\xe2\x82", b"\xff"])
    return text(rng, False).encode("utf-8")


def truth_rows(oracle, rng):
    for truth in list(range(10)) + [4294967295]:
        yield f"rank {truth}", oracle.rank(truth)
    for first in range(10):
        for second in range(10):
            yield f"join {first} {second}", oracle.join(first, second)
    for _ in range(150):
        classes = [rng.randrange(0, 9) for _ in range(rng.randrange(0, 6))]
        if rng.random() < 0.03:
            classes.append(9)
        yield f"weakest {','.join(map(str, classes)) or '-'}", oracle.weakest(classes)


def identity_rows(oracle, rng):
    spaces = ["reaktor.node:", "reaktor.actor:", "r:", ":", "", "reaktor.node", "é:"]
    for _ in range(220):
        space, name = units(rng.choice(spaces)), units(text(rng, True))
        yield f"uuid {hex16(space)} {hex16(name)}", oracle.uuid(space, name)
    for _ in range(120):
        space = rng.choice(spaces).encode("utf-8")
        name = utf8(rng)
        yield f"uuid8 {hex8(space)} {hex8(name)}", utf8_answer(oracle.uuid, space, name)
    for _ in range(220):
        parent, name = units(text(rng, True)), units(text(rng, True))
        yield f"node {hex16(parent)} {hex16(name)}", oracle.node(parent, name)
    for _ in range(120):
        parent, name = utf8(rng), utf8(rng)
        yield f"node8 {hex8(parent)} {hex8(name)}", utf8_answer(oracle.node, parent, name)
    for _ in range(80):
        parent = oracle.node(units(text(rng, False)), units(text(rng, False)))
        name = units(text(rng, True))
        yield f"child {parent} {hex16(name)}", oracle.node(units(parent), name)


def utf8_answer(answer, first, second):
    try:
        return answer(units(first.decode("utf-8")), units(second.decode("utf-8")))
    except UnicodeDecodeError:
        return "invalid"


def clock_rows(oracle, rng):
    edge_walls = [0, 1, 999, 1_700_000_000_000, LONG_MAX - 1, LONG_MAX, -1]
    edge_counters = [0, 1, oracle.max_counter - 1, oracle.max_counter, oracle.max_counter + 1, INT_MAX]
    edge_nows = [-5, 0, 1, 998, 999, 1000, 1_700_000_000_000, LONG_MAX]

    def wall():
        return rng.choice(edge_walls) if rng.random() < 0.3 else rng.randrange(0, 5000)

    def counter():
        return rng.choice(edge_counters) if rng.random() < 0.3 else rng.randrange(0, 20)

    def now():
        return rng.choice(edge_nows) if rng.random() < 0.3 else rng.randrange(-10, 5000)

    for _ in range(150):
        w, c, n = wall(), counter(), now()
        yield f"next {w} {c} {n}", oracle.next(w, c, n)
    for _ in range(200):
        w, c, rw, rc, n = wall(), counter(), wall(), counter(), now()
        drift = rng.choice([-1, 0, 5, 300_000, LONG_MAX, rng.randrange(0, 3000)])
        yield f"observe {w} {c} {rw} {rc} {n} {drift}", oracle.observe(w, c, rw, rc, n, drift)
    for _ in range(80):
        w, c, ow, oc = wall(), counter(), wall(), counter()
        if rng.random() < 0.3:
            ow, oc = w, c
        yield f"compare {w} {c} {ow} {oc}", oracle.compare(w, c, ow, oc)


def oracle_rows(spec):
    oracle = Oracle(spec)
    rng = random.Random(0x5EC0DE)
    yield from truth_rows(oracle, rng)
    yield from identity_rows(oracle, rng)
    yield from clock_rows(oracle, rng)


def header_constants(spec):
    constants = {
        "RCORE_ABI_VERSION": spec["abiVersion"],
        "RCORE_SPEC_FINGERPRINT": dualstack.fingerprint(spec),
        "RCORE_TRUTH_COUNT": len(spec["truthClasses"]),
        "RCORE_CLOCK_MAX_COUNTER": spec["clock"]["maxCounter"],
    }
    constants.update({f"RCORE_{dualstack.constant(name)}": code for name, code in spec["statusCodes"].items()})
    constants.update({f"RCORE_TRUTH_{dualstack.constant(name)}": code for code, name in enumerate(spec["truthClasses"])})
    return constants


if __name__ == "__main__":
    dualstack.drive(MODULE, "core", oracle_rows, header_constants, __doc__)
