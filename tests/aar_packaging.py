"""Assertions for the real Android Maven consumer's resolved graphs and artifacts."""

import hashlib
import json
import os
import re
import struct
import subprocess
from io import BytesIO
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZIP_STORED, ZipFile


GROUP = "io.github.inquiry-dev"
BRIDGE = "inquiry-native"
OPERATION = "inquiry-ui-operation"
SCREENSHOT = "inquiry-ui-screenshot"
BASE_MODULES = {"inquiry-core", "inquiry-model-openai", "inquiry-model-anthropic"}
LIBRARIES = {
    "inquiry-core": (26, "io/github/inquirydev/Inquiry"),
    "inquiry-model-openai": (26, "io/github/inquirydev/openai/OpenAiModelClient"),
    "inquiry-model-anthropic": (26, "io/github/inquirydev/anthropic/AnthropicModelClient"),
    BRIDGE: (26, "io/github/inquirydev/nativebridge/NativeHostTools"),
    OPERATION: (30, "io/github/inquirydev/ui/ScreenObservationService"),
    SCREENSHOT: (30, "io/github/inquirydev/ui/screenshot/UiScreenshot"),
}
ABI_64 = {"arm64-v8a", "x86_64"}
ABI_32 = {"armeabi-v7a", "x86"}
# ELF class and e_machine, keyed by the APK or AAR ABI directory name.
ELF_ABIS = {"armeabi-v7a": (1, 40), "arm64-v8a": (2, 183), "x86": (1, 3), "x86_64": (2, 62)}
OCR = "libmlkit_google_ocr_pipeline.so"
RECOGNIZERS = {f"com.google.mlkit:text-recognition-{language}:16.0.1"
               for language in ("chinese", "japanese", "korean")}
ANDROID = "{http://schemas.android.com/apk/res/android}"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def digest(path):
    with path.open("rb") as artifact:
        return hashlib.file_digest(artifact, "sha256").hexdigest()


def inspect_elf(data, abi, label):
    check(data[:4] == b"\x7fELF" and data[5] == 1, f"{label}: expected little-endian ELF")
    elf_class = data[4]
    machine, = struct.unpack_from("<H", data, 18)
    check((elf_class, machine) == ELF_ABIS[abi], f"{label}: unexpected ELF class/machine")
    is_64 = elf_class == 2
    program_offset, = struct.unpack_from("<Q" if is_64 else "<I", data, 32 if is_64 else 28)
    header_size, header_count = struct.unpack_from("<HH", data, 54 if is_64 else 42)
    loads = []
    layout = "<I4xQQ24xQ" if is_64 else "<IIII12xI"
    for index in range(header_count):
        header = struct.unpack_from(layout, data, program_offset + index * header_size)
        if header[0] == 1:  # PT_LOAD
            if is_64:
                _, offset, address, alignment = header
            else:
                _, offset, address, _, alignment = header
            loads.append({"offset": offset, "virtual_address": address, "alignment": alignment})
    check(loads, f"{label}: no ELF loadable segments")

    page_compatibility = {}
    for page_size in (4096, 16384):
        compatible = all(
            segment["alignment"] >= page_size
            and segment["alignment"] % page_size == 0
            and (segment["virtual_address"] - segment["offset"]) % page_size == 0
            for segment in loads
        )
        page_compatibility[str(page_size)] = compatible
        if page_size == 4096 or abi in ABI_64:
            check(compatible, f"{label}: ELF PT_LOAD incompatible with {page_size}-byte pages: {loads}")
    return {"sha256": hashlib.sha256(data).hexdigest(), "machine": machine,
            "load_segments": loads, "elf_page_compatibility": page_compatibility}


def save_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def inspect_publications(work, version, older_version):
    repository = work / "repository"
    evidence = {}
    for module, (minimum, class_name) in LIBRARIES.items():
        versions = (version, older_version) if module in {"inquiry-core", "inquiry-model-openai"} else (version,)
        for coordinate_version in versions:
            directory = repository.joinpath(*GROUP.split("."), module, coordinate_version)
            prefix = directory / f"{module}-{coordinate_version}"
            aar = Path(f"{prefix}.aar")
            pom = Path(f"{prefix}.pom")
            metadata = Path(f"{prefix}.module")
            record = {path.suffix: digest(path) for path in (aar, pom, metadata)}
            with ZipFile(aar) as archive:
                manifest = ElementTree.fromstring(archive.read("AndroidManifest.xml"))
                actual_min = manifest.find("uses-sdk").attrib[f"{ANDROID}minSdkVersion"]
                check(actual_min == str(minimum), f"{aar}: minSdk {actual_min} != {minimum}")
                with ZipFile(BytesIO(archive.read("classes.jar"))) as classes:
                    check(f"{class_name}.class" in classes.namelist(), f"{aar}: missing {class_name}")
                jni = {path for path in archive.namelist() if re.fullmatch(r"jni/[^/]+/[^/]+\.so", path)}
                expected_jni = {f"jni/{abi}/libinquiry.so" for abi in ABI_64} if module == BRIDGE else set()
                check(jni == expected_jni, f"{aar}: unexpected set of JNI libraries {jni}")
                prefab = {}
                if module == BRIDGE:
                    header = "prefab/modules/inquiry/include/inquiry.h"
                    check(b"inquiry_tool_register(" in archive.read(header), f"{aar}: missing public C declaration")
                    package = json.loads(archive.read("prefab/prefab.json"))
                    check(package["name"] == "inquiry", f"{aar}: unexpected Prefab package {package}")
                    for abi in sorted(ABI_64):
                        base = f"prefab/modules/inquiry/libs/android.{abi}"
                        properties = json.loads(archive.read(f"{base}/abi.json"))
                        check(properties["abi"] == abi and properties["api"] == minimum,
                              f"{aar}: incorrect Prefab ABI metadata {properties}")
                        path = f"{base}/libinquiry.so"
                        prefab[path] = inspect_elf(archive.read(path), abi, f"{aar}!{path}")
                record.update(min_sdk=minimum, class_name=class_name, prefab=prefab, jni={
                    path: inspect_elf(archive.read(path), path.split("/")[1], f"{aar}!{path}")
                    for path in sorted(jni)
                })
            evidence[f"{module}:{coordinate_version}"] = record

    for group, module, suffixes in [
        (GROUP, "inquiry-bom", ("pom", "module")),
        (GROUP, "inquiry-gradle-plugin", ("pom", "module", "jar")),
        ("io.github.inquirydev.gradle", "io.github.inquirydev.gradle.gradle.plugin", ("pom",)),
    ]:
        path = repository.joinpath(*group.split("."), module, version)
        evidence[f"{module}:{version}"] = {
            suffix: digest(path / f"{module}-{version}.{suffix}") for suffix in suffixes
        }
    save_json(work / "published-artifacts.json", evidence)


def inspect_graph(path, variant, version, older_version, case, expected_modules):
    report = json.loads(path.read_text(encoding="utf-8"))
    has_screenshot = SCREENSHOT in expected_modules
    for mode in ("Compile", "Runtime"):
        graph = report[f"{variant}{mode}Classpath"]
        components = set(graph["components"])
        expected = {f"{GROUP}:{name}:{version}" for name in expected_modules}
        if case == "compile-only-bridge" and mode == "Compile":
            expected.add(f"{GROUP}:{BRIDGE}:{version}")
        if case != "explicit":
            expected.add(f"{GROUP}:inquiry-bom:{version}")
        actual = {component for component in components if component.startswith(f"{GROUP}:")}
        check(actual == expected, f"{path} {mode}: expected {sorted(expected)}, found {sorted(actual)}")
        if mode == "Runtime":
            check(any(edge["from"] == f"{GROUP}:inquiry-core:{version}"
                      and edge["selected"].startswith("org.jetbrains.kotlinx:kotlinx-coroutines-android:")
                      and not edge["constraint"] for edge in graph["edges"]),
                  f"{path}: Core must supply the Android Main dispatcher at runtime")
        check(not any(component.startswith(f"{GROUP}:inquiry-gradle-plugin:") for component in components),
              f"{path} {mode}: build plugin present on an Android classpath")
        ocr_modules = {component for component in components
                       if component.startswith(("com.google.mlkit:", "com.google.android.gms:play-services-mlkit-"))}
        if mode == "Runtime" and has_screenshot:
            check(RECOGNIZERS <= ocr_modules and any(
                name.startswith("com.google.mlkit:text-recognition-bundled-common:") for name in ocr_modules
            ), f"{path}: bundled recognizers missing: {ocr_modules}")
        elif not has_screenshot:
            check(not ocr_modules, f"{path} {mode}: unexpected OCR dependencies: {ocr_modules}")
        if has_screenshot:
            check(any(edge["from"] == f"{GROUP}:{SCREENSHOT}:{version}"
                      and edge["selected"] == f"{GROUP}:{OPERATION}:{version}" and not edge["constraint"]
                      for edge in graph["edges"]), f"{path} {mode}: missing screenshot -> UI Operation edge")
        if case == "bom":
            openai = f"{GROUP}:inquiry-model-openai"
            check(any(edge["requested"] == f"{openai}:{older_version}"
                      and edge["selected"] == f"{openai}:{version}" and not edge["constraint"]
                      for edge in graph["edges"]), f"{path} {mode}: BOM did not align the old OpenAI request")


def build_tool(name):
    sdk = Path(os.environ["ANDROID_HOME"])
    return sdk / "build-tools/36.0.0" / (name + ".exe" if os.name == "nt" else name)


def dump_resource(apk, path):
    return subprocess.check_output([build_tool("aapt2"), "dump", "xmltree", "--file", path, apk],
                                   encoding="utf-8")


def inspect_apk(apk, evidence, minimum, expected_modules, abis):
    has_service = OPERATION in expected_modules
    has_screenshot = SCREENSHOT in expected_modules
    has_bridge = BRIDGE in expected_modules
    manifest = dump_resource(apk, "AndroidManifest.xml")
    evidence.with_suffix(".manifest.txt").write_text(manifest, encoding="utf-8")
    badging = subprocess.check_output([build_tool("aapt2"), "dump", "badging", apk], encoding="utf-8")
    evidence.with_suffix(".badging.txt").write_text(badging, encoding="utf-8")
    check(f"minSdkVersion:'{minimum}'" in badging.splitlines(), f"{apk}: expected minSdk {minimum}")
    for marker in ("ScreenObservationService", "BIND_ACCESSIBILITY_SERVICE",
                   "io.github.inquirydev.ui.distribution", "NON_PLAY"):
        check((marker in manifest) == has_service, f"{apk}: unexpected manifest state for {marker}")
    check(manifest.count('="io.github.inquirydev.ui.ScreenObservationService"') == int(has_service),
          f"{apk}: expected one merged service when UI Operation is present")
    for marker in ("io.github.inquirydev.ui.screenshot", "MlKitInitProvider"):
        check((marker in manifest) == has_screenshot, f"{apk}: unexpected screenshot manifest state for {marker}")
    if has_service:
        resource = "inquiry_ui_screenshot_observer" if has_screenshot else "inquiry_ui_observer"
        observer = dump_resource(apk, f"res/xml/{resource}.xml")
        evidence.with_suffix(".observer.txt").write_text(observer, encoding="utf-8")
        check("canRetrieveWindowContent" in observer and ("canTakeScreenshot" in observer) == has_screenshot,
              f"{apk}: unexpected accessibility service capabilities")

    with ZipFile(apk) as archive, apk.open("rb") as raw:
        names = archive.namelist()
        assets = [name for name in names if name.startswith("assets/mlkit-google-ocr-models/")]
        check(bool(assets) == has_screenshot, f"{apk}: unexpected bundled OCR assets")
        for script in ("Latn", "Hani", "Jpan", "Kore"):
            check(any(f"/{script}_ctc/" in asset for asset in assets) == has_screenshot,
                  f"{apk}: unexpected {script} OCR assets")
        expected_native = {
            f"lib/{abi}/{name}"
            for abi in abis
            for name, required in (("libinquiry.so", has_bridge), (OCR, has_screenshot)) if required
        }
        native = {name for name in names if name.startswith("lib/") and name.endswith(".so")}
        check(native == expected_native, f"{apk}: expected native libraries {expected_native}, got {native}")
        records = {}
        for name in sorted(native):
            entry = archive.getinfo(name)
            label = f"{apk}!{name}"
            check(entry.compress_type == ZIP_STORED, f"{label}: native library compressed")
            raw.seek(entry.header_offset + 26)
            data_offset = entry.header_offset + 30 + sum(struct.unpack("<HH", raw.read(4)))
            for page_size in (4096, 16384):
                check(data_offset % page_size == 0, f"{label}: ZIP offset {data_offset} not aligned to {page_size}")
            records[name] = {
                **inspect_elf(archive.read(name), name.split("/")[1], label),
                "uncompressed_zip_offset": data_offset,
            }
        dex = b"".join(archive.read(name) for name in names if re.fullmatch(r"classes[0-9]*\.dex", name))
        for module, (_, class_name) in LIBRARIES.items():
            check((f"L{class_name};".encode() in dex) == (module in expected_modules),
                  f"{apk}: unexpected DEX state for {class_name}")
        check(b"Lio/github/inquirydev/gradle/" not in dex, f"{apk}: Gradle plugin present in DEX")

    for page_kib in (4, 16):
        command = [str(build_tool("zipalign")), "-c", "-P", str(page_kib), "-v", "4", str(apk)]
        output = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                encoding="utf-8", check=False)
        evidence.with_suffix(f".zipalign-{page_kib}k.txt").write_text(
            json.dumps(command) + "\n" + output.stdout, encoding="utf-8")
        check(output.returncode == 0, f"{apk}: zipalign failed for {page_kib} KiB")
    save_json(evidence.with_suffix(".apk.json"), {
        "apk": str(apk), "sha256": digest(apk), "min_sdk": minimum,
        "ocr_assets": assets, "native_libraries": records, "device_install": "unrun",
        "device_runtime": "unrun",
    })
