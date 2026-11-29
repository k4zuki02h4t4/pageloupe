package tests

import jp.kaleidpixel.pageloupe.AdBlockCompileLoop
import jp.kaleidpixel.pageloupe.AdBlockUpdatePlan.Compile

// JVM tests for the compile stabilization loop
// (adblock-spec.md section 4.2; review SEN-40): per-version
// verdicts, substitution of rejected candidates AND of
// cap-skipped candidates (SEN-37), chained substitutions,
// and termination. The compiler is a scripted callback.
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

private fun slot(
    id: String,
    candidate: Int? = null,
    stored: Int? = null,
) = AdBlockCompileLoop.Slot(id, candidate, stored)

fun main() {
    run {
        val result = AdBlockCompileLoop.run(
            listOf(slot("a", candidate = 10), slot("b", candidate = 20)),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate { it.id to Compile.ACCEPTED }
        }
        check("all accepted in one pass", result.passes == 1)
        check(
            "candidate verdicts recorded",
            result.candidateVerdicts["a"] == Compile.ACCEPTED &&
                result.candidateVerdicts["b"] == Compile.ACCEPTED,
        )
        check(
            "final choices are the candidates",
            result.finalChoices.all { it.candidate },
        )
    }
    run {
        // A rejected candidate falls back to its stored
        // version (spec 4.2); the candidate's verdict stays
        // the rejection.
        val result = AdBlockCompileLoop.run(
            listOf(slot("a", candidate = 10, stored = 8)),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate {
                it.id to if (it.candidate) {
                    Compile.REJECTED_SENTINEL
                } else {
                    Compile.ACCEPTED
                }
            }
        }
        check("substitution takes a second pass", result.passes == 2)
        check(
            "the candidate verdict is the rejection",
            result.candidateVerdicts["a"] == Compile.REJECTED_SENTINEL,
        )
        check(
            "the stored verdict is the acceptance",
            result.storedVerdicts["a"] == Compile.ACCEPTED,
        )
        check(
            "the final choice is the stored version",
            result.finalChoices.single().candidate == false,
        )
    }
    run {
        // Chained substitution: replacing a rejects b in the
        // next pass; b is then replaced too.
        val result = AdBlockCompileLoop.run(
            listOf(
                slot("a", candidate = 10, stored = 8),
                slot("b", candidate = 10, stored = 8),
            ),
            maxTotalRules = 300,
        ) { choices ->
            val aStored = choices.any { it.id == "a" && !it.candidate }
            choices.associate {
                it.id to when {
                    it.id == "a" && it.candidate ->
                        Compile.REJECTED_CAP
                    it.id == "b" && it.candidate && aStored ->
                        Compile.REJECTED_SENTINEL
                    else -> Compile.ACCEPTED
                }
            }
        }
        check("the chain takes three passes", result.passes == 3)
        check(
            "both lists end on stored versions",
            result.finalChoices.all { !it.candidate } &&
                result.storedVerdicts.values.all {
                    it == Compile.ACCEPTED
                },
        )
    }
    run {
        // The SEN-37 case: the cumulative cap skips the
        // candidate, whose stored version DOES fit and must
        // be substituted in.
        val result = AdBlockCompileLoop.run(
            listOf(
                slot("big", candidate = 250),
                slot("small", candidate = 100, stored = 50),
            ),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate { it.id to Compile.ACCEPTED }
        }
        check(
            "a cap-skipped candidate records REJECTED_CAP",
            result.candidateVerdicts["small"] == Compile.REJECTED_CAP,
        )
        check(
            "its stored version is compiled and accepted",
            result.storedVerdicts["small"] == Compile.ACCEPTED &&
                result.finalChoices.any {
                    it.id == "small" && !it.candidate
                },
        )
    }
    run {
        // When the stored version does not fit either, it is
        // cap-rejected as well and the loop still ends.
        val result = AdBlockCompileLoop.run(
            listOf(
                slot("big", candidate = 250),
                slot("small", candidate = 100, stored = 100),
            ),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate { it.id to Compile.ACCEPTED }
        }
        check(
            "an oversized stored version is cap-rejected too",
            result.storedVerdicts["small"] == Compile.REJECTED_CAP,
        )
        check(
            "the loop terminates",
            result.passes <= 3,
        )
    }
    run {
        // A list with no version at all contributes nothing.
        val result = AdBlockCompileLoop.run(
            listOf(slot("ghost")),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate { it.id to Compile.ACCEPTED }
        }
        check(
            "no versions means no choices and no verdicts",
            result.finalChoices.isEmpty() &&
                result.candidateVerdicts.isEmpty(),
        )
    }

    run {
        // SEN-42: a rejection-driven substitution settles
        // first; a cap-skipped candidate is retried AS a
        // candidate in the new merge before being pinned
        // to its stored version.
        val result = AdBlockCompileLoop.run(
            listOf(
                slot("a", candidate = 250, stored = 50),
                slot("b", candidate = 100, stored = 10),
            ),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate {
                it.id to if (it.id == "a" && it.candidate) {
                    Compile.REJECTED_SENTINEL
                } else {
                    Compile.ACCEPTED
                }
            }
        }
        check("the skipped candidate is accepted as a candidate",
            result.candidateVerdicts["b"] == Compile.ACCEPTED &&
                result.finalChoices.any {
                    it.id == "b" && it.candidate
                })
        check("only the rejected list fell back",
            result.finalChoices.any {
                it.id == "a" && !it.candidate
            } && result.passes == 2)
    }
    run {
        // Pure cap pressure substitutes one at a time and
        // still terminates with everything on stored
        // versions.
        val result = AdBlockCompileLoop.run(
            listOf(
                slot("x", candidate = 200),
                slot("a", candidate = 200, stored = 50),
                slot("b", candidate = 200, stored = 50),
            ),
            maxTotalRules = 300,
        ) { choices ->
            choices.associate { it.id to Compile.ACCEPTED }
        }
        check("one-at-a-time substitution converges",
            result.passes == 3 &&
                result.storedVerdicts["a"] == Compile.ACCEPTED &&
                result.storedVerdicts["b"] == Compile.ACCEPTED)
    }

    if (failures > 0) {
        println("AdBlockCompileLoopTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("AdBlockCompileLoopTest: all $checks checks passed")
}
