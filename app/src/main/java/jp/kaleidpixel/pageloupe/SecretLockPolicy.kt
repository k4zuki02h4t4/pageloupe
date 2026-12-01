package jp.kaleidpixel.pageloupe

/**
 * The pure decisions behind the secret-tab lock (owner
 * request, 2026-12-02, v0.53.0): secret tabs are protected
 * by the device's screen lock (biometrics or the device
 * credential), and the protection has two edges.
 *
 * - Viewing: a fresh process starts locked, and returning
 *   from the background re-locks once the configured grace
 *   period has passed. The grace exists because leaving
 *   for a password manager or a one-time-password app is a
 *   normal part of signing in on a secret tab, so the
 *   timing is the user's choice in the settings.
 * - Disappearing credentials: while secret tabs exist, if
 *   the device stops being secure — the screen lock is set
 *   to none, or every credential is removed, so nothing is
 *   left to protect them with — the secret tabs are deleted
 *   and recreated empty rather than left unprotected. A
 *   credential that merely CHANGES (a new fingerprint
 *   enrolled while a PIN remains, a new PIN) does not wipe
 *   anything: protection stays possible the whole time.
 *
 * Kept free of Android references so the JVM tests can pin
 * the tables; MainActivity supplies the platform facts
 * (KeyguardManager's device-secure answer, the monotonic
 * clock) and performs the effects.
 */
object SecretLockPolicy {

    /**
     * How long the app may stay in the background before
     * secret tabs lock again on return. [delayMillis] is
     * compared against a monotonic elapsed duration, never
     * a wall clock. NEVER keeps the process-lifetime unlock:
     * only a fresh process locks.
     */
    enum class Timing(val delayMillis: Long) {
        IMMEDIATE(0L),
        AFTER_30_SECONDS(30_000L),
        AFTER_1_MINUTE(60_000L),
        AFTER_5_MINUTES(300_000L),
        NEVER(Long.MAX_VALUE),
        ;

        companion object {
            /** The stored form is the enum name; an unknown
             * or missing name falls back to the default. */
            fun fromName(name: String?): Timing =
                entries.firstOrNull { it.name == name } ?: IMMEDIATE
        }
    }

    /**
     * Whether returning from the background locks the
     * secret tabs. Nothing to protect (no secret tabs) or
     * nothing to protect with (no device credential) never
     * locks: a device without a screen lock simply has no
     * lock feature, and its secret tabs stay as reachable
     * as they were before the feature existed.
     */
    fun shouldLockOnReturn(
        timing: Timing,
        backgroundMillis: Long,
        hasSecretTabs: Boolean,
        deviceSecure: Boolean,
    ): Boolean {
        if (!hasSecretTabs || !deviceSecure) return false
        return backgroundMillis >= timing.delayMillis
    }

    /**
     * Whether the secret tabs must be wiped because the
     * credential that protected them is gone. [guardArmed]
     * is the persisted memory that secret tabs existed
     * while the device was secure (see [nextGuardArmed]);
     * without it, tabs created on a device that never had
     * a lock would be wiped by the very check that first
     * sees them, even though they were never protected.
     */
    fun shouldWipeSecretTabs(
        hasSecretTabs: Boolean,
        deviceSecure: Boolean,
        guardArmed: Boolean,
    ): Boolean = hasSecretTabs && !deviceSecure && guardArmed

    /**
     * The guard flag's next value, from its current one.
     * The flag records "secret tabs existed while the
     * device was secure", and it is deliberately sticky
     * (review round 2, SEN-R2-1 / SEC-R2-1): an observation
     * made while the device is INSECURE must never lower
     * it, because observations also happen mid-restore and
     * mid-foreground, before the resume-time wipe judgment
     * has had its say — lowering there would disarm the
     * very wipe the flag exists to enable, on exactly the
     * path (kill the app, remove the lock, relaunch) the
     * owner decided about. So the flag arms when secret
     * tabs are seen on a secure device, clears only when
     * no secret tabs remain, and otherwise keeps its
     * current value; the wipe path clears it explicitly,
     * after the wiped session is on disk.
     */
    fun nextGuardArmed(current: Boolean, secretCount: Int, deviceSecure: Boolean): Boolean =
        when {
            secretCount <= 0 -> false
            deviceSecure -> true
            else -> current
        }

    /**
     * The guard flag's next value at a bookkeeping point —
     * a tab-set change, or a resume with no secret tabs —
     * or null when the point must leave the flag, and the
     * bookkeeping tied to it, exactly as it is. The null
     * case is the session-write block (review rounds 3–5,
     * which each found a site that lowered the flag around
     * the block): while writes are blocked, the session
     * FILE, not memory, decides what a later launch
     * restores, and it may still hold secret tabs the
     * process no longer has, so no in-memory count may
     * lower their wipe protection. Every bookkeeping site
     * consults this one rule. Two places deliberately do
     * not: the wipe judgment itself ([shouldWipeSecretTabs]
     * is a judgment, not bookkeeping), and the wipe's tail,
     * which holds the same blocked rule in explicit form
     * because its session flush must precede the flag
     * write — an ordering this function cannot express.
     */
    fun guardAfterBookkeeping(
        current: Boolean,
        secretCount: Int,
        deviceSecure: Boolean,
        writesBlocked: Boolean,
    ): Boolean? =
        if (writesBlocked) null else nextGuardArmed(current, secretCount, deviceSecure)
}
