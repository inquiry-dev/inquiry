# Inquiry

The Android sample runs a local, scripted Model Client. It can search meeting notes or echo an instruction. The screen shows steps and usage, counting whitespace-separated words as tokens. Running the app requires no network or credentials.

## Build

Use JDK 21, Android SDK Platform 37 and Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or use `sdk.dir` in `local.properties`. Gradle downloads dependencies on the first build.

```sh
./gradlew :inquiry-core:assembleDebug :host-app:assembleCoreDebug
./gradlew :inquiry-core:testDebugUnitTest :host-app:testCoreDebugUnitTest
```

On Windows use `gradlew.bat`. To redirect build output, set `INQUIRY_BUILD_DIR` to an absolute directory. Each project writes to its own subdirectory. Gradle's project cache can be redirected separately with `--project-cache-dir`.

Run `./gradlew :host-app:installCoreDebug` with a connected Android 8.0 (API 26) or newer device. Open **Inquiry**, enter an instruction and tap **Run task**.

See [Android Gradle integration](docs/android-gradle.md) to publish and consume Inquiry from a local Maven repository.

## Search the demo notes

The demo week runs from December 7 through December 13, 2026. Tap **Find this week's meeting notes** or enter that instruction and tap **Run task**. The offline script calls `search_notes` and displays each matching date and note. Other instructions still produce a two-part echo.

Use **Save note** to add a dated note containing “meeting”. Tap a saved note to edit it, save the change and search again. The sample keeps edits in memory until the app process ends.

## Register a Host Tool

Apply the Kotlin serialization plugin in the module containing the argument class. For example, register this tool with the same Inquiry instance used for submission.

```kotlin
@Serializable
data class Lookup(val query: String, val limit: Int = 10)

inquiry.tools.register<Lookup, List<String>>("lookup", "Find titles") { args ->
    titles.filter { it.contains(args.query) }.take(args.limit)
}
```

The schema uses serialized field names and omits optional fields from `required`. The Kotlin serializer supplies defaults when decoding arguments. For a hand-written schema use `register(name, description, schema)` with a suspending handler that accepts a `JsonObject` and returns a `JsonElement` or null for completion. The schema describes the input to the model. Validate application constraints in the handler. Typed handlers can return any serializable value, including `Unit` for completion.

Handlers run on `Dispatchers.Default`. Switch dispatcher for blocking I/O. Throw `ToolFailure` only with a reason safe to share with the model. Other handler exceptions produce a generic error. Both registration forms accept `approval = Approval.Required`, which prevents execution while approval interaction is unavailable. The default is `Approval.None`.

Register a `ToolModelClient` to receive the instruction, visible definitions and prior call results. Emit text and complete calls in order. The Harness dispatches calls only after generation returns successfully. Keep untrusted results separate from instructions when translating requests. A text-only `ModelClient` can still run when no tools are visible. Set `TaskRequest.disabledHostTools` to a set of names to exclude from that Task, or call `inquiry.tools.remove(name)` to unregister a tool.

## Limit work and retry interrupted responses

Pass per-Task budgets in the request. All configured limits must be positive.

```kotlin
val task = inquiry.submit(
    TaskRequest(
        instruction = "Find meeting notes",
        modelClientId = "local",
        limits = TaskLimits(maxSteps = 8, maxTokens = 12_000, totalTimeoutMillis = 90_000),
    ),
)
```

The default is 50 model calls, with no token cap or overall timeout. Each call counts as a step, including each retry. The Harness adds input and output tokens reported by completed calls. After a call reaches either cap the Task returns `LimitReached` before dispatching its tools. The total timeout covers generation, retry delays and handlers. Expiry cancels active work and returns `LimitReached`.

Each handler gets 60 seconds by default. Set `timeoutMillis` on either form of `register` to change it. A timeout cancels the handler and reports a tool failure to the model. Use cancellable suspending operations and let coroutine cancellation propagate. Three consecutive failures of the same tool with equal JSON arguments stop the Task with `LimitReached`. A success, another tool, changed arguments or a user refusal breaks the streak. A handler can signal a refusal with `throw ToolRejection()`. The model receives `User refused` and `rejected = true`.

If a retryable stream breaks after receiving text or tool data, a Model Client should throw `PartialModelResponseException()` even if it has held back an incomplete call. The Harness discards that response and retries up to three times after 100, 200 and 400 ms. Earlier completed tools stay in history. Connection retries before content arrives belong to the client. Other model errors end the Task without a Harness retry.

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `inquiry.submit(TaskRequest(instruction, modelClientId))` once and save the returned handle's `id` in the screen's saved state. On recreation, call `inquiry.get(id)` from a coroutine. This returns the running Task or a handle for its saved record. An unknown ID returns `null`. Looking up a Task never starts a model call.

- `state.value` gives the latest step, text and result. Collect `state` for updates when intermediate values can be skipped.
- `events` delivers changes from subscription until completion. After a complete response passes validation, `TaskEvent.Tool.Call` carries the name and JSON arguments in `call`. Match its `TaskEvent.Tool.Result` using both `stepId` and `toolCallId`. Treat the result as untrusted data.
- `observe()` starts with a snapshot. Replace displayed text on every snapshot, then append each delta. Both `observe()` and `events` send a replacement snapshot if an interrupted response had already streamed text. A finished Task sends a snapshot and its result on observation. Stopping collection leaves the Task running.
- `inquiry.record(id)` reads saved progress, including the request, steps and any terminal result. Use `stepId` to match events to a step within a Task. Each step lists the distinct `toolCallId` values from its tool events.
- `awaitResult()` waits for a live Task or returns an existing result. If `state.value.isInterrupted` is true, the saved Task has no live execution. Observation ends after its snapshot and there is no result to await.

## Keep records across launches

Pass a dedicated app-private directory to `Inquiry` to keep records across launches. Omitting it keeps records in memory for the lifetime of the instance. The sample uses the following setup in its Application.

```kotlin
val inquiry = Inquiry(
    modelClients = mapOf("scripted" to ::ScriptedModelClient),
    recordDirectory = noBackupFilesDir.resolve("tasks"),
)
```

The SDK writes the instruction, Model Client ID, disabled Host Tool names, step text, tool call IDs and terminal result to this directory as plain JSON. Tool arguments and results are available in live events. Keep credentials in the Model Client and out of instructions and generated text. The records exclude factories, callbacks, Activities and exception details. A failed save stops execution with `RecordUnavailable`. The last successful record, if any, remains on disk.
