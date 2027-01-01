# Live vs Scripted comparison (T1–T6)

The demo Host App can run the same fixed instructions with a Scripted Model Client or with a
Live Model Client (OpenAI-compatible or Anthropic). The model for a Task is chosen explicitly
before submit (the Host's model spinner, or `LockedModelSelection` in code). The demo writes
the adapter and an opaque fingerprint of the endpoint, model, image capability and token
limits into `TaskRequest.modelClientId`. The comparison's follow-up Tasks reuse the parent
Task's model. The Host explains why a Live option is unavailable and never silently falls
back to Scripted.

Credentials are obtained only through the adapters' existing per-request credential path
(`OpenAiModelClient` / `AnthropicModelClient` credential lambdas). The demo's
`LiveModelRegistry` holds the configuration and credential function in memory only. Credentials
are never hardcoded, logged, written to a Task, Trace or report, or persisted by the demo.

Call `LiveModelRegistry.configure` before `HostApplication.onCreate` builds the Inquiry model
map. Each registered factory keeps its endpoint and credential function together. A queued
Task continues to use its original factory if the registry changes. Rotate short-lived
credentials inside that function. To select a different configuration, register it when
building the next Inquiry instance. The Host blocks submission for an unregistered selection.
After process restart, restore the same configuration and supply a credential function before
registering models. If the saved ID is missing, including older adapter-only IDs that cannot
identify the original endpoint, resume returns `Failed(ModelClientMissing)`.

## What ships in the demo, and what is test-only

The demo's main source set contains `LiveModelRegistry`, `LockedModelSelection` and the
availability reasons shown in the Host UI.

Everything else — the T1–T6 scenario data, the comparison runner, the report writer, the
scenario executors, and the T6 image fixture — lives in the host-app **test** source sets
(`LiveComparisonHarness.kt`). Debug and release demo APKs therefore contain no
harness/fixture/report classes and no `java.awt`/`javax.imageio` references (verified by dex
scan); the T6 fixture image is rendered with Android `Bitmap` under Robolectric instead.

## What the comparison exercises

`ComparisonScenarios` (test source set) defines T1–T6 in check order with fixed instructions,
expected facts and forbidden claims. The comparisons run under Robolectric. T5 and T6
substitute fixtures for parts of the registered Android UI Operation and screenshot paths.

| ID | Scenario | Variants | Evidence collected |
|----|----------|----------|---------------------|
| T1 | This week's notes and follow-up | core, native, automation, full | Real `Notes`/`search_notes`; follow-up reuses the parent Task's locked model with `search_notes` disabled |
| T2 | Background PDF | native, automation, full | Summary Task then CREATE_WEEKLY_PDF follow-up in the same Conversation through the real native `weekly_pdf` tool (desktop JNI fixture), reusing the `WeeklyPdfTest` seam |
| T3 | Approved share | core, native, automation, full | Sample PDF registered in the Conversation, SDK `share_file` integration, real share approval flow (`UrlOpenTest` seam) |
| T4 | A17 lookup | core, native, automation, full | `OrderTrackingDemo` registration (identical `appIntegration` where a flavor stubs the demo out) handing off to a same-signed synthetic Logistics fixture; result is `unconfirmed`, never completed |
| T5 | Undelivered list | automation, full | Test Host Tools registered with `registerScreen` supply synthetic numbered trees. The model must filter the orders, open B24 and report B24 and D42. Each action requires a JSON boolean `consequential`. Earlier screens are omitted from later model requests. From an order detail, Back restores the filtered list so the model can check the IDs again. |
| T6 | Delivery image recognition | full | A test reader supplies an Android Bitmap rendered as a PNG and marked checked. The Harness exercises consent and attaches the fixture to the next image-capable model request. A Live reply can demonstrate recognition of the fixture text. |

The test records the dialogs it accepts in `approvalsPerformed`. T3 and T4 exercise
**Target App Grant** ("Grant access"), **Screen Takeover** ("Switch apps") and **Data
Transfer Approval** ("Allow once"). T6 exercises **Target App Grant** and **Capture visible
screen** ("Capture once") when an image is requested. For T3 and T4, a tool result of
`status: "unconfirmed"` means Android accepted the app launch and the outcome inside the
receiving app is unknown.
T1, T2 and the simulated T5 tools record no approvals. A handed-off result
(`unconfirmed`) must never be reported as completed. The runner flags this as a difference.

### Device checks still required

Each new report records `deviceVerified: false`. The `evidenceSource` field identifies
the test setup independently of the Model Client. This distinction also applies when
reading the historical Live reports, which predate these fields.

- **T5** uses `SYNTHETIC_SCREEN_TREES`. Separately run the registered UI Operation tools
  against the Logistics app on Android. Check the Target App Grant, Approval before typing
  and submitting the search, latest control numbers, pause for login without observation,
  recheck after the User continues, and actual return to the Host.
- **T6** uses `INJECTED_BITMAP_WITHOUT_OCR`. Separately verify the registered screenshot
  module on a device, including capture, all three on-device OCR checks, withholding
  sensitive or failed captures, and numbering against the same screen tree. Check the
  approved numbered image reaches a capable model and review its reply for correct
  status and source attribution. The contrasts exercise `IMAGE_CAPABILITY_DISABLED`
  and `NO_CAPTURE_TOOL`.

## Scripted verification vs real-model acceptance

These are listed separately and must not be conflated:

- **Scripted verification** (`SCRIPTED_VERIFICATION`): offline checks of the runner/selection.
- **Wiring verification** (`WIRING_VERIFICATION`): `LiveFullPathWiringTest` drives T1–T6
  through the paths above with each adapter against a local fake HTTP server. For each
  adapter it checks six reports, recorded approvals, unconfirmed hand-offs, the credential
  canary's absence from reports and request bodies, and that only the capable T6 request
  carries the image. `LiveWiringAnthropicTest` also checks on plain JVM that the Notes tool
  result reaches the second Messages request.
- **Live acceptance** (`LIVE_ACCEPTANCE`): Run the commands below against the configured model
  endpoints and review the scenario and contrast reports for fidelity to tool evidence.
  Scripted or wiring results must never be reported as Live passing, and a skipped Live test
  is not a pass. The [historical Live run](live-runs/2026-12-26/README.md) used ordinary
  T5 Host Tools that retained prior trees. Its results do not verify the current screen
  omission and boolean checks.

## Running the owner's live comparison

Supply endpoint, model and credential explicitly via the environment (never commit them).
Set the image flag only when the named model genuinely accepts images:

```text
INQUIRY_LIVE_OPENAI_ENDPOINT, INQUIRY_LIVE_OPENAI_MODEL, INQUIRY_LIVE_OPENAI_CREDENTIAL
INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES   (optional: "true" only for an image-capable model)
INQUIRY_LIVE_ANTHROPIC_ENDPOINT, INQUIRY_LIVE_ANTHROPIC_MODEL, INQUIRY_LIVE_ANTHROPIC_CREDENTIAL
INQUIRY_LIVE_ANTHROPIC_SUPPORTS_IMAGES (optional: "true" only for an image-capable model)
INQUIRY_LIVE_REPORT_DIR               (common root for all variant directories)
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

To verify only T5 on both applicable variants, use the same endpoint settings
and a fresh report directory. Each configured adapter runs once per variant.
This selection does not require the T2 desktop PDF fixture.

```sh
./gradlew :host-app:testAutomationDebugUnitTest --tests '*LiveComparisonTest.live*T5WhenExplicitlyConfigured' --rerun \
          :host-app:testFullDebugUnitTest --tests '*LiveComparisonTest.live*T5WhenExplicitlyConfigured' --rerun
```

T5 keeps the fixed user request unchanged. The simulated tool describes how
to return from a detail to the filtered list. No order IDs are supplied in
that description. The fixture labels the current view and distinguishes a
pending search from an applied one. The model can record IDs it sees in its
own click explanation. Tool arguments survive screen omission. The fixture
supplies neither a row count nor the other IDs on the detail screen. Back
returns to the filtered list in this synthetic environment.

The check requires opening the first filtered match and naming every expected
ID in the final model turn. Earlier narration and tool results cannot satisfy
the reply check. Additional IDs in the fixture's letter-plus-two-digits format
are flagged as well.
Inspect the action sequence and the final text together. ID matching alone
cannot establish that a claim is accurate.

Set `INQUIRY_LIVE_REPORT_DIR` to choose the report root. The default is
`<java.io.tmpdir>/inquiry-live-reports`. All four commands can share a root. Each Live report
uses `<variant>/<scenario>-LIVE_ACCEPTANCE-<adapter>-<model>.json`. Use a fresh root to
retain repeated runs of the same variant and model. Reports include the variant, evidence
source, fixed input, Task instructions, expected facts, tool calls and results, file IDs,
the model's final summary, differences, the endpoint **host** (never the full
endpoint, path or query), declared capabilities, the model id, approvals performed, and
started/finished timestamps. Reports never contain credentials, Authorization headers or raw
request bodies. Together the four commands produce the six scenario logs (T1–T6), plus the
separate T6 contrast logs (`T6-nonimage`, `T6-automation`).

For T6, use the `full` variant with an image-capable real model (and
`INQUIRY_LIVE_<provider>_SUPPORTS_IMAGES=true`) and confirm it identifies the image-only status
from the injected fixture image. The contrasts must instead report that the evidence is unavailable:
a model declared non-image (`T6-nonimage`, run for you by the full-variant command) is not
offered the capture tool, and automation (`T6-automation`, run for you by the automation
command) has no screenshot module at all. A guessed status in either contrast is a failed
difference in its report. If a contrast model asks
a question (for example, for the image), the harness replies with a fixed "No image is
available" answer, records both under `scriptedAnswers`, and judges the final reply.

The model for each Task stays the one named by the corresponding
`INQUIRY_LIVE_<provider>_MODEL` environment variable, locked into the Task at submit; a follow-up
Task (as in T1/T2) reuses the parent Task's model.
