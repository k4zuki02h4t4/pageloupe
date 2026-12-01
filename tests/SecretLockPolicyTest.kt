package tests

import jp.kaleidpixel.pageloupe.SecretLockPolicy

private typealias Timing = SecretLockPolicy.Timing

// JVM tests for the secret-tab lock decisions (v0.53.0):
// the background grace table, the no-tabs / no-credential
// exemptions, and the credential-disappearance wipe rule
// with its arming flag. Run via the runUnitTests Gradle
// task.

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

    // The stored name round-trips; unknown and missing
    // names fall back to the default (immediate).
    check("fromName immediate", Timing.fromName("IMMEDIATE") == Timing.IMMEDIATE)
    check("fromName 30s", Timing.fromName("AFTER_30_SECONDS") == Timing.AFTER_30_SECONDS)
    check("fromName never", Timing.fromName("NEVER") == Timing.NEVER)
    check("fromName unknown", Timing.fromName("WHENEVER") == Timing.IMMEDIATE)
    check("fromName null", Timing.fromName(null) == Timing.IMMEDIATE)

    // Immediate locks on any return, however brief.
    check(
        "immediate locks at 0ms",
        SecretLockPolicy.shouldLockOnReturn(Timing.IMMEDIATE, 0L, true, true),
    )
    check(
        "immediate locks at 1ms",
        SecretLockPolicy.shouldLockOnReturn(Timing.IMMEDIATE, 1L, true, true),
    )

    // The grace timings lock at their boundary, not before:
    // a password-manager round trip inside the grace keeps
    // the unlock.
    check(
        "30s open at 29_999",
        !SecretLockPolicy.shouldLockOnReturn(Timing.AFTER_30_SECONDS, 29_999L, true, true),
    )
    check(
        "30s locks at 30_000",
        SecretLockPolicy.shouldLockOnReturn(Timing.AFTER_30_SECONDS, 30_000L, true, true),
    )
    check(
        "1m open at 59_999",
        !SecretLockPolicy.shouldLockOnReturn(Timing.AFTER_1_MINUTE, 59_999L, true, true),
    )
    check(
        "1m locks at 60_000",
        SecretLockPolicy.shouldLockOnReturn(Timing.AFTER_1_MINUTE, 60_000L, true, true),
    )
    check(
        "5m open at 299_999",
        !SecretLockPolicy.shouldLockOnReturn(Timing.AFTER_5_MINUTES, 299_999L, true, true),
    )
    check(
        "5m locks at 300_000",
        SecretLockPolicy.shouldLockOnReturn(Timing.AFTER_5_MINUTES, 300_000L, true, true),
    )

    // Never locks on return, however long the absence.
    check(
        "never stays open",
        !SecretLockPolicy.shouldLockOnReturn(Timing.NEVER, Long.MAX_VALUE - 1, true, true),
    )

    // Nothing to protect, or nothing to protect with: no
    // lock under any timing.
    check(
        "no secret tabs never locks",
        !SecretLockPolicy.shouldLockOnReturn(Timing.IMMEDIATE, 3_600_000L, false, true),
    )
    check(
        "insecure device never locks",
        !SecretLockPolicy.shouldLockOnReturn(Timing.IMMEDIATE, 3_600_000L, true, false),
    )

    // The wipe rule: secret tabs on a device that stopped
    // being secure, with the guard armed by an earlier
    // secure observation.
    check(
        "wipe when credential gone and guard armed",
        SecretLockPolicy.shouldWipeSecretTabs(true, false, true),
    )
    check(
        "no wipe while still secure",
        !SecretLockPolicy.shouldWipeSecretTabs(true, true, true),
    )
    check(
        "no wipe when guard never armed",
        !SecretLockPolicy.shouldWipeSecretTabs(true, false, false),
    )
    check(
        "no wipe without secret tabs",
        !SecretLockPolicy.shouldWipeSecretTabs(false, false, true),
    )

    // The arming flag's transitions (nextGuardArmed): it
    // arms when secret tabs are seen on a secure device,
    // clears only when no secret tabs remain, and is
    // STICKY against insecure readings while tabs remain
    // (review round 2, SEN-R2-1 / SEC-R2-1).
    check(
        "arms under secure tabs",
        SecretLockPolicy.nextGuardArmed(current = false, secretCount = 2, deviceSecure = true),
    )
    check(
        "stays armed under secure tabs",
        SecretLockPolicy.nextGuardArmed(current = true, secretCount = 2, deviceSecure = true),
    )
    check(
        "an insecure reading never disarms while tabs remain",
        SecretLockPolicy.nextGuardArmed(current = true, secretCount = 2, deviceSecure = false),
    )
    check(
        "an insecure reading never arms",
        !SecretLockPolicy.nextGuardArmed(current = false, secretCount = 2, deviceSecure = false),
    )
    check(
        "clears when tabs are gone (secure)",
        !SecretLockPolicy.nextGuardArmed(current = true, secretCount = 0, deviceSecure = true),
    )
    check(
        "clears when tabs are gone (insecure)",
        !SecretLockPolicy.nextGuardArmed(current = true, secretCount = 0, deviceSecure = false),
    )
    check(
        "stays clear when nothing exists",
        !SecretLockPolicy.nextGuardArmed(current = false, secretCount = 0, deviceSecure = false),
    )

    // The composed sequence the owner decided (review
    // round 1, SEC-2): a secret tab created on a secure
    // device arms the flag at creation time, and the
    // resume after the screen lock is removed must then
    // judge a wipe from that armed flag — the two pure
    // functions composed the way MainActivity composes
    // them (arm on tab-set change, judge on resume).
    val armedAtCreation =
        SecretLockPolicy.nextGuardArmed(current = false, secretCount = 1, deviceSecure = true)
    check(
        "created-then-lock-removed wipes",
        SecretLockPolicy.shouldWipeSecretTabs(true, false, armedAtCreation),
    )
    // The mirror sequence: tabs created on a device that
    // never had a lock never arm, so a later check on the
    // still-unlocked device must not wipe them.
    val armedOnLocklessDevice =
        SecretLockPolicy.nextGuardArmed(current = false, secretCount = 1, deviceSecure = false)
    check(
        "created on lockless device survives",
        !SecretLockPolicy.shouldWipeSecretTabs(true, false, armedOnLocklessDevice),
    )
    // The bookkeeping rule (review rounds 3–5): while
    // session writes are blocked, no bookkeeping point may
    // move the flag at all (null) — the session file, not
    // memory, then decides what a later launch restores.
    // Unblocked, the rule is exactly nextGuardArmed.
    check(
        "bookkeeping frozen while blocked (armed, tabs remain)",
        SecretLockPolicy.guardAfterBookkeeping(
            current = true, secretCount = 2, deviceSecure = false, writesBlocked = true,
        ) == null,
    )
    check(
        "bookkeeping frozen while blocked (armed, none remain)",
        SecretLockPolicy.guardAfterBookkeeping(
            current = true, secretCount = 0, deviceSecure = true, writesBlocked = true,
        ) == null,
    )
    check(
        "bookkeeping frozen while blocked (unarmed)",
        SecretLockPolicy.guardAfterBookkeeping(
            current = false, secretCount = 1, deviceSecure = true, writesBlocked = true,
        ) == null,
    )
    check(
        "bookkeeping arms when unblocked",
        SecretLockPolicy.guardAfterBookkeeping(
            current = false, secretCount = 1, deviceSecure = true, writesBlocked = false,
        ) == true,
    )
    check(
        "bookkeeping clears at zero when unblocked",
        SecretLockPolicy.guardAfterBookkeeping(
            current = true, secretCount = 0, deviceSecure = false, writesBlocked = false,
        ) == false,
    )
    check(
        "bookkeeping stays sticky when unblocked",
        SecretLockPolicy.guardAfterBookkeeping(
            current = true, secretCount = 2, deviceSecure = false, writesBlocked = false,
        ) == true,
    )

    // The cold-start sequence (review round 2, SEC-R2-1):
    // the app is killed, the screen lock is removed, the
    // app relaunches. Restore-time observations see the
    // INSECURE device while tabs come back; the sticky
    // rule must keep the persisted flag armed through
    // them, so the resume-time judgment still wipes.
    val armedAfterRestoreOnInsecureDevice =
        SecretLockPolicy.nextGuardArmed(current = true, secretCount = 2, deviceSecure = false)
    check(
        "restore on an insecure device keeps the flag armed",
        armedAfterRestoreOnInsecureDevice,
    )
    check(
        "killed, lock removed, relaunched: wipes",
        SecretLockPolicy.shouldWipeSecretTabs(true, false, armedAfterRestoreOnInsecureDevice),
    )

    if (failures > 0) {
        println("SecretLockPolicyTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("SecretLockPolicyTest: all $checks checks passed")
}
