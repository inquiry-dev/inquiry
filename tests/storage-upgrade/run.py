"""Run the public SDK upgrade probe with release AARs and a fresh JVM per phase."""

import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import time
from zipfile import ZipFile


OLD_ARTIFACTS = {
    "legacy": (
        "8f16928527c3587d48c5c9bbf7e59f017cdd4fe4",
        "71d845e4669cdc3c29978761c7eb7c27ede11b4450bb382f5c318ea528c94f63",
    ),
    "recovery": (
        "978d1d4d438956d1c46418cbc04a82221812a887",
        "e2bacad3a5920cd42725591271f7bd02f9ddeec8aa37f441a26e162e6d7a899b",
    ),
}
SCENARIOS = (
    "legacy", "legacy-effect", "approval", "effect", "missing-model", "removed-tool", "expired-file",
    "revoked-approval", "no-trace", "trace-write-fails",
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def snapshot(root):
    return {file.relative_to(root): digest(file) for file in root.rglob("*") if file.is_file()}


def cached(cache, group, artifact, version):
    candidates = sorted((cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
    if len(candidates) != 1:
        raise RuntimeError(f"Expected one cached {group}:{artifact}:{version}, found {candidates}")
    return candidates[0]


def logged(command, log):
    print(subprocess.list2cmdline(command), flush=True)
    with log.open("wb") as output:
        result = subprocess.run(command, stdout=output, stderr=subprocess.STDOUT, timeout=90)
    print(log.read_text(errors="replace"), end="", flush=True)
    result.check_returncode()


def write_and_kill(command, log):
    print(subprocess.list2cmdline(command), flush=True)
    with log.open("wb") as output, subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT) as writer:
        try:
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline and writer.poll() is None:
                if "ready" in log.read_text(errors="replace").splitlines():
                    break
                time.sleep(0.05)
            else:
                raise RuntimeError(f"Writer failed to reach its persisted checkpoint. See {log}")
        finally:
            if writer.poll() is None:
                writer.kill()
            writer.wait(timeout=10)
    print(f"Writer reached checkpoint and was killed. JVM exit {writer.returncode}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--legacy-aar", type=Path, required=True)
    parser.add_argument("--recovery-aar", type=Path, required=True)
    parser.add_argument("--legacy-sha256", default=OLD_ARTIFACTS["legacy"][1])
    parser.add_argument("--recovery-sha256", default=OLD_ARTIFACTS["recovery"][1])
    parser.add_argument("--candidate-aar", type=Path, required=True)
    parser.add_argument("--candidate-revision", required=True)
    parser.add_argument("--android-jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="A new directory for logs and fixtures")
    parser.add_argument("--gradle-user-home", type=Path, required=True)
    args = parser.parse_args()
    if not args.android_jar.is_file():
        parser.error("--android-jar must point to an Android SDK platform or unit-test stub JAR")

    output = args.output.resolve()
    output.mkdir(parents=True)
    temp = output / "tmp"
    temp.mkdir()
    java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
    jvm = [str(java), f"-Djava.io.tmpdir={temp}", f"-Duser.home={output}"]
    cache = args.gradle_user_home / "caches/modules-2/files-2.1"
    kotlin = "org.jetbrains.kotlin"
    kotlinx = "org.jetbrains.kotlinx"
    stdlib = cached(cache, kotlin, "kotlin-stdlib", "2.2.10")
    coroutines = cached(cache, kotlinx, "kotlinx-coroutines-core-jvm", "1.10.2")
    annotations = cached(cache, "org.jetbrains", "annotations", "23.0.0")
    compiler = [
        cached(cache, kotlin, "kotlin-compiler-embeddable", "2.2.10"),
        cached(cache, kotlin, "kotlin-reflect", "1.6.10"),
        cached(cache, kotlin, "kotlin-script-runtime", "2.2.10"),
        cached(cache, kotlin, "kotlin-daemon-embeddable", "2.2.10"),
        stdlib, coroutines, annotations,
    ]
    dependencies = [
        stdlib, coroutines, annotations, args.android_jar,
        cached(cache, kotlinx, "kotlinx-serialization-core-jvm", "1.9.0"),
        cached(cache, kotlinx, "kotlinx-serialization-json-jvm", "1.9.0"),
    ]
    fixture = Path(__file__).resolve().parent

    def classpath(files):
        return os.pathsep.join(str(file.resolve()) for file in files)

    def prepare(label, artifact, revision, expected_hash, source):
        actual_hash = digest(artifact)
        if expected_hash is not None and actual_hash != expected_hash:
            raise RuntimeError(f"{label} AAR checksum mismatch: {actual_hash}")
        print(f"{label}: {revision} AAR SHA-256 {actual_hash} ({artifact})", flush=True)
        sdk = output / f"{label}-sdk.jar"
        with ZipFile(artifact) as aar:
            sdk.write_bytes(aar.read("classes.jar"))
        print(f"{label}: classes.jar SHA-256 {digest(sdk)}", flush=True)
        consumer = output / f"{label}-consumer.jar"
        runtime = [sdk, *dependencies]
        logged(jvm + [
            "-cp", classpath(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-stdlib", "-no-reflect", "-classpath", classpath(runtime), "-d", str(consumer),
            str(fixture / "UpgradeFixture.kt"), str(fixture / source),
        ], output / f"{label}-compile.log")
        return jvm + ["-cp", classpath([consumer, *runtime]), Path(source).stem + "Kt"]

    writers = {
        "legacy": prepare("legacy", args.legacy_aar, OLD_ARTIFACTS["legacy"][0], args.legacy_sha256, "UpgradeWriter.kt"),
        "recovery": prepare(
            "recovery", args.recovery_aar, OLD_ARTIFACTS["recovery"][0], args.recovery_sha256, "UpgradeWriter.kt",
        ),
    }
    reader = prepare("candidate", args.candidate_aar, args.candidate_revision, None, "UpgradeProbe.kt")
    for scenario in SCENARIOS:
        store = output / scenario
        store.mkdir()
        writer = writers["legacy" if scenario.startswith("legacy") else "recovery"]
        write_and_kill(writer + [str(store), scenario], output / f"{scenario}-write.log")
        original = snapshot(store)
        logged(reader + ["inspect", str(store), scenario], output / f"{scenario}-inspect.log")
        if snapshot(store) != original:
            raise RuntimeError(f"Passive reads modified {scenario} records")
        logged(reader + ["resume", str(store), scenario], output / f"{scenario}-resume.log")
        logged(reader + ["verify", str(store), scenario], output / f"{scenario}-verify.log")
    print(f"Passed {len(SCENARIOS)} separate-process upgrades", flush=True)


if __name__ == "__main__":
    main()
