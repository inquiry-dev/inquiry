package io.github.inquirydev

import kotlinx.serialization.json.JsonPrimitive

/** Project the saved turns into a request. Never replace the records or feed excerpts back into tools. */
internal fun ModelRequest.fitContext(window: Int, previous: TokenUsage): ModelRequest {
    require(window > 0)
    val exchanges = conversation.flatMap { turn -> turn.steps.flatMap { it.exchanges } } + history
    val latestScreen = exchanges.lastOrNull { it.result.screen && it.result.value != null }
    // Use the most recent call's usage, not cumulative Task billing. Estimate new requests
    // (including a follow-up on a different model) at roughly four UTF-8 bytes per token.
    val threshold = (window.toLong() * 4 + 4) / 5
    val summarize = window != Int.MAX_VALUE &&
        (previous.inputTokens >= threshold - previous.outputTokens || estimatedBytes(exchanges) >= threshold * 4)
    val limit = (window / 2).coerceIn(128, 4096)

    fun project(exchange: ToolExchange, old: Boolean): ToolExchange {
        val result = exchange.result
        if (result.screen && result.value != null) {
            if (exchange === latestScreen) return exchange
            return exchange.copy(result = result.copy(value = null, format = ToolResult.Format.ScreenOmitted))
        }
        val text = result.error ?: result.value?.let { (it as? JsonPrimitive)?.content ?: it.toString() }
            ?: return exchange
        val compact = summarize && old
        if (!compact && text.length <= limit) return exchange
        val excerpt = if (compact) text.summary(minOf(160, limit)) else text.prefix(limit)
        val format = if (compact) ToolResult.Format.Summary else ToolResult.Format.Truncated
        val projected = if (result.error != null) result.copy(error = excerpt, format = format)
            else result.copy(value = JsonPrimitive(excerpt), format = format)
        return exchange.copy(result = projected)
    }

    return copy(
        history = history.mapIndexed { index, exchange -> project(exchange, index < history.lastIndex) },
        conversation = conversation.map { turn ->
            turn.copy(steps = turn.steps.map { step ->
                step.copy(
                    text = if (summarize) step.text.summary(240) else step.text,
                    exchanges = step.exchanges.map { project(it, old = true) },
                    summarized = summarize,
                )
            })
        },
    )
}

private fun ModelRequest.estimatedBytes(exchanges: List<ToolExchange>): Long {
    fun String.bytes() = toByteArray().size.toLong()
    return systemInstruction.bytes() + instruction.bytes() + (externalDataBlock?.bytes() ?: 0L) +
        tools.sumOf { it.name.bytes() + it.description.bytes() + it.schema.bytes() } +
        conversation.sumOf { turn ->
            turn.instruction.bytes() + (turn.externalDataBlock?.bytes() ?: 0L) + turn.steps.sumOf { step ->
                step.text.bytes() + step.remainingAnswers.sumOf { it.text.bytes() }
            }
        } +
        exchanges.sumOf {
            it.call.name.bytes() + it.call.arguments.bytes() +
                (it.result.error ?: it.result.value.toString()).bytes() + (it.userAnswer?.text?.bytes() ?: 0L)
        }
}

// Extract the lead sentence without asking a model to reinterpret an untrusted source.
private fun String.summary(limit: Int): String {
    val excerpt = prefix(limit)
    val end = excerpt.indexOfAny(charArrayOf('.', '!', '?', '\n', '。', '！', '？'))
    return if (end >= 0) excerpt.take(end + 1).trimEnd() else excerpt
}

private fun String.prefix(limit: Int): String =
    if (length <= limit) this else take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit)
