package io.github.inquirydev.openai

import io.github.inquirydev.ModelFailureWithUsage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.NetworkModelClient
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import java.io.IOException
import java.net.ProtocolException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/** OpenAI-compatible Chat Completions adapter for a model with function tool support. */
class OpenAiModelClient(
    baseUrl: String,
    private val model: String,
    override val contextWindowTokens: Int,
    override val supportsImages: Boolean = false,
    private val streaming: Boolean = true,
    private val credential: suspend () -> String,
) : ToolModelClient, NetworkModelClient {
    private val endpoint = requireNotNull(baseUrl.toHttpUrlOrNull()?.takeIf {
        it.encodedUsername.isEmpty() && it.encodedPassword.isEmpty() &&
            it.encodedQuery == null && it.encodedFragment == null
    }) { "Expected an HTTP(S) base URL without credentials, query, or fragment" }
        .newBuilder().addPathSegment("chat").addPathSegment("completions").build()

    override val requiresNetwork: Boolean = endpoint.host.let { host ->
        host != "::1" && host.trimEnd('.') != "localhost" &&
            !(host.startsWith("127.") && host.all { it.isDigit() || it == '.' })
    }

    init {
        require(model.isNotBlank()) { "Model name is required" }
        require(contextWindowTokens > 0) { "Context window must be positive" }
    }

    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        require(supportsImages || request.images.isEmpty()) { "This model does not support images" }
        val body = request.toChatBody(model, streaming).encodeToByteArray()
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return generateOnce(body, request.tools.isNotEmpty(), emit)
            } catch (failure: RetryRequest) {
                val waitMillis = failure.afterMillis ?: (250L shl retries)
                if (retries == MAX_RETRIES || waitMillis > MAX_RETRY_DELAY_MILLIS) throw failure.failure
                delay(waitMillis)
                retries++
            }
        }
    }

    private suspend fun generateOnce(
        body: ByteArray,
        offeredTools: Boolean,
        emit: suspend (ModelOutput) -> Unit,
    ): TokenUsage = coroutineScope {
        val token = try {
            credential()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw OpenAiModelException("Credential provider failed")
        }
        // Keep header validation errors from including credential material in their messages.
        if (token.isEmpty() || token.any { it !in '!'..'~' }) {
            throw OpenAiModelException("Credential provider returned an invalid token")
        }
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $token")
            .header("Accept", if (streaming) "text/event-stream" else "application/json")
            .post(object : RequestBody() {
                override fun contentType() = JSON_MEDIA_TYPE
                override fun contentLength() = body.size.toLong()
                // Retries must pass through the credential provider again, including HTTP 503.
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(body) }
            })
            .build()

        val call = http.newCall(request)
        val emissionContext = currentCoroutineContext().minusKey(Job)
        val cancelCall = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val response = try {
                    call.execute()
                } catch (_: SSLException) {
                    throw OpenAiModelException("TLS connection failed")
                } catch (_: ProtocolException) {
                    throw OpenAiModelException("Invalid HTTP response")
                } catch (_: IOException) {
                    throw RetryRequest(connectionFailure())
                }
                response.use {
                    if (!it.isSuccessful) {
                        val failure = OpenAiModelException("Model endpoint returned HTTP ${it.code}", it.code)
                        if (it.code == 429 || it.code in 500..599) {
                            throw RetryRequest(failure, retryAfterMillis(it.header("Retry-After")))
                        }
                        throw failure
                    }
                    val reply = it.body ?: throw OpenAiModelException("Missing model response body")
                    val parser = ChatReply(offeredTools, retryAfterMillis(it.header("Retry-After"))) { output ->
                        withContext(emissionContext) { emit(output) }
                    }
                    try {
                        parser.read(reply.source(), streaming)
                    } catch (failure: OpenAiModelException) {
                        failure.usage = parser.usage
                        throw failure
                    }
                }
            }
        } finally {
            cancelCall.cancel()
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_RETRIES = 2
        const val MAX_RETRY_DELAY_MILLIS = 30_000L
        val http = OkHttpClient.Builder()
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** An endpoint, transport, or configuration failure without response or credential details. */
class OpenAiModelException internal constructor(
    message: String,
    val statusCode: Int? = null,
) : Exception(message), ModelFailureWithUsage {
    override var usage: TokenUsage? = null
        internal set
}

internal class RetryRequest(val failure: OpenAiModelException, val afterMillis: Long? = null) : Exception()

internal fun connectionFailure() = OpenAiModelException("Model endpoint connection interrupted")

private fun retryAfterMillis(header: String?): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.all { it in '0'..'9' }) {
        val seconds = value.toLongOrNull() ?: Long.MAX_VALUE
        return seconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
    }
    return try {
        val retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        (retryAt.toEpochMilli() - Instant.now().toEpochMilli()).coerceAtLeast(0)
    } catch (_: DateTimeParseException) {
        null
    }
}
