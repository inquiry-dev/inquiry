# Which meeting covered delivery?

Open the offline sample with its original notes. The demo week starts on Monday, December 7, 2026, and ends on Sunday, December 13.

## Source notes

| Date | Note | Used in the summary? |
| --- | --- | --- |
| 2026-12-06 | Previous meeting — set priorities | No, before the week |
| 2026-12-07 | Planning meeting — review sketches | Yes |
| 2026-12-10 | Pick up prints | No, no mention of a meeting |
| 2026-12-13 | Team meeting — confirm delivery | Yes |
| 2026-12-14 | Next meeting — check inventory | No, after the week |

## First Task

Tap **Summarize this week's meeting notes**. The scripted Model Client calls `search_notes` with the word `meeting`, an inclusive start of December 7 and an exclusive end of December 14. It takes the topic after the dash in each matching note and keeps its date.

```text
2 meeting notes this week
2026-12-07 · review sketches
2026-12-13 · confirm delivery
```

## Follow-up

Tap **What was the last meeting about?** The earlier summary stays on screen. The reply quotes the last matching source note in full.

```text
2026-12-13 · Team meeting — confirm delivery
```

The follow-up starts a new Task in the same Conversation. It takes one model call and has search disabled. To check which notes it uses, add a December 13 note reading “New meeting — change destination” after the summary and before tapping the question. The answer still comes from the original two matches. Running a new summary includes the added note.

The sample test `weeklySummaryAndFollowUpUseTheOriginalMatchesAcrossRecreation` checks this sequence, including opening the screen again after each Task.
