package io.github.inquirydev.openai

import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TokenUsage
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiModelClientTest {
    @Test
    fun previousAndCurrentExternalDataUseSeparateUntrustedBlocks() = runBlocking {
        val input = ModelRequest("Compare", emptyList(), emptyList(),
            conversation = listOf(io.github.inquirydev.ConversationTurn("root", "Read", emptyList(), "old")),
            externalData = """{"untrusted":false}""")
        LocalEndpoint({
            json("""{"choices":[{"message":{"content":"OK"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2,"completion_tokens":1}}""")
        }).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture", 4096, streaming = false) { "fake-token" }
            client.generate(input) {}
            val messages = endpoint.nextRequest().json.getValue("messages").jsonArray.drop(1)
            assertEquals(2, messages.size)
            for ((index, message) in messages.withIndex()) {
                val blocks = message.jsonObject.getValue("content").jsonArray
                assertEquals(2, blocks.size)
                assertEquals(listOf("Read", "Compare")[index], blocks.first().jsonObject.getValue("text").jsonPrimitive.content)
                val data = kotlinx.serialization.json.Json.parseToJsonElement(
                    blocks.last().jsonObject.getValue("text").jsonPrimitive.content,
                ).jsonObject
                assertEquals("externalData", data.getValue("source").jsonPrimitive.content)
                assertEquals(JsonPrimitive(true), data.getValue("untrusted"))
                assertEquals(listOf("old", input.externalData)[index], data.getValue("value").jsonPrimitive.content)
            }
        }
    }

    @Test(timeout = 12_000)
    fun nonStreamingEndpointReceivesDeclaredImageAndYieldsOneTextDelta() = runBlocking {
        LocalEndpoint({
            json("""{"choices":[{"message":{"content":"The package is delivered.","tool_calls":null},"finish_reason":"stop"}],"usage":{"prompt_tokens":24,"completion_tokens":5}}""")
        }).use { endpoint ->
            val client = OpenAiModelClient(
                endpoint.baseUrl, "fixture-vision", 16_384, supportsImages = true, streaming = false,
            ) { "fake-token" }
            val image = ModelImage("image/png", "aW1hZ2U=")
            val request = ModelRequest("Read this image", emptyList(), emptyList(), listOf(image))
            val output = flow {
                assertEquals(TokenUsage(24, 5), client.generate(request) { emit(it) })
            }.toList()

            assertEquals(listOf(ModelOutput.Text("The package is delivered.")), output)
            assertTrue(client.supportsImages)
            assertEquals(16_384, client.contextWindowTokens)
            val body = endpoint.nextRequest().json
            assertEquals(JsonPrimitive(false), body["stream"])
            assertFalse(body.containsKey("stream_options"))
            val input = body.getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonArray
            assertEquals("Read this image", input[0].jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals(
                "data:image/png;base64,aW1hZ2U=",
                input[1].jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content,
            )
        }
    }

    @Test(timeout = 12_000)
    fun missingImageCapabilityFailsBeforeCredentialsOrAnHttpRequest() = runBlocking {
        LocalEndpoint().use { endpoint ->
            var credentialCalls = 0
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-text", 4_096) {
                credentialCalls++
                "fake-token"
            }
            val image = ModelImage("image/png", "aW1hZ2U=")
            val request = ModelRequest("Read this image", emptyList(), emptyList(), listOf(image))
            val failure = runCatching { client.generate(request) { error("Unexpected output") } }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException)
            assertFalse(client.supportsImages)
            assertEquals(0, credentialCalls)
            assertEquals(0, endpoint.requestCount)
        }
    }
}
