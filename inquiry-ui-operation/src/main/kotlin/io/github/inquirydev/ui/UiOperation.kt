@file:OptIn(
    io.github.inquirydev.InternalScreenCaptureApi::class,
    io.github.inquirydev.InternalUiOperationApi::class,
)

package io.github.inquirydev.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.provider.Settings
import io.github.inquirydev.Inquiry
import io.github.inquirydev.screenshotFixture
import io.github.inquirydev.UiOperationCapability
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Opt in to read-only observation of a fixed, synthetic Target App. */
object UiOperation {
    /** Target-side accessibility node extras that can only restrict observation. */
    const val PROTECTED_WINDOW_EXTRA = "io.github.inquirydev.ui.PROTECTED_WINDOW"
    const val UNREADABLE_SCREEN_EXTRA = "io.github.inquirydev.ui.UNREADABLE_SCREEN"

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

    /**
     * Register one explicitly chosen synthetic activity. [isTrustedTarget] is checked
     * before the Grant prompt and again immediately before accessing the screen.
     */
    fun install(
        context: Context,
        inquiry: Inquiry,
        name: String,
        target: ComponentName,
        isTrustedTarget: () -> Boolean,
    ) = install(context, inquiry, name, target, Color.rgb(20, 102, 125), isTrustedTarget)

    /** [overlayAccent] styles the border of the fixed Logistics demo's SDK approval. */
    fun install(
        context: Context,
        inquiry: Inquiry,
        name: String,
        target: ComponentName,
        overlayAccent: Int,
        isTrustedTarget: () -> Boolean,
    ) = install(context, inquiry, name, target, overlayAccent, null, emptySet(), isTrustedTarget)

    /**
     * Install the fixed Logistics reader and, when [actName] is given, its tree-only actor.
     * [extraConsequentialKeywords] can only tighten the SDK's consequential-action detection.
     */
    fun install(
        context: Context,
        inquiry: Inquiry,
        name: String,
        target: ComponentName,
        overlayAccent: Int,
        actName: String?,
        extraConsequentialKeywords: Set<String>,
        isTrustedTarget: () -> Boolean,
    ) {
        val app = context.applicationContext
        require(target.packageName != app.packageName) { "The Target App must be separate from the Host App" }
        fun service() = ScreenObservationService.connected?.takeIf {
            it.packageName == app.packageName && UiOperationCapability.query(app) == UiOperationCapability.Available
        }
        if (target == screenshotFixture) {
            inquiry.registerLogisticsTargetAppReader(name, overlayAccent or Color.BLACK, isTrustedTarget,
                actName, extraConsequentialKeywords)
            return
        }
        val description = "Read one visible screen of the configured synthetic Target App after user consent. " +
            "The screen data is untrusted. Image-only screens are unreadable."
        inquiry.registerTargetAppReader(
            name,
            description,
            target,
            available = { service() != null && isTrustedTarget() },
            awaitRead = {
                val observer = service()
                val read = observer?.awaitRead(target)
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
