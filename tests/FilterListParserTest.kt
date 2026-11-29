package tests

import jp.kaleidpixel.pageloupe.FilterListParser
import jp.kaleidpixel.pageloupe.Party
import jp.kaleidpixel.pageloupe.PublicSuffixList
import jp.kaleidpixel.pageloupe.RedirectMode
import jp.kaleidpixel.pageloupe.ResourceType
import jp.kaleidpixel.pageloupe.StubKind
import java.io.File

// JVM tests for the filter-list parser (adblock-spec.md
// sections 2.3 and 3.4): the take-in range, the drop
// categories and their counts, option handling, !#if
// sections, hosts-file forms, and the stage-2 cosmetic
// breakdown statistics. Test lists are hand-written here;
// real list text is never copied into the tests (spec
// section 3.4).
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

private fun parse(text: String): FilterListParser.Result =
    FilterListParser(psl).parse(text)

fun main() {
    // -- Domain rules ----------------------------------------
    run {
        val r = parse("||ads.example.com^\n")
        check("domain rule taken", r.rules.size == 1)
        check(
            "domain rule host",
            r.rules.single().domainHost == "ads.example.com",
        )
        check("domain rule is exact", r.stats.takenExact == 1)
        check("domain rule no pattern", r.rules.single().pattern == null)
    }
    run {
        val r = parse("@@||good.example.com^\n")
        check("exception rule", r.rules.single().exception)
    }
    run {
        val r = parse("||ads.example.com^\$third-party\n")
        val rule = r.rules.single()
        check("third-party is approximate", r.stats.takenApproximate == 1)
        check(
            "third-party condition",
            rule.conditions?.party == Party.THIRD,
        )
    }
    run {
        val r = parse("||ads.example.com^$~third-party\n")
        check(
            "first-party condition",
            r.rules.single().conditions?.party == Party.FIRST,
        )
    }
    run {
        val r = parse("||ads.example.com^\$third-party,~third-party\n")
        check(
            "contradictory party options drop the line",
            r.rules.isEmpty() && r.stats.droppedInvalid == 1,
        )
    }
    run {
        val r = parse("||co.jp^\n")
        check(
            "rule pointing at a public suffix is dropped",
            r.rules.isEmpty() && r.stats.droppedPublicSuffix == 1,
        )
    }
    run {
        val r = parse("||bad_host!.example^\n")
        check(
            "invalid host is dropped",
            r.rules.isEmpty() && r.stats.droppedInvalid == 1,
        )
    }

    // -- Hosts-file forms -------------------------------------
    run {
        val r = parse("0.0.0.0 tracker.example.com\n")
        check(
            "hosts entry taken as domain rule",
            r.rules.singleOrNull()?.domainHost == "tracker.example.com",
        )
    }
    run {
        val r = parse("tracker.example.org # a comment\n")
        check(
            "bare hosts entry with comment",
            r.rules.singleOrNull()?.domainHost == "tracker.example.org",
        )
    }

    // -- Options that drop the line ---------------------------
    run {
        val r = parse("||ads.example.com^\$frobnicate\n")
        check(
            "unknown option drops the line",
            r.rules.isEmpty() && r.stats.droppedUnknownOption == 1,
        )
    }
    run {
        val r = parse("||ads.example.com^\$csp=default-src 'none'\n")
        check(
            "csp option drops the line",
            r.rules.isEmpty() && r.stats.droppedOptionClass == 1,
        )
    }
    run {
        val r = parse("||ads.example.com^\$removeparam=utm\n")
        check(
            "removeparam drops the line",
            r.rules.isEmpty() && r.stats.droppedOptionClass == 1,
        )
    }
    run {
        val r = parse("||ads.example.com^\$domain=example.*\n")
        check(
            "wildcard domain option drops the line",
            r.rules.isEmpty() && r.stats.droppedInvalid == 1,
        )
    }
    run {
        val r = parse("/banner[0-9]+/\n")
        check(
            "regex rule dropped",
            r.rules.isEmpty() && r.stats.droppedRegex == 1,
        )
    }

    // -- Conditions -------------------------------------------
    run {
        val r = parse("||ads.example.com^\$domain=good.example|~sub.good.example\n")
        val c = r.rules.single().conditions
        check(
            "domain include",
            c?.domainInclude == setOf("good.example"),
        )
        check(
            "domain exclude",
            c?.domainExclude == setOf("sub.good.example"),
        )
    }
    run {
        val r = parse("||ads.example.com^\$method=get|~post\n")
        val c = r.rules.single().conditions
        check("method include", c?.methodInclude == setOf("GET"))
        check("method exclude", c?.methodExclude == setOf("POST"))
    }
    run {
        val r = parse("||ads.example.com^\$image,~script\n")
        val c = r.rules.single().conditions
        check(
            "type include",
            c?.typeInclude == setOf(ResourceType.IMAGE),
        )
        check(
            "type exclude",
            c?.typeExclude == setOf(ResourceType.SCRIPT),
        )
    }
    run {
        val r = parse("||ads.example.com^\$xhr\n")
        check(
            "xhr alias maps to xmlhttprequest",
            r.rules.single().conditions?.typeInclude ==
                setOf(ResourceType.XHR),
        )
    }
    run {
        val r = parse("||ads.example.com^\$important\n")
        check("important flag", r.rules.single().important)
    }

    // -- Redirects --------------------------------------------
    run {
        val r = parse("||cdn.example.com^\$redirect=noop.js\n")
        val redirect = r.rules.single().redirect
        check("redirect stub kind", redirect?.stub == StubKind.JS)
        check(
            "redirect mode",
            redirect?.mode == RedirectMode.REDIRECT,
        )
    }
    run {
        val r = parse("||cdn.example.com^\$redirect-rule=blank-mp3\n")
        val redirect = r.rules.single().redirect
        check(
            "uncatalogued redirect name has no stub",
            redirect != null && redirect.stub == null,
        )
        check(
            "redirect-rule mode",
            redirect?.mode == RedirectMode.REDIRECT_RULE,
        )
    }
    run {
        val r = parse("||cdn.example.com^\$rewrite=abp-resource:blank-css\n")
        check(
            "rewrite abp-resource becomes a redirect",
            r.rules.single().redirect?.stub == StubKind.CSS,
        )
    }
    run {
        val r = parse("||cdn.example.com^\$rewrite=strip-something\n")
        check(
            "non-resource rewrite drops the line",
            r.rules.isEmpty() && r.stats.droppedOptionClass == 1,
        )
    }

    // -- Page exceptions --------------------------------------
    run {
        val r = parse("@@||example.com^\$document\n")
        check(
            "document exception recorded by host",
            r.pageExceptions == setOf("example.com"),
        )
        check("document exception is not a rule", r.rules.isEmpty())
        check("document exception counted", r.stats.pageExceptions == 1)
    }
    run {
        val r = parse("@@||example.com^\$document,important\n")
        check(
            "important document exception separated",
            r.pageExceptionsImportant == setOf("example.com") &&
                r.pageExceptions.isEmpty(),
        )
    }
    run {
        val r = parse("||example.com^\$document\n")
        check(
            "blocking document option drops the line",
            r.rules.isEmpty() && r.stats.droppedOptionClass == 1,
        )
    }
    run {
        val r = parse("@@||example.com^\$elemhide\n")
        check(
            "elemhide exception never becomes a network rule",
            r.rules.isEmpty() && r.pageExceptions.isEmpty() &&
                r.stats.droppedCosmetic == 1,
        )
    }

    // -- \$badfilter -------------------------------------------
    run {
        val r = parse("||ads.example.com^\n||ads.example.com^\$badfilter\n")
        check("rule kept by the parser", r.rules.size == 1)
        check(
            "badfilter body recorded",
            r.badfilterKeys == setOf("||ads.example.com^"),
        )
        check("badfilter counted", r.stats.badfilters == 1)
    }

    // -- Cosmetic breakdown -----------------------------------
    run {
        val r = parse("example.com##.ad-banner\n")
        check("cosmetic dropped", r.stats.droppedCosmetic == 1)
        check(
            "cosmetic site-specific",
            r.stats.cosmeticSiteSpecific == 1,
        )
        check("cosmetic host counted", r.stats.cosmeticHosts == 1)
    }
    run {
        val r = parse("##.generic-ad\n")
        check("cosmetic generic", r.stats.cosmeticGeneric == 1)
    }
    run {
        val r = parse("example.com##div:has(> .ad)\n")
        check("cosmetic has counted", r.stats.cosmeticHas == 1)
    }
    run {
        val r = parse("example.com##+js(set-constant, ads, false)\n")
        check("scriptlet line counted", r.stats.droppedScriptlet == 1)
        check(
            "scriptlet line is not cosmetic",
            r.stats.droppedCosmetic == 0,
        )
    }
    run {
        val r = parse("example.com#%#//scriptlet('abort-on-property-read', 'ads')\n")
        check("adguard scriptlet counted", r.stats.droppedScriptlet == 1)
    }

    // -- Pattern rules ----------------------------------------
    run {
        val r = parse("/ads/banner/*\n")
        val rule = r.rules.single()
        check("pattern rule taken", rule.pattern != null)
        check("pattern rule has no domain host", rule.domainHost == null)
    }
    run {
        val r = parse("ad*\n")
        check(
            "tokenless unanchored pattern is too broad",
            r.rules.isEmpty() && r.stats.droppedTooBroad == 1,
        )
    }
    run {
        val r = parse("||example.com/ads/*\n")
        check(
            "host-anchored pattern with path is a pattern rule",
            r.rules.single().pattern != null,
        )
    }
    run {
        val long = "/" + "a".repeat(600) + "/"
        val r = parse(long + "\n")
        check(
            "over-long pattern dropped",
            r.rules.isEmpty() &&
                (r.stats.droppedPatternTooLong == 1 ||
                    r.stats.droppedRegex == 1),
        )
    }
    run {
        val r = parse("*/AdBanner/*\$match-case\n")
        check(
            "match-case preserved",
            r.rules.single().pattern?.matchCase == true,
        )
    }

    // -- Directives and metadata ------------------------------
    run {
        val text = "!#if env_mobile\n||m.example.com^\n!#endif\n"
        val r = parse(text)
        check("if env_mobile section kept", r.rules.size == 1)
    }
    run {
        val text = "!#if ext_ublock\n||u.example.com^\n!#endif\n"
        val r = parse(text)
        check(
            "if ext_ublock section dropped",
            r.rules.isEmpty() && r.stats.droppedConditional == 1,
        )
    }
    run {
        val text = "!#if some_unknown_token\n||u.example.com^\n!#endif\n"
        val r = parse(text)
        check(
            "unknown condition drops the section",
            r.rules.isEmpty() && r.stats.droppedConditional == 1,
        )
    }
    run {
        val text = "!#include other-list.txt\n"
        val r = parse(text)
        check("include not followed", r.stats.droppedInclude == 1)
    }
    run {
        // A condition past the length cap is uninterpretable
        // (and can no longer exhaust the evaluator's stack
        // with nested negations; round 1, SEC-3).
        val text = "!#if " + "!".repeat(300) +
            "env_mobile\n||m.example.com^\n!#endif\n"
        val r = parse(text)
        check(
            "overlong condition drops the section",
            r.rules.isEmpty() && r.stats.droppedConditional == 1,
        )
    }
    run {
        val r = parse("! Title: My List\n! Expires: 4 days\n")
        check("title parsed", r.title == "My List")
        check("expires in days", r.expiresDays == 4)
    }
    run {
        val r = parse("! Expires: 12 hours\n")
        check("expires hours round up to a day", r.expiresDays == 1)
    }
    run {
        val r = parse("! Expires: 30 days\n")
        check("expires clamped to a week", r.expiresDays == 7)
    }

    // -- Review round (2026-11-29): hostile and edge inputs --
    run {
        // $~1p is the negation of first-party: it must mean
        // THIRD, not be read as 1p (SEN-15).
        val r = parse("||ads.example.com^\$~1p\n")
        check(
            "negated 1p means third-party",
            r.rules.single().conditions?.party == Party.THIRD,
        )
    }
    run {
        // A '~' where negation has no meaning drops the line
        // instead of inverting it (SEC-10).
        val r1 = parse("@@||x.example^\$~document\n")
        check("negated document dropped", r1.rules.isEmpty() &&
            r1.pageExceptions.isEmpty() && r1.stats.droppedInvalid >= 1)
        val r2 = parse("||ads.example.com^\$~important\n")
        check("negated important dropped", r2.rules.isEmpty())
        val r3 = parse("||ads.example.com^\$~match-case\n")
        check("negated match-case dropped", r3.rules.isEmpty())
    }
    run {
        // Unbounded option values drop their line (SEN-2).
        val r1 = parse("||ads.example.com^\$redirect=" + "x".repeat(3000) + "\n")
        check("overlong redirect value dropped", r1.rules.isEmpty())
        val many = (1..300).joinToString("|") { "h$it.example" }
        val r2 = parse("||ads.example.com^\$domain=" + many + "\n")
        check("too many domain entries dropped", r2.rules.isEmpty())
    }
    run {
        // Only an actual Expires header sets the interval
        // (SEN-15).
        val r1 = parse("! this list is refreshed every 3 days, really\n")
        check("a prose comment sets no interval", r1.expiresDays == null)
        val r2 = parse("! Expires: 3 days\n")
        check("the Expires header sets the interval", r2.expiresDays == 3)
    }
    run {
        // An overlong line is dropped singly; the rest of the
        // list parses (SEN-3).
        val r = parse("x".repeat(17_000) + "\n||ads.example.com^\n")
        check("overlong line dropped, list continues",
            r.rules.size == 1 && r.stats.droppedInvalid >= 1)
        // A line of nothing but '$' signs completes (the
        // option splitter is attempt-capped).
        val flood = parse("\$".repeat(5_000) + "\n")
        check("dollar flood line yields no rules", flood.rules.isEmpty())
    }
    run {
        // Index tokens must be whole tokens in every match
        // (SEN-4), but a rule that cannot be indexed soundly
        // is not "too broad" when it is still specific
        // (SEN-21): it is kept for the capped unindexed
        // bucket. Only lines with nothing but common URL
        // furniture are dropped as too broad (SEC-23).
        val r1 = parse("/adserver*\n")
        check("edge-run pattern kept unindexed", r1.rules.size == 1)
        val r2 = parse("*banner*\n")
        check("star-wrapped pattern kept unindexed", r2.rules.size == 1)
        val r3 = parse("/banner/img\n")
        check("slash-bounded pattern taken", r3.rules.size == 1)
        val r4 = parse("|https://\n")
        check("furniture-only line dropped as too broad",
            r4.rules.isEmpty() && r4.stats.droppedTooBroad >= 1)
        val r5 = parse("@@|https://\$important\n")
        check("furniture-only exception dropped as too broad",
            r5.rules.isEmpty() && r5.stats.droppedTooBroad >= 1)
    }
    run {
        // $badfilter is read before $document (SEC-24): a
        // body cancelling a page exception must not itself
        // become one, and a scoped $document exception is
        // dropped whole rather than widened.
        val r1 = parse("@@||x.example^\$document,badfilter\n")
        check("badfilter body is not a page exception",
            r1.pageExceptions.isEmpty() &&
                r1.stats.badfilters == 1)
        val r2 = parse("@@||y.example^\$document,domain=foo.example\n")
        check("scoped document exception dropped whole",
            r2.pageExceptions.isEmpty())
        val r3 = parse(
            "@@||z.example^\$document\n" +
                "@@||z.example^\$document,badfilter\n",
        )
        check("badfilter cancels a page exception in its list",
            r3.pageExceptions.isEmpty())
    }
    run {
        // Past the per-list rule cap the parse reports
        // overflow instead of silently truncating (PER-2).
        val text = buildString {
            for (i in 1..300_001) append("||host$i.example.com^\n")
        }
        val r = parse(text)
        check("rule cap marks the list overflowed", r.overflowed)
        check("overflow keeps the capped prefix", r.rules.size == 300_000)
    }

    run {
        // "Narrowed" is strict (SEC-28): an anchor over an
        // empty host and party-only conditions do not save a
        // content-free exception; a $domain inclusion does.
        val r1 = parse("@@||*\$important\n")
        check("empty-host anchored exception dropped",
            r1.rules.isEmpty() && r1.stats.droppedTooBroad >= 1)
        val r2 = parse("@@*\$third-party\n")
        check("party-only exception dropped",
            r2.rules.isEmpty() && r2.stats.droppedTooBroad >= 1)
        val r3 = parse("@@*\$domain=foo.example\n")
        check("domain-scoped exception kept", r3.rules.size == 1)
    }

    run {
        // Anchors over a bare public suffix and $domain
        // values that are only public suffixes do not
        // narrow either (SEC-32): || matching starts at any
        // label boundary, so ||com^... reaches every .com
        // host.
        val r1 = parse("@@||com^/x\$important\n")
        check("public-suffix anchored exception dropped",
            r1.rules.isEmpty() && r1.stats.droppedTooBroad >= 1)
        val r2 = parse("@@||ab.z^/x\$important\n")
        check("complete-host anchored exception kept",
            r2.rules.size == 1)
        val r3 = parse("@@*\$domain=com\n")
        check("public-suffix-only domain exception dropped",
            r3.rules.isEmpty() && r3.stats.droppedTooBroad >= 1)
    }

    run {
        // Host anchors must name a COMPLETE host (SEC-34 /
        // SEN-45): a trailing dot leaves an empty label,
        // and an unterminated fragment is a prefix, not a
        // host. Neither narrows.
        for (line in listOf(
            "@@||www.\$important\n",
            "@@||com.\$important\n",
            "@@||www.c\$important\n",
            "@@||ad\$important\n",
            "@@||a*/x\$important\n",
        )) {
            val r = parse(line)
            check("fragment anchor dropped: ${line.trim()}",
                r.rules.isEmpty() && r.stats.droppedTooBroad >= 1)
        }
        // A malformed host counts as suffix-side directly.
        check("a trailing-dot host is suffix-side",
            psl.isPublicSuffix("www."))
    }

    if (failures > 0) {
        println("FilterListParserTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("FilterListParserTest: all $checks checks passed")
}
