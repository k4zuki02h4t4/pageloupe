package tests

import jp.kaleidpixel.pageloupe.PageFeaturePolicy
import jp.kaleidpixel.pageloupe.SavedTab
import jp.kaleidpixel.pageloupe.TabSessionCodec
import jp.kaleidpixel.pageloupe.capTabTitle
import jp.kaleidpixel.pageloupe.savableTabTitle
import jp.kaleidpixel.pageloupe.savableTabUrl
import jp.kaleidpixel.pageloupe.savedTabTitle

// JVM tests for the open-tab session codec (SEN-154): the
// savable-URL rule, the length caps and tolerant decoding.
// Runs with the test-only JSON-java jar ahead of android.jar,
// like RecorderJsonTest, because the codec uses org.json.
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

fun main() {
    // The savable-URL rule.
    check("https url is kept", savableTabUrl("https://a.example/") == "https://a.example/")
    check("http url is kept", savableTabUrl("http://a.example/") == "http://a.example/")
    check(
        "home url becomes the marker",
        savableTabUrl("pageloupe://newtab/") == "pageloupe://newtab/",
    )
    check("blank is empty", savableTabUrl("") == "" && savableTabUrl(null) == "")
    check("data url is dropped", savableTabUrl("data:text/html,hi") == "")
    check("blob url is dropped", savableTabUrl("blob:https://a.example/x") == "")
    check("about blank is dropped", savableTabUrl("about:blank") == "")
    val atCap = "https://a.example/" + "x".repeat(TabSessionCodec.MAX_URL_LENGTH - 18)
    check("url at the cap is kept", savableTabUrl(atCap) == atCap)
    check("url over the cap is dropped", savableTabUrl(atCap + "x") == "")

    // Round trip: urls, modes and the active index survive.
    val tabs = listOf(
        SavedTab("https://a.example/", secret = false, desktop = false),
        SavedTab("https://b.example/", secret = true, desktop = true),
        SavedTab("pageloupe://newtab/", secret = false, desktop = false),
    )
    val decoded = TabSessionCodec.decode(TabSessionCodec.encode(tabs, 1))
    check("round trip succeeds", decoded != null)
    check("round trip tabs", decoded?.tabs == tabs)
    check("round trip active", decoded?.activeIndex == 1)

    // Secret tabs keep their URL in the session file (the
    // system-held Bundle blanks them; this file does not).
    check(
        "secret url is kept",
        decoded?.tabs?.get(1)?.url == "https://b.example/" &&
            decoded?.tabs?.get(1)?.secret == true,
    )

    // Titles (v0.49.0): the savable-title rule keeps a title
    // only next to a real page URL.
    check(
        "title kept for a web url",
        savableTabTitle("https://a.example/", "Example") == "Example",
    )
    check(
        "title dropped for the home marker",
        savableTabTitle("pageloupe://newtab/", "PageLoupe") == "",
    )
    check("title dropped for a blank url", savableTabTitle("", "Example") == "")
    check(
        "title cap truncates",
        capTabTitle("x".repeat(600)).length == TabSessionCodec.MAX_TITLE_LENGTH,
    )
    check(
        "title cap does not split a surrogate pair",
        capTabTitle("x".repeat(511) + "\uD83D\uDE00" + "tail").length == 511,
    )

    // Titles round-trip, secret tabs included (same standing
    // as their URLs in this file).
    val titled = listOf(
        SavedTab("https://a.example/", secret = false, desktop = false, title = "Alpha"),
        SavedTab("https://b.example/", secret = true, desktop = false, title = "Beta"),
        SavedTab("pageloupe://newtab/", secret = false, desktop = false, title = "Home"),
        SavedTab("data:text/html,hi", secret = false, desktop = false, title = "Data"),
    )
    val titledDecoded = TabSessionCodec.decode(TabSessionCodec.encode(titled, 0))
    check("title round trip normal", titledDecoded?.tabs?.get(0)?.title == "Alpha")
    check("title round trip secret", titledDecoded?.tabs?.get(1)?.title == "Beta")
    check(
        "home tab keeps no title",
        titledDecoded?.tabs?.get(2)?.title == "" &&
            titledDecoded?.tabs?.get(2)?.url == "pageloupe://newtab/",
    )
    check(
        "unsavable tab keeps no title",
        titledDecoded?.tabs?.get(3)?.title == "" &&
            titledDecoded?.tabs?.get(3)?.url == "",
    )

    // Documents written before titles existed decode with
    // empty titles, and a titled document is not corruption.
    val legacy = TabSessionCodec.decode(
        """{"v":1,"active":0,"tabs":[{"u":"https://a.example/","s":0,"d":0}]}""",
    )
    check("legacy document has empty titles", legacy?.tabs?.get(0)?.title == "")
    check(
        "a titled document is not corrupt",
        !TabSessionCodec.isCorruptDocument(TabSessionCodec.encode(titled, 0)),
    )

    // Decode re-validates titles like URLs: an over-cap title
    // is truncated, and a title paired with a URL that does
    // not survive is dropped with it.
    val hostileTitle = TabSessionCodec.decode(
        """{"v":1,"active":0,"tabs":[""" +
            """{"u":"javascript:alert(1)","s":0,"d":0,"t":"Evil"},""" +
            """{"u":"https://ok.example/","s":0,"d":0,"t":"${"z".repeat(600)}"}]}""",
    )
    check(
        "decode drops the title of a dropped url",
        hostileTitle?.tabs?.get(0)?.title == "",
    )
    check(
        // The cleaning (PageFeaturePolicy.titleText) caps the
        // title, inside the store's own 512 bound; the
        // expectation is derived from the cleaning function
        // itself rather than a copied constant.
        "decode cleans and truncates an over-cap title",
        hostileTitle?.tabs?.get(1)?.title?.length ==
            PageFeaturePolicy.titleText("z".repeat(600))!!.length,
    )

    // Decode cleans titles (titleText): control and bidi
    // characters never reach a restored tab's title field,
    // and a non-string "t" is no title at all.
    val dirtyTitle = TabSessionCodec.decode(
        """{"v":1,"active":0,"tabs":[""" +
            """{"u":"https://a.example/","s":0,"d":0,"t":"A\u202eB"},""" +
            """{"u":"https://b.example/","s":0,"d":0,"t":null},""" +
            """{"u":"https://c.example/","s":0,"d":0,"t":123}]}""",
    )
    check(
        "decode strips bidi controls from titles",
        dirtyTitle?.tabs?.get(0)?.title == "AB",
    )
    check("decode treats a null title as none", dirtyTitle?.tabs?.get(1)?.title == "")
    check("decode treats a numeric title as none", dirtyTitle?.tabs?.get(2)?.title == "")

    // The pairing rule (savedTabTitle): a recorded pair wins
    // whenever it names the saved URL, never the live title
    // field; a loaded tab pairs its live title only while it
    // is attributed to the saved URL.
    check(
        "deferred pairs its recorded title",
        savedTabTitle(
            "https://a.example/", "Recorded", "https://a.example/",
            "Live (blank page)", null, "https://a.example/",
        ) == "Recorded",
    )
    check(
        "deferred without a recorded title pairs none",
        savedTabTitle(
            "https://a.example/", null, null, "Live", null, "https://a.example/",
        ) == "",
    )
    check(
        // The pair outlives the deferred URL's consumption:
        // during the restored tab's first load, a save still
        // records the pair's title for the loading URL.
        "consumed pair still pairs during the load",
        savedTabTitle(
            null, "Recorded", "https://a.example/",
            "", null, "https://a.example/",
        ) == "Recorded",
    )
    check(
        // A pair naming a different page never spends on
        // this URL; the live rules decide instead.
        "pair for another page does not pair",
        savedTabTitle(
            null, "Recorded", "https://other.example/",
            "Page", "https://a.example/", "https://a.example/",
        ) == "Page",
    )
    check(
        "loaded pairs an attributed title",
        savedTabTitle(
            null, null, null, "Page", "https://a.example/", "https://a.example/",
        ) == "Page",
    )
    check(
        "loaded drops an unattributed title",
        savedTabTitle(
            null, null, null, "Outgoing", "https://old.example/", "https://a.example/",
        ) == "",
    )
    check(
        "loaded drops a title with no attribution",
        savedTabTitle(null, null, null, "Page", null, "https://a.example/") == "",
    )

    // Title budget: titles past the budget drop in order;
    // the URLs under them are untouched. The cleaned length
    // comes from the cleaning function itself, so the
    // expectation tracks its cap instead of a copied number.
    val longTitle = "q".repeat(200)
    val cleanedLen = PageFeaturePolicy.titleText(longTitle)!!.length
    val manyTitled = (0 until 100).map {
        SavedTab("https://a.example/$it", secret = false, desktop = false, title = longTitle)
    }
    val titledBudgeted = TabSessionCodec.decode(TabSessionCodec.encode(manyTitled, 0))
    check(
        "title budget drops the tail titles",
        titledBudgeted?.tabs?.count { it.title.isNotEmpty() } ==
            TabSessionCodec.MAX_TOTAL_TITLE_LENGTH / cleanedLen,
    )
    check(
        "title budget keeps every url",
        titledBudgeted?.tabs?.all { it.url.isNotEmpty() } == true,
    )

    // Unsavable URLs keep their slot as blanks.
    val withBlank = TabSessionCodec.decode(
        TabSessionCodec.encode(
            listOf(
                SavedTab("data:text/html,hi", secret = false, desktop = false),
                SavedTab("https://a.example/", secret = false, desktop = false),
            ),
            1,
        ),
    )
    check(
        "unsavable url stays as a blank slot",
        withBlank?.tabs?.size == 2 && withBlank?.tabs?.get(0)?.url == "",
    )
    check("blank slot keeps active index", withBlank?.activeIndex == 1)

    // Total budget: URLs past the budget blank out in order,
    // earlier ones are untouched.
    val big = "https://a.example/" + "y".repeat(2_000 - 18)
    val many = (0 until 10).map { SavedTab(big, secret = false, desktop = false) }
    val budgeted = TabSessionCodec.decode(TabSessionCodec.encode(many, 0))
    check("budget keeps all slots", budgeted?.tabs?.size == 10)
    check(
        "budget blanks the tail",
        budgeted?.tabs?.count { it.url.isNotEmpty() } ==
            TabSessionCodec.MAX_TOTAL_LENGTH / 2_000,
    )

    // Active index is clamped into range.
    val clamped = TabSessionCodec.decode(
        """{"v":1,"active":9,"tabs":[{"u":"https://a.example/","s":0,"d":0}]}""",
    )
    check("active index clamps", clamped?.activeIndex == 0)
    val negative = TabSessionCodec.decode(
        """{"v":1,"active":-3,"tabs":[{"u":"https://a.example/","s":0,"d":0}]}""",
    )
    check("negative active clamps", negative?.activeIndex == 0)

    // Corrupt documents decode to null, never a crash.
    check("garbage decodes to null", TabSessionCodec.decode("nope") == null)
    check("empty decodes to null", TabSessionCodec.decode("") == null)
    check(
        "no tabs decodes to null",
        TabSessionCodec.decode("""{"v":1,"active":0,"tabs":[]}""") == null,
    )

    // Decode re-validates URLs through the same rule.
    val hostile = TabSessionCodec.decode(
        """{"v":1,"active":0,"tabs":[{"u":"javascript:alert(1)","s":0,"d":0},""" +
            """{"u":"https://ok.example/","s":1,"d":0}]}""",
    )
    check(
        "decode drops unsavable urls to blanks",
        hostile?.tabs?.get(0)?.url == "" &&
            hostile?.tabs?.get(1)?.url == "https://ok.example/",
    )

    // isCorruptDocument draws the SEN-2 line: a written
    // document (or a well-formed one with no savable tabs)
    // is not corruption; a broken root is.
    check(
        "a written document is not corrupt",
        !TabSessionCodec.isCorruptDocument(TabSessionCodec.encode(tabs, 0))
    )
    check(
        "garbage is corrupt",
        TabSessionCodec.isCorruptDocument("not json")
    )
    check(
        "a foreign version is corrupt",
        TabSessionCodec.isCorruptDocument("""{"v":99,"tabs":[]}""")
    )
    check(
        "a missing tabs array is corrupt",
        TabSessionCodec.isCorruptDocument("""{"v":1}""")
    )
    check(
        "an empty but well-formed document is not corrupt",
        !TabSessionCodec.isCorruptDocument("""{"v":1,"tabs":[]}""")
    )

    // The launch landing (v0.51.0): a launch never lands on
    // a secret tab. A normal saved active stays; a secret
    // saved active yields to the newest (last) normal tab;
    // an all-secret list yields -1 (the caller opens a
    // fresh normal tab).
    fun tab(secret: Boolean) =
        SavedTab("https://x.example/", secret = secret, desktop = false)
    check(
        "launch landing: normal active stays",
        TabSessionCodec.launchActiveIndex(listOf(tab(false), tab(true)), 0) == 0
    )
    check(
        "launch landing: secret active yields to the last normal tab",
        TabSessionCodec.launchActiveIndex(
            listOf(tab(false), tab(true), tab(false), tab(true)), 3
        ) == 2
    )
    check(
        "launch landing: secret active with the only normal tab before it",
        TabSessionCodec.launchActiveIndex(listOf(tab(false), tab(true)), 1) == 0
    )
    check(
        "launch landing: all-secret yields -1",
        TabSessionCodec.launchActiveIndex(listOf(tab(true), tab(true)), 1) == -1
    )
    check(
        "launch landing: a single secret tab yields -1",
        TabSessionCodec.launchActiveIndex(listOf(tab(true)), 0) == -1
    )
    check(
        "launch landing: a single normal tab stays",
        TabSessionCodec.launchActiveIndex(listOf(tab(false)), 0) == 0
    )
    check(
        "launch landing: an out-of-range active is coerced before the rule",
        TabSessionCodec.launchActiveIndex(listOf(tab(false), tab(true)), 99) == 0
    )
    check(
        "launch landing: the last normal tab wins, not the nearest one",
        TabSessionCodec.launchActiveIndex(
            listOf(tab(true), tab(false), tab(true), tab(false)), 0
        ) == 3
    )
    check(
        "launch landing: a negative active is coerced before the rule",
        TabSessionCodec.launchActiveIndex(listOf(tab(true), tab(false)), -5) == 1
    )
    check(
        "launch landing: an empty list yields -1",
        TabSessionCodec.launchActiveIndex(emptyList(), 0) == -1
    )

    // Whether the rule applies at all (v0.51.0): only at a
    // launch. A cold start always is one; a Bundle restore
    // only when the process itself is fresh.
    check(
        "landing applies: a cold start in a fresh process",
        TabSessionCodec.launchLandingApplies(
            bundleRestore = false, firstCreateInProcess = true
        )
    )
    check(
        "landing applies: a cold start in a lived-in process (finish + relaunch)",
        TabSessionCodec.launchLandingApplies(
            bundleRestore = false, firstCreateInProcess = false
        )
    )
    check(
        "landing applies: a Bundle restore in a fresh process (process death)",
        TabSessionCodec.launchLandingApplies(
            bundleRestore = true, firstCreateInProcess = true
        )
    )
    check(
        "landing does not apply: a Bundle restore in the same process (recreation)",
        !TabSessionCodec.launchLandingApplies(
            bundleRestore = true, firstCreateInProcess = false
        )
    )

    if (failures > 0) {
        println("TabSessionStoreTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("TabSessionStoreTest: all $checks checks passed")
}
