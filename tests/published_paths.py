"""Fail when a published artifact records a directory of the machine that built it.

Pass the publication repository, APKs or other build outputs. Archives are opened
recursively. The source tree, INQUIRY_BUILD_DIR, the Gradle user home and the user
profile are always forbidden; add other build roots with --forbid.
"""

import argparse
import os
from io import BytesIO
from pathlib import Path
import struct
import sys
import zlib
from zipfile import ZipFile, is_zipfile


ARTIFACTS = {".aar", ".apk", ".jar", ".module", ".pom"}
SHF_COMPRESSED = 0x800


def default_roots():
    profile = Path.home()
    roots = [Path(__file__).resolve().parents[1], profile,
             os.environ.get("GRADLE_USER_HOME") or profile / ".gradle"]
    # HOME and USERPROFILE can differ, for example under Git Bash.
    roots.extend(os.environ.get(name) for name in ("HOME", "USERPROFILE", "INQUIRY_BUILD_DIR"))
    return [str(root) for root in roots if root]


def normalize(data):
    """Compare paths without regard to case, slash direction or escaping."""
    data = data.lower().replace(b"\\", b"/")
    while b"//" in data:
        data = data.replace(b"//", b"/")
    return data


def needles(roots):
    found = {}
    for root in roots:
        for spelling in {os.path.abspath(root), os.path.realpath(root)}:
            path = spelling.replace("\\", "/").rstrip("/")
            # A bare drive or filesystem root would match unrelated text.
            if path.count("/") == 0 or path == "/root":
                continue
            for encoding in ("utf-8", "utf-16-le"):
                found[normalize(path.encode(encoding))] = path
    if not found:
        raise ValueError(f"No usable directory to search for in {roots}")
    return found


def compressed_sections(data):
    """Return the inflated contents of an ELF file's compressed sections."""
    wide = data[4] == 2
    table, = struct.unpack_from("<Q" if wide else "<I", data, 40 if wide else 32)
    size, count = struct.unpack_from("<HH", data, 58 if wide else 46)
    for index in range(count):
        header = table + index * size
        flags, = struct.unpack_from("<Q" if wide else "<I", data, header + 8)
        if flags & SHF_COMPRESSED:
            offset, length = struct.unpack_from("<QQ" if wide else "<II", data, header + (24 if wide else 16))
            yield zlib.decompress(data[offset + (24 if wide else 12):offset + length])


def scan(label, data, search, findings):
    stream = BytesIO(data)
    if data[:2] == b"PK" and is_zipfile(stream):
        with ZipFile(stream) as archive:
            findings.extend(leaks(label, archive.comment, search))
            for entry in archive.infolist():
                findings.extend(leaks(label, entry.filename.encode("utf-8") + b"\0" + entry.comment, search))
                scan(f"{label}!{entry.filename}", archive.read(entry), search, findings)
    findings.extend(leaks(label, data, search))
    if data[:4] == b"\x7fELF":
        for section in compressed_sections(data):
            findings.extend(leaks(f"{label} (compressed section)", section, search))


def leaks(label, data, search):
    haystack = normalize(data)
    return [f"{label}: contains {path}" for needle, path in search.items() if needle in haystack]


def check_artifacts(paths, roots):
    search = needles(roots)
    findings = []
    count = 0
    for path in map(Path, paths):
        files = [path] if path.is_file() else sorted(
            file for file in path.rglob("*") if file.suffix in ARTIFACTS and file.is_file())
        if not files:
            raise ValueError(f"No artifacts to check at {path}")
        for file in files:
            scan(str(file), file.read_bytes(), search, findings)
        count += len(files)
    return count, list(dict.fromkeys(findings))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifacts", nargs="+", help="Artifact files, or directories to search for them")
    parser.add_argument("--forbid", action="append", default=[], help="Another directory that must not appear")
    args = parser.parse_args()
    try:
        count, findings = check_artifacts(args.artifacts, default_roots() + args.forbid)
    except ValueError as error:
        sys.exit(str(error))
    if findings:
        sys.exit("\n".join(findings + [f"{len(findings)} build-machine paths found in published artifacts"]))
    print(f"Checked {count} artifacts: no build-machine paths")


if __name__ == "__main__":
    main()
