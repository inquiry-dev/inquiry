# Android Gradle integration

For the distributable Maven ZIP, clean online and offline installation, measured module sizes, and Host App data disclosure, see the [Maven installation guide](maven-distribution.md).

## Publish to a local repository

Use the SDK checkout's Gradle wrapper with JDK 21 and the Android SDK listed in the [build instructions](../README.md#build). The full build publishes the AARs, BOM, plugin JAR, and plugin marker to a local Maven directory. Building the optional `inquiry-native` AAR requires NDK 25.2.9519653 and CMake 3.22.1.

```sh
./gradlew publish -PinquiryMavenRepository=/absolute/path/to/inquiry-maven
```

On Windows use `gradlew.bat` and an absolute Windows path. The default repository is `build/repository`. Set `-PinquiryVersion=<version>` to publish a version other than `0.1.0-local`. Use that same version in the Host App's plugin and dependencies.

To publish the Kotlin-only core, BOM and plugin with the base Android SDK, select their tasks explicitly.

```sh
./gradlew :inquiry-core:publish :inquiry-bom:publish :inquiry-gradle-plugin:publish \
  -PinquiryMavenRepository=/absolute/path/to/inquiry-maven
```

## Add Inquiry to a Host App

Add the local Maven repository to both resolution blocks in `settings.gradle.kts`. Keep the Host App's existing repositories for Android and its third-party dependencies.

```kotlin
pluginManagement {
    repositories {
        maven { url = uri("/absolute/path/to/inquiry-maven") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        maven { url = uri("/absolute/path/to/inquiry-maven") }
        google()
        mavenCentral()
    }
}
```

Apply the plugin and add the libraries in the Android application module's `build.gradle.kts`. The plugin stays on the build classpath. This example manages library versions through the BOM.

```kotlin
plugins {
    id("com.android.application") version "9.2.0"
    id("io.github.inquirydev.gradle") version "0.1.0-local"
}

dependencies {
    implementation(platform("io.github.inquiry-dev:inquiry-bom:0.1.0-local"))
    implementation("io.github.inquiry-dev:inquiry-core")
}
```

For explicit library versions, omit the BOM and use `implementation("io.github.inquiry-dev:inquiry-core:0.1.0-local")`. If your repository supplies the plugin JAR without the marker, add this mapping inside `pluginManagement`.

```kotlin
resolutionStrategy {
    eachPlugin {
        if (requested.id.id == "io.github.inquirydev.gradle") {
            useModule("io.github.inquiry-dev:inquiry-gradle-plugin:${requested.version}")
        }
    }
}
```

After the Host App's Gradle distribution and third-party dependencies are cached, use `--offline` to consume this repository without a network connection.

## Split Play and non-Play builds by flavor

Every variant follows Play restrictions by default. Add the optional UI Operation AAR only to a flavor distributed outside Google Play with minSdk 30 or higher. Explicitly declare each eligible variant. The plugin passes `NON_PLAY` to the UI Operation manifest through the `inquiryDistribution` placeholder.

```kotlin
import io.github.inquirydev.gradle.InquiryExtension.Distribution.NON_PLAY

// Keep the plugins and core dependencies from the previous example.
android {
    defaultConfig { minSdk = 26 }
    flavorDimensions += "distribution"
    productFlavors {
        create("play") { dimension = "distribution" }
        create("enterprise") {
            dimension = "distribution"
            minSdk = 30
        }
    }
}

inquiry {
    distribution.put("enterpriseDebug", NON_PLAY)
    distribution.put("enterpriseRelease", NON_PLAY)
}

dependencies {
    add("enterpriseImplementation", "io.github.inquiry-dev:inquiry-ui-operation")
}
```

For optional screenshots, use `inquiry-ui-screenshot` in that flavor. It brings in `inquiry-ui-operation` transitively and bundles ML Kit Text Recognition v2 Chinese, Japanese and Korean models. The build checks each Android application variant's resolved compile and runtime dependencies, including transitive components. Its errors identify conflicting modules and the version, distribution, minimum SDK, or ABI requirement that failed.

The core works at API 26. Both UI libraries can be installed at API 30. Window-scoped screenshots require API 34, where Android can reject a secure target window. Query `UiOperationCapability` and `ScreenshotCapability` independently. For the same-signed synthetic Logistics fixture, `UiScreenshot.install(context, inquiry, toolName)` registers the SDK's consent and checking flow. Its `Installation.capability()` also reports live service and recognizer status. The [offline OCR test](../logistics/README.md#evaluate-offline-ocr-on-android-11-and-newer) exercises the bundled checks on API 30 and up. [Android accessibility screenshot API](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,%20java.util.concurrent.Executor,%20android.accessibilityservice.AccessibilityService.TakeScreenshotCallback))

The screenshot dependency adds an accessibility screenshot capability, bundled native OCR libraries and model assets, and ML Kit's manifest contributions. Recognition runs on the device. ML Kit documents usage and performance metrics separately from recognition. The synthetic demo removes the Internet permission and uses a local scripted model. [ML Kit terms](https://developers.google.com/ml-kit/terms)

If you add the native bridge, target `arm64-v8a` or `x86_64`. When a variant includes both the native bridge and screenshots, set `ndk.abiFilters` on that variant's flavor or build type to one or both supported ABIs. Bundled OCR supplies additional 32-bit libraries, so an unfiltered package can advertise an ABI that lacks the bridge. The packaging filter applies to both APK and app bundle builds. [Native Host Tools](native-host-tools.md)

## Verify the local integration

```sh
python tests/verify-maven-consumer.py /absolute/path/to/new-test-directory
```

Set `ANDROID_HOME` to the SDK directory. The test publishes into the output directory, then builds a separate Android project against that Maven repository. It executes an offline Task using both dependency styles, inspects the APK and exercises validation failures with synthetic AARs. Add `--offline` when the third-party dependencies are cached.

Run the full packaging matrix with JDK 21, Android Platform 37, Build Tools 36.0.0, NDK 25.2.9519653, CMake 3.22.1, and Python 3.11 or newer.

```sh
python -B tests/verify-maven-consumer.py /absolute/path/to/new-test-directory --real-aars --rerun-tasks
```

The matrix publishes all six SDK AARs, the BOM, the Gradle plugin and its marker. It builds four flavors from a standalone consumer that resolves Inquiry from the local Maven directory. The core flavor includes both Model Clients and completes an offline Task at API 26. The native flavor adds the bridge at API 26. The automation flavor adds tree observation at API 30. The full flavor combines the native bridge and screenshot module at API 30. A separate full build with explicit coordinates exercises plugin module mapping. A screenshots-only build also verifies the two 32-bit OCR ABIs without the bridge.

The output directory retains compile and runtime graphs, resolved Maven version diagnostics, APKs and manifests, publication hashes, and every packaged library's ELF load segments and ZIP offsets. The APK checks run `zipalign` for both 4 and 16 KB and check ELF alignment for every packaged library. The 32-bit OCR binaries have 4 KB ELF alignment. The two supported 64-bit bridge ABIs and their bundled OCR binaries must satisfy both page sizes. [Android page-size verification](https://developer.android.com/guide/practices/page-sizes)

### Build-machine paths

The real-AAR matrix fails if a published file records the source tree, a build directory, the Gradle user home or the user profile. To check a publication repository and built APKs directly, run the following. Add `--forbid <directory>` for any other build root.

```sh
python -B tests/published_paths.py /absolute/path/to/inquiry-maven /absolute/path/to/apk-outputs
python -B -m unittest tests/test_published_paths.py
```

The Native AAR's Prefab libraries keep their symbol tables and omit DWARF debug information.

### Device pass

Use the consumer APK and matching Android test APK saved together for each flavor. The local matrix records device installation and runtime as unrun. Complete and record these checks on device:

1. On API 26, install the core and native consumer APKs and their test APKs. On API 30, install the automation and full consumer APKs and their test APKs. Confirm the package manager accepts every pair at the declared minimum. Use `arm64-v8a` and `x86_64` devices or system images for the native and full checks.
2. Repeat the native and full checks on each 64-bit ABI with 4 KB and 16 KB kernels. On the 16 KB image, disable page-size compatibility mode. Record each image's SDK level, ABI and `getconf PAGE_SIZE` result. Check the installed package's primary ABI on multi-ABI devices.
3. Run the instrumentation below with the measured page size and corresponding flavor suffix. The test checks class loading and loads the bridge and/or bundled OCR in the target process. For the 32-bit screenshots-only APK, use a compatible 4 KB image and add `-e bridge false`.

```sh
adb shell am instrument -w -e pageSize 16384 \
  -e class io.github.inquirydev.consumer.PackagingDeviceTest \
  io.github.inquirydev.consumer.full.test/androidx.test.runner.AndroidJUnitRunner
```

For recognition beyond native library loading, run the [offline OCR device test](../logistics/README.md#evaluate-offline-ocr-on-android-11-and-newer) on the same page-size environments. Retain install output, instrumentation results and linker errors for each ABI and page size. [Android device test setup](https://developer.android.com/guide/practices/page-sizes#test)
