package jp.kaleidpixel.pageloupe

/**
 * The browser menu's checkbox toggles (owner request,
 * 2026-12-02): tapping a checkbox item no longer closes the
 * menu. While it is open, flips are recorded cheaply; what
 * they owe the displayed page is settled when the menu
 * session ends — at once when the menu closes, or, when
 * the close leads into another page (bookmarks, history,
 * settings, the export page), when the user returns.
 *
 * This object is the pure decision core. MainActivity
 * snapshots the four values when the menu opens and asks
 * here how the session settles. Two halves are decided
 * separately, because they age differently:
 *
 * - Remote debugging is a process-wide switch that no page
 *   load ever reflects, so its apply is owed on EVERY
 *   session end, whichever path closed the menu (review
 *   round 1, SEN-1 / SEC-1: dropping it silently could
 *   leave debugging enabled after the user unchecked it).
 * - A reload is owed only to the document that was on
 *   screen: when a navigation replaced it meanwhile, that
 *   load already picked up the new values, and when the
 *   tab itself was rebuilt, the rebuild's load did.
 *
 * A remote-debug apply also outranks the reload: applying
 * it recreates every tab's WebView, which reloads the
 * pages itself, so a separate reload would be a second
 * load.
 */
object MenuTogglePolicy {

    /** The four checkbox values, as one comparable snapshot. */
    data class ToggleState(
        val desktop: Boolean,
        val adBlock: Boolean,
        val remoteDebug: Boolean,
        val consoleRecord: Boolean,
    )

    enum class ReloadKind { NONE, PAGE, DESKTOP }

    /** How a menu session settles: whether remote debugging
     * must be applied, and which reload the displayed page
     * is owed. */
    data class SettlePlan(
        val applyRemoteDebug: Boolean,
        val reload: ReloadKind,
    )

    /**
     * The settle decision. [tabReady] is whether the
     * session's tab is still the live active tab;
     * [homeDisplayed] whether it currently shows the start
     * page (which has no requests to re-run and no console
     * to record, so ad-block and recording flips owe it no
     * reload — a desktop flip still re-renders it);
     * [documentSame] is whether the tab still shows the
     * document it showed when the session's flips were
     * made — true for a plain close, and for a return from
     * another page it is [shouldReloadOnReturn]'s answer.
     * [remoteAlreadyApplied] marks a remote flip that was
     * already applied mid-session (at the defer into
     * another page): it is not owed twice, and it no longer
     * suppresses the reload either — the apply's recreate
     * already happened, so the remaining flips settle on
     * their own terms. Flipping a toggle twice inside one
     * session nets to no change and owes nothing.
     */
    fun settle(
        open: ToggleState,
        now: ToggleState,
        tabReady: Boolean,
        homeDisplayed: Boolean,
        documentSame: Boolean,
        remoteAlreadyApplied: Boolean = false,
    ): SettlePlan {
        val applyRemote = !remoteAlreadyApplied && open.remoteDebug != now.remoteDebug
        val reload = when {
            applyRemote -> ReloadKind.NONE
            !tabReady || !documentSame -> ReloadKind.NONE
            open.desktop != now.desktop -> ReloadKind.DESKTOP
            open.adBlock != now.adBlock || open.consoleRecord != now.consoleRecord ->
                if (homeDisplayed) ReloadKind.NONE else ReloadKind.PAGE
            else -> ReloadKind.NONE
        }
        return SettlePlan(applyRemote, reload)
    }

    /** What a session owes when the activity itself is
     * going away or leaving the foreground (the menu's
     * Exit item, onDestroy, onStop): no reload and no
     * recreate, only the durable halves. */
    data class DurablePlan(
        /** The ad-block engine must hear the final setting. */
        val reflectAdBlock: Boolean,
        /** The remote-debug desire must be written to the
         * setting (and the process-wide debugging flag). */
        val writeRemoteDebug: Boolean,
    )

    /** The durable-only settle's decision (review
     * round 3, SEN-R3-1: kept here, with tests, instead
     * of being re-derived in the activity). Named
     * settleForDestroy until v0.55.1, when onStop joined
     * its callers. */
    fun settleDurableOnly(
        open: ToggleState,
        now: ToggleState,
        remoteAlreadyApplied: Boolean,
    ): DurablePlan = DurablePlan(
        reflectAdBlock = open.adBlock != now.adBlock,
        writeRemoteDebug = !remoteAlreadyApplied && open.remoteDebug != now.remoteDebug,
    )

    /**
     * The deferred case (the menu closed into another
     * page): the document counts as the same only when the
     * tab still shows the URL it showed when the menu
     * closed. A different URL means a load happened in
     * between, and that load already picked up the new
     * toggle values.
     */
    fun shouldReloadOnReturn(urlAtClose: String?, urlNow: String?): Boolean =
        urlAtClose != null && urlAtClose == urlNow
}
