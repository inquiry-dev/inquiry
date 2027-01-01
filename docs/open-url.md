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

Use `allowedApps` to limit the entire Task. Omit it to allow any eligible app or pass an empty set to allow none. Populate `targetApps` from a structured choice, using the action name as the key. From Android 12, a web link query lists only the default browser and apps approved for that domain. Name any other receiving app in `targetApps["open_url"]`. Listing it only in `allowedApps` returns `unavailable`. The SDK copies these fields at submission. Start a new Task to widen the scope. Only add exact User input to `directUrls`.

| Tool | Arguments | What opens |
| --- | --- | --- |
| `open_url` | `url` | The supplied HTTP or HTTPS page |
| `share_text` | `text` | A text share destination |
| `share_file` | `fileId` | A compatible app with temporary read access to the approved copy |
| `compose_email` | `to`, optional `subject` and `body` | A draft for one email address |
| `compose_sms` | `to`, optional `body` | A draft for one phone number |
| `dial` | `number` | A dialer with the number filled in |
| `open_map` | `query` | A map with the supplied search query |

The User sends messages or places calls from the receiving app. For tools that accept `suggestedApp`, that package can preselect an eligible option. Use `find_apps_for_action` with an `action` from the table to list eligible handlers. For `open_url`, supply the exact `url`. For `share_file`, supply the file's `mimeType` when looking up handlers. The SDK scopes Android package visibility to the supported Intent actions and data types.

The SDK checks the Target App Grant and shows a cancellable Screen Takeover prompt. Fixed pages and exact `directUrls` need those two checks. Every other handoff also opens **Data Transfer Approval** before Android receives the Intent, even with an Always Grant. The preview shows the receiving package, app name, original Task, and the actual proposed data. Optional `modelExplanation` appears separately as model text. The prompt accepts one decision and expires at `TaskRequest.approvalTimeoutMillis`. Detaching the screen invalidates its prompt. If the locked receiver becomes unavailable, the SDK returns `unavailable` and keeps the original selection for the Task.

Attach the eligible Activity with `inquiry.tools.hostUi.attach(activity)` in `onResume` and detach it in `onPause`. A background request waits for the Host App to return to the foreground. The SDK posts a return notification when the Host App has a launcher Activity and notifications are enabled. On Android 13 and later the Host App handles notification permission. Observe `pendingHostUi.kind` to show the current wait in Host UI.

Use `inquiry.authorizations.list()` and `revoke(id)` to manage Grants. A Grant entry identifies the app in `targetPackage`. **This task** expires with Task completion. **Always allow** is stored privately for the Host App.

`unconfirmed` means Android accepted the handoff without a result from the Target App. When the Task completes, `TaskResult.Completed.unconfirmedActions` contains one action name for each such handoff. Ask the User to confirm any outcome that later work depends on. `cancelled` means the User stopped selection or takeover. `rejected` covers policy, Grant denial, and data approval denial or expiry. The Task can continue after an action is rejected. `unavailable` means the SDK could not use an eligible handler, and `failed` means the launch failed. The User can return to the Host App through Android.

Use `TaskRequest.integrations` to allow specific App Integration actions for a Task, or `TaskRequest.disabledHostTools` to disable individual tools. Both settings apply to action discovery and execution. For an action registered by the Host App, pass its typed `arguments` object to `find_apps_for_action`. The SDK reserves its built-in action names and `find_apps_for_action` in the Android registry.

## Share a registered file

Register a file in the Conversation with `ConversationFiles.register` or create it with `ConversationFiles.create`. Pass its File ID to the model as part of the `FileRef`. The `share_file` call takes the File ID as its only argument. Set the receiving package through `TaskRequest.targetApps["share_file"]` when the User has already made a structured choice.

The SDK streams the file into a private copy before showing the recipient, file name, MIME type, size, and SHA-256 in the Once Approval prompt. It rechecks the source bytes and receiver before launch. If either changes, the pending handoff is discarded. Each share needs a fresh Approval, including repeated shares under an Always Grant.

Each approved handoff has its own copy and temporary Android read grant for the selected recipient. New opens stop after at most 24 hours, or sooner if Android ends the grant. Releasing the original File ID or closing the Conversation leaves that window in place and preserves externally registered originals. An already-open read can finish, and the receiving app retains any bytes it already copied.

Inquiry checks elapsed time including device sleep as well as the wall clock. Setting the clock back cannot extend a share. The provider checks each copy again after a process restart and cleans up expired copies. A reboot invalidates earlier links. If the boot count is unavailable, links expire on process restart. Copies without a readable timing record, including those from earlier versions, are treated as expired.

Set `TaskLimits(maxSharedFileBytes = …)` to cap the bytes copied for one share. The default is unlimited. If the actual stream is too large or the device runs out of space, the tool returns `status: failed` with `reason: size_limit_exceeded` or `reason: insufficient_space`. The same reason appears in `ToolResult.error` and the Trace records `ToolFailure`. The Task can continue, but three consecutive failures with the same arguments end it with `LimitReached`. A refused Grant or Approval records `Rejected` and does not count toward that limit. A changed source returns `status: unavailable` with `reason: source_changed`.

In the core demo, tap **Share a sample PDF** to register the bundled synthetic PDF and run the share flow. The test APK built by `:host-app:assembleCoreDebugAndroidTest` includes **Inquiry test handoff receiver**, which reads an approved PDF and displays its SHA-256. Use that receiver for an on-device test with the sample. A successful handoff is shown as `unconfirmed` in the Host App.

With an Android device connected, run `:host-app:connectedCoreDebugAndroidTest` with `-Pandroid.testInstrumentationRunnerArguments.class=io.github.inquirydev.host.SharedFileGrantDeviceTest` to check that the separate receiver app loses access when Android revokes its temporary read grant.

The [review recording](examples/open-url-robolectric.mp4) uses Robolectric native graphics. It shows the live SDK dialogs from `UrlOpenTest` as the test selects a different app, grants access, cancels one takeover, and confirms a later one. The test observes the requested Android launch and the `unconfirmed` result. Device behavior remains untested.

The [data transfer approval preview](examples/data-transfer-approval.png) captures the live SDK dialog for a composed link on Robolectric API 34 with native graphics. To reproduce it, set `INQUIRY_URL_REVIEW_FRAMES` to an existing writable directory and run `./gradlew :host-app:testCoreDebugUnitTest --tests '*UrlOpenTest.aComposedUrlReachesTheExactReceiverOnlyAfterItsOnceApproval' --rerun-tasks`. The capture includes the rendered dialog content. The test exercises the Android handoff without an external app or network request.

The [file transfer approval preview](examples/file-transfer-approval.png) shows the SDK prompt for the sample PDF. Use the same directory variable and run `./gradlew :host-app:testCoreDebugUnitTest --tests '*UrlOpenTest.aRegisteredPdfReachesTheReceiverOnlyAfterItsOwnOnceApproval' --rerun-tasks` to regenerate it. Robolectric executes the SDK provider and receiver Activity and observes the bytes read. Testing Android's cross-app URI grant requires running the receiver on a device.
