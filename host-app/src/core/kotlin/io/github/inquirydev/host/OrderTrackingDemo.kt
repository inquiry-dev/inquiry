package io.github.inquirydev.host

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import io.github.inquirydev.ActivityRequest
import io.github.inquirydev.ActivityResultSemantics
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolFailure
import io.github.inquirydev.ToolModelClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object OrderTrackingDemo {
    const val enabled = true
    private const val trackOrder = "track_order"
    private const val modelId = "scripted-track-order"
    private const val target = "dev.inquiry.logistics"

    @Serializable
    private data class TrackOrder(val orderId: String)

    private val orderNumber = Regex("[A-Z][0-9]{2}")

    fun install(host: Context, inquiry: Inquiry) {
        inquiry.appIntegration<TrackOrder>(
            name = trackOrder,
            description = "Open the requested order in Inquiry Logistics.",
            candidatePackages = setOf(target),
            result = ActivityResultSemantics.Unconfirmed,
        ) { order ->
            require(orderNumber.matches(order.orderId))
            if (host.packageManager.checkSignatures(host.packageName, target) != PackageManager.SIGNATURE_MATCH) {
                throw ToolFailure("Matching synthetic logistics app is unavailable")
            }
            val uri = Uri.Builder().scheme("inquiry-logistics").authority("orders")
                .appendPath(order.orderId).build()
            ActivityRequest(ActivityRequest.Action.View, uri)
        }
    }

    fun request() = TaskRequest(
        instruction = "Track order A17",
        modelClientId = modelId,
        integrations = setOf(trackOrder),
        allowedApps = setOf(target),
        targetApps = mapOf(trackOrder to target),
    )

    fun models() = mapOf(modelId to ::model)

    private fun model() = ToolModelClient { request, emit ->
        if (request.history.isEmpty()) {
            val orderId = request.instruction.removePrefix("Track order ")
            if (orderNumber.matches(orderId) && request.tools.any { it.name == trackOrder }) {
                emit(ModelOutput.Call(ToolCall("track-order", trackOrder, Json.encodeToString(TrackOrder(orderId)))))
            } else {
                emit(ModelOutput.Text("Order lookup is unavailable."))
            }
        } else {
            val status = request.history.last().result.value?.jsonObject?.get("status")?.jsonPrimitive?.content
            val reply = when (status) {
                "unconfirmed" -> "Opened Inquiry Logistics. Delivery status is unconfirmed. Check the order page."
                "cancelled" -> "The app switch was cancelled."
                "rejected" -> "The order lookup was declined."
                else -> "Order lookup is unavailable."
            }
            emit(ModelOutput.Text(reply))
        }
        TokenUsage(0, 0)
    }
}
