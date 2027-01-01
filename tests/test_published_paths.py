"""Tests for published_paths.py. Run: python -B -m unittest tests/test_published_paths.py"""

from io import BytesIO
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib
from zipfile import ZIP_DEFLATED, ZipFile


CHECK = Path(__file__).with_name("published_paths.py")


def archive(**entries):
    data = BytesIO()
    with ZipFile(data, "w", ZIP_DEFLATED) as target:
        for name, value in entries.items():
            target.writestr(name, value)
    return data.getvalue()


def elf_with_compressed_section(payload):
    body = struct.pack("<IIQQ", 1, 0, len(payload), 1) + zlib.compress(payload)
    header = bytearray(64)
    header[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<Q", header, 40, 64 + len(body))
    struct.pack_into("<HH", header, 58, 64, 1)
    section = struct.pack("<IIQQQQIIQQ", 0, 1, 0x800, 0, 64, len(body), 0, 0, 1, 0)
    return bytes(header) + body + section


class PublishedPathsTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.root = self.directory / "Build Root"

    def check(self, content, name="library.aar"):
        repository = self.directory / "repository"
        repository.mkdir(exist_ok=True)
        (repository / name).write_bytes(content)
        return subprocess.run(
            [sys.executable, "-B", str(CHECK), str(repository), "--forbid", str(self.root)],
            capture_output=True, text=True,
        )

    def assert_rejected(self, content):
        result = self.check(content)
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn(self.root.name, result.stderr)

    def test_accepts_artifacts_without_build_paths(self):
        result = self.check(archive(**{"classes.jar": archive(value="relative/source.c")}))
        self.assertEqual(0, result.returncode, result.stderr)

    def test_finds_a_path_in_a_nested_compressed_archive(self):
        self.assert_rejected(archive(**{"classes.jar": archive(value=f"{self.root}/Source.kt")}))

    def test_finds_other_spellings(self):
        for spelling in (str(self.root).upper().replace("\\", "/"), str(self.root).replace("\\", "\\\\")):
            with self.subTest(spelling):
                result = self.check(archive(value=spelling))
                self.assertNotEqual(0, result.returncode, result.stdout)
        with self.subTest("utf-16"):
            result = self.check(archive(value=str(self.root).encode("utf-16-le")))
            self.assertNotEqual(0, result.returncode, result.stdout)

    def test_finds_a_path_in_a_compressed_debug_section(self):
        self.assert_rejected(archive(**{"lib.so": elf_with_compressed_section(str(self.root).encode())}))

    def test_rejects_the_user_profile(self):
        result = self.check(archive(value=f"{Path.home()}/.gradle/caches"))
        self.assertNotEqual(0, result.returncode, result.stdout)

    def test_rejects_an_empty_repository(self):
        result = self.check(b"not an artifact", name="notes.txt")
        self.assertNotEqual(0, result.returncode, result.stdout)


if __name__ == "__main__":
    unittest.main()
