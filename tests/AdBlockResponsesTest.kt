package tests

import jp.kaleidpixel.pageloupe.AdBlockPolicy
import jp.kaleidpixel.pageloupe.AdBlockResponses
import jp.kaleidpixel.pageloupe.StubKind

// JVM tests for the interception responses (adblock-spec.md
// sections 2.3, 2.5): a BLOCK is a 403 with an empty body, a
// STUB is a 200 carrying the built-in stand-in, both carry
// the marker header with the deciding list's id, and ALLOW
// produces no response at all. AdBlockResponses is kept free
// of Android types precisely so this runs on the JVM.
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
    run {
        val outcome = AdBlockResponses.outcomeOf(
            AdBlockPolicy.Decision(AdBlockPolicy.Verdict.ALLOW, null, null),
        )
        check("ALLOW produces no response", outcome == null)
    }
    run {
        val outcome = AdBlockResponses.outcomeOf(
            AdBlockPolicy.Decision(
                AdBlockPolicy.Verdict.BLOCK, "easylist", null,
            ),
        )!!
        check("BLOCK is 403", outcome.status == 403)
        check("BLOCK body is empty", outcome.body.isEmpty())
        check(
            "BLOCK carries the marker header",
            outcome.headers["X-PageLoupe-Blocked"] == "easylist",
        )
    }
    run {
        val outcome = AdBlockResponses.outcomeOf(
            AdBlockPolicy.Decision(
                AdBlockPolicy.Verdict.STUB, "easylist", StubKind.GIF,
            ),
        )!!
        check("STUB is 200", outcome.status == 200)
        check("STUB gif mime", outcome.mimeType == "image/gif")
        check("STUB gif body is the 1x1 image", outcome.body.size == 43)
        check("STUB binary has no encoding", outcome.encoding == null)
        check(
            "STUB carries the marker header",
            outcome.headers["X-PageLoupe-Blocked"] == "easylist",
        )
    }
    run {
        val outcome = AdBlockResponses.outcomeOf(
            AdBlockPolicy.Decision(
                AdBlockPolicy.Verdict.STUB, "easylist", StubKind.JS,
            ),
        )!!
        check("STUB js mime", outcome.mimeType == "text/javascript")
        check("STUB js body is empty", outcome.body.isEmpty())
        check("STUB js encoding", outcome.encoding == "UTF-8")
    }
    run {
        check(
            "accept lookup is case-insensitive",
            AdBlockResponses.acceptOf(mapOf("accept" to "text/css")) ==
                "text/css" &&
                AdBlockResponses.acceptOf(mapOf("ACCEPT" to "image/png")) ==
                "image/png",
        )
        check(
            "accept lookup misses cleanly",
            AdBlockResponses.acceptOf(mapOf("X-Other" to "a")) == null &&
                AdBlockResponses.acceptOf(null) == null,
        )
    }

    if (failures > 0) {
        println("AdBlockResponsesTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockResponsesTest: all $checks checks passed")
}
