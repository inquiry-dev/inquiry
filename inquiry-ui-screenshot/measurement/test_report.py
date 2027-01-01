import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

from report import measure_apks, read_run


REPORT = Path(__file__).with_name("report.py")
PASSING = {
    "version": 1, "sdk": 30, "play_services": False, "model": "Fixture Phone",
    "android": "11", "fixtures_passed": 13, "sensitive_blocked": 6, "faults_passed": True,
    "deadline_ms": 8010, "startup_ms": 3200, "clients_open_ms": 200,
    "peak_extra_pss_kib": 100_000, "warm_ms": list(reversed(range(1973, 2003))),
}


def write_run(path, record, completed=True):
    output = "INSTRUMENTATION_STATUS: inquiry_ocr=" + json.dumps(record)
    if completed:
        output += "\nINSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"
    path.write_text(output, encoding="utf-8")
    return path


class ReportTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.scratch = Path(scratch.name)

    def test_missing_device_evidence_blocks_release(self):
        result = subprocess.run(
            [sys.executable, str(REPORT), "--latest-api", "37"],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(1, result.returncode)
        report = json.loads(result.stdout)
        self.assertEqual("blocked", report["release"])
        self.assertEqual(["unrun"] * 4, [row["status"] for row in report["matrix"]])

    def test_nearest_rank_and_engineering_misses(self):
        run = read_run(write_run(self.scratch / "run.txt", PASSING))
        self.assertEqual("pass", run["status"])
        self.assertEqual(2001, run["warm_p95_ms"])
        self.assertFalse(run["p95_target_met"])
        self.assertFalse(run["startup_target_met"])
        self.assertTrue(run["memory_target_met"])
        self.assertNotIn("warm_ms", run)

    def test_missed_sensitive_case_missed_deadline_and_incomplete_runs_fail(self):
        path = self.scratch / "run.txt"
        for changes in ({"sensitive_blocked": 5}, {"deadline_ms": 8400},
                        {"faults_passed": False}, {"warm_ms": []}):
            with self.subTest(changes=changes):
                self.assertEqual("fail", read_run(write_run(path, PASSING | changes))["status"])
        self.assertEqual("fail", read_run(write_run(path, PASSING, completed=False))["status"])

    def test_four_distinct_physical_results_and_scoped_attestation_required(self):
        args = [sys.executable, str(REPORT), "--latest-api", "37"]
        for sdk in (30, 37):
            for play in (True, False):
                path = self.scratch / f"{sdk}-{play}.txt"
                write_run(path, PASSING | {"sdk": sdk, "play_services": play})
                args += ["--run", str(path)]
        for more, expected in (([], 1), (["--scoped-safety", "passed"], 0),
                               (["--scoped-safety", "passed", *args[-2:]], 1)):
            result = subprocess.run(args + more, capture_output=True, text=True, check=False)
            self.assertEqual(expected, result.returncode)

    def test_apk_delta_uses_signed_file_sizes_and_requires_matched_abi(self):
        baseline, screenshot = self.scratch / "before.apk", self.scratch / "after.apk"
        with zipfile.ZipFile(baseline, "w") as apk:
            apk.writestr("lib/arm64-v8a/libhost.so", "fixture")
        with zipfile.ZipFile(screenshot, "w") as apk:
            apk.writestr("lib/arm64-v8a/libhost.so", "fixture")
            apk.writestr("lib/arm64-v8a/libocr.so", "synthetic OCR")
        delta = measure_apks([baseline, screenshot])
        self.assertEqual(screenshot.stat().st_size - baseline.stat().st_size, delta["delta_bytes"])
        self.assertTrue(delta["size_target_met"])
        with zipfile.ZipFile(screenshot, "a") as apk:
            apk.writestr("lib/x86_64/libocr.so", "synthetic OCR")
        with self.assertRaises(ValueError):
            measure_apks([baseline, screenshot])


if __name__ == "__main__":
    unittest.main()
