# Core loads the fixed SDK reader when UI Operation is installed.
-keep,allowoptimization class io.github.inquirydev.ui.LogisticsReader {
    <init>(android.content.Context, int);
}
