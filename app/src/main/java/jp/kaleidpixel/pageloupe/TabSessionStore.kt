package jp.kaleidpixel.pageloupe

import org.json.JSONArray
import org.json.JSONObject

/**
 * One tab in the saved open-tab session. [url] is the savable
 * form of the tab's URL (see [savableTabUrl]); an empty URL
 * restores as the home page, keeping the tab's position and
 * mode. [title] is the page title saved with the URL
 * (v0.49.0, see [savableTabTitle]) so a restored tab's
 * switcher card can name its page before the page loads;
 * empty when no title may be saved for the tab.
 */
data class SavedTab(
    val url: String,
    val secret: Boolean,
    val desktop: Boolean,
    val title: String = "",
)

/** The saved open-tab session: every tab plus the active one. */
data class SavedSession(
    val tabs: List<SavedTab>,
    val activeIndex: Int,
)

/**
 * The URL form that may be written to a saved state: the home
 * marker for home tabs, the URL itself for http(s) links within
 * the length cap, and "" for anything else (data:, blob:,
 * over-cap and other unsavable URLs restore as home). This is
 * the same rule the instance-state Bundle applies; the session
 * codec below additionally keeps secret tabs' URLs, which the
 * system-held Bundle never does (owner decision, 2026-11-21 —
 * the session file is app-private storage, the Bundle is not).
 */
fun savableTabUrl(url: String?): String {
    if (url.isNullOrEmpty()) return ""
    if (isHomeUrl(url)) return HOME_URL_MARKER
    return if (isWebLink(url) && url.length <= TabSessionCodec.MAX_URL_LENGTH) url else ""
}

/**
 * The title form that may be written next to [savableUrl]
 * (the SAVABLE form of a tab's URL, as [savableTabUrl]
 * returns it): the title itself, cleaned and capped, when
 * the URL is a real page URL — and "" when the URL is blank
 * or the home marker. A title is only ever a page's name,
 * so it must not outlive the URL it names: a tab whose URL
 * does not survive (an unsavable URL restoring as home)
 * keeps no title, or the restored home card would wear the
 * previous page's name. The cleaning is
 * [PageFeaturePolicy.titleText], applied here rather than
 * trusted to the writer: a title read back from the file is
 * seeded into the tab's title field, whose every other
 * writer cleans at receipt (SEC-178), so the store enforces
 * the same rule on the way in — a doctored file cannot put
 * control or bidi characters on a switcher card. The cap is
 * the store's own bound behind the cleaning's, mirroring
 * the history store's.
 */
fun savableTabTitle(savableUrl: String, title: String): String {
    if (savableUrl.isEmpty() || savableUrl == HOME_URL_MARKER) return ""
    val cleaned = PageFeaturePolicy.titleText(title) ?: return ""
    return capTabTitle(cleaned)
}

/**
 * Which of a live tab's titles the session save may record
 * for the URL it is about to save ([url] is the tab's
 * deferred URL when it has one, else its current URL — the
 * same choice the save itself makes). Pure, so the pairing
 * rule is unit-tested; the caller passes the tab's fields.
 *
 * A recorded title pair ([deferredTitle] for
 * [deferredTitleUrl]) wins whenever it names [url]: the
 * tab's live title field is not evidence about that page —
 * for the capture stop's stash the document on screen is a
 * blank replacement that may report a title of its own, for
 * a restored tab nothing has loaded at all, and for a tab
 * whose deferred load is under way the page's own title has
 * not arrived yet (the pair is what keeps that window from
 * erasing the saved name). A tab still holding a deferred
 * URL without a pair for [url] records nothing. A loaded
 * tab pairs its live title only while the title is
 * attributed to [url] ([TitleAttribution.belongs]):
 * mid-navigation the field still holds the outgoing page's
 * title, and pairing it with the incoming URL would put the
 * wrong name on the restored card.
 */
fun savedTabTitle(
    deferredUrl: String?,
    deferredTitle: String?,
    deferredTitleUrl: String?,
    title: String,
    titleUrl: String?,
    url: String,
): String = when {
    deferredTitle != null && deferredTitleUrl == url -> deferredTitle
    deferredUrl != null -> ""
    TitleAttribution.belongs(titleUrl, url) -> title
    else -> ""
}

/** [title] truncated to the codec's per-title cap without
 * splitting a surrogate pair. */
fun capTabTitle(title: String): String {
    val max = TabSessionCodec.MAX_TITLE_LENGTH
    if (title.length <= max) return title
    var end = max
    if (end > 0 && title[end - 1].isHighSurrogate()) end--
    return title.substring(0, end)
}

/**
 * Serializer for the open-tab session file (owner decision,
 * 2026-11-21: open tabs persist across a cold start, secret
 * tabs included — by URL only; the secret profile itself is
 * still wiped at startup, so a restored secret tab starts
 * logged out).
 *
 * The caps mirror the instance-state Bundle's: each URL at most
 * [MAX_URL_LENGTH] characters and the whole list at most
 * [MAX_TOTAL_LENGTH], spent in tab order; a tab whose URL does
 * not fit stays in the list with an empty URL so positions and
 * the active index survive.
 *
 * Page titles ride along since v0.49.0 (owner request: a
 * restored tab's card showed the placeholder because nothing
 * named its page until the page loaded). A title is stored
 * under the optional key "t" — optional so documents written
 * before titles existed (and readers that predate them) stay
 * valid without a format-version bump: [FORMAT_VERSION] only
 * moves for a change that breaks reading, and [isCorruptDocument]
 * keeps accepting every document this codec has ever written.
 * Titles get their own caps (per title [MAX_TITLE_LENGTH],
 * [MAX_TOTAL_TITLE_LENGTH] for the list, spent in tab order
 * the same way); a title that does not fit is dropped, never
 * the URL under it. The savable-title rule ([savableTabTitle])
 * is applied on both encode and decode, against the savable
 * URL, so a title can never survive the URL it names.
 *
 * Pure JVM (org.json aside) so the rules are unit-testable.
 */
object TabSessionCodec {

    const val MAX_URL_LENGTH = 2048
    const val MAX_TOTAL_LENGTH = 16_384
    const val MAX_TITLE_LENGTH = 512
    const val MAX_TOTAL_TITLE_LENGTH = 16_384
    private const val FORMAT_VERSION = 1

    /**
     * Encode the current tabs. [tabs] carries each tab's raw
     * current (or deferred) URL and its current title; the
     * savable forms and the budgets are applied here.
     */
    fun encode(tabs: List<SavedTab>, activeIndex: Int): String {
        var budget = MAX_TOTAL_LENGTH
        var titleBudget = MAX_TOTAL_TITLE_LENGTH
        val arr = JSONArray()
        for (t in tabs) {
            var u = savableTabUrl(t.url)
            if (u.length > budget) u = ""
            budget -= u.length
            var title = savableTabTitle(u, t.title)
            if (title.length > titleBudget) title = ""
            titleBudget -= title.length
            val obj = JSONObject()
                .put("u", u)
                .put("s", if (t.secret) 1 else 0)
                .put("d", if (t.desktop) 1 else 0)
            if (title.isNotEmpty()) obj.put("t", title)
            arr.put(obj)
        }
        return JSONObject()
            .put("v", FORMAT_VERSION)
            .put("active", activeIndex)
            .put("tabs", arr)
            .toString()
    }

    /**
     * Parse a document written by [encode]. Tolerant: a corrupt
     * file yields null (the caller starts fresh), each URL is
     * re-validated through [savableTabUrl], and the active
     * index is clamped into range. A document with no tabs
     * yields null.
     */
    fun decode(json: String): SavedSession? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val arr = root.optJSONArray("tabs") ?: return null
        val tabs = ArrayList<SavedTab>(arr.length())
        var budget = MAX_TOTAL_LENGTH
        var titleBudget = MAX_TOTAL_TITLE_LENGTH
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            var u = savableTabUrl(obj.optString("u", ""))
            if (u.length > budget) u = ""
            budget -= u.length
            // Re-validated like the URL: cleaned, capped,
            // budgeted, and dropped when the URL it names
            // did not survive — a hand-edited or foreign
            // document cannot pair a title with a home
            // restore. Only a real string counts: a JSON
            // null or a number under "t" is no title (the
            // platform's optString would spell a null out
            // as the text "null").
            val rawTitle = obj.opt("t") as? String ?: ""
            var title = savableTabTitle(u, rawTitle)
            if (title.length > titleBudget) title = ""
            titleBudget -= title.length
            tabs.add(
                SavedTab(
                    url = u,
                    secret = obj.optInt("s", 0) == 1,
                    desktop = obj.optInt("d", 0) == 1,
                    title = title,
                ),
            )
        }
        if (tabs.isEmpty()) return null
        val active = root.optInt("active", 0).coerceIn(0, tabs.size - 1)
        return SavedSession(tabs, active)
    }

    /**
     * Which restored tab a launch lands on (owner decision,
     * 2026-12-01, v0.51.0): never a secret tab. When the
     * saved active tab is secret, the newest normal tab —
     * the last normal one in tab order — takes its place.
     * The secret tabs themselves stay in the list, untouched;
     * only the landing changes. Returns -1 when no tab
     * qualifies (an all-secret list, or an empty one): the
     * caller then opens a fresh normal tab instead of
     * activating a restored one.
     */
    fun launchActiveIndex(tabs: List<SavedTab>, activeIndex: Int): Int {
        if (tabs.isEmpty()) return -1
        val active = activeIndex.coerceIn(0, tabs.size - 1)
        if (!tabs[active].secret) return active
        return tabs.indexOfLast { !it.secret }
    }

    /**
     * Whether the launch landing rule ([launchActiveIndex])
     * applies to a restore at all (owner decision,
     * 2026-12-01, v0.51.0): only at a launch. [bundleRestore]
     * says the tab set came from the Bundle; a restore
     * through the session file is always a launch — including
     * the rare saved state that carries no tab URLs and so
     * falls back to the session file even in a lived-in
     * process. A Bundle restore is a launch only when the
     * process itself is fresh ([firstCreateInProcess]) — a
     * restart after the process died. A same-process
     * recreation (a config change, or the system destroying
     * the activity while the process lives) is not a launch:
     * the user keeps the tab they were viewing.
     */
    fun launchLandingApplies(bundleRestore: Boolean, firstCreateInProcess: Boolean): Boolean =
        !bundleRestore || firstCreateInProcess

    /**
     * Whether [json] is corrupt AT THE ROOT (not a JSON
     * object, a format version this build does not write,
     * or no tabs array) — as opposed to a well-formed
     * document that merely holds no savable tabs, which
     * [decode] also answers with null. The caller
     * evacuates a root-corrupt file instead of letting
     * the next save overwrite it unseen (SEN-2).
     */
    fun isCorruptDocument(json: String): Boolean {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return true
        if (root.optInt("v", -1) != FORMAT_VERSION) return true
        return root.optJSONArray("tabs") == null
    }
}
