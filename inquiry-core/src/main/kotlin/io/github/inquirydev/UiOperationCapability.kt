package io.github.inquirydev

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityManager

/** UI Operation is optional and its Android service starts disabled. */
enum class UiOperationCapability {
    NotInstalled, Unsupported, Disabled, Available;

    companion object {
        @JvmStatic
        @Suppress("DEPRECATION")
        fun query(context: Context): UiOperationCapability {
            val component = ComponentName(context, "io.github.inquirydev.ui.LogisticsObservationService")
            val service = try {
                context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
            } catch (_: PackageManager.NameNotFoundException) {
                return NotInstalled
            }
            if (Build.VERSION.SDK_INT < 30 || service.permission != Manifest.permission.BIND_ACCESSIBILITY_SERVICE ||
                service.metaData?.getString("io.github.inquirydev.ui.distribution") != "NON_PLAY"
            ) return Unsupported
            val manager = context.getSystemService(AccessibilityManager::class.java) ?: return Disabled
            val enabled = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            return if (manager.isEnabled && enabled.any {
                val info = it.resolveInfo?.serviceInfo ?: return@any false
                ComponentName(info.packageName, info.name) == component
            }) Available else Disabled
        }
    }
}
