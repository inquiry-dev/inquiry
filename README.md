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

Tap **Run question demo** to try a Task that pauses for an answer. Rotate or recreate the screen while the question is visible, then enter a week and tap **Send answer** to finish the same Task.

See [Android Gradle integration](docs/android-gradle.md) to publish and consume Inquiry from a local Maven repository.

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `inquiry.submit(TaskRequest(instruction, modelClientId))` once and save the returned handle's `id` in the screen's saved state. On recreation, call `inquiry.get(id)` from a coroutine. This returns the running Task or a handle for its saved record. An unknown ID returns `null`. Looking up a Task never starts a model call.

- `state.value` gives the latest step, text and result. Collect `state` for updates when intermediate values can be skipped.
- `events` delivers changes from subscription until completion.
- `observe()` starts with a snapshot. Replace the displayed text with the snapshot's text, then append each delta. A finished Task sends a snapshot and its result. Stopping collection leaves the Task running.
- `inquiry.record(id)` reads saved progress, including the request, steps and any terminal result. Use `stepId` to match events to a step within a Task. Each step lists the distinct `toolCallId` values from its tool events.
- `awaitResult()` waits for a live Task or returns an existing result. If `state.value.isInterrupted` is true, the saved Task has no live execution. Observation ends after its snapshot and there is no result to await.

### Answer a User question

Read the current question from `TaskState.pendingQuestion` or the snapshot from `observe()`. The Harness saves the question before sending `TaskEvent.QuestionAsked`. Capture its ID when wiring up the answer button.

Call `task.answer(question.id, text)` with a nonblank reply. The first valid reply returns `Applied`, is saved as a direct `UserAnswer`, and lets the Task continue. A stale ID, an expired question, a cancelled Task or an interrupted record returns `NoLongerPending`. A `QuestionAnswered` event shares the original tool call ID. The question and answer are also retained in the saved step.

Each question has five minutes by default. Set `TaskRequest.questionTimeoutMillis` to change that duration. A Task whose question expires ends with `Failed(QuestionExpired)`. Call `inquiry.cancel(task.id)` to cancel a live Task.

## Keep records across launches

Pass a dedicated app-private directory to `Inquiry` to keep records across launches. Omitting it keeps records in memory for the lifetime of the instance. The sample uses the following setup in its Application.

```kotlin
val inquiry = Inquiry(
    modelClients = mapOf("scripted" to ::ScriptedModelClient),
    recordDirectory = noBackupFilesDir.resolve("tasks"),
)
```

The SDK writes the instruction, Model Client ID, generated text, questions, answers and result data to this directory as plain JSON. Keep credentials in the Model Client and out of Task content. The records exclude factories, callbacks, Activities and exception details. If the Harness cannot save execution progress, the Task ends with `RecordUnavailable`. The last successful record, if any, remains on disk.
