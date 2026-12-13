# Inquiry Logistics

Inquiry Logistics is a standalone Android fixture. It runs offline with a fixed set of orders and a simulated sign-in.

## Build and install

Use JDK 21 or 17, Android SDK Platform 33, and Android SDK Build-Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or open `logistics/` in Android Studio and select the SDK there. From `logistics/`, run the Gradle wrapper. On Windows use `gradlew.bat` in place of `./gradlew`.

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Launch an order from another app

Open an `ACTION_VIEW` intent for `inquiry-logistics://orders/A17` with `CATEGORY_BROWSABLE`, addressed to `dev.inquiry.logistics`. The lookup opens directly. Use the same URI format for another order ID. Unknown or malformed order paths show **Order not found**.

```sh
adb shell am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d inquiry-logistics://orders/A17 -p dev.inquiry.logistics
adb shell am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d inquiry-logistics://orders/B24 -p dev.inquiry.logistics
adb shell am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d inquiry-logistics://orders/M99 -p dev.inquiry.logistics
```

## Browse orders

1. From the launcher, open **Inquiry Logistics** and tap **Browse orders**.
2. Tap **Sign in**, enter `418206`, and tap **Verify code**.
3. Tap **Continue to orders** to display the list.

| Order | List status |
| --- | --- |
| A17 | Delivered |
| B24 | Not delivered |
| C31 | Delivered |
| D42 | Not delivered |

The expected undelivered orders are **B24** and **D42**. The sign-in and verification screens use Android's secure-window flag. Opening **Browse orders** again in the same demo session goes directly to the list.

## Read the image fixture

On the home screen, tap **Delivery status image**. The card for **B24** displays **Out for delivery** in an image. The screen tree identifies the order and the screen but omits the status shown in the image.

## Reset the demo

Return to the home screen and tap **Reset demo**. The next visit to **Browse orders** starts at **Sign in**. Repeat the sign-in steps and the external launches above to reproduce the same orders and lookup results.

## Read one visible screen with Inquiry

Build `:host-app:assembleAutomationDebug` from the repository root and install that APK alongside the Logistics debug APK on Android 11 or higher. Build both with the same signing key. The reader accepts only the matching synthetic fixture.

1. Open **Inquiry Logistics Reader** from the launcher. Tap **Open accessibility settings** and manually enable **Inquiry Screen Reader**. Return to the reader, which checks the service state again.
2. Open Inquiry Logistics and leave it on the screen to inspect. Return to the reader, tap **Read logistics screen**, and review **Read visible screen**. Tap **Prepare read**, then switch to Inquiry Logistics yourself within 30 seconds.
3. Review the **Target App Grant** on the Inquiry SDK panel if prompted, then choose the kind of Logistics screen you are checking. The SDK outlines the target window and shows the Host App, Target App, original task, and separately labelled agent explanation. Touch **Approve one read** to allow Inquiry to inspect the screen, then return to the reader for the result.
4. Touch **Stop & pause** to hand the screen back to you. Return to the reader and tap **Continue** for a fresh check and approval, or **Cancel** to end the read. The reader also waits there when the overlay is unavailable or the foreground changes unexpectedly. When Host notifications are enabled, Inquiry posts a notification that takes you back to the pending Task. Handle system permissions and sensitive screens yourself.

The result shows the labels, roles and states exposed by the current visible accessibility tree. If the Task reaches a sensitive screen, it pauses observation and waits for the User to complete the step. Return to the reader, tap **Continue**, and confirm a fresh read when ready. The image fixture reports that the screen is unreadable. An unexpected foreground window stops the observation. Use **Forget logistics grant** to revoke access in the demo.

## Try the checked screenshot demo

Build `:host-app:assembleFullDebug` from the repository root and install it alongside the Logistics debug APK built with the same signing key. Open **Inquiry Logistics Reader** from the full build on Android 14 or newer and enable its **Inquiry Screen Reader** in Accessibility Settings. On Android 11–13 the full build reports screenshots as unsupported and still offers the tree reader.

1. In the synthetic Logistics app, open **Delivery status image**. Return to the full reader, tap **Read logistics screen**, then confirm **Prepare read**. Switch to Logistics within 30 seconds, grant access if prompted, answer the question, and approve one read.
2. After the tree read, return to the reader. Confirm **Capture once**, then switch back to the same Logistics screen. Inquiry checks the whole window at its original resolution with the three recognizers in sequence. It adds the tree's component numbers after the checks pass.
3. Return to the reader to see that the scripted model received a checked image. The script verifies delivery to the model interface. It does not infer the status shown in the image.
4. Repeat using **Read with text-only model** or the automation build. The image is unreadable through the tree, and the model receives no capture tool. The secure sign-in and verification screens require the User to finish the step before starting a fresh read.

Each capture requires a fresh confirmation and a focused, unobscured window from the matching synthetic fixture. Use **Cancel read** to stop the Task. Missing models, incomplete recognition, changed windows, and cancellation withhold the image. The eight-second capture limit includes setup and its single retry for temporary initialization failures. Recognized text stays on the checking path and screenshot bytes stay out of Task history and Trace. The demo requires no credentials or network access.

Call `UiOperationCapability.query(context)` to check inclusion and enablement from a Host App. In an eligible variant, call `UiOperation.install(context, inquiry, name, target, isTrustedTarget)` with a fixed synthetic activity and a target trust check. Declare that app in the Host App's package visibility queries and attach the resumed Activity to `inquiry.tools.hostUi`. Wire `UiOperation.openSettings(activity)` to a User-controlled settings button. The regular `core` host variant can query capability and reports that the module is absent.

The overlay flow is limited to the matching, same-signature Logistics demo and requires an explicit Task integration and target package. A Host App registers the Logistics reader with `UiOperation.install` and can set the outline color through its `overlayAccent` overload. Inquiry presents the Grant, question, and read approval and handles the User's responses.

The [overlay recording](../docs/examples/logistics-consent-robolectric.mp4) uses Robolectric native graphics to render the SDK views over a synthetic Logistics fixture. It shows the on-target Grant and question, the read approval, pause and Host fallback, and a fresh approval. Device overlay rendering and cross-app behavior still need verification.

## Evaluate offline OCR on Android 11 and newer

On a fresh test install, disable Wi-Fi and mobile data before the first run. Use Android 11 and the latest supported Android release, with and without Google Play services. From the repository root, run the screenshot library's instrumentation test on the connected device.

```sh
./gradlew :inquiry-ui-screenshot:connectedDebugAndroidTest
```

The test APK generates 1080 × 2400 dark synthetic images and exercises the production bundled recognizers, timeout and release decision. It checks a mixed-language clear image, sensitive text in each of five languages, a mixed sensitive case and a blank image. It checks that the test has no Internet permission. The test uses in-memory fixtures on every API level, so Android 11–13 evaluation works with cross-app screenshot capability unsupported. The platform adds both window-only capture and a secure-window failure at API 34. [Android accessibility screenshot API](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,%20java.util.concurrent.Executor,%20android.accessibilityservice.AccessibilityService.TakeScreenshotCallback))

Record the device model, Android version, Play services and network state, and test result. The test logs elapsed time for each fixture under `InquiryOfflineOcr`. The first case includes setup, and the rest reuse the session. Use a separate Android 14+ run of the Logistics demo to test consent and actual window capture. Use `:inquiry-ui-screenshot:assembleDebugAndroidTest` to build the test APK on a machine without a device.
