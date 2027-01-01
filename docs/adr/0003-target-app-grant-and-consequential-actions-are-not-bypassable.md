# Developers cannot bypass Target App Grants or Approval of consequential UI actions

A Host Tool's approval setting is entirely the Developer's choice, because it is the Developer's own code. Acting on a Target App is different: it takes the User's screen and touches someone else's app. So the SDK always asks the User for a Target App Grant before the agent first acts on a Target App, and the Developer can only make that stricter, never skip it. Within UI Operation, any action with consequences that are hard to undo (send, pay, delete, publish, buy) always needs an Approval, even when the User has said "always allow" for that Target App. Two checks mark such an action: the model must declare a `consequential` flag on every UI Operation action, and the SDK forces an Approval when the text of the element being acted on matches a built-in multilingual keyword list, whatever the model declared. Developers may add keywords but not remove them.

## Considered Options

- **Let the Developer pre-grant Target Apps**, for example in enterprise-managed deployments. Rejected for the first version: it breaks the promise to the User that the agent never acts on another app without their consent. It can be added later as an explicit, stricter-scoped option.
- **Trust the model's `consequential` flag alone.** Rejected: text on a Target App's screen can carry instructions (prompt injection) that make the model declare a consequential action harmless.
- **Rely on the keyword list alone.** Rejected: icon-only buttons and unexpected wording slip through; the model's own judgement catches many of those.
- **Risk tiers (low / medium / high) instead of "needs Approval" plus "how long it can be remembered".** Rejected: every tier would still have to be translated into those two settings, so the tiers add vocabulary without adding behavior.

## Consequences

- Enterprise Host Apps cannot run a Task on a Target App without the User having consented at least once.
- The keyword list reduces risk but does not guarantee it; an unlabeled button that pays can still be tapped without Approval if the model declares it harmless. Broader prompt-injection defense is a separate concern.