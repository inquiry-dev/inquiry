package io.github.inquirydev.host

import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.TaskHandle

/**
 * Release stub for the debug-only developer menu. Release demo builds
 * contain none of the menu catalogue, labels, or scripted models, and the
 * shipped SDK modules never contain them in any build type.
 */
internal object DeveloperMenu {
    fun menuTitle(): String = ""
    fun resetTitle(): String = ""
    fun resetDoneText(): String = ""
    fun models(): Map<String, () -> ModelClient> = emptyMap()
    fun choices(context: Context): List<DeveloperScenarioChoice> = emptyList()
    fun launch(app: HostApplication, title: String): TaskHandle? =
        throw IllegalStateException("Developer menu is not available in release builds")
    fun reset(app: HostApplication) = Unit
    fun install(app: HostApplication) = Unit
    fun installScenarioTools(inquiry: Inquiry) = Unit
}
