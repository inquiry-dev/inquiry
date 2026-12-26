# Inquiry SDK release candidate acceptance

**Hold public Alpha, Beta and Stable.** The local candidate can be evaluated by
engineering consumers. The signed bundle is still version `0.1.0-local`.
Central namespace ownership, public key discovery and remote staging remain
unverified. One offline OCR run failed all 13 fixtures. A second run on
the same installation passed the fixtures but missed the speed and memory
targets. Physical-device OCR and a 16 KiB runtime remain untested.
No public upload or store review took place.

**Owner decision** — Does the evidence support entering a release stage?

## Candidate and provenance

The signed SDK and the demo source are from
`85cbf51a21e8134211f64bff9f66563b15d4effa` (2026-12-26).
The report commit adds documentation only. Test-only fixes and new evidence
are identified separately below. The demo resolved all six release AARs from the
extracted Central ZIP across its variants. The native fixture used the Core
and Native AARs from that ZIP. The source suites built the SDK separately. The HTTP and offline
consumer results come from the signing run at this revision, which compared
all 38 staged files and all 24 offline artifacts byte for byte. The offline
ZIP was regenerated from the signed ZIP and its digest matched.

Windows, JBR 21.0.11, Gradle 9.7.1, Android Gradle Plugin 9.2.0, SDK 37,
Build Tools 36.0.0, NDK 25.2.9519653 and CMake 3.22.1. The Android test
environment was one API 36 x86_64 emulator, four CPU cores and 4 KiB pages.
No physical phone was connected.

### SDK inventory

| Artifact | Bytes | SHA-256 |
| --- | ---: | --- |
| inquiry-central-0.1.0-local-85cbf51.zip | 2,440,250 | `dc5b38c3529fbb688697aec3720a43364228bdf1fb63e9acacf09a597fcaa8d9` |
| inquiry-maven-0.1.0-local.zip | 1,870,298 | `3232300c0f0b133ff81fb75678c3a82be33d925e0187b51326bbb3e33ed4df5c` |
| inquiry-bom-0.1.0-local.pom | 2,757 | `c8c83b853051fb11e48b79df01d692ea31c88b959dbd82fa4927a1dd07c887f5` |
| inquiry-core-0.1.0-local.aar | 1,321,749 | `ebb573d08f1b5bfc2f398033307cf22a3fa1b34d2ec880321e7a1935a1faf5b0` |
| inquiry-gradle-plugin-0.1.0-local.jar | 11,676 | `13d086b946e91c5df7228ee8a3c4728fe833d678798cdbb18279acd2788e3f3f` |
| inquiry-model-anthropic-0.1.0-local.aar | 50,058 | `61f540c31e4350fad84ce59714c516d8af93c62e0582c5e94d0244c2f8aa19c3` |
| inquiry-model-openai-0.1.0-local.aar | 80,307 | `dd8b8b2f621f919bd7bf99181709fbe59a2514c594e2a51d13beaf7f691b7165` |
| inquiry-native-0.1.0-local.aar | 111,910 | `9683cb8a92adade303aa34635652f9850b9ad470e12916588ef252c9e8894b35` |
| inquiry-ui-operation-0.1.0-local.aar | 181,933 | `e35bd200ceeb8220f2e1c8c7dd2fb02021eda169b6e4167b20f196c3b907e042` |
| inquiry-ui-screenshot-0.1.0-local.aar | 47,061 | `74fd4e5368042293af1469b82330b9a1b9914ddb5d05109d46439ed6dc1cc274` |
| io.github.inquirydev.gradle.gradle.plugin-0.1.0-local.pom | 1,457 | `94684d1e6103538614e9c9eb312290b5efa85e18a431d152931abcc63bd7290b` |

### Host demo

Version name `1.0`, code `1`, target SDK 37. Release APKs are unsigned.
These hashes identify this build. The separate Logistics target is a test
fixture outside the Maven publications. It was not rebuilt for these checks.

| APK | minSdk | Bytes | SHA-256 |
| --- | ---: | ---: | --- |
| host-app-automation-debug.apk | 30 | 9,840,648 | `cf57813bb1132574afd7dea6080d0ddf0a95139f1662714a9661775994736c37` |
| host-app-automation-release-unsigned.apk | 30 | 8,206,492 | `4d6c5d5afa7626be5235347d1687a76886ff155387927a26cfca83c6034198c0` |
| host-app-core-debug.apk | 26 | 2,913,786 | `2ac2dc1f1e5e2ca6406551a6068a4f676d405f6f932ee148fee482f027d30338` |
| host-app-core-release-unsigned.apk | 26 | 2,127,867 | `69dd40e7587a054b1de3e87a9fe52d951461a1b4ce58e56cf7170387d0ea6cf6` |
| host-app-full-debug.apk | 30 | 41,809,192 | `42087b649c3a040df3822ab14cbee235bea4a76a71258551bc6ab9a9421710c4` |
| host-app-full-release-unsigned.apk | 30 | 39,140,110 | `ac0b9cf12fcc5b24018f1e2ccd91f42d0285e9f64ad23a8a4665d26a8e9115ae` |
| host-app-native-debug.apk | 26 | 5,022,427 | `bf5f64d19a9d54b9b019fa1d93d9cbda5f8c8ab7a8d5d0a020d7b191abc4cf44` |
| host-app-native-release-unsigned.apk | 26 | 4,076,472 | `16a3ca89be65e5796f4f8f6b25726a99006e27cf5416e5c28109d264a788da87` |

All eight APKs pass 4 KiB and 16 KiB ZIP alignment checks. Every packaged
64-bit ELF passes the 16 KiB load-segment check. The packaged bridge bytes
match the Native AAR. Only debug builds contain the failure menu. The live
test harness is absent from all eight APKs.

## Acceptance results

| Check | Outcome | Evidence and limits |
| --- | --- | --- |
| Online and offline intake | Pass | Four clean consumers tested BOM plus marker and explicit versions plus module mapping over loopback HTTP and from the offline ZIP. Each ran the minimal Task and assembled Core and Full. Remote HTTPS is unverified. |
| Packaging | Pass | Real AARs passed BOM, explicit and 32-bit Screenshot cases. All 14 negative cases were rejected, covering Play, transitive and compile-only dependencies, missing NON_PLAY, low minSdk, incompatible or missing ABI filters, mixed versions, plugin skew and manifest configuration. |
| Installed consumer | Pass on x86_64 | Core, Native, Automation and Full loaded the expected classes. Native and Full loaded the bridge and Full loaded OCR. No arm64 device run. |
| C submission | Pass | 16 desktop JNI tests. On the emulator C submitted a Task through the published bridge and Kotlin read its completed result. |
| Foreground service | Pass on emulator | Review continued with the Activity stopped. The user could return to the same review and cancel it. The notification cleared. Lock screen, recents removal, battery saver and OEM restrictions remain unverified. |
| Share access | Pass on emulator | Both grant lapse and expiry denied new opens. See below. |
| Storage upgrade | Pass on JVM | Ten separate-process scenarios. Installed Android upgrade and URI grants across upgrades are unverified. |
| Public API and C ABI | Reviewed | No removal of a supported binary entry point was identified. See source migration notes below. |
| Permissions and Play boundary | Static checks passed | All eight manifests inspected. External Play review and Data safety answers are unverified. |
| Page size | Partial | Static checks passed. Device execution used 4 KiB only. |
| OCR | Inconsistent, performance missed targets | Multiple emulator runs. No physical-device evidence. |
| Publication | Local checks passed | Both namespace rights, public key discovery and remote staging are unverified. |

### Device isolation and sharing

Android refused an update over a different debug signer. Initial checks used
temporary IDs, which changed how the packaging fixture parsed its flavor.
After removing only the older Inquiry test packages with owner permission,
the four consumer tests, two sharing tests, foreground review and C submission
all passed under their original application IDs. The installed APK bytes
were checked against the build before instrumentation. The separate prototype
was left in place. The Core demo under test matches the debug digest above.

The grant test used separate host and receiver UIDs. A new read of the same
URI succeeded while the receiver Activity held its launch grant. After the
Activity finished and Android ended the grant, reopening failed while the
private copy still existed. In a second case the copy was aged 25 hours
with the grant still active. The provider denied the new read. The JVM suite
also checks cleanup and the 24-hour boundary. Previously the test invoked
package-specific revocation, which did not end this Activity grant. Neither
case can retract bytes already copied by the recipient.

### Offline OCR

The Android test APK was built from the same revision's Screenshot sources.
On the API 36 Google Play emulator, the test confirmed airplane mode, no
active networks and no Internet permission. The table retains
all runs. All fault injection checks passed. The first two measurements
overlapped other work. Zero successful checks left no usable
startup measurement in the first original-ID run.

| Run | Passed | Sensitive blocked | First check | Warm P95 | Extra PSS | Forced deadline |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Temporary ID | 13/13 | 6/6 | 5,198 ms | 3,504 ms | 172,311 KiB | 8,004 ms |
| Original ID | 0/13 | 0/6 | Unavailable | No samples | 214,919 KiB | 8,003 ms |
| Original ID, same install after main builds | 13/13 | 6/6 | 5,342 ms | 2,958 ms | 172,123 KiB | 8,007 ms |

Targets are ≤ 3,000 ms for first use, ≤ 2,000 ms for warm P95 (30 checks,
nearest rank) and ≤ 150 MB extra memory. The first run under the original application ID failed
all functional fixtures and yielded no warm samples. Its aggregate report
does not identify the exact failure or establish successful sensitive
filtering. The injected timeout is a separate test. Physical phones, secure
windows, actual window capture and offline first use on Android 11 and current
devices with and without Play services remain unverified. Hold Screenshot.

### Device APK digests

| Installed package | SHA-256 |
| --- | --- |
| io.github.inquirydev.host | `2ac2dc1f1e5e2ca6406551a6068a4f676d405f6f932ee148fee482f027d30338` |
| io.github.inquirydev.host.test | `7f75989f7f61f52612ad3d8891ac7d2738c59b5af0af6fbf36e4d685bcc420c6` |
| io.github.inquirydev.nativefixture | `b3b2e60edf3340fd31abd5d13b9ef0d37c3e707f38aeac31b82e0ed00c768894` |
| io.github.inquirydev.nativefixture.test | `d3bd3c27331530f665cc2dbd37002a67eedc43e430b4f29b3e582e9b1bcc59b2` |
| io.github.inquirydev.consumer.core | `4c72163e6e98fbcbec8c54c401760d03fb855432054197fec9e01a054853a6e4` |
| io.github.inquirydev.consumer.core.test | `bc5db6a99d2fe9ecf8a4b7f9208de5c1fbb3141a92f3f917cde7a594ab83226d` |
| io.github.inquirydev.consumer.native | `bebc67d69ec637c14185024e54825aa8a64dc7aadcf8cd328985ae05f60c28cd` |
| io.github.inquirydev.consumer.native.test | `81aa14a615542c68d865c3dfe1e1b605ff3cda56321d9218478f7dcf15d5e88b` |
| io.github.inquirydev.consumer.automation | `6581b33c977e352873c6b88d4466bd705a150bd2bd14a515647e6640c10a9d5a` |
| io.github.inquirydev.consumer.automation.test | `5527ee85f15552eb845080f82ffe747e8ff07acedd6f611c71004f3436ba2619` |
| io.github.inquirydev.consumer.full | `9844e834341af1242516e7894be17524a3fad0178202d8c523c4795b44bf4635` |
| io.github.inquirydev.consumer.full.test | `4bfa50868ce4d482c063a81a36c82f46e8f7b979cd05d6b8feedf88745bd97b8` |
| io.github.inquirydev.ui.screenshot.test | `6e4fdd7129b4a8686b109e04f3c50735707d8a8f821f81a1a9a3ccbfa235fe9b` |

### Unit and regression checks

Against the signed release AARs, 464 Host tests passed and 66 were skipped. Of these skips, 32 required live credentials and 34 were
variant-specific. The separate live run follows below. The debug failure
menu was exercised through Robolectric. Standard Trace checks cover input,
model, image, document and exception canaries. Release Core rejects Full
export. A separate scan found no credential matches in the live outputs.

| Signed AAR host suite | Passed | Skipped | Failed |
| --- | ---: | ---: | ---: |
| Core | 110 | 16 | 0 |
| Native | 110 | 20 | 0 |
| Automation | 130 | 18 | 0 |
| Full | 114 | 12 | 0 |

Some initial source checks overlapped other builds. They exposed test
instability that the single signed-AAR suite did not show.

| Attempt | Result before test repairs |
| --- | --- |
| Full 1 | 788 passed, 12 failed, 66 skipped. One consent expiry timeout preceded eleven overlay and handoff failures. |
| Full 2 | Incomplete. A repeated handoff prompt timed out. A later restart test blocked after cancellation. Two thread dumps placed the main thread at the same result wait. Only the stuck worker was terminated. |
| Automation 3 | 129 passed, 1 failed, 18 skipped. No launch intent was available to the PDF expiry fixture after approval. |
| Automation 4 | 130 passed, 18 skipped. |
| Automation 5 | 116 passed, 14 failed, 18 skipped. The first failure was a five-second timeout listing unfinished tasks in the background-wait menu test. Later scenarios timed out across three classes. |

Three changes to the UI Operation tests address these symptoms. Consent expiry
advances the Robolectric clock directly and cleans up after failure. A delayed
click must lead to a different sensitive request and a new dialog before the
fixture can change to a safe screen. Waiting for a cancelled task now lets the
main looper process cleanup. A regression test reproduced the blocking risk
with cleanup explicitly scheduled on Main. The exact pending cleanup in the
original hang is unknown. All 43 UI Operation tests passed together after
these changes.

Two Host tests also changed. The menu test now cancels its waiting task even
when a lookup fails. An injected failure previously caused five later failures
in that class. With cleanup only the injected failure remained. The cause of
the original five-second lookup timeout remains unconfirmed. In the PDF
fixture the provider's startup sweep could remove a new draft because the
Robolectric and filesystem clocks disagreed. A controlled interleaving
reproduced a failed copy. The test now waits for an expired sentinel to be
removed before sharing. The original failure did not record its copy status.

All five regression fixes after signing are restricted to test sources. No product timeout was raised
and no failed test was made to retry. An intermediate verification was stopped
during Core when the last fixture change arrived. The following runs all
used clean commit `62a55ab577555ae8c6dc90f64b209614a44b5ea1`. The SDK and
demo sources remained identical to the signed revision.

| Run | Scope | Passed | Failed | Skipped |
| --- | --- | ---: | ---: | ---: |
| 1 | Full source suite | 801 | 0 | 66 |
| 2 | Full source suite | 801 | 0 | 66 |
| 3 | Automation only | 130 | 0 | 18 |
| 4 | Automation only | 130 | 0 | 18 |
| 5 | Automation only | 130 | 0 | 18 |

Both complete runs included Automation, giving five consecutive successful
Automation executions. This is evidence from one machine. The earlier failures
occurred under concurrent load and that exact load has not been reproduced.

### Six Tasks with live models

[All 40 records](examples/live-runs/rc-85cbf51/) are from the signed AARs under
Robolectric. The tool invocations, consent flows and Task API used the demo
implementation. The target apps and images were fixtures, and PDF generation
used desktop JNI. Each provider produced 20 records. OpenAI used
`gpt-5.4-mini` and Anthropic used `claude-haiku-5-5`. All 40 have an empty
`differences` list. Fourteen applicable live tests passed. Eighteen variant
and capability combinations were skipped.

| Scenario | Coverage | Observed |
| --- | --- | --- |
| T1 meeting search | All four variants | Both models identified the December 13 meeting and delivery note. |
| T2 background PDF | Native, Automation, Full | The tool created the weekly PDF. |
| T3 share | All four | Both distinguished an Android-accepted launch from unconfirmed downstream viewing or sharing. |
| T4 order link | All four | Both reported order A17 and left the downstream outcome unconfirmed. |
| T5 order list | Automation, Full | Both reported B24 and D42 and opened B24. |
| T6 image and contrasts | Full with image, Full without image support, Automation without capture | Both read “Out for delivery” and withheld a status without image evidence. |

Two qualifications matter for human review. In T3 and T4 Claude sometimes
identified the requested app but also explained that the tool result did not
name the actual receiver. The harness records extra launch observations
outside the model-visible result. In [Full T6](examples/live-runs/rc-85cbf51/full/T6-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json)
Claude attributed the image to a user attachment. The app supplied the
image after capture. The status was correct and the attribution was wrong.
These records supplement the earlier live comparison without replacing it.

## Compatibility

Baseline: AARs built from `61735f2ef95b0b05c4003d572c29dd835bacc9f2`, an
earlier local distribution. A publicly released compatibility baseline was unavailable.

- C header and `inquiry_*` exports for `arm64-v8a` and `x86_64`: identical.
- OpenAI, Native and Screenshot JVM signatures: identical.
- The candidate restores the `HostUiRequest` three-argument
  constructor, `copy` and their default-argument entry points. Without them
  previously compiled callers could throw `NoSuchMethodError`.
  `HostUiRequestCompatibilityTest` failed without the overloads and passes
  with them.
- The other removed JVM signatures belong to Kotlin `internal` declarations or
  compiler-generated serialization constructors. The lock and timer change
  affects the internal `ToolClock` constructor and `runHandler` signature.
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

The local Central bundle covers six AARs, BOM, Gradle plugin and plugin marker.
All nine POMs include licence, project, SCM and developer fields. Seven binary
modules carry sources and documentation JARs. The documentation consists of
SDK guides. The project uses Apache-2.0. GnuPG in WSL verified 38 detached
signatures against primary fingerprint
`600179AC34944A9DC2308644C93A7E3769680E95` and the verifier checked 152 digests.
All 38 payloads passed the build-path scan, including native Prefab libraries.
All six scanner regression tests passed. The 78 files under `src/main` in the
seven published source trees matched the source JAR entries byte for byte.

The Maven group `io.github.inquiry-dev` and plugin marker group
`io.github.inquirydev.gradle` need separate ownership checks. A GitHub login
does not establish organization rights. The Portal must also be able to find
the public signing key. See [namespace registration](https://central.sonatype.org/register/namespace/),
[Central requirements](https://central.sonatype.org/publish/requirements/) and
[local signing](maven-distribution.md#sign-a-local-central-candidate-from-wsl).

| Stage | Assessment |
| --- | --- |
| Alpha | Hold. API evolution is allowed. Select a release version, establish publishing rights, validate that version's signed bundle and resolve outstanding safety and device checks before distribution. |
| Beta | Hold. Verify compatibility with the intended consumer baseline, including installed-app upgrades and target devices. |
| Stable | Hold. Define the supported API and apply SemVer. Incompatible public JVM or C interfaces, raising minSdk or removing an ABI normally require a major release. Explicitly experimental APIs may change in a minor release. |

**minSdk and ABI.** Core, both adapters and the bridge need API 26. UI
Operation and Screenshot need API 30. Window capture needs API 34. The bridge
ships `arm64-v8a` and `x86_64`. The OCR dependency also carries 32-bit
libraries, so set `ndk.abiFilters`. API 26 and API 30 devices were not run.

## Migration notes

Relative to the baseline:

- Upgrade the BOM, plugin and every explicitly versioned module together.
- Source-breaking for exhaustive `when`: `HostUiKind` adds
  `UiOperationConsent`, `UiOperationPaused`, `UiOperationGrant` and
  `UiOperationQuestion`. `TaskResult.Failed.Reason` adds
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

## Reproduce the candidate checks

Use the signed ZIP identified above and a new output directory. Set
`INQUIRY_BUILD_DIR` and the project cache outside the checkout. In WSL
use the public key in the verification keyring. The verification command
checks all signatures and digests before extraction.

```sh
python3 -B scripts/central-bundle.py verify 0.1.0-local --bundle "$BUNDLE" --fingerprint 600179AC34944A9DC2308644C93A7E3769680E95
python3 -B -m zipfile -e "$BUNDLE" "$OUT/repository"
```

Run the remaining tools on the build host with native paths. Use
`gradlew.bat` on Windows. The ABI command uses the earlier local Maven layout.
The JNI fixture path includes the desktop PDF library and its bridge.

```sh
python -B tests/published_paths.py "$OUT/repository"
python -B tests/verify-maven-consumer.py "$OUT/d" --distribution --candidate-repository "$OUT/repository" --offline
python -B tests/verify-maven-consumer.py "$OUT/m" --real-aars --candidate-repository "$OUT/repository" --offline
python -B tests/release-abi.py "$BASELINE_REPOSITORY" "$OUT/repository" "$OUT/abi" --javap "$JAVAP" --nm "$LLVM_NM"
./gradlew -I tests/release-demo.gradle -PinquiryVersion=0.1.0-local -PinquiryMavenRepository="$OUT/repository" -PfixtureNativeLibraryPath="$DESKTOP_JNI" :host-app:assembleCoreDebug :host-app:assembleCoreRelease :host-app:testCoreDebugUnitTest
```

Repeat for Native, Automation and Full. To reproduce the source stability
checks use two workers, a primed offline Robolectric cache, no build cache,
and the host PDF JNI fixture. Run these tasks twice and then the Automation
task alone three times. Keep the live credentials unset for the source runs.

```sh
./gradlew --offline --max-workers=2 --no-build-cache -PfixtureNativeLibraryPath="$DESKTOP_JNI" \
  :inquiry-core:testDebugUnitTest --rerun :inquiry-core:testReleaseUnitTest --rerun \
  :inquiry-model-openai:testDebugUnitTest --rerun :inquiry-model-anthropic:testDebugUnitTest --rerun \
  :inquiry-ui-operation:testDebugUnitTest --rerun :inquiry-ui-screenshot:testDebugUnitTest --rerun \
  :host-app:testCoreDebugUnitTest --rerun :host-app:testNativeDebugUnitTest --rerun \
  :host-app:testAutomationDebugUnitTest --rerun :host-app:testFullDebugUnitTest --rerun
```

For C submission, build
`tests/native-consumer` with `nativeAar` and `coreAar` pointing at the
extracted AARs. Run each instrumentation suite on a clean test device and
check the installed APK hashes. See [upgrade](../tests/storage-upgrade/README.md),
[OCR measurement](../inquiry-ui-screenshot/measurement/README.md) and
[live comparison](examples/live-vs-scripted.md) for prerequisites.
