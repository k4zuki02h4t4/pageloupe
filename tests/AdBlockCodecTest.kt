package tests

import jp.kaleidpixel.pageloupe.DomainRule
import jp.kaleidpixel.pageloupe.FilterListParser
import jp.kaleidpixel.pageloupe.FilterSet
import jp.kaleidpixel.pageloupe.FilterSetCodec
import jp.kaleidpixel.pageloupe.FilterSetCompiler
import jp.kaleidpixel.pageloupe.PublicSuffixList
import java.io.File

// JVM tests for the compiled-form codec (adblock-spec.md
// section 3.5; review SEN-20 / SEC-20): a written set reads
// back, a version-mismatched or truncated form reads as
// null (the engine then rebuilds from the stored texts),
// and the writer refuses a set the reader would reject --
// failing the update instead of planting an unreadable
// file.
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

fun main() {
    val compiled = FilterSetCompiler.compile(
        listOf(
            FilterSetCompiler.ListInput(
                "t",
                FilterListParser(psl).parse(
                    "||ads.example.com^\n||x.example^\$domain=foo.example\n",
                ),
            ),
        ), psl,
    )
    val bytes = FilterSetCodec.write(compiled.set)
    run {
        val back = FilterSetCodec.read(bytes)
        check("a written set reads back", back != null)
        check(
            "the round trip keeps the rule count",
            back?.ruleCount == compiled.set.ruleCount,
        )
    }
    run {
        // Version field sits right after the 4-byte magic.
        val bumped = bytes.copyOf()
        bumped[7] = (bumped[7] + 1).toByte()
        check(
            "a version mismatch reads as null",
            FilterSetCodec.read(bumped) == null,
        )
    }
    run {
        check(
            "a truncated form reads as null",
            FilterSetCodec.read(bytes.copyOf(bytes.size / 2)) == null,
        )
        check(
            "garbage reads as null",
            FilterSetCodec.read(byteArrayOf(1, 2, 3)) == null,
        )
    }
    run {
        // 1025 conditional rules on one suffix: the reader
        // caps at 1024, so the writer must refuse (SEC-20).
        val rules = (1..1025).map {
            DomainRule(
                hostSuffix = "x.example", conditions = null,
                exception = false, important = false,
                redirect = null, listIndex = 0, order = it,
            )
        }
        val set = FilterSet(
            domainBlockPlain = emptyMap(),
            domainAllowPlain = emptyMap(),
            domainConditional = mapOf("x.example" to rules),
            patterns = emptyList(),
            patternIndex = emptyMap(),
            unindexedPatterns = emptyList(),
            pageExceptions = emptySet(),
            pageExceptionsImportant = emptySet(),
            listIds = listOf("t"),
        )
        val refused = try {
            FilterSetCodec.write(set)
            false
        } catch (e: IllegalArgumentException) {
            true
        }
        check("the writer refuses what the reader rejects", refused)
    }

    if (failures > 0) {
        println("AdBlockCodecTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockCodecTest: all $checks checks passed")
}
