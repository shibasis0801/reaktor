#!/usr/bin/env python3
"""Parity lock for libreaktor_state: the spec oracle, the C11 ABI and both Kotlin cores answer alike."""

import random
import sys
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(MODULE.parent / "reaktor-core" / "parity"))
import dualstack  # noqa: E402

ARRAYS = ("target", "choice", "reach", "finals")


class Table:
    """A table laid out as the spec describes it: compiled from declared moves, or corrupted on purpose."""

    def __init__(self, oracle, states, moves, allocated=True):
        self.oracle = oracle
        self.states = states
        self.moves = moves
        self.words = (states + 31) // 32
        scale = 1 if allocated else 0
        self.target = [oracle.closed] * (states * moves * scale)
        self.choice = [0] * (states * moves * self.words * scale)
        self.reach = [0] * (states * self.words * scale)
        self.finals = [0] * (self.words * scale)
        self.null = set() if allocated else set(ARRAYS)

    def cell(self, state, move):
        return state * self.moves + move

    def set_bit(self, array, base, bit):
        array[base + bit // 32] |= 1 << (bit % 32)

    def land(self, state, move, into):
        self.target[self.cell(state, move)] = into
        self.set_bit(self.reach, state * self.words, into)

    def choose(self, state, move, into):
        cell = self.cell(state, move)
        self.target[cell] = self.oracle.choice
        self.set_bit(self.choice, cell * self.words, into)
        self.set_bit(self.reach, state * self.words, into)

    def open_states(self):
        return [state for state in range(self.states)
                if any(self.target[self.cell(state, move)] != self.oracle.closed for move in range(self.moves))]

    def encode(self, name):
        dense = ",".join(str(value) for value in self.target) or "-"

        def sparse(words):
            return ",".join(f"{at}={word:x}" for at, word in enumerate(words) if word) or "-"

        fields = [dense, sparse(self.choice), sparse(self.reach), sparse(self.finals)]
        fields = ["null" if array in self.null else field for array, field in zip(ARRAYS, fields)]
        return f"table {name} {self.states} {self.moves} " + " ".join(fields)


class Oracle:
    def __init__(self, spec):
        table = spec["table"]
        self.closed = table["closed"]
        self.choice = table["choice"]
        self.any = table["any"]
        self.max_words = table["maxWords"]
        life = spec["inertialLifecycle"]
        self.phases = life["phases"]
        self.signals = life["signals"]
        self.lifecycle = {}
        for move in life["moves"]:
            for phase in move["from"]:
                key = (self.phases.index(phase), self.signals.index(move["signal"]))
                self.lifecycle[key] = self.phases.index(move["into"])

    @staticmethod
    def members(words):
        return {at * 32 + bit for at, word in enumerate(words) for bit in range(32) if word >> bit & 1}

    def lengths(self, table):
        cells = table.states * table.moves
        return {"target": cells, "choice": cells * table.words, "reach": table.states * table.words,
                "finals": table.words}

    def admits(self, table):
        if table.states == 0 or table.states * max(table.moves, 1) * table.words > self.max_words:
            return False
        if any(lengths for array, lengths in self.lengths(table).items() if array in table.null):
            return False
        return self.cells_admissible(table) and self.states_admissible(table)

    def choices(self, table, cell):
        return self.members(table.choice[cell * table.words:(cell + 1) * table.words])

    def cells_admissible(self, table):
        for cell, value in enumerate(table.target):
            allowed = self.choices(table, cell)
            if not self.choice <= value < table.states or any(bit >= table.states for bit in allowed):
                return False
            if (value == self.choice) != bool(allowed):
                return False
        return True

    def states_admissible(self, table):
        finals = self.members(table.finals)
        if any(bit >= table.states for bit in finals):
            return False
        for state in range(table.states):
            cells = [table.cell(state, move) for move in range(table.moves)]
            landed = set()
            for cell in cells:
                value = table.target[cell]
                landed |= self.choices(table, cell) if value == self.choice else ({value} if value >= 0 else set())
            if self.members(table.reach[state * table.words:(state + 1) * table.words]) != landed:
                return False
            if state in finals and any(table.target[cell] != self.closed for cell in cells):
                return False
        return True

    def cell(self, table, state, move):
        if state >= table.states or move >= table.moves:
            return None
        return table.target[table.cell(state, move)]

    def next(self, table, state, move):
        cell = self.cell(table, state, move)
        return "invalid" if cell is None else str(cell)

    def allows(self, table, state, move, to):
        cell = self.cell(table, state, move)
        if cell is None or to >= table.states:
            return "invalid"
        if cell >= 0:
            return str(int(cell == to))
        return str(int(cell == self.choice and to in self.choices(table, table.cell(state, move))))

    def reaches(self, table, state, to):
        if state >= table.states or to >= table.states:
            return "invalid"
        return str(int(to in self.members(table.reach[state * table.words:(state + 1) * table.words])))

    def step(self, table, state, move, into):
        cell = self.cell(table, state, move)
        if cell is None or (into != self.any and into >= table.states):
            return "invalid"
        if cell >= 0:
            return str(cell) if into in (self.any, cell) else "rejected"
        allowed = cell == self.choice and into != self.any and into in self.choices(table, table.cell(state, move))
        return str(into) if allowed else "rejected"

    def final(self, table, state):
        return "invalid" if state >= table.states else str(int(state in self.members(table.finals)))

    def inertial(self, phase, signal):
        if phase >= len(self.phases) or signal >= len(self.signals):
            return "invalid"
        into = self.lifecycle.get((phase, signal))
        return "rejected" if into is None else str(into)


def compiled(oracle, rng, states, moves):
    table = Table(oracle, states, moves)
    finals = set(rng.sample(range(states), k=rng.randint(0, min(3, states - 1))))
    sources = [state for state in range(states) if state not in finals]
    for move in range(moves):
        branching = rng.random() < 0.4
        for state in rng.sample(sources, k=rng.randint(0, len(sources))):
            if branching:
                for into in rng.sample(range(states), k=rng.randint(1, min(4, states))):
                    table.choose(state, move, into)
            else:
                table.land(state, move, rng.randrange(states))
    for state in finals:
        table.set_bit(table.finals, 0, state)
    return table


def corrupt(oracle, rng, table):
    """Breaks one admission rule of a compiled table that has at least one open move."""
    cell = rng.choice([at for at, value in enumerate(table.target) if value != oracle.closed])
    plain = [at for at, value in enumerate(table.target) if value != oracle.choice]
    kind = rng.randrange(7)
    if kind == 1 and plain:
        table.set_bit(table.choice, rng.choice(plain) * table.words, rng.randrange(table.states))
    elif kind == 2:
        table.target[cell] = oracle.choice
        table.choice[cell * table.words:(cell + 1) * table.words] = [0] * table.words
    elif kind == 3:
        bit = rng.randrange(table.states)
        table.reach[(cell // table.moves) * table.words + bit // 32] ^= 1 << (bit % 32)
    elif kind == 4 and table.states % 32:
        getattr(table, rng.choice(["choice", "reach", "finals"]))[-1] |= 1 << 31
    elif kind == 5:
        table.set_bit(table.finals, 0, cell // table.moves)
    elif kind == 6:
        table.null.add(rng.choice(ARRAYS))
    else:
        table.target[cell] = rng.choice([table.states, table.states + 7, -3, -100])
    return table


def special_tables(oracle):
    bare = Table(oracle, 1, 0)
    bare.null.update(["target", "choice"])
    lone = Table(oracle, 1, 1)
    lone.set_bit(lone.finals, 0, 0)
    empty = Table(oracle, 0, 3)
    huge = Table(oracle, 40000, 1000, allocated=False)
    wide = Table(oracle, 32, 2)
    for state in range(31):
        wide.land(state, 0, state + 1)
    wide.choose(0, 1, 31)
    wide.choose(0, 1, 0)
    return [("bare", bare), ("lone", lone), ("empty", empty), ("huge", huge), ("wide", wide)]


def index_for(rng, limit):
    if limit and rng.random() < 0.85:
        return rng.randrange(limit)
    return rng.choice([limit, limit + 3, 4294967295])


def queries(oracle, rng, name, table, count):
    rows = []
    for _ in range(count):
        state = index_for(rng, table.states)
        move = index_for(rng, table.moves)
        to = index_for(rng, table.states)
        into = rng.choice(["any", to, to])
        kind = rng.randrange(5)
        if kind == 0:
            rows.append((f"next {name} {state} {move}", oracle.next(table, state, move)))
        elif kind == 1:
            rows.append((f"allows {name} {state} {move} {to}", oracle.allows(table, state, move, to)))
        elif kind == 2:
            rows.append((f"reaches {name} {state} {to}", oracle.reaches(table, state, to)))
        elif kind == 3:
            value = oracle.any if into == "any" else into
            rows.append((f"step {name} {state} {move} {into}", oracle.step(table, state, move, value)))
        else:
            rows.append((f"final {name} {state}", oracle.final(table, state)))
    return rows


def exhaustive(oracle, name, table):
    rows = []
    for state in range(table.states):
        for move in range(table.moves):
            cell = table.target[table.cell(state, move)]
            targets = sorted(oracle.choices(table, table.cell(state, move))) if cell == oracle.choice else [cell]
            for into in ["any"] + [target for target in targets if target >= 0]:
                value = oracle.any if into == "any" else into
                rows.append((f"step {name} {state} {move} {into}", oracle.step(table, state, move, value)))
    return rows


def table_rows(oracle, rng):
    rows = []
    for at in range(70):
        name = f"t{at}"
        table = compiled(oracle, rng, rng.choice([1, 2, 3, 5, 8, 13, 31, 32, 33, 47, 64, 65, 70]), rng.randint(0, 6))
        rows.append((table.encode(name), "ok" if oracle.admits(table) else "invalid"))
        rows += queries(oracle, rng, name, table, 18)
        rows += exhaustive(oracle, name, table)[:12]
        base = compiled(oracle, rng, table.states, max(table.moves, 1))
        if base.open_states():
            broken = corrupt(oracle, rng, base)
            rows.append((broken.encode(f"x{at}"), "ok" if oracle.admits(broken) else "invalid"))
    for name, table in special_tables(oracle):
        admitted = oracle.admits(table)
        rows.append((table.encode(name), "ok" if admitted else "invalid"))
        if admitted:
            rows += queries(oracle, rng, name, table, 12) + exhaustive(oracle, name, table)
    return rows


def lifecycle_rows(oracle):
    phases = range(len(oracle.phases) + 1)
    signals = range(len(oracle.signals) + 1)
    rows = [(f"inertial {phase} {signal}", oracle.inertial(phase, signal)) for phase in phases for signal in signals]
    return rows + [("inertial 4294967295 0", "invalid"), ("inertial 0 4294967295", "invalid")]


def oracle_rows(spec):
    oracle = Oracle(spec)
    rng = random.Random(0x57A7E)
    return table_rows(oracle, rng) + lifecycle_rows(oracle)


def header_constants(spec):
    table = spec["table"]
    life = spec["inertialLifecycle"]
    constants = {
        "RSTATE_ABI_VERSION": spec["abiVersion"],
        "RSTATE_SPEC_FINGERPRINT": dualstack.fingerprint(spec),
        "RSTATE_CLOSED": table["closed"],
        "RSTATE_CHOICE": table["choice"],
        "RSTATE_ANY": table["any"],
        "RSTATE_MAX_WORDS": table["maxWords"],
        "RSTATE_PHASE_COUNT": len(life["phases"]),
        "RSTATE_SIGNAL_COUNT": len(life["signals"]),
    }
    constants.update({f"RSTATE_{dualstack.constant(name)}": code for name, code in spec["statusCodes"].items()})
    constants.update({f"RSTATE_{dualstack.constant(name)}": code for code, name in enumerate(life["phases"])})
    constants.update({f"RSTATE_{dualstack.constant(name)}": code for code, name in enumerate(life["signals"])})
    return constants


if __name__ == "__main__":
    dualstack.drive(MODULE, "state", oracle_rows, header_constants, __doc__)
