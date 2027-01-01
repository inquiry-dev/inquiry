@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class, io.github.inquirydev.InternalUiOperationApi::class)

package io.github.inquirydev.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenSafetyTest {
    @Test fun snapshotsArePerTaskMissingIsNeverAcceptedAndInvalidationWorks() {
        val store = ModelSnapshotStore()
        val entries = listOf(entry(1, "Search orders", id = "fixture_search", editable = true, type = "EditText"))
        store.record("task-a", entries)
        assertEquals(entries, store.recorded("task-a"))
        assertNull("another Task must not inherit addresses", store.recorded("task-b"))
        assertEquals(listOf(2), ScreenActions.missingNumbers(store.recorded("task-a"), listOf(1, 2)))
        assertEquals(listOf(1), ScreenActions.missingNumbers(null, listOf(1)))
        assertTrue(ScreenActions.missingNumbers(store.recorded("task-a"), listOf(1)).isEmpty())
        store.invalidate("task-a")
        assertNull(store.recorded("task-a"))
        assertEquals(listOf(1), ScreenActions.missingNumbers(store.recorded("task-a"), listOf(1)))
    }

    @Test fun wholeSnapshotStalenessCatchesNonAddressedChangesAndClearDropsEverything() {
        val store = ModelSnapshotStore()
        val entries = listOf(
            entry(1, "Orders", type = "Heading"),
            entry(2, "Search", id = "fixture_search_button", clickable = true, type = "Button"),
        )
        store.record("task-a", entries)
        assertFalse(ScreenActions.isWholeSnapshotStale(store.recorded("task-a"), entries))
        // Only the non-addressed heading changed: the addressed entry is unchanged, but the
        // whole snapshot is stale and must be rejected and invalidated.
        val changed = listOf(entries[0].copy(label = "Changed", subtreeTexts = listOf("Changed")), entries[1])
        assertFalse(ScreenActions.isStale(entries[1], changed, 2))
        assertTrue(ScreenActions.isWholeSnapshotStale(store.recorded("task-a"), changed))
        assertTrue(ScreenActions.isWholeSnapshotStale(null, entries))
        store.clear()
        assertNull(store.recorded("task-a"))
    }

    @Test fun editableSearchExceptionIsLimitedToTheExactTrustedLogisticsFixture() {
        assertTrue(ScreenActions.isTrustedFixtureSearch(
            "dev.inquiry.logistics", "dev.inquiry.logistics", "dev.inquiry.logistics:id/fixture_search"))
        assertFalse("same view id in another package stays protected", ScreenActions.isTrustedFixtureSearch(
            "com.example.other", "com.example.other", "com.example.other:id/fixture_search"))
        assertFalse("fixture id under another target package stays protected", ScreenActions.isTrustedFixtureSearch(
            "com.example.other", "dev.inquiry.logistics", "dev.inquiry.logistics:id/fixture_search"))
        assertFalse("another field in the fixture package stays protected", ScreenActions.isTrustedFixtureSearch(
            "dev.inquiry.logistics", "dev.inquiry.logistics", "dev.inquiry.logistics:id/fixture_password"))
        assertFalse(ScreenActions.isTrustedFixtureSearch(
            "dev.inquiry.logistics", null, "dev.inquiry.logistics:id/fixture_search"))
    }

    @Test fun sensitiveStateChangeIsStale() {
        val base = entry(2, "Search", id = "fixture_search_button", clickable = true, type = "Button")
        assertTrue(ScreenActions.isStale(base, listOf(base.copy(sensitive = true)), 2))
        assertFalse(ScreenActions.isStale(base, listOf(base), 2))
    }

    @Test fun submitGateRequiresSuccessfulUncancelledTypeFreshTargetExactTextAndFreshSubmit() {
        fun gate(typed: Boolean = true, cancelled: Boolean = false, targetFresh: Boolean = true,
            entered: String? = "B24", expected: String? = "B24", submitFresh: Boolean = true) =
            ScreenActions.canSubmitAfterType(typed, cancelled, targetFresh, entered, expected, submitFresh)
        assertTrue(gate())
        assertFalse("failed type must never submit", gate(typed = false))
        assertFalse("cancelled type must never submit", gate(cancelled = true))
        assertFalse("changed target must never submit", gate(targetFresh = false))
        assertFalse("different entered text must never submit", gate(entered = "B25"))
        assertFalse("missing readback must never submit", gate(entered = null))
        assertFalse("changed submit control must never submit", gate(submitFresh = false))
    }

    @Test fun typeTargetIdentityIgnoresEnteredLabelButNotCapabilityChanges() {
        val field = entry(1, "Search orders", id = "fixture_search", editable = true, type = "EditText")
        val afterType = field.copy(label = "B24", subtreeTexts = listOf("B24"))
        assertTrue(ScreenActions.identityMatchesTypeTarget(field, afterType))
        assertFalse(ScreenActions.identityMatchesTypeTarget(field, afterType.copy(number = 2)))
        assertFalse(ScreenActions.identityMatchesTypeTarget(field, afterType.copy(id = "fixture_other")))
        assertFalse(ScreenActions.identityMatchesTypeTarget(field, afterType.copy(editable = false)))
        assertFalse(ScreenActions.identityMatchesTypeTarget(field, afterType.copy(sensitive = true)))
        assertFalse(ScreenActions.identityMatchesTypeTarget(field, afterType.copy(enabled = false)))
    }

    @Test fun missingOrDifferentApprovedAddressIsNeverFresh() {
        val current = entry(2, "Search", clickable = true)
        assertTrue(ScreenActions.isStale(null, listOf(current), 2))
        assertTrue(ScreenActions.isStale(current.copy(number = 1), listOf(current), 2))
    }

    @Test fun numberedTextReturnsRawEnteredTextOnlyForEditableNumberedNode() {
        val field = Node("fixture_search", hint = "Search orders", type = "EditText", editable = true,
            text = "B24  exact")
        val tree = Node(children = listOf(
            Node("fixture_orders_heading", text = "Orders", type = "Heading"),
            field,
        ))
        assertEquals("B24  exact", VisibleScreen.numberedText(tree, 2))
        assertNull(VisibleScreen.numberedText(tree, 1))
        assertNull(VisibleScreen.numberedText(tree, 99))
        val sensitiveTree = Node(children = listOf(
            Node("fixture_orders_heading", text = "Orders", type = "Heading"),
            Node("fixture_search", hint = "Search orders", type = "EditText", editable = true,
                text = "secret", sensitive = true),
        ))
        assertNull(VisibleScreen.numberedText(sensitiveTree, 2))
    }

    private fun entry(number: Int, label: String, id: String? = null, type: String = "Text",
        clickable: Boolean = false, editable: Boolean = false) = ScreenEntry(
        number, type, label, id, enabled = true, clickable = clickable, longClickable = false,
        editable = editable, scrollable = false, subtreeTexts = listOf(label),
    )

    private class Node(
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
        override val clickable: Boolean = false,
        override val longClickable: Boolean = false,
        override val editable: Boolean = false,
        override val scrollable: Boolean = false,
    ) : VisibleNode {
        override val container get() = children.isNotEmpty()
        override val childCount get() = children.size
        override fun child(index: Int): VisibleNode = children[index]
    }
}
