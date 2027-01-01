# A follow-up is a new Task that continues a Conversation

When the User or the Developer follows up on a finished Task ("now move it to the day after"), the Harness starts a new Task that carries the earlier Task's history, rather than reopening the old one. A chain of such Tasks is a Conversation. Each Task therefore has one instruction, one end state, and its own step and token limits, its own saved record, and its own place in the queue, which keeps limits, resumption after process death, and the one-Task-at-a-time queue simple to reason about. A chat UI maps naturally onto it: one message, one Task.

## Considered Options

- **One long-lived Task per conversation**, accepting new messages after it finishes. Rejected: a Task would never clearly end, so limits, success or failure, queueing, and "only for this Task" consent would all need a second, finer unit anyway.

## Consequences

- Consent scoped to "this Task" (a Target App Grant or an Approval limited to `Task`) does not carry into a follow-up; the User is asked again.
- A Task that ends by reaching its step or token limit is not an error; continuing it is just another follow-up.
