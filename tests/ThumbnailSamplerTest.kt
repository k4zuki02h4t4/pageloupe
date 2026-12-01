package tests

import jp.kaleidpixel.pageloupe.ThumbnailSampler

// JVM tests for the thumbnail sample summary (v0.50.0): the
// flat-color (uniform) detection that keeps an unpainted
// capture from clearing the dirty flag or being persisted,
// and the counts the debug log reports. Pure counting; the
// bitmap sampling glue is covered on device.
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

private const val WHITE = -1 // 0xFFFFFFFF as a signed int
private const val BLACK = -16777216 // 0xFF000000

fun main() {
    // Empty sample: zeros across the counts.
    val empty = ThumbnailSampler.summarize(IntArray(0))
    check("empty counts", empty.distinct == 0 && empty.cornerCount == 0 && empty.sampleCount == 0)

    // All one color: one distinct, corner everywhere.
    val flat = ThumbnailSampler.summarize(IntArray(64) { WHITE })
    check("flat distinct", flat.distinct == 1)
    check("flat corner", flat.cornerCount == 64 && flat.sampleCount == 64)

    // A single differing pixel: two distinct colors, and
    // the corner count drops by one.
    val oneOff = IntArray(64) { WHITE }
    oneOff[63] = BLACK
    val oneOffSummary = ThumbnailSampler.summarize(oneOff)
    check("one off distinct", oneOffSummary.distinct == 2)
    check("one off corner", oneOffSummary.cornerCount == 63)

    // Corner fraction counts only the FIRST pixel's color,
    // not the majority: a mostly-white sample whose first
    // pixel is black reports a corner count of one.
    val blackFirst = IntArray(10) { WHITE }
    blackFirst[0] = BLACK
    val blackFirstSummary = ThumbnailSampler.summarize(blackFirst)
    check("black first corner", blackFirstSummary.cornerCount == 1)
    check("black first not uniform", !ThumbnailSampler.isUniform(blackFirst))
    check("black first distinct", blackFirstSummary.distinct == 2)

    // Every pixel different: corner count is exactly one.
    val varied = ThumbnailSampler.summarize(IntArray(50) { it })
    check("varied corner", varied.cornerCount == 1)
    check("varied distinct", varied.distinct == 50)

    // Grid sampling: exact multiples tile evenly, remainders
    // round the grid up, and the read order is row-major.
    val even = ThumbnailSampler.sampleGrid(8, 8, 4) { x, y -> y * 100 + x }
    check("grid even size", even.size == 4)
    check("grid even order", even.contentEquals(intArrayOf(0, 4, 400, 404)))
    val ragged = ThumbnailSampler.sampleGrid(10, 6, 4) { x, y -> y * 100 + x }
    check("grid ragged size", ragged.size == 6)
    check("grid ragged order", ragged.contentEquals(intArrayOf(0, 4, 8, 400, 404, 408)))
    check("grid empty width", ThumbnailSampler.sampleGrid(0, 6, 4) { _, _ -> 0 }.isEmpty())
    check("grid bad step", ThumbnailSampler.sampleGrid(8, 8, 0) { _, _ -> 0 }.isEmpty())

    // The flat-color test — the one definition production
    // uses: empty is not uniform (no evidence), one color
    // is, and a single different pixel breaks it.
    check("isUniform empty", !ThumbnailSampler.isUniform(IntArray(0)))
    check("isUniform flat", ThumbnailSampler.isUniform(IntArray(30) { WHITE }))
    val almostFlat = IntArray(30) { WHITE }
    almostFlat[17] = BLACK
    check("isUniform one off", !ThumbnailSampler.isUniform(almostFlat))
    check("isUniform varied", !ThumbnailSampler.isUniform(IntArray(50) { it }))

    // The distinct count caps at 4096 entries even when the
    // sample holds more distinct colors than that.
    val manyColors = ThumbnailSampler.summarize(IntArray(5000) { it })
    check("distinct capped", manyColors.distinct == 4096)
    check("many colors not uniform", !ThumbnailSampler.isUniform(IntArray(5000) { it }))

    // The top gate: only the origin (or overscroll past it)
    // counts as the top; any positive offset in either axis
    // does not.
    check("atTop origin", ThumbnailSampler.isAtTop(0, 0))
    check("atTop overscroll", ThumbnailSampler.isAtTop(-12, -30))
    check("atTop scrolled down", !ThumbnailSampler.isAtTop(0, 1))
    check("atTop scrolled right", !ThumbnailSampler.isAtTop(1, 0))
    check("atTop scrolled both", !ThumbnailSampler.isAtTop(40, 900))

    // The capture decision: a uniform capture changes
    // nothing, whatever the load and scroll state.
    val uniformSettled = ThumbnailSampler.decide(uniform = true, isLoading = false, atTop = true)
    check(
        "decide uniform settled",
        !uniformSettled.adopt && !uniformSettled.clearDirty && !uniformSettled.persist
    )
    val uniformLoading = ThumbnailSampler.decide(uniform = true, isLoading = true, atTop = false)
    check(
        "decide uniform loading",
        !uniformLoading.adopt && !uniformLoading.clearDirty && !uniformLoading.persist
    )
    // A real capture at the top is adopted and persisted;
    // the dirty flag clears only once the page has finished
    // loading.
    val realSettled = ThumbnailSampler.decide(uniform = false, isLoading = false, atTop = true)
    check(
        "decide real settled",
        realSettled.adopt && realSettled.clearDirty && realSettled.persist
    )
    val realLoading = ThumbnailSampler.decide(uniform = false, isLoading = true, atTop = true)
    check(
        "decide real loading",
        realLoading.adopt && !realLoading.clearDirty && realLoading.persist
    )
    // A real capture away from the top (SEN-6) is adopted
    // as the in-memory image but never persisted: the disk
    // keeps the top capture (or the placeholder).
    val deepSettled = ThumbnailSampler.decide(uniform = false, isLoading = false, atTop = false)
    check(
        "decide deep settled",
        deepSettled.adopt && deepSettled.clearDirty && !deepSettled.persist
    )
    val deepLoading = ThumbnailSampler.decide(uniform = false, isLoading = true, atTop = false)
    check(
        "decide deep loading",
        deepLoading.adopt && !deepLoading.clearDirty && !deepLoading.persist
    )

    if (failures > 0) {
        println("ThumbnailSamplerTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ThumbnailSamplerTest: all $checks checks passed")
}
