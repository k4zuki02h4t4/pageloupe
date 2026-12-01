package jp.kaleidpixel.pageloupe

/**
 * The pure decisions behind the secret-tab profile split, kept
 * free of Android and androidx.webkit references so the JVM tests
 * can pin them (the framework calls themselves live in
 * [SecretProfile] and are verified on a real device).
 *
 * Background: Android WebView normally gives the whole app ONE
 * browsing profile, under which secret tabs would share cookies,
 * cache and storage with normal tabs. androidx.webkit's
 * multi-profile API (an approved exception to the
 * no-dependencies rule) lets a WebView run on a named profile
 * with data of its own — but only where the device's WebView
 * implementation supports it, which is a runtime property,
 * hence the [profileNameFor] gate.
 *
 * Generations (v0.53.1, plan D): the secret profile's name is
 * not fixed. Each generation is [SECRET_PROFILE_PREFIX] plus a
 * random suffix chosen per process by [SecretProfile]; when the
 * last secret tab closes and the profile cannot be deleted in
 * place (on the target device an in-process delete is always
 * refused), the generation rotates instead: new tabs land on a
 * fresh profile, and whatever the in-place clear cannot reach
 * (Service Worker registrations, Cache Storage) stays behind
 * under the old name, unreachable from any tab. The fixed name
 * [SECRET_PROFILE_NAME] is the pre-rotation legacy name; it is
 * part of the sweep's targets so profiles left by older versions
 * are still collected.
 */
object SecretProfilePolicy {

    /** The legacy fixed name of the secret profile (pre-v0.53.1),
     * kept as a sweep target for profiles older versions left. */
    const val SECRET_PROFILE_NAME = "pageloupe-secret"

    /** Prefix of every generation name; the suffix is random. */
    const val SECRET_PROFILE_PREFIX = "pageloupe-secret-"

    /** The profile name for one generation: prefix + [suffix]. */
    fun generationName(suffix: String): String = SECRET_PROFILE_PREFIX + suffix

    /**
     * Whether [name] belongs to the secret profile family — the
     * legacy fixed name or any generation of it. This decides
     * what the app-start sweep may delete, so it must never match
     * another partition's name (the DevTools profile) or the
     * default profile's.
     */
    fun isSecretProfileName(name: String): Boolean =
        name == SECRET_PROFILE_NAME || name.startsWith(SECRET_PROFILE_PREFIX)

    /**
     * From every profile name on disk, the ones the app-start
     * sweep may delete: the secret family, minus the current
     * generation (whose erasure is its own flow's business, and
     * which may still be serving — a sweep only runs when no
     * generation is current or none was chosen, but the exclusion
     * is stated here so the rule does not depend on the caller).
     */
    fun sweepTargets(
        allNames: Collection<String>,
        currentGenerationName: String?
    ): List<String> = allNames.filter {
        isSecretProfileName(it) && it != currentGenerationName
    }

    /**
     * The profile to assign to a freshly created WebView, or null
     * to keep it on the default profile: only secret tabs move,
     * and only where multi-profile is supported. The name is the
     * current generation's, supplied by the caller (the bridge
     * owns the generation state); without one there is nothing
     * to assign. On an unsupported WebView a secret tab keeps
     * sharing the default profile.
     */
    fun profileNameFor(
        secret: Boolean,
        multiProfileSupported: Boolean,
        currentGenerationName: String?
    ): String? =
        if (secret && multiProfileSupported) currentGenerationName else null

    /**
     * After a tab-close operation, the secret profile's data is
     * wiped when what was closed was secret AND no secret tab
     * remains: the profile exists only to serve live secret tabs.
     * Closing normal tabs never touches it.
     */
    fun shouldWipeAfterSecretClose(closedWasSecret: Boolean, remainingSecretTabs: Int): Boolean =
        closedWasSecret && remainingSecretTabs <= 0

    /**
     * The stages of an in-place clear of one profile, reported
     * apart (extracted from SecretProfile so the completion
     * rule is JVM-pinnable — SEN-R2-4, done with the v0.54.0
     * geolocation stage). The erasure bookkeeping retires a
     * name only when EVERY stage ran: a name whose storage was
     * cleared but whose retained permissions survived is not
     * erased, and treating it as such would drop the pending
     * retry that finishes it.
     */
    data class InPlaceClearStages(
        val storageCleared: Boolean,
        val cacheRequested: Boolean,
        val permissionsCleared: Boolean,
    ) {
        /** Every stage ran: the notion of "the clear
         * completed" the pending-erasure bookkeeping retires
         * names on. */
        val completed: Boolean
            get() = storageCleared && cacheRequested && permissionsCleared

        companion object {
            /** The profile is absent: there was nothing to
             * erase, which counts as completed. */
            val NOTHING_TO_ERASE = InPlaceClearStages(
                storageCleared = true, cacheRequested = true, permissionsCleared = true,
            )

            /** The profile could not even be read: no stage
             * ran, and none may be reported as run. */
            val UNREADABLE = InPlaceClearStages(
                storageCleared = false, cacheRequested = false, permissionsCleared = false,
            )
        }
    }

    /**
     * The two signals an erasure entry point reports to its
     * caller (the clear-data flow is the one that needs both).
     * [cacheHandled]: the profile is gone or its HTTP cache
     * clear was requested — the promise the cache category
     * relies on to not skip a clear that never ran.
     * [completed]: the erasure fully ran — the promise the
     * cookies category relies on when it reports success or
     * failure to the user. The pending-erasure retries fold
     * into [completed] through [ofStages] / [ofSweep]: an
     * entry point that left a retired name unfinished has not
     * completed, however its own current-generation work went.
     */
    data class ErasureOutcome(
        val cacheHandled: Boolean,
        val completed: Boolean,
    ) {
        companion object {
            /** The result when the current generation was
             * cleared in place: cacheHandled reads the cache
             * stage alone, completed requires every stage AND
             * the pending retries. */
            fun ofStages(pendingDone: Boolean, stages: InPlaceClearStages): ErasureOutcome =
                ErasureOutcome(
                    cacheHandled = stages.cacheRequested,
                    completed = stages.completed && pendingDone,
                )

            /** The result when there was no current generation
             * to clear (a sweep ran, or nothing existed): the
             * cache promise is vacuous, and completed is the
             * pending retries' alone. */
            fun ofSweep(pendingDone: Boolean): ErasureOutcome =
                ErasureOutcome(cacheHandled = true, completed = pendingDone)
        }
    }
}
