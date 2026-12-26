# Inquiry Maven installation and data disclosure

This guide covers the `0.1.0-local` candidate. The Kotlin namespace is `io.github.inquirydev`, with subpackages for adapters and optional capabilities. The Maven group is `io.github.inquiry-dev`. Apply plugin ID `io.github.inquirydev.gradle` at the same version as the libraries, whether those versions come from the BOM or explicit dependencies.

## Repository and publication status

| Source | Status |
| --- | --- |
| Local Maven directory | Produced with the checkout's Gradle wrapper. Use a directory path in both Gradle repository scopes. |
| Candidate HTTPS Maven repository | Use an approved Maven endpoint serving the same files. The verification uses an ephemeral HTTP server bound to `127.0.0.1` for this role. Remote staging and HTTPS delivery remain unverified. |
| Offline ZIP | Extract the fixed-version Maven layout and point Gradle at its `repository/` directory. |
| Maven Central and Gradle Plugin Portal | Public probes of the Core and plugin implementation metadata on Central returned HTTP 404. The Portal marker metadata request redirected to Central and returned 404. The Portal listing request returned HTTP 400. Publication and publishing rights for these coordinates are unverified. |

Sonatype allows hyphens in a Maven group. GitHub organization namespaces require ownership verification, and automatic GitHub username verification does not establish the organization's rights. The offline ZIP is a fixed-version Maven repository for consumption. A Central upload would require verification and the applicable publication metadata, signatures and supporting artifacts. The Gradle Plugin Portal has its own account and approval process. [Sonatype namespace registration](https://central.sonatype.org/register/namespace/), [Central publication requirements](https://central.sonatype.org/publish/requirements/), [Gradle Plugin Portal publication](https://plugins.gradle.org/docs/publish-plugin)

## Sign a local Central candidate from WSL

Gradle stages unsigned files locally. Each library and the plugin implementation also
ship source and documentation JARs. The javadoc classifier carries the SDK guides.
The release step signs the staged bytes separately with the WSL user's GnuPG agent.
It requires a full primary fingerprint. Keep the private key in GnuPG and enter any
passphrase only in Pinentry. Gradle needs no signing secrets.

Run the publish command below first. In a WSL terminal at the checkout, set
`REPO` to the staged Maven directory and `BUNDLE` to a new output ZIP, both as
Linux paths. Set `FPR` to the primary fingerprint shown by `gpg --list-secret-keys --fingerprint`.

```sh
export GPG_TTY=$(tty)
python3 -B scripts/central-bundle.py check 0.1.0-local --repository "$REPO"
python3 -B scripts/central-bundle.py sign 0.1.0-local --repository "$REPO" --fingerprint "$FPR" --bundle "$BUNDLE"
python3 -B scripts/central-bundle.py verify 0.1.0-local --fingerprint "$FPR" --bundle "$BUNDLE"
```

The signer checks the nine publications and Gradle SHA-256 sidecars before signing.
It verifies all detached signatures against the requested primary fingerprint and
checks four digests per artifact before saving the [Central bundle](https://central.sonatype.org/publish/publish-portal-upload/).
The offline consumer ZIP below has a separate layout. Neither command uploads files.
Confirm Central can retrieve the public key and verify publishing rights for both
`io.github.inquiry-dev` and the distinct marker group `io.github.inquirydev.gradle`
before any external release.

## Build or verify the offline ZIP

Use JDK 21, Android platform 37, build-tools 36.0.0, and the checkout's Gradle 9.7.1 wrapper. The publisher also needs NDK 25.2.9519653 and CMake 3.22.1 for the native AAR. The ZIP builder uses Python 3.11 or later. Use an existing output directory outside the checkout and a version that matches the local publication.

```sh
./gradlew publish -PinquiryVersion=0.1.0-local \
  -PinquiryMavenRepository=/absolute/output/staged-maven
python scripts/build-maven-zip.py /absolute/output/staged-maven 0.1.0-local \
  /absolute/output/inquiry-maven-0.1.0-local.zip
unzip /absolute/output/inquiry-maven-0.1.0-local.zip -d /absolute/output/inquiry-offline
cd /absolute/output/inquiry-offline
sha256sum -c SHA256SUMS
```

On Windows use `gradlew.bat`, absolute Windows paths and `Expand-Archive`. From the extracted directory, verify every entry in PowerShell.

```powershell
Get-Content SHA256SUMS | ForEach-Object {
    $digest, $path = $_ -split '  ', 2
    if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $digest) {
        throw "SHA-256 mismatch for $path"
    }
}
```

The archive preserves the six AARs, library POMs and Gradle Module Metadata, the BOM POM and metadata, plugin JAR/POM/metadata, and plugin marker POM. Each artifact has a Maven `.sha256` sidecar, and `SHA256SUMS` covers the artifacts and sidecars. Compare the archive hash with the hash received through your trusted distribution channel before extracting a delivered ZIP. Fixed coordinates need no version listing. Third-party artifacts, the Android SDK, JDK and Gradle distribution are separate prerequisites.

## Install in a clean Host App

Create an Android application with AGP 9.2.0, `compileSdk = 37`, `minSdk = 26`, and `android.useAndroidX=true`. Set `inquiryMavenRepository` to the absolute local Maven path, the HTTPS Maven URL or the extracted ZIP's `repository/` path. Keep the third-party repository URLs consistent with your Gradle cache or use your organization's Maven mirrors. These settings scope Inquiry coordinates to the selected source.

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven { url = uri(providers.gradleProperty("inquiryMavenRepository").get()) }
            }
            filter {
                includeGroup("io.github.inquiry-dev")
                includeGroup("io.github.inquirydev.gradle")
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven { url = uri(providers.gradleProperty("inquiryMavenRepository").get()) }
            }
            filter { includeGroup("io.github.inquiry-dev") }
        }
        google()
        mavenCentral()
    }
}
```

```kotlin
// app/build.gradle.kts
plugins {
    id("com.android.application") version "9.2.0"
    id("io.github.inquirydev.gradle") version "0.1.0-local"
}

android {
    namespace = "com.example.inquiryhost"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        targetSdk = 37
    }
}

dependencies {
    implementation(platform("io.github.inquiry-dev:inquiry-bom:0.1.0-local"))
    implementation("io.github.inquiry-dev:inquiry-core")
}
```

For explicit versions, use `implementation("io.github.inquiry-dev:inquiry-core:0.1.0-local")` and omit the platform. Add the same version to each selected Inquiry library. The stock plugin marker `io.github.inquirydev.gradle:io.github.inquirydev.gradle.gradle.plugin:0.1.0-local` depends on `io.github.inquiry-dev:inquiry-gradle-plugin:0.1.0-local`. When a repository exposes only the implementation, keep the plugin ID and version declaration and put this mapping inside `pluginManagement`. [Gradle plugin resolution](https://docs.gradle.org/current/userguide/plugins_intermediate.html#sec:plugin_markers)

```kotlin
resolutionStrategy {
    eachPlugin {
        if (requested.id.id == "io.github.inquirydev.gradle") {
            useModule("io.github.inquiry-dev:inquiry-gradle-plugin:${requested.version}")
        }
    }
}
```

For a disconnected machine, provision the JDK, Android SDK and Gradle wrapper distribution first. Warm a Gradle user cache for all selected variants and tasks, including their plugin, test and transitive dependencies, against the same Google Maven, Maven Central and Plugin Portal URLs. You can also use local mirrors containing those dependencies, including POMs and module metadata. Mirror URLs need their own cache entries. Run `./gradlew --offline :app:assembleDebug -PinquiryMavenRepository=/absolute/output/inquiry-offline/repository`. The ZIP alone cannot bootstrap a machine with an empty dependency cache and no mirrors. [Gradle dependency caching](https://docs.gradle.org/current/userguide/dependency_caching.html)

The [minimal Task](../tests/maven-consumer/src/main/kotlin/io/github/inquirydev/consumer/OfflineInquiry.kt) uses a scripted Model Client. It submits `hello` and checks the completed text `Received: hello` without an API key. Use the [variant examples](android-gradle.md#split-play-and-non-play-builds-by-flavor) for UI Operation and screenshots. For upgrades, install the new Maven source, change the plugin version and the BOM or every explicit Inquiry version together, then rebuild every shipping variant. Check the resolved graphs, merged manifests, native libraries and privacy disclosure after changing dependencies.

## Modules and data flow

Compressed publication sizes below are in bytes from the Windows distribution verification at commit `766316dff55b379fcb87744329b4aa0e57c262d6` (see the ZIP digest below). The listed dependencies are direct module or library dependencies. The Host App's resolved graph determines the full transitive set.

| Module | Bytes | Android and native support | Dependencies and permissions | Data flow and distribution |
| --- | ---: | --- | --- | --- |
| `inquiry-core` | 1,184,191 | API 26+, no native library | Kotlin serialization JSON 1.9.0 and coroutines core 1.10.2. Declares `ACCESS_NETWORK_STATE` and `HIDE_OVERLAY_WINDOWS`. Merges a private file provider with scoped URI grants and a private picker activity. | Runs Tasks in the Host App. Instructions, conversation history, tool schemas, results and approved data flow to the selected Model Client. The host chooses the client, records and Trace export. The Android document picker provides access to User-selected files. App Integration handoffs use the approval and sharing flow below. Core is eligible for the plugin's default Play variant. |
| `inquiry-model-openai` | 80,307 | API 26+, no native library | Core and OkHttp 4.12.0. Declares `INTERNET`. | Sends model request content, tool inputs/results in history and supplied images when supported to the Developer's configured Chat Completions endpoint. Uses a runtime bearer credential. Eligible for the default Play variant. |
| `inquiry-model-anthropic` | 48,180 | API 26+, no native library | Core and platform HTTP. Declares `INTERNET`. | Sends equivalent request data to the configured Messages endpoint under runtime-provided authentication. Prompt caching defaults to enabled and can be disabled by the Developer. Eligible for the default Play variant. |
| `inquiry-native` | 162,455 | API 26+, `arm64-v8a` and `x86_64` | Core and coroutines Android 1.10.2. Bundles `libinquiry.so` and the `inquiry` Prefab headers and libraries. No new manifest permission. | Bridges Task and Host Tool inputs and outputs between Kotlin/JVM and the host's C or C++ code in the same process. The host's tool implementation determines further data use. Eligible for the default Play variant on a supported ABI. |
| `inquiry-ui-operation` | 76,738 | API 30+, no native library | Core and coroutines Android 1.10.2. Adds an accessibility service protected by `BIND_ACCESSIBILITY_SERVICE`. The User enables it in Android settings. | Observation of a fixed synthetic Target App, plus optional tree-only actions (click, long press, type and submit, scroll, back, open the app, wait) when the Host registers an actor name. The selected Model Client can receive the filtered visible tree as untrusted data. Sensitive or protected screens are handed off to the User. Requires explicit `NON_PLAY`. |
| `inquiry-ui-screenshot` | 47,061 | API 30+ package, API 34+ window capture. Bundled OCR transitives carry `arm64-v8a`, `x86_64`, `armeabi-v7a`, and `x86`. | UI Operation, coroutines Android 1.10.2, and ML Kit Chinese, Japanese and Korean recognizers 16.0.1. Adds screenshot capability to the existing service. ML Kit contributes initialization and transport components to the merged manifest. | Full-resolution images are checked on-device before annotation. The OCR output stays out of model input, tools, logs and history. Capture is limited to the same-signed synthetic Logistics demo. After separate User confirmation and complete on-device checks, an annotated image can go to the selected image-capable Model Client, including a configured remote endpoint. Secure or sensitive screens are handed off to the User. Requires explicit `NON_PLAY`. |
| `inquiry-bom` and `inquiry-gradle-plugin` | 2,012 BOM POM, 11,676 plugin JAR, 695 marker POM | Gradle build only | BOM constrains all six libraries. The plugin uses the AGP API and checks the resolved Android variant. | The plugin resolves build coordinates and enforces version, distribution, minimum SDK and ABI rules. It stays off the APK classpath and handles no Task data. |

See the [OpenAI adapter](openai-model-client.md), [Anthropic adapter](anthropic-model-client.md), [Task recovery](process-recovery.md) and [Trace export](traces.md) guides for endpoint behavior and local data handling. A Developer should describe the actual configured endpoints and who can see payloads, identify which tools can transfer data out of the app, and disclose local record and Trace retention according to the Host App's configuration.

`UiOperation.install(context, inquiry, name, target, isTrustedTarget)` registers a reader for one explicit `ComponentName` in a separate synthetic app. The Host App supplies the trust predicate. The SDK checks it before asking for access and again before reading. The User enables the accessibility service in Android settings. The reader requires a Target App Grant and Screen Takeover confirmation. Observation stays inside the granted, current window and returns filtered visible content or a status such as unreadable. Passing an actor name to the accent overload also registers one tree-only Logistics action tool; actions address the latest numbered tree only, use no coordinates or screenshots, and are limited to the same-signed synthetic fixture. App Integration is a separate Core API.

The Logistics sample requires the fixture and Host App to have the same signer. The User confirms switching in the Host; an `open_app` action likewise starts only on that explicit Host Screen Takeover confirmation, never on a retroactive overlay approval. The SDK then presents any required Target App Grant, the Logistics question and one-read consent in its overlay over the fixture. Each action is previewed in the overlay with its target and effects before it runs, outlining the addressed field or control; text input and consequential actions require a fresh, never-remembered approval, and a combined type-and-submit approval states both effects. After an action the SDK waits for the screen to settle (or the wait bound) and reports whether the system accepted it, the foreground app, whether the screen changed, and the new tree. If an action that only launched the app pauses on a sensitive screen, **Continue** runs only a content-free safety check: it releases no tree, because every read still requires its own approval. The result reports the launch (`launched`, no tree, not observed), and the Host resumes once with a fresh read under a separate one-read approval; the app is never launched twice, and a still-sensitive screen returns no tree. If the User pauses or the overlay cannot safely present a request, the SDK waits for the User to review the pause in the Host. Continuing requires a fresh Screen Takeover confirmation.

For screenshots, declare a `NON_PLAY` variant and install the optional module. The SDK reader checks for the fixed Logistics fixture and a matching Host App signature. The service must be enabled and connected, the Model Client must support images, and the User must grant Target App access and separately confirm capture. API 34 and later use Android's window-scoped screenshot API. API 30–33 support the tree path. The shipped demo uses a local scripted Model Client and removes Internet permission. An image that passes the checks is sent as a live model attachment and omitted from persisted Task history and Trace export.

Core App Integration handoffs resolve an eligible receiving Activity, obtain the Target App Grant where needed, and confirm Screen Takeover. Transfers such as sharing a file or composing a message also require a fresh Data Transfer Approval that previews the receiving app and proposed data. On approval, Android delivers the data to the selected app. File approval shows the name, MIME type, size and SHA-256. Core rechecks the source and passes a private snapshot through a read-only content URI with Android's temporary grant.

Each approved share gets its own snapshot and URI for up to 24 hours from handoff. Android can end the temporary grant sooner. Releasing the original File ID or closing the Conversation leaves the shared copy available for the rest of its grant and leaves the external original intact. At expiry, the provider denies new opens and schedules cleanup. An already-open reader can finish, and a recipient can retain bytes it already copied. A later share has a separate lifetime and recipient scope.

## OCR, telemetry and packaging limits

The bundled Text Recognition v2 models cover English, Traditional and Simplified Chinese, Japanese and Korean. All three recognizers check an eligible image sequentially under an eight-second bound that includes initialization and retry. An incomplete check withholds the screenshot. Bundling ships the recognizer models at install time. Update the Host App to update the bundled model versions. [ML Kit Text Recognition v2](https://developers.google.com/ml-kit/vision/text-recognition/v2/android), [ML Kit model installation paths](https://developers.google.com/ml-kit/tips/installation-paths)

Google says ML Kit processes these input images and result text on-device. Google also documents ML Kit usage and performance reporting, including device and app information, per-installation identifiers for bundled features, latency, input and output sizes, feature configuration and version, event types and errors. The Host App's network and merged manifest affect actual transmission. Describe Google's processing of these metrics in the Host App's disclosure. Model Client delivery of an authorized screenshot is a separate data flow with the endpoint the Developer configures. [ML Kit terms and privacy](https://developers.google.com/ml-kit/terms), [ML Kit Android data disclosure](https://developers.google.com/ml-kit/android-data-disclosure)

For an APK that contains both OCR and the C bridge, explicitly filter the variant to `arm64-v8a`, `x86_64`, or both. The bridge's ABI restriction applies only to variants that package it. The six-AAR matrix at the same commit measured an unminified Core debug APK at 2,691,945 bytes, Native at 2,784,618 bytes, Automation at 6,991,508 bytes, and Full at 39,087,519 bytes. Full included 43 OCR model assets occupying 3,121,354 compressed bytes in the APK and two uncompressed 64-bit OCR libraries totaling 22,690,672 bytes. This measurement includes both model adapters in each flavor and is specific to the fixture. Use your own App Bundle and ABI split output to estimate download and install sizes.

## Reproduce and inspect the installation test

Set `JAVA_HOME` and `ANDROID_HOME`. From the SDK checkout, run the verifier with a new output directory. The command's `--offline` applies to producer dependency resolution. The two localhost consumers run in regular Gradle mode. The two extracted-ZIP consumers run with `--offline` after the server has stopped. In all cases the Gradle user cache or mirrors must contain third-party dependencies.

```sh
python -B tests/verify-maven-consumer.py /absolute/new-output-directory \
  --distribution --offline --rerun-tasks
```

The acceptance matrix consists of localhost Maven with the BOM and marker, localhost Maven with explicit coordinates and `useModule`, and the same two modes from the extracted ZIP. Each starts in a fresh standalone Host App, runs the single minimal Task test, and assembles Core and Full debug APKs. In the Windows verification at commit `766316dff55b379fcb87744329b4aa0e57c262d6`, the test passed in all four cases. Each produced Core and Full debug APKs of 2,691,945 and 39,087,519 bytes respectively. The ZIP from that run was 1,669,445 bytes (SHA-256 `d470dba91673852e3019fd774239a712e61c94ca4763fd2583bbceb99f4fb605`). Rebuild sizes and hashes can vary. Use the summary from each run to identify its outputs.

The verifier checks both resolved classpaths, the policy in the APK manifests, APK contents, ABI support and 4 KiB and 16 KiB native library alignment. See `distribution-summary.json` for bytes, digests, routes, resolution graphs and test reports, and `http-*-requests.json` for the captured HTTP paths. The [device steps](android-gradle.md#device-pass) cover Android installation and instrumentation. Android installation and runtime on 4 KiB and 16 KiB devices, live scoped capture, first-use offline OCR with and without Google Play services, device latency, and live provider calls remain unverified. Screenshot release remains blocked pending on-device validation.
