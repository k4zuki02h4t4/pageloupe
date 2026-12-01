package tests

import jp.kaleidpixel.pageloupe.TabClosePolicy

// JVM tests for the tab-close exit decision (v0.52.0): after
// a close, the app exits when no normal tab remains — when
// every tab is gone, and when only secret tabs remain.
// Run via the runUnitTests Gradle task.

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

fun main() {
    // No tabs at all: exits (the older all-closed exit).
    check("empty exits", TabClosePolicy.shouldExitAfterClose(emptyList()))

    // Only secret tabs remain: exits (v0.52.0 owner decision).
    check("one secret exits", TabClosePolicy.shouldExitAfterClose(listOf(true)))
    check("many secret exits", TabClosePolicy.shouldExitAfterClose(listOf(true, true, true)))

    // Any normal tab remaining: stays.
    check("one normal stays", !TabClosePolicy.shouldExitAfterClose(listOf(false)))
    check("normal among secret stays", !TabClosePolicy.shouldExitAfterClose(listOf(true, false, true)))
    check("normal first stays", !TabClosePolicy.shouldExitAfterClose(listOf(false, true)))
    check("normal last stays", !TabClosePolicy.shouldExitAfterClose(listOf(true, true, false)))

    if (failures > 0) {
        println("TabClosePolicyTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("TabClosePolicyTest: all $checks checks passed")
}
