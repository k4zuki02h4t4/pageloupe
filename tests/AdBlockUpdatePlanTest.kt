package tests

import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.Compile
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.Fetch
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.MigrationAction
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.Status
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.Version
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.decide
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.migrationOnNotModified

// JVM tests for the update planner (adblock-spec.md sections
// 3.4 / 4.2; review SEN-19 / SEN-25): the per-list transition
// of one update run, as a pure function of the fetch, the
// sudden-change guard, and the compiler's verdicts. The
// properties that matter: a fetched version persists ONLY
// after every gate, a 304 never clears a compile rejection,
// and a failed or rejected refresh keeps the stored version
// in force.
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
        val o = decide(
            fetch = Fetch.FETCHED, hasStored = true, overflowed = false,
            guardAccepted = true, fetchedCompile = Compile.ACCEPTED,
            storedCompile = Compile.NOT_COMPILED, storedInForce = true,
        )
        check("accepted fetch persists and takes force",
            o.persistFetched && o.inForce == Version.FETCHED &&
                o.status == Status.OK && !o.failure)
    }
    run {
        // The SEN-19 case: the compiler rejects the fetched
        // version (sentinel). Nothing persists; the stored
        // version, compiled as the substitute, stays in
        // force; the rejection is the recorded status.
        val o = decide(
            fetch = Fetch.FETCHED, hasStored = true, overflowed = false,
            guardAccepted = true,
            fetchedCompile = Compile.REJECTED_SENTINEL,
            storedCompile = Compile.ACCEPTED, storedInForce = true,
        )
        check("sentinel-rejected fetch is not persisted",
            !o.persistFetched && o.inForce == Version.STORED &&
                o.status == Status.REJECTED_SENTINEL && o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.FETCHED, hasStored = false, overflowed = false,
            guardAccepted = true,
            fetchedCompile = Compile.REJECTED_CAP,
            storedCompile = Compile.NOT_COMPILED, storedInForce = false,
        )
        check("cap-rejected first fetch leaves nothing in force",
            !o.persistFetched && o.inForce == Version.NONE &&
                o.status == Status.REJECTED_CAP && o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.FETCHED, hasStored = true, overflowed = false,
            guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.ACCEPTED, storedInForce = true,
        )
        check("guard-refused fetch keeps the stored version",
            !o.persistFetched && o.inForce == Version.STORED &&
                o.status == Status.REJECTED_STALE && o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.FETCHED, hasStored = true, overflowed = true,
            guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.ACCEPTED, storedInForce = true,
        )
        check("overflowed fetch is a CAP rejection",
            !o.persistFetched && o.inForce == Version.STORED &&
                o.status == Status.REJECTED_CAP && o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.NOT_MODIFIED, hasStored = true,
            overflowed = false, guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.ACCEPTED, storedInForce = true,
        )
        check("304 with an accepted stored version is OK",
            !o.persistFetched && o.inForce == Version.STORED &&
                o.status == Status.OK && !o.failure)
    }
    run {
        // PER-24: a 304 must not clear a compile rejection.
        val o = decide(
            fetch = Fetch.NOT_MODIFIED, hasStored = true,
            overflowed = false, guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.NOT_COMPILED, storedInForce = false,
        )
        check("304 keeps a recorded rejection standing",
            !o.persistFetched && o.inForce == Version.NONE &&
                o.status == Status.KEEP && !o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.FAILED, hasStored = true, overflowed = false,
            guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.ACCEPTED, storedInForce = true,
        )
        check("failed fetch keeps the stored version, marked FAILED",
            !o.persistFetched && o.inForce == Version.STORED &&
                o.status == Status.FAILED && o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.FAILED, hasStored = false, overflowed = false,
            guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.NOT_COMPILED, storedInForce = false,
        )
        check("failed first fetch leaves nothing",
            !o.persistFetched && o.inForce == Version.NONE &&
                o.status == Status.FAILED && o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.NOT_FETCHED, hasStored = false,
            overflowed = false, guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.NOT_COMPILED, storedInForce = false,
        )
        check("a skipped list is left entirely alone",
            !o.persistFetched && o.inForce == Version.NONE &&
                o.status == Status.KEEP && !o.failure)
    }
    run {
        val o = decide(
            fetch = Fetch.NOT_FETCHED, hasStored = true,
            overflowed = false, guardAccepted = false,
            fetchedCompile = Compile.NOT_COMPILED,
            storedCompile = Compile.REJECTED_SENTINEL,
            storedInForce = false,
        )
        check("a recompile can reject the stored version too",
            !o.persistFetched && o.inForce == Version.NONE &&
                o.status == Status.REJECTED_SENTINEL && o.failure)
    }

    // -- hasIncludes migration (round 2/3) -------------------
    run {
        check("migration: scanned shell settles and refetches",
            migrationOnNotModified(
                hasStored = true, storedHasActiveInclude = true,
            ) == MigrationAction.SETTLE_AND_REFETCH)
        check("migration: scanned plain list settles as no-includes",
            migrationOnNotModified(
                hasStored = true, storedHasActiveInclude = false,
            ) == MigrationAction.SETTLE_NO_REFETCH)
        check("migration: unreadable stored text settles nothing",
            migrationOnNotModified(
                hasStored = true, storedHasActiveInclude = null,
            ) == MigrationAction.NONE)
        check("migration: nothing stored settles as no-includes",
            migrationOnNotModified(
                hasStored = false, storedHasActiveInclude = null,
            ) == MigrationAction.SETTLE_NO_REFETCH)
    }

    if (failures > 0) {
        println("AdBlockUpdatePlanTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockUpdatePlanTest: all $checks checks passed")
}
