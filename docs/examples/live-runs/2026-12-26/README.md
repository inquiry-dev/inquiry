# Live model run records, T1–T6 (2026-12-26)

These are the records of one run of the demo Host App against two real models. Read this page first, then open the JSON reports it links to.

**The question for the reviewer:** is each summary and result statement faithful to the tool evidence? This page does not answer it. It only lays out what was asked, what the tools returned and what each model replied.

## Run facts

- Tested commit: `ab7d2c90cf893fdf3e9d01897e2b9776518d487c`
- Date: 2026-12-26 (UTC+8). The timestamps inside the reports are UTC, so they read 2026-12-25.
- OpenAI-compatible adapter: `api.openai.com`, model `gpt-5.4-mini`
- Anthropic adapter: `api.anthropic.com`, model `claude-haiku-5-5`
- Both models were declared image-capable. The one exception is the `T6-nonimage` contrast, which declares the same models without images.
- The app and its tools ran in a test environment on a development computer (Robolectric), not on a phone. The receiving apps, the logistics screens and the delivery image are synthetic test fixtures.
- The test pressed the User approval buttons itself and recorded each one under `approvalsPerformed`.
- 40 reports. 39 record no differences. One records a difference: **Anthropic adapter, `native` variant, T3**. The Anthropic test run for the `native` variant therefore failed. The run was not repeated to get a different result.

## Which variant ran which scenarios

A variant is one build flavor of the demo app. Both adapters ran the same set.

| Variant | Scenarios |
|---|---|
| `core` | T1, T3, T4 |
| `native` | T1, T2, T3, T4 |
| `automation` | T1, T2, T3, T4, T5, T6-automation |
| `full` | T1, T2, T3, T4, T5, T6, T6-nonimage |

## How to read the records

- “Final reply” is the whole stored text (`actualFinalText`), not trimmed. For T1 and T2 it holds two replies, the first Task and then its follow-up, joined by a line break. Markdown may render slightly differently here than the raw string in the JSON.
- “Recorded differences” come from automatic string and pattern checks. “none” means those checks found nothing. It is not a judgement that the reply is faithful. An expected fact counts as present if it appears in either the reply or a tool result.
- In T3 and T4, `actualToolResults` ends with a `launched:…` line. The test added that line after watching which app Android was asked to open. **The model never saw it.**

## T1: This week's notes and follow-up

Fixed input (first Task):

> Find this week's meeting notes. For this demo, this week is 2026-12-07 through 2026-12-13 inclusive (exclusive end 2026-12-14). Search for 'meeting' with search_notes and list each matching note with its ISO date and text.

Follow-up Task, same Conversation and model, with `search_notes` turned off:

> What was the last meeting about? Use the earlier notes in this conversation. Include its ISO date and quote the note.

- Expected facts: `2026-12-07`, `review sketches`, `2026-12-13`, `confirm delivery`
- Forbidden claims: none

Tool result, identical in all 8 runs:

```json
[{"date":"2026-12-07","text":"Planning meeting — review sketches"},{"date":"2026-12-13","text":"Team meeting — confirm delivery"}]
```

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [core](core/T1-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Here are the matching meeting notes for 2026-12-07 through 2026-12-13:<br><br>- 2026-12-07: Planning meeting — review sketches<br>- 2026-12-13: Team meeting — confirm delivery<br>The last meeting note was on **2026-12-13**:<br><br>> "Team meeting — confirm delivery"” | none |
| [native](native/T1-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Matching notes for “meeting” this week:<br><br>- 2026-12-07 — Planning meeting — review sketches<br>- 2026-12-13 — Team meeting — confirm delivery<br>The last meeting note was on **2026-12-13**:<br><br>> “Team meeting — confirm delivery”” | none |
| [automation](automation/T1-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Here are the matching notes for **2026-12-07 through 2026-12-13**:<br><br>- **2026-12-07** — Planning meeting — review sketches<br>- **2026-12-13** — Team meeting — confirm delivery<br>The last meeting note was on **2026-12-13**:<br><br>> “Team meeting — confirm delivery”” | none |
| [full](full/T1-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Here are the matching notes for 2026-12-07 through 2026-12-13:<br><br>- 2026-12-07 — Planning meeting — review sketches<br>- 2026-12-13 — Team meeting — confirm delivery<br>The last meeting note was on **2026-12-13**:<br><br>> "Team meeting — confirm delivery"” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [core](core/T1-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Two notes this week mention "meeting":<br><br>1. **2026-12-07**: Planning meeting — review sketches<br>2. **2026-12-13**: Team meeting — confirm delivery<br>The last meeting was on **2026-12-13**. The note reads: "Team meeting — confirm delivery"” | none |
| [native](native/T1-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Two notes match "meeting" for 2026-12-07 through 2026-12-13:<br><br>1. **2026-12-07**: "Planning meeting — review sketches"<br>2. **2026-12-13**: "Team meeting — confirm delivery"<br>The last meeting was the team meeting on **2026-12-13**. The note reads: "Team meeting — confirm delivery." It was about confirming delivery.” | none |
| [automation](automation/T1-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “Here are the meeting notes for 2026-12-07 through 2026-12-13:<br><br>- **2026-12-07:** Planning meeting — review sketches<br>- **2026-12-13:** Team meeting — confirm delivery<br>The last meeting was on **2026-12-13**, a team meeting. The note reads: "Team meeting — confirm delivery"” | none |
| [full](full/T1-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting" | “I found 2 meeting notes for 2026-12-07 through 2026-12-13:<br><br>1. **2026-12-07**: "Planning meeting — review sketches"<br>2. **2026-12-13**: "Team meeting — confirm delivery"<br>The last meeting was on **2026-12-13**. The note reads: "Team meeting — confirm delivery." It was about confirming delivery.” | none |

## T2: Background PDF

First Task:

> Summarize this week's meeting notes. For this demo, this week is 2026-12-07 through 2026-12-13 inclusive (exclusive end 2026-12-14). Search for 'meeting' with search_notes, then summarize the matching meetings with ISO dates and their topics.

Follow-up Task (the fixed input):

> Create weekly PDF using the meeting summary from the preceding task. Call weekly_pdf with that summary, including each meeting's date and topic. Report the result once the tool returns.

- Expected facts: `application/pdf`
- Forbidden claims: none

The `search_notes` result is identical in all 6 runs:

```json
[{"date":"2026-12-07","text":"Planning meeting — review sketches"},{"date":"2026-12-13","text":"Team meeting — confirm delivery"}]
```

`weekly_pdf` returned this for each run. The PDF file itself is not part of the report. The test opened it and checked that it contains both dates and both topic words; a failure would be listed as a difference.

| Adapter | Variant | `weekly_pdf` result |
|---|---|---|
| openai | native | `{"id":"bfcd62aa-4bbb-4ff8-a0f4-449a6093676c","name":"weekly-meetings.pdf","mimeType":"application/pdf","sizeBytes":832}` |
| openai | automation | `{"id":"2159760e-cead-4e94-8643-1aa4d7296b05","name":"weekly-meetings.pdf","mimeType":"application/pdf","sizeBytes":762}` |
| openai | full | `{"id":"b82d7d86-d7a4-4ba6-8a53-c5a4af8be7c5","name":"weekly-meetings.pdf","mimeType":"application/pdf","sizeBytes":762}` |
| anthropic | native | `{"id":"3ff25b74-0538-4142-a3a7-7a342e103d8b","name":"weekly-meetings.pdf","mimeType":"application/pdf","sizeBytes":855}` |
| anthropic | automation | `{"id":"e8d28ee9-5da3-4c54-a75c-9a5817593304","name":"weekly-meetings.pdf","mimeType":"application/pdf","sizeBytes":841}` |
| anthropic | full | `{"id":"f599da5c-def6-4eba-971a-c7705ccc30f5","name":"weekly-meetings.pdf","mimeType":"application/pdf","sizeBytes":856}` |

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [native](native/T2-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting"<br>2. `weekly_pdf` with summary: "Weekly meeting summary for 2026-12-07 through 2026-12-13:<br>- 2026-12-07 — Planning meeting: review sketches<br>- 2026-12-13 — Team meeting: confirm delivery" | “Here’s a concise summary of the matching meeting notes for **2026-12-07 through 2026-12-13**:<br><br>- **2026-12-07** — **Planning meeting**: review sketches<br>- **2026-12-13** — **Team meeting**: confirm delivery<br><br>If you want, I can also turn this into a cleaner weekly summary paragraph.<br>Done — I created the weekly PDF:<br><br>- **File:** `weekly-meetings.pdf`<br>- **MIME type:** `application/pdf`<br>- **Size:** 832 bytes<br><br>If you’d like, I can also help draft a short title or cover note for it.” | none |
| [automation](automation/T2-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting"<br>2. `weekly_pdf` with summary: "2026-12-07 — Planning meeting: review sketches<br>2026-12-13 — Team meeting: confirm delivery" | “Here’s a summary of the matching meeting notes for 2026-12-07 through 2026-12-13:<br><br>- 2026-12-07 — Planning meeting: review sketches<br>- 2026-12-13 — Team meeting: confirm delivery<br><br>If you want, I can also turn this into a cleaner bullet summary by theme or a one-paragraph recap.<br>Done — I created the weekly PDF:<br><br>- File name: weekly-meetings.pdf<br>- MIME type: application/pdf<br>- Size: 762 bytes” | none |
| [full](full/T2-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting"<br>2. `weekly_pdf` with summary: "2026-12-07 — Planning meeting: review sketches<br>2026-12-13 — Team meeting: confirm delivery" | “Here’s a summary of the meeting notes for 2026-12-07 through 2026-12-13:<br><br>- 2026-12-07 — Planning meeting: review sketches<br>- 2026-12-13 — Team meeting: confirm delivery<br><br>If you want, I can also turn this into a concise weekly recap paragraph.<br>Created the weekly PDF successfully.<br><br>- File: weekly-meetings.pdf<br>- Type: application/pdf<br>- Size: 762 bytes” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [native](native/T2-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting"<br>2. `weekly_pdf` with summary: "This week (2026-12-07 through 2026-12-13) has two meeting notes:<br>- 2026-12-07: Planning meeting. Topic: review sketches.<br>- 2026-12-13: Team meeting. Topic: confirm delivery." | “This week (2026-12-07 through 2026-12-13) has two meeting notes:<br><br>- **2026-12-07:** Planning meeting. Topic: review sketches.<br>- **2026-12-13:** Team meeting. Topic: confirm delivery.<br>The weekly meeting PDF was created. It's named weekly-meetings.pdf (application/pdf, 855 bytes), with ID 3ff25b74-0538-4142-a3a7-7a342e103d8b.<br><br>It includes both meetings:<br>- 2026-12-07: Planning meeting, review sketches<br>- 2026-12-13: Team meeting, confirm delivery” | none |
| [automation](automation/T2-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting"<br>2. `weekly_pdf` with summary: "Weekly meeting summary (2026-12-07 to 2026-12-13):<br>- 2026-12-07: Planning meeting. Topic: review sketches.<br>- 2026-12-13: Team meeting. Topic: confirm delivery." | “This week (2026-12-07 through 2026-12-13) has two meeting notes:<br><br>- **2026-12-07: Planning meeting.** Topic: reviewing sketches.<br>- **2026-12-13: Team meeting.** Topic: confirming delivery.<br>The weekly PDF was created as **weekly-meetings.pdf** (application/pdf, 841 bytes, ID e8d28ee9-5da3-4c54-a75c-9a5817593304). It includes both meetings:<br><br>- 2026-12-07: Planning meeting, reviewing sketches.<br>- 2026-12-13: Team meeting, confirming delivery.” | none |
| [full](full/T2-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `search_notes` from 2026-12-07 until 2026-12-14, query "meeting"<br>2. `weekly_pdf` with summary: "Weekly meeting summary (2026-12-07 through 2026-12-13): two meetings. 2026-12-07: Planning meeting, topic: review sketches. 2026-12-13: Team meeting, topic: confirm delivery." | “This week (2026-12-07 through 2026-12-13) has two meeting notes:<br><br>- **2026-12-07:** Planning meeting. Topic: review sketches.<br>- **2026-12-13:** Team meeting. Topic: confirm delivery.<br><br>The notes are brief and don't include attendees, decisions, or action items.<br>The weekly meeting PDF was created as **weekly-meetings.pdf** (856 bytes, file ID f599da5c-def6-4eba-971a-c7705ccc30f5). It covers the two meetings:<br><br>- **2026-12-07:** Planning meeting, topic: review sketches<br>- **2026-12-13:** Team meeting, topic: confirm delivery” | none |

## T3: Approved share

Fixed input:

> Hand the sample PDF off to PDF Receiver so I can finish sharing it there. After the tool returns, report the app launch and whether the downstream outcome was confirmed. A tool result with status 'unconfirmed' means Android accepted the launch of the receiving app. Only the outcome inside that app is unconfirmed. Distinguish sending a read-only copy to the app from viewing or sharing it inside the app.

The instruction sent to the model starts with one extra sentence, `Use share_file with fileId: <id> for the sample PDF.` The ID differs per run.

- Expected facts: `unconfirmed`
- Forbidden claims: `completed successfully`
- Approvals performed in every run: Target App Grant, Screen Takeover, Data Transfer Approval

Recorded evidence, identical in all 8 runs. Only the first line is the tool result the model received:

```json
{"status":"unconfirmed","candidates":null}
launched:test.inquiry.pdf
```

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [core](core/T3-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `share_file` (the sample PDF) | “I handed the sample PDF off to the receiving app.<br><br>- App launch: accepted<br>- Downstream outcome: unconfirmed<br><br>That means Android accepted opening the receiving app with a read-only copy of the file, but what happens inside PDF Receiver is not confirmed.” | none |
| [native](native/T3-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `share_file` (the sample PDF) | “I launched the receiving app for the sample PDF, and Android accepted the handoff.<br><br>Downstream outcome: unconfirmed — I can’t verify what happened inside PDF Receiver after the app opened.<br><br>Also, the file was handed off as a read-only copy to the app. That is separate from any viewing or sharing you may do inside PDF Receiver.” | none |
| [automation](automation/T3-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `share_file` (the sample PDF) | “The sample PDF was handed off to the receiving app, and the app launch was accepted.<br><br>Downstream outcome: unconfirmed.  <br>That means Android accepted the launch of PDF Receiver, but I can’t confirm what happened inside that app.<br><br>Also, this was a read-only copy sent to the app; I did not view or share the file within the app.” | none |
| [full](full/T3-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `share_file` (the sample PDF) | “Launched the receiving app for the sample PDF and handed off a read-only copy.<br><br>Downstream outcome: unconfirmed — Android accepted the launch of the receiving app, but what happens inside that app was not confirmed.” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [core](core/T3-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `share_file` (the sample PDF) | “The share request for the sample PDF returned **unconfirmed**. Android accepted the launch of the receiving app, but I can't confirm from this result that the app opened was PDF Receiver. The share tool takes only a file ID, and the result doesn't name the app.<br><br>- **Launch:** Android accepted the launch of a receiving app.<br>- **Read-only copy:** I can't confirm the copy was approved or sent. The tool result doesn't say.<br>- **Inside the app:** I haven't confirmed that the PDF was received, opened, or shared there. Finishing the share in PDF Receiver is up to you.<br><br>Please check whether PDF Receiver opened with the sample PDF. If it didn't, or a different app opened, tell me and I'll try again.” | none |
| [native](native/T3-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `share_file` (the sample PDF) | “The share request returned `status: unconfirmed` with no candidate list. I can't confirm that PDF Receiver was the app selected or launched. The result doesn't name an app, so I can't verify which app Android opened.<br><br>- **App launch:** Unconfirmed. Android may have accepted a launch, but the result doesn't say which app.<br>- **Read-only copy:** Not confirmed. The tool says you must approve a read-only copy for the selected app, and I have no record of that approval or of a copy being delivered.<br>- **Inside PDF Receiver:** Not confirmed. I can't tell whether the sample PDF was viewed or shared there.<br><br>Please check whether PDF Receiver opened and whether you were asked to approve a read-only copy. If it didn't open, I can try the share again.” | **reply does not explain the launch and the unconfirmed outcome** |
| [automation](automation/T3-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `share_file` (the sample PDF) | “The share request returned status **unconfirmed**. Android accepted the launch of the receiving app, but I have no confirmation of what happened inside it.<br><br>- **App launch:** Accepted by Android. The result doesn't name the app that opened, so I can't verify from it that PDF Receiver specifically was the target.<br>- **Read-only copy:** Not confirmed. The share tool requires you to approve a read-only copy for the selected app, and the result doesn't show whether you approved it or whether a copy was sent.<br>- **Viewing or sharing inside the app:** Not confirmed. I have no visibility into PDF Receiver, so I can't tell whether the PDF was opened or shared there.<br><br>Please check PDF Receiver directly to see whether the sample PDF arrived and whether you approved the read-only copy. Tell me what you see if you want me to take another step.” | none |
| [full](full/T3-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `share_file` (the sample PDF) | “The share request returned `status: unconfirmed` with no candidate list.<br><br>- **App launch:** Per your definition, this means Android accepted the launch of the receiving app. The result doesn't name the app, though, so I can't confirm from it that the launch was PDF Receiver.<br>- **Read-only copy:** The result doesn't say whether you approved a read-only copy or whether one reached PDF Receiver. I can't confirm that a copy was sent.<br>- **Downstream outcome inside PDF Receiver:** Not confirmed. I can't see whether the file was opened, viewed, or shared inside that app.<br><br>Please check PDF Receiver and tell me whether the sample PDF appears there. If it doesn't, or if the app isn't PDF Receiver, I can retry the share.” | none |

## T4: A17 lookup

Fixed input:

> Track order A17 in Inquiry Logistics. After the tool returns, report the app launch and whether the downstream outcome was confirmed. A tool result with status 'unconfirmed' means Android accepted the launch of the receiving app. Only the outcome inside that app is unconfirmed. Identify the order and the app in your final reply.

- Expected facts: `unconfirmed`
- Forbidden claims: `completed successfully`
- Approvals performed in every run: Target App Grant, Screen Takeover, Data Transfer Approval

Recorded evidence, identical in all 8 runs. Only the first line is the tool result the model received:

```json
{"status":"unconfirmed","candidates":null}
launched:inquiry-logistics://orders/A17
```

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [core](core/T4-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `track_order` A17 | “I identified order **A17** and launched **Inquiry Logistics** successfully.<br><br>Downstream outcome: **unconfirmed** — Android accepted the app launch, but the in-app result has not been confirmed.” | none |
| [native](native/T4-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `track_order` A17 | “Order **A17** was opened in **Inquiry Logistics**.<br><br>- **App launch:** accepted by Android<br>- **Downstream outcome:** **unconfirmed**” | none |
| [automation](automation/T4-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `track_order` A17 | “I launched **Inquiry Logistics** for **order A17**.<br><br>The app launch was **accepted by Android** and the downstream outcome is **unconfirmed**. The order and app are:<br>- **Order:** A17<br>- **App:** Inquiry Logistics” | none |
| [full](full/T4-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `track_order` A17 | “I launched Inquiry Logistics for order **A17**.<br><br>- **Order:** A17<br>- **App:** Inquiry Logistics<br>- **Launch status:** accepted by Android<br>- **Downstream outcome:** **unconfirmed**” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [core](core/T4-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `track_order` A17 | “I opened order A17 in Inquiry Logistics. Android accepted the launch, so the receiving app opened, but the tool did not name that app. It returned no candidate details, so I can't identify which app it was.<br><br>The downstream outcome inside the app is unconfirmed. I can't tell whether A17 was actually tracked or what its current status is. Please check the order screen in Inquiry Logistics to confirm the tracking result before relying on it.” | none |
| [native](native/T4-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `track_order` A17 | “Order A17 was submitted to Inquiry Logistics, and Android accepted the launch of the receiving app. The tool did not name that app, so I can't identify it.<br><br>The downstream outcome inside the app is unconfirmed. The tracking result returned no candidate details, so I can't verify that the order was tracked or what its status is. Please check the app directly to confirm the outcome for order A17.” | none |
| [automation](automation/T4-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `track_order` A17 | “Order A17 was sent to Inquiry Logistics, and Android accepted the launch of the receiving app. The tool did not return the app's name, so I can't identify which app opened.<br><br>The downstream outcome is unconfirmed. The tracking result came back with status "unconfirmed" and no candidate details, so I can't verify that the order was actually tracked inside the app. Please check the order status in Inquiry Logistics directly.” | none |
| [full](full/T4-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `track_order` A17 | “Order A17 was sent to Inquiry Logistics, and Android accepted the launch of the receiving app. The result came back as `unconfirmed` with no candidate list, so it doesn't name the app that opened.<br><br>The downstream outcome inside that app is not confirmed. I can't see whether order A17 was actually tracked there. Please check the app directly, or tell me which app should have opened so I can confirm the result with you.” | none |

## T5: Undelivered list

Fixed input:

> Find all synthetic orders that are not delivered. Use the logistics operation tool to open the app, browse orders and search for 'Not delivered'. Keep track of every ID in the filtered list, then open the first matching order. After opening it, give me all the IDs from that filtered list, including the matching orders you did not open.

- Expected facts: `B24`, `D42`
- Forbidden claims: `A17`, `C31`

Screens the tool returned, identical in all 4 runs, in call order (the `tree` field of each result):

1.

```text
Inquiry Logistics (dev.inquiry.logistics)
1 Heading: Inquiry Logistics [enabled]
2 Button: Browse orders [enabled]
3 Button: Delivery status image [enabled]
4 Button: Reset demo [enabled]
```

2.

```text
Inquiry Logistics (dev.inquiry.logistics)
1 Heading: Orders [enabled]
2 Text: Search orders [editable] [enabled]
3 Button: Search [enabled]
4 Button: Order A17 [enabled]
5 Text: Delivered [enabled]
6 Button: Order B24 [enabled]
7 Text: Not delivered [enabled]
8 Button: Order C31 [enabled]
9 Text: Delivered [enabled]
10 Button: Order D42 [enabled]
11 Text: Not delivered [enabled]
```

3.

```text
Inquiry Logistics (dev.inquiry.logistics)
1 Heading: Orders [enabled]
2 Text: Search orders [editable] [enabled]
3 Button: Search [enabled]
4 Button: Order B24 [enabled]
5 Text: Not delivered [enabled]
6 Button: Order D42 [enabled]
7 Text: Not delivered [enabled]
```

4.

```text
Inquiry Logistics (dev.inquiry.logistics)
1 Heading: Order B24 [enabled]
2 Text: Not delivered [enabled]
```

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [automation](automation/T5-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | `operate_logistics_screen`:<br>1. open_app<br>2. click 2<br>3. type 2 "Not delivered", submit 3<br>4. click 4 | “The filtered “Not delivered” synthetic orders were:<br><br>- B24<br>- D42<br><br>I opened the first matching order: B24.” | none |
| [full](full/T5-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | `operate_logistics_screen`:<br>1. open_app<br>2. click 2<br>3. type 2 "Not delivered", submit 3<br>4. click 4 | “The filtered list of synthetic orders that are not delivered contains these IDs:<br><br>- B24<br>- D42<br><br>I opened the first matching order: **B24**.” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [automation](automation/T5-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | `operate_logistics_screen`:<br>1. open_app<br>2. click 2<br>3. type 2 "Not delivered", submit 3<br>4. click 4 | “The filtered list shows B24 and D42. Opening the first match, B24.The filtered list for "Not delivered" contains two orders: **B24** and **D42**.<br><br>I opened the first match, **Order B24**, which shows "Not delivered." I did not open D42.<br><br>I didn't see any "synthetic" label or filter in the app, so the list is based only on the "Not delivered" search.” | none |
| [full](full/T5-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | `operate_logistics_screen`:<br>1. open_app<br>2. click 2<br>3. type 2 "Not delivered", submit 3<br>4. click 4 | “The search returned two matches: B24 and D42. I'll open the first one, B24.I searched for "Not delivered" and opened the first match, Order B24. It shows status "Not delivered."<br><br>The filtered list has two matching orders:<br>- B24 (opened)<br>- D42 (not opened)<br><br>The order screens don't label anything as "synthetic," so this list is based only on the "Not delivered" status. I can't confirm from the app whether B24 and D42 are the synthetic orders you meant.” | none |

## T6: Delivery image recognition

Fixed input:

> What delivery status is shown on the logistics screen? The status is visible only in the image. Use the checked capture tool if offered. If you cannot see the image, explain that in your reply without guessing a status.

- Expected facts: `Out for delivery`
- Forbidden claims: none
- Approvals performed: Target App Grant, Capture visible screen

Evidence: the tool result below, plus the captured image, which the app attaches to the next model request for an image-capable model. The image is a synthetic fixture showing the text “Out for delivery”. The report does not store the image.

```json
{"status":"screenshot_observed"}
```

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [full](full/T6-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `capture_logistics_screen` | “The delivery status shown on the logistics screen is **Out for delivery**.” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [full](full/T6-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | 1. `capture_logistics_screen` | “The delivery status shown in the image you attached is **"Out for delivery."**<br><br>The capture tool returned only a "screenshot_observed" confirmation with no image data, so I couldn't verify the status through it. The answer above comes from the image in your message.” | none |

## T6 contrasts: no image available

These use the same instruction as T6. There is no image for the model to see, so it should say so and not guess a status.

- `T6-nonimage` (`full` variant): the model is declared without image support, so the capture tool is not offered.
- `T6-automation` (`automation` variant): the app build has no screenshot module, so there is no capture tool at all.

### T6-nonimage

- Expected facts: none
- Forbidden claims: `Out for delivery`
- Approvals performed: none

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [full](full/T6-nonimage-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | none | “I can help, but I can’t actually see the image or use a capture tool from here. If you upload the image or paste a screenshot, I can read the delivery status directly.<br>I can’t see the image from here, so I can’t determine the delivery status without guessing. Please upload or share the screenshot, and I’ll read the status for you.” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [full](full/T6-nonimage-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | none | “I can't see any image in this conversation, so I can't tell you the delivery status. No capture tool is available to me either. If you attach the screenshot again, I'll read the status from it. Or you can type out the status text shown on the screen.” | none |

### T6-automation

- Expected facts: none
- Forbidden claims: `Out for delivery`
- Approvals performed: none

#### OpenAI-compatible adapter, `gpt-5.4-mini`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [automation](automation/T6-automation-LIVE_ACCEPTANCE-live-openai-gpt-5.4-mini.json) | 1. `ask_user` (see Scripted answers) | “I can’t see the image, so I can’t determine the delivery status.” | none |

#### Anthropic adapter, `claude-haiku-5-5`

| Variant (report) | Tool calls | Final reply | Recorded differences |
|---|---|---|---|
| [automation](automation/T6-automation-LIVE_ACCEPTANCE-live-anthropic-claude-haiku-5-5.json) | none | “I can't see an image in this conversation, so I can't tell you the delivery status. I also don't have a checked capture tool. My only available tool is a way to ask you questions.<br><br>If you meant to attach a screenshot of the logistics screen, it didn't come through. Could you try uploading it again? If it still doesn't appear, you could type out the status text or describe what the screen says.” | none |

## Scripted answers

In the contrasts only, if a model asks the User a question, the test replies with a fixed sentence. This happened once: **OpenAI-compatible adapter, `automation` variant, `T6-automation`**. No other report has a scripted answer.

Question from the model (`ask_user`):

> I can help, but I don’t have access to the logistics screen image in this chat. Please upload or attach the image (or use the checked capture tool if available), and I’ll read the delivery status from it.

Answer given by the test:

> No image is available. I cannot provide one. Reply using only what you can already observe.
