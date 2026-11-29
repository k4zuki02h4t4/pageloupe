package jp.kaleidpixel.pageloupe

/**
 * The ad-block decision (spec adblock-spec.md sections 2.2,
 * 2.3, 2.5): given a compiled [FilterSet] and one subresource
 * request, decide ALLOW, BLOCK (a 4xx empty response), or STUB
 * (a built-in empty stand-in). Pure and thread-safe: the set
 * is immutable and every call keeps its scratch state local.
 *
 * Priority (spec section 2.3, highest first):
 *   0. main frame / non-http(s) / the user's per-site OFF --
 *      handled by the caller and by [BlockRequest.userSiteOff]
 *   1. exceptions carrying $important            -> ALLOW
 *   2. blocks carrying $important                -> BLOCK
 *   3. exceptions (incl. @@...$document)         -> ALLOW
 *   4. blocks                                    -> BLOCK
 * Conditions follow the candidate rule: a block's conditions
 * must hold for every candidate, an exception's for one.
 */
object AdBlockPolicy {

    enum class Verdict { ALLOW, BLOCK, STUB }

    class Decision(
        val verdict: Verdict,
        /** The list whose rule decided a BLOCK or STUB (the
         * X-PageLoupe-Blocked value); null for ALLOW. */
        val listId: String?,
        val stub: StubKind?,
    )

    class BlockRequest(
        val url: String,
        /** The top-level page's host, or null when unknown
         * (the Service Worker path). */
        val pageHost: String?,
        val method: String,
        val typeCandidates: Set<ResourceType>,
        /** The user's per-site OFF for the page's host. */
        val userSiteOff: Boolean,
    )

    private val ALLOW = Decision(Verdict.ALLOW, null, null)

    /** A block candidate: enough to attribute and to resolve
     * a redirect after priorities settle. */
    private class BlockCand(
        val listIndex: Int,
        val order: Int,
        val redirect: RedirectSpec?,
    ) : Comparable<BlockCand> {
        override fun compareTo(other: BlockCand): Int =
            compareValuesBy(this, other, { it.listIndex }, { it.order })
    }

    fun decide(
        set: FilterSet,
        psl: PublicSuffixList,
        request: BlockRequest,
    ): Decision = decideCapped(set, psl, request, MAX_CANDIDATES)

    /** [decide] with an explicit block-candidate cap. The
     * sentinel gate passes [Int.MAX_VALUE]: its whole point
     * is exact evaluation of one list's rules, and the public
     * cap would silently exempt every pattern past the first
     * few hundred (review PER-15). */
    internal fun decideCapped(
        set: FilterSet,
        psl: PublicSuffixList,
        request: BlockRequest,
        blockCandidateCap: Int,
    ): Decision {
        if (request.userSiteOff) return ALLOW
        val url = request.url
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ALLOW
        }
        val requestHost = PageFeaturePolicy.hostOf(url) ?: return ALLOW
        // Hosts past the DNS limits are passed through whole
        // (review SEC-21): the suffix walks and the PSL
        // lookups below cost in proportion to the host's
        // length and label count, and no real host is
        // anywhere near either limit.
        if (requestHost.length > MAX_HOST_LENGTH ||
            (request.pageHost != null &&
                request.pageHost.length > MAX_HOST_LENGTH)
        ) {
            return ALLOW
        }
        val partyCandidates: Set<Party> = if (request.pageHost != null) {
            if (psl.sameSite(request.pageHost, requestHost)) {
                setOf(Party.FIRST)
            } else {
                setOf(Party.THIRD)
            }
        } else {
            setOf(Party.FIRST, Party.THIRD)
        }
        val ctx = MatchContext(
            pageHost = request.pageHost,
            requestHost = requestHost,
            partyCandidates = partyCandidates,
            typeCandidates = request.typeCandidates,
            method = request.method.uppercase(),
        )

        var importantException = false
        var exception = false
        var redirectException = false
        var importantBlock: BlockCand? = null
        var block: BlockCand? = null

        fun noteBlock(cand: BlockCand, important: Boolean) {
            if (important) {
                if (importantBlock == null || cand < importantBlock!!) {
                    importantBlock = cand
                }
            } else {
                if (block == null || cand < block!!) block = cand
            }
        }

        // -- Domain stage: walk the request host's suffixes. --
        var suffix: String? = requestHost
        while (suffix != null) {
            val allowPacked = set.domainAllowPlain[suffix]
            if (allowPacked != null) {
                if (FilterSet.packedImportant(allowPacked)) {
                    importantException = true
                } else {
                    exception = true
                }
            }
            val blockPacked = set.domainBlockPlain[suffix]
            if (blockPacked != null) {
                noteBlock(
                    BlockCand(
                        FilterSet.packedListIndex(blockPacked),
                        ORDER_PLAIN, null,
                    ),
                    FilterSet.packedImportant(blockPacked),
                )
            }
            val conditional = set.domainConditional[suffix]
            if (conditional != null) {
                for (rule in conditional) {
                    val holds = rule.conditions?.holds(ctx, rule.exception)
                        ?: true
                    if (!holds) continue
                    if (rule.exception) {
                        if (rule.redirect != null) {
                            redirectException = true
                        } else if (rule.important) {
                            importantException = true
                        } else {
                            exception = true
                        }
                    } else {
                        noteBlock(
                            BlockCand(rule.listIndex, rule.order, rule.redirect),
                            rule.important,
                        )
                    }
                }
            }
            suffix = parentSuffix(suffix)
        }

        // -- Pattern stage (skipped for over-long URLs). --
        if (url.length <= CompiledPattern.MAX_URL_LENGTH) {
            val lowerUrl = url.lowercase()
            val labelStarts = CompiledPattern.hostLabelStarts(lowerUrl)
            val seen = HashSet<Int>()
            val candidates = ArrayList<PatternRule>()
            // Gathering stops the moment the ceiling is
            // crossed (review SEN-38), and the pattern stage
            // is then SKIPPED -- exactly the over-long-URL
            // treatment: the domain stage's verdict stands
            // (review SEC-33), instead of the whole request
            // passing. Evaluating a PARTIAL gather could miss
            // an exception, so nothing from the stage counts.
            // The sentinel path (uncapped) has no ceiling: it
            // runs eleven fixed URLs against single lists at
            // update time, bounded by the list size.
            val ceiling = if (blockCandidateCap == Int.MAX_VALUE) {
                Int.MAX_VALUE
            } else {
                MAX_GATHERED_CANDIDATES
            }
            var ceilingHit = false
            gather@ for (token in urlTokens(lowerUrl)) {
                val rules = set.patternIndex[token] ?: continue
                for (rule in rules) {
                    if (seen.add(rule.id)) {
                        candidates.add(rule)
                        if (candidates.size > ceiling) {
                            ceilingHit = true
                            break@gather
                        }
                    }
                }
            }
            if (!ceilingHit) {
                for (rule in set.unindexedPatterns) {
                    if (seen.add(rule.id)) {
                        candidates.add(rule)
                        if (candidates.size > ceiling) {
                            ceilingHit = true
                            break
                        }
                    }
                }
            }
            if (ceilingHit) {
                // The hook is throttled (review PER-38): a
                // page can trip the ceiling per request, and
                // the log line is for observability, not a
                // per-request diary.
                val trips = gatherCeilingTrips.incrementAndGet()
                if (trips % 100 == 1) gatherCeilingTripHook?.invoke()
            }
            // Evaluation asymmetry must never favor blocking
            // (review SEC-22): EXCEPTIONS are evaluated for
            // every candidate, while BLOCK evaluation stops
            // at the candidate cap (review SEC-3's cost
            // bound). A block past the cap is simply not
            // applied -- the fail-open direction -- but an
            // exception is never skipped while its block is
            // evaluated. The one documented exception is the
            // gather ceiling above (review SEN-Q2): there the
            // WHOLE pattern stage is skipped -- pattern
            // exceptions included -- exactly like an over-long
            // URL (spec section 2.2), and the domain stage's
            // verdict stands.
            var blocksEvaluated = 0
            for (rule in if (ceilingHit) {
                emptyList()
            } else {
                candidates
            }) {
                if (!rule.exception) {
                    if (blocksEvaluated >= blockCandidateCap) continue
                    blocksEvaluated++
                }
                val target = if (rule.pattern.matchCase) url else lowerUrl
                if (!rule.pattern.matches(target, labelStarts)) continue
                val holds = rule.conditions?.holds(ctx, rule.exception)
                    ?: true
                if (!holds) continue
                if (rule.exception) {
                    if (rule.redirect != null) {
                        redirectException = true
                    } else if (rule.important) {
                        importantException = true
                    } else {
                        exception = true
                    }
                } else {
                    noteBlock(
                        BlockCand(rule.listIndex, rule.order, rule.redirect),
                        rule.important,
                    )
                }
            }
        }

        // -- Page-level exceptions (@@...$document). --
        if (request.pageHost != null) {
            var pageSuffix: String? = request.pageHost
            while (pageSuffix != null) {
                if (pageSuffix in set.pageExceptionsImportant) {
                    importantException = true
                }
                if (pageSuffix in set.pageExceptions) exception = true
                pageSuffix = parentSuffix(pageSuffix)
            }
        }

        if (importantException) return ALLOW
        val winner = importantBlock ?: run {
            if (exception) return ALLOW
            block
        } ?: return ALLOW
        return resolveBlock(set, winner, ctx, redirectException)
    }

    /** Turns the winning block into BLOCK or STUB, applying
     * the $redirect fallbacks (spec section 2.5). */
    private fun resolveBlock(
        set: FilterSet,
        winner: BlockCand,
        ctx: MatchContext,
        redirectException: Boolean,
    ): Decision {
        val listId = set.listIds.getOrNull(winner.listIndex)
        val redirect = winner.redirect
        if (redirect == null || redirectException) {
            return Decision(Verdict.BLOCK, listId, null)
        }
        val stub = redirect.stub
        if (stub != null && ctx.partyCandidates.size == 1 &&
            Party.THIRD in ctx.partyCandidates
        ) {
            return Decision(Verdict.STUB, listId, stub)
        }
        // The stand-in cannot be served (not in the catalog,
        // or not third-party): redirect= meant "replace, don't
        // block", redirect-rule= meant "block, replace if
        // possible".
        return if (redirect.mode == RedirectMode.REDIRECT) {
            ALLOW
        } else {
            Decision(Verdict.BLOCK, listId, null)
        }
    }

    /** "a.b.example.com" -> "b.example.com" -> ... -> null. */
    private fun parentSuffix(host: String): String? {
        val idx = host.indexOf('.')
        if (idx < 0 || idx == host.length - 1) return null
        return host.substring(idx + 1)
    }

    /** The URL's indexable tokens: alphanumeric runs of at
     * least CompiledPattern.MIN_TOKEN, lowercased. */
    fun urlTokens(lowerUrl: String): List<String> {
        // Distinct tokens, first-seen order (review PER-28):
        // a URL repeating one token must not rescan the same
        // index bucket per occurrence.
        val seen = LinkedHashSet<String>()
        var runStart = -1
        for (i in lowerUrl.indices) {
            if (lowerUrl[i].isLetterOrDigit()) {
                if (runStart < 0) runStart = i
            } else {
                if (runStart >= 0 && i - runStart >= CompiledPattern.MIN_TOKEN) {
                    seen.add(lowerUrl.substring(runStart, i))
                }
                runStart = -1
            }
        }
        if (runStart >= 0 &&
            lowerUrl.length - runStart >= CompiledPattern.MIN_TOKEN
        ) {
            seen.add(lowerUrl.substring(runStart))
        }
        return seen.toList()
    }

    /**
     * Estimates the resource kinds a request could be, from
     * its Accept header and the URL's extension. The estimate
     * is a CANDIDATE set on purpose (spec section 2.2): typed
     * block rules then apply only when every candidate fits,
     * so a wrong guess costs blocking power, never correctness
     * of the page. An empty estimate means "no information"
     * and yields every kind.
     */
    fun typeCandidates(accept: String?, url: String): Set<ResourceType> {
        val out = HashSet<ResourceType>()
        if (accept != null) {
            for (part in accept.split(',')) {
                val media = part.substringBefore(';').trim().lowercase()
                when {
                    media == "text/css" -> out.add(ResourceType.STYLESHEET)
                    media == "text/html" -> out.add(ResourceType.SUBDOCUMENT)
                    media.startsWith("image/") -> out.add(ResourceType.IMAGE)
                    media.startsWith("font/") -> out.add(ResourceType.FONT)
                    media.startsWith("audio/") || media.startsWith("video/") ->
                        out.add(ResourceType.MEDIA)
                    media == "application/json" || media == "text/plain" ->
                        out.add(ResourceType.XHR)
                    // "*/*" and friends carry no information.
                }
            }
        }
        val path = url.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        when (ext) {
            "js", "mjs" -> out.add(ResourceType.SCRIPT)
            "css" -> out.add(ResourceType.STYLESHEET)
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif",
            "bmp" -> out.add(ResourceType.IMAGE)
            "woff", "woff2", "ttf", "otf", "eot" -> out.add(ResourceType.FONT)
            "mp4", "webm", "mp3", "ogg", "ogv", "m4a", "m4v", "mov" ->
                out.add(ResourceType.MEDIA)
            "html", "htm" -> out.add(ResourceType.SUBDOCUMENT)
            "json" -> out.add(ResourceType.XHR)
            "swf" -> out.add(ResourceType.OBJECT)
        }
        return if (out.isEmpty()) ALL_TYPES else out
    }

    /** Every resource kind, shared: the "no information"
     * candidate set is built once, not per request. */
    private val ALL_TYPES: Set<ResourceType> = ResourceType.entries.toSet()

    /** Block candidates evaluated for one request before
     * the pattern stage stops blocking (exceptions are not
     * capped; review SEC-3 / SEC-22). */
    private const val MAX_CANDIDATES = 512

    /** Ceiling on gathered pattern candidates on the live
     * path; see the gather site. Sized from the compiler's
     * own bounds (review SEN-39): the unindexed bucket
     * (<= 500) plus about fourteen full token buckets
     * (256 each) of headroom, so ordinary ad URLs -- a
     * handful of common tokens -- stay well under it.
     * Bounds exception evaluation as well, since exceptions
     * are evaluated over exactly the gathered set. */
    private const val MAX_GATHERED_CANDIDATES = 4096

    /** How often the live gather ceiling has tripped in
     * this process (review SEN-39): the trip is a silent
     * pattern-stage skip, so it needs a counter. Atomic:
     * decide runs on many WebView threads at once (review
     * PER-38). The Android side installs
     * [gatherCeilingTripHook] to log trips (throttled at
     * the call site); tests read the counter directly. */
    val gatherCeilingTrips =
        java.util.concurrent.atomic.AtomicInteger(0)

    /** Optional trip observer (Android side: a gated debug
     * log line). Null in pure JVM use. */
    @Volatile
    var gatherCeilingTripHook: (() -> Unit)? = null

    /** DNS's own limits (RFC 1035): a host longer than this,
     * in either the request or the page, is not a real host
     * and the request passes through (review SEC-21). */
    private const val MAX_HOST_LENGTH = 253

    /** Plain domain rules carry no intra-list order. They
     * sort AFTER object rules of the same list: an object rule
     * for the same host is the more specific statement (it may
     * carry the redirect the plain form cannot), and both
     * attribute to the same list anyway. */
    private const val ORDER_PLAIN = Int.MAX_VALUE
}
