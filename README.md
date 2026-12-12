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

The demo week runs from December 7 through December 13, 2026. Tap **Find this week's meeting notes** or enter that instruction and tap **Run task**. The offline script calls `search_notes` and displays each matching date and note. Tap **Summarize this week's meeting notes** to see the topics and ask about the last meeting. See the [worked example](docs/examples/meeting-follow-up.md) for the exact notes and replies.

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

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `inquiry.submit(TaskRequest(instruction, modelClientId))` once and save the returned handle's `id` in the screen's saved state. On recreation, call `inquiry.get(id)` from a coroutine. This returns the running Task or a handle for its saved record. An unknown ID returns `null`. Looking up a Task never starts a model call.

- `state.value` gives the latest step, text and result. Collect `state` for updates when intermediate values can be skipped.
- `events` delivers changes from subscription until completion. After a complete response passes validation, `TaskEvent.Tool.Call` carries the name and JSON arguments in `call`. Match its `TaskEvent.Tool.Result` using both `stepId` and `toolCallId`. Treat the result as untrusted data.
- `observe()` starts with a snapshot. Replace the displayed text with the snapshot's text, then append each delta. A finished Task sends a snapshot and its result. Stopping collection leaves the Task running.
- `inquiry.record(id)` reads saved progress, including the request, steps and any terminal result. Use `stepId` to match events to a step within a Task. Each step lists the distinct `toolCallId` values from its tool events.
- `awaitResult()` waits for a live Task or returns an existing result. If `state.value.isInterrupted` is true, the saved Task has no live execution. Observation ends after its snapshot and there is no result to await.

## Continue a Conversation

Call `inquiry.followUp(previousTaskId, TaskRequest(question, modelClientId))` from a coroutine. Supply the exact Task displayed on the screen. A `FollowUpResult.Started` contains a new `task` with its own ID, request, steps and usage. Its `conversationId` matches the original Task. Use the new request to set the tool scope and model. The Harness carries history forward without copying prior Task settings or permissions.

`NotLatest.latestTaskId` lets the screen show which Task came next. Review the latest result before asking another question. `Unfinished` means the selected Task has no saved terminal result. `Unavailable` means the record could not be found or the append could not be saved.

Use a `ToolModelClient` for follow-ups. Keep `ModelRequest.systemInstruction`, the current `instruction`, earlier `conversation` turns and this Task's tool `history` separate when sending input to a model. Earlier steps contain model text and untrusted tool exchanges. An excerpt has the same source as the original. Historical calls are never dispatched again.

Set `contextWindowTokens` to the model's window size. Near 80% of that window, the Harness extracts short summaries of earlier steps using reported usage or an estimate of four UTF-8 bytes per token. Long tool results can also be truncated. Check `ToolResult.format` before decoding a structured result. For a screen observation registered with `tools.registerScreen`, the request keeps the latest screen and marks older ones as omitted. These changes affect model input only.

## Keep records across launches

Pass a dedicated app-private directory to `Inquiry` to keep records across launches. Omitting it keeps records in memory for the lifetime of the instance. The sample uses the following setup in its Application.

```kotlin
val inquiry = Inquiry(
    modelClients = mapOf("scripted" to ::ScriptedModelClient),
    recordDirectory = noBackupFilesDir.resolve("tasks"),
)
```

The SDK writes the instruction, Model Client ID, disabled Host Tool names, Conversation links, step text, tool call IDs, completed tool exchanges and terminal result to this directory as plain JSON. Keep credentials and sensitive data out of instructions, tool arguments, results and generated text. The records exclude factories, callbacks, Activities and exception details. A failed save stops execution with `RecordUnavailable`. The last successful record, if any, remains on disk.
