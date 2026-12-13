package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

sealed interface ScreenshotCapability {
    data object NotInstalled : ScreenshotCapability
    data class Unsupported(val reason: String) : ScreenshotCapability
    data object Initializing : ScreenshotCapability
    data object Ready : ScreenshotCapability
    data class Unavailable(val reason: String) : ScreenshotCapability

    companion object {
        /** Query installation and platform support without importing the optional screenshot module. */
        fun query(context: Context): ScreenshotCapability {
            val component = ComponentName(context, "io.github.inquirydev.ui.ScreenObservationService")
            val service = try {
                context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
            } catch (_: PackageManager.NameNotFoundException) {
                return NotInstalled
            }
            if (service.metaData?.getBoolean("io.github.inquirydev.ui.screenshot") != true) return NotInstalled
            if (Build.VERSION.SDK_INT < 34) {
                return Unsupported("Scoped, secure-window-aware capture requires Android 14.")
            }
            return when (UiOperationCapability.query(context)) {
                UiOperationCapability.Available -> Ready
                UiOperationCapability.Disabled -> Unavailable("Enable Inquiry Screen Reader.")
                else -> Unsupported("Screenshots require an explicit non-Play UI Operation build.")
            }
        }
    }
}
