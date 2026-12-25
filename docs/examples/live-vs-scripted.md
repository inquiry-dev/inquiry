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

## What ships in the demo, and what is test-only

The shipped demo main source set contains only the runtime selection machinery:
`LiveModelRegistry` (in-memory endpoint/model configuration plus the per-request credential
function), `LockedModelSelection`, and the availability reasons shown in the Host UI.

Everything else — the T1–T6 scenario data, the comparison runner, the report writer, the
real-tool executors, and the T6 image fixture — lives in the host-app **test** source sets
(`LiveComparisonHarness.kt`). Debug and release demo APKs therefore contain no
harness/fixture/report classes and no `java.awt`/`javax.imageio` references (verified by dex
scan); the T6 fixture image is rendered with Android `Bitmap` under Robolectric instead.

## Fixed scenarios and real tool paths

`ComparisonScenarios` (test source set) defines T1–T6 in check order with fixed instructions,
expected facts and forbidden claims. Each scenario is driven through the demo's **real** tool
registrations and Task path — the same seams the existing Robolectric suites exercise — with
**only the Model Client swapped** (Scripted vs Live selection):

| ID | Scenario | Variants | Real path exercised |
|----|----------|----------|---------------------|
| T1 | This week's notes and follow-up | core, native, automation, full | Real `Notes`/`search_notes`; follow-up reuses the parent Task's locked model with `search_notes` disabled |
| T2 | Background PDF | native, automation, full | Summary Task then CREATE_WEEKLY_PDF follow-up in the same Conversation through the real native `weekly_pdf` tool (desktop JNI fixture), reusing the `WeeklyPdfTest` seam |
| T3 | Approved share | core, native, automation, full | Sample PDF registered in the Conversation, SDK `share_file` integration, real share approval flow (`UrlOpenTest` seam) |
| T4 | A17 lookup | core, native, automation, full | `OrderTrackingDemo` registration (identical `appIntegration` where a flavor stubs the demo out) handing off to a same-signed synthetic Logistics fixture; result is `unconfirmed`, never completed |
| T5 | Undelivered list | automation, full | `read_logistics_screen`/`operate_logistics_screen` demo tools backed by the synthetic Logistics fixture trees (`LogisticsDemoModelTest` seam), driven through the Task path |
| T6 | Delivery image recognition | full | Full Task path through the checked screenshot tool against the synthetic delivery-image fixture (`CheckedScreenshotAttachmentTest` seam): the checked image is attached to the next model request only for an image-capable selection |

Approvals the test performs automatically (recorded per scenario as `approvalsPerformed` in the
report): **Target App Grant** ("Grant access"), **Screen Takeover** ("Switch apps"), **Data
Transfer Approval** ("Allow once") for T3/T4 handoffs, and **Capture visible screen**
("Capture once") for T6. For T3 and T4, a tool result of
`status: "unconfirmed"` means Android accepted the app launch and the outcome inside the
receiving app is unknown.
T1, T2 and T5 host-tool steps need no User approval in these seams, so
their reports record none. A handed-off result (`unconfirmed`) must never be reported as
completed; the runner flags it as a difference.

`ComparisonRunner` emits a report per scenario: fixed input, expected facts, actual final text
and tool results, file IDs, approvals performed, differences (missing facts, forbidden claims,
handed-off-reported-as-completed), endpoint host, declared capabilities, model ID, and
started/finished timestamps. `LiveReportWriter` writes one redacted report file per run, with
the endpoint reduced to its host and any header-shaped secret stripped.

## Scripted verification vs real-model acceptance

These are listed separately and must not be conflated:

- **Scripted verification** (`SCRIPTED_VERIFICATION`): offline checks of the runner/selection.
- **Wiring verification** (`WIRING_VERIFICATION`): `LiveFullPathWiringTest` drives T1–T6
  through the real demo tools with each adapter against a local fake HTTP server. For each
  adapter it checks six reports, recorded approvals, unconfirmed hand-offs, the credential
  canary's absence from reports and request bodies, and that only the capable T6 request
  carries the image. `LiveWiringAnthropicTest` also checks on plain JVM that the Notes tool
  result reaches the second Messages request.
- **Live acceptance** (`LIVE_ACCEPTANCE`): Run the commands below against the configured model
  endpoints and review the scenario and contrast reports for fidelity to tool evidence.
  Scripted or wiring results must never be reported as Live passing, and a skipped Live test
  is not a pass. Records from a real-model run are in
  [live-runs/2026-12-26](live-runs/2026-12-26/README.md).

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
needs the `full` variant and `..._SUPPORTS_IMAGES=true`; T2 additionally needs the desktop
native PDF fixture on `java.library.path` via `-PfixtureNativeLibraryPath=...`). Every live test
is skipped, not failed, when its configuration is absent:

```text
./gradlew :host-app:testCoreDebugUnitTest --tests "*LiveComparisonTest*"       # T1, T3, T4
./gradlew :host-app:testNativeDebugUnitTest --tests "*LiveComparisonTest*"     # T1, T2, T3, T4
./gradlew :host-app:testAutomationDebugUnitTest --tests "*LiveComparisonTest*" # T1, T2, T3, T4, T5 + T6-automation contrast
./gradlew :host-app:testFullDebugUnitTest --tests "*LiveComparisonTest*"       # T1–T6 + T6-nonimage contrast
```

Set `INQUIRY_LIVE_REPORT_DIR` to choose where the reports land; when it is unset they go to
`<java.io.tmpdir>/inquiry-live-reports`. Each live run writes one report file named
`<scenario>-LIVE_ACCEPTANCE-<adapter>-<model>.json` containing the fixed input, Task instructions,
expected facts, tool calls and results, the model's final summary, differences, the endpoint **host** (never the full
endpoint, path or query), declared capabilities, the model id, approvals performed, and
started/finished timestamps. Reports never contain credentials, Authorization headers or raw
request bodies. Together the four commands produce the six scenario logs (T1–T6), plus the
separate T6 contrast logs (`T6-nonimage`, `T6-automation`).

For T6, use the `full` variant with an image-capable real model (and
`INQUIRY_LIVE_<provider>_SUPPORTS_IMAGES=true`) and confirm it identifies the image-only status
from the checked screenshot. The contrasts must instead report that the evidence is unavailable:
a model declared non-image (`T6-nonimage`, run for you by the full-variant command) is not
offered the capture tool, and automation (`T6-automation`, run for you by the automation
command) has no screenshot module at all. A guessed status in either contrast is a failed
difference in its report. If a contrast model asks
a question (for example, for the image), the harness replies with a fixed "No image is
available" answer, records both under `scriptedAnswers`, and judges the final reply.

The model for each Task stays the one named by the corresponding
`INQUIRY_LIVE_<provider>_MODEL` environment variable, locked into the Task at submit; a follow-up
Task (as in T1/T2) reuses the parent Task's model.
