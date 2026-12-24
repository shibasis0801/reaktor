#!/usr/bin/env python3
"""Generate the policy tables and frozen wire identities."""

import argparse
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / "src/commonMain/cpp"
KOTLIN = ROOT / "src/commonMain/kotlin/dev/shibasis/reaktor/tooling"
BANNER = "// Generated from spec/gate.spec.json by spec/gen_spec.py.\n"
SEAT_RULES = ["All", "Ceilings", "ReadOnly"]


def load_spec():
    spec = json.loads((ROOT / "spec/gate.spec.json").read_text())
    rows = [entry["covers"] for entry in spec["safetyClasses"].values()]
    assert len(rows) == 12 and all(re.fullmatch(r"[01]{12}", row) for row in rows)
    for first, row in enumerate(rows):
        assert row[first] == "1"
        for second, column in enumerate(rows):
            if row[second] == "1" and first != second:
                assert column[first] == "0"
                assert all(row[k] == "1" for k in range(12) if column[k] == "1")
            ceilings = [r for r in rows if r[first] == r[second] == "1"]
            assert sum(all(r[rows.index(least)] == "1" for r in ceilings) for least in ceilings) == 1
    return spec


def mask(row):
    return int(row[::-1], 2)


def digest(spec):
    # Object order carries ABI code order.
    return hashlib.sha256(json.dumps(spec, separators=(",", ":")).encode()).hexdigest()[:16]


def wire_constants(spec):
    lifecycle = spec["approvalLifecycle"]
    groups = {
        "": spec["statusCodes"],
        "EFFECT_": list(spec["safetyClasses"]),
        "SEAT_": list(spec["seatModes"]),
        "PRODUCTION_": list(spec["productionActions"]),
        "PROOF_": list(spec["callerProofKinds"]),
        "ACCESS_": spec["decisions"],
        "STATE_": lifecycle["states"],
        "EVENT_": list(lifecycle["transitions"]),
    }
    lines = [BANNER.rstrip(), "#ifndef REAKTOR_GATE_CODES_H", "#define REAKTOR_GATE_CODES_H", "",
             f"#define RGATE_ABI_VERSION {spec['abiVersion']}u"]
    for prefix, values in groups.items():
        entries = values.items() if isinstance(values, dict) else enumerate(values)
        for first, second in entries:
            name, code = (first, second) if isinstance(values, dict) else (second, first)
            symbol = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "_", name).upper()
            lines.append(f"#define RGATE_{prefix}{symbol} {code}u")
        lines.append("")
    return "\n".join(lines + ["#endif", ""])


def cpp_tables(spec):
    life = spec["approvalLifecycle"]
    states = life["states"]
    evidence = spec["evidenceLevels"]
    rows = [
        [states.index(move["to"]) if state in move["from"] else -1 for move in life["transitions"].values()]
        for state in states
    ]
    arrays = {
        "coverage": [mask(item["covers"]) for item in spec["safetyClasses"].values()],
        "seat_rules": [SEAT_RULES.index(seat["rule"]) for seat in spec["seatModes"].values()],
        "required_evidence": [evidence.index(action["requiredEvidence"]) for action in spec["productionActions"].values()],
        "proof_evidence": [evidence.index(proof["evidence"]) for proof in spec["callerProofKinds"].values()],
    }
    lines = [BANNER.rstrip(), "#pragma once", "#include <cstdint>", "", "namespace reaktor::gate {", "",
             f"inline constexpr std::uint64_t spec_fingerprint = 0x{digest(spec)}ull;"]
    for name, values in arrays.items():
        lines.append(f"inline constexpr std::uint32_t {name}[] = {{{', '.join(map(str, values))}}};")
    lines += [f"inline constexpr int approval_steps[][{len(life['transitions'])}] = {{"]
    lines += ["    {" + ", ".join(map(str, row)) + "}," for row in rows]
    return "\n".join(lines + ["};", "", "}", ""])


def kotlin_enums(spec):
    output = BANNER + """package dev.shibasis.reaktor.tooling.mcp.door

import kotlinx.serialization.Serializable

"""
    lifecycle = spec["approvalLifecycle"]
    enums = {
        "SeatMode": list(spec["seatModes"]),
        "ProductionAction": list(spec["productionActions"]),
        "CallerProofKind": list(spec["callerProofKinds"]),
        "ApprovalEvent": list(lifecycle["transitions"]),
    }
    for name, values in enums.items():
        serialization = "@Serializable\n" if name in {"SeatMode", "ProductionAction"} else ""
        output += f"{serialization}enum class {name} {{\n"
        output += "".join(f"    {value},\n" for value in values) + "}\n\n"
    return output.rstrip() + "\n"


def kotlin_approval(spec):
    life = spec["approvalLifecycle"]
    states = ", ".join(life["states"])
    return BANNER + f"""package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class DoorApproval(
    val id: String,
    val fingerprint: String,
    val seat: String? = null,
    val provider: String,
    val call: String,
    val effect: SafetyClass,
    val arguments: JsonObject,
    val requestedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val state: State = State.{life['initial']},
    val decidedBy: String? = null,
    val confirmationPhrase: String? = null,
    val caller: CallCaller? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val callerProof: CallerProof = CallerProof.UnsignedAgent,
) {{
    @Serializable
    enum class State {{ {states} }}
}}
"""


def kotlin_tables(spec):
    life = spec["approvalLifecycle"]
    evidence = ", ".join(spec["evidenceLevels"])
    lines = [
        BANNER.rstrip(),
        "package dev.shibasis.reaktor.tooling.gate",
        "",
        "import dev.shibasis.reaktor.tooling.SafetyClass",
        "import dev.shibasis.reaktor.tooling.mcp.door.ApprovalEvent",
        "import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State",
        "",
        "internal enum class SeatRule { All, Ceilings, ReadOnly }",
        "",
        f"internal enum class Evidence {{ {evidence} }}",
        "",
        "internal object GateSpec {",
        f"    const val ABI_VERSION = {spec['abiVersion']}",
        f"    const val OK = {spec['statusCodes']['Ok']}",
        f"    const val NO_TRANSITION = {spec['statusCodes']['NoTransition']}",
        f"    val fingerprint = 0x{digest(spec)}uL.toLong()",
    ]
    arrays = {
        "coverage": ("intArrayOf", [f"0x{mask(item['covers']):03x}" for item in spec["safetyClasses"].values()]),
        "seatRules": ("arrayOf", [f"SeatRule.{seat['rule']}" for seat in spec["seatModes"].values()]),
        "allow": ("arrayOf", [f"SafetyClass.{seat['allow']}" for seat in spec["seatModes"].values()]),
        "ask": ("arrayOf", [f"SafetyClass.{seat['ask']}" for seat in spec["seatModes"].values()]),
        "requiredEvidence": ("arrayOf", [f"Evidence.{a['requiredEvidence']}" for a in spec["productionActions"].values()]),
        "proofEvidence": ("arrayOf", [f"Evidence.{p['evidence']}" for p in spec["callerProofKinds"].values()]),
    }
    for name, (constructor, values) in arrays.items():
        lines += [f"    val {name} = {constructor}("] + [f"        {value}," for value in values] + ["    )", ""]
    finals = ", ".join("State." + state for state in life["final"])
    lines += [f"    val initial = State.{life['initial']}", f"    val finals = setOf({finals})", ""]
    for name, role in [("sources", "from"), ("target", "to")]:
        result_type = "Set<State>" if role == "from" else "State"
        lines += [f"    fun {name}(event: ApprovalEvent): {result_type} = when (event) {{"]
        for event, move in life["transitions"].items():
            value = "setOf(" + ", ".join("State." + s for s in move[role]) + ")" if role == "from" else "State." + move[role]
            lines += [f"        ApprovalEvent.{event} -> {value}"]
        lines += ["    }", ""]
    return "\n".join(lines[:-1] + ["}", ""])


def kotlin_safety(spec):
    lines = [
        BANNER.rstrip(),
        "package dev.shibasis.reaktor.tooling",
        "",
        "import kotlinx.serialization.ExperimentalSerializationApi",
        "import kotlinx.serialization.Serializable",
        "import kotlinx.serialization.json.JsonNames",
        "",
        "@OptIn(ExperimentalSerializationApi::class)",
        "@Serializable",
        "enum class SafetyClass(val rank: Int, val requiresApproval: Boolean) {",
    ]
    for index, (name, effect) in enumerate(spec["safetyClasses"].items()):
        if index and (effect.get("aliases") or list(spec["safetyClasses"].values())[index - 1].get("aliases")):
            lines.append("")
        for alias in effect.get("aliases", []):
            lines += [f'    @JsonNames("{alias}")']
        lines += [f"    {name}({index}, {str(effect['review']).lower()}),"]
    lines += [
        "    ;",
        "",
        "    /** Exposure and mutation ceilings are independent. Rank is the display order and ABI code. */",
        "    fun covers(lower: SafetyClass): Boolean = SafetyCoverage.covers(this, lower)",
        "",
        "    fun raisedBy(requested: SafetyClass): SafetyClass = SafetyCoverage.join(this, requested)",
        "}",
        "",
    ]
    return "\n".join(lines)


def kotlin_effects(spec):
    lines = [
        BANNER.rstrip(),
        "package dev.shibasis.reaktor.tooling",
        "",
        "import dev.shibasis.reaktor.service.contract.Effect",
        "",
        "val Effect.safety: SafetyClass",
        "    get() = when (this) {",
    ]
    lines += [f"        Effect.{name} -> SafetyClass.{name}" for name in spec["safetyClasses"]]
    return "\n".join(lines + ["    }", ""])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    check = parser.parse_args().check
    spec = load_spec()
    outputs = {
        CPP / "include/reaktor/gate/rgate_codes.h": wire_constants(spec),
        CPP / "src/gate_tables.hpp": cpp_tables(spec),
        KOTLIN / "gate/GateSpec.kt": kotlin_tables(spec),
        KOTLIN / "mcp/door/GateCodes.kt": kotlin_enums(spec),
        KOTLIN / "mcp/door/DoorApproval.kt": kotlin_approval(spec),
        KOTLIN / "SafetyClass.kt": kotlin_safety(spec),
        KOTLIN / "EffectSafety.kt": kotlin_effects(spec),
    }
    for path, output in outputs.items():
        if check:
            if not path.is_file() or path.read_text() != output:
                parser.error(f"stale generated file: {path.relative_to(ROOT)}")
        else:
            path.write_text(output)


if __name__ == "__main__":
    main()
