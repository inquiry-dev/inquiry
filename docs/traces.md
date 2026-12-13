# Inspect a Task Trace

Call `inquiry.traces.get(task.id)` from a coroutine, even if no one watched the Task.
With a private `recordDirectory`, the SDK saves separate diagnostic snapshots in its
`traces` subdirectory. Without a directory, snapshots live in memory.

```kotlin
val trace = inquiry.traces.get(task.id) ?: return
val tool = trace.spans.find {
    it.operation == SpanOperation.Tool &&
        it.stepId == event.stepId &&
        it.toolCallId == trace.callKey(event.toolCallId)
}
```

Here `event` is a `TaskEvent.Tool`. Use the same lookup with a saved
`TaskStep.stepId` and one of its `toolCallIds`. A provider can supply arbitrary
text as an ID, so Trace uses a stable, Task-specific digest for that ID.
Span IDs and parent IDs are local to one Trace. A model attempt has its own
step, an attempt number starting at one, and usage when the client reported it.
Queue, retry and question waits have distinct reasons.

`inquiry.traces.observe(task.id)` emits the current snapshot and follows changes
until the Task finishes or the Trace is deleted. A slow collector can skip
intermediate snapshots. Each snapshot contains the timeline so far. Collect
in a separate coroutine and handle collector exceptions there.

A null lookup means there is no retained Trace. Check `incomplete` for gaps,
including a failed write or receiver. An open span recovered after a restart
is marked `Interrupted` with no invented end time. An interrupted handler
may already have produced an effect. Use the Task record to decide how to
proceed. Never repeat a tool solely because its Trace lacks a result.

## Time part of a Host Tool

Wrap a suspending operation in a registered handler. The block returns its
usual value and propagates failures. Nested calls keep the parent span.

```kotlin
inquiry.tools.register("count_notes", "Count notes", "{}") {
    val count = withToolSpan(ToolOperation.Database) { notes.count() }
    JsonPrimitive(count)
}
```

Choose `ToolOperation.Database` or `ToolOperation.Network`. There is no text
or attribute payload. Use short, non-sensitive identifiers for registered
tools and model clients. Trace omits unregistered tool names, instructions,
deltas, prompts, answers, arguments, results and error messages.

## Manage retention

Set `inquiry.traces.retention` at startup. Instances sharing a Task store
share its policy in this process. The SDK checks both limits on lookup and
completion. The default keeps up to 100 finished Tasks for seven days from
completion. Rotation preserves live, queued and interrupted Tasks.

```kotlin
inquiry.traces.retention = TraceRetention(maxTasks = 20, maxAgeMillis = 86_400_000L)
inquiry.traces.retention = TraceRetention(enabled = false) // Stop collecting new Tasks.
```

Use `inquiry.traces.delete(id)` or `inquiry.traces.clear()` to remove diagnostics
without changing Task records or stopping work. Deleting a live Trace prevents
further snapshots for that Task. To remove a finished Task and its Trace
together, use `inquiry.delete(id)`. Delete a conversation's Tasks from newest to
oldest so retained follow-ups keep their history. Deleting a follow-up does
not reopen its predecessor for a new follow-up.
