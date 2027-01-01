# During UI Operation, the SDK asks the User through an overlay on the Target App

Outside UI Operation, every Approval, Target App Grant and question to the User is shown inside the Host App. During UI Operation the Target App is in the foreground, and a Consequential Action needs an Approval every time, so following that rule would switch the screen back to the Host App before each send or pay and then back to the Target App, and the switch back can fail. So while UI Operation is running and the Target App is in the foreground, the SDK shows Approvals, Target App Grants for a newly reached app, and the agent's questions to the User in an accessibility overlay drawn over the Target App. The SDK's own overlays, this one and the stop banner, are never part of the screen the agent reads and can never be the target of its actions, so the agent cannot approve its own action.

## Considered Options

- **Switch to the Host App for every prompt.** Rejected: it throws the User between apps on every Consequential Action, and returning to the Target App is best-effort.
- **Let the Developer's own Host App screen handle it.** Rejected: the Host App is not in the foreground; its UI can only be reached by a switch.

## Consequences

- An Approval of a UI action shows, from top to bottom: the facts the SDK read itself (app name and element text), a frame around the real element on screen, and the model's reason labelled as the agent's explanation.
- Developers may restyle the overlay but cannot remove it.
- A Target App could draw content that imitates the overlay; this belongs to the broader prompt-injection defense.
