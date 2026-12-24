"""Record private native transitions without changing the production ABI."""

import json
import subprocess
import sys
import tempfile
from pathlib import Path

FORMAL = Path(__file__).resolve().parents[1]
CPP = FORMAL.parent / "plane-origin/reaktor-ffi/src/commonMain/cpp"


def observations(folder: Path):
    program = folder / "ffi"
    linker = "-Wl,-dead_strip" if sys.platform == "darwin" else "-Wl,--gc-sections"
    subprocess.run([
        "c++", "-std=c++23", "-ffunction-sections", "-fdata-sections", "-pthread",
        f"-I{CPP}/include", f"-I{CPP}/rffi", str(FORMAL / "native/ffi.cpp"), linker, "-o", str(program),
    ], check=True, timeout=40)
    output = subprocess.check_output([str(program)], timeout=5, text=True)
    traces = {}
    words = []
    for row in output.splitlines():
        if row.startswith("word "):
            words.append(int(row.split()[1]))
            continue
        spec, action, field, value = row.split()
        events = traces.setdefault(spec, [])
        events.append(dict(schemaVersion="reaktor.formal.trace/v1", seq=len(events), module="reaktor-ffi",
                           spec=spec, action=action, actor="c1", state={field: int(value)}))
    for name, events in traces.items():
        yield f"traces/{name}.jsonl", "".join(json.dumps(e, separators=(",", ":")) + "\n" for e in events)
    yield "vectors/reaktor-ffi.json", json.dumps(words, indent=2) + "\n"


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        for path, content in observations(Path(directory)):
            if sys.argv[1:] == ["--record"]:
                (FORMAL / path).write_text(content)
            elif (FORMAL / path).read_text() != content:
                raise SystemExit(f"Native comparison failed: {path}")
