"""Summarize synthetic OCR instrumentation and fail closed on missing safety evidence."""

import argparse
import json
import math
from pathlib import Path
import re
import zipfile


PREFIX = "INSTRUMENTATION_STATUS: inquiry_ocr="
SAMPLE_COUNT = 30
FIXTURE_COUNT = 13
SENSITIVE_COUNT = 6
APK_LIMIT = 20_000_000


def read_run(path):
    output = path.read_text(encoding="utf-8-sig", errors="replace")
    records = [line[len(PREFIX):] for line in output.splitlines() if line.startswith(PREFIX)]
    if len(records) != 1:
        raise ValueError("expected exactly one measurement record")
    run = json.loads(records[0])
    if type(run) is not dict or run.get("version") != 1:
        raise ValueError("unsupported measurement record")
    for field in ("model", "android"):
        value = run.get(field)
        if not isinstance(value, str) or not re.fullmatch(r"[\w .()+/-]{1,80}", value):
            raise ValueError("invalid device metadata")
    for field in ("sdk", "fixtures_passed", "sensitive_blocked", "startup_ms",
                  "clients_open_ms", "peak_extra_pss_kib", "deadline_ms"):
        if type(run.get(field)) is not int or run[field] < 0:
            raise ValueError("invalid numeric metric")
    for field in ("play_services", "faults_passed"):
        if type(run.get(field)) is not bool:
            raise ValueError("invalid outcome")
    samples = run.get("warm_ms")
    if (not isinstance(samples, list) or len(samples) > SAMPLE_COUNT
            or any(type(ms) is not int or ms < 0 for ms in samples)):
        raise ValueError("invalid latency samples")

    p95 = sorted(samples)[math.ceil(0.95 * len(samples)) - 1] if samples else None
    completed = (
        "INSTRUMENTATION_CODE: -1" in output.splitlines()
        and re.search(r"^OK \(1 test\)\s*$", output, re.MULTILINE) is not None
    )
    safety = (
        completed
        and run["fixtures_passed"] == FIXTURE_COUNT
        and run["sensitive_blocked"] == SENSITIVE_COUNT
        and run["faults_passed"]
        and len(samples) == SAMPLE_COUNT
        and 7_950 <= run["deadline_ms"] <= 8_250
    )
    return {
        "sdk": run["sdk"], "play_services": run["play_services"],
        "model": run["model"], "android": run["android"],
        "status": "pass" if safety else "fail",
        "fixtures_passed": run["fixtures_passed"], "sensitive_blocked": run["sensitive_blocked"],
        "warm_samples": len(samples), "deadline_ms": run["deadline_ms"],
        "clients_open_ms": run["clients_open_ms"],
        "startup_ms": run["startup_ms"], "startup_target_met": 0 < run["startup_ms"] <= 3000,
        "warm_p95_ms": p95, "p95_target_met": p95 is not None and p95 <= 2000,
        "peak_extra_pss_kib": run["peak_extra_pss_kib"],
        "memory_target_met": 0 < run["peak_extra_pss_kib"] * 1024 <= 150_000_000,
    }


def measure_apks(paths):
    abi_sets = []
    for path in paths:
        with zipfile.ZipFile(path) as apk:
            abi_sets.append({name.split("/")[1] for name in apk.namelist()
                             if name.startswith("lib/") and name.endswith(".so")})
    if len(abi_sets[0]) != 1 or abi_sets[0] != abi_sets[1]:
        raise ValueError("APK pair must have the same single native ABI")
    baseline, screenshot = (path.stat().st_size for path in paths)
    delta = screenshot - baseline
    if delta <= 0:
        raise ValueError("screenshot APK must be larger than the baseline")
    return {
        "abi": next(iter(abi_sets[0])), "baseline_bytes": baseline,
        "screenshot_bytes": screenshot, "delta_bytes": delta, "size_target_met": delta <= APK_LIMIT,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--latest-api", type=int, required=True)
    parser.add_argument("--run", type=Path, action="append", default=[])
    parser.add_argument("--apks", nargs=2, type=Path, metavar=("BASELINE", "SCREENSHOT"))
    parser.add_argument("--scoped-safety", choices=("passed", "failed", "unrun"), default="unrun")
    args = parser.parse_args()
    if args.latest_api <= 30:
        parser.error("latest supported API must be newer than Android 11 (API 30)")

    errors = []
    matrix = {(sdk, play): {"sdk": sdk, "play_services": play, "status": "unrun"}
              for sdk in (30, args.latest_api) for play in (False, True)}
    seen = set()
    for index, path in enumerate(args.run, start=1):
        try:
            run = read_run(path)
            key = run["sdk"], run["play_services"]
            if key not in matrix or key in seen:
                raise ValueError("run does not occupy a unique required matrix cell")
            seen.add(key)
            matrix[key] = run
        except (ValueError, OSError):
            errors.append(f"run {index} is invalid, incomplete, or duplicated")

    apks = None
    if args.apks:
        try:
            apks = measure_apks(args.apks)
        except (ValueError, OSError, zipfile.BadZipFile):
            errors.append("APK pair is invalid or has unmatched native ABIs")

    safety = (not errors and args.scoped_safety == "passed"
              and all(row["status"] == "pass" for row in matrix.values()))
    print(json.dumps({
        "release": "safety_checks_passed" if safety else "blocked",
        "scoped_safety": args.scoped_safety, "matrix": list(matrix.values()),
        "apk_size": apks, "invalid_inputs": errors,
    }, indent=2))
    return 0 if safety else 1


if __name__ == "__main__":
    raise SystemExit(main())
