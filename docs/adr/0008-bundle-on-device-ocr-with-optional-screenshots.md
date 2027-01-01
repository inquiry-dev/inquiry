# Bundle on-device OCR with optional screenshots

The screenshot module must be able to check its first image offline, including on devices without Google Play services. It bundles the Chinese, Japanese and Korean recognizers from ML Kit Text Recognition v2, which together also cover English and both forms of written Chinese. Host Apps using only the core SDK or the accessibility tree avoid these dependencies.

## Consequences

- The screen can mix languages independently of the device locale. The SDK checks the full image at its original resolution with each recognizer in sequence. A sensitive result triggers the [Sensitive Screen handoff](0007-hand-sensitive-screens-to-the-user.md) immediately.
- Only an image that passes all three checks can reach a Model Client. The recognized text stays out of model input and logs. An incomplete check withholds the image even if the Model Client runs on the device.
- Bundling increases installation size and ties model updates to App releases. It avoids a first-use model download. Developers need to know about [ML Kit usage and performance metrics](https://developers.google.com/ml-kit/terms).
- The SDK owns the OCR implementation so Developers cannot drop a required recognizer. Compatibility without Google Play services and performance on representative hardware require device testing before release.
