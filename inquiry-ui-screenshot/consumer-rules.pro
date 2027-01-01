# inquiry-ui-operation locates the fixed bundled checker only for screenshot builds.
-keep class io.github.inquirydev.ui.screenshot.CheckedCaptureSession {
    private <init>(kotlinx.coroutines.flow.MutableStateFlow);
}
