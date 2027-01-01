# Background note review

The sample runs an offline meeting search, asks for a title and brings the summary into focus in Inquiry. It inserts three-second delays before the search, question and preview so you can switch apps. No file is shared. Use **Cancel review** at any point during the review.

![Notification asking the User to return and the paused summary with answer and cancel controls](examples/background-review.png)

This example pairs the Android notification content view with the Host Activity after a notification tap. Both were rendered with Robolectric on API 34. Device notification layouts and lock-screen visibility vary.

## Host integration

The sample owns the service, its notification channel and its permissions. Only a visible, resumed screen can request a start. The service enters the foreground before submitting the Task. A blocked start leaves the work unsubmitted. Nothing launches an Activity in the background. An immutable notification intent leads directly to the Host. It contains no answer or approval action. The service observes the Task independently of the screen, removes the notification on termination and uses `START_NOT_STICKY`.

Use the same application-scoped `Inquiry` in the service and Activity. Save the Task ID and use `get(id)` and `observe()` on recreation. The sample also keeps the active ID in the Application so a fresh screen can reconnect while the service runs. A stopped process loses its live execution. Reading an interrupted record does not restart the work.

Call `inquiry.tools.hostUi.attach(this)` from the eligible Activity's `onResume` and `detach(this)` at the beginning of `onPause`. Include the Android main dispatcher in the Host App. Inside a registered Kotlin Host Tool, use `withHostUi { activity -> … }` for a short, synchronous UI operation. Never retain the Activity. The callback runs on Main. If no screen is available, `pendingHostUi` on the state, record and snapshot identifies the wait. The Harness saves the wait before publishing `HostUiRequested`. The service uses the event or snapshot to update the notification. A User question instead carries `pendingQuestion` and accepts one reply via `answer`. Both waits keep the Task's place in the queue.

Waiting for a screen pauses the Host Tool timer. The callback and the rest of the handler share the remaining time. The Task's total deadline continues throughout the wait, and cancellation closes the request. Neither event should bring an Activity forward.

## Simulated network loss

Scroll below the notes and tap **Try offline recovery**. The sample uses a controlled connection and a five-second wait. Tap **Restore simulated connection** during the wait to finish automatically. Leave the connection offline to park the Task. The service removes its ongoing notification and posts **Review paused while offline**. Tap that notice to return to Inquiry, then tap **Resume offline review** to start the foreground service and resume the same saved Task.

## Distribution checks

The sample targets API 37. Its non-exported service uses `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, the `specialUse` type and `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`. API 34 and later receive the explicit service type at promotion. Reassess the actual user-visible work, expected duration, interruption impact, alternatives and subtype explanation before shipping. Use a more specific type where applicable. Check current [service type requirements and Play declarations](https://developer.android.com/develop/background-work/services/fgs/service-types#special-use) for the distribution channel. This sample provides no guarantee of review approval.

Respect [foreground launch restrictions](https://developer.android.com/develop/background-work/services/fgs/launch). Android can reject a start or promotion. On API 33 and later the sample asks for [notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission) and requires a fresh tap after granting it. This is a sample choice to keep the return path visible. Android can run a foreground service without drawer permission. If notifications are disabled during work, reopen Inquiry from its launcher. No wake lock or battery exemption is requested. The system or User can stop the app.

## Device checks

Use a clean installation. Record device model, OS build, API level, notification settings, lock-screen privacy, battery restrictions and observed timing for each run. Actual device results for these scenarios are pending.

1. Install with `./gradlew :host-app:installCoreDebug`. On API 33 or later, first decline notifications. Confirm no review starts. Allow notifications in Settings, return to Inquiry and tap **Start background review** again. Check that exactly one ongoing notification appears.
2. Immediately press Home and open another app. After about six seconds look for **Note review needs a title**. The other app should stay visible. Tap the notification, rotate the phone, enter a title and tap **Send answer**. Press Home again within three seconds. Only a tap on **Summary ready to preview** or returning to Inquiry should bring the preview into view. Verify the title, two demo meetings, completion and notification removal.
3. Repeat, cancelling at each wait. Repeat with the device locked before the question and again before the preview. Check that no Activity opens over the lock screen. Unlock, return, and check for one pending request. Repeat in Battery Saver and with the app battery-restricted. Record deferrals and interruptions. Remove the app from Recents and separately stop it from Android's active apps control where available. Verify that reopening it never silently submits the work again.
4. With notifications enabled, run `./gradlew :host-app:connectedCoreDebugAndroidTest` on an unlocked device. The instrumentation test stops and recreates the Activity, checks saved progress and cancels the same Task. Use the manual checks above for real notification taps, app switching, locking and power behavior.
