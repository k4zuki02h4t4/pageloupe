package jp.kaleidpixel.pageloupe

/**
 * The pure decision behind closing tabs, kept free of Android
 * references so the JVM tests can pin it (the teardown itself
 * lives in MainActivity and is verified on a real device).
 *
 * The rule (owner decision, 2026-12-02, v0.52.0): the app
 * exits when no normal tab remains — both when every tab is
 * gone (the older all-closed exit) and when only secret tabs
 * remain. Closing the last normal tab never falls through to
 * a secret tab.
 */
object TabClosePolicy {

    /**
     * Whether a close leaves the app with nothing to show but
     * secret tabs — or nothing at all — so it should finish
     * instead of activating another tab. [remainingSecret]
     * holds the secret flag of each tab still open after the
     * close; an empty list exits too.
     */
    fun shouldExitAfterClose(remainingSecret: List<Boolean>): Boolean =
        remainingSecret.none { !it }
}
