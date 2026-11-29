package jp.kaleidpixel.pageloupe

/**
 * The compile-and-substitute stabilization of one update
 * run, as a pure function (review SEN-40; the failure modes
 * it fixes are SEC-26 / SEN-30 / SEN-37).
 *
 * Each enabled list contributes ONE version per pass: its
 * fetched candidate when there is one, else its stored
 * text. A pass applies the engine-side cumulative cap in
 * merge order (sizes are the caller's best knowledge --
 * exact for candidates, the last taken count for stored
 * texts; the compiler's own gates stay authoritative for
 * the final set), then compiles the chosen versions through
 * the caller's callback.
 *
 * A candidate the compiler rejects does not take its list
 * down with it when a stored version exists (spec section
 * 4.2: a failed update keeps the old list): it is
 * substituted, and the merge runs again -- because a
 * substitution changes the merge (cap room, the $badfilter
 * pool), which can reject a candidate an earlier pass
 * accepted. The same holds for a candidate the cumulative
 * cap skipped. Verdicts are recorded PER VERSION from the
 * pass that actually compiled it; substitution grows
 * monotonically, so the loop terminates within one extra
 * pass per list.
 */
object AdBlockCompileLoop {

    /** One list's two versions' sizes, as the cumulative
     * cap sees them. A null size means the version does not
     * exist (no candidate, or no stored text). */
    class Slot(
        val id: String,
        val candidateSize: Int?,
        val storedSize: Int?,
    )

    /** One chosen input version of one pass. */
    class Choice(val id: String, val candidate: Boolean)

    class Result(
        val candidateVerdicts: Map<String, AdBlockUpdatePlan.Compile>,
        val storedVerdicts: Map<String, AdBlockUpdatePlan.Compile>,
        /** The final pass's chosen inputs, in merge order. */
        val finalChoices: List<Choice>,
        val passes: Int,
    )

    fun run(
        slots: List<Slot>,
        maxTotalRules: Int,
        compile: (List<Choice>) -> Map<String, AdBlockUpdatePlan.Compile>,
    ): Result {
        val byId = slots.associateBy { it.id }
        val candidateVerdicts =
            HashMap<String, AdBlockUpdatePlan.Compile>()
        val storedVerdicts =
            HashMap<String, AdBlockUpdatePlan.Compile>()
        var useStoredFor = emptySet<String>()
        var finalChoices: List<Choice> = emptyList()
        var passes = 0
        while (true) {
            passes++
            val choices = ArrayList<Choice>()
            val capSkipped = ArrayList<Choice>()
            var total = 0
            for (slot in slots) {
                val isCandidate = slot.candidateSize != null &&
                    slot.id !in useStoredFor
                val size = if (isCandidate) {
                    slot.candidateSize
                } else {
                    slot.storedSize
                } ?: continue
                if (choices.isNotEmpty() &&
                    total + size > maxTotalRules
                ) {
                    capSkipped.add(Choice(slot.id, isCandidate))
                    continue
                }
                total += size
                choices.add(Choice(slot.id, isCandidate))
            }
            for (choice in capSkipped) {
                if (choice.candidate) {
                    candidateVerdicts[choice.id] =
                        AdBlockUpdatePlan.Compile.REJECTED_CAP
                } else {
                    storedVerdicts[choice.id] =
                        AdBlockUpdatePlan.Compile.REJECTED_CAP
                }
            }
            finalChoices = choices
            if (choices.isEmpty()) break
            val verdicts = compile(choices)
            for (choice in choices) {
                val v = verdicts[choice.id]
                    ?: AdBlockUpdatePlan.Compile.NOT_COMPILED
                if (choice.candidate) {
                    candidateVerdicts[choice.id] = v
                } else {
                    storedVerdicts[choice.id] = v
                }
            }
            val newly = ArrayList<String>()
            for (choice in choices) {
                if (choice.candidate &&
                    byId[choice.id]?.storedSize != null &&
                    candidateVerdicts[choice.id] !=
                    AdBlockUpdatePlan.Compile.ACCEPTED
                ) {
                    newly.add(choice.id)
                }
            }
            if (newly.isEmpty()) {
                // Cap-skipped candidates are substituted one
                // at a time, and only once nothing else
                // changed this pass (review SEN-42): a
                // rejection-driven substitution shrinks the
                // merge, and a skipped candidate deserves its
                // retry as a candidate in the new merge
                // before being pinned to its stored version.
                val firstSkipped = capSkipped.firstOrNull {
                    it.candidate &&
                        byId[it.id]?.storedSize != null
                }
                if (firstSkipped != null) newly.add(firstSkipped.id)
            }
            val grown = useStoredFor + newly
            if (grown == useStoredFor) break
            useStoredFor = grown
        }
        return Result(
            candidateVerdicts, storedVerdicts, finalChoices, passes,
        )
    }
}
