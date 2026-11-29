package tests

import jp.kaleidpixel.pageloupe.AdBlockPolicy
import jp.kaleidpixel.pageloupe.FilterListParser
import jp.kaleidpixel.pageloupe.FilterSetCodec
import jp.kaleidpixel.pageloupe.FilterSetCompiler
import jp.kaleidpixel.pageloupe.PublicSuffixList
import jp.kaleidpixel.pageloupe.ResourceType
import java.io.File

// JVM tests for the merge step (adblock-spec.md sections
// 3.4 and 4.2): $badfilter across lists, the sentinel gate,
// the index caps, the sudden-change update guard, and the
// compiled form's round trip through FilterSetCodec.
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

private fun input(id: String, text: String): FilterSetCompiler.ListInput =
    FilterSetCompiler.ListInput(id, FilterListParser(psl).parse(text))

private fun verdict(
    set: jp.kaleidpixel.pageloupe.FilterSet,
    url: String,
    pageHost: String? = "news.example",
): AdBlockPolicy.Verdict = AdBlockPolicy.decide(
    set, psl,
    AdBlockPolicy.BlockRequest(
        url, pageHost, "GET",
        AdBlockPolicy.typeCandidates(null, url), false,
    ),
).verdict

fun main() {
    // -- $badfilter ------------------------------------------------
    run {
        val result = FilterSetCompiler.compile(
            listOf(
                input("a", "||ads.example.com^\n"),
                input("b", "||ads.example.com^\$badfilter\n"),
            ),
            psl,
        )
        check(
            "badfilter from another list removes the rule",
            verdict(result.set, "https://ads.example.com/x.js") ==
                AdBlockPolicy.Verdict.ALLOW,
        )
        check(
            "badfilter removal counted",
            result.removedByBadfilter == 1,
        )
        check(
            "both lists accepted",
            result.acceptedListIds == listOf("a", "b"),
        )
    }

    // -- Sentinel gate ----------------------------------------------
    run {
        val result = FilterSetCompiler.compile(
            listOf(input("bad", "||example.com^\n")),
            psl,
        )
        check(
            "a list blocking example.com is rejected whole",
            result.rejected["bad"] ==
                FilterSetCompiler.RejectReason.SENTINEL,
        )
        check(
            "rejected list contributes nothing",
            result.set.ruleCount == 0,
        )
    }
    run {
        val result = FilterSetCompiler.compile(
            listOf(
                input("bad", "||example.org^\n"),
                input("good", "||ads.example.com^\n"),
            ),
            psl,
        )
        check(
            "sentinel rejection is per list",
            result.acceptedListIds == listOf("good") &&
                verdict(result.set, "https://ads.example.com/x.js") ==
                AdBlockPolicy.Verdict.BLOCK,
        )
    }

    // -- Index caps ---------------------------------------------------
    run {
        // Host-anchored patterns whose only literal runs are
        // shorter than a token land in the unindexed bucket.
        // Hosts use two-letter labels so no run reaches the
        // minimum token length (a digit suffix would: "a100"
        // is already a token).
        val letters = ('a'..'z').toList()
        val text = buildString {
            var n = 0
            for (c1 in letters) {
                for (c2 in letters) {
                    if (n >= FilterSetCompiler.MAX_UNINDEXED + 100) break
                    append("||").append(c1).append(c2).append(".z^/x\n")
                    n++
                }
            }
        }
        val result = FilterSetCompiler.compile(listOf(input("t", text)), psl)
        check(
            "unindexed bucket is capped",
            result.set.unindexedPatterns.size ==
                FilterSetCompiler.MAX_UNINDEXED,
        )
        check(
            "cap drops are counted",
            result.droppedByCap == 100,
        )
    }
    run {
        // One token shared by more rules than the per-token
        // cap: only the first MAX_PER_TOKEN stay reachable.
        val text = buildString {
            for (i in 1..(FilterSetCompiler.MAX_PER_TOKEN + 50)) {
                append("*/sharedtoken/").append(i).append("*\n")
            }
        }
        val result = FilterSetCompiler.compile(listOf(input("t", text)), psl)
        val bucket = result.set.patternIndex["sharedtoken"]
        check(
            "per-token bucket is capped",
            bucket != null &&
                bucket.size == FilterSetCompiler.MAX_PER_TOKEN,
        )
        check(
            "per-token drops are counted",
            result.droppedByCap == 50,
        )
    }

    // -- Update guard -------------------------------------------------
    run {
        val prev = (1..100).map { "rule-$it" }.toSet()
        check(
            "first fetch always accepted",
            FilterSetCompiler.updateAcceptable(null, prev),
        )
        check(
            "ordinary churn accepted",
            FilterSetCompiler.updateAcceptable(
                prev, (5..105).map { "rule-$it" }.toSet(),
            ),
        )
        check(
            "halved list rejected",
            !FilterSetCompiler.updateAcceptable(
                prev, (1..40).map { "rule-$it" }.toSet(),
            ),
        )
        check(
            "doubled list rejected",
            !FilterSetCompiler.updateAcceptable(
                prev, (1..250).map { "rule-$it" }.toSet(),
            ),
        )
        check(
            "overlap collapse rejected",
            !FilterSetCompiler.updateAcceptable(
                prev, (1000..1099).map { "rule-$it" }.toSet(),
            ),
        )
        check(
            "empty update rejected",
            !FilterSetCompiler.updateAcceptable(prev, emptySet()),
        )
    }

    // -- Codec round trip ----------------------------------------------
    run {
        val text = "||ads.example.com^\n" +
            "||tracker.example^\$third-party\n" +
            "||cdn.example.com^\$redirect=noop.js\n" +
            "@@||good.example.com^\n" +
            "@@||news.example^\$document\n" +
            "/ads/banner/*\$image\n" +
            "||img.example^\$image\n"
        val compiled = FilterSetCompiler.compile(
            listOf(input("t", text)), psl,
        )
        val restored = FilterSetCodec.read(FilterSetCodec.write(compiled.set))
        check("codec round trip parses", restored != null)
        if (restored != null) {
            val probes = listOf(
                "https://ads.example.com/x.js",
                "https://tracker.example/x.js",
                "https://cdn.example.com/lib.js",
                "https://good.example.com/x.js",
                "https://site.example/ads/banner/1.gif",
                "https://img.example/pic.png",
                "https://plain.example/nothing.js",
            )
            check(
                "round trip preserves decisions",
                probes.all { url ->
                    verdict(compiled.set, url) == verdict(restored, url)
                },
            )
            check(
                "round trip preserves the stub decision",
                verdict(
                    restored, "https://cdn.example.com/lib.js",
                    pageHost = "blog.example",
                ) == AdBlockPolicy.Verdict.STUB,
            )
            check(
                "round trip preserves rule count",
                restored.ruleCount == compiled.set.ruleCount,
            )
            check(
                "round trip preserves list ids",
                restored.listIds == listOf("t"),
            )
        }
        check(
            "garbage bytes are rejected",
            FilterSetCodec.read(byteArrayOf(1, 2, 3)) == null,
        )
        check(
            "truncated form is rejected",
            FilterSetCodec.read(
                FilterSetCodec.write(compiled.set).copyOf(10),
            ) == null,
        )
    }

    // -- Attribution order ----------------------------------------------
    run {
        val result = FilterSetCompiler.compile(
            listOf(
                input("first", "||ads.example.com^\n"),
                input("second", "||ads.example.com^\n"),
            ),
            psl,
        )
        val d = AdBlockPolicy.decide(
            result.set, psl,
            AdBlockPolicy.BlockRequest(
                "https://ads.example.com/x.js", "news.example", "GET",
                setOf(ResourceType.SCRIPT), false,
            ),
        )
        check(
            "earlier list wins attribution",
            d.listId == "first",
        )
    }

    // -- Review round (2026-11-29) ----------------------------
    run {
        // The production guard path (counts, not key sets):
        // first fetch always acceptable, halving / doubling /
        // overlap collapse rejected (SEN-18).
        check("counts guard: first fetch accepted",
            FilterSetCompiler.updateAcceptableCounts(null, 500, 0))
        check("counts guard: steady update accepted",
            FilterSetCompiler.updateAcceptableCounts(100, 150, 80))
        check("counts guard: halving rejected",
            !FilterSetCompiler.updateAcceptableCounts(100, 40, 40))
        check("counts guard: doubling rejected",
            !FilterSetCompiler.updateAcceptableCounts(100, 201, 201))
        check("counts guard: overlap collapse rejected",
            !FilterSetCompiler.updateAcceptableCounts(100, 150, 60))
        check("counts guard: empty rejected",
            !FilterSetCompiler.updateAcceptableCounts(100, 0, 0))
        // A zero-rule baseline (a shell list stored before
        // it could resolve) must not pin the list at zero:
        // every real update reads as an infinite surge
        // against an empty hash set (round 1, PER-1).
        check("counts guard: zero baseline accepts a real update",
            FilterSetCompiler.updateAcceptableCounts(0, 500, 0))
        check("counts guard: zero baseline accepts zero",
            FilterSetCompiler.updateAcceptableCounts(0, 0, 0))
    }
    run {
        // An overflowed parse is rejected whole as CAP.
        val overflowed = FilterListParser.Result(
            emptyList(), emptySet(), emptySet(), emptySet(), emptySet(),
            FilterListParser.Stats(), null, null, overflowed = true,
        )
        val result = FilterSetCompiler.compile(
            listOf(FilterSetCompiler.ListInput("big", overflowed)), psl,
        )
        check("overflowed list rejected as CAP",
            result.rejected["big"] == FilterSetCompiler.RejectReason.CAP &&
                result.acceptedListIds.isEmpty())
    }

    // -- Review round 2 (2026-11-29) -------------------------
    run {
        // The sentinel gate evaluates EVERY pattern in the
        // list (PER-15): a sentinel-blocking pattern placed
        // after 600 harmless ones still rejects the list.
        val text = buildString {
            for (i in 1..600) append("/filler$i/ad\n")
            append("*/assets/site.css*\n")
        }
        val result = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "big", FilterListParser(psl).parse(text),
                ),
            ), psl,
        )
        check("sentinel gate sees past the candidate cap",
            result.rejected["big"] ==
                FilterSetCompiler.RejectReason.SENTINEL)
    }
    run {
        // A $badfilter body in one list cancels a page
        // exception from another (SEC-24).
        val result = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "a",
                    FilterListParser(psl).parse(
                        "@@||x.example^\$document\n",
                    ),
                ),
                FilterSetCompiler.ListInput(
                    "b",
                    FilterListParser(psl).parse(
                        "@@||x.example^\$document,badfilter\n",
                    ),
                ),
            ), psl,
        )
        check("cross-list badfilter cancels a page exception",
            "x.example" !in result.set.pageExceptions)
    }

    // -- Review round 3 (2026-11-29) -------------------------
    run {
        // A rejected list's $badfilter must not reach into
        // the merged set (SEC-29): the badfilter pool comes
        // from accepted lists only.
        val text = buildString {
            append("*/assets/site.css*\n")
            append("/ads.js\$badfilter\n")
        }
        val result = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "a", FilterListParser(psl).parse("/ads.js\n"),
                ),
                FilterSetCompiler.ListInput(
                    "b", FilterListParser(psl).parse(text),
                ),
            ), psl,
        )
        check("sentinel-rejected list is rejected",
            result.rejected["b"] ==
                FilterSetCompiler.RejectReason.SENTINEL)
        check("its badfilter does not cancel a survivor's rule",
            result.set.patterns.any { !it.exception })
    }
    run {
        // More conditional rules on one suffix than the
        // compiled form can hold reject the LIST, not the
        // whole update (SEC-27).
        val text = buildString {
            repeat(1025) { append("||x.example^\$third-party\n") }
        }
        val result = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "fat", FilterListParser(psl).parse(text),
                ),
            ), psl,
        )
        check("per-suffix conditional excess is a CAP rejection",
            result.rejected["fat"] ==
                FilterSetCompiler.RejectReason.CAP)
    }

    run {
        // The per-suffix conditional bound accumulates
        // across lists (SEC-31): two lists under it alone
        // exceed it together, and the second is rejected.
        val text = buildString {
            repeat(600) { append("||x.example^\$third-party\n") }
        }
        val result = FilterSetCompiler.compile(
            listOf(
                FilterSetCompiler.ListInput(
                    "a", FilterListParser(psl).parse(text),
                ),
                FilterSetCompiler.ListInput(
                    "b", FilterListParser(psl).parse(text),
                ),
            ), psl,
        )
        check("the first list fits the merged bound",
            "a" in result.acceptedListIds)
        check("the list that overflows the merged bound is out",
            result.rejected["b"] ==
                FilterSetCompiler.RejectReason.CAP)
    }

    if (failures > 0) {
        println("FilterSetCompilerTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("FilterSetCompilerTest: all $checks checks passed")
}
