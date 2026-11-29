package tests

import jp.kaleidpixel.pageloupe.AdBlockState

// JVM tests for the ad-block state table (adblock-spec.md
// sections 2.6, 4.1, 5.1, 5.2). The `consented` input is the
// first-consent FLAG (review SEN-5): per-distributor consent
// is a separate fact that never feeds this table, so a device
// that consented to one distributor from the settings page
// still derives "not consented" here until the first-enable
// disclosure is accepted.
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
    run {
        val d = AdBlockState.derive(
            consented = false, globalOn = false, autoUpdate = true,
        )
        check("never consented: nothing armed",
            !d.interceptArmed && !d.jobRegistered && !d.loadLists)
        check("never consented: no site button", !d.siteButtonVisible)
    }
    run {
        // ON without the first consent (an unreachable stored
        // state, but the table must still refuse): nothing
        // arms, no job, no load, and no site button either --
        // the button follows consent alone.
        val d = AdBlockState.derive(
            consented = false, globalOn = true, autoUpdate = true,
        )
        check("ON without consent arms nothing",
            !d.interceptArmed && !d.jobRegistered && !d.loadLists &&
                !d.siteButtonVisible)
    }
    run {
        val d = AdBlockState.derive(
            consented = true, globalOn = true, autoUpdate = true,
        )
        check("consented + ON + auto: everything live",
            d.interceptArmed && d.jobRegistered && d.loadLists &&
                d.siteButtonVisible)
    }
    run {
        val d = AdBlockState.derive(
            consented = true, globalOn = true, autoUpdate = false,
        )
        check("auto-update OFF drops only the job",
            d.interceptArmed && !d.jobRegistered && d.loadLists)
    }
    run {
        val d = AdBlockState.derive(
            consented = true, globalOn = false, autoUpdate = true,
        )
        check("global OFF: no job, no load, button stays",
            !d.interceptArmed && !d.jobRegistered && !d.loadLists &&
                d.siteButtonVisible)
    }

    if (failures > 0) {
        println("AdBlockStateTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockStateTest: all $checks checks passed")
}
