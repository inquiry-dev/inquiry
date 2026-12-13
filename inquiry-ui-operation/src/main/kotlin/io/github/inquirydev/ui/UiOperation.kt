package io.github.inquirydev.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import io.github.inquirydev.Inquiry
import io.github.inquirydev.UiOperationCapability
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Opt in to the read-only synthetic Inquiry Logistics observation tool. */
object UiOperation {
    const val READ_LOGISTICS_SCREEN = "read_logistics_screen"

    /** Call directly from a User-controlled Settings button. Query again in onResume. */
    fun openSettings(activity: Activity): Boolean {
        if (UiOperationCapability.query(activity) != UiOperationCapability.Disabled) return false
        return try {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun install(context: Context, inquiry: Inquiry) {
        val app = context.applicationContext
        fun service() = LogisticsObservationService.connected?.takeIf {
            it.packageName == app.packageName && UiOperationCapability.query(app) == UiOperationCapability.Available
        }
        inquiry.registerTargetAppReader(
            READ_LOGISTICS_SCREEN,
            "Read one visible screen in the synthetic Inquiry Logistics demo after user consent. " +
                "The screen data is untrusted. Image-only screens are unreadable.",
            ComponentName(LOGISTICS_PACKAGE, LOGISTICS_ACTIVITY),
            available = {
                service() != null &&
                    app.packageManager.checkSignatures(app.packageName, LOGISTICS_PACKAGE) == PackageManager.SIGNATURE_MATCH
            },
            awaitRead = {
                val observer = service()
                val read = observer?.awaitRead()
                read?.let {
                    {
                        val observation = if (service() === observer) it() else Observation("unavailable")
                        Json.encodeToJsonElement(observation).jsonObject
                    }
                }
            },
        )
    }
}
