package tests

import jp.kaleidpixel.pageloupe.AdBlockPolicy
import jp.kaleidpixel.pageloupe.CompiledPattern
import jp.kaleidpixel.pageloupe.FilterListParser
import jp.kaleidpixel.pageloupe.FilterSetCodec
import jp.kaleidpixel.pageloupe.PatternRule
import jp.kaleidpixel.pageloupe.FilterSet
import jp.kaleidpixel.pageloupe.FilterSetCompiler
import jp.kaleidpixel.pageloupe.PublicSuffixList
import jp.kaleidpixel.pageloupe.ResourceType
import jp.kaleidpixel.pageloupe.StubKind
import java.io.File

// JVM tests for the ad-block decision (adblock-spec.md
// sections 2.2, 2.3, 2.5): priority order, the candidate
// rule for conditions, per-site OFF, page exceptions, and
// the \$redirect fallbacks. Sets are built through the real
// parser + compiler pipeline from hand-written list text.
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

private val psl = PublicSuffixList.parse(
    File("app/src/main/assets/psl.bin").readBytes(),
)

private fun buildSet(vararg lists: Pair<String, String>): FilterSet {
    val inputs = lists.map { (id, text) ->
        FilterSetCompiler.ListInput(id, FilterListParser(psl).parse(text))
    }
    return FilterSetCompiler.compile(inputs, psl).set
}

private fun decide(
    set: FilterSet,
    url: String,
    pageHost: String? = "news.example",
    method: String = "GET",
    types: Set<ResourceType>? = null,
    userSiteOff: Boolean = false,
): AdBlockPolicy.Decision = AdBlockPolicy.decide(
    set, psl,
    AdBlockPolicy.BlockRequest(
        url = url,
        pageHost = pageHost,
        method = method,
        typeCandidates = types ?: AdBlockPolicy.typeCandidates(null, url),
        userSiteOff = userSiteOff,
    ),
)

private fun blocked(set: FilterSet, url: String, pageHost: String? = "news.example"): Boolean =
    decide(set, url, pageHost).verdict == AdBlockPolicy.Verdict.BLOCK

fun main() {
    // -- Plain domain blocking --------------------------------
    run {
        val set = buildSet("t" to "||ads.example.com^\n")
        check(
            "domain blocked",
            blocked(set, "https://ads.example.com/banner.js"),
        )
        check(
            "subdomain blocked by suffix",
            blocked(set, "https://sub.ads.example.com/x.js"),
        )
        check(
            "unrelated host allowed",
            !blocked(set, "https://cdn.example.com/x.js"),
        )
        check(
            "lookalike host allowed",
            !blocked(set, "https://notads.example.com.evil.example/x.js"),
        )
        val d = decide(set, "https://ads.example.com/banner.js")
        check("decision attributes the list", d.listId == "t")
    }

    // -- Priority ---------------------------------------------
    run {
        val set = buildSet(
            "t" to "||site.example^\n@@||cdn.site.example^\n",
        )
        check(
            "exception beats block",
            !blocked(set, "https://cdn.site.example/x.js"),
        )
        check(
            "block stands elsewhere",
            blocked(set, "https://img.site.example/x.js"),
        )
    }
    run {
        val set = buildSet(
            "t" to "||tracker.example^\$important\n@@||tracker.example^\n",
        )
        check(
            "important block beats plain exception",
            blocked(set, "https://tracker.example/pixel.gif"),
        )
    }
    run {
        val set = buildSet(
            "t" to "||tracker.example^\n@@||tracker.example^\$important\n",
        )
        check(
            "important exception beats plain block",
            !blocked(set, "https://tracker.example/pixel.gif"),
        )
    }
    run {
        val set = buildSet(
            "t" to "||tracker.example^\$important\n@@||tracker.example^\$important\n",
        )
        check(
            "important exception beats important block",
            !blocked(set, "https://tracker.example/pixel.gif"),
        )
    }

    // -- Caller-side gates ------------------------------------
    run {
        val set = buildSet("t" to "||ads.example.com^\n")
        check(
            "user per-site OFF allows everything",
            decide(
                set, "https://ads.example.com/x.js", userSiteOff = true,
            ).verdict == AdBlockPolicy.Verdict.ALLOW,
        )
        check(
            "non-http scheme allowed",
            decide(set, "data:image/png;base64,AAAA").verdict ==
                AdBlockPolicy.Verdict.ALLOW,
        )
    }

    // -- Conditions and the candidate rule --------------------
    run {
        val set = buildSet("t" to "||ads.example^\$third-party\n")
        check(
            "third-party rule blocks cross-site",
            blocked(set, "https://ads.example/x.js", pageHost = "news.example"),
        )
        check(
            "third-party rule does not block first-party",
            !blocked(set, "https://ads.example/x.js", pageHost = "ads.example"),
        )
        check(
            "unknown page: party is a candidate set, block needs all",
            !blocked(set, "https://ads.example/x.js", pageHost = null),
        )
    }
    run {
        val set = buildSet("t" to "||cdn.example^\$image\n")
        check(
            "typed rule blocks when the type is certain",
            decide(
                set, "https://cdn.example/pic",
                types = setOf(ResourceType.IMAGE),
            ).verdict == AdBlockPolicy.Verdict.BLOCK,
        )
        check(
            "typed block does not fire on mixed candidates",
            decide(
                set, "https://cdn.example/pic",
                types = setOf(ResourceType.IMAGE, ResourceType.SCRIPT),
            ).verdict == AdBlockPolicy.Verdict.ALLOW,
        )
    }
    run {
        val set = buildSet(
            "t" to "||cdn.example^\n@@||cdn.example^\$image\n",
        )
        check(
            "typed exception fires on any matching candidate",
            decide(
                set, "https://cdn.example/pic",
                types = setOf(ResourceType.IMAGE, ResourceType.SCRIPT),
            ).verdict == AdBlockPolicy.Verdict.ALLOW,
        )
        check(
            "typed exception does not fire without the type",
            decide(
                set, "https://cdn.example/app.js",
                types = setOf(ResourceType.SCRIPT),
            ).verdict == AdBlockPolicy.Verdict.BLOCK,
        )
    }
    run {
        val set = buildSet("t" to "||api.example^\$method=post\n")
        check(
            "method rule blocks POST",
            decide(set, "https://api.example/collect", method = "POST")
                .verdict == AdBlockPolicy.Verdict.BLOCK,
        )
        check(
            "method rule passes GET",
            decide(set, "https://api.example/collect", method = "GET")
                .verdict == AdBlockPolicy.Verdict.ALLOW,
        )
    }
    run {
        val set = buildSet("t" to "||ads.example^\$domain=news.example\n")
        check(
            "domain rule applies on the named page",
            blocked(set, "https://ads.example/x.js", pageHost = "news.example"),
        )
        check(
            "domain rule silent on other pages",
            !blocked(set, "https://ads.example/x.js", pageHost = "blog.example"),
        )
        check(
            "domain rule silent without a page (SW hole)",
            !blocked(set, "https://ads.example/x.js", pageHost = null),
        )
    }

    // -- Page exceptions --------------------------------------
    run {
        val set = buildSet(
            "t" to "||ads.example^\n@@||news.example^\$document\n",
        )
        check(
            "document exception opens the page",
            !blocked(set, "https://ads.example/x.js", pageHost = "news.example"),
        )
        check(
            "document exception does not leak to other pages",
            blocked(set, "https://ads.example/x.js", pageHost = "blog.example"),
        )
    }

    // -- Pattern rules ----------------------------------------
    run {
        val set = buildSet("t" to "/ads/banner/*\n")
        check(
            "pattern blocks",
            blocked(set, "https://site.example/ads/banner/1.gif"),
        )
        check(
            "pattern passes other paths",
            !blocked(set, "https://site.example/content/1.gif"),
        )
    }
    run {
        val set = buildSet("t" to "||tracker.example/collect*\n")
        check(
            "host-anchored pattern blocks its path",
            blocked(set, "https://tracker.example/collect?a=1"),
        )
        check(
            "host-anchored pattern passes other paths",
            !blocked(set, "https://tracker.example/other"),
        )
    }
    run {
        // '^' is a separator position of its own: in
        // "||tracker.example^/collect" the separator consumes
        // the path's '/', and the literal "/collect" then
        // needs a second one. Real lists contain no such
        // sequence (verified against EasyList / EasyPrivacy /
        // AdGuard Japanese on 2026-11-29); the matcher keeps
        // the strict ABP reading regardless.
        val set = buildSet("t" to "||tracker.example^/collect*\n")
        check(
            "separator plus literal slash does not match a plain path",
            !blocked(set, "https://tracker.example/collect?a=1"),
        )
        check(
            "separator plus literal slash matches a doubled slash",
            blocked(set, "https://tracker.example//collect?a=1"),
        )
    }
    run {
        val set = buildSet("t" to "*/AdBanner/*\$match-case\n")
        check(
            "match-case matches exact case",
            blocked(set, "https://site.example/AdBanner/x.gif"),
        )
        check(
            "match-case rejects different case",
            !blocked(set, "https://site.example/adbanner/x.gif"),
        )
    }
    run {
        val set = buildSet("t" to "*/adbanner/*\n")
        check(
            "case-insensitive pattern matches any case",
            blocked(set, "https://site.example/AdBanner/x.gif"),
        )
    }
    run {
        val set = buildSet("t" to "|https://locked.example/ads|\n")
        check(
            "start+end anchored pattern matches the whole URL",
            blocked(set, "https://locked.example/ads"),
        )
        check(
            "end anchor rejects a longer URL",
            !blocked(set, "https://locked.example/ads/more"),
        )
    }

    // -- Redirects --------------------------------------------
    run {
        val set = buildSet("t" to "||cdn.third.example^\$redirect=noop.js\n")
        val d = decide(set, "https://cdn.third.example/lib.js")
        check("third-party redirect serves the stub", d.verdict == AdBlockPolicy.Verdict.STUB)
        check("stub kind", d.stub == StubKind.JS)
        check("stub attributes the list", d.listId == "t")
    }
    run {
        val set = buildSet("t" to "||cdn.third.example^\$redirect=noop.js\n")
        check(
            "first-party redirect falls back to allow",
            decide(
                set, "https://cdn.third.example/lib.js",
                pageHost = "cdn.third.example",
            ).verdict == AdBlockPolicy.Verdict.ALLOW,
        )
    }
    run {
        val set = buildSet(
            "t" to "||cdn.third.example^\$redirect-rule=blank-mp3\n",
        )
        check(
            "unservable redirect-rule still blocks",
            blocked(set, "https://cdn.third.example/lib.js"),
        )
    }
    run {
        val set = buildSet(
            "t" to "||cdn.third.example^\$redirect=noop.js\n" +
                "@@||cdn.third.example^\$redirect-rule\n",
        )
        check(
            "redirect exception keeps the block, drops the stub",
            decide(set, "https://cdn.third.example/lib.js").verdict ==
                AdBlockPolicy.Verdict.BLOCK,
        )
    }

    // -- Type estimation --------------------------------------
    run {
        check(
            "accept text/css means stylesheet",
            AdBlockPolicy.typeCandidates("text/css,*/*;q=0.1", "https://x.example/a") ==
                setOf(ResourceType.STYLESHEET),
        )
        check(
            "image accept means image",
            AdBlockPolicy.typeCandidates(
                "image/avif,image/webp,*/*;q=0.8", "https://x.example/a",
            ) == setOf(ResourceType.IMAGE),
        )
        check(
            "extension pins a script",
            AdBlockPolicy.typeCandidates("*/*", "https://x.example/app.js") ==
                setOf(ResourceType.SCRIPT),
        )
        check(
            "no information means every kind",
            AdBlockPolicy.typeCandidates(null, "https://x.example/thing") ==
                ResourceType.entries.toSet(),
        )
    }

    // -- Review round (2026-11-29) ----------------------------
    run {
        // Index tokens are whole tokens or nothing (SEN-4).
        check("edge run is not an index token",
            jp.kaleidpixel.pageloupe.CompiledPattern
                .compile("/adserver*", false)?.indexToken() == null)
        check("star-wrapped run is not an index token",
            jp.kaleidpixel.pageloupe.CompiledPattern
                .compile("*banner*", false)?.indexToken() == null)
        check("slash-bounded run is an index token",
            jp.kaleidpixel.pageloupe.CompiledPattern
                .compile("/banner/img", false)?.indexToken() == "banner")
        check("host-anchored run is an index token",
            jp.kaleidpixel.pageloupe.CompiledPattern
                .compile("||tracker.example^/collect*", false)
                ?.indexToken() == "tracker")
        // When a pattern IS evaluated, substring semantics
        // still hold mid-word: the index change must not
        // become a matcher change.
        check("unanchored pattern matches mid-word",
            jp.kaleidpixel.pageloupe.CompiledPattern
                .compile("adserver", false)
                ?.matches("https://x.example/adserver2/") == true)
    }
    run {
        // Trailing-dot hosts are the same host (SEN-14): the
        // normalization lives in hostOf, and the domain stage
        // sees the canonical form.
        val set = buildSet("t" to "||ads.example.com^\n")
        check("dotted host still blocked",
            blocked(set, "https://ads.example.com./banner.js"))
    }
    run {
        // With the page unknown (Service Worker path), a
        // $domain condition resolves toward not blocking on
        // BOTH sides (SEN-15): the block cannot confirm, the
        // exception counts as holding.
        val blockOnly = buildSet(
            "t" to "||tracker.example^\$domain=good.example\n",
        )
        check("domain block unconfirmed without a page",
            !blocked(blockOnly, "https://tracker.example/x.js", pageHost = null))
        val withException = buildSet(
            "t" to "||tracker.example^\n@@||tracker.example^\$domain=good.example\n",
        )
        check("domain exception holds without a page",
            !blocked(withException, "https://tracker.example/x.js", pageHost = null))
        check("domain exception still scoped with a page",
            blocked(withException, "https://tracker.example/x.js",
                pageHost = "other.example"))
    }

    // -- Review round 2 (2026-11-29) -------------------------
    run {
        // Exceptions are never starved by the block cap
        // (SEC-22): with the cap at zero, no block is
        // evaluated at all, and an exception still is.
        val set = buildSet(
            "t" to "/tracker.js\n@@/tracker.js\$script\n",
        )
        val req = AdBlockPolicy.BlockRequest(
            url = "https://cdn.example/tracker.js",
            pageHost = "news.example",
            method = "GET",
            typeCandidates = setOf(ResourceType.SCRIPT),
            userSiteOff = false,
        )
        check("cap zero: nothing blocks",
            AdBlockPolicy.decideCapped(set, psl, req, 0).verdict ==
                AdBlockPolicy.Verdict.ALLOW)
        val blockOnly = buildSet("t" to "/tracker.js\n")
        check("cap zero: the block alone also passes",
            AdBlockPolicy.decideCapped(blockOnly, psl, req, 0).verdict ==
                AdBlockPolicy.Verdict.ALLOW)
        check("uncapped: the block applies",
            AdBlockPolicy.decideCapped(blockOnly, psl, req, Int.MAX_VALUE)
                .verdict == AdBlockPolicy.Verdict.BLOCK)
    }
    run {
        // Hosts past the DNS length limit pass through whole
        // (SEC-21), even with a matching domain rule.
        val longHost = "a".repeat(250) + ".example"
        val set = buildSet("t" to "||$longHost^\n")
        check("over-long host passes through",
            !blocked(set, "https://$longHost/x.js"))
        val normal = buildSet("t" to "||ads.example^\n")
        check("normal host still blocked",
            blocked(normal, "https://ads.example/x.js"))
    }

    // -- Review round 3 (2026-11-29) -------------------------
    run {
        // URL tokens are distinct (PER-28).
        val tokens = AdBlockPolicy.urlTokens(
            "https://cdn.example/ads/ads/banner",
        )
        check("urlTokens dedupes repeats",
            tokens.count { it == "ads" } == 1)
    }
    run {
        // The gather ceiling fails open whole (PER-28 /
        // SEC-30): with more gathered candidates than the
        // ceiling, even a matching block is not applied.
        fun patternSet(unindexedCount: Int): FilterSet {
            val rules = ArrayList<PatternRule>()
            // The matching block comes FIRST: block evaluation
            // has its own cap (512), and this test is about
            // the GATHER ceiling, not that one.
            rules.add(
                PatternRule(
                    pattern = CompiledPattern.compile(
                        "/tracker.js", false,
                    )!!,
                    conditions = null, exception = false,
                    important = false, redirect = null,
                    listIndex = 0, order = 0, id = 0,
                ),
            )
            for (i in 1..unindexedCount) {
                rules.add(
                    PatternRule(
                        pattern = CompiledPattern.compile(
                            "*nomatch$i*", false,
                        )!!,
                        conditions = null, exception = false,
                        important = false, redirect = null,
                        listIndex = 0, order = i, id = i,
                    ),
                )
            }
            return FilterSet(
                domainBlockPlain = emptyMap(),
                domainAllowPlain = emptyMap(),
                domainConditional = emptyMap(),
                patterns = rules,
                patternIndex = emptyMap(),
                unindexedPatterns = rules,
                pageExceptions = emptySet(),
                pageExceptionsImportant = emptySet(),
                listIds = listOf("t"),
            )
        }
        val req = AdBlockPolicy.BlockRequest(
            url = "https://cdn.example/tracker.js",
            pageHost = "news.example",
            method = "GET",
            typeCandidates = setOf(ResourceType.SCRIPT),
            userSiteOff = false,
        )
        check("under the gather ceiling the block applies",
            AdBlockPolicy.decide(patternSet(2000), psl, req).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
        val tripsBefore = AdBlockPolicy.gatherCeilingTrips.get()
        check("over the gather ceiling the pattern stage is skipped",
            AdBlockPolicy.decide(patternSet(4200), psl, req).verdict ==
                AdBlockPolicy.Verdict.ALLOW)
        check("the trip is counted",
            AdBlockPolicy.gatherCeilingTrips.get() == tripsBefore + 1)
        // A domain-stage block survives the trip (SEC-33):
        // the ceiling skips the pattern stage only, like an
        // over-long URL.
        val domainSet = FilterSet(
            domainBlockPlain = mapOf(
                "tracker.example" to FilterSet.packDomain(false, 0),
            ),
            domainAllowPlain = emptyMap(),
            domainConditional = emptyMap(),
            patterns = patternSet(4200).patterns,
            patternIndex = emptyMap(),
            unindexedPatterns = patternSet(4200).unindexedPatterns,
            pageExceptions = emptySet(),
            pageExceptionsImportant = emptySet(),
            listIds = listOf("t"),
        )
        val domainReq = AdBlockPolicy.BlockRequest(
            url = "https://tracker.example/tracker.js",
            pageHost = "news.example",
            method = "GET",
            typeCandidates = setOf(ResourceType.SCRIPT),
            userSiteOff = false,
        )
        check("a domain block stands over the ceiling",
            AdBlockPolicy.decide(domainSet, psl, domainReq).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
    }

    run {
        // An exception kept only by its $domain narrowing
        // (SEC-35) must not hold where no page is known:
        // on the Service Worker path it would otherwise
        // disarm every block, like a $document exception.
        val text = "@@*\$domain=foo.example\n" +
            "||tracker.example^\n"
        val set = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "t", FilterListParser(psl).parse(text),
                ),
            ), psl,
        ).set
        fun req(page: String?) = AdBlockPolicy.BlockRequest(
            url = "https://tracker.example/x.js",
            pageHost = page,
            method = "GET",
            typeCandidates = setOf(ResourceType.SCRIPT),
            userSiteOff = false,
        )
        check("the domain-only exception holds on its page",
            AdBlockPolicy.decide(set, psl, req("foo.example")).verdict ==
                AdBlockPolicy.Verdict.ALLOW)
        check("and not on other pages",
            AdBlockPolicy.decide(set, psl, req("news.example")).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
        check("and not where the page is unknown",
            AdBlockPolicy.decide(set, psl, req(null)).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
        // The mark survives the compiled form (format v3).
        val restored = FilterSetCodec.read(FilterSetCodec.write(set))
        check("the mark survives the compiled form",
            restored != null &&
                AdBlockPolicy.decide(restored, psl, req(null)).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
    }

    run {
        // The mark uses the same definition of "anchored"
        // as the keep decision (SEC-36): an anchor over a
        // public suffix does not anchor, so a suffix-anchored
        // exception kept by $domain alone is marked too.
        val text = "@@||com^*\$important,domain=foo.example\n" +
            "||tracker.com^\n"
        val set = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "t", FilterListParser(psl).parse(text),
                ),
            ), psl,
        ).set
        fun req(page: String?) = AdBlockPolicy.BlockRequest(
            url = "https://tracker.com/x.js",
            pageHost = page,
            method = "GET",
            typeCandidates = setOf(ResourceType.SCRIPT),
            userSiteOff = false,
        )
        check("the suffix-anchored exception holds on its page",
            AdBlockPolicy.decide(set, psl, req("foo.example")).verdict ==
                AdBlockPolicy.Verdict.ALLOW)
        check("but not where the page is unknown",
            AdBlockPolicy.decide(set, psl, req(null)).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
        val restored = FilterSetCodec.read(FilterSetCodec.write(set))
        check("and the mark survives the compiled form",
            restored != null &&
                AdBlockPolicy.decide(restored, psl, req(null)).verdict ==
                AdBlockPolicy.Verdict.BLOCK)
    }

    if (failures > 0) {
        println("AdBlockPolicyTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockPolicyTest: all $checks checks passed")
}
