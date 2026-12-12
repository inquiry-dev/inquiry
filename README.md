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

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `Inquiry.submit(TaskRequest(instruction, modelClientId))` to get a handle. Keep the handle to observe the Task or suspend with `awaitResult()`. The demo runs in memory.

- `events` delivers changes from subscription until completion.
- `observe()` also supplies the current step and accumulated text first. Use it when the Task may already have started.
- `awaitResult()` returns the same result on subsequent calls. A missing client or an exception in the factory or client produces `TaskResult.Failed`.
