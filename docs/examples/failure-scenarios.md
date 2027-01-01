# Developer failure scenarios

The debug demo Host App has a **Failure scenarios** menu (and a **Reset
failure-scenario data** button next to it). The menu, its catalogue and
its scripted models are compiled only into debug demo builds: release
demo builds hide the buttons and contain none of the scenario classes,
and the shipped SDK modules never contain them in any build type. Every
scenario is launched through the same public SDK seams a production Host
would use — scripted Model Clients, the connectivity flow, approvals,
the document picker and the recovery tool — and is observed in the
**Task Inspector**. There is no fault-injection API in the shipped SDK
modules: the scenario catalogue lives in the demo Host only. Selecting a
scenario shows its expected outcome in the Host before the Task starts.

The menu only offers scenarios whose capability is packaged in the
current Host build. A capability that is not installed cannot be enabled
with a runtime switch: the catalogue entry is absent and launching it
fails. The four Host variants therefore differ:

| Scenario | core | native | automation | full |
| --- | --- | --- | --- | --- |
| Background wait for an answer | yes | yes | yes | yes |
| Process interruption (recovery counter) | yes | yes | yes | yes |
| Cancel a running review | yes | yes | yes | yes |
| Reject a consequential approval | yes | yes | yes | yes |
| Network loss and restore | yes | yes | yes | yes |
| Model retry after a partial response | yes | yes | yes | yes |
| Document replacement before share approval | yes | no | no | no |
| Document invalidation after release | yes | no | no | no |
| Native PDF interruption | no | yes | yes | yes |
| Sensitive screen handoff after restart | no | no | yes | yes |
| Checked screenshot limits | no | no | no | yes |
| Checked screenshot refused (no image) | no | no | no | yes |
| Checked screenshot initialization failure | no | no | no | yes |
| Checked screenshot eight-second timeout | no | no | no | yes |
| Checked screenshot late result discarded | no | no | no | yes |

Querying model and module state is part of the Inspector's
**Capabilities & approvals** view: it lists the Model Clients and demo
tools packaged in the build, the Inquiry Logistics Reader state when UI
Operation is installed, and the checked-screenshot state when the
screenshot module is installed. Screenshot capability is reported
separately (`NotInstalled`, `Unsupported`, `Initializing`, `Ready`,
`Unavailable` with a reason); nothing in the menu can turn an uninstalled
module on.

## Resetting fixed data

**Reset failure-scenario data** restores the December notes and the core
demo’s sample PDF. It resets the recovery counter, clears remembered
approvals and Target App Grants, and brings the simulated connection back
online. Running Tasks continue. Cancel them in the Inspector first if you
want a clean queue.

## Scenarios

### Background wait for an answer

1. Choose **Background wait for an answer**.
2. Switch away from Inquiry (or stay and open **Task Inspector**).
3. Expected: the task stays in *Waiting for an answer* in the Inspector.
   Reopening the Inspector, or recreating its screen, only reconnects to
   the same waiting Task — it never answers the question itself.
4. Answer in the Host when you return; the Task completes with your answer.

### Process interruption (recovery counter)

1. Choose **Process interruption (recovery counter)** and watch the demo
   counter increment once. The tool then waits indefinitely, simulating a
   tool whose outcome is unknown when the process dies.
2. Force-stop the Host App, then reopen it.
3. Open the saved Task in the Inspector. It shows *Interrupted · Outcome
   unknown*. Reconnecting by ID does not re-run the tool: the counter
   stays at its incremented value.
4. **Resume Task** (after the confirmation dialog) continues from the
   saved exchange, reports the interrupted outcome as unknown, and does
   not increment the counter a second time. Real side effects are not
   duplicated: the tool that already ran is never re-executed.

This is the difference between *reconnect* (attach to a Task by ID, a
read-only operation) and *resume* (an explicit state change that
continues saved work).

### Cancel a running review

1. Choose **Cancel a running review**.
2. Open the Task and choose **Cancel Task**, then confirm.
3. Expected: the Task ends as *Cancelled* and queued work behind it can
   proceed. Cancelling from the Inspector is the same public cancel a
   Host App would call.

### Reject a consequential approval

1. Choose **Reject a consequential approval**.
2. Reject the note edit when the approval appears (in the Host, or act on
   the recorded request).
3. Expected: the model reports the edit was rejected and the December 10
   note is unchanged. Approving with *Always* instead remembers the
   approval; revoke it under **Capabilities & approvals** or reset the
   scenario data.

### Network loss and restore

1. Choose **Network loss and restore**. The simulated connection goes
   offline and the Inspector shows *Waiting for network*; the Task is not
   retried as a model failure.
2. Restore the simulated connection (the offline-review control, or
   reset the scenario data). Expected: *Connection restored* and the
   Task completes once, inside its network-wait deadline.
3. With a short network-wait limit, letting the deadline expire instead
   parks the Task as *Paused after network timeout*. Reconnecting alone
   does not restart it — use **Resume Task** in the Inspector. Cancelling
   while waiting or after the timeout ends the Task without any restart.

### Model retry after a partial response

1. Choose **Model retry after a partial response**.
2. The scripted model emits partial text and then breaks the response.
   Expected: the partial text is discarded and the Harness calls the
   model again. Each call counts as a step, so the Trace timeline shows
   attempt 2 under Step 2. The final text is only
   *Recovered after a partial response.* — never the partial prefix, and
   never a duplicated tool side effect, because no completed tool result
   is replayed.

### Document replacement before share approval (core variant)

1. Choose **Document replacement before share approval**.
2. The sample PDF is registered and `share_file` asks for approval. Before
   approving, replace the sample file (`inquiry-sample.pdf` in the Host
   App's files directory) with different content.
3. Tap **Allow once**. The share returns `unavailable` with reason
   `source_changed`. The receiver stays closed and the pending copy is
   discarded. The replacement remains on disk.
4. Tap **Reset failure-scenario data** and repeat the scenario. The approval
   preview should show the bundled PDF's original SHA-256. Reset replaces
   only the demo sample and leaves other documents alone.

### Document invalidation after release (core variant)

1. Choose **Document invalidation after release**.
2. The debug fake creates a Conversation document, reads it exactly once,
   then releases its File ID.
3. Expected: the model reports the document invalidated, the read happens
   once with no duplicate side effect, and a later `openRead` on the
   released File ID reports unavailable. Re-registering (for example after
   replacing the source) issues a new File ID; the released one is never
   silently reused.

### Native PDF interruption (native, automation and full variants)

1. Complete a meeting summary, then create the weekly PDF from the Host.
2. While the native tool is running, switch away and force-stop the Host
   App; reopen and inspect the Task.
3. Expected: the Inspector distinguishes the interrupted native call
   (*Interrupted, outcome unknown*) from a completed one, and resuming
   does not fabricate a finished PDF.

### Sensitive screen handoff after restart (automation and full variants)

1. Install the matching [Logistics fixture](../../logistics/README.md)
   and enable **Inquiry Screen Reader**. In Logistics, tap **Reset demo**
   and **Browse orders**. Leave the synthetic sign-in screen open.
2. Open **Inquiry Logistics Reader**, tap **Read logistics screen**, and
   note the Task ID. Confirm **Prepare read** and switch to Logistics.
   Grant access for the Task if prompted, choose **Order list**, and
   approve one read. When Inquiry hands the protected screen back to you,
   force-stop the Host App before pressing **Continue**.
3. Reopen the Host and inspect the same ID in **Task Inspector**. Expect
   *Interrupted* with the saved sensitive screen handoff. Reopening must
   leave the Task idle. Check that the
   service is enabled, choose **Resume Task**, and confirm. The Task must
   wait for you again without observing the screen.
4. Complete the synthetic sign-in yourself. In the Inspector choose
   **Continue in Host**, tap **Continue** in the SDK prompt, then switch
   to Logistics within 30 seconds for a fresh safety check. If you don't
   arrive in time or the screen is still sensitive, the handoff stays
   pending. Once safe, return to the Host, confirm **Prepare read**,
   switch back to Logistics and approve a new read. Only this approval can release
   the new tree. The old action and approval must never be replayed.

The Host test uses the real reader and Inspector with controlled Android
windows and a snapshot of the waiting Task store. Verify force-stop,
focus changes and accessibility service reconnection separately on a device.

### Checked screenshot limits (full variant)

1. In the Logistics demo, request a checked screenshot while the
   screenshot capability is not ready, initializes slowly, is cancelled,
   or returns after the eight-second limit (initialization and retry
   included).
2. Expected: no image is attached in any of those cases — not for a
   missing screenshot module, a temporary initialization failure beyond
   its one retry, a cancellation, or a late recognizer result. A single
   failed screenshot does not end the Task; when the other checks pass,
   the SDK may fall back to the screen tree. The Trace span and the tool
   result keep the structured reason (for example `screenshot_timeout`).

The menu also launches each of those branches directly through debug-only
fake services in the demo Host (no fault-injection API in the SDK):

- **Checked screenshot limits** and **Checked screenshot refused (no
  image)**: both launch the same refused capture; the
  model receives only `screenshot_not_installed`, and the Trace timeline
  shows the Tool span failed with `ToolFailure`.
- **Checked screenshot initialization failure**: the on-device checks
  fail to initialize; the model receives only
  `ocr_initialization_failed`, with the same failed Tool span in the
  Trace.
- **Checked screenshot eight-second timeout**: the fake checks exceed
  eight seconds; the Tool span fails after the limit with
  `screenshot_timeout` and no image is attached.
- **Checked screenshot late result discarded**: a recognizer result
  arriving after the eight-second limit completes in the fake but is
  discarded — it never reaches the model input, the result text or any
  export.

The sensitive-screen menu entry likewise launches a debug fake screen
whose field value never leaves the fake: the model and the persisted
record carry only the `verification_code` category, the Trace keeps the
Tool span, and reopening a copy of the records by Task ID (simulated
restart) does not re-run the screen read.

## Authorization, capability and export checks

The Inspector's other two surfaces are part of the same acceptance:

- **Capabilities & approvals** lists remembered approvals and Target App
  Grants and revokes them. Revoking takes effect for the next call; a
  consequential approval is never remembered.
- **Export Standard Trace** writes the versioned Standard JSON through
  the document picker. Standard contains only structured fields (span
  operation, status, timing, token counts, tool call keys). Verbose and
  Full exports require a debug build *and* explicit detail configuration
  before submission; a release build rejects them outright, and the
  Inspector never offers them. No export level dumps raw events,
  exception messages, the raw saved record, raw OCR, or sensitive-screen
  content, and exporting never re-captures a screen.

Cross-module leakage checks (synthetic canaries placed in instructions,
model output and tool arguments) cover Standard export, events and
history in the core test suites, and the sensitive-screen suites assert
that saved records, traces, events and model input for a handoff contain
no field values, trigger words, screen trees or images — only the wait
state, the decision category and the target app.

With explicit debug detail configuration the failure-scenario suite also
exports Verbose and Full (a ZIP holding only checked PNGs; the fake
attaches none) and inspects public TaskEvents, second-step model input
and the persisted record JSON, using canaries from a sensitive-screen
field value, a screenshot/image payload, shared document content and
Host Tool private arguments/results:

- Absent at every export level and from events, model input and the
  persisted record: the sensitive field value, the image payload and the
  document content. The fakes hold them internally and return only a
  category or a size.
- Absent from Standard, Verbose and Full exports: Host Tool private
  argument and result fields. The debug reviewer returns only the
  allowlisted `public` projection, so Verbose/Full may contain the
  reviewed public values, reviewed model output and checked screenshots
  — never credentials, raw OCR or sensitive-screen content.
- Allowed at the Host-trusted boundaries only: a Host Tool call's own
  arguments appear in public TaskEvents and in the Host-private
  persisted exchange record (the SDK record contract). Those records
  are never exported; Standard contains no `details` at all.

A release build rejects Verbose and Full outright — collecting details
and exporting them both fail even in a debuggable context, and no bytes
are written (covered by the core release-variant suite, which runs in
the acceptance set). Exporting Standard in release is unaffected.

From the failure-scenario flow, the Inspector's **Capabilities &
approvals** tab also lists the packaged Model Clients and demo tools and
the remembered approvals: revoking a remembered *Always* approval there
takes effect immediately, and resetting the failure-scenario data clears
remembered authorizations as well.

## Simulated failures vs. real-device acceptance

Everything in this menu is a *simulated* failure driven through public
seams and verified on JVM/Robolectric (including real desktop JNI for the
native scenarios). It proves the Task, Trace and Inspector behaviour for
each branch, but it is **not** real-device acceptance: force-stop via
Android settings, background-service limits, notification behaviour,
accessibility timing, screenshot capture on physical hardware and the
native PDF picker still need a physical-device run. Record device model,
OS build and timing for each such run when it happens; do not treat the
simulated results above as device results.
