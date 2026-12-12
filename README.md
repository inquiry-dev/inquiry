# Inquiry

The Android sample runs local, scripted Model Clients. They can search meeting notes, propose a note edit, ask a question or echo an instruction. The screen shows steps and usage, counting whitespace-separated words as tokens. Running the app requires no network or credentials.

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

Handlers run on `Dispatchers.Default`. Switch dispatcher for blocking I/O. Throw `ToolFailure` only with a reason safe to share with the model. Other handler exceptions produce a generic error. Both registration forms default to `Approval.None`.

Register a `ToolModelClient` to receive the instruction, visible definitions and prior call results. Emit text and complete calls in order. The Harness dispatches calls only after generation returns successfully. Keep untrusted results separate from instructions when translating requests. A text-only `ModelClient` can still run when no tools are visible. Set `TaskRequest.disabledHostTools` to a set of names to exclude from that Task, or call `inquiry.tools.remove(name)` to unregister a tool.

## Approve a Host Tool

Tap **Edit the December 10 note** in the sample. Check the current text and the proposed change before allowing or rejecting it. The script toggles the pickup time. **Forget saved note approval** removes a remembered Always choice.

[View the SDK dialog](docs/examples/host-tool-approval.png). This is a Robolectric native rendering of the running sample's dialog content at 336 dp on API 26. To reproduce it, set `INQUIRY_APPROVAL_PREVIEW` to an absolute PNG path in an existing writable directory and run `./gradlew :host-app:testCoreDebugUnitTest --tests '*ApprovalDialogTest' --rerun-tasks`. The test draws the live Android view after Activity recreation. The image excludes the surrounding Activity and system decorations.

Use `Approval.Required` to show the tool description, or supply a fixed message such as `Approval.Required("Replace the draft")`. To describe the specific change, generate a message from the JSON arguments. The same option works with typed registration.

```kotlin
inquiry.tools.register<EditNote, Unit>(
    "edit_note",
    "Replace the text of one note",
    approval = Approval.Required(ApprovalScope.Task) { args ->
        val edit = Json.decodeFromJsonElement<EditNote>(args)
        "Replace ${edit.original.text} with ${edit.replacement}?"
    },
) { edit -> notes.replaceIfUnchanged(edit) }
```

Describe the actual consequence and recheck mutable data in the handler. Use stable, distinct names for different actions. Changing the description, schema or fixed message invalidates a remembered choice. Use a new name when changing a handler's meaning or the behavior of a message generator.

Launch `task.showApprovals(activity)` on the main thread in a screen coroutine scope, then cancel that scope when the screen is destroyed. Reattach to the Task and collect again on recreation. The SDK dialog shows only the permitted durations. **Just once** is selected initially.

For a custom screen, observe `task.state` or start with the `pendingApproval` in the `observe()` snapshot. Follow `ApprovalRequested`, `ApprovalResolved` and `Finished` events. Display the tool name, message and choices up to `request.maximum`. Capture the displayed request's ID in each button callback.

```kotlin
task.respond(request.id, ApprovalDecision.Allow()) // Once
// Or, for the Reject button
task.respond(request.id, ApprovalDecision.Reject)
```

Each button submits one decision. The first valid reply returns `AnswerResult.Applied`. Stale, duplicate, expired and cancelled replies return `NoLongerPending`. An over-limit scope throws `IllegalArgumentException` and leaves the request pending. A question uses `answer` and cannot authorize a tool.

- `Once` is the default maximum and covers only this call.
- `Task` permits later calls to this tool with any arguments until the live Task ends.
- `Always` also covers future Tasks. Supply a private record directory to persist it across launches. Without a directory it lasts for the Inquiry instance.
- Use `inquiry.authorizations.list()` and `inquiry.authorizations.revoke(grant.id)` to manage remembered choices. Revocation takes effect on the next call.

Approval waits have no default deadline. Set a positive `TaskRequest.approvalTimeoutMillis` to limit each wait. Expiry and refusal both skip execution and return the same rejected result to the model. Repeating the same tool and arguments during that Task returns the rejection again without another prompt.

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `inquiry.submit(TaskRequest(instruction, modelClientId))` once and save the returned handle's `id` in the screen's saved state. On recreation, call `inquiry.get(id)` from a coroutine. This returns the running Task or a handle for its saved record. An unknown ID returns `null`. Looking up a Task never starts a model call.

- `state.value` gives the latest step, text and result. Collect `state` for updates when intermediate values can be skipped.
- `events` delivers changes from subscription until completion. After a complete response passes validation, `TaskEvent.Tool.Call` carries the name and JSON arguments in `call`. Match its `TaskEvent.Tool.Result` using both `stepId` and `toolCallId`. Treat the result as untrusted data.
- `observe()` starts with a snapshot. Replace the displayed text with the snapshot's text, then append each delta. A finished Task sends a snapshot and its result. Stopping collection leaves the Task running.
- `inquiry.record(id)` reads saved progress, including the request, steps and any terminal result. Use `stepId` to match events to a step within a Task. Each step lists the distinct `toolCallId` values from its tool events.
- `awaitResult()` waits for a live Task or returns an existing result. If `state.value.isInterrupted` is true, the saved Task has no live execution. Observation ends after its snapshot and there is no result to await.

### Answer a User question

Every `ToolModelClient` receives the built-in `ask_user` tool alongside visible Host Tools. Its name is reserved. Pass one nonblank string as the prompt, for example `ToolCall("week-1", "ask_user", """{"prompt":"Which week?"}""")`. The Harness waits for a complete model response, then runs the calls in order. Later calls and the next model step wait for the answer.

Read the current question from `TaskState.pendingQuestion` or the snapshot from `observe()`. The Harness saves the wait before sending `TaskEvent.Tool.Call` and `TaskEvent.QuestionAsked`. Capture the independent question ID when wiring up the answer button. Use the step and tool call IDs together to correlate events.

Call `task.answer(question.id, text)` with a nonblank reply. The first valid reply returns `Applied`, is saved as a direct `UserAnswer`, and lets the Task continue. A stale ID, an expired question, a cancelled Task or an interrupted record returns `NoLongerPending`. A `QuestionAnswered` event shares the original tool call ID. The question and answer are also retained in the saved step.

On the next model step, read `ToolExchange.userAnswer` in `ModelRequest.history`. Keep that direct User reply separate from untrusted Host Tool output. The question's `ToolResult` is an empty acknowledgment. An answer never grants Approval or authorizes an action.

Questions wait indefinitely by default (`Long.MAX_VALUE` in `questionTimeoutMillis` and `expiresAtEpochMillis`). To set a per-question deadline, pass a positive duration such as `TaskRequest("Prepare notes", "local", questionTimeoutMillis = 60_000)`. Expiry ends the Task with `Failed(QuestionExpired)`. Call `inquiry.cancel(task.id)` to cancel a live Task. Both outcomes discard remaining calls.

## Inspect and cancel Tasks

Use one application-scoped `Inquiry`. All instances in the Host App process take turns in submission order. A Task waiting for a User answer keeps its turn. Other Tasks stay queued until it finishes, expires or is cancelled.

From a coroutine, call `inquiry.queue()` for queued records in order, or `inquiry.unfinished()` to include running and interrupted Tasks. Check `isQueued` on a record or a handle's current state. Each instance sees its own store. Instances using the same directory can inspect and cancel each other's Tasks. Use the submitting instance to reattach to a live handle and answer a question. After a process restart, reading saved work or submitting a new Task never restarts that work.

Call `inquiry.cancel(id)` to cancel one Task. A queued Task skips its turn. A running Task receives coroutine cancellation and the next waits for it to stop. The call returns `true` when it wins cancellation. A repeated cancellation, an unknown ID or a Task that already finished returns `false`. Await the live handle's result to see `TaskResult.Cancelled` or the result that finished first. For an interrupted Task, read the updated record by ID. A cancelled record keeps the question in its step history and clears `pendingQuestion`.

## Keep records across launches

Pass a dedicated app-private directory to `Inquiry` to keep records across launches. Omitting it keeps records in memory for the lifetime of the instance. The sample uses the following setup in its Application.

```kotlin
val inquiry = Inquiry(
    modelClients = mapOf("scripted" to ::ScriptedModelClient),
    recordDirectory = noBackupFilesDir.resolve("tasks"),
)
```

The SDK writes the instruction, Model Client ID, disabled Host Tool names, step text, tool call IDs, questions, answers, pending approval messages, remembered Always choices and terminal result to this directory as plain JSON. Tool arguments and results are available in live events. Keep credentials in the Model Client and out of Task content. The records exclude factories, callbacks, Activities and exception details. A failed save stops execution with `RecordUnavailable`. The last successful record, if any, remains on disk.
