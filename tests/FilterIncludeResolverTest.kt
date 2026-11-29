package tests

import jp.kaleidpixel.pageloupe.FilterIncludeResolver

// JVM tests for !#include resolution (adblock-spec.md
// section 3.4): recursion, cycles, section gating, host
// confinement and the total byte budget. Fetching is a
// fake map; a missing URL throws, like a failed fetch.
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

private fun expectThrow(name: String, block: () -> Unit) {
    checks++
    try {
        block()
        failures++
        println("FAIL: $name (no exception)")
    } catch (e: FilterIncludeResolver.IncludeException) {
        // expected
    } catch (e: Exception) {
        failures++
        println("FAIL: $name (wrong exception: ${e.javaClass.simpleName})")
    }
}

private class FakeWeb(vararg pages: Pair<String, String>) {
    val files = mapOf(*pages)
    val calls = ArrayList<String>()
    val fetch: (String) -> String = { url ->
        calls.add(url)
        files[url] ?: throw RuntimeException("404")
    }
}

private const val ROOT = "https://lists.example.com/dir/root.txt"

fun main() {
    // -- Plain and nested resolution --------------------------------
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/sub.txt" to "||sub.example^\n",
            "https://lists.example.com/dir/deep/deeper.txt" to "||deep.example^",
        )
        val root = "! Title: t\n||a.example^\n!#include sub.txt\n||b.example^"
        val merged = FilterIncludeResolver.resolve(ROOT, root, web.fetch)
        check(
            "include is inlined at its position",
            merged.indexOf("||a.example^") <
                merged.indexOf("||sub.example^") &&
                merged.indexOf("||sub.example^") <
                merged.indexOf("||b.example^"),
        )
        check(
            "no include directive survives an active expansion",
            !merged.contains("!#include sub.txt"),
        )
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/mid.txt" to
                "!#include deep/deeper.txt",
            "https://lists.example.com/dir/deep/deeper.txt" to
                "||deep.example^",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include mid.txt", web.fetch,
        )
        check(
            "nested include resolves against the including file",
            merged.trim() == "||deep.example^",
        )
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/other/abs.txt" to "||abs.example^",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT,
            "!#include https://lists.example.com/other/abs.txt",
            web.fetch,
        )
        check(
            "absolute same-host include is followed",
            merged.trim() == "||abs.example^",
        )
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/up.txt" to "||up.example^",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include ../up.txt", web.fetch,
        )
        check(
            "dot-dot within the host is followed",
            merged.trim() == "||up.example^",
        )
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/some%20file.txt" to "||sp.example^",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include some%20file.txt", web.fetch,
        )
        check(
            "percent-encoded reference is fetched as written",
            merged.trim() == "||sp.example^" &&
                web.calls == listOf(
                    "https://lists.example.com/dir/some%20file.txt",
                ),
        )
    }

    // -- Cycles and repeats terminate --------------------------------
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/b.txt" to
                "||b.example^\n!#include root.txt",
            ROOT to "unreachable",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include b.txt", web.fetch,
        )
        check(
            "cycle back to the root expands the root only once",
            merged.contains("||b.example^") &&
                !merged.contains("unreachable") &&
                web.calls == listOf("https://lists.example.com/dir/b.txt"),
        )
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/d.txt" to "||d.example^",
            "https://lists.example.com/dir/b.txt" to "!#include d.txt",
            "https://lists.example.com/dir/c.txt" to "!#include d.txt",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include b.txt\n!#include c.txt", web.fetch,
        )
        check(
            "diamond reference expands the shared file once",
            merged.split("||d.example^").size - 1 == 1 &&
                web.calls.count {
                    it == "https://lists.example.com/dir/d.txt"
                } == 1,
        )
    }
    run {
        val web = FakeWeb()
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include root.txt\n||a.example^", web.fetch,
        )
        check(
            "self include is a no-op",
            merged.contains("||a.example^") && web.calls.isEmpty(),
        )
    }

    // -- Host confinement --------------------------------------------
    run {
        val web = FakeWeb()
        expectThrow("cross-host include fails the list") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include https://evil.example.net/x.txt", web.fetch,
            )
        }
        expectThrow("protocol-relative cross-host include fails") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include //evil.example.net/x.txt", web.fetch,
            )
        }
        expectThrow("http include fails") {
            FilterIncludeResolver.resolve(
                ROOT,
                "!#include http://lists.example.com/dir/x.txt",
                web.fetch,
            )
        }
        expectThrow("empty include fails") {
            FilterIncludeResolver.resolve(ROOT, "!#include", web.fetch)
        }
        expectThrow("include with a space fails") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include two words.txt", web.fetch,
            )
        }
        check("rejected includes are never fetched", web.calls.isEmpty())
    }

    // -- Section gating ------------------------------------------------
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/on.txt" to "||on.example^",
            "https://lists.example.com/dir/off.txt" to "||off.example^",
        )
        val root = buildString {
            append("!#if env_mobile\n!#include on.txt\n!#endif\n")
            append("!#if ext_ublock\n!#include off.txt\n!#endif\n")
            append("!#if (adguard && adguard_app_android)\n")
            append("!#include off.txt\n!#endif\n")
            append("!#if ext_ublock\n||x.example^\n!#else\n")
            append("!#include on.txt\n!#endif")
        }
        val merged = FilterIncludeResolver.resolve(ROOT, root, web.fetch)
        check(
            "active-section include is followed",
            merged.contains("||on.example^"),
        )
        check(
            "inactive and unknown-section includes are not fetched",
            web.calls == listOf("https://lists.example.com/dir/on.txt"),
        )
        check(
            "else branch of a false condition is followed",
            merged.split("||on.example^").size - 1 == 1 &&
                web.calls.size == 1,
        )
        check(
            "containsActiveInclude sees the active ones",
            FilterIncludeResolver.containsActiveInclude(root),
        )
        check(
            "containsActiveInclude ignores inactive-only includes",
            !FilterIncludeResolver.containsActiveInclude(
                "!#if ext_ublock\n!#include off.txt\n!#endif",
            ),
        )
        check(
            "containsActiveInclude is false without includes",
            !FilterIncludeResolver.containsActiveInclude("||a.example^"),
        )
    }

    // -- Balance, line length, deadline, depth -------------------------
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/stray.txt" to
                "||a.example^\n!#endif",
            "https://lists.example.com/dir/open.txt" to
                "!#if env_mobile\n||a.example^",
        )
        expectThrow("an extra endif in an included file fails the list") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include stray.txt", web.fetch,
            )
        }
        expectThrow("an unclosed section in an included file fails") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include open.txt", web.fetch,
            )
        }
    }
    run {
        // A directive line past the parser's line cap is
        // dropped by the parser before directive handling;
        // the resolver must not let it open a section
        // either (round 1, SEC-3).
        val web = FakeWeb(
            "https://lists.example.com/dir/on.txt" to "||on.example^",
        )
        val overlong = "!#if " + "x".repeat(20_000)
        val merged = FilterIncludeResolver.resolve(
            ROOT, "$overlong\n!#include on.txt", web.fetch,
        )
        check(
            "overlong directive line opens no section",
            merged.contains("||on.example^") &&
                web.calls.size == 1,
        )
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/on.txt" to "||on.example^",
        )
        expectThrow("an expired tree deadline fails the list") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include on.txt", web.fetch,
                deadlineNanos = System.nanoTime() - 1_000_000L,
            )
        }
        check("deadline stops before the first fetch", web.calls.isEmpty())
    }
    run {
        // A chain far deeper than any call stack: expansion
        // is iterative, so depth costs heap only.
        val depth = 5_000
        val pages = HashMap<String, String>()
        for (i in 0 until depth) {
            pages["https://lists.example.com/dir/c$i.txt"] =
                "!#include c${i + 1}.txt"
        }
        pages["https://lists.example.com/dir/c$depth.txt"] =
            "||bottom.example^"
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include c0.txt",
            { url -> pages[url] ?: throw RuntimeException("404") },
        )
        check(
            "a 5000-deep chain resolves iteratively",
            merged.trim() == "||bottom.example^",
        )
    }
    run {
        // The merged text parses clean: no include is left
        // for the parser to drop, and the rules are real.
        val web = FakeWeb(
            "https://lists.example.com/dir/a.txt" to "||a.example^",
            "https://lists.example.com/dir/b.txt" to "||b.example^",
        )
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include a.txt\n!#include b.txt", web.fetch,
        )
        val psl = jp.kaleidpixel.pageloupe.PublicSuffixList.parse(
            java.io.File("app/src/main/assets/psl.bin").readBytes(),
        )
        val parsed = jp.kaleidpixel.pageloupe.FilterListParser(psl)
            .parse(merged)
        check(
            "merged shell list parses to its rules",
            parsed.rules.size == 2 && parsed.stats.droppedInclude == 0,
        )
    }

    // -- Failure and budget --------------------------------------------
    run {
        val web = FakeWeb()
        expectThrow("a failed include fetch fails the list") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include missing.txt", web.fetch,
            )
        }
    }
    run {
        val web = FakeWeb(
            "https://lists.example.com/dir/big.txt" to "x".repeat(500),
        )
        expectThrow("the tree byte budget fails the list") {
            FilterIncludeResolver.resolve(
                ROOT, "!#include big.txt", web.fetch, byteBudget = 100,
            )
        }
        val merged = FilterIncludeResolver.resolve(
            ROOT, "!#include big.txt", web.fetch, byteBudget = 10_000,
        )
        check(
            "the same tree passes under a sufficient budget",
            merged.length == 500,
        )
    }
    run {
        val plain = "||a.example^\n! just a comment\n"
        check(
            "a list without includes passes through untouched",
            FilterIncludeResolver.resolve(
                ROOT, plain,
                fetchText = { throw RuntimeException("must not fetch") },
            ) == plain,
        )
    }

    if (failures > 0) {
        println("FilterIncludeResolverTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("FilterIncludeResolverTest: all $checks checks passed")
}
