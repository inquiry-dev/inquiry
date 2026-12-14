@file:OptIn(
    io.github.inquirydev.InternalScreenCaptureApi::class,
    io.github.inquirydev.InternalUiOperationApi::class,
)

package io.github.inquirydev.ui

import android.content.Context
import io.github.inquirydev.LogisticsActionRequest
import io.github.inquirydev.SdkLogisticsActor
import io.github.inquirydev.SdkLogisticsReader
import io.github.inquirydev.TargetAppReadConsent
import io.github.inquirydev.TargetAppReadInteraction
import io.github.inquirydev.screenshotFixture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Fixed SDK binding used by Core when the Host opts in through UiOperation.install. */
internal class LogisticsReader private constructor(
    private val app: Context,
    private val accent: Int,
) : SdkLogisticsReader, SdkLogisticsActor {
    private fun service() = ScreenObservationService.connected?.takeIf { it.packageName == app.packageName }

    @JvmSynthetic
    override fun isAvailable(): Boolean = service() != null

    @JvmSynthetic
    override suspend fun read(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedRead: suspend (() -> JsonObject) -> JsonObject,
    ): JsonObject = service()?.readWithOverlay(screenshotFixture, consent, interaction, accent, guardedRead)
        ?: Json.encodeToJsonElement(Observation("waiting_for_user", "overlay_unavailable")).jsonObject

    @JvmSynthetic
    override suspend fun act(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        request: LogisticsActionRequest,
        extraConsequentialKeywords: Set<String>,
        guardedAct: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = service()?.actWithOverlay(screenshotFixture, consent, interaction, accent, request,
        extraConsequentialKeywords, guardedAct)
        ?: Json.encodeToJsonElement(Observation("unavailable")).jsonObject

    @JvmSynthetic
    override suspend fun verifySafeAfterHandoff(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedVerify: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = service()?.verifySafeAfterHandoff(screenshotFixture, interaction, guardedVerify)
        ?: Json.encodeToJsonElement(Observation("unavailable")).jsonObject

    @JvmSynthetic
    override suspend fun readSafeAfterHandoff(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedRead: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = service()?.readSafeAfterHandoff(screenshotFixture, interaction, guardedRead)
        ?: Json.encodeToJsonElement(Observation("unavailable")).jsonObject
}
