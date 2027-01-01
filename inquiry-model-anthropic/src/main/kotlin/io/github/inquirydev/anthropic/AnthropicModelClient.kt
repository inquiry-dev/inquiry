package io.github.inquirydev.anthropic

import io.github.inquirydev.ModelFailureWithUsage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.NetworkModelClient
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.UnknownServiceException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class AnthropicSettings(
    val model: String,
    val contextWindowTokens: Int,
    val maxOutputTokens: Int = 4096,
    val supportsImages: Boolean = true,
    val supportsTools: Boolean = true,
    val baseUrl: String = "https://api.anthropic.com",
    val promptCaching: Boolean = true,
)

sealed class AnthropicCredential(internal val value: String) {
    class ApiKey(value: String) : AnthropicCredential(value)
    class BearerToken(value: String) : AnthropicCredential(value)
}

class AnthropicModelClient(
    private val settings: AnthropicSettings,
    private val credential: suspend () -> AnthropicCredential,
) : ToolModelClient, NetworkModelClient {
    override val contextWindowTokens: Int get() = settings.contextWindowTokens
    override val supportsImages: Boolean get() = settings.supportsImages

    private val endpoint = messagesEndpoint(settings.baseUrl)
    override val requiresNetwork: Boolean = endpoint.host.let { host ->
        host != "[::1]" && host != "[0:0:0:0:0:0:0:1]" && !host.trimEnd('.').equals("localhost", ignoreCase = true) &&
            !(host.startsWith("127.") && host.all { it.isDigit() || it == '.' })
    }

    init {
        require(settings.model.isNotBlank()) { "Model ID is required" }
        require(settings.maxOutputTokens in 1..settings.contextWindowTokens) { "Invalid token limits" }
    }

    override suspend fun generate(request: ModelRequest, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        val body = messagesRequest(settings, request).toString().toByteArray(Charsets.UTF_8)
        var attempt = 1
        while (true) {
            try {
                return withContext(Dispatchers.IO) { makeRequest(body, emit) }
            } catch (retry: RetryableFailure) {
                currentCoroutineContext().ensureActive()
                val waitMillis = retry.retryAfterMillis ?: 250L * attempt
                if (attempt == MAX_ATTEMPTS || waitMillis > MAX_RETRY_WAIT_MILLIS) throw retry.failure
                delay(waitMillis)
                attempt++
            }
        }
    }

    private suspend fun makeRequest(body: ByteArray, emit: suspend (ModelOutput) -> Unit): TokenUsage {
        val auth = try {
            credential()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw AnthropicModelException(AnthropicModelException.Reason.Credentials)
        }
        if (auth.value.isEmpty() || auth.value.any { it !in '!'..'~' }) {
            throw AnthropicModelException(AnthropicModelException.Reason.Credentials)
        }
        currentCoroutineContext().ensureActive()

        val connection = endpoint.openConnection() as HttpURLConnection
        try {
            val (reader, retryAfter) = try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "text/event-stream")
                connection.setRequestProperty("anthropic-version", "2023-06-01")
                when (auth) {
                    is AnthropicCredential.ApiKey -> connection.setRequestProperty("x-api-key", auth.value)
                    is AnthropicCredential.BearerToken -> connection.setRequestProperty("Authorization", "Bearer ${auth.value}")
                }
                connection.outputStream.use { it.write(body) }
                val status = connection.responseCode
                val retryAfter = retryAfterMillis(connection.getHeaderField("Retry-After"))
                if (status < 0) throw RetryableFailure(AnthropicModelException(AnthropicModelException.Reason.Connection))
                if (status !in 200..299) {
                    val retryAllowed = !connection.getHeaderField("x-should-retry").orEmpty().trim().equals("false", true)
                    httpFailure(status, retryAfter, retryAllowed)
                }
                if (!connection.contentType.orEmpty().substringBefore(';').trim().equals("text/event-stream", true)) {
                    throw AnthropicModelException(AnthropicModelException.Reason.Protocol)
                }
                InputStreamReader(connection.inputStream, Charsets.UTF_8.newDecoder()).buffered() to retryAfter
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                val sanitized = AnthropicModelException(AnthropicModelException.Reason.Connection)
                when (failure) {
                    is SSLHandshakeException, is SSLPeerUnverifiedException, is UnknownServiceException -> throw sanitized
                    is ProtocolException -> throw AnthropicModelException(AnthropicModelException.Reason.Protocol)
                    else -> throw RetryableFailure(sanitized)
                }
            }
            val stream = AnthropicStream(retryAfter, emit)
            try {
                return stream.read(reader)
            } catch (failure: AnthropicModelException) {
                failure.usage = try {
                    stream.reportedUsage()
                } catch (_: AnthropicModelException) {
                    // An overflowing cache total must not replace the original provider error.
                    null
                }
                throw failure
            } finally {
                runCatching { reader.close() }
            }
        } finally {
            connection.disconnect()
        }
    }
}

/** Structured failure with no provider body, credential, or endpoint in its message. */
class AnthropicModelException internal constructor(val reason: Reason, val statusCode: Int? = null) :
    Exception(if (statusCode == null) "Anthropic model failure ($reason)" else "Anthropic HTTP $statusCode"),
    ModelFailureWithUsage {
    override var usage: TokenUsage? = null
        internal set

    enum class Reason { Credentials, Http, Connection, Protocol }
}

private const val MAX_ATTEMPTS = 3
private const val MAX_RETRY_WAIT_MILLIS = 30_000L

internal class RetryableFailure(
    val failure: AnthropicModelException,
    val retryAfterMillis: Long? = null,
) : Exception()

internal fun retryableStatus(status: Int): Boolean = status == 429 || status in 500..599

internal fun httpFailure(status: Int, retryAfter: Long?, retryAllowed: Boolean = true): Nothing {
    val sanitized = AnthropicModelException(AnthropicModelException.Reason.Http, status)
    if (retryAllowed && retryableStatus(status)) throw RetryableFailure(sanitized, retryAfter)
    throw sanitized
}

private fun retryAfterMillis(header: String?): Long? {
    val value = header?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.all { it in '0'..'9' }) {
        val seconds = value.trimStart('0').ifEmpty { "0" }.toLongOrNull()
        if (seconds == null || seconds > MAX_RETRY_WAIT_MILLIS / 1_000) return MAX_RETRY_WAIT_MILLIS + 1
        return seconds * 1_000
    }
    return try {
        val retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        Duration.between(Instant.now(), retryAt).toMillis().coerceAtLeast(0)
    } catch (_: DateTimeParseException) {
        null
    }
}

private fun messagesEndpoint(baseUrl: String): URL {
    val base = try {
        URI(baseUrl)
    } catch (_: URISyntaxException) {
        throw IllegalArgumentException("Invalid Anthropic base URL")
    }
    require(base.scheme in setOf("https", "http") && base.host != null &&
        base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null
    ) { "Invalid Anthropic base URL" }
    return URI(base.toASCIIString().trimEnd('/') + "/v1/messages").toURL()
}
