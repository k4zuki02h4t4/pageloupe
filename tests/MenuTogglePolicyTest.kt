package tests

import jp.kaleidpixel.pageloupe.MenuTogglePolicy

// JVM tests for the browser menu's toggle settle (v0.55.0):
// how a menu session ends — whether remote debugging is
// applied, and which reload the displayed page is owed —
// plus the return-from-another-page document check.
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

private val base = MenuTogglePolicy.ToggleState(
    desktop = false, adBlock = false, remoteDebug = false, consoleRecord = false,
)

private val noReload = MenuTogglePolicy.ReloadKind.NONE
private val pageReload = MenuTogglePolicy.ReloadKind.PAGE
private val desktopReload = MenuTogglePolicy.ReloadKind.DESKTOP

/** Settle with the friendly defaults: live tab, a web page
 * (not the start page), the same document. */
private fun settle(
    now: MenuTogglePolicy.ToggleState,
    open: MenuTogglePolicy.ToggleState = base,
    tabReady: Boolean = true,
    homeDisplayed: Boolean = false,
    documentSame: Boolean = true,
    remoteAlreadyApplied: Boolean = false,
) = MenuTogglePolicy.settle(
    open, now, tabReady, homeDisplayed, documentSame, remoteAlreadyApplied,
)

fun main() {
    // Nothing flipped: nothing is owed.
    check(
        "unchanged settles empty",
        settle(base) == MenuTogglePolicy.SettlePlan(false, noReload),
    )

    // Desktop flips reload the desktop way, on a web page
    // and on the start page alike (the start page is
    // generated content and re-renders).
    check("desktop flip is DESKTOP", settle(base.copy(desktop = true)).reload == desktopReload)
    check(
        "desktop flip on home is DESKTOP",
        settle(base.copy(desktop = true), homeDisplayed = true).reload == desktopReload,
    )
    check(
        "desktop flip back is DESKTOP",
        settle(base, open = base.copy(desktop = true)).reload == desktopReload,
    )

    // Ad block and console recording reload a web page,
    // and owe the start page nothing.
    check("adBlock flip is PAGE", settle(base.copy(adBlock = true)).reload == pageReload)
    check("console flip is PAGE", settle(base.copy(consoleRecord = true)).reload == pageReload)
    check(
        "adBlock flip on home is NONE",
        settle(base.copy(adBlock = true), homeDisplayed = true).reload == noReload,
    )
    check(
        "console flip on home is NONE",
        settle(base.copy(consoleRecord = true), homeDisplayed = true).reload == noReload,
    )

    // A desktop flip dominates a plain page reload (one
    // load, of the desktop kind).
    check(
        "desktop + adBlock is DESKTOP",
        settle(base.copy(desktop = true, adBlock = true)).reload == desktopReload,
    )

    // Remote debugging: applied on every session end, and
    // it suppresses the reload (its apply recreates the
    // WebViews, which reloads the pages itself) — even
    // when the tab is gone or the document changed, the
    // apply itself is never dropped (round 1, SEN-1).
    val remoteFlip = settle(base.copy(remoteDebug = true))
    check("remote flip applies", remoteFlip.applyRemoteDebug)
    check("remote flip has no separate reload", remoteFlip.reload == noReload)
    check(
        "remote flip applies when tab not ready",
        settle(base.copy(remoteDebug = true), tabReady = false).applyRemoteDebug,
    )
    check(
        "remote flip applies when document changed",
        settle(base.copy(remoteDebug = true), documentSame = false).applyRemoteDebug,
    )
    check(
        "remote flip off applies too",
        settle(base, open = base.copy(remoteDebug = true)).applyRemoteDebug,
    )
    check(
        "remote + desktop is remote only",
        settle(base.copy(remoteDebug = true, desktop = true)) ==
            MenuTogglePolicy.SettlePlan(true, noReload),
    )

    // The reload half IS dropped when its document is gone:
    // a rebuilt tab or a navigation already loaded the
    // page under the new values.
    check(
        "desktop flip with dead tab is NONE",
        settle(base.copy(desktop = true), tabReady = false).reload == noReload,
    )
    check(
        "desktop flip after navigation is NONE",
        settle(base.copy(desktop = true), documentSame = false).reload == noReload,
    )
    check(
        "adBlock flip after navigation is NONE",
        settle(base.copy(adBlock = true), documentSame = false).reload == noReload,
    )

    // A remote flip already applied mid-session (at the
    // defer into another page) is not owed twice — and the
    // remaining flips settle on their own terms.
    check(
        "remote already applied is not re-applied",
        settle(base.copy(remoteDebug = true), remoteAlreadyApplied = true) ==
            MenuTogglePolicy.SettlePlan(false, noReload),
    )
    check(
        "desktop still settles after a mid-session remote apply",
        settle(
            base.copy(remoteDebug = true, desktop = true),
            remoteAlreadyApplied = true,
        ) == MenuTogglePolicy.SettlePlan(false, desktopReload),
    )

    // The durable-only settle owes only the durable halves.
    check(
        "durable-only with no flips owes nothing",
        MenuTogglePolicy.settleDurableOnly(base, base, false) ==
            MenuTogglePolicy.DurablePlan(false, false),
    )
    check(
        "durable-only reflects an adBlock flip",
        MenuTogglePolicy.settleDurableOnly(base, base.copy(adBlock = true), false)
            .reflectAdBlock,
    )
    check(
        "durable-only writes a remote flip",
        MenuTogglePolicy.settleDurableOnly(base, base.copy(remoteDebug = true), false)
            .writeRemoteDebug,
    )
    check(
        "durable-only does not rewrite an applied remote flip",
        !MenuTogglePolicy.settleDurableOnly(base, base.copy(remoteDebug = true), true)
            .writeRemoteDebug,
    )
    check(
        "durable-only ignores desktop and console flips",
        MenuTogglePolicy.settleDurableOnly(
            base, base.copy(desktop = true, consoleRecord = true), false,
        ) == MenuTogglePolicy.DurablePlan(false, false),
    )

    // Return-from-another-page: the document counts as the
    // same only while the URL stands.
    check(
        "same URL is the same document",
        MenuTogglePolicy.shouldReloadOnReturn("https://a.example/", "https://a.example/"),
    )
    check(
        "navigated away is a new document",
        !MenuTogglePolicy.shouldReloadOnReturn("https://a.example/", "https://b.example/"),
    )
    check(
        "no URL recorded at close is a new document",
        !MenuTogglePolicy.shouldReloadOnReturn(null, "https://a.example/"),
    )
    check(
        "no current URL is a new document",
        !MenuTogglePolicy.shouldReloadOnReturn("https://a.example/", null),
    )
    check(
        "both URLs missing is a new document",
        !MenuTogglePolicy.shouldReloadOnReturn(null, null),
    )

    if (failures > 0) {
        println("MenuTogglePolicyTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("MenuTogglePolicyTest: all $checks checks passed")
}
