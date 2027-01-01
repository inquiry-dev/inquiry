# Kotlin App Integrations

Register a typed action on an Android `Inquiry` instance. Give the model a name, a description, and serializable arguments. The request builder can run during discovery, so it should only validate input and construct the request.

```kotlin
@Serializable
data class TrackOrder(val orderId: String)

inquiry.appIntegration<TrackOrder>(
    name = "track_order",
    description = "Open the requested order in Inquiry Logistics.",
    candidatePackages = setOf("dev.inquiry.logistics"),
    result = ActivityResultSemantics.Unconfirmed,
) { order ->
    require(Regex("[A-Z][0-9]{2}").matches(order.orderId))
    val uri = Uri.Builder().scheme("inquiry-logistics").authority("orders")
        .appendPath(order.orderId).build()
    ActivityRequest(ActivityRequest.Action.View, uri)
}
```

`ActivityRequest` accepts SDK-defined screen actions, a URI compatible with the action, an optional MIME type, and primitive extras. Build the URI from the integration's known destination and encode dynamic values as components. The SDK builds the Android Intent and pins it to the selected Activity. The request API has no Intent flags, attachments, or file access.

Declare the minimum Android package visibility query for the private action in the Host App manifest. The core sample declares `VIEW` with `BROWSABLE` for `inquiry-logistics://orders`. The SDK also checks the registered candidate packages and the Task's `allowedApps` and `targetApps`.

Set `TaskRequest.integrations` to the names the Task can discover and call. Omit it to use all registered actions, or pass an empty set to disable App Integration for that Task. To discover eligible apps for a registered action, the model can call `find_apps_for_action` with `{"action":"track_order","arguments":{"orderId":"A17"}}`. Discovery checks the Activity for the prepared request without launching it.

The SDK handles the Target App Grant, cancellable Screen Takeover, and one-time Data Transfer Approval. Approval shows the exact URI and any MIME type or extras transferred. Each invocation requires its own approval. If the selected Activity disappears, the SDK returns `unavailable` without switching to another receiver. A launch returns `unconfirmed`. The User inspects the receiving screen and performs any final consequential step there.

## Try the order lookup

Install the `coreDebug` Host App and the [standalone Logistics app](../logistics/README.md). Open the Host App and select **Track order A17**. Grant Inquiry Logistics access, confirm the app switch, then approve the A17 URI once. Inquiry Logistics displays **Order A17**. On return to the Host App, the Task reports that delivery status is unconfirmed.

Repeat the Task with Logistics removed to see the unavailable result. Cancel the takeover or reject the transfer to keep the receiving screen closed.
