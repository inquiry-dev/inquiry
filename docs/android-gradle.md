# Android Gradle integration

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

If you add the [native bridge](native-host-tools.md), target `arm64-v8a` or `x86_64`. Kotlin-only apps can use the core by itself.

## Verify the local integration

```sh
python tests/verify-maven-consumer.py /absolute/path/to/new-test-directory
```

Set `ANDROID_HOME` to the SDK directory. The test publishes into the output directory, then builds a separate Android project against that Maven repository. It executes an offline Task using both dependency styles, inspects the APK and exercises validation failures with synthetic AARs. Add `--offline` when the third-party dependencies are cached.
