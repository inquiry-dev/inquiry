# inquiry-core locates the fixed SDK screenshot reader across the optional module boundary.
-keep class io.github.inquirydev.ui.ScopedScreenshotReader {
    private <init>(android.content.Context, kotlinx.coroutines.flow.MutableStateFlow);
}
