# Measure offline screenshot OCR

Use the screenshot library's instrumentation APK to exercise the same bundled
Chinese, Japanese, and Korean recognizers and release decision as the SDK. The
test draws its own 1080 × 2400 frames in memory and uses no account or production
data. It runs on API 30 and later. Use the separate Logistics exercise below for
window capture, which Android supports for Inquiry on API 34 and later.

## Physical device runs

Use four fresh installations, covering API 30 and the latest supported API,
each with and without Google Play services installed. Use representative
mid-range hardware for the performance evaluation and record whether each
device qualifies. Record the tested commit, APK hash, device model, Android
version/API, Play services presence, and sample counts. Avoid device serials,
account identifiers, and screen data in the report.

1. Build from the repository root with `./gradlew :inquiry-ui-screenshot:assembleDebugAndroidTest`.
   Use `gradlew.bat` on Windows. The APK is
   `inquiry-ui-screenshot/build/outputs/apk/androidTest/debug/inquiry-ui-screenshot-debug-androidTest.apk`
   under the default build directory.
2. On each dedicated device, start with the test package absent. Before installing
   over USB, enable airplane mode, then verify Wi-Fi, mobile data, Bluetooth
   tethering and any Ethernet connection are off. Leave them off for the entire
   run. For repeat attempts, uninstall only this test package, then reinstall.
3. Run the single test below immediately after install. Keep the device awake
   and idle during the run. Use one output file per matrix cell. Select the
   device through your device tooling if multiple devices are attached.

```sh
adb install inquiry-ui-screenshot/build/outputs/apk/androidTest/debug/inquiry-ui-screenshot-debug-androidTest.apk
adb shell am instrument -w -r \
  -e class 'io.github.inquirydev.ui.screenshot.OfflineOcrDeviceTest#bundledModelsCheckSyntheticScreensWithoutInternetPermission' \
  io.github.inquirydev.ui.screenshot.test/androidx.test.runner.AndroidJUnitRunner > ocr-api30-no-play.txt
```

The test verifies airplane mode, absence of active networks and denial of
Internet permission. It detects whether Google Play services is installed
through package visibility. The suite checks six clear and six disallowed
language/layout combinations plus one blank frame. It includes Traditional and
Simplified Chinese, English, Japanese, Korean, and mixed scripts. The fixture
set covers small text, dark mode, custom-drawn paths, and text rasterized into
images. The image release assertion checks both the returned status and the
presence or absence of an image. A clear frame always goes through all three
recognizers and numbered PNG encoding. Sensitive or indeterminate frames must
withhold the image, and their observation contains only status and reason.

The suite emits one structured metrics record. It omits text, image bytes, and
tool payloads. Use the report command to summarize the record and the
instrumentation exit. Keep the raw run files as local evidence.

| Metric | Measurement | Engineering target |
| --- | --- | --- |
| First usable OCR | Cold mixed-frame check from capture handoff to image release. Includes lazy model load, recognition and encoding, so it is a conservative envelope for initialization. Client creation time is reported separately and does not measure lazy model load. | ≤ 3,000 ms |
| Full warm frame | Nearest-rank P95 of 30 clear checks in one session, five repetitions of the six clear fixtures, including all three recognizers and numbered PNG encoding. An incomplete sample set fails the run. | ≤ 2,000 ms |
| Extra process memory | Maximum sampled process PSS minus pre-check process PSS, including fixture bitmaps, native recognizers and encoding. The sampler requests a sample after every 50 ms delay and can miss short peaks. Report in KiB, with the limit applied in decimal bytes. | ≤ 150 MB |
| APK delta | Signed bytes for the same Automation debug app and one ABI, built with and without the screenshot dependency. | ≤ 20 MB |

The first frame and the warm samples begin with an in-memory window source.
They measure the SDK check and release path from that handoff. Capture consent,
the Android window API and user-switch time are outside these timings. Keep the
PSS sampler enabled consistently when comparing timing results. If a timing or
size target is missed, record the measured value and disposition. If cold
first usable OCR misses its target, profile model loading separately before
attributing the result to initialization. Keep all recognizers and the full
frame in the release path.

## Failure and scope checks

Run `./gradlew :inquiry-ui-screenshot:testDebugUnitTest :inquiry-ui-operation:testDebugUnitTest :inquiry-core:testDebugUnitTest`
and retain the results. The JVM suites cover secure/stale windows, eligibility
and fallback, cancellation and late completion, lifecycle, and local output
redaction. The on-device test uses the real bundled models for the fixtures
and injects failures at the screenshot session boundary to reproduce these
conditions without modifying Android or starving the device of memory.

- Missing models disable the Task after one setup attempt. Temporary setup
  failure retries once and then disables the Task. Follow-up calls stay
  disabled without taking another frame.
- An injected out-of-memory error withholds the image and disposes the frame.
  Cancellation during recognition withholds the image and closes the session.
  Each Task-scoped session owns and disposes its recognizers, and subsequent
  sessions start independently.
- A setup attempt delays four seconds and requests a retry. The retry remains
  pending and must time out within the original deadline. The deterministic
  JVM test enforces exactly 8,000 ms. The device probe allows 250 ms for
  scheduler observation at the upper edge, without changing the production
  release deadline. The JVM suite also checks that late completion cannot
  attach an image.

On supported API 34+ physical targets with and without Play services, repeat
the [checked screenshot demo](../../logistics/README.md#try-the-checked-screenshot-demo)
with same-signed APKs. Use only the synthetic Logistics app, keeping the
network disconnected. Verify that the clear image reaches the scripted
image-capable model only after explicit capture confirmation. Repeat with the
text-only model and the Automation build. Neither should get a screenshot
tool. Open the secure sign-in and verification pages using the fixture and
verify the SDK waits for the user with no tree or image sent to the model.
Repeat a capture while switching to a different window and another while
cancelling. Confirm nothing arrives later. Check that the model-interface
results and diagnostic exports for the blocked cases contain only allowed
status/reason metadata and that Task history and trace exports omit OCR text,
sensitive pixels and image bytes. Keep pass/fail observations only. On API 30
verify the full app reports scoped screenshots unsupported and retains the
tree path. Record these checks against the same commit as the matrix.

## Single-ABI size and release report

Use the same revision, JDK, Android SDK and NDK for both APKs in each pair.
The init script selects one ABI and adds the screenshot module to the second
Automation APK. Both APKs in each pair have the same app sources, application
ID, SDK levels and build type. The debug pair uses one debug signing key.
The sample Host App's release outputs are unsigned. Use a fresh output
directory for each build and keep the APKs for measurement. Set `abi=x86_64`
to measure that ABI in a separate run.

```sh
out="$(mktemp -d)"
abi=arm64-v8a
init=inquiry-ui-screenshot/measurement/apk-size.gradle
for type in Debug Release; do
  INQUIRY_BUILD_DIR="$out/$type-base" ./gradlew --offline --max-workers=1 \
    --rerun-tasks --no-build-cache -I "$init" "-PocrMeasurementAbi=$abi" \
    ":host-app:assembleAutomation$type"
  INQUIRY_BUILD_DIR="$out/$type-ocr" ./gradlew --offline --max-workers=1 \
    --rerun-tasks --no-build-cache -I "$init" "-PocrMeasurementAbi=$abi" \
    -PocrMeasurementWithScreenshot ":host-app:assembleAutomation$type"
done
```

The APKs are under `host-app/outputs/apk/automation/debug/` or
`host-app/outputs/apk/automation/release/` in each output directory. The
offline build uses a warmed Gradle dependency cache.

With Python 3.10+ run the command below. Set `--latest-api` to the highest API
supported for the release under evaluation. Omit `--scoped-safety passed` until
the JVM safety suites and the live scope checks above pass. A supplied run
must be from a physical device and a clean first install. Check those
conditions and the APK/commit provenance against the run notes.

```sh
python -B inquiry-ui-screenshot/measurement/report.py --latest-api 37 \
  --run ocr-api30-no-play.txt --run ocr-api30-play.txt \
  --run ocr-latest-no-play.txt --run ocr-latest-play.txt \
  --apks "$out/Release-base/host-app/outputs/apk/automation/release/host-app-automation-release-unsigned.apk" \
         "$out/Release-ocr/host-app/outputs/apk/automation/release/host-app-automation-release-unsigned.apk" \
  --scoped-safety passed
```

Missing matrix cells, failed protection or deadline checks, incomplete
instrumentation, and missing scoped safety evidence block release of the
screenshot module. The command exits 1 for a blocked report. Engineering
targets are reported individually and require a documented disposition if
missed. Run `python -B inquiry-ui-screenshot/measurement/test_report.py` to
verify the report logic without a device.

## Local measurement

The clean run at revision `7c7fc20bb15da4a2e79b223b38e53088989333ce` used
`:host-app:assembleAutomationDebug` with the measurement init script and
the arm64-v8a filter. Both APKs used the same app ID
(`io.github.inquirydev.host.automation`), debug signing key, JBR 21.0.11,
Android SDK platform 37 and NDK 25.2.9519653. The two inputs to the reporter
were the signed `host-app-automation-debug.apk` copied after each command,
first with the standard Automation dependencies and then with
`-PocrMeasurementWithScreenshot`.

| Build | Baseline | With screenshot OCR | Increase |
| --- | ---: | ---: | ---: |
| Fresh build directories | 12,564,855 bytes | 32,866,099 bytes | 20,301,244 bytes |
| Earlier clean run | 12,564,847 bytes | 32,866,099 bytes | 20,301,252 bytes |
| Earlier incremental | 12,564,847 bytes | 33,368,295 bytes | 20,803,448 bytes |

The earlier clean and incremental OCR APKs each had 32,746,467 bytes of
compressed ZIP entries. DEX ordering differed, and the incremental OCR APK
had 502,196 more bytes of ZIP overhead. The fresh build repeated the same
commands in separate empty build directories at the same app and SDK source.
Both fresh APKs gained 16 bytes in their uncompressed Inquiry and weekly PDF
libraries. ZIP overhead fell by 8 bytes in the baseline and by 16 bytes in
the OCR APK. That fresh debug increase missed the 20 MB target by 301,244 bytes.

The follow-up at `74787b56bda33fe10c09a3325289eb929726f4e3` built each APK
in its own empty output directory, using the same arm64-v8a comparison.
Both release APKs used the sample Host App's default unsigned release build.

| Build | Baseline | With screenshot OCR | Increase | 20 MB target |
| --- | ---: | ---: | ---: | --- |
| Signed debug | 12,564,863 bytes | 32,866,099 bytes | 20,301,236 bytes | Missed by 301,236 bytes |
| Unsigned release | 11,246,142 bytes | 30,508,070 bytes | 19,261,928 bytes | Met with 738,072 bytes to spare |

The added OCR native library accounts for 11,064,544 bytes in both builds.
Added model assets account for 3,040,666 bytes in release, and the DEX
increase is 4,576,004 bytes. The release size increase is 1,039,308 bytes
smaller than debug. The difference comes mainly from DEX, which accounts
for 920,540 bytes, followed by model asset storage and ZIP overhead. Both
OCR APKs contain the Chinese, Japanese and Korean models. The comparison
uses the existing full-resolution checks and safety limits.

The instrumentation APK was built. Physical device checks were unrun across
the four matrix cells. Cold startup, full-frame P95, process memory, offline
recognition and live scope therefore have no device measurements. Screenshot
release remains blocked pending the required protection and deadline evidence.
