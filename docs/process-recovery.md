# Recover a Task after process death

At Host App startup, construct `Inquiry` with the same private record directory and register the current model factories and tools. Use `awaitingResume()` to list saved Tasks that have no execution in this process. The Host App can post a notification that opens a history screen. The sample posts that notice when its process next starts and notifications are enabled.

Open the history with `get(id)` and `observe()`, or read it with `record(id)`. A saved question or approval is readable for context. Its old reply ID has expired. Ask the user to review the record before calling `resume(id)`, then observe the returned handle. Resume keeps the same Task and Trace IDs and uses the saved model and tool scope. It joins the front of the live queue without preempting the active Task. Other saved entries stay parked until individually resumed or cancelled. Resume returns the same handle if that Task is already live, and returns `null` for a missing or finished ID.

The Harness records that a Host Tool started before entering its handler. If the process dies before its outcome is saved, the exchange reports `ToolResult.interrupted = true` and an unknown outcome. Resume passes that exchange to the model as untrusted history. The user or model can verify the effect independently. A saved Android URL handoff stays unconfirmed after recovery. Its selected Target App remains locked for that Task, and the Harness never repeats an interrupted call. An interrupted model response can be regenerated at the same step without releasing its buffered calls. A resumed wait uses a fresh reply ID and the current tool registration and authorization. A missing model ends the Task with `ModelClientMissing`. A removed tool in the saved batch yields `Tool not found`. A legacy record that lists an unfinished tool ID without enough information to identify the call stays readable and ends with `RecoveryUnavailable` if resumed.

A network wait that expires preserves the Task's prior exchanges, files, token usage, and remaining run time. If the process stops while a resume request is queued, the next process still shows the saved network pause and waits for explicit resume.

A Task that stops during a Sensitive Screen handoff stays in that handoff after restart. The record keeps only the waiting state, the screen category, the Target App, the remaining run time and any handoff deadline. Field values, tool parameters, screen trees and images are not saved. Resume re-enters the handoff without calling the model, observing the screen or repeating an action. **Continue** re-checks the Task scope, Grant and Target App. With the SDK overlay and a Grant, it then waits up to 30 seconds for the User to bring the Target App to the front and checks that screen once, within any handoff deadline. A screen that is still sensitive keeps the handoff open. Any later screen read needs its own one-read approval, and an action approved before the handoff must be read and approved again.

## Upgrade the SDK with saved Tasks

Keep using the same app-private record directory when upgrading within a major version. Inquiry reads compatible old Tasks and Conversations automatically. Opening history or listing unfinished work never schedules execution. A Task with a supported checkpoint can be resumed explicitly. Inquiry writes the current checkpoint format on the next execution save.

Older Tasks with insufficient execution data, and Tasks with incompatible or malformed checkpoints, remain readable through `record(id)`. An explicit resume records `RecoveryUnavailable` and returns a finished handle. A compatible checkpoint whose model is unavailable returns `ModelClientMissing`. The recorded steps, Conversation links and last saved wait remain available through `record(id)`. If an older record lacks a tool result, verify whether its effect occurred before starting new work.

Register the intended models and tools before resuming. A pending Approval for a tool that still requires approval is requested again. Current tool registrations and remembered authorizations govern later calls. Read inherited File IDs with the same Conversation, and ask the user to reselect when `openRead` returns `NeedsReselection`. Keep the expired ID with its historical record and use the newly issued ID for new work.

 When a legacy record lacks an app scope, resume limits app handoffs to the explicit or locked targets already recorded for that Task. Future work can specify its own scope in a new Task.

Retained Traces use the original Task ID during resume. A follow-up starts a new Task and Trace in the same Conversation. Missing diagnostics and diagnostic write failures leave Task recovery available.

Before a cross-major upgrade, stop work and follow the target major's migration instructions. Keep an app-private copy of the original store until the migration is verified. If a direct migration is unavailable, use the old SDK to read history and export any retained Standard Traces for your own records. The export is diagnostic data and cannot resume a Task. Downgrades after writing with a newer SDK are unsupported.

The [local upgrade probe](../tests/storage-upgrade/README.md) lists the exact SDK revisions verified. It restarts Windows JVM processes using release AARs and local files. Android package replacement, OS process death and document-provider permissions need separate device verification.

## Run the Android demonstration

1. Install the core debug sample with `./gradlew :host-app:installCoreDebug`. Open Inquiry. On Android 13 and later, enable Inquiry notifications in system settings if you want to check the return notice.
2. Tap **Start process recovery demo**. Note the displayed **Demo counter** after it increments. The sample writes the counter to app-private storage and deliberately keeps the tool handler suspended. The counter is also readable on a debug installation with `adb shell run-as io.github.inquirydev.host cat no_backup/recovery-counter`.
3. With the increment visible, run `adb shell am force-stop io.github.inquirydev.host`. Relaunch Inquiry from its launcher. On a device with notifications enabled, look for **Inquiry has saved tasks**, then tap it. The **Review saved tasks** button opens the same list.
4. Choose **Test recovery after a counter update**. Verify that the record shows the tool as interrupted with an unknown outcome and that the counter still has the value from step 2. Tap **Resume task** and verify it completes with the explanation that the outcome is unknown. Verify the counter still has the same value.
5. Run the question demo or start a background review and wait for its question. Repeat the stop and relaunch. Open its saved record and verify the reply control is disabled. Resume the Task and verify it presents the question again. For a background review, check that the former foreground notification is removed when the process stops.

Run the process test with `./gradlew :inquiry-core:testDebugUnitTest --tests '*ProcessRecoveryTest'`. It kills a separate JVM after a synchronized on-disk counter write and verifies the recovered record, explicit resume, queue priority, stale replies, scope, missing registrations and Trace continuity. The Android steps verify the platform process and notification behavior.
