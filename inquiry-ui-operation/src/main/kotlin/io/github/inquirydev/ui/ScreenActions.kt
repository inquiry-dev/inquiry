@file:OptIn(io.github.inquirydev.InternalUiOperationApi::class)

package io.github.inquirydev.ui

import io.github.inquirydev.LogisticsActionRequest
import io.github.inquirydev.UiActionKind
import java.text.Normalizer
import java.util.Locale

/** One numbered, actionable line of the latest observed tree. */
internal data class ScreenEntry(
    val number: Int,
    val type: String,
    val label: String,
    val id: String?,
    val enabled: Boolean,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val subtreeTexts: List<String>,
)

/** SDK-computed preview shown to the User before any action runs. */
internal data class ActionPreview(
    val kind: UiActionKind,
    val number: Int?,
    val targetLabel: String,
    val targetId: String?,
    val effects: List<String>,
    val consequential: Boolean,
    val input: Boolean,
    val requiresOnce: Boolean,
    val entry: ScreenEntry?,
    val submitEntry: ScreenEntry?,
)

internal object ScreenActions {
    fun preview(
        entries: List<ScreenEntry>,
        request: LogisticsActionRequest,
        extraConsequentialKeywords: Set<String> = emptySet(),
    ): ActionPreview? {
        fun entry(number: Int?) = number?.let { n -> entries.firstOrNull { it.number == n } }
        val target = entry(request.number)
        val submit = entry(request.submitNumber)
        if (request.number != null && target == null) return null
        if (request.submitNumber != null && submit == null) return null
        val input = request.kind == UiActionKind.Type
        val consequential = request.declaredConsequential ||
            isConsequential(target?.fields().orEmpty() + submit?.fields().orEmpty(), extraConsequentialKeywords)
        val effects = mutableListOf<String>()
        val targetText = target?.label ?: "the current Logistics screen"
        when (request.kind) {
            UiActionKind.Click -> effects += "Activate $targetText"
            UiActionKind.LongClick -> effects += "Long-press $targetText"
            UiActionKind.Type -> effects += "Enter text into $targetText"
            UiActionKind.ScrollForward -> effects += "Scroll forward from $targetText"
            UiActionKind.ScrollBackward -> effects += "Scroll back from $targetText"
            UiActionKind.Back -> effects += "Go back from $targetText"
            UiActionKind.OpenApp -> effects += "Open the Logistics app"
            UiActionKind.Wait -> effects += "Wait without changing the screen"
        }
        if (submit != null) effects += "Activate ${submit.label} to submit"
        return ActionPreview(
            kind = request.kind,
            number = request.number,
            targetLabel = targetText,
            targetId = target?.id,
            effects = effects,
            consequential = consequential,
            input = input,
            requiresOnce = input || consequential,
            entry = target,
            submitEntry = submit,
        )
    }

    fun isStale(expected: ScreenEntry?, current: List<ScreenEntry>, number: Int): Boolean {
        if (expected == null) return current.none { it.number == number }
        val now = current.firstOrNull { it.number == number } ?: return true
        return now.type != expected.type || now.label != expected.label || now.id != expected.id
    }

    private fun ScreenEntry.fields() = subtreeTexts + listOf(id)

    /**
     * Five-language consequential detection over text, description, hint, component ID and
     * descendant text (all collected into subtreeTexts by the observer). English matches whole
     * words after NFKC/case normalization; CJK matches by substring. Developer keywords only add.
     */
    fun isConsequential(fields: List<String?>, extra: Set<String> = emptySet()): Boolean {
        val keywords = SDK_KEYWORDS + extra.map { normalize(it) }.filter { it.isNotEmpty() }
        return fields.any { field ->
            if (field.isNullOrBlank()) return@any false
            val value = normalize(field)
            keywords.any { keyword ->
                if (keyword.any { it.code > 127 }) value.contains(keyword)
                else Regex("\\b${Regex.escape(keyword)}\\b").containsMatchIn(value)
            }
        }
    }

    internal fun normalize(value: String): String =
        Normalizer.normalize(value.replace(camelCase, "$1 $2"), Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(formatting, "")
            .replace(separators, " ")
            .trim()

    private val camelCase = Regex("([a-z])([A-Z])")
    private val formatting = Regex("\\p{Cf}+")
    private val separators = Regex("[\\p{P}\\s\\p{Z}]+")

    private val SDK_KEYWORDS = listOf(
        "submit", "send", "pay", "payment", "delete", "remove", "confirm and pay",
        "place order", "buy now", "checkout",
        "提交", "送出", "发送", "發送", "支付", "付款", "删除", "刪除", "移除", "结账", "結帳",
        "送信", "支払", "削除", "注文する", "注文を確定", "購入",
        "전송", "결제", "삭제", "주문하다", "주문을 확정", "구매",
    )
}
