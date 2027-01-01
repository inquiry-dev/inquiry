@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.graphics.Rect
import io.github.inquirydev.UiActionKind
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** One visible accessibility node from the current Target App window. */
internal interface VisibleNode : AutoCloseable {
    val id: String?
    val text: String? get() = null
    val description: String? get() = null
    val hint: String? get() = null
    val state: String? get() = null
    val type: String get() = "Text"
    val visible: Boolean
    val sensitive: Boolean
    val protectedWindow: Boolean get() = false
    val unreadableScreen: Boolean get() = false
    val inTargetWindow: Boolean
    val enabled: Boolean
    val container: Boolean
    val childCount: Int
    val screenBounds: Rect? get() = null
    val clickable: Boolean get() = false
    val longClickable: Boolean get() = false
    val editable: Boolean get() = false
    val scrollable: Boolean get() = false
    fun child(index: Int): VisibleNode?
    fun perform(kind: UiActionKind, text: String?): Boolean = false
    override fun close() {}
}

@Serializable
internal data class Observation(
    val status: String,
    val reason: String? = null,
    val app: String? = null,
    val tree: String? = null,
    @Transient val entries: List<ScreenEntry> = emptyList(),
    @Transient val markers: List<ScreenMarker> = emptyList(),
    @Transient val imageOnly: Boolean = false,
    /** The Target App window is listed, but Android gives no content for it. */
    @Transient val withoutContent: Boolean = false,
)

internal object VisibleScreen {
    fun observe(
        root: VisibleNode,
        targetPackage: String,
        appLabel: String,
        forScreenshot: Boolean = false,
        operation: Operation? = null,
    ): Observation {
        val lines = mutableListOf<String>()
        val markers = mutableListOf<ScreenMarker>()
        val entries = mutableListOf<ScreenEntry>()
        val chain = mutableListOf<VisibleNode>()
        val address = mutableListOf<NodeAddress>()
        var receiver: VisibleNode? = null
        var entered: String? = null
        var visited = 0
        var hasVisibleDetail = false
        var unreadableScreen = false

        fun visit(node: VisibleNode, depth: Int, indentation: Int, indexInParent: Int): List<String> {
            if (!node.inTargetWindow) throw Stop("unexpected_screen")
            if (node.protectedWindow) throw Stop("waiting_for_user", "protected_window")
            if (!node.visible) return emptyList()
            if (++visited > 128 || depth > 24) throw Stop("unreadable")
            if (node.sensitive) throw Stop("waiting_for_user", "protected_input")

            chain += node
            address += NodeAddress(indexInParent, node.id, node.type, node.enabled, node.clickable,
                node.longClickable, node.editable, node.scrollable)
            val text = node.text
            val description = node.description
            val hint = node.hint
            val state = node.state
            val reason = sensitiveRole(node.id?.substringAfterLast('/'), text, description, hint, state)
            if (reason != null) throw Stop("waiting_for_user", reason)
            unreadableScreen = unreadableScreen || node.unreadableScreen

            val label = sequenceOf(text, description).mapNotNull(::displayText).firstOrNull()
                ?: if (node.editable) displayText(hint) else null
            val ownTexts = listOfNotNull(text, description, hint, state).mapNotNull(::displayText)
            var entryIndex = -1
            if (label != null) {
                val type = node.type
                if (type != "Heading") hasVisibleDetail = true
                val enabled = if (node.enabled) "enabled" else "disabled"
                val states = listOfNotNull(enabled, displayText(state)).joinToString(", ")
                val number = lines.size + 1
                if (operation != null) {
                    if (number == operation.number) receiver = chain.receiver(operation.kind)
                    if (number == operation.readbackNumber && node.editable) entered = text
                }
                lines += "  ".repeat(indentation) + "$number $type: $label [$states]"
                entryIndex = entries.size
                entries += ScreenEntry(number, type, label, node.id?.substringAfterLast('/'), node.enabled,
                    node.clickable, node.longClickable, node.editable, node.scrollable, ownTexts, address = address.toList())
                // Verified visible bounds for display outline only (never for acting);
                // absent/empty bounds stay null and the outline keeps the whole window.
                entries[entryIndex] = entries[entryIndex].apply {
                    screenBounds = node.screenBounds?.let { Rect(it) }?.takeIf { !it.isEmpty }
                }
                if (forScreenshot) {
                    val bounds = node.screenBounds ?: throw Stop("unreadable")
                    if (bounds.isEmpty) throw Stop("unreadable")
                    markers += ScreenMarker(number, bounds)
                }
            }
            val childIndent = indentation + if (label != null || node.container && node.id != null) 1 else 0
            val subtree = ownTexts.toMutableList()
            for (index in 0 until node.childCount) {
                val child = node.child(index) ?: throw Stop("unreadable")
                try {
                    subtree += visit(child, depth + 1, childIndent, index)
                } finally {
                    // Only the selected receiver (possibly an ancestor) survives its subtree.
                    if (child !== receiver) child.close()
                }
            }
            if (entryIndex >= 0) {
                // copy() drops body properties, so carry the display bounds across explicitly.
                val previous = entries[entryIndex]
                entries[entryIndex] = previous.copy(subtreeTexts = subtree)
                    .apply { screenBounds = previous.screenBounds }
            }
            chain.removeAt(chain.lastIndex)
            address.removeAt(address.lastIndex)
            return subtree
        }

        return try {
            visit(root, 0, 0, 0)
            when {
                unreadableScreen && !forScreenshot -> Observation("unreadable")
                lines.isEmpty() -> Observation("unexpected_screen")
                !hasVisibleDetail -> Observation("unreadable")
                else -> {
                    val name = displayText(appLabel) ?: targetPackage
                    Observation("observed", app = targetPackage,
                        tree = "$name ($targetPackage)\n" + lines.joinToString("\n"),
                        entries = entries, markers = markers, imageOnly = unreadableScreen).also {
                        if (!forScreenshot) operation?.onChecked(it, receiver, entered)
                    }
                }
            }
        } catch (stop: Stop) {
            Observation(stop.status, stop.reason, targetPackage.takeIf { stop.reason != null })
        } finally {
            if (receiver !== root) receiver?.close()
        }
    }

    /** A node is borrowed only inside [onChecked], after the entire tree has passed inspection. */
    class Operation(
        val number: Int?,
        val kind: UiActionKind,
        val readbackNumber: Int? = null,
        val onChecked: (Observation, VisibleNode?, String?) -> Unit,
    )

    private fun List<VisibleNode>.receiver(kind: UiActionKind): VisibleNode? = when (kind) {
        UiActionKind.Click -> lastOrNull { it.clickable }
        UiActionKind.LongClick -> lastOrNull { it.longClickable }
        UiActionKind.Type -> last().takeIf { it.editable }
        UiActionKind.ScrollForward, UiActionKind.ScrollBackward -> lastOrNull { it.scrollable }
        else -> null
    }

    fun perform(
        root: VisibleNode,
        targetPackage: String,
        appLabel: String,
        number: Int,
        kind: UiActionKind,
        text: String?,
    ): Boolean {
        var accepted = false
        observe(root, targetPackage, appLabel, operation = Operation(number, kind) { _, node, _ ->
            accepted = node?.perform(kind, text) == true
        })
        return accepted
    }

    fun numberedText(root: VisibleNode, number: Int): String? {
        var result: String? = null
        observe(root, "", "", operation = Operation(null, UiActionKind.Type, number) { _, _, entered ->
            result = entered
        })
        return result
    }

    private fun displayText(value: String?): String? =
        value?.replace(displaySeparators, " ")?.trim()?.take(80)?.takeIf(String::isNotEmpty)

    private class Stop(val status: String, val reason: String? = null) : RuntimeException()

    fun sensitiveRole(vararg labels: String?): String? {
        for (label in labels) {
            if (label.isNullOrBlank()) continue
            if (label.length > 4096) return "protected_input"
            val role = Normalizer.normalize(label.replace(camelCase, "$1 $2"), Normalizer.Form.NFKC)
                .lowercase(Locale.ROOT).replace(formatting, "").replace(roleSeparators, " ")
            when {
                verification.containsMatchIn(role) -> return "verification_code"
                payment.containsMatchIn(role) -> return "payment_credentials"
                authentication.containsMatchIn(role) -> return "authentication"
            }
        }
        return null
    }

    private val displaySeparators = Regex("[\\p{Cc}\\p{Cf}\\s\\p{Z}]+")
    private val roleSeparators = Regex("[\\p{P}\\s\\p{Z}]+")
    private val formatting = Regex("\\p{Cf}+")
    private val camelCase = Regex("([a-z])([A-Z])")
    private val authentication = Regex(
        "\\b(password|passcode|pin|sign in|log in|login|biometrics?|face id|touch id|unlock)\\b" +
            "|密碼|密码|登入|登录|生物辨識|生物识别|パスワード|暗証番号|ログイン|生体認証|비밀번호|생체\\s*인증|로그인",
    )
    private val verification = Regex(
        "\\b(verification codes?|authentication code|verify (your )?identity|otp|one time (code|password)|" +
            "two factor|2fa|enter (the |your )?code|verification complete)\\b" +
            "|驗證碼|验证码|認証コード|確認コード|인증\\s*코드|인증\\s*번호",
    )
    private val payment = Regex(
        "\\b(card number|security code|cvv|cvc)\\b|卡號|卡号|安全碼|安全码|カード番号|セキュリティコード|카드\\s*번호|보안\\s*코드",
    )
}
