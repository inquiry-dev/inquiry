@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class VisibleScreenTest {
    @Test fun currentVisibleLabelsWinEvenWhenTheResourceIdsStayTheSame() {
        val tree = Node("fixture_lookup_a17", children = listOf(
            Node("fixture_heading", text = "Shipment Q71", type = "Heading"),
            Node("fixture_delivered_a17", text = "Held at depot", enabled = false),
        ))
        val snapshot = observe(tree)
        assertEquals("observed", snapshot.status)
        assertEquals("Inquiry Logistics (dev.inquiry.logistics)\n" +
            "  1 Heading: Shipment Q71 [enabled]\n  2 Text: Held at depot [disabled]", snapshot.tree)
    }

    @Test fun unfamiliarBenignStructuresKeepTheirVisibleHierarchy() {
        val tree = Node("new_page", children = listOf(
            Node("panel", description = "Pickup options", type = "Group", children = listOf(
                Node(text = "Depot hours"),
                Node("new_control", text = "Find pickup point", type = "Button", enabled = false),
                Node(text = "Hidden information", visible = false),
            )),
        ))
        assertEquals("Inquiry Logistics (dev.inquiry.logistics)\n" +
            "  1 Group: Pickup options [enabled]\n    2 Text: Depot hours [enabled]\n" +
            "    3 Button: Find pickup point [disabled]", observe(tree).tree)
    }

    @Test fun sensitiveTextInAllFiveLanguagesSuppressesTheWholeScreenWithNeutralIds() {
        val roles = listOf(
            Node("neutral", hint = "Verification code"),
            Node("neutral", text = "請輸入驗證碼"),
            Node("neutral", description = "请输入验证码"),
            Node("neutral", text = "認証コードを入力"),
            Node("neutral", hint = "인증 코드 입력"),
        )
        for (role in roles) {
            val tree = Node("fixture_lookup_a17", children = listOf(
                Node("fixture_delivered_a17", text = "Held at depot"), role,
            ))
            assertEquals(Observation("waiting_for_user", "verification_code", "dev.inquiry.logistics"),
                observe(tree))
        }
    }

    @Test fun contextualWarningsSuppressEvenAnOtherwiseReadableScreen() {
        for ((message, reason) in mapOf(
            "Enter the code sent by text" to "verification_code",
            "Enter your card number to confirm" to "payment_credentials",
            "Verify your sign-in" to "authentication",
        )) {
            val tree = Node(children = listOf(
                Node(text = "Shipment held at depot"),
                Node(children = listOf(Node("row", text = message))),
            ))
            assertEquals(Observation("waiting_for_user", reason, "dev.inquiry.logistics"), observe(tree))
        }
    }

    @Test fun visibleFixtureNodesProduceAnIndentedSnapshot() {
        val tree = Node(children = listOf(
            Node("fixture_lookup_a17", children = listOf(
                Node("fixture_heading", text = "Order A17", type = "Heading"),
                Node("fixture_delivered_a17", text = "Delivered", state = "Confirmed"),
                Node("fixture_order_b24", visible = false, text = "Order B24"),
            )),
        ))

        assertEquals(
            "Inquiry Logistics (dev.inquiry.logistics)\n" +
                "  1 Heading: Order A17 [enabled]\n  2 Text: Delivered [enabled, Confirmed]",
            observe(tree).tree,
        )
    }

    @Test fun offscreenPageHeadingDoesNotAppear() {
        val tree = Node("fixture_orders", children = listOf(
            Node("fixture_heading", visible = false, text = "Orders", type = "Heading"),
            Node("fixture_order_d42", text = "Order D42"),
            Node("fixture_not_delivered_d42", text = "Not delivered"),
        ))
        assertEquals(
            "Inquiry Logistics (dev.inquiry.logistics)\n" +
                "  1 Text: Order D42 [enabled]\n  2 Text: Not delivered [enabled]",
            observe(tree).tree,
        )
    }

    @Test fun sensitiveRolesDiscardTheWholePageInEveryFixtureLanguage() {
        val roles = mapOf(
            "verification_code" to "verification_code",
            "驗證碼" to "verification_code",
            "验证码" to "verification_code",
            "認証コード" to "verification_code",
            "인증 코드" to "verification_code",
            "ＣＶＶ" to "payment_credentials",
            "unlock_pin" to "authentication",
            "fixture_sign_in" to "authentication",
        )
        for ((id, reason) in roles) {
            val tree = Node("fixture_lookup_a17", children = listOf(Node("fixture_delivered_a17"), Node(id)))
            assertEquals(Observation("waiting_for_user", reason, "dev.inquiry.logistics"), observe(tree))
        }
    }

    @Test fun protectedNodeSuppressesAllContent() {
        val tree = Node("fixture_orders", children = listOf(Node("fixture_order_a17"), Node(sensitive = true)))
        assertEquals(Observation("waiting_for_user", "protected_input", "dev.inquiry.logistics"),
            observe(tree))
    }

    @Test fun protectedWindowSuppressesAnOtherwiseRecognizedPage() {
        val tree = Node("fixture_lookup_a17", children = listOf(Node("fixture_delivered_a17")), protectedWindow = true)
        assertEquals(Observation("waiting_for_user", "protected_window", "dev.inquiry.logistics"),
            observe(tree))
    }

    @Test fun imageOnlyAndUnrecognizedScreensHaveNoTree() {
        val imageScreen = Node("fixture_image_only", unreadableScreen = true, children = listOf(
            Node(text = "Order B24"),
        ))
        assertEquals(Observation("unreadable"), observe(imageScreen))
        assertEquals(Observation("unexpected_screen"), observe(Node("fixture_other_page")))
        val wrongWindow = Node("fixture_orders", children = listOf(Node("fixture_order_a17", inTargetWindow = false)))
        assertEquals(Observation("unexpected_screen"), observe(wrongWindow))
    }

    private fun observe(node: VisibleNode) = VisibleScreen.observe(node, "dev.inquiry.logistics", "Inquiry Logistics")

    private data class Node(
        override val id: String? = null,
        override val visible: Boolean = true,
        val children: List<Node> = emptyList(),
        override val sensitive: Boolean = false,
        override val inTargetWindow: Boolean = true,
        override val protectedWindow: Boolean = false,
        override val text: String? = null,
        override val description: String? = null,
        override val hint: String? = null,
        override val state: String? = null,
        override val type: String = "Text",
        override val enabled: Boolean = true,
        override val unreadableScreen: Boolean = false,
    ) : VisibleNode {
        override val container get() = children.isNotEmpty()
        override val childCount get() = children.size
        override fun child(index: Int): VisibleNode = children[index]
    }
}
