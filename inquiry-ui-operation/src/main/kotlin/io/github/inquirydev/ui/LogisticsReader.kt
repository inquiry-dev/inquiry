@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package io.github.inquirydev.ui

import android.content.Context
import io.github.inquirydev.SdkLogisticsReader
import io.github.inquirydev.TargetAppReadConsent
import io.github.inquirydev.TargetAppReadInteraction
import io.github.inquirydev.logisticsActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Fixed SDK binding used by Core when the Host opts in through UiOperation.install. */
private class LogisticsReader(
    private val app: Context,
    private val accent: Int,
) : SdkLogisticsReader {
    private fun service() = ScreenObservationService.connected?.takeIf { it.packageName == app.packageName }

    override fun isAvailable(): Boolean = service() != null

    override suspend fun read(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedRead: suspend (() -> JsonObject) -> JsonObject,
    ): JsonObject = service()?.readWithOverlay(logisticsActivity, consent, interaction, accent, guardedRead)
        ?: Json.encodeToJsonElement(Observation("waiting_for_user", "overlay_unavailable")).jsonObject
}
