package io.github.inquirydev.ui.screenshot

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenshotChecksTest {
    @Test fun `a later recognizer can withhold a frame cleared by the first`() = runTest {
        val result = checkAll(listOf(
            { CheckResult.Clear(true) },
            { CheckResult.Sensitive("verification_code") },
            { error("Sensitive content must stop further processing") },
        ))
        assertEquals(CheckResult.Sensitive("verification_code"), result)
    }

    @Test fun `all three recognizers must finish before a frame can clear`() = runTest {
        val completed = mutableListOf<Int>()
        val result = checkAll((1..3).map { index ->
            suspend {
                completed += index
                CheckResult.Clear(index == 1)
            }
        })
        assertEquals(listOf(1, 2, 3), completed)
        assertEquals(CheckResult.Clear(true), result)
    }

    @Test fun `success with no recognized text is uncertain`() = runTest {
        assertEquals(CheckResult.Uncertain, checkAll(List(3) { suspend { CheckResult.Clear(false) } }))
    }
}
