"""Emit bindings from the UTF-8 RFD1 export of Service.rffiDescriptor()."""
import argparse
from dataclasses import dataclass
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parent
KOTLIN = ROOT.parent / "src/commonTest/kotlin/dev/shibasis/reaktor/remote/contract/GeneratedBinding.kt"
TARGETS = [KOTLIN, *(ROOT / "bindings" / f"service.{ext}" for ext in ("hpp", "ts", "py", "swift", "go", "cs"))]
KINDS = {"Call", "Stream", "ClientStream", "BidiStream", "Publish", "Deliver"}


def require(check, reason):
    if not check:
        raise ValueError(reason)


def fnv(value, width):
    result, prime = (0x811C9DC5, 16777619) if width == 32 else (0xCBF29CE484222325, 1099511628211)
    for byte in value.encode("utf-8"):
        result = (result ^ byte) * prime & ((1 << width) - 1)
    return f"{result:0{width // 4}x}"


def check_name(name):
    require(1 <= len(name.encode()) <= 255, "name length")
    require(all(ord(c) > 32 and c not in "/@\x7f" for c in name), "ambiguous name")


@dataclass(frozen=True)
class Operation:
    code: str
    name: str
    supported: bool

    @property
    def symbol(self):
        # Prefix all symbols. Escaping every non-alphanumeric byte keeps this transform injective.
        return "Op_" + "".join(chr(c) if chr(c).isascii() and chr(c).isalnum() and c != 90 else f"Z{c:02x}"
                               for c in self.name.encode())


def parse(text):
    require(text.endswith("\n"), "missing final LF")
    heading, *rows = text[:-1].split("\n")
    marker, service, version = heading.split("\t")
    check_name(service)
    require(marker == "RFD1" and re.fullmatch("[1-9][0-9]{0,9}", version) and int(version) <= 2147483647,
            "unsupported descriptor or service version")
    require(1 <= len(rows) <= 65535, "invalid operation count")
    identity = f"{service}@{version}"
    operations = []
    for row in rows:
        code, name, kind, request, response, effect, retry, mask = row.split("\t")
        check_name(name)
        require(code == fnv(f"{identity}/{name}", 32), "operation ID drift")
        require(not operations or code > operations[-1].code, "duplicate, colliding or unordered operations")
        require(kind in KINDS and re.fullmatch("[0-9a-f]{16}", mask), "unknown kind or malformed mask")
        require(re.fullmatch("[A-Za-z][A-Za-z0-9]{0,63}", effect), "invalid effect")
        require(retry in ("None", "Natural", "Keyed"), "invalid idempotency")
        for codec in (request, response):
            require(re.fullmatch("[0-9a-f]{8}/[0-9a-f]{16}", codec) and
                    all(int(word, 16) != 0 for word in codec.split("/")), "invalid codec identity")
        operations.append(Operation(code, name, kind == "Call" and int(mask, 16) == 0))
    return fnv(identity, 64), fnv(text, 64), operations


def render(ext, text):
    service, contract, ops = parse(text)
    hashes = (("ServiceHash", service), ("ContractHash", contract))
    supported = [o for o in ops if o.supported]
    if ext == "kt":
        lines = [f"    const val {k}: ULong = 0x{v}uL" for k, v in hashes]
        lines += [f"    const val {o.symbol}: UInt = 0x{o.code}u" for o in ops]
        lines += ["    val descriptor = ServiceDescriptor.parse(buildString {"]
        for row in text[:-1].split("\n"):
            # Escape all characters outside printable ASCII, including Kotlin interpolation.
            units = row.encode("utf-16-be")
            chars = [int.from_bytes(units[i:i + 2], "big") for i in range(0, len(units), 2)]
            parts = [chr(c) if 32 <= c <= 126 and chr(c) not in '\\"$' else
                     ("\\t" if c == 9 else f"\\u{c:04x}") for c in chars]
            chunk = ""
            for part in parts:
                if len(chunk) + len(part) > 88:
                    lines.append(f'        append("{chunk}")')
                    chunk = ""
                chunk += part
            lines.append(f'        appendLine("{chunk}")')
        lines.append("    })")
    elif ext == "hpp":
        lines = [f"inline constexpr uint64_t {k} = 0x{v}ULL;" for k, v in hashes]
        lines += [f"inline constexpr uint32_t {o.symbol} = 0x{o.code}u;" for o in ops]
        lines += ["inline bool supported(uint32_t op) { return " +
                  (" || ".join("op == " + o.symbol for o in supported) or "false") + "; }"]
    elif ext == "ts":
        lines = [f"export const {k} = 0x{v}n" for k, v in hashes]
        lines += [f"export const {o.symbol} = 0x{o.code}" for o in ops]
        lines += ["const supported = new Set<number>([" + ", ".join(o.symbol for o in supported) + "])"]
    elif ext == "py":
        lines = [f"{k} = 0x{v}" for k, v in hashes]
        lines += [f"{o.symbol} = 0x{o.code}" for o in ops]
        lines += ["_SUPPORTED = frozenset([" + ", ".join(o.symbol for o in supported) + "])"]
    elif ext == "swift":
        lines = [f"    public static let {k}: UInt64 = 0x{v}" for k, v in hashes]
        lines += [f"    public static let {o.symbol}: UInt32 = 0x{o.code}" for o in ops]
        lines += ["    private static let supported: Set<UInt32> = [" + ", ".join(o.symbol for o in supported) + "]"]
    elif ext == "go":
        lines = [f"const {k} uint64 = 0x{v}" for k, v in hashes]
        lines += [f"const {o.symbol} uint32 = 0x{o.code}" for o in ops]
        expr = " || ".join("op == " + o.symbol for o in supported) or "false"
        lines += ["", "func supported(op uint32) bool { return " + expr + " }", ""]
    elif ext == "cs":
        lines = [f"    public const ulong {k} = 0x{v}UL;" for k, v in hashes]
        lines += [f"    public const uint {o.symbol} = 0x{o.code}U;" for o in ops]
        expr = " || ".join("op == " + o.symbol for o in supported) or "false"
        lines += ["    private static bool Supported(uint op) => " + expr + ";"]
    else:
        raise ValueError(ext)
    return "\n".join(lines) + "\n"


def kotlin_vectors(check):
    path = KOTLIN.with_name("SharedVectors.kt")
    lines = ["package dev.shibasis.reaktor.remote.contract", "",
             "/** Generated from sdk/vectors.tsv. */", "internal val sharedVectors = listOf("]
    for row in (ROOT / "vectors.tsv").read_text().splitlines():
        if row.startswith("#"):
            continue
        require(re.fullmatch("[0-9A-Za-z\\t-]+", row), "malformed vector")
        parts = [row[i:i + 80].replace("\t", "\\t") for i in range(0, len(row), 80)]
        lines.append('    "' + '" +\n        "'.join(parts) + '",')
    data = ("\n".join(lines) + "\n)\n").encode()
    if check:
        require(path.read_bytes() == data, "stale Kotlin vectors")
    else:
        path.write_bytes(data)


def emit(descriptor, destination=None, check=False):
    text = descriptor.read_bytes().decode("utf-8")
    parse(text)
    if not destination:
        kotlin_vectors(check)
    if destination:
        destination.mkdir(parents=True, exist_ok=True)
    for template in TARGETS:
        ext = template.suffix[1:]
        prefix = "# " if ext == "py" else "// "
        before, tail = template.read_text().split(prefix + "BEGIN RFD1\n")
        _, after = tail.split(prefix + "END RFD1\n")
        source = before + prefix + "BEGIN RFD1\n" + render(ext, text) + prefix + "END RFD1\n" + after
        path = destination / template.name if destination else template
        if check:
            require(path.read_bytes() == source.encode(), f"stale binding: {path.name}")
        else:
            path.write_bytes(source.encode())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--descriptor", type=Path, default=ROOT / "probe.rfd")
    parser.add_argument("--out", type=Path)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    if not args.out and args.descriptor != ROOT / "probe.rfd":
        parser.error("--out is required for a custom descriptor")
    emit(args.descriptor, args.out, args.check)
