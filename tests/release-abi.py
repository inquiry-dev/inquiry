"""Compare JVM signatures and the native public exports from two Maven repositories."""

import argparse
import difflib
import io
from pathlib import Path
import subprocess
from zipfile import ZipFile

from aar_packaging import ABI_64, GROUP, LIBRARIES


def publication(repository, module, version):
    return repository.joinpath(*GROUP.split("."), module, version, f"{module}-{version}.aar")


def signatures(archive, javap, output):
    jar = archive.read("classes.jar")
    output.write_bytes(jar)
    with ZipFile(io.BytesIO(jar)) as classes:
        names = sorted(
            name.removesuffix(".class").replace("/", ".")
            for name in classes.namelist()
            if name.startswith("io/github/inquirydev/") and name.endswith(".class")
            and not name.endswith("/R.class") and "/R$" not in name
        )
    # Batch the class names to stay within the Windows command-line limit.
    blocks = []
    for offset in range(0, len(names), 50):
        listing = subprocess.check_output(
            [javap, "-protected", "-s", "-classpath", output, *names[offset:offset + 50]],
            encoding="utf-8",
        )
        for block in listing.split("Compiled from "):
            lines = block.strip().splitlines()[1:]
            if lines and lines[0].startswith(("public ", "protected ")):
                blocks.append("\n".join(lines))
    return "\n\n".join(blocks)


def native_interface(archive, nm, output):
    header = archive.read("prefab/modules/inquiry/include/inquiry.h").decode("utf-8")
    results = {"header": header}
    for abi in sorted(ABI_64):
        output.write_bytes(archive.read(f"prefab/modules/inquiry/libs/android.{abi}/libinquiry.so"))
        listing = subprocess.check_output([nm, "-D", "--defined-only", "--format=posix", output], text=True)
        symbols = [line.split()[0] for line in listing.splitlines() if line.startswith("inquiry_")]
        if not symbols:
            raise RuntimeError(f"No C ABI exports for {abi}")
        results[abi] = "\n".join(sorted(symbols)) + "\n"
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--baseline-version", default="0.1.0-local")
    parser.add_argument("--candidate-version", default="0.1.0-local")
    parser.add_argument("--javap", required=True)
    parser.add_argument("--nm", required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True)
    for module in LIBRARIES:
        listings = []
        for repository, version in (
            (args.baseline, args.baseline_version), (args.candidate, args.candidate_version)
        ):
            with ZipFile(publication(repository, module, version)) as archive:
                listing = {"jvm": signatures(archive, args.javap, args.output / "classes.jar") + "\n"}
                if module == "inquiry-native":
                    listing.update(native_interface(archive, args.nm, args.output / "libinquiry.so"))
                listings.append(listing)
        for surface in listings[0]:
            previous, current = (listing[surface].splitlines(keepends=True) for listing in listings)
            diff = "".join(difflib.unified_diff(previous, current, "baseline", "candidate", n=3))
            (args.output / f"{module}-{surface}.diff").write_text(diff, encoding="utf-8")
            print(f"{module}/{surface} {'changed' if diff else 'identical'}")


if __name__ == "__main__":
    main()
