"""Check, sign and verify a fixed-version Inquiry Central bundle with local GnuPG."""

import argparse
import hashlib
import io
from pathlib import Path
import re
import runpy
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

PUBLICATIONS = runpy.run_path(str(Path(__file__).with_name("build-maven-zip.py")))["PUBLICATIONS"]
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
POM_FIELDS = ("name", "description", "url", "licenses/license/name", "licenses/license/url",
              "developers/developer/name", "developers/developer/url", "scm/url",
              "scm/connection", "scm/developerConnection")


def artifacts(version):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", version) or version.endswith((".", "-SNAPSHOT")):
        raise ValueError("Expected a fixed Maven version")
    for group, module, extensions in PUBLICATIONS:
        stem = f"{group.replace('.', '/')}/{module}/{version}/{module}-{version}"
        for extension in extensions:
            yield f"{stem}.{extension}"
        if "aar" in extensions or "jar" in extensions:
            yield f"{stem}-sources.jar"
            yield f"{stem}-javadoc.jar"


def check(name, data):
    if not data:
        raise ValueError(f"Empty artifact: {name}")
    if name.endswith(".pom"):
        pom = ET.fromstring(data)
        ns = {"": "http://maven.apache.org/POM/4.0.0"}
        group, module, version, _ = name.rsplit("/", 3)
        for field, expected in zip(("groupId", "artifactId", "version"),
                                   (group.replace("/", "."), module, version)):
            if pom.findtext(field, namespaces=ns) != expected:
                raise ValueError(f"{name}: incorrect {field}")
        for field in POM_FIELDS:
            if not pom.findtext(field, "", ns).strip():
                raise ValueError(f"{name}: missing {field}")
    if name.endswith((".jar", ".aar")):
        with ZipFile(io.BytesIO(data)) as archive:
            if archive.testzip() or not archive.namelist():
                raise ValueError(f"Invalid archive: {name}")
            for classifier, suffixes in (("sources", (".kt", ".java", ".c")),
                                         ("javadoc", (".html", ".md"))):
                if name.endswith(f"-{classifier}.jar") and not any(
                        entry.endswith(suffixes) for entry in archive.namelist()):
                    raise ValueError(f"{name}: missing {classifier}")


def checksum(data, algorithm):
    return hashlib.new(algorithm, data, usedforsecurity=False).hexdigest().encode()


def load_repository(repository, version):
    result = {}
    for name in artifacts(version):
        data = (repository / name).read_bytes()
        check(name, data)
        if (repository / (name + ".sha256")).read_bytes().strip() != checksum(data, "sha256"):
            raise ValueError(f"{name}: Gradle SHA-256 mismatch")
        result[name] = data
    return result


def verify(bundle, version, fingerprint):
    expected = set(artifacts(version))
    with ZipFile(bundle) as archive, tempfile.TemporaryDirectory() as tmp:
        entries = {name + "." + ext for name in expected for ext in (*CHECKSUMS, "asc")} | expected
        if set(archive.namelist()) != entries or len(archive.namelist()) != len(entries):
            raise ValueError("Unexpected, duplicate or missing Central bundle entries")
        signature = Path(tmp) / "signature.asc"
        for name in sorted(expected):
            data = archive.read(name)
            check(name, data)
            for algorithm in CHECKSUMS:
                if archive.read(f"{name}.{algorithm}") != checksum(data, algorithm):
                    raise ValueError(f"{name}: {algorithm} mismatch")
            signature.write_bytes(archive.read(name + ".asc"))
            result = subprocess.run(
                ["gpg", "--batch", "--no-auto-key-retrieve", "--status-fd=1", "--verify", str(signature), "-"],
                input=data, capture_output=True)
            valid = [line.split() for line in result.stdout.decode().splitlines()
                     if line.startswith("[GNUPG:] VALIDSIG ")]
            if result.returncode or len(valid) != 1 or valid[0][-1] != fingerprint:
                raise ValueError(f"{name}: no valid signature for {fingerprint}")
    print(f"Verified {len(expected)} signatures and {len(expected)*len(CHECKSUMS)} checksums")


def sign(files, version, fingerprint, output):
    if output.exists():
        raise FileExistsError(output)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        bundle = Path(tmp) / "bundle.zip"
        with ZipFile(bundle, "w") as archive:
            for name, data in files.items():
                signature = subprocess.run(
                    ["gpg", "--local-user", fingerprint, "--armor", "--detach-sign", "--output", "-"],
                    input=data, stdout=subprocess.PIPE, check=True).stdout
                archive.writestr(name, data)
                archive.writestr(name + ".asc", signature)
                for algorithm in CHECKSUMS:
                    archive.writestr(f"{name}.{algorithm}", checksum(data, algorithm))
        verify(bundle, version, fingerprint)
        bundle.rename(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("check", "sign", "verify"))
    parser.add_argument("version")
    parser.add_argument("--repository", type=Path)
    parser.add_argument("--bundle", type=Path)
    parser.add_argument("--fingerprint", type=str.upper)
    args = parser.parse_args()
    if args.action != "verify" and not args.repository:
        parser.error("check and sign require --repository")
    if args.action != "check" and (not args.bundle or not re.fullmatch("[0-9A-F]{40}", args.fingerprint or "")):
        parser.error("sign and verify require --bundle and a full primary key --fingerprint")
    try:
        if args.action == "verify":
            verify(args.bundle, args.version, args.fingerprint)
        else:
            files = load_repository(args.repository, args.version)
            print(f"Checked {len(files)} files across {len(PUBLICATIONS)} publications", flush=True)
            if args.action == "sign":
                sign(files, args.version, args.fingerprint, args.bundle)
    except (OSError, ValueError, BadZipFile, ET.ParseError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
