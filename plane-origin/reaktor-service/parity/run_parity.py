#!/usr/bin/env python3
"""Parity lock for libreaktor_service: the spec oracle, the C11 ABI and both Kotlin cores answer alike."""

import random
import sys
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(MODULE.parent / "reaktor-core" / "parity"))
import dualstack  # noqa: E402

UINT_MAX = 2**32 - 1
STATUSES = [0, 1, 99, 100, 199, 200, 204, 299, 300, 399, 400, 404, 408, 429, 499, 500, 501, 502, 503, 504, 599,
            600, 999, 65535, 2**31 - 1, 2**31, UINT_MAX]

NAMED_TEXTS = [
    "", "a", "foobar", "logs.tail", "test.fast.echo@1/ping", "reaktor.agent@2/turn.start", "café@1/menü",
    "日本語@3/検索", "chat@1/send 😀", "\u0080߿ࠀ퟿￿\U00010000\U0010ffff", "�",
]

MALFORMED = [
    "c080", "c1bf", "e09fbf", "f08fbfbf", "eda080", "edbfbf", "f4908080", "f5808080", "80", "bf", "ff", "fe",
    "e282", "f09080", "c241", "e228a1", "f0288cbc", "f09028bc", "61c3", "61eda080", "eda080edb080",
]


class Oracle:
    """The spec read literally: Python's strict UTF-8 codec, the FNV-1a recurrence and the tables as written."""

    def __init__(self, spec):
        self.basis = spec["opId"]["offsetBasis"]
        self.prime = spec["opId"]["prime"]
        self.refusals = set(spec["classification"]["refusals"])
        self.effects = spec["effects"]
        self.retriable = set(spec["retriableEffects"])
        self.needs_a_person = set(spec["mcp"]["needsAPerson"])
        self.exposures = list(spec["exposures"])
        self.kinds = list(spec["failureKinds"])

    def op_id(self, data):
        try:
            data.decode("utf-8", errors="strict")
        except UnicodeDecodeError:
            return "invalid"
        value = self.basis
        for byte in data:
            value = ((value ^ byte) * self.prime) % 2**32
        return f"{value:08x}"

    def classify(self, status):
        if 200 <= status <= 299:
            return "success"
        if status in self.refusals:
            return "failure"
        if 400 <= status <= 499:
            return "rejection"
        return "unknown"

    def retry(self, kind, status, not_executed, retriable):
        rules = {
            "Unavailable": status != 501 and (not_executed or retriable),
            "OutcomeUnknown": bool(retriable),
        }
        return "yes" if rules.get(kind, False) else "no"

    def admits(self, exposure, effect):
        if exposure == "Read":
            return effect in self.retriable
        if exposure == "Act":
            return effect not in self.needs_a_person
        return True

    def visibility(self, exposure, effect):
        if not self.admits(exposure, effect):
            return "refused"
        return {"Hidden": "unlisted", "Confirm": "confirmed"}.get(exposure, "callable")


def spelled(data):
    return data.hex() if data else "-"


def random_text(rng):
    planes = [(0x20, 0x7E), (0x80, 0x7FF), (0x800, 0xD7FF), (0xE000, 0xFFFF), (0x10000, 0x10FFFF)]
    points = []
    for _ in range(rng.randint(1, 24)):
        low, high = planes[rng.randrange(len(planes))] if rng.random() < 0.4 else planes[0]
        points.append(chr(rng.randint(low, high)))
    return "".join(points).encode("utf-8")


def mutated(rng, data):
    mutable = bytearray(data)
    for _ in range(rng.randint(1, 3)):
        choice = rng.randrange(3)
        if choice == 0 and mutable:
            mutable[rng.randrange(len(mutable))] = rng.randrange(256)
        elif choice == 1 and mutable:
            del mutable[rng.randrange(len(mutable))]
        else:
            mutable.insert(rng.randint(0, len(mutable)), rng.choice([0x80, 0xBF, 0xC0, 0xED, 0xF4, 0xF8, 0xFF]))
    return bytes(mutable)


def op_id_rows(oracle, rng):
    texts = [text.encode("utf-8") for text in NAMED_TEXTS] + [bytes.fromhex(hexed) for hexed in MALFORMED]
    for _ in range(300):
        valid = random_text(rng)
        texts += [valid, mutated(rng, valid)]
    texts += [bytes(rng.randrange(256) for _ in range(rng.randint(1, 12))) for _ in range(200)]
    return [(f"opid {spelled(data)}", oracle.op_id(data)) for data in texts]


def classify_rows(oracle):
    statuses = sorted(set(range(1024)) | set(STATUSES))
    return [(f"classify {status}", oracle.classify(status)) for status in statuses]


def retry_rows(oracle):
    return [
        (f"retry {kind} {status} {not_executed} {retriable}", oracle.retry(kind, status, not_executed, retriable))
        for kind in oracle.kinds
        for status in STATUSES
        for not_executed in (0, 1)
        for retriable in (0, 1)
    ]


def mcp_rows(oracle):
    return [
        (f"mcp {exposure} {effect}", oracle.visibility(exposure, effect))
        for exposure in oracle.exposures
        for effect in oracle.effects
    ]


def oracle_rows(spec):
    oracle = Oracle(spec)
    rng = random.Random(0x5E2C)
    return op_id_rows(oracle, rng) + classify_rows(oracle) + retry_rows(oracle) + mcp_rows(oracle)


def header_constants(spec):
    constants = {
        "RSERVICE_ABI_VERSION": spec["abiVersion"],
        "RSERVICE_SPEC_FINGERPRINT": dualstack.fingerprint(spec),
        "RSERVICE_FNV_OFFSET_BASIS": spec["opId"]["offsetBasis"],
        "RSERVICE_FNV_PRIME": spec["opId"]["prime"],
        "RSERVICE_EFFECT_COUNT": len(spec["effects"]),
    }
    constants.update({f"RSERVICE_{dualstack.constant(name)}": code for name, code in spec["statusCodes"].items()})
    groups = {
        "OUTCOME": spec["outcomes"],
        "KIND": spec["failureKinds"],
        "EFFECT": {name: code for code, name in enumerate(spec["effects"])},
        "EXPOSURE": spec["exposures"],
        "VISIBILITY": spec["visibilities"],
    }
    for prefix, group in groups.items():
        constants.update({f"RSERVICE_{prefix}_{dualstack.constant(name)}": code for name, code in group.items()})
    return constants


if __name__ == "__main__":
    dualstack.drive(MODULE, "service", oracle_rows, header_constants, __doc__)
