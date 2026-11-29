package jp.kaleidpixel.pageloupe

/**
 * Flood control for one tab's JavaScript dialogs
 * (SEN-386, security-audit run-4 NV#2).
 *
 * A page can re-raise a dialog the instant the previous
 * one is answered (a tight alert loop), and before this
 * policy nothing bounded that: the user had to win a
 * timing race against the next dialog to reach the tab
 * UI at all, and a restored session could return to the
 * same loop after a restart. Chrome's answer is a
 * "prevent this page from creating additional dialogs"
 * affordance; this policy is the state behind the same
 * idea here. It keeps two kinds of suppression apart,
 * because they answer to different authorities:
 *
 * - The user's own choice. From the second consecutive
 *   dialog on, the dialog offers a suppress option; if
 *   the user takes it, that ORIGIN's dialogs are answered
 *   unseen (cancelled) until the user releases the
 *   suppression through the menu — never by navigation.
 *   The choice is recorded per origin (owner decision,
 *   2026-11-29, closing the round-4 SEC-Q-1 question):
 *   origin changes, reloads the user starts, back and
 *   forward — none of them release what the user chose;
 *   leaving and returning re-applies it. The origin is
 *   the COMMITTED (top) document's: a subframe's dialogs
 *   bind to the page the user is looking at, which is
 *   what the option's "this page" names, and it keeps
 *   the record and the menu's release on the same scale
 *   (review round 1 of v0.44.3, SEN-1) —
 *   a record keyed to an embedded frame's origin could
 *   never be reached by the release. (The menu and tab
 *   rebuilds read the DISPLAYED key instead — null while
 *   home is shown; see BrowserTab.displayedSuppressionOrigin
 *   and the note at presentJsDialog's assignment.) The records live
 *   in this per-tab policy and travel with the tab
 *   across rebuilds (adoptFrom: a page that crashes its
 *   own renderer must not shed them, SEC-1); closing
 *   the tab ends them, and they are not persisted, so a
 *   session restore starts without them.
 * - The automatic backstop. After [HARD_CAP] consecutive
 *   dialogs the rest are suppressed even without the
 *   option being taken — a loop the user keeps dismissing
 *   out of habit still ends. This suppression is the
 *   page's doing, not the user's, so it follows the
 *   count's reset rule below: a fresh start clears it.
 *
 * A fresh start resets the count and the backstop: a
 * user-initiated navigation or an origin change
 * (JsDialogResetPolicy). A page-caused same-origin
 * commit — a self-reload, a script navigation — does
 * NOT reset: the page is the same actor asking again.
 *
 * Origins here are the suppression keys of
 * [JsDialogResetPolicy.suppressionOrigin]: a key exists
 * only for a hierarchical URL with a real authority
 * (a hierarchical scheme — http: and https: in
 * practice). A tab whose committed document has
 * none (a top-level data: page, about:blank) gets no
 * suppress option and cannot record a choice — the
 * choice must name a page, and those documents have no
 * origin to bind — but the backstop still applies.
 *
 * beforeunload is exempt by the caller's construction
 * (it never reaches this policy): it cannot loop on its
 * own — it fires on a navigation attempt — and answering
 * it unseen in either direction would decide a
 * navigation for the user.
 *
 * Pure and JVM-tested (JsDialogFloodPolicyTest);
 * MainActivity presents and answers, BrowserTab owns
 * one instance per tab. Main-thread use only.
 */
class JsDialogFloodPolicy {

    private var consecutive = 0
    private val userSuppressedOrigins = mutableSetOf<String>()
    private var hardCapNotified = false
    private var userNoticeClaimed = false
    private var adoptedOrigin: String? = null
    private var adoptedCarryPending = false
    private var adoptedLoadStarted = false

    /**
     * Whether a new dialog request from [origin] should be
     * answered unseen: the user suppressed that origin, or
     * the consecutive count reached the hard cap.
     */
    fun shouldSuppress(origin: String?): Boolean =
        isUserSuppressed(origin) || consecutive >= HARD_CAP

    /** Whether [origin]'s dialogs are suppressed by the
     * user's own choice (as opposed to the hard cap). */
    fun isUserSuppressed(origin: String?): Boolean =
        origin != null && origin in userSuppressedOrigins

    /**
     * Whether suppression is the hard cap's doing (not the
     * user's own choice) and the user has not been told yet
     * (review round 2, SEN-14): automatic suppression the
     * user cannot discover reads as "the page stopped
     * responding", so the first hard-cap suppression after
     * a fresh start is announced once. Claimed by the caller
     * when it shows the announcement.
     */
    fun claimHardCapNotice(origin: String?): Boolean {
        if (isUserSuppressed(origin) || consecutive < HARD_CAP || hardCapNotified) {
            return false
        }
        hardCapNotified = true
        return true
    }

    /**
     * Whether the dialog about to be built should carry
     * the suppress option: from the second consecutive
     * dialog on (the count is of dialogs already shown),
     * for an origin the user has not already chosen to
     * suppress. An origin is required: without one the
     * choice could not be scoped to the page asking.
     */
    fun offerSuppressOption(origin: String?): Boolean =
        origin != null && !isUserSuppressed(origin) && consecutive >= 1

    /** A dialog was actually presented to the user. */
    fun notePresented() {
        consecutive++
    }

    /**
     * Whether the caller should announce that [origin]'s
     * dialogs are being suppressed by the user's own
     * earlier choice (review round 1 of v0.44.3, SEN-3):
     * the choice now outlives navigation, so a returning
     * user can meet silent cancellations with no memory
     * of choosing them. The first suppression after a
     * fresh start announces once, naming the menu
     * release; claimed by the caller when it shows the
     * announcement. Taking the option claims it too —
     * the choice's own feedback is that start's
     * announcement. (The boundary is the reset rule's,
     * not the document's: a page-caused same-origin
     * commit does not re-arm it.)
     */
    fun claimUserSuppressionNotice(origin: String?): Boolean {
        if (!isUserSuppressed(origin) || userNoticeClaimed) return false
        userNoticeClaimed = true
        return true
    }

    /** The user took the suppress option for [origin]. */
    fun noteUserChoseSuppress(origin: String) {
        userSuppressedOrigins.add(origin)
        userNoticeClaimed = true
    }

    /**
     * The explicit release (the menu item): [origin]'s
     * dialogs are shown again. Returns whether a record
     * existed. This is the ONLY way a user-chosen
     * suppression ends while the tab lives — navigation
     * never releases it.
     */
    fun releaseUserSuppression(origin: String): Boolean =
        userSuppressedOrigins.remove(origin)

    /**
     * Take over [other]'s state wholesale (tab rebuilds:
     * a renderer crash recovery, the DevTools phase-2
     * reconnect, the remote-debug recreation). The state
     * records the USER's choices and refusals, and a page
     * that can crash its own renderer must not be able
     * to shed them by being rebuilt (review round 1 of
     * v0.44.3, SEC-1) — the same rule the prompt
     * suppression fields already follow. The records are
     * copied, not shared: the two policies are independent
     * from here on.
     *
     * The adoption also arms a one-shot carry marker,
     * consumed through [consumeAdoptedCarry]:
     * [displayedOrigin] is the key of the document the
     * old tab was DISPLAYING
     * (BrowserTab.displayedSuppressionOrigin): the origin
     * of the document it had actually committed — NOT the
     * URL it was navigating to (review round 3, SEC-11) —
     * or null while the start page was displayed, when
     * the committed URL names the page under home rather
     * than what was on screen (round 5, SEN-R5-2). The
     * rebuilt tab's first load commit back to that origin
     * is judged a carry, not a fresh start.
     * The marker lives here, not in any URL field: the
     * committed-URL fields keep their "committed only"
     * meaning for their other readers (round 3, SEC-10).
     *
     * The marker exists only with a concrete origin: an
     * old tab that had committed no document with one
     * arms nothing, and its count follows the ordinary
     * reset rule (round 4, SEN-R4-3 / SEC-13) — EXCEPT
     * that a still-unconsumed marker on [other] is
     * inherited instead, so a tab rebuilt twice before
     * its restore load commits keeps the origin the
     * first rebuild adopted (round 4, SEN-R4-2 / SEC-13).
     * The marker's lifetime is the rebuild's own restore
     * load: see [noteLoadStarted] and [dropAdoptedCarry].
     */
    fun adoptFrom(other: JsDialogFloodPolicy, displayedOrigin: String?) {
        consecutive = other.consecutive
        userSuppressedOrigins.clear()
        userSuppressedOrigins.addAll(other.userSuppressedOrigins)
        hardCapNotified = other.hardCapNotified
        userNoticeClaimed = other.userNoticeClaimed
        val inherited = if (other.adoptedCarryPending) other.adoptedOrigin else null
        adoptedOrigin = displayedOrigin ?: inherited
        adoptedCarryPending = adoptedOrigin != null
        adoptedLoadStarted = false
    }

    /**
     * Consume the adoption carry marker (see [adoptFrom]):
     * true when the rebuilt tab's restore commit is judged
     * a carry — its origin matches the adopted one (a
     * judgment by origin, not a claim that it is the same
     * document). The marker is spent either way: a
     * restore that lands on a different origin falls back
     * to the ordinary reset rule for that commit, and
     * later commits are unaffected.
     */
    fun consumeAdoptedCarry(newOrigin: String?): Boolean {
        if (!adoptedCarryPending) return false
        adoptedCarryPending = false
        return adoptedOrigin == newOrigin
    }

    /**
     * A load started in the rebuilt tab (BrowserTab's
     * onPageStarted). The carry marker covers the FIRST
     * load started after the adoption — the rebuild's own
     * restore load. If a second load starts while the
     * marker is still pending, the restore evidently
     * never produced the returning commit (it ended
     * uncommitted, or was superseded), and the marker is
     * dropped: a load the user starts after that is a
     * fresh start under the ordinary rule, not a carry
     * (round 4, SEN-R4-1 / SEC-12).
     */
    fun noteLoadStarted() {
        if (!adoptedCarryPending) return
        if (adoptedLoadStarted) {
            adoptedCarryPending = false
        } else {
            adoptedLoadStarted = true
        }
    }

    /**
     * Drop the carry marker: the rebuilt tab landed on
     * the start page (BrowserTab.loadHome), so the
     * restore was abandoned before it began. Whatever
     * the user opens from home is judged by the ordinary
     * reset rule (round 4, SEC-12 / PER-R4-2).
     */
    fun dropAdoptedCarry() {
        adoptedCarryPending = false
    }

    /**
     * A fresh start: a commit [JsDialogResetPolicy.shouldReset]
     * judges new (a user-initiated load, an origin change,
     * no previous document). The count and the notices
     * start over. NOT called for a page-caused same-origin
     * load commit or an adopted carry commit — those go
     * through [noteReload] — nor for a commit with no load
     * started, which reaches neither. (Exception: a
     * same-document commit that follows an UNCOMMITTED
     * load still sees the load-started flag standing and
     * does reach one of the two — the accepted SEN-222
     * residue.) The user's suppression records
     * deliberately survive — they are released only
     * through [releaseUserSuppression].
     */
    fun noteNavigation() {
        consecutive = 0
        hardCapNotified = false
        userNoticeClaimed = false
    }

    /**
     * A load commit that is not a fresh start: a page-caused
     * same-origin commit (review round 4, SEN-1/SEC-2), or
     * an adopted carry commit after a tab rebuild. The
     * count and the notices carry over. Which commits reset
     * is decided by [JsDialogResetPolicy.shouldReset] — a
     * user-initiated navigation or an origin change resets;
     * a page-caused same-origin commit (a self-reload, a
     * script navigation, a query rewrite) does not, so a
     * page cannot launder its dialog count through reloads
     * or URL churn. The user's suppression records are
     * outside this rule entirely: neither branch touches
     * them. (A commit with no load started reaches neither
     * this nor [noteNavigation] — except a same-document
     * commit after an uncommitted load, where the flag
     * still stands; see [noteNavigation].)
     */
    fun noteReload() {
        // Intentionally no state change: the page is the
        // same actor asking again.
    }

    companion object {
        /** Consecutive dialogs after which suppression is
         * automatic, option or not. */
        const val HARD_CAP = 10
    }
}

/**
 * Whether a committing document resets a tab's JS-dialog
 * count (pure, JVM-tested). The rule (review round 4,
 * SEN-1/SEC-2/PER-5): reset when the load was initiated by
 * the user (address bar, reload button, back/forward, a
 * gestured link click — the userNav the tab tracked), or
 * when the origin changes, or when there is no previous
 * document. A page-caused commit within the same origin —
 * self-reload, script navigation, query-string churn —
 * carries the count over. This rule governs only the
 * automatic side of [JsDialogFloodPolicy]; a suppression
 * the user chose is released explicitly, never here.
 */
object JsDialogResetPolicy {

    fun shouldReset(userInitiated: Boolean, previousUrl: String, newUrl: String): Boolean {
        if (userInitiated) return true
        if (previousUrl.isEmpty()) return true
        return originOf(previousUrl) != originOf(newUrl)
    }

    /**
     * The suppression key for a page URL: its origin, or
     * null when the URL has no hierarchical origin with a
     * real authority (data:, about:, file:, a missing
     * URL). A null key cannot record or match a
     * user-chosen suppression — the choice must name the
     * page it binds.
     *
     * The "://" must be the scheme's own terminator, with
     * a valid scheme token in front of it and a non-empty
     * authority behind it (review round 1 of v0.44.3,
     * PER-2/SEC-3): a data: URL whose body merely
     * CONTAINS "://" (a link inside the page) is not an
     * origin, and blob:/filesystem: URLs — whose scheme
     * token check fails on the inner ":" — do not mint a
     * key that differs from the origin inside them.
     */
    fun suppressionOrigin(url: String?): String? {
        if (url == null) return null
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = url.substring(0, schemeEnd)
        if (!scheme[0].isLetter() ||
            !scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
        ) {
            return null
        }
        val origin = originOf(url)
        // An empty authority (file:///…, https://) names
        // no origin a choice could bind to.
        if (origin.length <= schemeEnd + 3) return null
        return origin
    }

    /**
     * The suppression key of the document a tab is
     * DISPLAYING: [suppressionOrigin] of its committed
     * URL, except while the start page is displayed. Home
     * leaves the committed URL pointing at the page under
     * it, and that page is not what is on screen — for
     * the readers of THIS key (the menu's release item
     * and the tab rebuilds' carry marker) its key must
     * neither match nor be released. The dialog side does
     * NOT use this key: it reads [suppressionOrigin] of
     * the committed URL directly, so a page still on
     * screen during a home load keeps its suppression
     * (review round 7 of v0.44.3, SEC-1). Consolidated in
     * round 6 (SEN-R6-2) after three hand-written copies
     * drifted apart.
     */
    fun suppressionKey(homeDisplayed: Boolean, committedUrl: String?): String? {
        if (homeDisplayed) return null
        return suppressionOrigin(committedUrl)
    }

    /**
     * scheme://host[:port] by tolerant string surgery (no
     * URI parsing: the inputs are WebView-reported URLs,
     * and a parse failure must fall back to comparing the
     * whole string, never to "same origin"). Userinfo is
     * stripped (review round 5, SEN-2): it is not part of
     * an origin, and leaving it in let a page reset its
     * count by navigating to the same host with a
     * userinfo part attached.
     */
    fun originOf(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return url
        val authStart = schemeEnd + 3
        var authEnd = url.length
        for (i in authStart until url.length) {
            val c = url[i]
            if (c == '/' || c == '?' || c == '#' || c == '\\') {
                authEnd = i
                break
            }
        }
        var authority = url.substring(authStart, authEnd)
        val at = authority.lastIndexOf('@')
        if (at >= 0) authority = authority.substring(at + 1)
        return (url.substring(0, authStart) + authority).lowercase()
    }
}
