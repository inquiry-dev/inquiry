# UI Operation ships as a module for Host Apps distributed outside Google Play

Google Play's Accessibility API policy forbids using an `AccessibilityService` for an app that autonomously plans and executes actions, and including the service in the manifest triggers that policy even when it is disabled by default. So the core SDK, which must be publishable on Play, holds only Host Tools and App Integration; UI Operation lives in a separate module that a Host App includes only when it is distributed outside Play (sideloaded, enterprise-managed, or through another store).

## Considered Options

- **Drop UI Operation from the first version.** Rejected: acting on Target Apps is a core promise, and App Integration alone (mostly Intents that return no result) cannot verify most outcomes.
- **Restrict UI Operation to fixed, human-written scripts.** Rejected: the model choosing when to run a script is still likely to count as autonomous under the policy.
- **Drop the requirement to publish on Play.** Rejected: most Host Apps that only need Host Tools would lose Play distribution for nothing.

## Consequences

- The agent's tool set depends on whether the module is included and whether the User has enabled the accessibility service; the SDK exposes that state.
- The core SDK cannot bring the Host App back to the foreground after an Intent launches a Target App; without the module, the User returns by Back or by tapping the Host App's notification.
