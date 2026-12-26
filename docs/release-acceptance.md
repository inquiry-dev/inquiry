# Inquiry SDK release candidate acceptance

**Recommendation: hold Alpha, Beta and Stable.** Engineering consumers can
evaluate the local candidate. It is not ready for public distribution:

1. The publications lack what Maven Central requires, and the Native AAR
   embeds local build paths.
2. One on-device safety test fails as written (share grant revocation, see
   [Share expiry](#share-expiry-and-grant-revocation)). A failed safety check
   blocks release.
3. Physical-device OCR and 16 KiB runtime checks have not run. They gate the
   Screenshot module and every claim of 16 KiB support.

The full source unit test run is also unstable on the same code (see
[Unit test stability](#unit-test-stability)). Find the cause before relying on
one passing run.

A successful build is not store approval. Nothing was published.

**Owner gate:** does this evidence suffice to enter a release stage?

## Candidate

Run date 2026-12-26. All artifacts and checks use the product and test tree of
commit `f53a5bdf419553757aa78e3204a186937e0254a7`, on branch
`t3/release-candidate-acceptance`. The commit that adds this report changes
documentation only. Version `0.1.0-local`. The device tests were repeated with
APKs rebuilt from a later, documentation-only commit.

Environment: Windows 11, JBR 21.0.11, Gradle 9.7.1, AGP 9.2.0, Android SDK 37,
build tools 36.0.0, NDK 25.2.9519653, CMake 3.22.1 for Android and 4.4.0-rc2
for the desktop JNI fixtures. Device checks used one headless emulator:
Android 16 (API 36), x86_64, Google Play image, 4 KiB pages. No physical
device was available.

### Libraries, BOM and plugin

The ZIP's `SHA256SUMS` also covers every POM, Gradle metadata file and sidecar.
These checksums identify the set that was accepted. A rebuild in a different
build directory reproduced every published file except the Native AAR and its
Gradle metadata. Its libraries differ only in debug information and build ID:
the code is identical once both are removed.

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| inquiry-core-0.1.0-local.aar | 1296656 | `0cdaea6eb5097cca79bbe042ee1924dff6bdc61fa596362d8f2e997b10e4c942` |
| inquiry-native-0.1.0-local.aar | 162433 | `b76402b3d8f945b59ccb599e508aa6dec6811ef0de359f246175039878cac771` |
| inquiry-model-openai-0.1.0-local.aar | 80307 | `dd8b8b2f621f919bd7bf99181709fbe59a2514c594e2a51d13beaf7f691b7165` |
| inquiry-model-anthropic-0.1.0-local.aar | 50058 | `61f540c31e4350fad84ce59714c516d8af93c62e0582c5e94d0244c2f8aa19c3` |
| inquiry-ui-operation-0.1.0-local.aar | 181933 | `e35bd200ceeb8220f2e1c8c7dd2fb02021eda169b6e4167b20f196c3b907e042` |
| inquiry-ui-screenshot-0.1.0-local.aar | 47061 | `74fd4e5368042293af1469b82330b9a1b9914ddb5d05109d46439ed6dc1cc274` |
| inquiry-bom-0.1.0-local.pom | 2012 | `db0345da99912fa9007ae10bd3c8320762bd2300250eec5bef92efc6a6991ffe` |
| inquiry-gradle-plugin-0.1.0-local.jar | 11676 | `13d086b946e91c5df7228ee8a3c4728fe833d678798cdbb18279acd2788e3f3f` |
| io.github.inquirydev.gradle.gradle.plugin-0.1.0-local.pom | 695 | `818b2ee69162f5c3df50eaeae3fb996411234d725a7a5d01a72e171e1b6c0f5f` |
| inquiry-maven-0.1.0-local.zip | 1888963 | `1b167727af4b3a2e90298959bca3a13602e7cee62bd14133089e0cd0b31be140` |

### Demo variants and target app

Host demo version name `1.0`, version code `1`, target SDK 37. Release APKs are
unsigned. APK checksums identify the builds that were inspected; a rebuild
need not reproduce APK bytes.

| Build | minSdk | Bytes | SHA-256 |
| --- | ---: | ---: | --- |
| Core debug | 26 | 2915726 | `d249a2fbd4af8000ed3634414451d46555937251b7d09a065032ad36d3b74cbd` |
| Core release | 26 | 2127415 | `c838042a5ddc25ad11c98140be898cbd7b03fd45a3ce6bf14972feee817e86e7` |
| Native debug | 26 | 15483195 | `d84ffb6e48d0ab942d0a41e63d65a560338912ebcb063a32dfa1adaa4e4b81c8` |
| Native release | 26 | 14334784 | `86038809b5da9b4a2cdbd31f5c4b2605f703f4a351c05e1a427b33b1076564d1` |
| Automation debug | 30 | 20301416 | `c45e75b5ba480e14ec55132a147f9be36c68e7809a1a4bcebd71274183491399` |
| Automation release | 30 | 18448420 | `007c9234ceee1b8b99921e390bd75ccd35e4b8fa35be8d2eb8afc35ba9f5eafb` |
| Full debug | 30 | 52278568 | `a85586199720a414fdf93c90e65ac7e92dfd4cb24e95b0a49e270149c7e16d8d` |
| Full release | 30 | 49380110 | `4f239494b70047e5c5f37fa6ce1d839467c4d5c7788ab82e9e0b3605fd939dc8` |
| Logistics target debug | 26 | 29688 | `412a6f080fcbd20cb54e4bcc71a28fe32fe0c22487199cf38530757ef56b5656` |

All nine APKs pass `zipalign` at 4 KiB and 16 KiB, and their 64-bit ELF load
segments are aligned for 16 KiB. In each Native, Automation and Full APK the
bridge libraries are byte-identical to the Native AAR. Debug host APKs contain
the failure menu and release APKs omit it. No host APK contains the live
comparison harness.

## Results

| Item | Result | Environment and scope |
| --- | --- | --- |
| Source unit tests | **Unstable**: 852 tests passed in two full runs, not in two others | JVM and Robolectric: Core debug and release, both model adapters, UI Operation, Screenshot, four Host variants. 66 skips are credential-gated live tests. See [Unit test stability](#unit-test-stability). |
| Host tests against published AARs | Pass on isolated rerun | Robolectric. First run, in parallel with other load: 530 tests, 7 failures, all in Full, most of them wait timeouts. Full rerun alone: 126 tests, 0 failures, 12 skipped. Two later runs of all four variants: 530 tests, 0 failures. Treat these tests as sensitive to load. |
| Online and offline intake | Pass | Fresh consumer projects, BOM and explicit versions, over loopback HTTP and from the extracted ZIP with Gradle offline and a warm third-party cache. Remote HTTPS delivery: unverified. |
| Packaging matrix | Pass | Real AARs: 3 positive builds, 14 expected failures (Play violations, undeclared NON_PLAY, mixed versions, low minSdk, unsupported or missing ABI filters, missing manifest placeholder). Synthetic policy fixtures: 9 cases. |
| Published native loading | Pass at 4 KiB | The four consumer APKs installed and loaded their expected classes and native libraries. |
| C submission | Pass | Device: C code linked against the published AAR completed a Task (x86_64). Desktop JNI: 16 tests. arm64-v8a: build only. |
| Failure menu | Pass in Robolectric | Scenario tests ran against source and published AARs. Not exercised by hand on a device. |
| Trace export | Pass in Robolectric and JVM | Standard export from a published consumer holds no input or exception canary and release Core rejects Full. Leak checks cover sensitive, image, document and private tool values. |
| Upgrade, read-back, safe resume | Pass on JVM: 10 of 10 | See [Upgrade and recovery](#upgrade-and-recovery). Installed-app upgrade on Android: unverified. |
| Foreground review service | Pass | Device: a review continued with the Activity stopped, was rejoined and cancelled, and its notification cleared. Lock screen, battery saver, recents removal and vendor policies: unverified. |
| Share expiry | Pass for the SDK's 24 h limit | See below. |
| Share grant revocation | **Fail** (device test as written) | See below. |
| Six Tasks, live models | Pass with one remark | See [Six Tasks](#six-tasks). |
| OCR, emulator | Depends on emulator size | See [OCR](#ocr). |
| OCR, physical devices | **Unverified** | All four required cells. |
| 16 KiB pages | Static pass, runtime **unverified** | No 16 KiB image or device. |
| Public API and C ABI | Pass after one fix | See [Compatibility](#compatibility). |
| Maven Central readiness | **Fail** | See [Publication](#publication-and-versioning). |
| Published binaries free of build-machine data | **Fail** | The Native AAR's Prefab libraries carry debug information with absolute local paths. |
| Play review, Data safety | Unverified | External review. |

### Unit test stability

Four full runs of the same code on one machine:

| Run | Result |
| --- | --- |
| 1 | 852 tests, 0 failures, 66 skipped. |
| 2 | Did not finish. In the Automation variant `BackgroundReviewTest.fileBackedToolWaitsForAScreenAndKeepsItsTraceAndDeadlines` failed with `Tool timed out`, then `HostAppTest.scriptedSearchUsesTheRegisteredToolAndOnlyMatchingNotesFromTheDemoWeek` waited on its Task with no CPU use until it was stopped after more than an hour. |
| 3 | 852 tests, 7 failures, all in the Automation variant: four in `TaskInspectorTest`, three in `UrlOpenTest`, all waits that timed out. Two were `TaskQueue.cancel` not returning within 5 s. |
| 4 | 852 tests, 0 failures, 66 skipped. |

The Automation variant run alone after run 3 passed: 148 tests, 0 failures, 18
skipped. The cause is unknown. Load on the machine is one possibility; a real
defect in Task completion or cancellation is not ruled out.

### Share expiry and grant revocation

The SDK enforces the 24-hour limit in its content provider. On the emulator,
with the receiving app's grant still in place, a copy dated 25 hours back was
refused. Robolectric covers the boundary and cleanup.

`SharedFileGrantDeviceTest` fails: after
`revokeUriPermission(receiverPackage, uri, ...)`, the receiver could still read
the approved copy. It failed in all five runs. With
`revokeUriPermission(uri, ...)`, which revokes from every package, the receiver
was refused. Likely cause: on this image the per-package call leaves the grant
attached to the launched activity. The SDK makes neither call. The test was
left unchanged, and the two variations were temporary diagnostics. Before
release, decide whether the test's assumption is wrong or the product must
revoke on its own. Until then the exposure is bounded by the 24-hour check:
new opens of the approved copy succeed while Android's grant lasts.

### Six Tasks

Live models against the published AARs under Robolectric, with the demo's real
tools, consent dialogs and public Task API: `gpt-5.4-mini`
(OpenAI-compatible, `api.openai.com`) and `claude-haiku-5-5`
(`api.anthropic.com`). Target apps and screenshot delivery are test fixtures;
the PDF tool runs through desktop JNI. 40 reports across Core (T1, T3, T4),
Native (T1–T4), Automation (T1–T5 and the no-screenshot contrast) and Full
(T1–T6 and the non-image contrast). The harness flagged no differences.

A read of all 40 replies found no handoff reported as completed. Remark: the
Anthropic Full T6 reply gives the correct status, says it read it from an
attached image, and also says the capture tool returned no image data. The
reply checks are English string heuristics and do not replace human review.

The Tasks were not run with live models on a device.

### OCR

`OfflineOcrDeviceTest`, airplane mode, no network, Internet permission denied,
Google Play services present, emulator only.

| Emulator | Runs | Result |
| --- | ---: | --- |
| 4 cores, 2 GB (AVD default) | 4 | All failed. The first check exceeded the 8 s limit, the SDK disabled screenshots for the session and released no image. |
| 6 cores, 4 GB (8 requested; the emulator caps at 6) | 4 | 13 of 13 synthetic cases passed, 6 of 6 sensitive cases blocked, fault checks passed. |

| Measure (6-core runs) | Observed | Engineering target |
| --- | --- | --- |
| First usable check | 2,759 to 3,411 ms | ≤ 3,000 ms (two of four over) |
| Warm P95, 30 checks | 1,506 to 1,906 ms | ≤ 2,000 ms |
| Extra process memory | about 163 to 175 MB | ≤ 150 MB (over) |
| Forced timeout | 8,002 to 8,063 ms in all eight runs | 8 s |
| APK growth, arm64-v8a release | 19,294,810 bytes | ≤ 20 MB |

The 4-core result fails closed, but it shows that slow hardware loses the
screenshot feature on its first capture. Emulator numbers are not device
evidence. Window capture, secure windows and first-install behaviour on
Android 11 and current devices, with and without Play services, remain open.
The Screenshot module stays gated.

## Compatibility

Baseline: AARs built from `61735f2ef95b0b05c4003d572c29dd835bacc9f2`, an
earlier local distribution. No version has been published, so no released
consumer baseline exists.

- C header and `inquiry_*` exports for `arm64-v8a` and `x86_64`: identical.
- OpenAI, Native and Screenshot JVM signatures: identical.
- **Fixed:** the candidate had lost the `HostUiRequest` three-argument
  constructor, `copy` and their default-argument entry points, so callers
  compiled earlier would throw `NoSuchMethodError`.
  `HostUiRequestCompatibilityTest` failed without the overloads and passes
  with them.
- The other removed JVM signatures belong to Kotlin `internal` declarations or
  compiler-generated serialization constructors.
- `tests/release-abi.py` compares JVM-visible signatures and C exports. It
  does not check behaviour, Kotlin metadata or source compatibility.

## Upgrade and recovery

`tests/storage-upgrade/run.py` wrote stores with Core AARs from
`8f16928527c3587d48c5c9bbf7e59f017cdd4fe4` and
`978d1d4d438956d1c46418cbc04a82221812a887`, killed each writer at its
checkpoint, read the store with the candidate without modifying it, resumed
explicitly and reopened the result in another JVM. Ten scenarios passed,
including an interrupted effect that was not replayed, renewed and revoked
approval, a missing model and tool, an expired File ID and unusable Trace
storage. These are Windows JVM results. URI grants across an app upgrade are
unverified.

## Publication and versioning

**Maven Central.** The candidate POMs hold coordinates and dependencies only.
Missing: project name, description, URL, licence, developer and SCM metadata,
source and documentation JARs, and signatures. The version is `0.1.0-local`.
The repository declares no licence, which the first-version specification
leaves out of scope; an owner decision is needed before any public upload.
The Native AAR's Prefab copies of `libinquiry.so` are not stripped and record
the build machine's absolute paths. Strip them or remap the paths before any
public upload. That also removes the rebuild difference noted above.
Namespace and Gradle Plugin Portal publishing rights are unverified
([distribution guide](maven-distribution.md)).

**Stages.**

| Stage | Required | Now |
| --- | --- | --- |
| Alpha | Central-ready publication, a prerelease version, consumer checks, passing safety checks. API changes allowed and documented. | Consumer checks pass. Publication and safety do not. |
| Beta | Alpha, plus compatibility against the intended baseline and device evidence for upgrade and runtime. | Not met. |
| Stable | Beta, plus a declared public API under SemVer. Incompatible JVM or C interfaces, a higher minSdk or a removed ABI need a major version; declared experimental APIs may change in a minor. | Not met. No public API or experimental surface is declared, and many `internal` classes are visible in bytecode. |

**minSdk and ABI.** Core, both adapters and the bridge need API 26. UI
Operation and Screenshot need API 30; window capture needs API 34. The bridge
ships `arm64-v8a` and `x86_64`. The OCR dependency also carries 32-bit
libraries, so set `ndk.abiFilters`. API 26 and API 30 devices were not run.

## Migration notes

Relative to the baseline:

- Upgrade the BOM, plugin and every explicitly versioned module together.
- Source-breaking for exhaustive `when`: `HostUiKind` adds
  `UiOperationConsent`, `UiOperationPaused`, `UiOperationGrant` and
  `UiOperationQuestion`; `TaskResult.Failed.Reason` adds
  `SensitiveHandoffExpired`.
- `TaskLimits` adds an optional sensitive handoff deadline and keeps the
  earlier constructor and `copy` overloads.
- After a restart, inspect saved work and call `resume` explicitly. An
  interrupted tool outcome stays unknown and is not replayed
  ([process recovery](process-recovery.md)).
- Downgrading stored data is not supported.

## Play boundary, permissions and data

- Core and Native demos resolve no UI Operation or Screenshot module and
  declare no accessibility service. Automation and Full declare NON_PLAY and
  bind one. The build plugin rejects these modules in undeclared variants. It
  cannot tell which store an app is actually shipped to.
- Every host APK declares `ACCESS_NETWORK_STATE`, `HIDE_OVERLAY_WINDOWS`,
  `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` and
  `POST_NOTIFICATIONS`. Core and Native add `INTERNET`; the demo removes it
  from Automation and Full, which still merge the model adapters. Full adds an
  app-scoped non-exported receiver permission.
- The foreground service and its `specialUse` subtype belong to the demo, not
  the SDK. A Play app needs its own declaration and demonstration.
  [Foreground service requirements](https://support.google.com/googleplay/android-developer/answer/13392821)
- Instructions, tool results, screen trees and approved images go to the model
  endpoint the Developer configures. Traces stay local unless the Host exports
  them. OCR runs on the device; ML Kit documents its own usage metrics.
  Privacy policy, prominent disclosure, consent and Data safety answers are
  the Host App's responsibility and are unreviewed here.
  [AccessibilityService policy](https://support.google.com/googleplay/android-developer/answer/10964491)

## Reproduce

Run from a clean checkout with every output outside it. Set
`INQUIRY_BUILD_DIR` and the Gradle project cache there.

```sh
./gradlew publishAllPublicationsToInquiryLocalRepository \
  -PinquiryVersion=0.1.0-local -PinquiryMavenRepository="$OUT/repository"
python -B tests/verify-maven-consumer.py "$OUT/d" --distribution --candidate-repository "$OUT/repository"
python -B tests/verify-maven-consumer.py "$OUT/m" --real-aars --candidate-repository "$OUT/repository"
python -B tests/release-abi.py "$BASELINE_REPOSITORY" "$OUT/repository" "$OUT/abi" --javap "$JAVAP" --nm "$LLVM_NM"
./gradlew -I tests/release-demo.gradle -PinquiryVersion=0.1.0-local \
  -PinquiryMavenRepository="$OUT/repository" -PfixtureNativeLibraryPath="$DESKTOP_JNI" \
  :host-app:assembleCoreDebug :host-app:testCoreDebugUnitTest   # repeat per variant and for release
```

The native consumer, upgrade probe, OCR, live comparison and size measurement
have their own instructions in `tests/native-consumer/`,
[the upgrade probe](../tests/storage-upgrade/README.md),
[OCR measurement](../inquiry-ui-screenshot/measurement/README.md) and
[live comparison](examples/live-vs-scripted.md). Before device
instrumentation, confirm that every install succeeded: an older package with a
different signature makes `adb install` fail while the old test still runs.
`logistics/` is a separate build and needs its own dependency downloads.
