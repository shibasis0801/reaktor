"""Compare a literal TLA+ relation to a finite Kotlin move/choice declaration."""

from __future__ import annotations

import re
from itertools import product


def model_edges(source: str, operator: str) -> set[tuple[str, str]]:
    source = re.sub(r"\\\*.*", "", source)
    relation = re.search(rf"(?m)^\s*{re.escape(operator)}\s*==\s*\{{([^}}]*)\}}", source)
    pair = r'<<\s*"(\w+)"\s*,\s*"(\w+)"\s*>>'
    if not relation or not re.fullmatch(rf"\s*{pair}(?:\s*,\s*{pair})*\s*", relation[1]):
        raise ValueError("Expected a nonempty literal edge relation")
    return set(re.findall(pair, relation[1]))


def machine_edges(source: str, enum: str) -> set[tuple[str, str]]:
    # Fail on computed destinations or a new DSL shape rather than guessing its meaning.
    source = re.sub(r"/\*.*?\*/|//[^\n]*", "", source, flags=re.S)
    name = re.escape(enum) + r"\.\w+"
    states = rf"(?:{name}|setOf\({name}(?:,{name})*,?\))"
    move = rf"move\(({states}),into=({states})(?:,after=\d+\.\w+)?,?\)"
    choice = rf"({name})to({states})"
    edges = set()
    declarations = re.split(r"\bval\s+\w+\s+by\s+", source)[1:]
    if not declarations:
        raise ValueError("Missing Kotlin move declarations")
    for declaration in declarations:
        body = re.sub(r"\s+", "", declaration).removesuffix("}")
        direct = re.fullmatch(move, body)
        if direct:
            pairs = [direct.groups()]
        elif re.fullmatch(rf"choice\({choice}(?:,{choice})*,?\)", body):
            pairs = re.findall(choice, body)
        else:
            raise ValueError(f"Unsupported move declaration: {body[:100]}")
        for left, right in pairs:
            names = re.escape(enum) + r"\.(\w+)"
            edges.update(product(re.findall(names, left), re.findall(names, right)))
    return edges


def compare_edges(model: str, implementation: str, hook: dict[str, str]) -> int:
    expected = model_edges(model, hook["operator"])
    actual = machine_edges(implementation, hook["enum"])
    if expected != actual:
        raise ValueError(f"Edge mismatch: model only {sorted(expected - actual)}, code only {sorted(actual - expected)}")
    return len(expected)
