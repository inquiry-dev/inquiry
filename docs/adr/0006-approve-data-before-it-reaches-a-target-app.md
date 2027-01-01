# Approve data before it reaches a Target App

A Target App can read a file as soon as it receives access or read text as soon as the agent fills a field. Waiting for the final Send button would let a document or screen that misled the model cause a disclosure before the User could intervene. The Harness therefore checks the Task's permitted apps and the Target App Grant separately from the User's Approval of the specific transfer.

## Consequences

- The Harness treats tool results and their summaries as data. It preserves the original Task instruction and checks the proposed action in code. A second model's judgement about the User's intent would add latency and cost without establishing consent.
- The SDK controls the decision and the information shown for Target App Grants and Approvals involving Target Apps. Developers can style these prompts and retain control of their own Host Tools.
- Sharing a file again requires fresh Approval even when the File ID and the Target App Grant still work. Filling a search field also requires Approval. A single request to fill and submit can use one Approval that shows both effects.
- The overlay in [ADR 0005](0005-ui-operation-asks-the-user-through-an-overlay.md) remains the default during UI Operation. The SDK ignores touches it detects as obscured and can move the prompt back to the Host App. A visual imitation can still mislead a User, but it cannot supply an SDK approval.
