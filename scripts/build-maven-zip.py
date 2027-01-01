"""Package one version of a locally published Inquiry Maven repository (Python 3.11+)."""

import argparse
import hashlib
from pathlib import Path
import re
from tempfile import NamedTemporaryFile
from zipfile import ZipFile, ZipInfo


GROUP = "io.github.inquiry-dev"
PLUGIN_ID = "io.github.inquirydev.gradle"
LIBRARIES = (
    "inquiry-core",
    "inquiry-native",
    "inquiry-model-openai",
    "inquiry-model-anthropic",
    "inquiry-ui-operation",
    "inquiry-ui-screenshot",
)
PUBLICATIONS = [
    *((GROUP, name, ("aar", "pom", "module")) for name in LIBRARIES),
    (GROUP, "inquiry-bom", ("pom", "module")),
    (GROUP, "inquiry-gradle-plugin", ("jar", "pom", "module")),
    (PLUGIN_ID, f"{PLUGIN_ID}.gradle.plugin", ("pom",)),
]


def write_bundle(repository, version, output):
    # Gradle stamps Maven snapshots with a timestamp. This archive uses fixed Maven paths.
    if (not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]*", version)
            or version.endswith((".", "-SNAPSHOT"))):
        raise ValueError("Specify a fixed Inquiry version such as 0.1.0-local")
    if output.is_relative_to(repository):
        raise ValueError("Write the ZIP outside the source Maven repository")

    artifacts = sorted(
        Path(*group.split("."), module, version, f"{module}-{version}.{extension}")
        for group, module, extensions in PUBLICATIONS for extension in extensions
    )
    with NamedTemporaryFile(dir=output.parent, suffix=".zip", delete=False) as temp:
        staged = Path(temp.name)
    try:
        with ZipFile(staged, "w") as archive:
            manifest = []
            for path in artifacts:
                published = repository / path
                checksum = published.with_name(f"{published.name}.sha256")
                contents = published.read_bytes()
                sidecar = checksum.read_bytes()
                digest = hashlib.sha256(contents).hexdigest()
                if sidecar.strip().lower() != digest.encode("ascii"):
                    raise ValueError(f"Published SHA-256 does not match {published}")
                name = f"repository/{path.as_posix()}"
                for entry, data in ((name, contents), (f"{name}.sha256", sidecar)):
                    # Fixed entry metadata makes repeated packaging of the same bytes reproducible.
                    archive.writestr(ZipInfo(entry), data)
                    manifest.append(f"{hashlib.sha256(data).hexdigest()}  {entry}\n")
            archive.writestr(ZipInfo("SHA256SUMS"), "".join(manifest))
        staged.replace(output)
    finally:
        staged.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", type=Path, help="Gradle's InquiryLocal Maven output directory")
    parser.add_argument("version", help="Exact published Inquiry version to package")
    parser.add_argument("zip", type=Path, help="ZIP to write in an existing output directory")
    args = parser.parse_args()
    try:
        write_bundle(args.repository.resolve(), args.version, args.zip.resolve())
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
