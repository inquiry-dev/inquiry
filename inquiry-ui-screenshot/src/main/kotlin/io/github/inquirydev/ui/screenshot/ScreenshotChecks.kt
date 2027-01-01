package io.github.inquirydev.ui.screenshot

internal sealed interface CheckResult {
    data class Clear(val foundText: Boolean) : CheckResult
    data class Sensitive(val reason: String) : CheckResult
    data object Uncertain : CheckResult
}

internal suspend fun checkAll(
    checks: List<suspend () -> CheckResult>,
): CheckResult {
    check(checks.size == 3)
    var foundText = false
    for (check in checks) {
        when (val result = check()) {
            is CheckResult.Clear -> foundText = foundText || result.foundText
            else -> return result
        }
    }
    return if (foundText) CheckResult.Clear(true) else CheckResult.Uncertain
}
