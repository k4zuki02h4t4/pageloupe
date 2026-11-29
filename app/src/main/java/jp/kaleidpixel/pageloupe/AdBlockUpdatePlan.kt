package jp.kaleidpixel.pageloupe

/**
 * The per-list state transition of one update run, as a pure
 * function of gathered facts (spec adblock-spec.md sections
 * 3.4 and 4.2; review SEN-19 / SEN-25). The engine gathers
 * the facts -- what the fetch did, what the sudden-change
 * guard said, what the compiler decided about each version
 * -- and executes the I/O this plan prescribes. The ordering
 * the gates impose lives here: a fetched version is
 * persisted ONLY when it passed every gate, a 304 never
 * clears a compile rejection, and a failed or rejected
 * refresh leaves the stored version in force. JVM tests pin
 * the whole matrix.
 */
object AdBlockUpdatePlan {

    enum class Fetch {
        /** Not fetched this run (not due, or a recompile run,
         * which never fetches). */
        NOT_FETCHED,

        /** Fetched; the server answered 304. */
        NOT_MODIFIED,

        /** Fetched; a new body arrived and parsed. */
        FETCHED,

        /** The fetch itself failed. */
        FAILED,
    }

    enum class Compile {
        ACCEPTED,
        REJECTED_SENTINEL,
        REJECTED_CAP,

        /** This version was not part of a compile (the run
         * took the cheap exit, or the version did not
         * exist). */
        NOT_COMPILED,
    }

    enum class Status {
        OK, FAILED, REJECTED_SENTINEL, REJECTED_CAP, REJECTED_STALE,

        /** Leave the recorded status alone: the run learned
         * nothing new about this list. */
        KEEP,
    }

    enum class Version { FETCHED, STORED, NONE }

    /** What the hasIncludes migration should do after a
     * 304 for a list whose fact was never recorded (review
     * round 2, SEN-R2-1; round 3, SEN-R3-4). */
    enum class MigrationAction {
        /** Settle the fact as "carries active includes" and
         * refetch without validators right away. */
        SETTLE_AND_REFETCH,

        /** Settle the fact as "no active includes". */
        SETTLE_NO_REFETCH,

        /** Settle nothing: the evidence was inconclusive
         * (a stored file exists but could not be read), so
         * the fact stays unknown for the next check. */
        NONE,
    }

    /**
     * The migration decision for one 304, from whether a
     * stored text exists and what a scan of it found
     * ([storedHasActiveInclude] is null when the text
     * could not be read). A fact is settled only on actual
     * evidence: a text that was read, or the absence of
     * any stored text (nothing exists to migrate).
     */
    fun migrationOnNotModified(
        hasStored: Boolean,
        storedHasActiveInclude: Boolean?,
    ): MigrationAction = when {
        storedHasActiveInclude == true ->
            MigrationAction.SETTLE_AND_REFETCH
        storedHasActiveInclude == false ->
            MigrationAction.SETTLE_NO_REFETCH
        !hasStored -> MigrationAction.SETTLE_NO_REFETCH
        else -> MigrationAction.NONE
    }

    class Outcome(
        /** Persist the fetched version (text, key hashes,
         * validators) as the stored version. */
        val persistFetched: Boolean,
        /** The version in force after the run. */
        val inForce: Version,
        val status: Status,
        /** The run counts as failed (for the caller's
         * reporting) because of this list. */
        val failure: Boolean,
    )

    fun decide(
        fetch: Fetch,
        hasStored: Boolean,
        /** The fetched parse crossed a hard size cap. */
        overflowed: Boolean,
        /** The sudden-change guard's verdict on the fetched
         * version (meaningless unless fetch == FETCHED). */
        guardAccepted: Boolean,
        /** The compiler's verdict on the fetched version. */
        fetchedCompile: Compile,
        /** The compiler's verdict on the stored version. */
        storedCompile: Compile,
        /** The stored version was part of the set in force
         * before this run (the cheap-exits' memory). */
        storedInForce: Boolean,
    ): Outcome {
        return when (fetch) {
            Fetch.FETCHED -> decideFetched(
                hasStored, overflowed, guardAccepted,
                fetchedCompile, storedCompile,
            )
            Fetch.NOT_MODIFIED -> when (storedCompile) {
                Compile.ACCEPTED -> Outcome(
                    persistFetched = false, inForce = Version.STORED,
                    status = Status.OK, failure = false,
                )
                Compile.REJECTED_SENTINEL -> rejectedStored(
                    Status.REJECTED_SENTINEL,
                )
                Compile.REJECTED_CAP -> rejectedStored(Status.REJECTED_CAP)
                Compile.NOT_COMPILED ->
                    // Cheap exit: the compiled form on disk
                    // already reflects this version. A 304
                    // must not clear a compile rejection the
                    // previous run recorded (review PER-24).
                    if (storedInForce) {
                        Outcome(
                            persistFetched = false,
                            inForce = Version.STORED,
                            status = Status.OK, failure = false,
                        )
                    } else {
                        Outcome(
                            persistFetched = false,
                            inForce = Version.NONE,
                            status = Status.KEEP, failure = false,
                        )
                    }
            }
            Fetch.FAILED -> when {
                !hasStored -> Outcome(
                    persistFetched = false, inForce = Version.NONE,
                    status = Status.FAILED, failure = true,
                )
                storedCompile == Compile.REJECTED_SENTINEL ->
                    rejectedStored(Status.REJECTED_SENTINEL, failure = true)
                storedCompile == Compile.REJECTED_CAP ->
                    rejectedStored(Status.REJECTED_CAP, failure = true)
                else -> Outcome(
                    // The stored version carries on; the
                    // failure stays visible in the status.
                    persistFetched = false,
                    inForce = if (
                        storedCompile == Compile.ACCEPTED || storedInForce
                    ) {
                        Version.STORED
                    } else {
                        Version.NONE
                    },
                    status = Status.FAILED, failure = true,
                )
            }
            Fetch.NOT_FETCHED -> when {
                !hasStored -> Outcome(
                    persistFetched = false, inForce = Version.NONE,
                    status = Status.KEEP, failure = false,
                )
                storedCompile == Compile.ACCEPTED -> Outcome(
                    persistFetched = false, inForce = Version.STORED,
                    status = Status.OK, failure = false,
                )
                storedCompile == Compile.REJECTED_SENTINEL ->
                    rejectedStored(Status.REJECTED_SENTINEL)
                storedCompile == Compile.REJECTED_CAP ->
                    rejectedStored(Status.REJECTED_CAP)
                else -> Outcome(
                    persistFetched = false,
                    inForce = if (storedInForce) {
                        Version.STORED
                    } else {
                        Version.NONE
                    },
                    status = Status.KEEP, failure = false,
                )
            }
        }
    }

    private fun decideFetched(
        hasStored: Boolean,
        overflowed: Boolean,
        guardAccepted: Boolean,
        fetchedCompile: Compile,
        storedCompile: Compile,
    ): Outcome {
        // Pre-compile rejections: the fetched version never
        // reached the compiler, and is never persisted. The
        // stored version, when compiled as the substitute,
        // decides what stays in force.
        if (overflowed || !guardAccepted) {
            val status = if (overflowed) {
                Status.REJECTED_CAP
            } else {
                Status.REJECTED_STALE
            }
            return Outcome(
                persistFetched = false,
                inForce = storedInForceAfter(hasStored, storedCompile),
                status = status, failure = true,
            )
        }
        return when (fetchedCompile) {
            Compile.ACCEPTED -> Outcome(
                persistFetched = true, inForce = Version.FETCHED,
                status = Status.OK, failure = false,
            )
            Compile.REJECTED_SENTINEL -> Outcome(
                persistFetched = false,
                inForce = storedInForceAfter(hasStored, storedCompile),
                status = Status.REJECTED_SENTINEL, failure = true,
            )
            Compile.REJECTED_CAP -> Outcome(
                persistFetched = false,
                inForce = storedInForceAfter(hasStored, storedCompile),
                status = Status.REJECTED_CAP, failure = true,
            )
            Compile.NOT_COMPILED -> Outcome(
                // The engine guarantees a guard-accepted
                // candidate is compiled; reaching here is an
                // engine bug, degraded to a plain failure.
                persistFetched = false, inForce = Version.NONE,
                status = Status.FAILED, failure = true,
            )
        }
    }

    private fun storedInForceAfter(
        hasStored: Boolean,
        storedCompile: Compile,
    ): Version =
        if (hasStored && storedCompile == Compile.ACCEPTED) {
            Version.STORED
        } else {
            Version.NONE
        }

    private fun rejectedStored(
        status: Status,
        failure: Boolean = true,
    ): Outcome = Outcome(
        persistFetched = false, inForce = Version.NONE,
        status = status, failure = failure,
    )
}
