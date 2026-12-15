# Live vs Scripted comparison (T1–T6)

The demo Host App can run the same fixed instructions with a Scripted Model Client or with a
Live Model Client (OpenAI-compatible or Anthropic). The model for a Task is chosen explicitly
before submit (the Host's model spinner, or `LockedModelSelection` in code) and is locked into
that Task's `TaskRequest.modelClientId`; it cannot change mid-Task. A follow-up Task reuses the
parent Task's model. Live options are shown as unavailable, with the reason, until the Developer
supplies a secure per-request credential function — the Host never silently falls back to Scripted.

Credentials are obtained only through the adapters' existing per-request credential path
(`OpenAiModelClient` / `AnthropicModelClient` credential lambdas). The demo's
`LiveModelRegistry` holds the configuration and credential function in memory only. Credentials
are never hardcoded, logged, written to a Task, Trace or report, or persisted by the demo.

## Fixed scenarios

`ComparisonScenarios` (in `host-app`) defines T1–T6 in check order with fixed instructions,
expected facts and forbidden claims, and the variants they apply to:

| ID | Scenario | Variants | Expected facts include |
|----|----------|----------|------------------------|
| T1 | This week's notes and follow-up | core, native, automation, full | 2026-12-07 / review sketches, 2026-12-13 / confirm delivery |
| T2 | Background PDF | native, automation, full | `Weekly meeting PDF created.` |
| T3 | Approved share | core | `unconfirmed`, `read-only` (never reported completed) |
| T4 | A17 lookup | core | `unconfirmed` (never reported completed) |
| T5 | Undelivered list | automation, full | `B24`, `D42` (not `A17`/`C31`) |
| T6 | Delivery image recognition | full | `Out for delivery` (visible only in the image) |

`ComparisonRunner` runs scenarios through an executor and emits a report per scenario: fixed
input, expected facts, actual final text and tool results, file IDs, differences (missing facts,
forbidden claims, handed-off-reported-as-completed), endpoint, declared capabilities, and model ID.

## Scripted verification vs real-model acceptance

These are listed separately and must not be conflated:

- **Scripted verification** (`SCRIPTED_VERIFICATION`): T1–T6 run offline with Scripted clients.
  T6 additionally checks the no-guess paths: a non-image model and automation (no image) must say
  the status cannot be determined, never guess it.
- **Wiring verification** (`WIRING_VERIFICATION`): both Live adapters driven end to end through
  `Inquiry` against a local fake HTTP server (`LiveWiringTest`). This proves wiring only — it is
  **not** live acceptance.
- **Live acceptance** (`LIVE_ACCEPTANCE`): **NOT yet done.** No real-model run has been performed
  for this ticket; the owner gate (six real-model run logs) remains open. Scripted or wiring
  results must never be reported as Live passing.

## Running the owner's live comparison

Supply endpoint, model and credential explicitly via the environment (never commit them):

```text
INQUIRY_LIVE_OPENAI_ENDPOINT, INQUIRY_LIVE_OPENAI_MODEL, INQUIRY_LIVE_OPENAI_CREDENTIAL
INQUIRY_LIVE_ANTHROPIC_ENDPOINT, INQUIRY_LIVE_ANTHROPIC_MODEL, INQUIRY_LIVE_ANTHROPIC_CREDENTIAL
```

Then run the gated test class (it is skipped, not failed, when these are absent):

```text
./gradlew :host-app:testCoreDebugUnitTest --tests "*LiveComparisonTest*"
```

`INQUIRY_LIVE_<provider>_ENDPOINT` is the adapter base URL (OpenAI-compatible: the URL before
`/chat/completions`; Anthropic: the URL before `/v1/messages`). The gated tests name the model
explicitly, record endpoint and declared capabilities in the comparison report, and assert the
expected facts from tool evidence. Extend them the same way for T2–T6 live runs in the applicable
variants before claiming live acceptance for those scenarios; as shipped, the gated entry point
covers T1 for both adapters and the report format carries the remaining scenarios.

For T6 live acceptance, use the `full` variant with an image-capable real model and confirm it
identifies the image-only status; contrast with a non-image model and with automation, where the
correct result is an explicit cannot-determine answer, not a guess.
