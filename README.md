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

Tap **Start background review** to try a [foreground service with question and screen waits](docs/background-review.md). Switch apps while the script searches the demo week. Return through the notification to name the summary and preview it. Tap **Try offline recovery** below the notes to exercise a simulated connection loss.

Tap **Start process recovery demo** to try an interrupted tool with a visible counter. Follow the [Android process recovery procedure](docs/process-recovery.md) to inspect the saved Task and resume it explicitly.

Open **Task Inspector** in the demo Host to see what a Task is waiting for, review its Trace, or take the next action. [Task Inspector walkthrough](docs/examples/task-inspector.md)

See [Open content in another app](docs/open-url.md) for the Android SDK's handoff tools and approval flow.
See [Kotlin App Integrations](docs/app-integrations.md) to register a named action and try the core sample's order lookup.
See [the synthetic Logistics demo](logistics/README.md#try-the-checked-screenshot-demo) to compare the non-Play tree reader and optional screenshot variant.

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

Handlers run on `Dispatchers.Default`. Switch dispatcher for blocking I/O. Throw `ToolFailure` only with a reason safe to share with the model. Other handler exceptions produce a generic error. Both registration forms default to `Approval.None`.

Register a `ToolModelClient` to receive the instruction, visible definitions and prior call results. Emit text and complete calls in order. The Harness dispatches calls only after generation returns successfully. Keep untrusted results separate from instructions when translating requests. A text-only `ModelClient` can run when there are no visible tools, external data or prior turns. Set `TaskRequest.disabledHostTools` to a set of names to exclude from that Task, or call `inquiry.tools.remove(name)` to unregister a tool.

For C and C++ tools, add the optional [native bridge](docs/native-host-tools.md) and register them in the same `inquiry.tools` registry.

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

## Wait for a connection

Use the Android `Inquiry(context, modelClients, recordDirectory)` constructor to monitor the default network. Both cloud adapters opt into this behavior for remote endpoints. Custom clients can implement `NetworkModelClient`. Loopback endpoints and ordinary `ModelClient` implementations still work offline. A Host can also supply a connectivity `Flow<Boolean>` starting with the current availability.

A live network wait is visible as `pendingNetworkWait` in the Task state, record and observation snapshot. Observers receive `NetworkWaiting` and `NetworkRestored`. A disconnected model attempt does not dispatch any tools from its incomplete response. The Task's total deadline and cancellation still apply while waiting.

`TaskLimits.networkWaitTimeoutMillis` defaults to 600,000. On expiry, the saved Task reports `TaskPauseReason.NetworkTimeout` and emits `Paused`. The Task gives up its place. Call `inquiry.resume(id)` explicitly to enqueue the same Task ahead of waiting work. An active Task continues uninterrupted. The resumed Task retains saved tool results and its remaining execution budget. Reading the record or restoring connectivity after expiry leaves it paused. A live handle can still deliver its final result after resume or cancellation.

A Sensitive Screen handoff waits for the User without a deadline by default. To limit that wait, set `TaskLimits.sensitiveHandoffTimeoutMillis` to a positive duration. Expiry ends the Task with `Failed(SensitiveHandoffExpired)` without reading the screen or repeating an action. The handoff deadline and the remaining `totalTimeoutMillis` both survive process restart, and cancellation still applies.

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

Approval waits have no default deadline. Waiting counts toward the total Task deadline. The tool timeout starts when the handler runs. Set a positive `TaskRequest.approvalTimeoutMillis` to limit each wait. Expiry and refusal both skip execution and return the same rejected result to the model. Repeating the same tool and arguments during that Task returns the rejection again without another prompt.

## Follow a Task

The Host App registers its factory in `HostApplication.onCreate`. Call `inquiry.submit(TaskRequest(instruction, modelClientId))` once and save the returned handle's `id` in the screen's saved state. On recreation, call `inquiry.get(id)` from a coroutine. This returns the running Task or a handle for its saved record. An unknown ID returns `null`. Looking up a Task never starts a model call.

- `state.value` gives the latest step, text and result. Collect `state` for updates when intermediate values can be skipped.
- `events` delivers changes from subscription until completion. After a complete response passes validation, `TaskEvent.Tool.Call` carries the name and JSON arguments in `call`. Match its `TaskEvent.Tool.Result` using both `stepId` and `toolCallId`. Treat the result as untrusted data.
- `observe()` starts with a snapshot. Replace displayed text on every snapshot, then append each delta. Both `observe()` and `events` send a replacement snapshot if an interrupted response had already streamed text. A finished Task sends a snapshot and its result on observation. Stopping collection leaves the Task running.
- `inquiry.record(id)` reads saved progress, including the request, steps and any terminal result. Use `stepId` to match events to a step within a Task. Each step lists the distinct `toolCallId` values from its tool events.
- `awaitResult()` waits for a live Task or returns an existing result. If `state.value.isInterrupted` is true, the saved Task has no live execution. Observation ends after its snapshot and there is no result to await.

### Answer a User question

Every `ToolModelClient` receives the built-in `ask_user` tool alongside visible Host Tools. Its name is reserved. Pass one nonblank string as the prompt, for example `ToolCall("week-1", "ask_user", """{"prompt":"Which week?"}""")`. The Harness waits for a complete model response, then runs the calls in order. Later calls and the next model step wait for the answer.

Read the current question from `TaskState.pendingQuestion` or the snapshot from `observe()`. The Harness saves the wait before sending `TaskEvent.Tool.Call` and `TaskEvent.QuestionAsked`. Capture the independent question ID when wiring up the answer button. Use the step and tool call IDs together to correlate events.

Call `task.answer(question.id, text)` with a nonblank reply. The first valid reply returns `Applied`, is saved as a direct `UserAnswer`, and lets the Task continue. A stale ID, an expired question, a cancelled Task or an interrupted record returns `NoLongerPending`. A `QuestionAnswered` event shares the original tool call ID. The question and answer are also retained in the saved step.

On the next model step, read `ToolExchange.userAnswer` in `ModelRequest.history`. Keep that direct User reply separate from untrusted Host Tool output. The question's `ToolResult` is an empty acknowledgment. An answer never grants Approval or authorizes an action.

Questions wait indefinitely by default (`Long.MAX_VALUE` in `questionTimeoutMillis` and `expiresAtEpochMillis`). To set a per-question deadline, pass a positive duration such as `TaskRequest("Prepare notes", "local", questionTimeoutMillis = 60_000)`. Expiry ends the Task with `Failed(QuestionExpired)`. Call `inquiry.cancel(task.id)` to cancel a live Task. Both outcomes discard remaining calls.

## Inspect and cancel Tasks

Use one application-scoped `Inquiry`. All instances in the Host App process take turns in submission order. A Task waiting for a User answer or Host Tool Approval keeps its turn. Other Tasks stay queued until it finishes, expires or is cancelled.

From a coroutine, call `inquiry.queue()` for queued records in order, or `inquiry.unfinished()` to include running and interrupted Tasks. Check `isQueued` on a record or a handle's current state. Each instance sees its own store. Instances using the same directory can inspect and cancel each other's Tasks. Use the submitting instance to reattach to a live handle and answer a question. After a process restart, reading saved work or submitting a new Task never restarts that work.

Use `inquiry.awaitingResume()` to find saved Tasks with no live execution. After the user reviews the history and chooses to continue, call `inquiry.resume(id)` and observe the returned handle. See [process recovery](docs/process-recovery.md) for how interruption and pending replies appear.

Call `inquiry.cancel(id)` to cancel one Task. A queued Task skips its turn. A running Task receives coroutine cancellation and the next waits for it to stop. The call returns `true` when it wins cancellation. A repeated cancellation, an unknown ID or a Task that already finished returns `false`. Await the live handle's result to see `TaskResult.Cancelled` or the result that finished first. For an interrupted Task, read the updated record by ID. A cancelled record keeps the question in its step history and clears `pendingQuestion`.

## Continue a Conversation

Call `inquiry.followUp(previousTaskId, TaskRequest(question, modelClientId))` from a coroutine. Supply the exact Task displayed on the screen. A `FollowUpResult.Started` contains a new `task` with its own ID, request, steps and usage. Its `conversationId` matches the original Task. Use the new request to set the tool scope and model. The successor joins the same queue as a submission. It starts with its own limits and tool scope. Task-scoped approvals end with the previous Task. An unrevoked Always choice can still apply.

`NotLatest.latestTaskId` lets the screen show which Task came next. Review the latest result before asking another question. `Unfinished` means the selected Task has no saved terminal result. `Unavailable` means the Conversation is closed, the record is missing, or the append could not be saved.

Pass optional untrusted text separately, for example `TaskRequest("Summarize", "notes", externalData = documentText)`. The SDK saves this text with the request and includes it in later turns and after recovery. It grants no permissions. Send only content the user has authorized for the selected model. Keep credentials and sensitive screen content out of this field. A custom `ToolModelClient` must keep the data distinct from the instruction. Both built-in clients use a separate text block containing the SDK's JSON source and untrusted labels. A text-only client fails before generation if external data is present.

Use a `ToolModelClient` for follow-ups. Keep `ModelRequest.systemInstruction`, the current `instruction`, earlier `conversation` turns and this Task's tool `history` separate when sending input to a model. Earlier steps contain model text and untrusted tool exchanges. Both built-in clients send direct User answers separately from tool results, including when the Harness summarizes older results. An excerpt has the same source as the original. Historical calls are never dispatched again.

Set `contextWindowTokens` to the model's window size. Near 80% of that window, the Harness extracts short summaries of earlier steps using reported usage or an estimate of four UTF-8 bytes per token. Long tool results can also be truncated. Check `ToolResult.format` before decoding a structured result. For a screen observation registered with `tools.registerScreen`, the request keeps the latest screen and marks older ones as omitted. These changes affect model input only.

## Use files in a Conversation

From a registered Host Tool handler, use `inquiry.tools.files()` to access the calling Task's Conversation. Host App code can use `inquiry.conversations.files(task.conversationId)` once the Task has a record.

```kotlin
@Serializable
data class ExportNotes(val text: String)

inquiry.tools.register<ExportNotes, FileRef>("export_notes", "Save notes as text") { args ->
    inquiry.tools.files().create("notes.txt", "text/plain") { output ->
        output.write(args.text.encodeToByteArray())
    }
}
```

`create` streams to SDK storage and returns a FileRef after the write completes. A FileRef contains an opaque `id`, a display `name`, `mimeType`, and `sizeBytes` when known. A completed Task reports its generated IDs in `fileIds`. A later Task in the same Conversation can pass an ID to `openRead`. Close the stream from `FileReadResult.Opened` after reading it.

`register(file, mimeType)` keeps a reference to a Host App file. For Android documents, construct Inquiry with the application context and use `register(uri, name, mimeType)` with a readable `content:` URI. Pass `persistReadPermission = true` when the picker grants persistable read access. Persisted URI grants belong to the Host App. The SDK checks actual access on each open, including after a follow-up or reopening the record directory. If access is lost and `openRead` returns `NeedsReselection`, register the selected document again to get a new ID. Keep paths and URIs out of tool arguments and results.

On Android, structured model clients can call `pick_content` or `open_document` with a `mimeType`, or `create_document` with a `mimeType` and a suggested filename in `name`. The Host App attaches its resumed Activity through `inquiry.tools.hostUi`. The SDK checks the Task's `allowedApps` and `targetApps`, asks for any required Target App Grant, and shows a cancellable Screen Takeover prompt before opening the picker. An optional `suggestedApp` only preselects an eligible option. Use `find_apps_for_action` with the action name and MIME type to query eligible handlers.

A picker result with `status: "completed"` carries a `file` containing FileRef metadata. `pick_content` imports a copy into the Conversation. `open_document` retains the chosen document's read grant. `create_document` retains a writable destination and returns `contentWritten: false`. A Host Tool can call `ConversationFiles.writeDocument(id) { output -> … }` to write that destination later. A revoked document grant requires a fresh selection and a new File ID. Sharing the selected file requires separate Approval.

`pendingHostUi.kind` is `FileSelection` while the SDK waits for Android's result. This wait pauses the tool timeout, and the Task deadline and cancellation still apply. Dismissing the picker returns `cancelled` to the model so the Task can continue. If the process stops while a picker is open, the saved Task shows the interrupted call and requires explicit resume. The SDK discards late results from expired or interrupted requests.

Task completion keeps File IDs available. `files.release(id)` discards one ID and deletes SDK-created content. External originals stay with their owner. `inquiry.conversations.close(conversationId)` releases all IDs and blocks future follow-ups. It returns `Unfinished` while a Task is queued, running, waiting, or saved without a terminal result. Closed Conversation records are readable until `inquiry.conversations.deleteHistory(conversationId)` removes them.

## Keep records across launches

To diagnose a Task after it runs, see [Inspect a Task Trace](docs/traces.md).

Pass a dedicated app-private directory to `Inquiry` to keep records across launches. Omitting it keeps records in memory for the lifetime of the instance. The sample uses the following setup in its Application.

```kotlin
val inquiry = Inquiry(
    modelClients = mapOf("scripted" to ::ScriptedModelClient),
    recordDirectory = noBackupFilesDir.resolve("tasks"),
)
```

The SDK writes the instruction, Model Client ID, disabled Host Tool names, Conversation links, step text, tool call IDs, questions, answers, pending approval messages, remembered Always choices, completed tool exchanges and terminal result to this directory as plain JSON. Keep credentials and sensitive data out of instructions, tool arguments, results and generated text. The records exclude factories, callbacks, Activities and exception details. A failed save stops execution with `RecordUnavailable`. The last successful record, if any, remains on disk.

The same private directory holds SDK-created files and the mappings for registered files. Without a record directory, SDK-created files use temporary storage and their File IDs belong to the current Inquiry instance.
