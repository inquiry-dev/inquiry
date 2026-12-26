@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class, io.github.inquirydev.InternalUiOperationApi::class)

package io.github.inquirydev.ui

import io.github.inquirydev.LogisticsActionRequest
import io.github.inquirydev.UiActionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenActionsTest {
    @Test fun entriesMatchLineNumbersAndCarrySubtreeText() {
        val tree = Node("fixture_orders", children = listOf(
            Node("fixture_heading", text = "Orders", type = "Heading"),
            Node("fixture_order_b24", text = "Order B24", type = "Group", clickable = true, children = listOf(
                Node(text = "Not delivered"),
            )),
            Node("fixture_search_button", text = "Search", type = "Button", clickable = true),
        ))
        val observed = VisibleScreen.observe(tree, "dev.inquiry.logistics", "Inquiry Logistics")
        assertEquals("observed", observed.status)
        assertEquals(listOf(1, 2, 3, 4), observed.entries.map { it.number })
        assertEquals(listOf("Order B24", "Not delivered", "Search"), observed.entries.drop(1).map { it.label })
        assertTrue(observed.entries[1].subtreeTexts.contains("Not delivered"))
        assertTrue(observed.entries[1].clickable)
    }

    @Test fun englishWholeWordFullHalfWidthAndCaseMatchConsequential() {
        assertTrue(ScreenActions.isConsequential(listOf("Submit order")))
        assertTrue(ScreenActions.isConsequential(listOf("SUBMIT")))
        assertTrue(ScreenActions.isConsequential(listOf("Ｓｕｂｍｉｔ")))
        assertFalse(ScreenActions.isConsequential(listOf("Submitter enters")))
        assertFalse(ScreenActions.isConsequential(listOf("Resubmit")))
    }

    @Test fun fiveLanguageChildAndIdTextMatchConsequential() {
        val cases = listOf(
            listOf("提交訂單"), listOf("提交订单"), listOf("注文を確定"), listOf("주문을 확정"),
            listOf(null, "fixture_submit_button"), listOf("Delete order"),
        )
        for (fields in cases) assertTrue("expected consequential for $fields", ScreenActions.isConsequential(fields))
        // Developer may only tighten: extra keywords add matches, SDK defaults remain.
        assertTrue(ScreenActions.isConsequential(listOf("dispatch van"), setOf("dispatch van")))
        assertTrue(ScreenActions.isConsequential(listOf("提交訂單"), setOf("dispatch van")))
        assertFalse(ScreenActions.isConsequential(listOf("dispatch van")))
    }

    @Test fun typePreviewIsOnceAndCombinedSubmitStatesBothEffects() {
        val entries = listOf(
            entry(1, "Search orders", id = "fixture_search", editable = true, type = "EditText"),
            entry(2, "Search", id = "fixture_search_button", clickable = true, type = "Button"),
        )
        val typed = ScreenActions.preview(entries, LogisticsActionRequest(UiActionKind.Type, 1, null, "B24", null, false))
        assertNotNull(typed)
        assertTrue(typed!!.input)
        assertTrue(typed.requiresOnce)
        assertEquals(1, typed.effects.size)

        val combined = ScreenActions.preview(entries,
            LogisticsActionRequest(UiActionKind.Type, 1, 2, "B24", null, false))
        assertNotNull(combined)
        assertEquals(2, combined!!.effects.size)
        assertTrue(combined.requiresOnce)
        assertTrue(combined.effects[0].contains("Search orders"))
        assertTrue(combined.effects[1].contains("Search"))
    }

    @Test fun typePreviewShowsExactFullInputActualFieldAndBothEffects() {
        val entries = listOf(
            entry(1, "Search orders", id = "fixture_search", editable = true, type = "EditText"),
            entry(2, "Search", id = "fixture_search_button", clickable = true, type = "Button"),
        )
        val exact = "B24-ü order 42"
        val combined = ScreenActions.preview(entries,
            LogisticsActionRequest(UiActionKind.Type, 1, 2, exact, null, false))
        assertNotNull(combined)
        assertTrue(combined!!.requiresOnce)
        assertEquals("exact full input must be shown in its own effect: ${combined.effects}", 2, combined.effects.size)
        assertTrue("input effect must contain the exact text: ${combined.effects[0]}",
            combined.effects[0].contains(exact))
        assertTrue("input effect must name the actual field: ${combined.effects[0]}",
            combined.effects[0].contains("fixture_search"))
        assertTrue("input effect must name the field label: ${combined.effects[0]}",
            combined.effects[0].contains("Search orders"))
        assertTrue("submit effect must remain listed: ${combined.effects[1]}",
            combined.effects[1].contains("Search"))
    }

    @Test fun staleNumberIsDetectedForDescendantStateAndSensitiveChanges() {
        val base = entry(2, "Search", id = "fixture_search_button", clickable = true, type = "Button")
        val descendantChanged = base.copy(subtreeTexts = listOf("Search", "Delete order"))
        val disabledChanged = base.copy(enabled = false)
        val editableChanged = base.copy(editable = true)
        val clickableChanged = base.copy(clickable = false)
        for (changed in listOf(descendantChanged, disabledChanged, editableChanged, clickableChanged)) {
            assertTrue("expected stale for $changed", ScreenActions.isStale(base, listOf(changed), 2))
        }
        assertFalse(ScreenActions.isStale(base, listOf(base), 2))
    }

    @Test fun declaredOrKeywordConsequentialClickIsFixedOnce() {
        val entries = listOf(
            entry(1, "Order B24", clickable = true),
            entry(2, "Submit order", clickable = true),
        )
        val declared = ScreenActions.preview(entries,
            LogisticsActionRequest(UiActionKind.Click, 1, null, null, null, true))
        assertTrue(declared!!.consequential)
        assertTrue(declared.requiresOnce)
        val keyword = ScreenActions.preview(entries,
            LogisticsActionRequest(UiActionKind.Click, 2, null, null, null, false))
        assertTrue(keyword!!.consequential)
        assertTrue(keyword.requiresOnce)
        val plain = ScreenActions.preview(entries,
            LogisticsActionRequest(UiActionKind.Click, 1, null, null, null, false))
        assertFalse(plain!!.consequential)
        assertFalse(plain.requiresOnce)
        assertNull(ScreenActions.preview(entries,
            LogisticsActionRequest(UiActionKind.Click, 99, null, null, null, false)))
    }

    @Test fun staleNumberIsDetectedAfterScreenChange() {
        val before = listOf(entry(1, "Order B24", clickable = true))
        val after = listOf(entry(1, "Order C31", clickable = true))
        assertTrue(ScreenActions.isStale(before[0], after, 1))
        assertFalse(ScreenActions.isStale(before[0], before, 1))
        assertTrue(ScreenActions.isStale(before[0], emptyList(), 1))
    }

    @Test fun missingFirstChildNeverRedirectsTheApprovedClickToTheNextButton() {
        val red = Node(text = "Red", clickable = true)
        val blue = Node(text = "Blue", clickable = true)
        val children = mutableListOf<Node?>(red, blue)
        val tree = Node(children = children)
        val approved = VisibleScreen.observe(tree, "dev.inquiry.logistics", "Inquiry Logistics")
        assertEquals("Red", approved.entries.first().label)
        children[0] = null
        assertEquals("unreadable", VisibleScreen.observe(tree, "dev.inquiry.logistics", "Inquiry Logistics").status)
        val accepted = VisibleScreen.perform(tree, "dev.inquiry.logistics", "Inquiry Logistics", 1, UiActionKind.Click, null)
        assertTrue(red.performed.isEmpty())
        assertTrue("Blue must not inherit Red's number", blue.performed.isEmpty())
        assertFalse(accepted)
    }

    @Test fun laterInvalidNodeBlocksBothEarlierEffectAndEditableReadback() {
        for (invalid in listOf(null, Node(sensitive = true), Node(hint = "Verification code"),
            Node(protectedWindow = true), Node(inTargetWindow = false), Node(unreadableScreen = true))) {
            val field = Node(text = "B24", editable = true)
            val tree = Node(children = listOf(field, invalid))
            assertNull(VisibleScreen.numberedText(tree, 1))
            assertFalse(VisibleScreen.perform(tree, "dev.inquiry.logistics", "Inquiry Logistics", 1, UiActionKind.Type, "D42"))
            assertTrue(field.performed.isEmpty())
        }
    }

    @Test fun reorderingUnlabelledClickTargetsInvalidatesIdenticalNumberedLabels() {
        val red = Node("red", clickable = true, children = listOf(Node(text = "Details")))
        val blue = Node("blue", clickable = true, children = listOf(Node(text = "Details")))
        fun snapshot(vararg rows: Node) = VisibleScreen.observe(Node(children = rows.toList()),
            "dev.inquiry.logistics", "Inquiry Logistics").entries
        val approved = snapshot(red, blue)
        assertFalse(ScreenActions.isWholeSnapshotStale(approved, snapshot(red, blue)))
        assertTrue(ScreenActions.isWholeSnapshotStale(approved, snapshot(blue, red)))
    }

    @Test fun performClicksNumberedNodeAndScrollsScrollableAncestor() {
        val button = Node(text = "Search", type = "Button", clickable = true)
        val row = Node(text = "Order B24", clickable = true)
        val tree = Node(scrollable = true, children = listOf(
            Node("fixture_heading", text = "Orders", type = "Heading"),
            row,
            button,
        ))
        assertTrue(VisibleScreen.perform(tree, "dev.inquiry.logistics", "Inquiry Logistics", 3, UiActionKind.Click, null))
        assertEquals(listOf(UiActionKind.Click), button.performed.map { it.first })
        // Number 2 is the row inside the scrollable root; scroll uses the scrollable ancestor.
        assertTrue(VisibleScreen.perform(tree, "dev.inquiry.logistics", "Inquiry Logistics", 2, UiActionKind.ScrollForward, null))
        assertEquals(listOf(UiActionKind.ScrollForward), tree.performed.map { it.first })
        assertFalse(VisibleScreen.perform(tree, "dev.inquiry.logistics", "Inquiry Logistics", 99, UiActionKind.Click, null))
    }

    @Test fun performTypeSetsTextOnlyOnEditableNumberedNode() {
        val field = Node("fixture_search", hint = "Search orders", type = "EditText", editable = true)
        val tree = Node(children = listOf(
            Node("fixture_orders_heading", text = "Orders", type = "Heading"),
            field,
        ))
        assertTrue(VisibleScreen.perform(tree, "dev.inquiry.logistics", "Inquiry Logistics", 2, UiActionKind.Type, "B24"))
        // Heading is line 1 only if it has a label; field has no text/description so it may not be numbered.
        // The SDK numbers editable fields by their hint so the model can address them.
        assertEquals(listOf("B24"), field.performed.map { it.second })
    }

    private fun entry(number: Int, label: String, id: String? = null, type: String = "Text",
        clickable: Boolean = false, editable: Boolean = false) = ScreenEntry(
        number, type, label, id, enabled = true, clickable = clickable, longClickable = false,
        editable = editable, scrollable = false, subtreeTexts = listOf(label),
    )

    private class Node(
        override val id: String? = null,
        override val visible: Boolean = true,
        val children: List<Node?> = emptyList(),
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
        override val clickable: Boolean = false,
        override val longClickable: Boolean = false,
        override val editable: Boolean = false,
        override val scrollable: Boolean = false,
    ) : VisibleNode {
        val performed = mutableListOf<Pair<UiActionKind, String?>>()
        override val container get() = children.isNotEmpty()
        override val childCount get() = children.size
        override fun child(index: Int): VisibleNode? = children[index]
        override fun perform(kind: UiActionKind, text: String?): Boolean {
            performed += kind to text
            return enabled
        }
    }
}
