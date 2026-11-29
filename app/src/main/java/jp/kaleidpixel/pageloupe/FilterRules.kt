package jp.kaleidpixel.pageloupe

/**
 * The compiled rule model for ad blocking (spec
 * adblock-spec.md sections 2.2-2.3). Everything in this file is
 * pure and immutable: a [FilterSet] is built once (by
 * FilterSetCompiler, off the browsing path) and then read
 * concurrently from WebView's interception threads.
 */

/** The resource kinds a rule can condition on. Estimated from
 * the request at decision time (AdBlockPolicy); a rule that
 * names kinds outside the estimate simply does not apply. */
enum class ResourceType {
    SCRIPT, IMAGE, STYLESHEET, SUBDOCUMENT, XHR, FONT, MEDIA, OBJECT, PING, OTHER;

    companion object {
        /** The ABP option name for this kind, or null when the
         * name is an alias or unknown. */
        fun fromOption(name: String): ResourceType? = when (name) {
            "script" -> SCRIPT
            "image" -> IMAGE
            "stylesheet", "css" -> STYLESHEET
            "subdocument", "frame" -> SUBDOCUMENT
            "xmlhttprequest", "xhr" -> XHR
            "font" -> FONT
            "media" -> MEDIA
            "object", "object-subrequest" -> OBJECT
            "ping" -> PING
            "other" -> OTHER
            else -> null
        }
    }
}

enum class Party { FIRST, THIRD }

/**
 * The conditions a rule carries beyond its pattern. A null
 * field means "no condition on that axis". Evaluation has two
 * modes (spec section 2.2's candidate rule): a BLOCK rule's
 * conditions must hold for EVERY candidate the request could
 * be, an EXCEPTION rule's conditions need hold for only ONE --
 * so uncertainty always resolves toward not blocking.
 */
class RuleConditions(
    val party: Party? = null,
    val domainInclude: Set<String>? = null,
    val domainExclude: Set<String> = emptySet(),
    val typeInclude: Set<ResourceType>? = null,
    val typeExclude: Set<ResourceType> = emptySet(),
    val methodInclude: Set<String>? = null,
    val methodExclude: Set<String> = emptySet(),
    /** The parser's mark for a rule kept ONLY because its
     * $domain inclusion narrows it -- no specific literal,
     * no host anchor (review SEC-35). Such a rule matches
     * everything on its pages, so where no page is known
     * (the Service Worker path) its domain condition must
     * NOT hold, exactly like a $document exception: letting
     * it hold there would disarm blocking for every
     * SW-fetched request. */
    val domainOnlyScope: Boolean = false,
) {
    val isUnconditional: Boolean
        get() = party == null && domainInclude == null && domainExclude.isEmpty() &&
            typeInclude == null && typeExclude.isEmpty() &&
            methodInclude == null && methodExclude.isEmpty()

    private fun domainHolds(pageHost: String?, exception: Boolean): Boolean {
        // Without a known page (Service Worker path) a
        // domain condition cannot be evaluated. The candidate
        // rule (spec section 2.2) resolves uncertainty toward
        // not blocking: a BLOCK rule's condition then fails
        // (the rule cannot be confirmed), while an EXCEPTION
        // rule's condition counts as holding (one candidate --
        // "some page" -- satisfies it). Review SEN-15.
        if (pageHost == null) return exception && !domainOnlyScope
        if (domainInclude != null &&
            domainInclude.none { hostMatches(pageHost, it) }
        ) {
            return false
        }
        if (domainExclude.any { hostMatches(pageHost, it) }) return false
        return true
    }

    private fun methodHolds(method: String): Boolean {
        if (methodInclude != null && method !in methodInclude) return false
        if (method in methodExclude) return false
        return true
    }

    /** BLOCK mode: every candidate must satisfy the conditions. */
    fun holdsForAll(ctx: MatchContext): Boolean {
        if (party != null &&
            !(ctx.partyCandidates.size == 1 && party in ctx.partyCandidates)
        ) {
            return false
        }
        if ((domainInclude != null || domainExclude.isNotEmpty()) &&
            !domainHolds(ctx.pageHost, exception = false)
        ) {
            return false
        }
        if (!methodHolds(ctx.method)) return false
        if (typeInclude != null || typeExclude.isNotEmpty()) {
            for (t in ctx.typeCandidates) {
                if (typeInclude != null && t !in typeInclude) return false
                if (t in typeExclude) return false
            }
        }
        return true
    }

    /** EXCEPTION mode: one candidate satisfying them is enough. */
    fun holdsForAny(ctx: MatchContext): Boolean {
        if (party != null && party !in ctx.partyCandidates) return false
        if ((domainInclude != null || domainExclude.isNotEmpty()) &&
            !domainHolds(ctx.pageHost, exception = true)
        ) {
            return false
        }
        if (!methodHolds(ctx.method)) return false
        if (typeInclude != null || typeExclude.isNotEmpty()) {
            val any = ctx.typeCandidates.any { t ->
                (typeInclude == null || t in typeInclude) && t !in typeExclude
            }
            if (!any) return false
        }
        return true
    }

    fun holds(ctx: MatchContext, exception: Boolean): Boolean =
        if (exception) holdsForAny(ctx) else holdsForAll(ctx)

    companion object {
        /** [host] equals [suffix] or is a subdomain of it. */
        fun hostMatches(host: String, suffix: String): Boolean =
            host == suffix || host.endsWith(".$suffix")
    }
}

/** What a decision needs to know about the request. Party and
 * type are CANDIDATE sets because WebView cannot always pin
 * them down (spec section 2.2). */
class MatchContext(
    val pageHost: String?,
    val requestHost: String,
    val partyCandidates: Set<Party>,
    val typeCandidates: Set<ResourceType>,
    val method: String,
)

/** Whether a $redirect came as redirect= (the replacement IS
 * the block: unservable means let it through) or redirect-rule=
 * (an add-on to a block: unservable means a plain block). */
enum class RedirectMode { REDIRECT, REDIRECT_RULE }

class RedirectSpec(
    /** The built-in stand-in the resource name resolved to,
     * or null when the name is not in the catalog (the
     * decision then falls back per [RedirectMode]). The name
     * itself is deliberately not kept: nothing downstream
     * needs it, and an unbounded list-supplied string has no
     * place in the compiled form (review SEN-2). */
    val stub: StubKind?,
    val mode: RedirectMode,
)

/** The app-built-in empty stand-ins a $redirect may resolve to
 * (spec section 2.5). No surrogate scripts: nothing here
 * defines variables or functions in the page. */
enum class StubKind { JS, TEXT, CSS, HTML, GIF, PNG }

object StubCatalog {
    private val NAMES: Map<String, StubKind> = mapOf(
        // uBlock Origin resource names.
        "noop.js" to StubKind.JS,
        "noop.txt" to StubKind.TEXT,
        "noop.css" to StubKind.CSS,
        "noop.html" to StubKind.HTML,
        "noopframe.html" to StubKind.HTML,
        "1x1-transparent.gif" to StubKind.GIF,
        "1x1-transparent.png" to StubKind.PNG,
        "2x2-transparent.png" to StubKind.PNG,
        "3x2-transparent.png" to StubKind.PNG,
        "32x32-transparent.png" to StubKind.PNG,
        "transparent.gif" to StubKind.GIF,
        "transparent.png" to StubKind.PNG,
        "pixel.gif" to StubKind.GIF,
        "empty" to StubKind.TEXT,
        // Adblock Plus resource names.
        "blank-js" to StubKind.JS,
        "blank-text" to StubKind.TEXT,
        "blank-css" to StubKind.CSS,
        "blank-html" to StubKind.HTML,
        "1x1-transparent-gif" to StubKind.GIF,
        "1x1-transparent-png" to StubKind.PNG,
        "2x2-transparent-png" to StubKind.PNG,
        "3x2-transparent-png" to StubKind.PNG,
        "32x32-transparent-png" to StubKind.PNG,
    )

    fun kindFor(resourceName: String): StubKind? =
        NAMES[resourceName.lowercase()]

    fun contentType(kind: StubKind): String = when (kind) {
        StubKind.JS -> "text/javascript"
        StubKind.TEXT -> "text/plain"
        StubKind.CSS -> "text/css"
        StubKind.HTML -> "text/html"
        StubKind.GIF -> "image/gif"
        StubKind.PNG -> "image/png"
    }

    fun body(kind: StubKind): ByteArray = when (kind) {
        StubKind.JS, StubKind.TEXT, StubKind.CSS, StubKind.HTML -> ByteArray(0)
        StubKind.GIF -> TRANSPARENT_GIF
        StubKind.PNG -> TRANSPARENT_PNG
    }

    // The canonical 1x1 transparent images.
    private val TRANSPARENT_GIF = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x21, 0xF9.toByte(), 0x04, 0x01, 0x00, 0x00, 0x00, 0x00, 0x2C,
        0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02,
        0x02, 0x44, 0x01, 0x00, 0x3B,
    )
    private val TRANSPARENT_PNG = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
        0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
        0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
        0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(),
        0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
    )
}

/** A domain-form rule that carries conditions or a redirect
 * (unconditional ones live in FilterSet's packed map instead). */
class DomainRule(
    val hostSuffix: String,
    val conditions: RuleConditions?,
    val exception: Boolean,
    val important: Boolean,
    val redirect: RedirectSpec?,
    val listIndex: Int,
    val order: Int,
)

class PatternRule(
    val pattern: CompiledPattern,
    val conditions: RuleConditions?,
    val exception: Boolean,
    val important: Boolean,
    val redirect: RedirectSpec?,
    val listIndex: Int,
    val order: Int,
    /** Position in FilterSet.patterns; the match-time dedupe key. */
    val id: Int,
)

/**
 * An ABP pattern compiled into literal fragments. Matching
 * never backtracks: fragments are located left to right, each
 * at its first possible position, which is exact for this
 * fragment language (a later start for an earlier fragment can
 * never rescue a match a greedy pass missed, because fragments
 * have no alternation).
 *
 * Tokens: the pattern text split on '*'; inside a token, '^'
 * is a separator position (one separator character, or the end
 * of the string).
 */
class CompiledPattern(
    /** The pattern as written (post-parse, pre-normalization),
     * kept for $badfilter identity and diagnostics. */
    val source: String,
    /** Starts with ||: the match must begin at a host-label
     * boundary inside the URL's authority. */
    val hostAnchored: Boolean,
    /** Starts with a single |: the match must begin at the
     * string's first character. */
    val startAnchored: Boolean,
    /** Ends with |: the match must end at the string's last
     * character. */
    val endAnchored: Boolean,
    /** Segments split on '*'; each segment is a list of parts
     * where a null part is a separator position ('^'). */
    val segments: List<List<String?>>,
    val matchCase: Boolean,
) {
    /** The literal runs long enough to index by (lowercased:
     * index keys are always lowercase; verification applies
     * the rule's own case rule). */
    fun indexTokens(): List<String> {
        val out = ArrayList<String>()
        for (segment in segments) {
            for (part in segment) {
                if (part == null) continue
                var run = StringBuilder()
                fun flush() {
                    if (run.length >= MIN_TOKEN) out.add(run.toString())
                    run = StringBuilder()
                }
                for (c in part.lowercase()) {
                    if (c.isLetterOrDigit()) run.append(c) else flush()
                }
                flush()
            }
        }
        return out
    }

    /**
     * The token to index this rule under: the longest literal
     * run that is a WHOLE TOKEN in every URL the pattern can
     * match (review SEN-4). The URL side tokenizes on
     * non-alphanumerics, so a run qualifies only when both of
     * its sides are token boundaries in the match itself:
     * a non-alphanumeric inside the same literal, a '^'
     * separator part, the string start (start- or
     * host-anchored patterns), a host-label boundary, or the
     * string end (end-anchored patterns). A run touching a
     * '*' gap or an unanchored pattern edge can sit inside a
     * longer URL token ("/adserver*" matching "/adserver2/")
     * and would never be proposed as a candidate -- the rule
     * would silently never fire. Runs that are common URL
     * furniture (http, www, com, ...) are skipped as well
     * (review SEC-11): a bucket keyed by them is a bucket of
     * everything. Null when no run qualifies; the rule then
     * goes to the unindexed bucket (capped) or is dropped at
     * parse time when it also lacks an anchor.
     */
    fun indexToken(): String? {
        var best: String? = null
        for ((segIdx, segment) in segments.withIndex()) {
            for ((partIdx, part) in segment.withIndex()) {
                if (part == null) continue
                val lower = part.lowercase()
                var runStart = -1
                fun flush(end: Int) {
                    if (runStart >= 0 && end - runStart >= MIN_TOKEN) {
                        val run = lower.substring(runStart, end)
                        val leftOk = runStart > 0 ||
                            leftIsBoundary(segIdx, partIdx)
                        val rightOk = end < lower.length ||
                            rightIsBoundary(segIdx, partIdx)
                        if (leftOk && rightOk && run !in STOP_TOKENS &&
                            (best == null || run.length > best!!.length)
                        ) {
                            best = run
                        }
                    }
                    runStart = -1
                }
                for (i in lower.indices) {
                    if (lower[i].isLetterOrDigit()) {
                        if (runStart < 0) runStart = i
                    } else {
                        flush(i)
                    }
                }
                flush(lower.length)
            }
        }
        return best
    }

    /** Whether the pattern contains at least one literal run
     * that is specific to it: long enough to index by length
     * and not one of the common URL-furniture tokens. Such a
     * rule is worth keeping even when no run is boundary-safe
     * for the token index (review SEN-21): it goes to the
     * capped unindexed bucket instead of being dropped as
     * "too broad" -- it is not broad, merely unindexable. */
    fun hasSpecificRun(): Boolean =
        indexTokens().any { it !in STOP_TOKENS }

    /** Whether a run starting at this part's first character
     * is preceded by a token boundary in every match. */
    private fun leftIsBoundary(segIdx: Int, partIdx: Int): Boolean = when {
        // A literal part after the first is preceded by a
        // '^' separator part within its segment.
        partIdx > 0 -> true
        // The first part of a later segment is preceded by a
        // '*' gap: the character before it in the URL is
        // arbitrary, so no boundary is guaranteed.
        segIdx > 0 -> false
        // The pattern's very start: a boundary only when the
        // match is pinned to the string start or to a host
        // label boundary (preceded by '.' or "://").
        else -> startAnchored || hostAnchored
    }

    /** Whether a run ending at this part's last character is
     * followed by a token boundary in every match. */
    private fun rightIsBoundary(segIdx: Int, partIdx: Int): Boolean = when {
        // Followed by a '^' separator part within the segment.
        partIdx < segments[segIdx].size - 1 -> true
        // The last part of a non-final segment is followed by
        // a '*' gap: no boundary guaranteed.
        segIdx < segments.size - 1 -> false
        // The pattern's very end: a boundary only when the
        // match is pinned to the string end.
        else -> endAnchored
    }

    /**
     * Whether this pattern matches [url]. The caller passes
     * the URL lowercased unless [matchCase] is set, in which
     * case the URL as-is. URLs longer than the spec cap are
     * not pattern-matched at all (the caller enforces it).
     * [labelStarts] lets a caller that matches many patterns
     * against one URL compute the host-label starts once
     * (review PER-5); it is only consulted for host-anchored
     * patterns.
     */
    fun matches(url: String, labelStarts: List<Int>? = null): Boolean {
        if (segments.isEmpty()) return false
        val first = segments[0]
        return when {
            startAnchored -> {
                val end = matchSegmentAt(url, 0, first)
                end >= 0 && matchRest(url, 1, end)
            }
            hostAnchored -> {
                (labelStarts ?: hostLabelStarts(url)).any { start ->
                    val end = matchSegmentAt(url, start, first)
                    end >= 0 && matchRest(url, 1, end)
                }
            }
            else -> matchUnanchored(url)
        }
    }

    /** Unanchored: the first segment is located at its first
     * occurrence and the rest must follow from there. There
     * is deliberately no retry at later occurrences (spec
     * section 2.2's backtrack-free matcher; review PER-3):
     * segments have fixed length given a start, so the first
     * occurrence also ends earliest, and a later start could
     * only matter for pathological '^' placements -- the
     * bounded exception is the end-anchored tail below. */
    private fun matchUnanchored(url: String): Boolean {
        val m = findSegment(url, segments[0], 0) ?: return false
        return matchRest(url, 1, m.second)
    }

    /** Matches segments[segIndex..] in order at or after
     * [pos], across '*' gaps. The last segment must end at
     * the string end when [endAnchored] is set; its start is
     * tried at a bounded number of occurrences, because a
     * segment ending in '^' has two possible end positions
     * and the first occurrence need not be the one that
     * reaches the string end. */
    private fun matchRest(url: String, segIndex: Int, pos: Int): Boolean {
        var p = pos
        for (i in segIndex until segments.size) {
            val last = i == segments.size - 1
            if (last && endAnchored) {
                var from = p
                var attempts = 0
                while (attempts < MAX_END_ANCHOR_ATTEMPTS) {
                    val m = findSegment(url, segments[i], from)
                        ?: return false
                    if (m.second == url.length) return true
                    from = m.first + 1
                    attempts++
                }
                return false
            }
            val m = findSegment(url, segments[i], p) ?: return false
            p = m.second
        }
        return !endAnchored || p == url.length
    }

    /** The first match of [segment] at or after [from], as
     * (start, end), or null. Candidate starts come from the
     * segment's first literal part; leading separator parts
     * each consume exactly one character before it (a
     * separator cannot match empty-handed before a literal,
     * because the literal itself needs a character there). */
    private fun findSegment(
        url: String,
        segment: List<String?>,
        from: Int,
    ): Pair<Int, Int>? {
        val firstLitIdx = segment.indexOfFirst { it != null }
        if (firstLitIdx < 0) {
            var p = from
            while (p <= url.length) {
                val end = matchSegmentAt(url, p, segment)
                if (end >= 0) return p to end
                p++
            }
            return null
        }
        val firstLit = segment[firstLitIdx]!!
        var searchFrom = from
        while (true) {
            val idx = url.indexOf(firstLit, searchFrom)
            if (idx < 0) return null
            val start = idx - firstLitIdx
            if (start >= from) {
                val end = matchSegmentAt(url, start, segment)
                if (end >= 0) return start to end
            }
            searchFrom = idx + 1
        }
    }

    /** Matches one segment exactly at [pos]; returns the end
     * position or -1. A separator part matches one separator
     * character, or nothing at the very end of the string. */
    private fun matchSegmentAt(url: String, pos: Int, segment: List<String?>): Int {
        var p = pos
        for (part in segment) {
            if (part == null) {
                if (p == url.length) {
                    // Separator at end of string: matches,
                    // consumes nothing.
                } else if (isSeparator(url[p])) {
                    p++
                } else {
                    return -1
                }
            } else {
                if (!url.startsWith(part, p)) return -1
                p += part.length
            }
        }
        return p
    }

    companion object {
        /** Runs shorter than this are too common to index by. */
        const val MIN_TOKEN = 3

        /** Occurrences of the final segment tried for an
         * end-anchored pattern (see matchRest). */
        private const val MAX_END_ANCHOR_ATTEMPTS = 4

        /** Runs that appear in nearly every URL; indexing by
         * them would bucket the world (review SEC-11). */
        private val STOP_TOKENS = setOf(
            "http", "https", "www", "com", "net", "org", "edu",
            "gov", "html", "htm", "php", "asp", "aspx", "jsp",
            "cgi", "index",
        )

        /** ABP separator: anything that is not a letter, digit,
         * or one of _ - . % (and the end of the string, handled
         * by the matcher). */
        fun isSeparator(c: Char): Boolean =
            !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')

        /** The positions inside [url]'s authority where a host
         * label begins: just after "://" and after each '.'
         * within the authority. */
        fun hostLabelStarts(url: String): List<Int> {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return emptyList()
            val hostStart = schemeEnd + 3
            var hostEnd = url.length
            for (i in hostStart until url.length) {
                val c = url[i]
                if (c == '/' || c == '?' || c == '#' || c == ':') { hostEnd = i; break }
            }
            val out = ArrayList<Int>()
            out.add(hostStart)
            for (i in hostStart until hostEnd) {
                if (url[i] == '.') out.add(i + 1)
            }
            return out
        }

        /**
         * Compiles [pattern] (the part of a rule before its
         * options). Returns null for a pattern this engine
         * refuses (a regular expression, or over the length
         * cap).
         */
        fun compile(pattern: String, matchCase: Boolean): CompiledPattern? {
            if (pattern.length > MAX_PATTERN_LENGTH) return null
            if (pattern.length >= 2 && pattern.first() == '/' &&
                pattern.last() == '/'
            ) {
                return null // Regular expression rule: dropped.
            }
            var body = pattern
            var hostAnchored = false
            var startAnchored = false
            var endAnchored = false
            when {
                body.startsWith("||") -> { hostAnchored = true; body = body.substring(2) }
                body.startsWith("|") -> { startAnchored = true; body = body.substring(1) }
            }
            if (body.endsWith("|") && body.isNotEmpty()) {
                endAnchored = true
                body = body.dropLast(1)
            }
            val segments = body.split('*').map { segment ->
                segment.split('^').flatMapIndexed { idx, piece ->
                    val parts = ArrayList<String?>()
                    if (idx > 0) parts.add(null)
                    if (piece.isNotEmpty()) {
                        parts.add(if (matchCase) piece else piece.lowercase())
                    }
                    parts
                }
            }
            return CompiledPattern(
                source = pattern,
                hostAnchored = hostAnchored,
                startAnchored = startAnchored,
                endAnchored = endAnchored,
                segments = segments,
                matchCase = matchCase,
            )
        }

        const val MAX_PATTERN_LENGTH = 512
        const val MAX_URL_LENGTH = 8192
    }
}

/**
 * The merged, immutable rule set the policy decides against.
 * Unconditional domain rules live in two packed maps, one for
 * blocks and one for exceptions (a host can sit in both: an
 * exception in one list and a block in another are separate
 * facts the priority table weighs). The packed Int per host
 * suffix is (listIndex + 1) << 1 | important. Conditional or
 * redirect-carrying domain rules and all pattern rules are
 * objects.
 */
class FilterSet(
    val domainBlockPlain: Map<String, Int>,
    val domainAllowPlain: Map<String, Int>,
    val domainConditional: Map<String, List<DomainRule>>,
    val patterns: List<PatternRule>,
    val patternIndex: Map<String, List<PatternRule>>,
    val unindexedPatterns: List<PatternRule>,
    /** @@...$document host suffixes: a page-level exception. */
    val pageExceptions: Set<String>,
    /** @@...$document,important host suffixes: these sit in
     * the top priority class with the other important
     * exceptions. */
    val pageExceptionsImportant: Set<String>,
    /** Index into this list is the rules' listIndex. */
    val listIds: List<String>,
) {
    val ruleCount: Int
        get() = domainBlockPlain.size + domainAllowPlain.size +
            domainConditional.values.sumOf { it.size } + patterns.size

    companion object {
        fun packDomain(important: Boolean, listIndex: Int): Int =
            ((listIndex + 1) shl 1) or (if (important) 1 else 0)

        fun packedImportant(packed: Int): Boolean = packed and 1 != 0
        fun packedListIndex(packed: Int): Int = (packed shr 1) - 1

        val EMPTY = FilterSet(
            emptyMap(), emptyMap(), emptyMap(), emptyList(), emptyMap(),
            emptyList(), emptySet(), emptySet(), emptyList(),
        )
    }
}
