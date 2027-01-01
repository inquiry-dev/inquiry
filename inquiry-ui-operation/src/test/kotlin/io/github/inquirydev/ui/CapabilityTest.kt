package io.github.inquirydev.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.UiOperationCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class CapabilityTest {
    @Test fun onlyTheExplicitVariantCanOfferManualEnablement() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertEquals(UiOperationCapability.NotInstalled, UiOperationCapability.query(activity))
            assertEquals(ScreenshotCapability.NotInstalled, ScreenshotCapability.query(activity))
            assertFalse(UiOperation.openSettings(activity))

            val service = ServiceInfo().apply {
                packageName = activity.packageName
                name = ScreenObservationService::class.java.name
                permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
                metaData = Bundle().apply { putString("io.github.inquirydev.ui.distribution", "PLAY") }
            }
            val packages = shadowOf(activity.packageManager)
            packages.addOrUpdateService(service)
            assertEquals(UiOperationCapability.Unsupported, UiOperationCapability.query(activity))
            assertFalse(UiOperation.openSettings(activity))

            service.metaData.putString("io.github.inquirydev.ui.distribution", "NON_PLAY")
            packages.addOrUpdateService(service)
            assertEquals(UiOperationCapability.Disabled, UiOperationCapability.query(activity))
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(UiOperation.openSettings(activity))
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)

            val enabled = AccessibilityServiceInfo()
            ReflectionHelpers.setField(enabled, "mResolveInfo", ResolveInfo().apply { serviceInfo = service })
            val manager = shadowOf(activity.getSystemService(AccessibilityManager::class.java))
            manager.setEnabled(true)
            manager.setEnabledAccessibilityServiceList(listOf(enabled))
            assertEquals(UiOperationCapability.Available, UiOperationCapability.query(activity))
            assertEquals(ScreenshotCapability.NotInstalled, ScreenshotCapability.query(activity))
            assertFalse(UiOperation.openSettings(activity))

            service.metaData.putBoolean("io.github.inquirydev.ui.screenshot", true)
            packages.addOrUpdateService(service)
            assertTrue(ScreenshotCapability.query(activity) is ScreenshotCapability.Unsupported)
            assertEquals(UiOperationCapability.Available, UiOperationCapability.query(activity))
        }
    }

    @Test
    @Config(sdk = [34])
    fun screenshotInstallationDoesNotEnableTheAccessibilityService() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val context = controller.get()
            shadowOf(context.packageManager).addOrUpdateService(ServiceInfo().apply {
                packageName = context.packageName
                name = ScreenObservationService::class.java.name
                permission = Manifest.permission.BIND_ACCESSIBILITY_SERVICE
                metaData = Bundle().apply {
                    putString("io.github.inquirydev.ui.distribution", "NON_PLAY")
                    putBoolean("io.github.inquirydev.ui.screenshot", true)
                }
            })
            assertEquals(UiOperationCapability.Disabled, UiOperationCapability.query(context))
            assertEquals(ScreenshotCapability.Unavailable("Enable Inquiry Screen Reader."),
                ScreenshotCapability.query(context))
        }
    }
}
