package tests

import jp.kaleidpixel.pageloupe.AdBlockStore
import org.json.JSONObject

// JVM tests for AdBlockStore's per-list meta JSON mapping.
// The point under test is the hasIncludes migration
// semantics (review round 2, SEN-R2-1): meta written
// before the field existed has no key, and that must read
// back as UNKNOWN (hasIncludesKnown = false), never as a
// recorded false -- otherwise a shell list stored by an
// old version stays at zero rules behind a 304 forever.
// Runs with the real org.json ahead of android.jar, like
// HistoryStoreTest. Run via the runUnitTests Gradle task.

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
    // Pre-field JSON (as v0.46.0 wrote it): no key at all.
    val legacy = JSONObject(
        """{"etag":"\"abc\"","lastModified":"","lastCheck":5,""" +
            """"lastSuccess":4,"lastFailure":0,"status":"OK",""" +
            """"takenRules":0,"title":""}""",
    )
    val fromLegacy = AdBlockStore.listMetaFromJson("ru-adlist", legacy)
    check(
        "legacy meta reads hasIncludes as unknown",
        !fromLegacy.hasIncludes && !fromLegacy.hasIncludesKnown,
    )
    check(
        "legacy meta keeps its validators",
        fromLegacy.etag == "\"abc\"" && fromLegacy.takenRules == 0,
    )

    // An unknown entry is written back WITHOUT the key, so
    // merely carrying it through a meta write does not
    // establish the fact.
    val rewritten = AdBlockStore.listMetaToJson(fromLegacy)
    check(
        "unknown entry writes no hasIncludes key",
        !rewritten.has("hasIncludes"),
    )

    // Once known, the value round-trips.
    val known = AdBlockStore.listMetaFromJson("ru-adlist", legacy)
    known.hasIncludes = true
    known.hasIncludesKnown = true
    val writtenKnown = AdBlockStore.listMetaToJson(known)
    check(
        "known entry writes the key",
        writtenKnown.has("hasIncludes") &&
            writtenKnown.getBoolean("hasIncludes"),
    )
    val reread = AdBlockStore.listMetaFromJson(
        "ru-adlist", JSONObject(writtenKnown.toString()),
    )
    check(
        "known true round-trips",
        reread.hasIncludes && reread.hasIncludesKnown,
    )

    val knownFalse = AdBlockStore.listMetaFromJson("easylist", legacy)
    knownFalse.hasIncludes = false
    knownFalse.hasIncludesKnown = true
    val rereadFalse = AdBlockStore.listMetaFromJson(
        "easylist",
        JSONObject(AdBlockStore.listMetaToJson(knownFalse).toString()),
    )
    check(
        "known false round-trips as known",
        !rereadFalse.hasIncludes && rereadFalse.hasIncludesKnown,
    )

    if (failures > 0) {
        println("AdBlockStoreTest: $failures of $checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockStoreTest: all $checks checks passed")
}
