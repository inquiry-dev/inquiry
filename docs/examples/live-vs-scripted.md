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
forbidden claims, handed-off-reported-as-completed), endpoint host, declared capabilities,
model ID, and started/finished timestamps. `LiveReportWriter` writes one redacted report file
per run, with the endpoint reduced to its host and any header-shaped secret stripped.

## Scripted verification vs real-model acceptance

These are listed separately and must not be conflated:

- **Scripted verification** (`SCRIPTED_VERIFICATION`): T1–T6 run offline with Scripted clients.
  T6 additionally checks the no-guess paths: a non-image model and automation (no image) must say
  the status cannot be determined, never guess it.
- **Wiring verification** (`WIRING_VERIFICATION`): both Live adapters driven end to end through
  `Inquiry` against a local fake HTTP server (`LiveWiringTest`, `LiveWiringAnthropicTest`), and
  the full T1–T6 live path (including the T6 contrasts and report writing) driven offline against
  a local fake HTTP server (`LiveFullPathWiringTest`). This proves wiring only — it is
  **not** live acceptance.
- **Live acceptance** (`LIVE_ACCEPTANCE`): **NOT yet done.** No real-model run has been performed
  for this ticket; the owner gate (six real-model run logs) remains open. Scripted or wiring
  results must never be reported as Live passing. Real-model acceptance is not done until the
  owner runs the commands below with real credentials and reviews the six report logs for
  fidelity to tool evidence.

## Running the owner's live comparison

Supply endpoint, model and credential explicitly via the environment (never commit them).
Set the image flag only when the named model genuinely accepts images:

```text
INQUIRY_LIVE_OPENAI_ENDPOINT, INQUIRY_LIVE_OPENAI_MODEL, INQUIRY_LIVE_OPENAI_CREDENTIAL
INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES   (optional: "true" only for an image-capable model)
INQUIRY_LIVE_ANTHROPIC_ENDPOINT, INQUIRY_LIVE_ANTHROPIC_MODEL, INQUIRY_LIVE_ANTHROPIC_CREDENTIAL
INQUIRY_LIVE_ANTHROPIC_SUPPORTS_IMAGES (optional: "true" only for an image-capable model)
INQUIRY_LIVE_REPORT_DIR               (directory the report files are written to)
```

`INQUIRY_LIVE_<provider>_ENDPOINT` is the adapter base URL (OpenAI-compatible: the URL before
`/chat/completions`; Anthropic: the URL before `/v1/messages`). One command per variant produces
that variant's applicable reports (T1 runs in every variant; T6's image-capable run additionally
needs the `full` variant and `..._SUPPORTS_IMAGES=true`). Every live test is skipped, not failed,
when its configuration is absent:

```text
./gradlew :host-app:testCoreDebugUnitTest --tests "*LiveComparisonTest*"       # T1, T3, T4
./gradlew :host-app:testNativeDebugUnitTest --tests "*LiveComparisonTest*"    # T1, T2
./gradlew :host-app:testAutomationDebugUnitTest --tests "*LiveComparisonTest*" # T1, T2, T5 + T6 automation contrast
./gradlew :host-app:testFullDebugUnitTest --tests "*LiveComparisonTest*"      # T1, T2, T5, T6 + T6 contrasts
```

Set `INQUIRY_LIVE_REPORT_DIR` to choose where the reports land; when it is unset they go to
`<java.io.tmpdir>/inquiry-live-reports`. Each live run writes one report file named
`<scenario>-LIVE_ACCEPTANCE-<model>.json` containing the fixed input, expected facts, actual
tool results, the model's final summary, differences, the endpoint **host** (never the full
endpoint, path or query), declared capabilities, the model id, and started/finished timestamps.
Reports never contain credentials, Authorization headers or raw request bodies. Together the
four commands produce the six scenario logs (T1–T6), plus the separate T6 contrast logs
(`T6-nonimage`, `T6-automation`).

For T6, use the `full` variant with an image-capable real model (and
`INQUIRY_LIVE_<provider>_SUPPORTS_IMAGES=true`) and confirm it identifies the image-only status
from the fixed fixture image. The contrasts must instead report that the evidence is unavailable:
a model declared non-image (`T6-nonimage`, run for you by the full-variant command) receives no
usable image, and automation (`T6-automation`, run for you by the automation command) has no
image at all. A guessed status in either contrast is a failed difference in its report.

The model for each Task stays the one named by the corresponding
`INQUIRY_LIVE_<provider>_MODEL` environment variable, locked into the Task at submit; a follow-up
Task (as in T1) reuses the parent Task's model. Tools supply the fixed tool evidence for the
scenarios (the demo's real `search_notes` for T1 — notes plus follow-up — and fixed harness tools
mirroring the demo contracts for T2–T5; T6 is driven at the model seam with the fixture image).
