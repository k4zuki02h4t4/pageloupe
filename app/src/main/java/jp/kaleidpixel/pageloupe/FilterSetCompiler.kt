package jp.kaleidpixel.pageloupe

/**
 * Merges parsed lists into one immutable [FilterSet] (spec
 * adblock-spec.md sections 3.4 and 4.2). The merge order is
 * the caller's list order (world-wide defaults, then regional
 * lists in the order they were enabled, then user-added
 * lists); it fixes both the attribution of a decision (the
 * X-PageLoupe-Blocked value) and which list is dropped first
 * when the caps bite.
 *
 * A list is rejected WHOLE, never truncated, when:
 * - its own rules would block a sentinel URL (the RFC 2606
 *   example domains carrying plainly non-ad requests), or
 * - adding it would push the merged set past the rule-count
 *   or compiled-size caps.
 * $badfilter bodies from every list apply across the merge,
 * as they do in uBlock Origin.
 */
object FilterSetCompiler {

    enum class RejectReason { SENTINEL, CAP }

    class ListInput(val listId: String, val parsed: FilterListParser.Result)

    class Result(
        val set: FilterSet,
        /** Lists that were merged in, in merge order. */
        val acceptedListIds: List<String>,
        val rejected: Map<String, RejectReason>,
        /** Pattern rules dropped by the index caps. */
        val droppedByCap: Int,
        /** Rules removed by $badfilter bodies. */
        val removedByBadfilter: Int,
    )

    /** Sized so the WHOLE catalog fits with headroom (spec
     * sections 2.2 / 3.1): the 2026-11-29 measurement of all
     * catalog lists merged was ~424k effective rules and
     * ~12.8 MB serialized (~70 MB by this estimate). The
     * caps remain a safety valve for runaway growth and
     * user lists, not a limit the catalog itself can hit. */
    const val MAX_TOTAL_RULES = 600_000
    const val MAX_COMPILED_BYTES = 96 * 1024 * 1024
    const val MAX_PER_TOKEN = 256
    const val MAX_UNINDEXED = 500

    /** Conditional domain rules on one host suffix. The
     * compiled form's reader caps this (its length fields
     * are sanity-bounded); the compiler enforces it as a
     * per-list CAP rejection so one list's excess fails
     * that list, not the whole update (review SEC-27). */
    const val MAX_CONDITIONAL_PER_SUFFIX = 1024

    /** Rough in-memory size estimate per rule, on top of the
     * rule's own string bytes counted at UTF-16 width. The
     * serialized form is smaller than this estimate, so the
     * cap check is conservative. */
    private const val PER_RULE_OVERHEAD = 96

    fun compile(
        inputs: List<ListInput>,
        psl: PublicSuffixList,
        sentinelCache: MutableMap<FilterListParser.Result, Boolean>? =
            null,
    ): Result {
        val rejected = LinkedHashMap<String, RejectReason>()
        val accepted = ArrayList<ListInput>()
        var removedByBadfilter = 0

        // Overflow gate: a list the parser had to truncate
        // is rejected whole, like every other gate here.
        val complete = ArrayList<ListInput>()
        for (input in inputs) {
            if (input.parsed.overflowed) {
                rejected[input.listId] = RejectReason.CAP
            } else {
                complete.add(input)
            }
        }

        // Sentinel gate, per list, before any merging. The
        // per-list set is built WITHOUT the token index and
        // without re-wrapping pattern rules (review PER-11):
        // the gate only runs eleven decisions per list, so
        // the index would be pure waste, and the full build
        // made compilation cost roughly double. The gate
        // sees only the list's OWN $badfilter bodies
        // (review SEC-29): a list that is itself rejected
        // must not reach into the merged set at all.
        val survivors = ArrayList<ListInput>()
        for (input in complete) {
            // The sentinel verdict depends only on the list's
            // own text (SEC-29), so a caller running several
            // passes over the same versions may cache it
            // (review PER-36).
            val cached = sentinelCache?.get(input.parsed)
            val blocks = if (cached != null) {
                cached
            } else {
                val single = buildSetLight(
                    listOf(input), input.parsed.badfilterKeys,
                )
                blocksSentinel(single, psl).also {
                    sentinelCache?.put(input.parsed, it)
                }
            }
            if (blocks) {
                rejected[input.listId] = RejectReason.SENTINEL
            } else {
                survivors.add(input)
            }
        }

        // Cap gate, in merge order: a list that does not fit
        // is skipped whole; a later, smaller list may still
        // fit. Counts use the list's own $badfilter bodies;
        // the cross-list pool is collected afterwards, from
        // the survivors only (review SEC-29).
        var totalRules = 0
        var totalBytes = 0L
        // Per-suffix conditional counts accumulate across
        // ACCEPTED lists (review SEC-31): the compiled form's
        // bound applies to the merged map, so the gate must
        // too -- otherwise two lists under the bound alone
        // exceed it together and the encode step fails the
        // whole update with no list to blame.
        val suffixCounts = HashMap<String, Int>()
        for (input in survivors) {
            val ownBad = input.parsed.badfilterKeys
            val effective = input.parsed.rules.count {
                it.key !in ownBad
            } + input.parsed.pageExceptions.size +
                input.parsed.pageExceptionsImportant.size
            val bytes = estimateBytes(input)
            val perSuffix = conditionalPerSuffix(input, ownBad)
            val suffixOver = perSuffix.any { (host, n) ->
                (suffixCounts[host] ?: 0) + n >
                    MAX_CONDITIONAL_PER_SUFFIX
            }
            if (totalRules + effective > MAX_TOTAL_RULES ||
                totalBytes + bytes > MAX_COMPILED_BYTES ||
                suffixOver
            ) {
                rejected[input.listId] = RejectReason.CAP
                continue
            }
            totalRules += effective
            totalBytes += bytes
            for ((host, n) in perSuffix) {
                suffixCounts[host] = (suffixCounts[host] ?: 0) + n
            }
            accepted.add(input)
        }
        val badfilterKeys = HashSet<String>()
        for (input in accepted) {
            badfilterKeys.addAll(input.parsed.badfilterKeys)
        }
        for (input in accepted) {
            removedByBadfilter += input.parsed.rules.count {
                it.key in badfilterKeys
            }
        }

        val (set, droppedByCap) = buildSet(accepted, badfilterKeys)
        return Result(
            set = set,
            acceptedListIds = accepted.map { it.listId },
            rejected = rejected,
            droppedByCap = droppedByCap,
            removedByBadfilter = removedByBadfilter,
        )
    }

    /** One list's conditional-rule counts per host suffix
     * (after its own $badfilter removals): the cap gate
     * accumulates these across accepted lists (review
     * SEC-27 / SEC-31). */
    private fun conditionalPerSuffix(
        input: ListInput,
        ownBadfilterKeys: Set<String>,
    ): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (rule in input.parsed.rules) {
            val host = rule.domainHost ?: continue
            if (rule.conditions == null && rule.redirect == null) {
                continue
            }
            if (rule.key in ownBadfilterKeys) continue
            counts[host] = (counts[host] ?: 0) + 1
        }
        return counts
    }

    private fun estimateBytes(input: ListInput): Long {
        var bytes = 0L
        for (rule in input.parsed.rules) {
            bytes += PER_RULE_OVERHEAD
            bytes += (rule.domainHost?.length ?: 0) * 2L
            bytes += (rule.pattern?.source?.length ?: 0) * 2L
            val c = rule.conditions
            if (c != null) {
                bytes += (c.domainInclude?.sumOf { it.length } ?: 0) * 2L
                bytes += c.domainExclude.sumOf { it.length } * 2L
            }
        }
        return bytes
    }

    /** Builds the FilterSet for [inputs] (already in merge
     * order), applying badfilter removals and -- for the
     * production build -- the index caps. Returns the set
     * and the number of pattern rules the index caps
     * dropped. With [indexed] false (the sentinel gate's
     * per-list build), every pattern lands in the unindexed
     * list and decisions stay exact; only lookup cost
     * differs (review PER-11 / SEN-24: one placement
     * implementation, the index the only difference). */
    private fun buildSet(
        inputs: List<ListInput>,
        badfilterKeys: Set<String>,
        indexed: Boolean = true,
    ): Pair<FilterSet, Int> {
        val listIds = inputs.map { it.listId }
        val domainBlockPlain = LinkedHashMap<String, Int>()
        val domainAllowPlain = LinkedHashMap<String, Int>()
        val domainConditional = LinkedHashMap<String, MutableList<DomainRule>>()
        val patterns = ArrayList<PatternRule>()
        val pageExceptions = HashSet<String>()
        val pageExceptionsImportant = HashSet<String>()
        var order = 0
        var droppedByCap = 0

        inputs.forEachIndexed { listIndex, input ->
            // $badfilter bodies from every list also cancel
            // page exceptions, through their canonical keys
            // (review SEC-24).
            for (host in input.parsed.pageExceptions) {
                val key = input.parsed.pageExceptionKeys[host]
                if (key == null || key !in badfilterKeys) {
                    pageExceptions.add(host)
                }
            }
            for (host in input.parsed.pageExceptionsImportant) {
                val key = input.parsed.pageExceptionKeys[host]
                if (key == null || key !in badfilterKeys) {
                    pageExceptionsImportant.add(host)
                }
            }
            for (rule in input.parsed.rules) {
                if (rule.key in badfilterKeys) continue
                val host = rule.domainHost
                if (host != null) {
                    if (rule.conditions == null && rule.redirect == null) {
                        val map = if (rule.exception) {
                            domainAllowPlain
                        } else {
                            domainBlockPlain
                        }
                        val packed = FilterSet.packDomain(
                            rule.important, listIndex,
                        )
                        val existing = map[host]
                        // First writer wins per (host, kind):
                        // merge order is attribution order,
                        // and an important flag on the earlier
                        // entry must not be diluted.
                        if (existing == null ||
                            (FilterSet.packedImportant(packed) &&
                                !FilterSet.packedImportant(existing))
                        ) {
                            map[host] = packed
                        }
                    } else {
                        domainConditional.getOrPut(host) { ArrayList() }
                            .add(
                                DomainRule(
                                    hostSuffix = host,
                                    conditions = rule.conditions,
                                    exception = rule.exception,
                                    important = rule.important,
                                    redirect = rule.redirect,
                                    listIndex = listIndex,
                                    order = order++,
                                ),
                            )
                    }
                } else {
                    val compiled = rule.pattern ?: continue
                    patterns.add(
                        PatternRule(
                            pattern = compiled,
                            conditions = rule.conditions,
                            exception = rule.exception,
                            important = rule.important,
                            redirect = rule.redirect,
                            listIndex = listIndex,
                            order = order++,
                            id = -1, // assigned after index build
                        ),
                    )
                }
            }
        }

        // Index patterns by their chosen token, applying the
        // per-token and unindexed caps. The unindexed build
        // (sentinel gate) skips this entirely.
        val index = HashMap<String, MutableList<PatternRule>>()
        val unindexed = ArrayList<PatternRule>()
        val finalPatterns = ArrayList<PatternRule>(patterns.size)
        for (rule in patterns) {
            val token = if (indexed) rule.pattern.indexToken() else null
            if (token == null) {
                if (indexed && unindexed.size >= MAX_UNINDEXED) {
                    droppedByCap++
                    continue
                }
                unindexed.add(withId(rule, finalPatterns.size))
                finalPatterns.add(unindexed.last())
            } else {
                val bucket = index.getOrPut(token) { ArrayList() }
                if (bucket.size >= MAX_PER_TOKEN) {
                    droppedByCap++
                    continue
                }
                val placed = withId(rule, finalPatterns.size)
                bucket.add(placed)
                finalPatterns.add(placed)
            }
        }

        return FilterSet(
            domainBlockPlain = domainBlockPlain,
            domainAllowPlain = domainAllowPlain,
            domainConditional = domainConditional,
            patterns = finalPatterns,
            patternIndex = index,
            unindexedPatterns = unindexed,
            pageExceptions = pageExceptions,
            pageExceptionsImportant = pageExceptionsImportant,
            listIds = listIds,
        ) to droppedByCap
    }

    private fun withId(rule: PatternRule, id: Int): PatternRule =
        PatternRule(
            pattern = rule.pattern,
            conditions = rule.conditions,
            exception = rule.exception,
            important = rule.important,
            redirect = rule.redirect,
            listIndex = rule.listIndex,
            order = rule.order,
            id = id,
        )

    /** The sentinel gate's per-list build: [buildSet]
     * without the token index. */
    private fun buildSetLight(
        inputs: List<ListInput>,
        badfilterKeys: Set<String>,
    ): FilterSet = buildSet(inputs, badfilterKeys, indexed = false).first

    // -- Sentinel gate -----------------------------------------

    /** Plainly non-ad requests on the RFC 2606 example
     * domains. If a list's own rules block even one of these,
     * the list is not adopted (spec section 3.4). */
    private val SENTINELS: List<Pair<String, String>> = listOf(
        "https://example.com/assets/site.css" to "example.com",
        "https://example.com/js/app.js" to "example.com",
        "https://example.com/images/logo.png" to "example.com",
        "https://example.com/fonts/main.woff2" to "example.com",
        "https://www.example.net/css/main.css" to "www.example.net",
        "https://www.example.net/img/header.jpg" to "www.example.net",
        "https://example.org/scripts/site.js" to "example.org",
        "https://example.org/media/intro.mp4" to "example.org",
        "https://example.com/assets/site.css" to "example.net",
        "https://example.net/js/app.js" to "example.com",
        "https://example.org/images/photo.webp" to "example.com",
    )

    private fun blocksSentinel(set: FilterSet, psl: PublicSuffixList): Boolean {
        if (set.ruleCount == 0) return false
        for ((url, pageHost) in SENTINELS) {
            // Uncapped on purpose: the gate's verdict must
            // be exact for every pattern in the list, not
            // just the first few hundred the public path
            // would evaluate (review PER-15).
            val decision = AdBlockPolicy.decideCapped(
                set, psl,
                AdBlockPolicy.BlockRequest(
                    url = url,
                    pageHost = pageHost,
                    method = "GET",
                    typeCandidates = AdBlockPolicy.typeCandidates(null, url),
                    userSiteOff = false,
                ),
                Int.MAX_VALUE,
            )
            if (decision.verdict != AdBlockPolicy.Verdict.ALLOW) return true
        }
        return false
    }

    // -- Update guard -------------------------------------------

    /**
     * The sudden-change guard (spec section 3.4): an update
     * whose rule count halves/doubles against the previous
     * version, or whose overlap with it collapses, is not
     * adopted -- the signature-less distribution channel gets
     * exactly this much tripwire. The first fetch (no previous
     * keys) is always accepted.
     */
    fun updateAcceptable(
        previousKeys: Set<String>?,
        newKeys: Set<String>,
    ): Boolean {
        if (previousKeys == null) return true
        val overlap = newKeys.count { it in previousKeys }
        return updateAcceptableCounts(previousKeys.size, newKeys.size, overlap)
    }

    /** The same guard over counts, for the engine, which
     * keeps key HASHES rather than key strings (AdBlockStore). */
    fun updateAcceptableCounts(
        previousCount: Int?,
        newCount: Int,
        overlap: Int,
    ): Boolean {
        if (previousCount == null) return true
        // A zero-rule baseline has nothing to protect: the
        // stored version contributes nothing, and refusing
        // here would pin the list at zero forever (its
        // stored hash set is empty, so every real update
        // reads as an infinite surge). This is the state
        // shell lists (include-based, engine-gated) were
        // stored in before they could resolve (review
        // round 1, PER-1).
        if (previousCount == 0) return true
        if (newCount == 0) return false
        if (newCount < previousCount / 2) return false
        if (newCount > previousCount * 2) return false
        return overlap * 2 >= newCount
    }
}
