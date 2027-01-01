# Hand the entire Sensitive Screen to the User

A password field can be labelled correctly while a nearby image, message or custom control still reveals a code. Masking one control would let the agent continue working, but would leave the rest of the screen exposed. When the SDK detects a Sensitive Screen, the Harness pauses UI Operation and leaves the whole screen to the User.

## Consequences

- A Target App Grant and the Approval described in [ADR 0006](0006-approve-data-before-it-reaches-a-target-app.md) cannot authorize the agent to handle credentials. The check precedes the Approval preview and applies again before execution and readback.
- The SDK checks the screen on the device. Optional screenshots require on-device OCR before release to a model. If OCR is unavailable, the image stays out of the model input. Detection can miss content or flag an ordinary form.
- While waiting, the SDK retains the reason for the pause without the screen contents. It stops observing until the User explicitly resumes. It then checks the current app and screen again. Pending actions and their Approvals expire at handoff.
