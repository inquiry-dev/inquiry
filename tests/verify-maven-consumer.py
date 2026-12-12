"""Build a standalone Android consumer of locally published Inquiry artifacts."""

import argparse
from io import BytesIO
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
GROUP = "io.github.inquiry-dev"
FIXTURES = "io.github.inquiry-consumer-fixtures"
VERSION = "0.1.0-local"
OLD_VERSION = "0.0.1-fixture"
NEGATIVE_CASES = {
    "mixed": ("playDebug", "version", f"inquiry-core:{VERSION}", f"inquiry-model-openai:{OLD_VERSION}"),
    "plugin-version": ("playDebug", f"inquiry-gradle-plugin:{VERSION}", f"inquiry-core:{OLD_VERSION}"),
    "play-direct": ("playDebug", f"inquiry-ui-operation:{VERSION}", "NON_PLAY"),
    "play-transitive": ("playDebug", f"inquiry-ui-operation:{VERSION}", f"inquiry-ui-screenshot:{VERSION}", "NON_PLAY"),
    "play-compile-only": ("playDebug", f"inquiry-ui-operation:{VERSION}", "NON_PLAY"),
    "low-min-sdk": ("playDebug", f"inquiry-core:{VERSION}", "minSdk 25", "minSdk 26"),
    "unsupported-abi": ("playDebug", f"inquiry-native:{VERSION}", "armeabi-v7a", "arm64-v8a", "x86_64"),
}


def write_fixture(repository, group, module, version=VERSION, *, min_sdk=26, dependencies=()):
    """Write a minimal AAR and POM for an optional module or a transitive dependency."""
    directory = repository.joinpath(*group.split("."), module, version)
    directory.mkdir(parents=True, exist_ok=True)
    package = f"{group.replace('-', '_')}.{module.replace('-', '_')}"
    application = ""
    if module == "inquiry-ui-operation":
        application = (
            '<application><meta-data android:name="inquiry.consumer.fixture.distribution" '
            'android:value="${inquiryDistribution}"/></application>'
        )
    with ZipFile(directory / f"{module}-{version}.aar", "w") as aar:
        aar.writestr("AndroidManifest.xml", (
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
            f'package="{package}"><uses-sdk android:minSdkVersion="{min_sdk}"/>'
            f"{application}</manifest>"
        ))
        classes = BytesIO()
        with ZipFile(classes, "w"):
            pass
        aar.writestr("classes.jar", classes.getvalue())
    pom = ET.Element("project")
    for name, value in {
        "modelVersion": "4.0.0", "groupId": group, "artifactId": module,
        "version": version, "packaging": "aar",
    }.items():
        ET.SubElement(pom, name).text = value
    pom_dependencies = ET.SubElement(pom, "dependencies")
    for dep_group, dep_module, dep_version in dependencies:
        dependency = ET.SubElement(pom_dependencies, "dependency")
        for name, value in zip(("groupId", "artifactId", "version"), (dep_group, dep_module, dep_version)):
            ET.SubElement(dependency, name).text = value
    ET.ElementTree(pom).write(directory / f"{module}-{version}.pom", encoding="utf-8")


def write_fixtures(repository):
    write_fixture(repository, GROUP, "inquiry-core", OLD_VERSION)
    write_fixture(repository, GROUP, "inquiry-model-openai", OLD_VERSION)
    write_fixture(repository, GROUP, "inquiry-native")
    write_fixture(repository, GROUP, "inquiry-ui-operation", min_sdk=30)
    write_fixture(repository, GROUP, "inquiry-ui-screenshot", min_sdk=30,
                  dependencies=[(GROUP, "inquiry-ui-operation", VERSION)])
    write_fixture(repository, FIXTURES, "screen",
                  dependencies=[(GROUP, "inquiry-ui-screenshot", VERSION)])
    write_fixture(repository, FIXTURES, "old-client",
                  dependencies=[(GROUP, "inquiry-model-openai", OLD_VERSION)])


def verify_published_artifacts(repository):
    for group, module, extension in [
        (GROUP, "inquiry-core", "aar"),
        (GROUP, "inquiry-core", "module"),
        (GROUP, "inquiry-bom", "module"),
        (GROUP, "inquiry-gradle-plugin", "jar"),
        ("io.github.inquirydev.gradle", "io.github.inquirydev.gradle.gradle.plugin", "pom"),
    ]:
        directory = repository.joinpath(*group.split("."), module, VERSION)
        for suffix in {extension, "pom"}:
            artifact = directory / f"{module}-{VERSION}.{suffix}"
            if not artifact.is_file():
                raise AssertionError(f"Missing published artifact {artifact}")


def run_gradle(work, project, name, tasks, *options, offline=False, rerun=False):
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    repository = work / "repository"
    command = [str(wrapper), "--console=plain", "--max-workers=2", "--no-build-cache",
               "--project-cache-dir", str(work / ("publisher-cache" if project == ROOT else "consumer-cache")),
               f"-PinquiryMavenRepository={repository}", f"-PinquiryVersion={VERSION}",
               "-Pkotlin.compiler.execution.strategy=in-process",
               f"-Pkotlin.project.persistent.dir={work / 'kotlin' / project.name}"]
    if offline:
        command.append("--offline")
    if rerun:
        command.append("--rerun-tasks")
    command.extend(options)
    command.extend(tasks)
    env = dict(os.environ, INQUIRY_BUILD_DIR=str(work / "publisher-build"))
    print(f"{name} ({project})", flush=True)
    (work / f"{name}.command.json").write_text(
        json.dumps({"cwd": str(project), "args": command, "INQUIRY_BUILD_DIR": env["INQUIRY_BUILD_DIR"]}, indent=2),
        encoding="utf-8",
    )
    log_path = work / f"{name}.log"
    with log_path.open("wb") as log:
        result = subprocess.run(command, cwd=project, env=env, stdout=log, stderr=subprocess.STDOUT)
    output = log_path.read_text(encoding="utf-8", errors="replace")
    (work / f"{name}.exit").write_text(f"{result.returncode}\n", encoding="utf-8")
    return result.returncode, output, log_path


def require_success(result):
    code, output, log_path = result
    if code != 0:
        raise AssertionError(f"{log_path}\n{output[-6000:]}")


def inspect_apk(project, work, flavor):
    apk = next((project / f"build/outputs/apk/{flavor}/debug").glob("*.apk"))
    sdk = Path(os.environ["ANDROID_HOME"])
    aapt = sdk / "build-tools/36.0.0" / ("aapt2.exe" if os.name == "nt" else "aapt2")
    manifest = subprocess.check_output(
        [aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", apk], encoding="utf-8",
    )
    (work / f"{flavor}-manifest.txt").write_text(manifest, encoding="utf-8")
    if flavor == "enterprise":
        if "inquiry.consumer.fixture.distribution" not in manifest or "NON_PLAY" not in manifest:
            raise AssertionError("The enterprise APK must carry the explicit NON_PLAY manifest declaration")
        return
    if "E: service" in manifest or "inquiry.consumer.fixture.distribution" in manifest:
        raise AssertionError("The Kotlin-only APK must omit SDK services and the UI Operation fixture")
    with ZipFile(apk) as archive:
        if any(name.startswith("lib/") for name in archive.namelist()):
            raise AssertionError("The Kotlin-only APK must omit native libraries")
        dex = [archive.read(name) for name in archive.namelist() if name.endswith(".dex")]
        if not any(b"Lio/github/inquirydev/Inquiry;" in data for data in dex):
            raise AssertionError("Expected the published SDK in the Kotlin-only APK")
        if any(b"Lio/github/inquirydev/gradle/" in data for data in dex):
            raise AssertionError("The build plugin must stay off the APK classpath")


def verify_offline_task(project):
    reports = project / "build/test-results/testPlayDebugUnitTest"
    suite = ET.parse(next(reports.glob("TEST-*MavenConsumerTest.xml"))).getroot()
    cases = suite.findall("testcase")
    if ([case.get("name") for case in cases] != ["completesAnOfflineTaskThroughThePublishedSdk"]
            or any(suite.get(key) != "0" for key in ("failures", "errors", "skipped"))):
        raise AssertionError("Expected one successful offline Task test against the published AAR")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path, help="New output directory outside the source tree")
    parser.add_argument("--offline", action="store_true", help="Use a warmed third-party Gradle cache")
    parser.add_argument("--rerun-tasks", action="store_true")
    parser.add_argument("--case", choices=["bom", "explicit", *NEGATIVE_CASES])
    args = parser.parse_args()
    work = args.work.resolve()
    if work.is_relative_to(ROOT):
        parser.error("choose an output directory outside the source tree")
    work.mkdir(parents=True)
    project = work / "consumer"
    shutil.copytree(ROOT / "tests/maven-consumer", project)
    gradle_options = {"offline": args.offline, "rerun": args.rerun_tasks}

    require_success(run_gradle(work, ROOT, "publish", [
        f":{module}:publishAllPublicationsToInquiryLocalRepository"
        for module in ("inquiry-core", "inquiry-bom", "inquiry-gradle-plugin")
    ], **gradle_options))
    verify_published_artifacts(work / "repository")
    write_fixtures(work / "repository")

    cases = [args.case] if args.case else ["bom", "explicit", *NEGATIVE_CASES]
    for case in cases:
        if case in NEGATIVE_CASES:
            variant, *diagnostics = NEGATIVE_CASES[case]
            code, output, log = run_gradle(work, project, case, ["assemblePlayDebug"],
                                           f"-Pscenario={case}", **gradle_options)
            expected = [f"Inquiry dependency check for {variant}", *diagnostics]
            if code == 0 or not all(fragment in output for fragment in expected):
                raise AssertionError(f"{case} must fail with {expected}. See {log}\n{output[-5000:]}")
        else:
            tasks = ["testPlayDebugUnitTest", "assemblePlayDebug"]
            options = [f"-Pscenario={case}"]
            if case == "bom":
                tasks.append("assembleEnterpriseDebug")
            else:
                options.append("-PuseInquiryPluginModule=true")
                # Run the Task test again with explicitly versioned dependencies.
                if not args.rerun_tasks:
                    tasks.insert(1, "--rerun")
            require_success(run_gradle(work, project, case, tasks, *options, **gradle_options))
            verify_offline_task(project)
            inspect_apk(project, work, "play")
            if case == "bom":
                inspect_apk(project, work, "enterprise")
        print(f"Passed {case}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except AssertionError as error:
        sys.exit(str(error))
