package io.github.inquirydev.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LogisticsTreeTest {
    @Test fun visibleFixtureNodesProduceAnIndentedSnapshot() {
        val tree = Node(children = listOf(
            Node("fixture_lookup_a17", children = listOf(
                Node("fixture_heading"),
                Node("fixture_delivered_a17"),
                Node("fixture_order_b24", visible = false),
            )),
        ))

        assertEquals(
            "Inquiry Logistics (dev.inquiry.logistics)\n" +
                "  1 Heading: Order A17 [enabled]\n  2 Text: Delivered [enabled]",
            LogisticsTree.observe(tree).tree,
        )
    }

    @Test fun offscreenPageHeadingDoesNotAppear() {
        val tree = Node("fixture_orders", children = listOf(
            Node("fixture_heading", visible = false),
            Node("fixture_order_d42"),
            Node("fixture_not_delivered_d42"),
        ))
        assertEquals(
            "Inquiry Logistics (dev.inquiry.logistics)\n" +
                "  1 Text: Order D42 [enabled]\n  2 Text: Not delivered [enabled]",
            LogisticsTree.observe(tree).tree,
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
            "fixture_manual_continue" to "authentication",
            "fixture_sign_in" to "authentication",
        )
        for ((id, reason) in roles) {
            val tree = Node("fixture_lookup_a17", children = listOf(Node("fixture_delivered_a17"), Node(id)))
            assertEquals(Observation("waiting_for_user", reason, "dev.inquiry.logistics"), LogisticsTree.observe(tree))
        }
    }

    @Test fun protectedNodeSuppressesAllContent() {
        val tree = Node("fixture_orders", children = listOf(Node("fixture_order_a17"), Node(sensitive = true)))
        assertEquals(Observation("waiting_for_user", "protected_input", "dev.inquiry.logistics"),
            LogisticsTree.observe(tree))
    }

    @Test fun protectedWindowSuppressesAnOtherwiseRecognizedPage() {
        val tree = Node("fixture_lookup_a17", children = listOf(Node("fixture_delivered_a17")), protectedWindow = true)
        assertEquals(Observation("waiting_for_user", "protected_window", "dev.inquiry.logistics"),
            LogisticsTree.observe(tree))
    }

    @Test fun imageOnlyAndUnrecognizedScreensHaveNoTree() {
        assertEquals(Observation("unreadable"), LogisticsTree.observe(Node("fixture_image_only")))
        assertEquals(Observation("unexpected_screen"), LogisticsTree.observe(Node("fixture_other_page")))
        val wrongWindow = Node("fixture_orders", children = listOf(Node("fixture_order_a17", inTargetWindow = false)))
        assertEquals(Observation("unexpected_screen"), LogisticsTree.observe(wrongWindow))
    }

    private data class Node(
        override val id: String? = null,
        override val visible: Boolean = true,
        val children: List<Node> = emptyList(),
        override val sensitive: Boolean = false,
        override val inTargetWindow: Boolean = true,
        override val protectedWindow: Boolean = false,
    ) : VisibleNode {
        override val enabled = true
        override val container get() = id == null
        override val childCount get() = children.size
        override fun child(index: Int): VisibleNode = children[index]
    }
}
