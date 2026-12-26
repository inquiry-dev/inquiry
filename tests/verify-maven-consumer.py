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


def run_gradle(work, project, name, tasks, *options, offline=False, rerun=False, version=VERSION,
               repository=None):
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if repository is None:
        repository = work / "repository"
    command = [str(wrapper), "--console=plain", "--max-workers=2", "--no-build-cache",
               "--project-cache-dir", str(work / ("publisher-cache" if project == ROOT else "consumer-cache")),
               f"-PinquiryMavenRepository={repository}", f"-PinquiryVersion={version}",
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
        if not any(b"Lkotlinx/coroutines/android/AndroidDispatcherFactory;" in data for data in dex):
            raise AssertionError("Core must supply the Android Main dispatcher to the Kotlin-only APK")
        if any(b"Lio/github/inquirydev/gradle/" in data for data in dex):
            raise AssertionError("The build plugin must stay off the APK classpath")


def verify_offline_task(project):
    reports = project / "build/test-results/testPlayDebugUnitTest"
    suite = ET.parse(next(reports.glob("TEST-*MavenConsumerTest.xml"))).getroot()
    cases = suite.findall("testcase")
    if ([case.get("name") for case in cases] != ["completesAnOfflineTaskThroughThePublishedSdk"]
            or any(suite.get(key) != "0" for key in ("failures", "errors", "skipped"))):
        raise AssertionError("Expected one successful offline Task test against the published AAR")


def publish_libraries(work, gradle_options, modules, *, name="publish", version=VERSION):
    tasks = [f":{module}:publishAllPublicationsToInquiryLocalRepository" for module in modules]
    require_success(run_gradle(work, ROOT, name, tasks, version=version, **gradle_options))


def publish_all_libraries(work, gradle_options):
    from aar_packaging import BRIDGE, LIBRARIES

    publishers = ["inquiry" if module == BRIDGE else module for module in LIBRARIES]
    publish_libraries(work, gradle_options, publishers + ["inquiry-bom", "inquiry-gradle-plugin"])


def verify_real_aars(work, gradle_options, *, reuse_candidate=False):
    from aar_packaging import (
        ABI_32, ABI_64, BASE_MODULES, BRIDGE, OCR, OPERATION, SCREENSHOT,
        check, digest, inspect_apk, inspect_graph, inspect_publications, save_json,
    )
    from published_paths import check_artifacts, default_roots

    older = "0.0.1-local"
    project = work / "consumer"
    shutil.copytree(ROOT / "tests/maven-consumer", project)
    shutil.copytree(ROOT / "tests/aar-packaging", project, dirs_exist_ok=True)

    publish_libraries(work, gradle_options, ["inquiry-core", "inquiry-model-openai"],
                      name="publish-older", version=older)
    if not reuse_candidate:
        publish_all_libraries(work, gradle_options)
    inspect_publications(work, VERSION, older)
    _, leaked = check_artifacts([work / "repository"], default_roots() + [work])
    check(not leaked, "\n".join(["Published artifacts contain build-machine paths", *leaked]))

    def consumer(case, tasks, *options):
        return run_gradle(work, project, case, tasks, f"-Pscenario={case}",
                          f"-PolderInquiryVersion={older}", "--no-configuration-cache",
                          *options, **gradle_options)

    variants = {
        "core": (26, set(), set()),
        "native": (26, {BRIDGE}, ABI_64),
        "automation": (30, {OPERATION}, set()),
        "full": (30, {BRIDGE, OPERATION, SCREENSHOT}, ABI_64),
    }
    inspected = {}
    for case, requested in [
        ("bom", variants),
        ("explicit", {"full": variants["full"]}),
        ("compile-only-bridge", {"core": variants["core"]}),
        ("unfiltered-native", {"native": variants["native"]}),
        ("screenshots-32bit", {"full": (30, {OPERATION, SCREENSHOT}, ABI_32)}),
    ]:
        tasks = []
        for flavor in requested:
            cap = flavor.capitalize()
            tasks.extend((f"report{cap}DebugGraph", f"assemble{cap}Debug", f"assemble{cap}DebugAndroidTest"))
        options = []
        if case == "bom":
            tasks.append("testCoreDebugUnitTest")
        elif case == "explicit":
            options.append("-PuseInquiryPluginModule=true")
        require_success(consumer(case, tasks, *options))
        evidence = work / case
        evidence.mkdir()
        for flavor, (min_sdk, modules, abis) in requested.items():
            build = project / "build"
            variant = f"{flavor}Debug"
            graph = evidence / f"{variant}-graph.json"
            shutil.copyfile(build / f"reports/packaging/{variant}.json", graph)
            merged_manifest = build / (
                f"intermediates/merged_manifest/{variant}/process{flavor.capitalize()}DebugMainManifest/"
                "AndroidManifest.xml"
            )
            shutil.copyfile(merged_manifest, evidence / f"{variant}-merged-manifest.xml")
            expected = BASE_MODULES | modules
            inspect_graph(graph, variant, VERSION, older, case, expected)
            apk, = (build / f"outputs/apk/{flavor}/debug").glob("*.apk")
            test_apk, = (build / f"outputs/apk/androidTest/{flavor}/debug").glob("*.apk")
            published_app = evidence / apk.name
            shutil.copyfile(apk, published_app)
            published_test = evidence / test_apk.name
            shutil.copyfile(test_apk, published_test)
            inspect_apk(published_app, evidence / flavor, min_sdk, expected, abis)
            inspected[f"{case}/{variant}"] = {
                "apk": str(published_app), "android_test_apk": str(published_test),
                "android_test_sha256": digest(published_test),
            }
        if case == "bom":
            report, = (project / "build/test-results/testCoreDebugUnitTest").glob("TEST-*MavenConsumerTest.xml")
            shutil.copyfile(report, evidence / report.name)
            suite = ET.parse(report).getroot()
            check(suite.get("tests") == "1" and all(suite.get(key) == "0"
                  for key in ("errors", "failures", "skipped")),
                  "The published Kotlin-only consumer must complete its offline Task")
        print(f"Passed real-AAR case {case}", flush=True)

    def coordinate(module, version=VERSION):
        return f"{GROUP}:{module}:{version}"

    operation = coordinate(OPERATION)
    screenshot = coordinate(SCREENSHOT)

    def verify_direct_mlkit(graph):
        runtime = graph["nativeDebugRuntimeClasspath"]
        check(coordinate(BRIDGE) in runtime["components"] and screenshot not in runtime["components"]
              and "com.google.mlkit:text-recognition-chinese:16.0.1" in runtime["components"],
              "Expected the native bridge and ML Kit without Inquiry screenshots")

    require_success(consumer("filtered-mlkit", ["reportNativeDebugGraph", "assembleNativeDebug"]))
    graph = project / "build/reports/packaging/nativeDebug.json"
    verify_direct_mlkit(json.loads(graph.read_text(encoding="utf-8")))
    shutil.copyfile(graph, work / "filtered-mlkit-graph.json")
    apk, = (project / "build/outputs/apk/native/debug").glob("*.apk")
    shutil.copyfile(apk, work / "filtered-mlkit.apk")
    with ZipFile(apk) as archive:
        native = {name for name in archive.namelist() if name.startswith("lib/") and name.endswith(".so")}
        check(native == {f"lib/{abi}/{name}" for abi in ABI_64 for name in ("libinquiry.so", OCR)},
              f"Expected only the bridge and ML Kit on both supported ABIs, got {native}")
    print("Passed real-AAR case filtered-mlkit", flush=True)

    unfiltered_abis = [coordinate(BRIDGE), f"armeabi-v7a/{OCR}", f"x86/{OCR}", "requires explicit ndk.abiFilters"]
    negatives = {
        "play-direct": ("CoreDebug", [f"{operation} requires explicit NON_PLAY"]),
        "play-transitive": ("CoreRelease", [f"{operation} requires explicit NON_PLAY",
                                            f"{screenshot} requires explicit NON_PLAY"]),
        "play-compile-only": ("CoreDebug", [f"{operation} requires explicit NON_PLAY"]),
        "undeclared": ("FullDebug", [f"{operation} requires explicit NON_PLAY",
                                    f"{screenshot} requires explicit NON_PLAY"]),
        "low-core-sdk": ("CoreDebug", [f"{coordinate(module)} requires minSdk 26 but the variant has minSdk 25"
                                      for module in sorted(BASE_MODULES)]),
        "low-native-sdk": ("NativeDebug", [f"{coordinate(BRIDGE)} requires minSdk 26 but the variant has minSdk 25"]),
        "low-automation-sdk": ("AutomationDebug", [f"{operation} requires minSdk 30 but the variant has minSdk 29"]),
        "low-screenshot-sdk": ("FullDebug", [f"{screenshot} requires minSdk 30 but the variant has minSdk 29"]),
        "unsupported-abi": ("NativeDebug", [f"{coordinate(BRIDGE)} does not support ABI [x86]",
                                           "supported ABIs are [arm64-v8a, x86_64]"]),
        "unfiltered-mlkit": ("NativeDebug", unfiltered_abis),
        "unfiltered-full": ("FullDebug", unfiltered_abis),
        "split-full": ("FullDebug", unfiltered_abis),
        "mixed": ("CoreDebug", [coordinate("inquiry-core"),
                               f"{coordinate('inquiry-model-openai', older)} resolves to a different version"]),
        "plugin-version": ("CoreDebug", [f"{coordinate('inquiry-core', older)} resolves to a different version",
                                        coordinate("inquiry-gradle-plugin")]),
    }
    diagnostics = {}
    for case, (cap, expected) in negatives.items():
        variant = cap[0].lower() + cap[1:]
        graph = project / f"build/reports/packaging/{variant}.json"
        graph.unlink(missing_ok=True)
        code, output, log = consumer(case, [f"report{cap}Graph", f"assemble{cap}"])
        expected = [f"Inquiry dependency check for {variant} failed", *expected]
        check(code != 0 and all(fragment in output for fragment in expected),
              f"{case}: expected diagnostics {expected}. See {log}\n{output[-5000:]}")
        shutil.copyfile(graph, work / f"{case}-graph.json")
        resolved = json.loads(graph.read_text(encoding="utf-8"))
        compile_graph = resolved[f"{variant}CompileClasspath"]
        runtime_graph = resolved[f"{variant}RuntimeClasspath"]
        if case == "unfiltered-mlkit":
            verify_direct_mlkit(resolved)
        if case == "play-transitive":
            operation_edges = [edge for edge in runtime_graph["edges"]
                               if edge["selected"] == operation and not edge["constraint"]]
            check(operation_edges and all(edge["from"] == screenshot for edge in operation_edges)
                  and {operation, screenshot}.isdisjoint(compile_graph["components"]),
                  "The Play variant must receive UI Operation only through the screenshot runtime dependency")
        if case == "play-compile-only":
            check(operation in compile_graph["components"] and operation not in runtime_graph["components"],
                  "The Play variant must receive UI Operation on its compile classpath only")
        if case == "mixed":
            incompatible = {coordinate("inquiry-core"), coordinate("inquiry-model-openai", older)}
            check(all(incompatible <= set(graph["components"]) for graph in (compile_graph, runtime_graph)),
                  "Both classpaths must resolve actual incompatible SDK versions")
        diagnostics[case] = expected
        print(f"Passed real-AAR negative {case}", flush=True)

    code, output, log = consumer("manifest-only", ["processFullDebugMainManifest"])
    expected = ["Manifest merger failed", "requires a placeholder substitution",
                "<inquiryDistribution>"]
    check(code != 0 and all(fragment in output for fragment in expected),
          f"Manifest without the plugin or an explicit placeholder must fail. See {log}\n{output[-5000:]}")
    diagnostics["manifest-only"] = expected
    save_json(work / "matrix-summary.json", {
        "inspected_apks": inspected, "expected_failures": diagnostics,
        "offline_task_tests_passed": 1, "device_install": "unrun", "device_runtime": "unrun",
    })
    print("Passed real-AAR negative manifest-only", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path, help="New output directory outside the source tree")
    parser.add_argument("--offline", action="store_true", help="Use a warmed third-party Gradle cache")
    parser.add_argument("--rerun-tasks", action="store_true")
    parser.add_argument("--candidate-repository", type=Path,
                        help="Consume a copy of a prebuilt repository in distribution or real-AAR mode")
    parser.add_argument("--case", choices=["bom", "explicit", *NEGATIVE_CASES])
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--real-aars", action="store_true", help="Publish and verify all six actual SDK AARs")
    mode.add_argument("--distribution", action="store_true",
                      help="Verify the Maven ZIP and clean online/offline Gradle consumers")
    args = parser.parse_args()
    if (args.real_aars or args.distribution) and args.case:
        parser.error("--case applies to the synthetic policy fixtures")
    if args.candidate_repository and not (args.distribution or args.real_aars):
        parser.error("--candidate-repository requires --distribution or --real-aars")
    if args.candidate_repository and not args.candidate_repository.is_dir():
        parser.error("--candidate-repository must be a Maven repository directory")
    work = args.work.resolve()
    if work.is_relative_to(ROOT):
        parser.error("choose an output directory outside the source tree")
    work.mkdir(parents=True)
    if args.candidate_repository:
        shutil.copytree(args.candidate_repository, work / "repository")
    gradle_options = {"offline": args.offline, "rerun": args.rerun_tasks}
    if args.distribution:
        from maven_distribution import verify_distribution

        if not args.candidate_repository:
            publish_all_libraries(work, gradle_options)
        verify_distribution(work, VERSION, run_gradle, require_success, args.rerun_tasks)
        return
    if args.real_aars:
        verify_real_aars(work, gradle_options, reuse_candidate=bool(args.candidate_repository))
        return
    project = work / "consumer"
    shutil.copytree(ROOT / "tests/maven-consumer", project)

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
