# Task Inspector

Open **Task Inspector** from the bottom of the Inquiry demo Host. The Tasks view lists running, queued, and saved Tasks. It also shows the Task last viewed in the Host when available. Use **Find a Task by ID** to open another retained record.

- **Continue in Host** returns to ordinary questions and approvals, app selection, App Integration Target App Grants, and Screen Takeover prompts.
- In the Automation and Full variants, the SDK's Inquiry overlay over Logistics handles the UI Operation Target App Grant, the Logistics question, consent for the individual screen read, and the preview and approval for each Logistics action. The Inspector reports the wait. Switch back to Logistics to respond in the overlay. Approvals for text input and for actions classified as consequential apply once and are never remembered.
- **Stop & pause** in the overlay pauses screen reading. If the SDK cannot safely present the overlay, it also pauses. For **Screen reading paused**, use **Continue in Host** to review the pause. Choosing **Continue** there asks you to confirm Screen Takeover again.
- For **Waiting for sensitive screen handoff**, handle the screen yourself, then return to the Host and explicitly continue. The SDK stops observing during the handoff and checks the current app and screen again when you continue. If the app was already launched before the handoff, that check is followed by one fresh safe read of the current screen; the app is not launched a second time.
- For **Waiting for file selection**, complete or cancel the selection in the Android picker.
- A Task waiting for network continues when the connection returns before the deadline. A network timeout or an interrupted Task requires **Resume Task**. The Task record identifies interrupted tool calls with unknown outcomes and app handoffs whose outcomes are unconfirmed. Use **Cancel Task** to stop unfinished work.
- The **Task record** shows model output and tool outcomes. **Trace this call** uses the step and the public call key to locate the matching spans. **Trace timeline** shows recorded elapsed time, reported token counts, and waits. The Task record remains available when Trace data is missing or incomplete.
- Use **Export Standard Trace** to write a JSON document through Android's document picker. Use **Capabilities & approvals** to see the tools available in the current Host build and revoke a remembered approval or Target App Grant.

The Full Host also shows the status of checked screenshots in **Capabilities & approvals**. Checked capture requires Android 14 or later and an enabled Inquiry Screen Reader.

The [operation recording](task-inspector-robolectric.mp4) shows eleven Core scenes on simulated Android API 34, followed by two Automation scenes on simulated Android API 30. All scenes use Robolectric native graphics. The Core interruption scene opens a snapshot of a paused Task store. The Automation scenes show where the Inspector directs you during the Logistics Grant and question. The [Logistics overlay recording](logistics-consent-robolectric.mp4) shows the SDK prompts over the synthetic Target App.
