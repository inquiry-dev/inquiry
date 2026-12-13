# Task Inspector

Open **Task Inspector** from the bottom of the Inquiry demo Host. The Tasks view lists running, queued, and saved Tasks. It also shows the Task last viewed in the Host when available. Use **Find a Task by ID** to open another retained record.

- **Continue in Host** returns to the Task for questions, approvals, app selection, a Target App Grant, Screen Takeover, or a sensitive screen handoff. The Inspector reports the handoff status. Handle the sensitive screen yourself and continue from the Host. If the Android picker is already open, finish the selection there.
- A Task waiting for network continues when the connection returns before the deadline. A network timeout or an interrupted Task requires **Resume Task**. The Task record identifies interrupted tool calls with unknown outcomes and app handoffs whose outcomes are unconfirmed. Use **Cancel Task** to stop unfinished work.
- The **Task record** shows model output and tool outcomes. **Trace this call** uses the step and the public call key to locate the matching spans. **Trace timeline** shows recorded elapsed time, reported token counts, and waits. The Task record remains available when Trace data is missing or incomplete.
- Use **Export Standard Trace** to write a JSON document through Android's document picker. Use **Capabilities & approvals** to see the tools available in the current Host build and revoke a remembered approval or Target App Grant.

The Full Host also shows the status of checked screenshots in **Capabilities & approvals**. Checked capture requires Android 14 or later and an enabled Inquiry Screen Reader.

The [operation recording](task-inspector-robolectric.mp4) shows the Core Host UI in a simulated Android API 34 runtime with Robolectric native graphics. The interruption scene opens a snapshot of a paused Task store.
