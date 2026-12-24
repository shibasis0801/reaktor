#!/usr/bin/env python3
"""Parity lock for libreaktor_graph: the spec oracle, the C11 ABI and both Kotlin cores answer alike."""

import random
import sys
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(MODULE.parent / "reaktor-core" / "parity"))
import dualstack  # noqa: E402

INT_MIN = -(2**31)
INT_MAX = 2**31 - 1
UINT_MAX = 2**32 - 1


def listed(values):
    return "-" if not values else ",".join(map(str, values))


def encode(values):
    return "null" if values is None else listed(values)


class Topology:
    """A topology in the spec's layout, built from each member's provider list or corrupted on purpose."""

    def __init__(self, name, nodes, edges, offsets, providers):
        self.name = name
        self.nodes = nodes
        self.edges = edges
        self.offsets = offsets
        self.providers = providers

    @staticmethod
    def of(name, lists):
        offsets, providers = [0], []
        for consumed in lists:
            providers += consumed
            offsets.append(len(providers))
        return Topology(name, len(lists), len(providers), offsets, providers)

    def consumed(self, member):
        return (self.providers or [])[self.offsets[member]:self.offsets[member + 1]]

    def row(self):
        return f"topology {self.name} {self.nodes} {self.edges} {encode(self.offsets)} {encode(self.providers)}"


class Offer:
    def __init__(self, scope, partition, priority, ordinal, keyed):
        self.scope = scope
        self.partition = partition
        self.priority = priority
        self.ordinal = ordinal
        self.keyed = keyed

    def __str__(self):
        return f"{self.scope}:{self.partition}:{self.priority}:{self.ordinal}:{self.keyed}"


class Oracle:
    """The spec read literally: a recursive walk, Kosaraju's components and direct set definitions."""

    def __init__(self, spec):
        self.limits = spec["limits"]
        self.verdicts = {name: name.lower() for name in spec["offers"]["verdicts"]}

    def admits(self, topology):
        if topology.nodes > self.limits["maxNodes"] or topology.edges > self.limits["maxEdges"]:
            return False
        if topology.offsets is None or (topology.providers is None and topology.edges != 0):
            return False
        offsets = topology.offsets
        if offsets[0] != 0 or offsets[-1] != topology.edges:
            return False
        if any(later < earlier for earlier, later in zip(offsets, offsets[1:])):
            return False
        return all(provider < topology.nodes for provider in topology.providers or [])

    def teardown(self, topology):
        visited = [False] * topology.nodes
        finished = []

        def visit(member):
            if visited[member]:
                return
            visited[member] = True
            for provider in topology.consumed(member):
                visit(provider)
            finished.append(member)

        for member in range(topology.nodes):
            visit(member)
        return finished[::-1]

    def cycles(self, topology):
        component = kosaraju(topology)
        sizes = {}
        for label in component:
            sizes[label] = sizes.get(label, 0) + 1
        return [member for member in range(topology.nodes)
                if sizes[component[member]] > 1 or member in topology.consumed(member)]

    def relied(self, topology, active):
        return sorted({provider for member in range(topology.nodes) if active[member]
                       for provider in topology.consumed(member) if provider != member})

    def topology_answer(self, topology, query, active=None):
        if not self.admits(topology):
            return "invalid"
        if query == "teardown":
            return listed(self.teardown(topology))
        if query == "cycles":
            return listed(self.cycles(topology))
        return listed(self.relied(topology, active))

    def resolve(self, cardinality, wiring, partition, unkeyed, offers):
        if any(later.scope < earlier.scope for earlier, later in zip(offers, offers[1:])):
            return "invalid"
        admitted = [at for at, offer in enumerate(offers) if offer.partition == partition]
        if cardinality == "many":
            taken = [] if wiring == "keyed" else admitted
        else:
            taken = nearest(offers, admitted, wiring, unkeyed)
        ranked = sorted(taken, key=lambda at: (-offers[at].priority, offers[at].ordinal))
        return f"{self.verdict(cardinality, offers, ranked)} {listed(ranked)}"

    def verdict(self, cardinality, offers, ranked):
        if not ranked:
            return self.verdicts["Missing" if cardinality == "one" else "Empty"]
        if cardinality != "many" and len(ranked) > 1:
            first, second = offers[ranked[0]], offers[ranked[1]]
            if (first.priority, first.ordinal) == (second.priority, second.ordinal):
                return self.verdicts["Ambiguous"]
        return self.verdicts["Chosen"]


def nearest(offers, admitted, wiring, unkeyed):
    for scope in sorted({offer.scope for offer in offers}):
        here = [at for at in admitted if offers[at].scope == scope]
        if wiring == "any" or (unkeyed and len(here) == 1):
            matched = here
        else:
            matched = [at for at in here if offers[at].keyed]
        if matched:
            return matched
    return []


def kosaraju(topology):
    """Component label per member: finish order on the graph, then sweeps of the reversed graph."""
    order, seen = [], [False] * topology.nodes
    for root in range(topology.nodes):
        if seen[root]:
            continue
        seen[root] = True
        stack = [(root, iter(topology.consumed(root)))]
        while stack:
            member, pending = stack[-1]
            provider = next(pending, None)
            if provider is None:
                stack.pop()
                order.append(member)
            elif not seen[provider]:
                seen[provider] = True
                stack.append((provider, iter(topology.consumed(provider))))
    consumers = [[] for _ in range(topology.nodes)]
    for member in range(topology.nodes):
        for provider in topology.consumed(member):
            consumers[provider].append(member)
    component = [None] * topology.nodes
    for root in reversed(order):
        if component[root] is not None:
            continue
        component[root], sweep = root, [root]
        while sweep:
            for consumer in consumers[sweep.pop()]:
                if component[consumer] is None:
                    component[consumer] = root
                    sweep.append(consumer)
    return component


def random_lists(rng, nodes, shape):
    lists = []
    for member in range(nodes):
        degree = rng.choice([0, 0, 1, 1, 2, 3, 5])
        if shape == "dag":
            pool = list(range(member + 1, nodes))
        elif shape == "reversed":
            pool = list(range(0, member))
        else:
            pool = list(range(nodes))
        lists.append([rng.choice(pool) for _ in range(degree)] if pool else [])
    return lists


def activity(rng, nodes):
    return "".join(rng.choice("01") for _ in range(nodes)) or "-"


def flags(text, nodes):
    if text in ("all", "none"):
        return [text == "all"] * nodes
    return [] if text == "-" else [flag == "1" for flag in text]


def topology_rows(oracle, topology, rng, actives=3):
    rows = [(topology.row(), "ok" if oracle.admits(topology) else "invalid")]
    rows += [(f"{query} {topology.name}", oracle.topology_answer(topology, query)) for query in ("teardown", "cycles")]
    texts = ["all", "none"] + [activity(rng, topology.nodes) for _ in range(actives)]
    for text in texts:
        answer = oracle.topology_answer(topology, "relied", flags(text, topology.nodes))
        rows.append((f"relied {topology.name} {text}", answer))
    return rows


def corrupt(rng, topology, name):
    offsets = list(topology.offsets)
    providers = list(topology.providers)
    kind = rng.choice(["start", "fall", "end", "outside", "highest", "huge", "null-offsets", "null-providers"])
    if kind == "start" or (kind == "fall" and topology.nodes < 2):
        offsets[0] = rng.choice([1, UINT_MAX])
    elif kind == "fall":
        at = rng.randrange(1, topology.nodes)
        offsets[at] = offsets[at - 1] + topology.edges + 1
    elif kind == "end":
        offsets[-1] = topology.edges + rng.choice([1, 7])
    elif kind in ("outside", "highest") and providers:
        providers[rng.randrange(len(providers))] = topology.nodes if kind == "outside" else UINT_MAX
    elif kind == "huge" and topology.nodes > 0:
        offsets[rng.randrange(1, topology.nodes + 1)] = UINT_MAX
    elif kind == "null-offsets":
        offsets = None
    else:
        return Topology(name, topology.nodes, topology.edges, offsets, None)
    return Topology(name, topology.nodes, topology.edges, offsets, providers)


def fixed_topologies():
    return [
        Topology.of("empty", []),
        Topology.of("single", [[]]),
        Topology.of("selfloop", [[0]]),
        Topology.of("pair", [[1], []]),
        Topology.of("sample", [[1, 2], [2], [], [3]]),
        Topology.of("bridged", [[1], [2], [0, 3], [4, 4], [], [5]]),
        Topology.of("doubled", [[1, 1, 2, 1], [2, 2], [0]]),
        Topology("nullproviders", 2, 0, [0, 0, 0], None),
        Topology.of("chain", [[member + 1] for member in range(2499)] + [[]]),
        Topology.of("ring", [[(member + 1) % 1500] for member in range(1500)]),
        Topology.of("star", [list(range(1, 2000))] + [[] for _ in range(1999)]),
    ]


def graph_rows(oracle, rng):
    rows = []
    for topology in fixed_topologies():
        rows += topology_rows(oracle, topology, rng, actives=3 if topology.nodes < 100 else 0)
    shapes = ["dag", "reversed", "any", "any"]
    for case in range(160):
        nodes = rng.choice([1, 2, 3, 5, 8, 13, 21, 34, 48])
        topology = Topology.of(f"t{case}", random_lists(rng, nodes, shapes[case % len(shapes)]))
        rows += topology_rows(oracle, topology, rng)
        if case % 4 == 0:
            rows += topology_rows(oracle, corrupt(rng, topology, f"t{case}x"), rng, actives=1)
    return rows


def resolve_row(oracle, cardinality, wiring, partition, unkeyed, offers):
    text = ",".join(map(str, offers)) or "-"
    query = f"resolve {cardinality} {wiring} {partition} {unkeyed} {text}"
    return query, oracle.resolve(cardinality, wiring, partition, unkeyed, offers)


def random_offers(rng, count, falling=False, tight=False):
    scopes = sorted(rng.choice([0, 0, 0, 1] if tight else [0, 0, 1, 2, 3, UINT_MAX]) for _ in range(count))
    if falling and count > 1:
        scopes[0], scopes[-1] = 0, max(scopes[-1], 1)
        scopes.reverse()
    priorities = [0, 0, 1] if tight else [INT_MIN, -1, 0, 0, 1, 1, 2, INT_MAX]
    partitions = [0, 0, 1] if tight else [0, 1, 1, 7, UINT_MAX]
    return [Offer(scope, rng.choice(partitions), rng.choice(priorities), rng.choice(priorities),
                  rng.choice([0, 1])) for scope in scopes]


def fixed_resolutions():
    sample = [Offer(0, 7, 1, 0, 0), Offer(0, 7, 5, 2, 0), Offer(0, 3, 9, 0, 0), Offer(1, 7, 9, 0, 1)]
    lone = [Offer(0, 1, 0, 0, 0), Offer(0, 2, 0, 0, 0), Offer(1, 1, 3, 0, 1)]
    level = [Offer(0, 0, 4, 4, 0), Offer(0, 0, 4, 4, 1), Offer(1, 0, 9, 9, 1)]
    cases = []
    for cardinality in ("one", "optional", "many"):
        for wiring in ("keyed", "any"):
            for unkeyed in (0, 1):
                cases += [(cardinality, wiring, partition, unkeyed, offers)
                          for partition, offers in ((7, sample), (1, lone), (0, level), (5, []))]
    return cases


def resolution_rows(oracle, rng):
    rows = [resolve_row(oracle, *case) for case in fixed_resolutions()]
    for case in range(900):
        count = rng.choice([0, 1, 2, 2, 3, 4, 5, 8, 12])
        offers = random_offers(rng, count, falling=case % 25 == 24, tight=case % 3 == 0)
        cardinality = rng.choice(["one", "optional", "many"])
        wiring = rng.choice(["keyed", "any"])
        partition = 0 if case % 3 == 0 else rng.choice([0, 1, 7, UINT_MAX])
        rows.append(resolve_row(oracle, cardinality, wiring, partition, rng.choice([0, 1]), offers))
    return rows


def oracle_rows(spec):
    oracle = Oracle(spec)
    rng = random.Random(0x6A2F)
    return graph_rows(oracle, rng) + resolution_rows(oracle, rng)


def header_constants(spec):
    offers = spec["offers"]
    constants = {
        "RGRAPH_ABI_VERSION": spec["abiVersion"],
        "RGRAPH_SPEC_FINGERPRINT": dualstack.fingerprint(spec),
    }
    for group in (spec["statusCodes"], spec["limits"], offers["cardinalities"], offers["passes"], offers["verdicts"]):
        constants.update({f"RGRAPH_{dualstack.constant(name)}": code for name, code in group.items()})
    return constants


if __name__ == "__main__":
    sys.setrecursionlimit(20000)
    dualstack.drive(MODULE, "graph", oracle_rows, header_constants, __doc__)
