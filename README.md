# Inquiry

The Android sample runs a local, scripted Model Client. It echoes an instruction in two parts and shows the step and token counts. The script counts whitespace-separated words as tokens. Running the app requires no network or credentials.

## Build

Use JDK 21, Android SDK Platform 37 and Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or use `sdk.dir` in `local.properties`. Gradle downloads dependencies on the first build.

```sh
./gradlew :inquiry-core:assembleDebug :host-app:assembleCoreDebug
./gradlew :inquiry-core:testDebugUnitTest :host-app:testCoreDebugUnitTest
```

On Windows use `gradlew.bat`. To redirect build output, set `INQUIRY_BUILD_DIR` to an absolute directory. Each project writes to its own subdirectory. Gradle's project cache can be redirected separately with `--project-cache-dir`.

Run `./gradlew :host-app:installCoreDebug` with a connected Android 8.0 (API 26) or newer device. Open **Inquiry**, enter an instruction and tap **Run task**.

See [Android Gradle integration](docs/android-gradle.md) to publish and consume Inquiry from a local Maven repository.

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `Inquiry.submit(TaskRequest(instruction, modelClientId))` to get a handle. Keep the handle to observe the Task or suspend with `awaitResult()`. The demo runs in memory.

- `events` delivers changes from subscription until completion.
- `observe()` also supplies the current step and accumulated text first. Use it when the Task may already have started.
- `awaitResult()` returns the same result on subsequent calls. A missing client or an exception in the factory or client produces `TaskResult.Failed`.
