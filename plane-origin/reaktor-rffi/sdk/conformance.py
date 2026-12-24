"""Run the same byte and failure vectors against the checked-in standalone SDKs."""
import argparse
import os
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

from generate import ROOT, emit, parse, require

VECTORS = ROOT / "vectors.tsv"
BINDINGS = ROOT / "bindings"
SERVICE = "0xf28e90691cccd775"
CONTRACT = "0xbc83468f523923aa"


def vectors():
    for line in VECTORS.read_text().splitlines():
        if line.startswith("#"):
            continue
        action, op, call, raw, expected = line.split("\t")
        require(action in ("request", "answer", "readRequest", "readAnswer"), "unknown action")
        require(re.fullmatch("[0-9a-f]{16}", op + call) and len(op) == 8, "invalid ID")
        body = bytes.fromhex(raw) if raw != "-" else b""
        yield action, "0x" + op, "0x" + call, body, expected


def statements(language):
    lines = []
    for action, op, call, data, _ in vectors():
        values = ", ".join(map(str, data))
        args = [op, call] if "request" in action.lower() else [call]
        if language in ("cpp", "cs"):
            args = [a + "u" for a in args]
        literal = {
            "cpp": "Bytes{" + values + "}", "swift": "[" + values + "]",
            "ts": "new Uint8Array([" + values + "])", "go": "[]byte{" + values + "}",
            "cs": "new byte[]{" + values + "}", "py": repr(data),
        }[language]
        if language in ("cpp", "py"):
            action = action.replace("readR", "read_r").replace("readA", "read_a")
        if language in ("cs", "go"):
            action = action[0].upper() + action[1:]
        expr = "b." + action + "(" + ", ".join(args + [literal]) + ")"
        lines.append({
            "cpp": "run([&]{return " + expr + ";});", "swift": "run { try " + expr + " }",
            "ts": "run(() => " + expr + ")", "go": "run(" + expr + ")",
            "cs": "Run(() => " + expr + ");", "py": "run(lambda: " + expr + ")",
        }[language])
    return "\n".join(lines)


DRIVERS = {
    "cpp": r'''
#include "service.hpp"
#include <cstdio>
using namespace rffi_sdk;
template<class F> void run(F fn) {
    try {
        auto bytes = fn();
        for (auto byte : bytes) std::printf("%02x", unsigned(byte));
        std::puts(bytes.empty() ? "-" : "");
    } catch (const RemoteFailure& e) { std::printf("remote%u\n", e.status); }
      catch (const std::domain_error&) { std::puts("unsupported"); }
      catch (const std::invalid_argument&) { std::puts("invalid"); }
}
int main() {
Binding b(SERVICEULL, CONTRACTULL, 64);
try { Binding bad(SERVICEULL, 0, 64); return 1; } catch (const std::invalid_argument&) {}
VECTORS
}
''',
    "py": r'''
from service import Binding, RemoteFailure
def run(fn):
    try:
        print(fn().hex() or "-")
    except RemoteFailure as exc:
        print("remote" + str(exc.status))
    except NotImplementedError:
        print("unsupported")
    except ValueError:
        print("invalid")
b = Binding(SERVICE, CONTRACT, 64)
try:
    Binding(SERVICE, 0, 64)
except ValueError:
    pass
else:
    raise AssertionError("contract drift")
VECTORS
''',
    "ts": r'''
import { Binding, RemoteFailure } from "./service.mts"
function run(fn: () => Uint8Array) {
    try {
        console.log(Buffer.from(fn()).toString("hex") || "-")
    } catch (e) {
        if (e instanceof RemoteFailure) console.log("remote" + e.status)
        else if (e instanceof RangeError) console.log("invalid")
        else if (e instanceof Error && e.message.startsWith("unsupported")) console.log("unsupported")
        else throw e
    }
}
const b = new Binding(SERVICEn, CONTRACTn, 64)
try { new Binding(SERVICEn, 0n, 64); throw new Error("contract drift") }
catch(e) { if (!(e instanceof RangeError)) throw e }
VECTORS
''',
    "go": r'''
package main
import (
    "fmt"
    "encoding/hex"
    "probe/binding"
)
func run(result []byte, err error) {
    switch status := err.(type) {
    case binding.RemoteFailure: fmt.Printf("remote%d\n", uint32(status))
    case nil:
        if len(result)==0 { fmt.Println("-") } else { fmt.Println(hex.EncodeToString(result)) }
    default:
        if err==binding.ErrUnsupported { fmt.Println("unsupported") } else if err==binding.ErrInvalid {
            fmt.Println("invalid")
        } else { panic(err) }
    }
}
func main() {
    b, err := binding.Bind(SERVICE, CONTRACT, 64)
    if err != nil { panic(err) }
    if _, err := binding.Bind(SERVICE, 0, 64); err == nil { panic("contract drift") }
VECTORS
}
''',
    "swift": r'''
func run(_ task: () throws -> [UInt8]) {
    do {
        let bytes = try task()
        print(bytes.isEmpty ? "-" : bytes.map { ($0 < 16 ? "0" : "") + String($0, radix: 16) }.joined())
    } catch Binding.Failure.invalid { print("invalid") }
      catch Binding.Failure.unsupported { print("unsupported") }
      catch Binding.Failure.remote(let status) { print("remote\(status)") }
      catch { fatalError("unexpected error") }
}
let b = try Binding(SERVICE, CONTRACT, 64)
guard (try? Binding(SERVICE, 0, 64)) == nil else { fatalError("contract drift") }
VECTORS
''',
    "cs": r'''
using System;
using RffiSdk;
static void Run(Func<byte[]> fn) {
    try {
        var bytes = fn();
        Console.WriteLine(bytes.Length == 0 ? "-" : Convert.ToHexString(bytes).ToLowerInvariant());
    } catch (RemoteFailure e) { Console.WriteLine("remote" + e.Status); }
      catch (ArgumentException) { Console.WriteLine("invalid"); }
      catch (NotSupportedException) { Console.WriteLine("unsupported"); }
}
var b = new Binding(SERVICEUL, CONTRACTUL, 64);
try { new Binding(SERVICEUL, 0, 64); throw new Exception("contract drift"); }
catch (ArgumentException) {}
VECTORS
''',
}


def prepare(language, path):
    driver = DRIVERS[language].replace("SERVICE", SERVICE).replace("CONTRACT", CONTRACT)
    driver = driver.replace("VECTORS", statements(language))
    if language == "go":
        (path / "go.mod").write_text("module probe\n\ngo 1.20\n")
        (path / "binding").mkdir()
        shutil.copyfile(BINDINGS / "service.go", path / "binding/service.go")
        (path / "main.go").write_text(driver)
        return [["go", "run", "-p=1", "main.go"]]
    if language == "cs":
        major = int(subprocess.check_output(["dotnet", "--version"], cwd=path, text=True).split(".")[0])
        require(major >= 8, ".NET 8 or higher required")
        (path / "Probe.csproj").write_text(
            '<Project Sdk="Microsoft.NET.Sdk"><PropertyGroup><OutputType>Exe</OutputType>'
            f'<TargetFramework>net{major}.0</TargetFramework></PropertyGroup></Project>')
        (path / "NuGet.Config").write_text("<configuration><packageSources><clear/></packageSources></configuration>")
        shutil.copyfile(BINDINGS / "service.cs", path / "service.cs")
        (path / "Program.cs").write_text(driver)
        return [["dotnet", "build", "-v:q", "--disable-build-servers"], ["dotnet", "run", "--no-build"]]
    if language == "swift":
        (path / "main.swift").write_text(driver)
        return [["swiftc", "-j", "1", str(BINDINGS / "service.swift"), "main.swift", "-o", "probe"], ["./probe"]]
    if language == "cpp":
        (path / "main.cpp").write_text(driver)
        return [["c++", "-std=c++20", "-I", str(BINDINGS), "main.cpp", "-o", "probe"], ["./probe"]]
    if language == "ts":
        shutil.copyfile(BINDINGS / "service.ts", path / "service.mts")
        (path / "main.mts").write_text(driver)
        return [["node", "--experimental-strip-types", "main.mts"]]
    shutil.copyfile(BINDINGS / "service.py", path / "service.py")
    (path / "main.py").write_text(driver)
    return [["python3", "-B", "main.py"]]


def verify(language):
    expected = [row[-1] for row in vectors()]
    with tempfile.TemporaryDirectory(dir=ROOT) as tmp:
        path = Path(tmp)
        (path / "tmp").mkdir()
        env = dict(os.environ, TMPDIR=str(path / "tmp"), GOWORK="off", GOPROXY="off", GOMAXPROCS="2",
                   GOCACHE=str(path / "go-cache"), CLANG_MODULE_CACHE_PATH=str(path / "modules"),
                   SWIFT_MODULECACHE_PATH=str(path / "modules"),
                   DOTNET_CLI_TELEMETRY_OPTOUT="1", DOTNET_NOLOGO="1", DOTNET_CLI_HOME=tmp)
        commands = prepare(language, path)
        for command in commands[:-1]:
            subprocess.run(command, check=True, cwd=path, env=env, timeout=120)
        actual = subprocess.check_output(commands[-1], text=True, cwd=path, env=env, timeout=120).splitlines()
        require(len(actual) == len(expected), f"{language}: result count mismatch")
        for i, (want, got) in enumerate(zip(expected, actual)):
            require(want == got, f"{language} vector {i + 1}: wanted {want}, received {got}")
    print(f"{language}: {len(expected)} vectors passed")


def check_inputs():
    fixture = ROOT / "probe.rfd"
    emit(fixture, check=True)
    source = fixture.read_text()
    header, *rows = source.splitlines(keepends=True)
    for malformed in (source[:-1], source.replace("echo", "renamed"), header + "".join(reversed(rows)),
                      source + rows[-1], source.replace("5253545200000001", "0000000000000000"),
                      source.replace("Call", "Invalid"), source.replace("None", "Never")):
        try:
            parse(malformed)
        except ValueError:
            continue
        raise AssertionError("malformed descriptor accepted")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("targets", nargs="*", help="py ts cpp swift go cs, default all")
    args = parser.parse_args()
    check_inputs()
    for target in args.targets or DRIVERS:
        require(target in DRIVERS, f"unknown language {target}")
        verify(target)
