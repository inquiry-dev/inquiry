@file:OptIn(io.github.inquirydev.InternalUiOperationApi::class)

package io.github.inquirydev.ui

import android.graphics.Rect
import io.github.inquirydev.LogisticsActionRequest
import io.github.inquirydev.UiActionKind
import java.text.Normalizer
import java.util.Locale

/** Includes unnumbered ancestors because one of them may actually receive a click or scroll. */
internal data class NodeAddress(
    val indexInParent: Int,
    val id: String?,
    val type: String,
    val enabled: Boolean,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
)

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
    val sensitive: Boolean = false,
    val address: List<NodeAddress> = emptyList(),
) {
    /**
     * Verified visible bounds of this entry, captured at observation time for display
     * (the approval outline) only. A body property, so bounds never affect entry
     * equality or staleness: acting stays numbered-node based, never coordinate based.
     */
    var screenBounds: Rect? = null
}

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
    val inputText: String? = null,
    /** Verified visible bounds of the addressed field/control and submit control, for the outline. */
    val targetBounds: Rect? = null,
    val submitBounds: Rect? = null,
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
            UiActionKind.Type -> effects += "Enter text \"${request.text.orEmpty()}\" into $targetText (${target?.id ?: "no id"})"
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
            inputText = request.text.takeIf { input },
            targetBounds = target?.screenBounds?.let(::Rect),
            submitBounds = submit?.screenBounds?.let(::Rect),
        )
    }

    /**
     * A numbered address is fresh only when every recorded trait still matches, including
     * descendant/submit-control text and enabled/editable/clickable/sensitive state, so a
     * coincidental renumbering after a screen change is never silently accepted.
     */
    fun isStale(expected: ScreenEntry?, current: List<ScreenEntry>, number: Int): Boolean {
        if (expected == null || expected.number != number) return true
        val now = current.firstOrNull { it.number == number } ?: return true
        return now != expected
    }

    /** Numbers absent from the model-visible snapshot for the current Task. Missing is never fresh. */
    fun missingNumbers(recorded: List<ScreenEntry>?, numbers: List<Int>): List<Int> =
        numbers.filter { number -> recorded?.none { it.number == number } ?: true }

    /**
     * A snapshot is fresh only as a whole: every entry (including non-addressed headings and
     * descendants) must still match exactly. A change anywhere invalidates the address book,
     * so an unchanged addressed number on a changed screen is never silently accepted.
     */
    fun isWholeSnapshotStale(recorded: List<ScreenEntry>?, current: List<ScreenEntry>): Boolean =
        recorded == null || recorded != current

    /**
     * The one editable node exempt from protected-input handling is the bundled synthetic
     * Logistics fixture's search field in the same-signed fixture package. The same view id in
     * any other package, any password node, and every other editable node stay protected.
     */
    fun isTrustedFixtureSearch(targetPackage: String, nodePackage: String?, viewIdResourceName: String?): Boolean =
        targetPackage == TRUSTED_FIXTURE_PACKAGE && nodePackage == TRUSTED_FIXTURE_PACKAGE &&
            viewIdResourceName == "$TRUSTED_FIXTURE_PACKAGE:id/fixture_search"

    internal const val TRUSTED_FIXTURE_PACKAGE = "dev.inquiry.logistics"

    /**
     * Identity of a typing target after text was entered. Label/subtree text legitimately change
     * to the entered text, so identity compares type, id and capability/state traits only.
     */
    fun identityMatchesTypeTarget(expected: ScreenEntry, now: ScreenEntry): Boolean =
        now.number == expected.number && now.address == expected.address &&
            now.type == expected.type && now.id == expected.id && now.editable == expected.editable &&
            now.enabled == expected.enabled && now.clickable == expected.clickable &&
            now.longClickable == expected.longClickable && now.scrollable == expected.scrollable &&
            now.sensitive == expected.sensitive && !now.sensitive && now.editable

    /** A combined type+submit may submit only after a successful, uncancelled type on the fresh target. */
    fun canSubmitAfterType(
        typed: Boolean,
        cancelled: Boolean,
        targetFresh: Boolean,
        enteredText: String?,
        expectedText: String?,
        submitFresh: Boolean,
    ): Boolean = typed && !cancelled && targetFresh && enteredText == expectedText && submitFresh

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

/**
 * Latest model-visible snapshot per current Task. Internal freshness observations are not
 * recorded here; only trees actually returned to the model become addressable. A Task's
 * snapshot is dropped when a read or action hands over to the User, when the content changes
 * under an overlay and at a restarted handoff's check; all are dropped on disconnect.
 */
internal class ModelSnapshotStore {
    private val snapshots = mutableMapOf<String, List<ScreenEntry>>()

    @Synchronized fun record(taskId: String, entries: List<ScreenEntry>) {
        snapshots[taskId] = entries.toList()
    }

    @Synchronized fun recorded(taskId: String): List<ScreenEntry>? = snapshots[taskId]

    @Synchronized fun invalidate(taskId: String) {
        snapshots.remove(taskId)
    }

    /** Drop every Task snapshot (service disconnect/destroy). */
    @Synchronized fun clear() {
        snapshots.clear()
    }
}
