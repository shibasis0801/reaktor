"""Bond 1: turn runtime JSONL projections into a bounded, non-stuttering TLC path."""

from __future__ import annotations

import json
import re
import shutil
import tempfile
import time
from pathlib import Path
from typing import Any, Callable

IDENTIFIER = re.compile(r"[A-Za-z][A-Za-z0-9_]*\Z")
STATE_COUNT = re.compile(r"\b(\d+)\s+distinct states found\b")
REQUIRED = {"schemaVersion", "seq", "module", "spec", "action", "actor", "state"}
OPTIONAL = {"args", "outcome"}


def read_trace(path: Path) -> list[dict[str, Any]]:
    events = []
    with path.open(encoding="utf-8") as source:
        for line_number, line in enumerate(source, 1):
            try:
                event = json.loads(line)
                validate_event(event, len(events))
            except (ValueError, TypeError) as error:
                raise ValueError(f"Trace line {line_number}: {error}") from error
            events.append(event)
    if not events or events[0]["action"] != "Init":
        raise ValueError("Trace must start with an Init projection")
    if len(events) < 2:
        raise ValueError("Trace needs at least one runtime transition")
    if events[0].get("args"):
        raise ValueError("Init takes no arguments")
    identity = (events[0]["module"], events[0]["spec"])
    if any((event["module"], event["spec"]) != identity for event in events):
        raise ValueError("A trace must target exactly one registered module/spec")
    return events


def validate_event(event: Any, sequence: int) -> None:
    if not isinstance(event, dict) or not REQUIRED <= event.keys() or event.keys() - REQUIRED - OPTIONAL:
        raise ValueError("Event does not match trace.schema.json fields")
    if event["schemaVersion"] != "reaktor.formal.trace/v1":
        raise ValueError("Unknown trace schemaVersion")
    if type(event["seq"]) is not int or event["seq"] != sequence:
        raise ValueError("Trace seq must be contiguous, starting at zero")
    for field in ("module", "spec", "action", "actor"):
        if not isinstance(event[field], str) or not event[field]:
            raise ValueError(f"{field} must be a nonempty string")
    for field in ("state", "args"):
        if field in event and not isinstance(event[field], dict):
            raise ValueError(f"{field} must be an object")
    if event.get("outcome") is not None and not isinstance(event["outcome"], str):
        raise ValueError("outcome must be a string or null")


def identifier(value: str) -> str:
    if not IDENTIFIER.fullmatch(value):
        raise ValueError(f"Invalid TLA+ identifier: {value!r}")
    return value


def tla_value(value: Any) -> str:
    if isinstance(value, str):
        return json.dumps(value, ensure_ascii=False)
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if type(value) is int:
        return str(value)
    if isinstance(value, list):
        return "<<" + ", ".join(tla_value(item) for item in value) + ">>"
    if isinstance(value, dict) and value:
        return "[" + ", ".join(f"{identifier(key)} |-> {tla_value(item)}" for key, item in value.items()) + "]"
    raise ValueError(f"Trace value has no supported TLA+ encoding: {value!r}")


def state_predicate(event: dict[str, Any], variables: list[str], prime: str = "") -> str:
    if set(event["state"]) != set(variables):
        raise ValueError("Trace projection must contain exactly the hook's registered variables")
    return " /\\ ".join(f"{identifier(name)}{prime} = {tla_value(event['state'][name])}" for name in variables)


def action_expression(event: dict[str, Any], actions: dict[str, list[str]]) -> str:
    action = identifier(event["action"])
    if action not in actions or action == "Init":
        raise ValueError(f"Unregistered replay action: {action}")
    parameters = actions[action]
    arguments = dict(event.get("args", {}))
    if "actor" in parameters:
        if "actor" in arguments and arguments["actor"] != event["actor"]:
            raise ValueError("Action actor contradicts event actor")
        arguments["actor"] = event["actor"]
    if set(arguments) != set(parameters):
        raise ValueError(f"{action} requires exactly these parameters: {parameters}")
    if not parameters:
        return action
    return action + "(" + ", ".join(tla_value(arguments[name]) for name in parameters) + ")"


def replay_module(events: list[dict[str, Any]], hook: dict[str, Any]) -> str:
    variables = hook["variables"]
    if not variables or len(set(variables)) != len(variables) or "traceIndex" in variables:
        raise ValueError("Replay hook requires unique model variables")
    initial = state_predicate(events[0], variables)
    # A projection may omit internal model variables. Freeze the complete state at the terminal step.
    model = identifier(hook["modelTuple"]) if "modelTuple" in hook else ", ".join(map(identifier, variables))
    variables_tuple = f"<<{model}, traceIndex>>"
    steps = []
    for index, event in enumerate(events[1:], 1):
        action = action_expression(event, hook["actions"])
        projection = state_predicate(event, variables, "'")
        steps.append(f"    \\/ (traceIndex = {index} /\\ {action} /\\ {projection} /\\ traceIndex' = {index + 1})")
    steps.append(f"    \\/ (traceIndex = {len(events)} /\\ UNCHANGED {variables_tuple})")
    return "\n".join([
        "---- MODULE BondReplay ----",
        f"EXTENDS {identifier(events[0]['spec'])}",
        "VARIABLE traceIndex",
        f"ReplayInit == Init /\\ traceIndex = 1 /\\ {initial}",
        "ReplayNext ==", *steps,
        f"ReplaySpec == ReplayInit /\\ [][ReplayNext]_{variables_tuple}",
        "====", "",
    ])


def replay_config(config: str, model_only: str | None = None) -> str:
    # A finite recording cannot witness eventual progress. Only drop the named terminal property
    # in the replay copy. The exhaustive model check always uses the complete original config.
    if model_only:
        pattern = rf"(?m)^PROPERTIES[ \t]*\n[ \t]+{identifier(model_only)}\s*\Z"
        config, count = re.subn(pattern, "", config)
        if count != 1:
            raise ValueError("Expected the exact registered model-only liveness property")
    lines = config.splitlines()
    if any(re.match(r"\s*(?:PROPERTY|PROPERTIES)\b", line) for line in lines):
        raise ValueError("Trace hooks need a safety-only TLC config, without liveness properties")
    lines = [line for line in lines if not re.match(r"\s*(?:SPECIFICATION|INIT|NEXT|CHECK_DEADLOCK)\b", line)]
    return "\n".join(lines) + "\nSPECIFICATION ReplaySpec\nCHECK_DEADLOCK TRUE\n"


def isolated_tlc(command: list[str], folder: Path) -> list[str]:
    # Each JVM extracts standard modules by name. Sharing a temp directory can truncate a peer's input.
    return [command[0], f"-Djava.io.tmpdir={folder.resolve()}", *command[1:]]


def replay_trace(
    path: Path,
    targets: list[dict[str, Any]],
    tlc_command: list[str] | None,
    run: Callable[..., Any],
    default_budget: float,
) -> list[str]:
    try:
        start = time.monotonic()
        events = read_trace(path)
        selected = [target for target in targets if target["kind"] == "tlc"
                    and target["module"] == events[0]["module"] and target["spec"].stem == events[0]["spec"]]
        if len(selected) != 1:
            raise ValueError("Trace module/spec must identify exactly one TLC target in scope")
        target = selected[0]
        hook = target["entry"].get("traceReplay", {}).get(events[0]["spec"])
        if hook is None:
            raise ValueError("Spec has no registered traceReplay action/variable hook")
        module = replay_module(events, hook)
        config = replay_config(target["cfg"].read_text(encoding="utf-8"), hook.get("modelOnlyProperty"))
        if not tlc_command:
            raise ValueError("TLC is required for --replay; set TLA2TOOLS_JAR")
        deadline = start + min(default_budget, target["entry"]["ciBudgetSeconds"])
        with tempfile.TemporaryDirectory(prefix="reaktor-bond1-") as directory:
            folder = Path(directory)
            for spec in target["spec"].parent.glob("*.tla"):
                shutil.copyfile(spec, folder / spec.name)
            (folder / "BondReplay.tla").write_text(module, encoding="utf-8")
            (folder / "BondReplay.cfg").write_text(config, encoding="utf-8")
            result = run([*isolated_tlc(tlc_command, folder), "-cleanup", "-workers", "1", "-fp", "0", "-seed", "1",
                          "-metadir", "states", "-config", "BondReplay.cfg", "BondReplay.tla"],
                         timeout=deadline - time.monotonic(), cwd=str(folder))
        output = result.stdout + "\n" + result.stderr
        if time.monotonic() > deadline:
            raise ValueError("Replay exceeded its CI budget")
        if result.returncode != 0 or "No error has been found." not in output:
            raise ValueError("TLC trace replay failed: " + output.strip()[-1200:])
        count = STATE_COUNT.search(output)
        if count is None or int(count[1]) != len(events):
            raise ValueError("TLC did not reach every recorded projection")
        print(f"[REPLAY] Validated {len(events)} projections against {events[0]['module']}/{events[0]['spec']}")
        return []
    except (OSError, ValueError, KeyError, TypeError) as error:
        return [str(error)]
