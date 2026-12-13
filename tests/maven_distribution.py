"""Verify the Inquiry Maven ZIP and consume it from standalone Host Apps."""

import argparse
from functools import partial
import hashlib
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import shutil
import subprocess
import sys
from threading import Thread
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from aar_packaging import (
    ABI_64, BASE_MODULES, GROUP, LIBRARIES, check, digest, inspect_apk, inspect_graph, save_json,
)


ROOT = Path(__file__).resolve().parents[1]
BUILDER = ROOT / "scripts/build-maven-zip.py"
PLUGIN_ID = "io.github.inquirydev.gradle"
MARKER = f"{PLUGIN_ID}.gradle.plugin"


def build_bundle(repository, version, output):
    return subprocess.run([sys.executable, str(BUILDER), str(repository), version, str(output)],
                          text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


def verify_bundle(repository, version, output):
    result = build_bundle(repository, version, output)
    check(result.returncode == 0, f"Maven ZIP builder failed:\n{result.stdout}")
    publications = [(GROUP, module, ("aar", "pom", "module")) for module in LIBRARIES]
    publications += [
        (GROUP, "inquiry-bom", ("pom", "module")),
        (GROUP, "inquiry-gradle-plugin", ("jar", "pom", "module")),
        (PLUGIN_ID, MARKER, ("pom",)),
    ]
    artifacts = {
        f"repository/{group.replace('.', '/')}/{module}/{version}/{module}-{version}.{extension}"
        for group, module, extensions in publications for extension in extensions
    }
    checksums = {f"{path}.sha256" for path in artifacts}
    with ZipFile(output) as archive:
        files = archive.namelist()
        check(len(files) == len(set(files)) and set(files) == artifacts | checksums | {"SHA256SUMS"},
              "Expected a single complete version of all Inquiry publications")
        manifest = dict(line.split("  ", 1)[::-1]
                        for line in archive.read("SHA256SUMS").decode("ascii").splitlines())
        check(set(manifest) == artifacts | checksums, "SHA256SUMS must cover the whole repository")
        for path, expected in manifest.items():
            contents = archive.read(path)
            check(contents == (repository / path.removeprefix("repository/")).read_bytes(),
                  f"Archive changed the published bytes for {path}")
            check(hashlib.sha256(contents).hexdigest() == expected, f"{path}: invalid manifest digest")
            if path in artifacts:
                check(archive.read(f"{path}.sha256").decode("ascii").strip() == expected,
                      f"{path}: invalid Maven sidecar")
        return {
            path: {"bytes": archive.getinfo(path).file_size, "sha256": manifest[path]}
            for path in sorted(artifacts)
        }


def verify_consumer(work, transport, style, repository, version, run_gradle, require_success, rerun):
    case = work / f"{transport}-{style}"
    project = case / "host"
    shutil.copytree(ROOT / "tests/maven-consumer", project)
    shutil.copytree(ROOT / "tests/aar-packaging", project, dirs_exist_ok=True)
    tasks = ["reportCoreDebugGraph", "reportFullDebugGraph",
             "testCoreDebugUnitTest", "assembleCoreDebug", "assembleFullDebug"]
    scenario = "distribution-bom" if style == "bom" else "explicit"
    options = [f"-Pscenario={scenario}", f"-PolderInquiryVersion={version}",
               "--no-configuration-cache", "-Pandroid.builder.sdkDownload=false",
               "-Porg.gradle.java.installations.auto-download=false"]
    if style == "explicit":
        options.append("-PuseInquiryPluginModule=true")
    require_success(run_gradle(case, project, "gradle", tasks, *options, repository=repository,
                               version=version, offline=transport == "zip", rerun=rerun))

    build = project / "build"
    report, = (build / "test-results/testCoreDebugUnitTest").glob("TEST-*MavenConsumerTest.xml")
    suite = ET.parse(report).getroot()
    check([item.get("name") for item in suite.findall("testcase")]
          == ["completesAnOfflineTaskThroughThePublishedSdk"]
          and all(suite.get(key) == "0" for key in ("errors", "failures", "skipped")),
          f"{report}: expected one passing minimal Task test")
    result = {"task_report": str(report), "apks": {}}
    for flavor, minimum, modules, abis in (
        ("core", 26, BASE_MODULES, set()), ("full", 30, set(LIBRARIES), ABI_64),
    ):
        variant = f"{flavor}Debug"
        graph = build / f"reports/packaging/{variant}.json"
        inspect_graph(graph, variant, version, None, scenario, modules)
        apk, = (build / f"outputs/apk/{flavor}/debug").glob("*.apk")
        inspect_apk(apk, case / flavor, minimum, modules, abis)
        result["apks"][flavor] = {
            "path": str(apk), "sha256": digest(apk), "bytes": apk.stat().st_size, "graph": str(graph),
        }
    return result


def verify_distribution(work, version, run_gradle, require_success, rerun):
    repository = work / "repository"
    bundle = work / f"inquiry-maven-{version}.zip"
    publications = verify_bundle(repository, version, bundle)
    cases = {}
    urls = {}
    for style in ("bom", "explicit"):
        requests = []

        class MavenHandler(SimpleHTTPRequestHandler):
            def log_request(self, code="-", size="-"):
                requests.append({"method": self.command, "path": self.path, "status": code})

            def log_message(self, format, *args):
                # Gradle may probe optional sidecars. The structured request log records each status.
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), partial(MavenHandler, directory=repository)) as server:
            thread = Thread(target=server.serve_forever)
            thread.start()
            url = urls[style] = f"http://127.0.0.1:{server.server_port}/"
            try:
                cases[f"http-{style}"] = verify_consumer(
                    work, "http", style, url, version, run_gradle, require_success, rerun)
            finally:
                server.shutdown()
                thread.join()
                save_json(work / f"http-{style}-requests.json", requests)
        successful = {item["path"] for item in requests if item["status"] == 200}
        marker = f"/{PLUGIN_ID.replace('.', '/')}/{MARKER}/{version}/{MARKER}-{version}.pom"
        check((marker in successful) == (style == "bom"),
              f"Unexpected plugin marker requests for HTTP {style}")
        expected = {"/" + path.removeprefix("repository/") for path in publications
                    if path.endswith((".aar", ".jar"))}
        missing = sorted(path for path in expected
                         if not any(path + suffix in successful for suffix in ("", ".sha1", ".sha256", ".sha512")))
        check(not missing, f"HTTP {style} has no artifact or checksum request for {missing}")

    extracted = work / "extracted"
    with ZipFile(bundle) as archive:
        archive.extractall(extracted)
    for style in ("bom", "explicit"):
        cases[f"zip-{style}"] = verify_consumer(
            work, "zip", style, extracted / "repository", version, run_gradle, require_success, rerun)

    save_json(work / "distribution-summary.json", {
        "version": version, "bundle": str(bundle), "bundle_sha256": digest(bundle),
        "bundle_bytes": bundle.stat().st_size, "publications": publications, "cases": cases,
        "online_sources": urls, "offline_source": str(extracted / "repository"),
        "device_install": "unrun", "device_runtime": "unrun",
    })


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", type=Path)
    parser.add_argument("version")
    parser.add_argument("zip", type=Path)
    args = parser.parse_args()
    verify_bundle(args.repository, args.version, args.zip)
