package jp.kaleidpixel.pageloupe

/**
 * The stored ad-block states and what they imply (spec
 * adblock-spec.md sections 2.6, 4.1, 5.1, 5.2), as one pure
 * function so the correspondence is pinned by a JVM test
 * instead of being re-derived at every call site:
 *
 * - interceptArmed: requests may be decided against the
 *   compiled set (the engine additionally requires the set to
 *   be loaded; until then requests pass through).
 * - jobRegistered: the periodic update job exists exactly
 *   while all three states hold, so a device with blocking
 *   OFF has zero list traffic.
 * - loadLists: the compiled set is read into memory at
 *   startup and after updates.
 * - siteButtonVisible: the address-bar per-site button exists
 *   from the first consent on (the owner decided not to spend
 *   address width on a button that cannot be used yet).
 */
object AdBlockState {

    class Derived(
        val interceptArmed: Boolean,
        val jobRegistered: Boolean,
        val loadLists: Boolean,
        val siteButtonVisible: Boolean,
    )

    fun derive(
        consented: Boolean,
        globalOn: Boolean,
        autoUpdate: Boolean,
    ): Derived {
        val active = consented && globalOn
        return Derived(
            interceptArmed = active,
            jobRegistered = active && autoUpdate,
            loadLists = active,
            siteButtonVisible = consented,
        )
    }
}
