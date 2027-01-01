# Control Tasks from C or C++

Link `inquiry::inquiry` from the `inquiry-native` Prefab package and include `<inquiry.h>`. In Kotlin, create `NativeTasks(inquiry)` for the same `Inquiry` instance your Kotlin Host App uses. Pass that adapter to your JNI setup function, then call `inquiry_tasks_open(env, adapter)`. Keep the returned session handle for calls from any native thread. The Kotlin Host App configures the Model Clients and attaches its Android UI.

1. Call `inquiry_task_submit` with a UTF-8 JSON request such as `{"instruction":"Summarize the notes","modelClientId":"notes"}`. Save the `taskId` from the `started` reply.
2. Call `inquiry_task_observe` with that ID. The first event is a `snapshot`, followed by ordered increments and a `finished` event when the Task ends. A later `snapshot` replaces the earlier view, such as when a model retry discards partial text.
3. Use `inquiry_task_unsubscribe` to stop delivery to one listener. The Task keeps running. Observe again with the same ID for a new snapshot, use `inquiry_task_record` for the saved record, or call `inquiry_task_result` for the terminal result. The result call waits asynchronously if the Task is live.
4. Use `inquiry_task_cancel` to cancel execution. A `cancelled` reply confirms that the request won cancellation. The terminal event or result confirms when execution has stopped.
5. Submit a follow-up with the latest finished Task ID and a complete new request. A `started` response includes the new `taskId`, the unchanged `conversationId`, and the `previousTaskId`. A `notLatest` response includes the current `latestTaskId`.

For both submission and follow-up, the optional JSON string `externalData` carries untrusted text separately from `instruction`. For example, send `{"instruction":"Summarize","modelClientId":"notes","externalData":"Team meeting on Thursday"}`. Use a `ToolModelClient`. This data is saved in the Task record and can be sent to the configured model in later turns. Omit it when there is no external text.

## Callback ownership

Pass a listener with a receive function, the `user_data` pointer it needs, and an optional release function. The SDK copies the descriptor and input strings during the API call. Each accepted call returns its own nonzero operation ID, also passed to the callback. A rejected call returns zero and leaves cleanup with the caller.

The callback receives a borrowed NUL-terminated UTF-8 string. Copy it inside the callback if another thread or later operation needs it. Callbacks within an operation run serially. Use synchronization when multiple operations share data. A callback can run before the initiating call returns. Keep callbacks short and dispatch UI updates through the Host App.

Release runs exactly once after the last callback for an accepted listener, including a subscription stopped before its first delivery. Release can run on any thread and can run before the initiating call returns. A callback already being dispatched can finish after unsubscribe returns. Use release to free the listener data or to signal that delivery has stopped. A receive callback can unsubscribe itself using the operation ID supplied to it.

Close the session with `inquiry_tasks_close` when the native client detaches. Close stops its observations and releases the session's Kotlin reference. Accepted commands still deliver their replies and release their data. Retain the Task IDs for reconnection through another session. A native crash affects the entire Host App process.

## JSON messages

Each message has `version: 1` and a `kind` string. When available, `taskId` identifies the Task. Event messages include `stepId`. Tool, question, approval and Host UI events include `toolCallId` to correlate changes across the stream.

| Operation | Reply kinds and fields |
| --- | --- |
| Submit | `started` with `taskId` and `conversationId` |
| Follow up | `started`, `notLatest` with `latestTaskId`, `unfinished`, or `unavailable` |
| Record | `record` with the Kotlin Task record under `record`, or `notFound` |
| Result | `result` with the terminal result under `result`, `interrupted` for an unfinished saved Task, or `notFound` |
| Cancel | `cancelled` or `notCancelled` |
| Reply to a question or approval | `applied` or `noLongerPending`, with `requestId`, or `notFound` |

Malformed requests return `invalidRequest`. Storage or execution errors at the bridge return `unavailable`. A terminal Task result has a `type` of `completed`, `cancelled`, `limitReached` or `failed`. A completed result includes text, file IDs, step count and token usage.

| Event kind | Fields |
| --- | --- |
| `snapshot` | `text`, `steps`, `pendingQuestion`, `pendingApproval`, `pendingHostUi`, `pendingNetworkWait`, `pauseReason` |
| `step` | Common event fields |
| `textDelta` | `text` |
| `networkWaiting` | `wait` with `timeoutMillis` |
| `networkRestored` / `resumed` | Common event fields |
| `paused` | `reason`, currently `NetworkTimeout` |
| `toolCall` / `toolResult` | `call` / `result` |
| `questionAsked` / `questionAnswered` | `question` / `answer` |
| `approvalRequested` / `approvalResolved` | `request` / `requestId` and `decision` |
| `hostUiRequested` / `hostUiReturned` | `request` |
| `finished` | `result` |

Observing a finished Task delivers a snapshot and its terminal event. An interrupted saved Task delivers a snapshot followed by `interrupted`. An unknown ID returns `notFound`.

A live observation stays attached when a network wait expires. After Kotlin calls `Inquiry.resume(taskId)`, listeners see `resumed` on that same Task ID. Observation and record calls are passive. After a process restart, reattach to the Task after the Kotlin Host App resumes it.

Use the question's `id` and plain UTF-8 answer text with `inquiry_task_answer`. Use the Host Tool Approval request's `id` with `inquiry_task_respond_to_approval` and send either `{"kind":"reject"}` or `{"kind":"allow","scope":"Once"}`. The approval request's `maximum` limits the allowed scope among `Once`, `Task` and `Always`. Expired, answered and mismatched request IDs return `noLongerPending`. Target App grants remain in the Android authorization flow.

The standalone `tests/native-consumer` project links this interface from C and C++ and also exercises desktop JNI through Robolectric.
