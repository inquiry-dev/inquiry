package io.github.inquirydev.ui

import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.Serializable

internal const val LOGISTICS_PACKAGE = "dev.inquiry.logistics"
internal const val LOGISTICS_NAME = "Inquiry Logistics"

/** The Android adapter exposes structure and flags only. Fixture labels are supplied locally. */
internal interface VisibleNode : AutoCloseable {
    val id: String?
    val visible: Boolean
    val sensitive: Boolean
    val protectedWindow: Boolean get() = false
    val inTargetWindow: Boolean
    val enabled: Boolean
    val container: Boolean
    val childCount: Int
    fun child(index: Int): VisibleNode?
    override fun close() {}
}

@Serializable
internal data class Observation(
    val status: String,
    val reason: String? = null,
    val app: String? = null,
    val tree: String? = null,
)

internal object LogisticsTree {
    fun observe(root: VisibleNode): Observation {
        val lines = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var page: Page? = null
        var visited = 0
        var hasVisibleDetail = false

        fun visit(node: VisibleNode, depth: Int, indentation: Int, insidePage: Boolean) {
            if (!node.inTargetWindow) throw Stop("unexpected_screen")
            if (!node.visible) return
            if (++visited > 128 || depth > 24) throw Stop("unreadable")
            val id = node.id
            val sensitive = sensitiveRole(id) ?: when {
                node.protectedWindow -> "protected_window"
                node.sensitive -> "protected_input"
                else -> null
            }
            if (sensitive != null) throw Stop("waiting_for_user", sensitive)
            if (id == "fixture_image_only") throw Stop("unreadable")
            val newPage = pages[id]
            val item = when {
                newPage != null -> {
                    if (page != null) throw Stop("unexpected_screen")
                    page = newPage
                    null
                }
                id == "fixture_heading" && insidePage -> Item("Heading", checkNotNull(page).title)
                node.container && id == null -> null
                insidePage -> page?.items?.get(id) ?: throw Stop("unexpected_screen")
                else -> throw Stop("unexpected_screen")
            }
            if (id != null && !seen.add(id)) throw Stop("unexpected_screen")
            if (item != null) {
                if (id != "fixture_heading") hasVisibleDetail = true
                val state = if (node.enabled) "enabled" else "disabled"
                lines += "${"  ".repeat(indentation)}${lines.size + 1} ${item.type}: ${item.label.take(80)} [$state]"
            }
            val childIndent = indentation + if (item != null || newPage != null) 1 else 0
            for (index in 0 until node.childCount) {
                val child = node.child(index) ?: throw Stop("unreadable")
                child.use { visit(it, depth + 1, childIndent, insidePage || newPage != null) }
            }
        }

        return try {
            visit(root, 0, 0, false)
            if (page == null) Observation("unexpected_screen")
            else if (!hasVisibleDetail) Observation("unreadable")
            else Observation("observed", app = LOGISTICS_PACKAGE,
                tree = "$LOGISTICS_NAME ($LOGISTICS_PACKAGE)\n" + lines.joinToString("\n"))
        } catch (stop: Stop) {
            Observation(stop.status, stop.reason, LOGISTICS_PACKAGE.takeIf { stop.reason != null })
        }
    }

    private class Stop(val status: String, val reason: String? = null) : RuntimeException()
    private data class Item(val type: String, val label: String)
    private data class Page(val title: String, val items: Map<String, Item>)

    private val orders = mapOf("A17" to true, "B24" to false, "C31" to true, "D42" to false)
    private val pages = buildMap {
        put("fixture_home", Page(LOGISTICS_NAME, mapOf(
            "fixture_browse" to Item("Button", "Browse orders"),
            "fixture_status_image_button" to Item("Button", "Delivery status image"),
            "fixture_reset" to Item("Button", "Reset demo"),
        )))
        put("fixture_lookup_missing", Page("Order not found", mapOf(
            "fixture_try_again" to Item("Text", "Check the order number and try again."),
        )))
        val listItems = mutableMapOf<String, Item>()
        for ((order, delivered) in orders) {
            val code = order.lowercase(Locale.ROOT)
            val status = if (delivered) "Delivered" else "Not delivered"
            val statusId = if (delivered) "fixture_delivered_$code" else "fixture_not_delivered_$code"
            val statusItem = Item("Text", status)
            put("fixture_lookup_$code", Page("Order $order", mapOf(statusId to statusItem)))
            listItems["fixture_order_$code"] = Item("Text", "Order $order")
            listItems[statusId] = statusItem
        }
        put("fixture_orders", Page("Orders", listItems))
    }

    // These match role identifiers only. Dynamic node text, hints and descriptions are never read.
    private fun sensitiveRole(id: String?): String? {
        if (id == null) return null
        val role = Normalizer.normalize(id, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .replace('_', ' ').replace('-', ' ')
        return when {
            authentication.containsMatchIn(role) -> "authentication"
            verification.containsMatchIn(role) -> "verification_code"
            payment.containsMatchIn(role) -> "payment_credentials"
            else -> null
        }
    }

    private val authentication = Regex(
        "\\b(password|passcode|pin|sign in|manual continue|biometric)\\b|密碼|密码|パスワード|暗証番号|비밀번호|생체 인증",
    )
    private val verification = Regex(
        "\\b(verification code|otp|one time code)\\b|驗證碼|验证码|認証コード|인증 코드",
    )
    private val payment = Regex(
        "\\b(card number|security code|cvv|cvc)\\b|卡號|卡号|安全碼|安全码|カード番号|セキュリティコード|카드 번호|보안 코드",
    )
}
