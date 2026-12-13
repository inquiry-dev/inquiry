# Open a link in another app

Android hosts can expose `open_url` and `find_apps_for_action` to structured model clients by constructing `Inquiry` with a `Context`. Register fixed pages with `fixedUrls`. For a URL entered in a dedicated User input, pass the original string in `TaskRequest.directUrls`.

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

Use `allowedApps` to limit the entire Task. Omit it to allow any eligible app or pass an empty set to allow none. Populate `targetApps` from a structured choice. The SDK copies these fields at submission. Start a new Task to widen the scope. Only add exact User input to `directUrls`. URLs composed by a model, extracted from documents, or obtained from a tool result are outside this path.

The model passes `{"url":"https://example.org/help"}` to `open_url`. An optional `suggestedApp` package can preselect an eligible option when the SDK asks the User to choose. `find_apps_for_action` takes `{"action":"open_url","url":"https://example.org/help"}` and returns only the eligible handlers for that request. Both tools accept verified HTTP and HTTPS URLs. The SDK shows a Target App Grant when required and a separate, cancellable Screen Takeover prompt before each launch.

Attach the eligible Activity with `inquiry.tools.hostUi.attach(activity)` in `onResume` and detach it in `onPause`. A background request waits for the Host App to return to the foreground. The SDK posts a return notification when the Host App has a launcher Activity and notifications are enabled. On Android 13 and later the Host App handles notification permission. Observe `pendingHostUi.kind` to show the current wait in Host UI.

Use `inquiry.authorizations.list()` and `revoke(id)` to manage Grants. A Grant entry identifies the app in `targetPackage`. **This task** expires with Task completion. **Always allow** is stored privately for the Host App.

`unconfirmed` means Android accepted the handoff without a result from the Target App. When the Task completes, `TaskResult.Completed.unconfirmedActions` contains an `open_url` entry for each such handoff. The saved result retains these entries and carries only the action name in this list. Ask the User to confirm any outcome that later work depends on. `cancelled` means the User stopped selection or takeover, `rejected` means a policy or Grant prevented the launch, `unavailable` means the SDK could not use an eligible handler, and `failed` means the launch failed. The User can return to the Host App through Android.

Use `TaskRequest.disabledHostTools` to disable either SDK URL tool for a Task. The SDK reserves both names in the Android registry.

The [review recording](examples/open-url-robolectric.mp4) uses Robolectric native graphics. It shows the live SDK dialogs from `UrlOpenTest` as the test selects a different app, grants access, cancels one takeover, and confirms a later one. The test observes the requested Android launch and the `unconfirmed` result. Device behavior remains untested.
