package tests

import jp.kaleidpixel.pageloupe.AdBlockCatalog
import jp.kaleidpixel.pageloupe.AdBlockState

// JVM tests for the list catalog and the state table
// (adblock-spec.md sections 2.6 and 3): the default set per
// language, catalog hygiene (unique ids, https URLs), and
// the full truth table of AdBlockState.derive.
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
    // -- Default set ------------------------------------------------
    run {
        val set = AdBlockCatalog.defaultSet("ja")
        check(
            "japanese default set is defaults + japanese",
            set.map { it.id } == listOf(
                AdBlockCatalog.ID_EASYLIST,
                AdBlockCatalog.ID_EASYPRIVACY,
                AdBlockCatalog.ID_PETER_LOWE,
                AdBlockCatalog.ID_ADGUARD_JAPANESE,
            ),
        )
    }
    run {
        val set = AdBlockCatalog.defaultSet("en")
        check(
            "english gets no regional list",
            set.map { it.id } == listOf(
                AdBlockCatalog.ID_EASYLIST,
                AdBlockCatalog.ID_EASYPRIVACY,
                AdBlockCatalog.ID_PETER_LOWE,
            ),
        )
    }
    run {
        check(
            "language tags are normalized",
            AdBlockCatalog.regionalForLanguage("ja-JP")?.id ==
                AdBlockCatalog.ID_ADGUARD_JAPANESE,
        )
        check(
            "german maps to easylist germany",
            AdBlockCatalog.regionalForLanguage("de")?.id ==
                "easylist-germany",
        )
        check(
            "unknown language maps to nothing",
            AdBlockCatalog.regionalForLanguage("xx") == null,
        )
    }

    // -- Catalog hygiene ----------------------------------------------
    run {
        val ids = AdBlockCatalog.ALL.map { it.id }
        check("catalog ids are unique", ids.size == ids.toSet().size)
        check(
            "catalog ids are header-safe slugs",
            ids.all { it.matches(Regex("[a-z0-9-]+")) },
        )
        check(
            "every catalog URL is https",
            AdBlockCatalog.ALL.all { it.url.startsWith("https://") },
        )
        check(
            "every entry names its distributor host",
            AdBlockCatalog.ALL.all { it.distributor.isNotEmpty() },
        )
        check(
            "easylist distributor",
            AdBlockCatalog.byId(AdBlockCatalog.ID_EASYLIST)
                ?.distributor == "easylist.to",
        )
        check(
            "byId round trip",
            AdBlockCatalog.ALL.all { AdBlockCatalog.byId(it.id) === it },
        )
    }

    // -- State table -----------------------------------------------------
    run {
        data class Row(
            val consented: Boolean,
            val on: Boolean,
            val auto: Boolean,
            val intercept: Boolean,
            val job: Boolean,
            val load: Boolean,
            val button: Boolean,
        )
        val rows = listOf(
            // consent, on, auto -> intercept, job, load, button
            Row(false, false, false, false, false, false, false),
            Row(false, false, true, false, false, false, false),
            Row(false, true, false, false, false, false, false),
            Row(false, true, true, false, false, false, false),
            Row(true, false, false, false, false, false, true),
            Row(true, false, true, false, false, false, true),
            Row(true, true, false, true, false, true, true),
            Row(true, true, true, true, true, true, true),
        )
        for (row in rows) {
            val d = AdBlockState.derive(row.consented, row.on, row.auto)
            check(
                "state (${row.consented}, ${row.on}, ${row.auto})",
                d.interceptArmed == row.intercept &&
                    d.jobRegistered == row.job &&
                    d.loadLists == row.load &&
                    d.siteButtonVisible == row.button,
            )
        }
    }

    if (failures > 0) {
        println("AdBlockCatalogTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockCatalogTest: all $checks checks passed")
}
