package tests

import jp.kaleidpixel.pageloupe.JsDialogFloodPolicy
import jp.kaleidpixel.pageloupe.JsDialogResetPolicy

// JsDialogFloodPolicy (SEN-386): a page looping JS dialogs
// must not be able to keep the tab UI unreachable. The
// rules pinned here: the first dialog never carries the
// suppress option and is never suppressed, the option
// appears from the second consecutive dialog on, taking
// it suppresses THAT ORIGIN until the user releases it
// from the menu (navigation never releases a choice —
// owner decision, 2026-11-29), the hard cap suppresses
// even without the option and follows the count, and a
// navigation resets the count but never a choice.
fun main() {
    var failures = 0
    var checks = 0
    fun check(name: String, cond: Boolean) {
        checks++
        if (!cond) {
            failures++
            println("FAIL: $name")
        }
    }

    val a = "https://a.example"
    val b = "https://b.example"

    // The first dialog is plain: shown, no option.
    run {
        val p = JsDialogFloodPolicy()
        check("first dialog is not suppressed", !p.shouldSuppress(a))
        check("first dialog is not suppressed without an origin", !p.shouldSuppress(null))
        check("first dialog offers no option", !p.offerSuppressOption(a))
    }

    // From the second consecutive dialog on, the option is
    // offered; taking it suppresses that origin only.
    run {
        val p = JsDialogFloodPolicy()
        p.notePresented()
        check("second dialog offers the option", p.offerSuppressOption(a))
        check("second dialog is not yet suppressed", !p.shouldSuppress(a))
        p.noteUserChoseSuppress(a)
        check("after the user chooses, that origin is suppressed", p.shouldSuppress(a))
        check("the choice is recorded for that origin", p.isUserSuppressed(a))
        check("another origin is not suppressed by the choice", !p.shouldSuppress(b))
        check("a suppressed origin offers no further option", !p.offerSuppressOption(a))
        check("no option without an origin", !p.offerSuppressOption(null))
        check("no chosen suppression without an origin", !p.isUserSuppressed(null))
    }

    // Navigation never releases a user-chosen suppression
    // (owner decision, 2026-11-29): leaving and returning
    // re-applies it. Only the explicit release ends it,
    // and only for the origin released.
    run {
        val p = JsDialogFloodPolicy()
        p.notePresented()
        p.noteUserChoseSuppress(a)
        p.noteNavigation()
        check("navigation keeps a chosen suppression", p.shouldSuppress(a))
        p.noteReload()
        check("reload keeps a chosen suppression", p.shouldSuppress(a))
        check("releasing another origin reports no record", !p.releaseUserSuppression(b))
        check("a failed release changes nothing", p.shouldSuppress(a))
        check("release reports the record existed", p.releaseUserSuppression(a))
        check("after release, dialogs show again", !p.shouldSuppress(a))
        check("a second release reports no record", !p.releaseUserSuppression(a))
    }

    // The hard cap suppresses even if the user never takes
    // the option, for every origin and without one.
    run {
        val p = JsDialogFloodPolicy()
        repeat(JsDialogFloodPolicy.HARD_CAP - 1) { p.notePresented() }
        check("one below the cap still shows", !p.shouldSuppress(a))
        p.notePresented()
        check("at the cap, suppression is automatic", p.shouldSuppress(a))
        check("at the cap, even another origin is suppressed", p.shouldSuppress(b))
        check("at the cap, even no origin is suppressed", p.shouldSuppress(null))
        check("the cap is not a user choice", !p.isUserSuppressed(a))
    }

    // A navigation resets the count (and with it the cap),
    // while a choice survives it.
    run {
        val p = JsDialogFloodPolicy()
        repeat(JsDialogFloodPolicy.HARD_CAP) { p.notePresented() }
        p.noteNavigation()
        check("navigation clears the cap", !p.shouldSuppress(a))
        check("navigation clears the option", !p.offerSuppressOption(a))
        p.notePresented()
        check("counting restarts after navigation", p.offerSuppressOption(a))
    }

    // The hard-cap notice is claimable exactly once per
    // fresh start — a page-caused same-origin commit
    // carries it over — and never for a user-chosen
    // suppression (SEN-14).
    run {
        val p = JsDialogFloodPolicy()
        repeat(JsDialogFloodPolicy.HARD_CAP) { p.notePresented() }
        check("hard-cap notice claimable at the cap", p.claimHardCapNotice(a))
        check("hard-cap notice only once", !p.claimHardCapNotice(a))
        p.noteNavigation()
        repeat(JsDialogFloodPolicy.HARD_CAP) { p.notePresented() }
        check("hard-cap notice resets on navigation", p.claimHardCapNotice(a))
    }
    run {
        val p = JsDialogFloodPolicy()
        p.notePresented()
        p.noteUserChoseSuppress(a)
        repeat(JsDialogFloodPolicy.HARD_CAP) { p.notePresented() }
        check("no hard-cap notice for a chosen suppression", !p.claimHardCapNotice(a))
        check("hard-cap notice still claimable for another origin",
            p.claimHardCapNotice(b))
    }

    // A same-URL reload does NOT reset the count (SEC-7):
    // a page that reloads after every dialog must still
    // reach the suppression offer and the hard cap.
    run {
        val p = JsDialogFloodPolicy()
        p.notePresented()
        p.noteReload()
        check("reload keeps the count: offer on the 2nd dialog",
            p.offerSuppressOption(a))
        repeat(JsDialogFloodPolicy.HARD_CAP - 1) { p.notePresented() }
        check("reload loop reaches the hard cap", p.shouldSuppress(a))
        check("hard-cap notice claimable across reloads", p.claimHardCapNotice(a))
    }

    // Records for two origins coexist; releasing one
    // leaves the other, and choosing twice is still one
    // record (one release clears it).
    run {
        val p = JsDialogFloodPolicy()
        p.noteUserChoseSuppress(a)
        p.noteUserChoseSuppress(b)
        p.noteUserChoseSuppress(a)
        check("two records coexist", p.isUserSuppressed(a) && p.isUserSuppressed(b))
        check("one release clears a twice-chosen record", p.releaseUserSuppression(a))
        check("the released origin shows again", !p.shouldSuppress(a))
        check("the other record survives", p.shouldSuppress(b))
    }

    // After a release, the option comes back as soon as
    // the count allows: the release does not touch the
    // count.
    run {
        val p = JsDialogFloodPolicy()
        p.notePresented()
        p.noteUserChoseSuppress(a)
        p.releaseUserSuppression(a)
        check("option offered again after release", p.offerSuppressOption(a))
        check("option offered for another origin after suppressing one",
            run {
                val q = JsDialogFloodPolicy()
                q.notePresented()
                q.noteUserChoseSuppress(a)
                q.offerSuppressOption(b)
            })
    }

    // A record and the cap at once: releasing the record
    // leaves the cap's suppression (and its notice).
    run {
        val p = JsDialogFloodPolicy()
        p.noteUserChoseSuppress(a)
        repeat(JsDialogFloodPolicy.HARD_CAP) { p.notePresented() }
        check("record and cap: suppressed", p.shouldSuppress(a))
        p.releaseUserSuppression(a)
        check("after release the cap still suppresses", p.shouldSuppress(a))
        check("after release the cap notice is claimable", p.claimHardCapNotice(a))
        check("no-origin dialogs follow the cap only", p.shouldSuppress(null))
    }
    run {
        val p = JsDialogFloodPolicy()
        repeat(JsDialogFloodPolicy.HARD_CAP) { p.notePresented() }
        check("cap notice claimable without an origin", p.claimHardCapNotice(null))
    }
    run {
        val p = JsDialogFloodPolicy()
        p.noteUserChoseSuppress(a)
        check("a record alone never suppresses no-origin dialogs", !p.shouldSuppress(null))
    }

    // The user-suppression notice (SEN-3 of v0.44.3):
    // claimed once per fresh start when a chosen
    // suppression first bites; taking the choice
    // pre-claims it for that start; a fresh start re-arms
    // it; a reload does not. (The boundary is the reset
    // rule's — a fresh start — not the document's.)
    run {
        val p = JsDialogFloodPolicy()
        check("no notice without a record", !p.claimUserSuppressionNotice(a))
        p.noteUserChoseSuppress(a)
        check("the choice pre-claims the notice",
            !p.claimUserSuppressionNotice(a))
        p.noteNavigation()
        check("notice claimable in a fresh start", p.claimUserSuppressionNotice(a))
        check("notice only once per fresh start", !p.claimUserSuppressionNotice(a))
        p.noteReload()
        check("reload does not re-arm the notice", !p.claimUserSuppressionNotice(a))
        check("no notice for an origin without a record",
            !p.claimUserSuppressionNotice(b))
    }

    // adoptFrom (SEC-1 of v0.44.3): a rebuilt tab takes
    // over the state — records, count and notice flags —
    // as an independent copy.
    run {
        val src = JsDialogFloodPolicy()
        src.notePresented()
        src.noteUserChoseSuppress(a)
        val dst = JsDialogFloodPolicy()
        dst.noteUserChoseSuppress(b)
        dst.adoptFrom(src, a)
        check("adopt takes the records", dst.isUserSuppressed(a))
        check("adopt replaces the target's records", !dst.isUserSuppressed(b))
        check("adopt takes the count", dst.offerSuppressOption(b))
        src.releaseUserSuppression(a)
        check("adopt is a copy, not a share", dst.isUserSuppressed(a))
    }

    // suppressionKey (SEN-R6-2): the displayed document's
    // key — while home is displayed there is none, since
    // the committed URL names the page under home.
    run {
        check(
            "no key while home is displayed",
            JsDialogResetPolicy.suppressionKey(true, "https://example.com/x") == null
        )
        check(
            "the key is the committed origin off home",
            JsDialogResetPolicy.suppressionKey(false, "https://example.com/x") ==
                "https://example.com"
        )
        check(
            "no key without a committed URL",
            JsDialogResetPolicy.suppressionKey(false, null) == null
        )
        check(
            "no key for a keyless document off home",
            JsDialogResetPolicy.suppressionKey(false, "data:text/html,hi") == null
        )
    }

    // The adoption carry marker (SEC-7/SEC-11 of
    // v0.44.3): one-shot, spent by the first load commit
    // either way, and a carry only when that commit
    // returns to the adopted document's origin.
    run {
        val p = JsDialogFloodPolicy()
        check("no carry without adoption", !p.consumeAdoptedCarry(a))
        val src = JsDialogFloodPolicy()
        p.adoptFrom(src, a)
        check("carry on return to the adopted origin", p.consumeAdoptedCarry(a))
        check("the marker is one-shot", !p.consumeAdoptedCarry(a))
    }
    run {
        val p = JsDialogFloodPolicy()
        p.adoptFrom(JsDialogFloodPolicy(), a)
        check("no carry onto a different origin", !p.consumeAdoptedCarry(b))
        check("a mismatched commit spends the marker", !p.consumeAdoptedCarry(a))
    }
    run {
        val p = JsDialogFloodPolicy()
        p.adoptFrom(JsDialogFloodPolicy(), null)
        check(
            "no marker when the old tab committed nothing nameable",
            !p.consumeAdoptedCarry(b)
        )
    }

    // A tab rebuilt twice before its restore load commits
    // inherits the first rebuild's unconsumed marker
    // (SEN-R4-2 / SEC-13); a fresh committed origin takes
    // precedence over the inherited one.
    run {
        val first = JsDialogFloodPolicy()
        first.adoptFrom(JsDialogFloodPolicy(), a)
        val second = JsDialogFloodPolicy()
        second.adoptFrom(first, null)
        check("a chained rebuild inherits the marker", second.consumeAdoptedCarry(a))
    }
    run {
        val first = JsDialogFloodPolicy()
        first.adoptFrom(JsDialogFloodPolicy(), a)
        val second = JsDialogFloodPolicy()
        second.adoptFrom(first, b)
        check("a committed origin beats the inherited marker", !second.consumeAdoptedCarry(a))
        val third = JsDialogFloodPolicy()
        third.adoptFrom(first, b)
        check("the committed origin is the marker", third.consumeAdoptedCarry(b))
    }

    // The marker's lifetime is the restore load itself:
    // the first load started after adoption may consume
    // it; a second start drops it (SEN-R4-1 / SEC-12),
    // and landing on the start page drops it at once
    // (SEC-12 / PER-R4-2).
    run {
        val p = JsDialogFloodPolicy()
        p.adoptFrom(JsDialogFloodPolicy(), a)
        p.noteLoadStarted()
        check("the restore load itself can carry", p.consumeAdoptedCarry(a))
    }
    run {
        val p = JsDialogFloodPolicy()
        p.adoptFrom(JsDialogFloodPolicy(), a)
        p.noteLoadStarted()
        p.noteLoadStarted()
        check("a second load start drops the marker", !p.consumeAdoptedCarry(a))
    }
    run {
        val p = JsDialogFloodPolicy()
        p.adoptFrom(JsDialogFloodPolicy(), a)
        p.dropAdoptedCarry()
        check("landing on home drops the marker", !p.consumeAdoptedCarry(a))
    }

    // The chained sequence across two rebuilds (SEN-R5-3):
    // each adoption re-arms the load-start window, so the
    // second rebuild's restore load is the one that may
    // carry — and a load started in between belongs to
    // the first rebuild's window, not the second's.
    run {
        val first = JsDialogFloodPolicy()
        first.adoptFrom(JsDialogFloodPolicy(), a)
        first.noteLoadStarted()
        val second = JsDialogFloodPolicy()
        second.adoptFrom(first, null)
        second.noteLoadStarted()
        check(
            "a chained rebuild still carries on its own restore load",
            second.consumeAdoptedCarry(a)
        )
    }
    run {
        val first = JsDialogFloodPolicy()
        first.adoptFrom(JsDialogFloodPolicy(), a)
        val second = JsDialogFloodPolicy()
        second.adoptFrom(first, null)
        second.noteLoadStarted()
        second.noteLoadStarted()
        check(
            "a chained rebuild drops the marker on a second start",
            !second.consumeAdoptedCarry(a)
        )
    }

    // JsDialogResetPolicy.suppressionOrigin: the key a
    // choice binds to. Hierarchical URLs only, normalized
    // like the reset rule's origin.
    run {
        check("key: plain https origin",
            JsDialogResetPolicy.suppressionOrigin("https://a.example/x?y") == a)
        check("key: port is part of the origin",
            JsDialogResetPolicy.suppressionOrigin("https://a.example:8443/x") ==
                "https://a.example:8443")
        check("key: userinfo is stripped",
            JsDialogResetPolicy.suppressionOrigin("https://u:p@a.example/x") == a)
        check("key: case is normalized",
            JsDialogResetPolicy.suppressionOrigin("HTTPS://A.EXAMPLE/x") == a)
        check("key: data URL has no origin",
            JsDialogResetPolicy.suppressionOrigin("data:text/html,hi") == null)
        check("key: about URL has no origin",
            JsDialogResetPolicy.suppressionOrigin("about:blank") == null)
        check("key: missing URL has no origin",
            JsDialogResetPolicy.suppressionOrigin(null) == null)
        // The "://" must be the scheme's own terminator
        // (PER-2/SEC-3 of v0.44.3): a data: or about: URL
        // whose body contains one is not an origin, and
        // neither are blob:/filesystem: wrappers or an
        // empty authority.
        check("key: data URL containing :// in its body has no origin",
            JsDialogResetPolicy.suppressionOrigin(
                "data:text/html,<a href=http://x.example/>x</a>") == null)
        check("key: about URL containing :// in its query has no origin",
            JsDialogResetPolicy.suppressionOrigin("about:blank?u=http://x.example/") == null)
        check("key: blob URL has no origin of its own",
            JsDialogResetPolicy.suppressionOrigin("blob:https://a.example/9f") == null)
        check("key: filesystem URL has no origin of its own",
            JsDialogResetPolicy.suppressionOrigin(
                "filesystem:https://a.example/temporary/f") == null)
        check("key: file URL has no authority to bind",
            JsDialogResetPolicy.suppressionOrigin("file:///sdcard/x.html") == null)
        check("key: empty authority has no origin",
            JsDialogResetPolicy.suppressionOrigin("https://") == null)
        check("key: empty string has no origin",
            JsDialogResetPolicy.suppressionOrigin("") == null)
        check("key: no path is still an origin",
            JsDialogResetPolicy.suppressionOrigin("https://a.example") == a)
    }

    // JsDialogResetPolicy (review round 4, SEN-1): which
    // commits reset the count.
    run {
        check("reset: user-initiated load resets",
            JsDialogResetPolicy.shouldReset(
                true, "https://a.example/x", "https://a.example/x"))
        check("reset: first document resets",
            JsDialogResetPolicy.shouldReset(
                false, "", "https://a.example/x"))
        check("reset: origin change resets",
            JsDialogResetPolicy.shouldReset(
                false, "https://a.example/x", "https://b.example/x"))
        check("reset: port change is an origin change",
            JsDialogResetPolicy.shouldReset(
                false, "https://a.example/x", "https://a.example:8443/x"))
        check("reset: page-caused same-origin navigation carries",
            !JsDialogResetPolicy.shouldReset(
                false, "https://a.example/x", "https://a.example/y"))
        check("reset: page-caused query churn carries",
            !JsDialogResetPolicy.shouldReset(
                false, "https://a.example/x?t=1", "https://a.example/x?t=2"))
        check("reset: page-caused reload carries",
            !JsDialogResetPolicy.shouldReset(
                false, "https://a.example/x", "https://a.example/x"))
        // Userinfo is not part of an origin (round 5,
        // SEN-2): adding or changing it must not launder
        // the count.
        check("reset: userinfo change is not an origin change",
            !JsDialogResetPolicy.shouldReset(
                false, "https://a.example/x", "https://u@a.example/x"))
        check("reset: userinfo on both sides still same origin",
            !JsDialogResetPolicy.shouldReset(
                false, "https://u:p@a.example/x", "https://a.example/y"))
        check("reset: scheme case is not an origin change",
            !JsDialogResetPolicy.shouldReset(
                false, "HTTPS://a.example/x", "https://a.example/y"))
    }

    println("JsDialogFloodPolicyTest: $checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
