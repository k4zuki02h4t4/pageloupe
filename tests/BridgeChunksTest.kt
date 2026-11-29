package tests

import jp.kaleidpixel.pageloupe.BridgeChunks

// JVM tests for BridgeChunks: the pure arithmetic behind
// receiving evaluateJavascript results in bounded slices
// (SEN-384). Run via the runUnitTests Gradle task.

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
    // A reported total is pullable only when positive and
    // within the caller's cap.
    check("acceptTotal accepts a small total", BridgeChunks.acceptTotal(1, 1024))
    check("acceptTotal accepts the cap itself", BridgeChunks.acceptTotal(1024, 1024))
    check("acceptTotal refuses zero", !BridgeChunks.acceptTotal(0, 1024))
    check("acceptTotal refuses a negative total", !BridgeChunks.acceptTotal(-5, 1024))
    check(
        "acceptTotal refuses one over the cap",
        !BridgeChunks.acceptTotal(1025, 1024)
    )
    check(
        "acceptTotal refuses a hostile total",
        !BridgeChunks.acceptTotal(150_000_000, 4_000_000)
    )

    // Pull ranges walk the whole string, each slice within
    // the chunk bound. A slice may arrive one unit short
    // (the page-side pull cuts short rather than split a
    // surrogate pair); the walk then advances by what
    // actually arrived and takes the missed unit in the
    // next slice, so nothing is skipped or taken twice.
    // The short slice is exercised at the first, middle and
    // last positions (review round 2 of v0.46.0): a short
    // LAST slice leaves a one-unit tail pull behind it.
    fun walk(total: Int, shortAt: Int): Int {
        var from = 0
        var slices = 0
        while (from < total) {
            val end = BridgeChunks.chunkEnd(total, from)
            check("chunkEnd advances past from (walk $shortAt slice $slices)", end > from)
            check(
                "chunkEnd stays within the chunk bound (walk $shortAt slice $slices)",
                end - from <= BridgeChunks.CHUNK_CHARS
            )
            check(
                "chunkLengthOk accepts the exact slice (walk $shortAt slice $slices)",
                BridgeChunks.chunkLengthOk(total, from, end - from)
            )
            check(
                "chunkLengthOk accepts one short (walk $shortAt slice $slices)",
                // A one-unit ask has no one-short form: zero
                // would make no progress and is refused (the
                // empty-slice check below pins that side).
                end - from == 1 || BridgeChunks.chunkLengthOk(total, from, end - from - 1)
            )
            check(
                "chunkLengthOk refuses two short (walk $shortAt slice $slices)",
                !BridgeChunks.chunkLengthOk(total, from, end - from - 2)
            )
            check(
                "chunkLengthOk refuses a long slice (walk $shortAt slice $slices)",
                !BridgeChunks.chunkLengthOk(total, from, end - from + 1)
            )
            check(
                "chunkLengthOk refuses an empty slice mid-string (walk $shortAt slice $slices)",
                !BridgeChunks.chunkLengthOk(total, from, 0)
            )
            // The page-side guard never cuts a one-unit slice
            // short (that would make no progress); longer
            // slices may arrive one short at the chosen spot.
            val asked = end - from
            val actual = if (slices == shortAt && asked > 1) asked - 1 else asked
            from += actual
            slices++
        }
        check("walk $shortAt ends exactly at the total", from == total)
        return slices
    }
    val total = BridgeChunks.CHUNK_CHARS * 2 + 123
    walk(total, shortAt = 0)
    walk(total, shortAt = 1)
    val lastShortSlices = walk(total, shortAt = 2)
    check(
        "a short last slice adds exactly one tail pull",
        lastShortSlices == 4
    )
    check(
        "chunkLengthOk refuses one short when only one was asked",
        !BridgeChunks.chunkLengthOk(1, 0, 0)
    )
    // A one-unit final slice (total just past a chunk
    // boundary) can only arrive exact.
    run {
        val t = BridgeChunks.CHUNK_CHARS + 1
        check(
            "the tail pull asks for exactly one",
            BridgeChunks.chunkEnd(t, BridgeChunks.CHUNK_CHARS) - BridgeChunks.CHUNK_CHARS == 1
        )
        check(
            "the one-unit tail accepts one",
            BridgeChunks.chunkLengthOk(t, BridgeChunks.CHUNK_CHARS, 1)
        )
        check(
            "the one-unit tail refuses zero",
            !BridgeChunks.chunkLengthOk(t, BridgeChunks.CHUNK_CHARS, 0)
        )
    }

    println("BridgeChunksTest: $checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
