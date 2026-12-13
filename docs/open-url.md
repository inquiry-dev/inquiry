# Open content in another app

Construct `Inquiry` with an Android `Context` to expose the SDK's app handoff tools to structured model clients. Register fixed pages with `fixedUrls`. For a URL entered in a dedicated User input, pass the original string in `TaskRequest.directUrls`.

```kotlin
val inquiry = Inquiry(
    applicationContext,
    modelClients,
    fixedUrls = setOf("https://example.org/help"),
    recordDirectory = noBackupFilesDir.resolve("tasks"),
)

val task = inquiry.submit(
    TaskRequest(
        instruction = "Open https://example.org/help",
        modelClientId = "local",
        allowedApps = setOf("com.example.reader"),
        targetApps = mapOf("open_url" to "com.example.reader"),
    ),
)
```

Use `allowedApps` to limit the entire Task. Omit it to allow any eligible app or pass an empty set to allow none. Populate `targetApps` from a structured choice, using the action name as the key. The SDK copies these fields at submission. Start a new Task to widen the scope. Only add exact User input to `directUrls`.

| Tool | Arguments | What opens |
| --- | --- | --- |
| `open_url` | `url` | The supplied HTTP or HTTPS page |
| `share_text` | `text` | A text share destination |
| `compose_email` | `to`, optional `subject` and `body` | A draft for one email address |
| `compose_sms` | `to`, optional `body` | A draft for one phone number |
| `dial` | `number` | A dialer with the number filled in |
| `open_map` | `query` | A map with the supplied search query |

The User sends messages or places calls from the receiving app. An optional `suggestedApp` package can preselect an eligible option. Use `find_apps_for_action` with an `action` from the table to list eligible handlers. For `open_url`, supply the exact `url` too. The SDK scopes Android package visibility to the supported Intent actions and data types.

The SDK checks the Target App Grant and shows a cancellable Screen Takeover prompt. Fixed pages and exact `directUrls` need those two checks. Every other handoff also opens **Data Transfer Approval** before Android receives the Intent, even with an Always Grant. The preview shows the receiving package, app name, original Task, and the actual proposed data. Optional `modelExplanation` appears separately as model text. The prompt accepts one decision and expires at `TaskRequest.approvalTimeoutMillis`. Detaching the screen invalidates its prompt. If the locked receiver becomes unavailable, the SDK returns `unavailable` and keeps the original selection for the Task.

Attach the eligible Activity with `inquiry.tools.hostUi.attach(activity)` in `onResume` and detach it in `onPause`. A background request waits for the Host App to return to the foreground. The SDK posts a return notification when the Host App has a launcher Activity and notifications are enabled. On Android 13 and later the Host App handles notification permission. Observe `pendingHostUi.kind` to show the current wait in Host UI.

Use `inquiry.authorizations.list()` and `revoke(id)` to manage Grants. A Grant entry identifies the app in `targetPackage`. **This task** expires with Task completion. **Always allow** is stored privately for the Host App.

`unconfirmed` means Android accepted the handoff without a result from the Target App. When the Task completes, `TaskResult.Completed.unconfirmedActions` contains one action name for each such handoff. Ask the User to confirm any outcome that later work depends on. `cancelled` means the User stopped selection or takeover. `rejected` covers policy, Grant denial, and data approval denial or expiry. The Task can continue after an action is rejected. `unavailable` means the SDK could not use an eligible handler, and `failed` means the launch failed. The User can return to the Host App through Android.

Use `TaskRequest.disabledHostTools` to disable an SDK handoff tool for a Task. The SDK reserves these names and `find_apps_for_action` in the Android registry.

The [review recording](examples/open-url-robolectric.mp4) uses Robolectric native graphics. It shows the live SDK dialogs from `UrlOpenTest` as the test selects a different app, grants access, cancels one takeover, and confirms a later one. The test observes the requested Android launch and the `unconfirmed` result. Device behavior remains untested.

The [data transfer approval preview](examples/data-transfer-approval.png) captures the live SDK dialog for a composed link on Robolectric API 34 with native graphics. To reproduce it, set `INQUIRY_URL_REVIEW_FRAMES` to an existing writable directory and run `./gradlew :host-app:testCoreDebugUnitTest --tests '*UrlOpenTest.aComposedUrlReachesTheExactReceiverOnlyAfterItsOnceApproval' --rerun-tasks`. The capture includes the rendered dialog content. The test exercises the Android handoff without an external app or network request.
