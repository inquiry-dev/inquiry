# Native Host Tools

`io.github.inquiry-dev:inquiry-native` is an optional Android AAR for API 26 and up. It supplies `inquiry.h` and `libinquiry.so` through Prefab for `arm64-v8a` and `x86_64`. The bridge uses the same Inquiry instance, Host Tool definitions, Task budgets and Approval flow as Kotlin tools. A native crash terminates the Host App process.

## Connect a Host App

Follow the [Android Gradle integration](android-gradle.md) to set up the plugin and version. Add the native AAR to the variant that uses it, and enable Prefab.

```kotlin
android {
    buildFeatures { prefab = true }
    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
}

dependencies {
    // Use the Inquiry BOM, or append your SDK version to the dependency.
    implementation("io.github.inquiry-dev:inquiry-native")
}
```

In the Host App's CMake build, load the package and link your JNI library to the exported target.

```cmake
find_package(inquiry REQUIRED CONFIG)
add_library(host_tools SHARED tools.c)
target_link_libraries(host_tools PRIVATE inquiry::inquiry)
```

Use `#include <inquiry.h>` from C or C++. In Kotlin, construct `NativeHostTools(inquiry.tools)` before loading and invoking your registration library. Pass the adapter to your JNI entry point, then call `inquiry_tool_register(env, adapter, &definition)` with the supplied `JNIEnv*` and object. Registration copies the descriptor and its strings. Keep callbacks and their `user_data` valid until you have removed the tool and all callbacks and worker work have finished. Both `inquiry_tool_remove` and Kotlin `inquiry.tools.remove` update the same registry.

## Run and complete a call

- Describe parameters with an object JSON Schema. The tool receives a UTF-8 JSON object. Validate its contents before using them. The [C consumer](../tests/native-consumer/src/main/cpp/echo.c) registers an echo tool with a fixed Approval message and checks its input.
- For a dynamic Approval message, inspect the arguments and call the message sink during the Approval callback. The bridge copies the first message written. An absent or blank message prevents execution. Use `INQUIRY_APPROVAL_ONCE`, `INQUIRY_APPROVAL_TASK` or `INQUIRY_APPROVAL_ALWAYS` to cap the choices. Use the ordinary Task Approval UI or `TaskHandle.respond` to apply the user's decision. The [C++ consumer](../tests/native-consumer/src/main/cpp/consumer.cpp) generates a message from the arguments and returns the result from a native worker.
- Copy any arguments needed after the tool callback returns. Hand off long work to a worker and return promptly. Call `inquiry_tool_complete` with JSON or `NULL` for completion without a value. Use `inquiry_tool_fail` with a reason safe to show the model. A nonzero return means the report won the active call. Cancellation, timeout and an earlier report make later reports return zero. Poll `inquiry_call_is_cancelled` to stop work when the call is inactive. The handle is a process-local value and can be copied between threads.
- Keep C++ exceptions inside your native code. Native worker callbacks and JNI operations run in the Host App process.

## Read and write Conversation files

- `inquiry_file_import_fd` copies from the caller's current descriptor offset to EOF. Keep the source open throughout the call. The SDK assigns a File ID only after copying succeeds, and the caller still owns the source descriptor. Use a `char id[INQUIRY_FILE_ID_CAPACITY]` buffer. The imported file is attached to the Task when the tool reports success and is released if the call fails or is cancelled.
- `inquiry_file_open_read` opens a new read-only descriptor at the beginning of the file. Close that descriptor after reading. The API guarantees sequential reading. A Host Tool can use the same ID with Kotlin's `ConversationFiles.openRead`.
- `inquiry_call_pick_file` queues one single-file selection for the active call. Pass a MIME type such as `application/pdf`, a callback, caller data, and an optional release function. The SDK uses the same foreground, picker app selection, Target App Grant, and screen takeover flow as `pick_content`. A background request waits with a return notification when the app can post one. Selection grants access to the chosen file within the Conversation. Sharing still requires separate approval.
- The picker callback runs on a worker. On `INQUIRY_PICK_FILE_COMPLETED`, read the File ID with `inquiry_file_open_read` and copy the ID if it must outlive the callback. Each selection gets a fresh ID. On `INQUIRY_PICK_FILE_CANCELLED` or `INQUIRY_PICK_FILE_FAILED`, the ID is null and the tool can continue or report a result. If the call ends while waiting, the SDK discards late results. If queuing succeeds, the SDK runs the optional release function once, after the callback or discard. If queuing fails, the caller frees its data.
- `inquiry_file_release` invalidates the File ID for later opens in that Conversation. Already-open read descriptors remain caller-owned. These operations can block, so call them on a worker thread before reporting the tool result.

## Create the demo weekly PDF

Install the API 26+ Native Host App with `./gradlew :host-app:installNativeDebug`. Tap **Summarize this week's meeting notes**, then **Create weekly PDF** when the summary is ready. The Host App starts its foreground service while visible. You can switch apps while the C++ tool writes the document. Return to Inquiry to see the completed Task and File ID. The PDF belongs to the summary's Conversation and is available to a later Task. PDF creation needs no receiver app.

The demo writes the summary in a standard PDF font with Western European character support. The Kotlin-only Core Host App is available with `./gradlew :host-app:installCoreDebug`.

For the Native Host App's JVM scenarios, use `host-app/native-pdf/src/main/cpp` as the desktop CMake source and run `./gradlew :host-app:testNativeDebugUnitTest` with `fixtureNativeLibraryPath` set to the resulting demo and bridge library directories. These scenarios use real desktop JNI and Robolectric's Activity and service lifecycle.

## Request the current Activity

Call `inquiry_call_with_host_ui` with a short callback. The bridge schedules it and returns whether the request was accepted. The same [Host UI flow](background-review.md) saves and emits `HostUiRequested` while no eligible Activity is attached. The service can use it to post a return notification. Attach the eligible Activity in `onResume` and detach in `onPause`. When the Activity is available, the callback receives its JNI local reference and the main thread's `JNIEnv*`. Use both only during the callback. JNI global references require explicit ownership and release by the Host App. A global reference does not keep an Activity eligible after it pauses.

Return from the callback promptly. Schedule any long-running work separately, then report the tool result. If you pass an optional `release` callback, the bridge calls it once for an accepted UI request after the UI callback returns or if the request is discarded. It can run on any thread, including before the scheduling call returns if the request is cancelled concurrently. If scheduling returns zero, the caller retains ownership of the request data.

## Build and exercise the consumer

Install NDK 25.2.9519653 and CMake 3.22.1 alongside the SDK. Run the following from the repository root. `:inquiry` is the Gradle project name that gives Prefab the `inquiry` package name.

```sh
./gradlew :inquiry:assembleRelease :inquiry-core:assembleRelease
./gradlew -p tests/native-consumer assembleDebug \
  -PnativeAar="$PWD/inquiry-native/build/outputs/aar/inquiry-release.aar" \
  -PcoreAar="$PWD/inquiry-core/build/outputs/aar/inquiry-core-release.aar"
```

The standalone fixture uses the built AARs and links C and C++ into both supported Android ABIs. For its [Robolectric scenarios](../tests/native-consumer/src/test/kotlin/io/github/inquirydev/nativefixture/NativeToolsTest.kt), build the same fixture sources with a desktop C/C++ toolchain, CMake and JNI headers from `JAVA_HOME`.

```sh
cmake -S tests/native-consumer/src/main/cpp -B /absolute/path/to/desktop
cmake --build /absolute/path/to/desktop
./gradlew -p tests/native-consumer testDebugUnitTest \
  -PnativeAar="$PWD/inquiry-native/build/outputs/aar/inquiry-release.aar" \
  -PcoreAar="$PWD/inquiry-core/build/outputs/aar/inquiry-core-release.aar" \
  -PfixtureNativeLibraryPath=/absolute/path/to/desktop:/absolute/path/to/desktop/inquiry
```

On Windows use `gradlew.bat`, the generator's binary directories such as `desktop/Release` and `desktop/inquiry/Release`, and `;` between directories in `fixtureNativeLibraryPath`. Add those two binary directories to `PATH` for DLL dependencies. When `INQUIRY_BUILD_DIR` is set, use AAR paths under that output directory.

The scenarios exercise the shared registry, Approval, worker reports, cancellation and Activity callback lifetime in a JVM with real desktop JNI. The [picker consumer](../tests/native-consumer/src/main/cpp/picker.cpp) also reads and closes the selected file's descriptor in its native callback. Android artifact builds exercise Prefab and native linking. Notification return and Android JNI behavior on a physical device require a device run.
