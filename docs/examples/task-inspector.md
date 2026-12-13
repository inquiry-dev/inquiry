# Task Inspector

Open **Task Inspector** from the bottom of the Inquiry demo Host. The Tasks view lists running, queued, and saved Tasks. It also shows the Task last viewed in the Host when available. Use **Find a Task by ID** to open another retained record.

- When a Task needs an answer or approval, **Continue in Host** opens that Task's prompt. Queued Tasks can be cancelled. An interrupted Task offers explicit resume and shows any tool outcome that remains unknown.
- The **Task record** shows model output and tool outcomes. **Trace this call** uses the step and the public call key to locate the matching spans. **Trace timeline** shows recorded elapsed time, reported token counts, and waits. The Task record remains available when Trace data is missing or incomplete.
- Use **Export Standard Trace** to write a JSON document through Android's document picker. Use **Capabilities & approvals** to inspect the demo's supplied capabilities and revoke a remembered approval.

The [operation recording](task-inspector-robolectric.mp4) uses frames rendered by the actual Host UI in a simulated Android API 34 runtime with Robolectric native graphics. The interruption scene opens a snapshot of a paused Task store.
