package tests

import jp.kaleidpixel.pageloupe.AdBlockCatalog
import jp.kaleidpixel.pageloupe.AdBlockState

// JVM tests for the list catalog and the state table
// (adblock-spec.md sections 2.6 and 3): the first-run set
// (the whole catalog, section 3.1), catalog hygiene
// (unique ids, https URLs, the audit's corrections), and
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
    // -- First-run set: the whole catalog (section 3.1) ------------
    run {
        val set = AdBlockCatalog.defaultSet()
        check(
            "first-run set is the whole catalog, in order",
            set.map { it.id } == AdBlockCatalog.ALL.map { it.id },
        )
        check(
            "catalog holds 39 lists after the 2026-11-29 audit",
            AdBlockCatalog.ALL.size == 39,
        )
    }

    // -- Audit outcomes (2026-11-29) ----------------------------------
    run {
        check(
            "polish filters removed (CC BY-NC-SA: NC terms are not catalogued)",
            AdBlockCatalog.byId("polish-filters") == null,
        )
        check(
            "albanian list removed (stale since 2024-07, 30 rules)",
            AdBlockCatalog.byId("albanian-list") == null,
        )
        check(
            "no license label carries an NC condition",
            AdBlockCatalog.ALL.none { "NC" in it.license },
        )
        val korean = AdBlockCatalog.byId("korean-list")
        check(
            "korean list is the EasyList project's KoreanList",
            korean?.url ==
                "https://easylist-downloads.adblockplus.org/koreanlist.txt" &&
                korean?.license == "GPL-3.0 以降",
        )
        val labels = mapOf(
            "easylist-czech-slovak" to "CC BY-SA 4.0",
            "abpvn" to "GPL-3.0",
            "hufilter" to "CC BY 4.0",
            "fanboy-social" to "CC BY 3.0",
            "slovenian-list" to "Unlicense",
            "finnish-list" to "Unlicense",
            "estonian-list" to "CC0 1.0",
            "latvian-list" to "CC BY-SA 4.0",
            "greek-filters" to "CC BY-SA 4.0",
        )
        for ((id, label) in labels) {
            check(
                "license label of $id matches its own header",
                AdBlockCatalog.byId(id)?.license == label,
            )
        }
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
