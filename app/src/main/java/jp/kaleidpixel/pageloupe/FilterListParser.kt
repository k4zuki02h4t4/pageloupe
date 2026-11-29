package jp.kaleidpixel.pageloupe

/**
 * Parses one ABP-format (or hosts-format) filter list into
 * the intermediate rule model, applying spec adblock-spec.md
 * section 2.3's take-in range and section 3.4's validation.
 * Pure: the PublicSuffixList is injected, progress is reported
 * through a callback (the first-run dialog shows line-based
 * progress), and nothing here touches I/O.
 *
 * What a line can become:
 * - a domain rule (||host^ or a hosts entry),
 * - a pattern rule (compiled by CompiledPattern),
 * - a page exception (@@...$document with a domain pattern),
 * - a $badfilter body (returned separately; the compiler
 *   removes matching rules),
 * - a counted drop. Every drop has a reason in [Stats],
 *   because "how much of each list survives" is a spec-level
 *   surface (settings shows the counts).
 */
/** A set that accepts and discards: lets one parse path
 * serve both key-collecting and key-free parses. */
private class DiscardingSet : AbstractMutableSet<String>() {
    override val size: Int get() = 0
    override fun add(element: String): Boolean = false
    override fun iterator(): MutableIterator<String> =
        mutableListOf<String>().iterator()
}

class FilterListParser(private val psl: PublicSuffixList) {

    class Stats {
        var totalLines = 0
        var comments = 0
        var takenExact = 0
        var takenApproximate = 0
        var pageExceptions = 0
        var badfilters = 0
        var droppedRegex = 0
        var droppedUnknownOption = 0
        var droppedOptionClass = 0
        var droppedCosmetic = 0
        var droppedScriptlet = 0
        var droppedPublicSuffix = 0
        var droppedTooBroad = 0
        var droppedPatternTooLong = 0
        var droppedInvalid = 0
        var droppedInclude = 0
        var droppedConditional = 0
        var cosmeticSiteSpecific = 0
        var cosmeticGeneric = 0
        var cosmeticHas = 0
        /** Distinct hosts named by site-specific cosmetic
         * rules (a stage-2 sizing signal, spec section 9). */
        var cosmeticHosts = 0

        val taken: Int get() = takenExact + takenApproximate
        val dropped: Int
            get() = droppedRegex + droppedUnknownOption + droppedOptionClass +
                droppedCosmetic + droppedScriptlet + droppedPublicSuffix +
                droppedTooBroad + droppedPatternTooLong + droppedInvalid +
                droppedInclude + droppedConditional
    }

    class ParsedRule(
        /** Canonical identity, for $badfilter matching and
         * the update-overlap guard. */
        val key: String,
        val domainHost: String?,
        val pattern: CompiledPattern?,
        val conditions: RuleConditions?,
        val exception: Boolean,
        val important: Boolean,
        val redirect: RedirectSpec?,
    )

    class Result(
        val rules: List<ParsedRule>,
        val pageExceptions: Set<String>,
        val pageExceptionsImportant: Set<String>,
        val badfilterKeys: Set<String>,
        val ruleKeys: Set<String>,
        val stats: Stats,
        val expiresDays: Int?,
        val title: String?,
        /** True when the input crossed a hard size cap (line
         * count or rule count): the materialized rules are a
         * PREFIX of the list, and the compiler rejects the
         * list whole rather than adopt a truncation (spec
         * section 3.4's "rejected whole, never truncated"). */
        val overflowed: Boolean,
        /** Canonical key of each page exception, by host, so
         * the compiler can apply $badfilter bodies (including
         * ones from other lists) to page exceptions too
         * (review SEC-24). */
        val pageExceptionKeys: Map<String, String> = emptyMap(),
    )

    /**
     * Tracks !#if / !#else / !#endif nesting over one
     * text stream, evaluating conditions with
     * [evalCondition]. The parser and the include
     * resolver share this single machine so their
     * notion of which sections are active can never
     * drift apart (review round 1, SEN-4 / SEC-4).
     */
    internal class SectionTracker {
        private class Section(
            val active: Boolean,
            val interpretable: Boolean,
        )

        private val stack = ArrayDeque<Section>()

        /** Open sections that are NOT active. Kept as a
         * count so [active] is O(1): the parser asks on
         * every content line, and a scan per line makes
         * deeply nested input quadratic (review round 2,
         * PER-9). */
        private var inactiveCount = 0

        /** True when every open section is active. */
        val active: Boolean get() = inactiveCount == 0

        /** Open sections right now. */
        val depth: Int get() = stack.size

        private fun push(section: Section) {
            if (!section.active) inactiveCount++
            stack.addLast(section)
        }

        private fun pop(): Section? {
            val top = stack.removeLastOrNull() ?: return null
            if (!top.active) inactiveCount--
            return top
        }

        /** Set when a !#else / !#endif arrived with no
         * open section. The parser treats that as a
         * no-op; the include resolver fails an included
         * file over it, because in the merged text the
         * stray directive would pop a PARENT section. */
        var underflowed: Boolean = false
            private set

        /**
         * Feeds one trimmed line. Returns true when the
         * line was a section directive and has been
         * consumed into the stack.
         */
        fun accept(line: String): Boolean = when {
            line.startsWith("!#if") -> {
                val value = evalCondition(
                    line.removePrefix("!#if").trim(),
                )
                push(
                    Section(
                        active = value == true,
                        interpretable = value != null,
                    ),
                )
                true
            }
            line.startsWith("!#else") -> {
                val top = pop()
                if (top == null) {
                    underflowed = true
                } else {
                    push(
                        Section(
                            active = !top.active &&
                                top.interpretable,
                            interpretable = top.interpretable,
                        ),
                    )
                }
                true
            }
            line.startsWith("!#endif") -> {
                if (pop() == null) {
                    underflowed = true
                }
                true
            }
            else -> false
        }
    }

    fun parse(
        text: String,
        collectRuleKeys: Boolean = true,
        onProgress: (Int) -> Unit = {},
    ): Result {
        val stats = Stats()
        val rules = ArrayList<ParsedRule>()
        // Page exceptions keep their canonical key alongside
        // the host so $badfilter can cancel them (SEC-24).
        val pageExceptions = LinkedHashMap<String, String>()
        val pageExceptionsImportant = LinkedHashMap<String, String>()
        val badfilterKeys = HashSet<String>()
        // Stored-text parses (engine recompiles) skip the key
        // set: the sudden-change guard reads keys of FETCHED
        // texts only, and the set holds one string per rule
        // (review PER-18).
        val ruleKeys: MutableSet<String> =
            if (collectRuleKeys) HashSet() else DiscardingSet()
        val cosmeticHosts = HashSet<String>()
        var expiresDays: Int? = null
        var title: String? = null
        val sections = SectionTracker()

        // Hard input caps, enforced WHILE parsing (review
        // SEN-3 / PER-2): the fetcher's byte cap alone leaves
        // a 12 MiB file of tiny lines free to materialize
        // unbounded rule objects before the compiler's caps
        // ever run, and a single multi-megabyte line makes
        // the option splitter quadratic. Overlong lines are
        // dropped singly; crossing the line or rule cap marks
        // the whole list overflowed. Lines are consumed as a
        // lazy sequence (review PER-18): split() would
        // materialize up to the 2M-line cap as a List before
        // the first line is even looked at.
        var overflowed = false
        var lineCount = 0
        for (rawLine in text.lineSequence()) {
            val index = lineCount++
            if (index % 2000 == 1999) onProgress(index + 1)
            if (index >= MAX_LINES) {
                overflowed = true
                break
            }
            if (rawLine.length > MAX_LINE_LENGTH) {
                stats.totalLines++
                stats.droppedInvalid++
                continue
            }
            val line = rawLine.trim()
            stats.totalLines++
            if (line.isEmpty()) continue
            if (rules.size >= MAX_RULES_PER_LIST &&
                !line.startsWith("!") && !line.startsWith("[") &&
                !isCosmeticLine(line)
            ) {
                // Another network line past the cap: stop
                // materializing; the list is rejected whole
                // downstream. (Trailing comments and cosmetic
                // lines do not trigger this -- they add no
                // rules.)
                overflowed = true
                break
            }
            if (line.startsWith("!#")) {
                handleDirective(line, sections, stats)
                continue
            }
            if (!sections.active) {
                stats.droppedConditional++
                continue
            }
            if (line.startsWith("!") || line.startsWith("[")) {
                stats.comments++
                if (line.startsWith("!")) {
                    if (expiresDays == null) {
                        expiresDays = parseExpires(line)
                    }
                    if (title == null && line.startsWith("! Title:")) {
                        title = line.removePrefix("! Title:").trim()
                            .take(128).ifEmpty { null }
                    }
                }
                continue
            }
            // Cosmetic and scriptlet lines never become
            // network rules; they are counted (with the
            // stage-2 breakdown) and dropped whole, so a
            // cosmetic exception can never leak into the
            // network layer as an allow rule.
            if (isCosmeticLine(line)) {
                countCosmetic(line, stats, cosmeticHosts)
                continue
            }
            parseNetworkLine(
                line, stats, rules, pageExceptions, pageExceptionsImportant,
                badfilterKeys, ruleKeys,
            )
        }
        onProgress(lineCount)
        stats.cosmeticHosts = cosmeticHosts.size
        // Same-list $badfilter cancels page exceptions here;
        // the compiler applies other lists' bodies through
        // pageExceptionKeys.
        val keptExceptions = pageExceptions.filterValues {
            it !in badfilterKeys
        }
        val keptExceptionsImportant = pageExceptionsImportant.filterValues {
            it !in badfilterKeys
        }
        val exceptionKeys = HashMap<String, String>()
        for ((host, key) in keptExceptions) exceptionKeys[host] = key
        for ((host, key) in keptExceptionsImportant) {
            exceptionKeys[host] = key
        }
        return Result(
            rules, keptExceptions.keys.toSet(),
            keptExceptionsImportant.keys.toSet(), badfilterKeys,
            ruleKeys, stats, expiresDays, title, overflowed,
            exceptionKeys,
        )
    }

    // -- Directives (!#if / !#else / !#endif / !#include) ----

    private fun handleDirective(
        line: String,
        sections: SectionTracker,
        stats: Stats,
    ) {
        when {
            line.startsWith("!#include") -> stats.droppedInclude++
            sections.accept(line) -> Unit
            else -> stats.comments++
        }
    }

    // -- Cosmetic lines ---------------------------------------

    private fun isCosmeticLine(line: String): Boolean =
        line.contains("##") || line.contains("#@#") ||
            line.contains("#$#") || line.contains("#%#") ||
            line.contains("#?#")

    private fun countCosmetic(
        line: String,
        stats: Stats,
        cosmeticHosts: MutableSet<String>,
    ) {
        if (line.contains("#%#") || line.contains("+js(")) {
            stats.droppedScriptlet++
            return
        }
        stats.droppedCosmetic++
        val marker = COSMETIC_MARKERS.firstOrNull { line.contains(it) } ?: return
        val domainPart = line.substringBefore(marker)
        val selector = line.substringAfter(marker)
        if (selector.contains(":has(") || selector.contains(":-abp-has(")) {
            stats.cosmeticHas++
        }
        if (domainPart.isEmpty() || domainPart.startsWith("~")) {
            stats.cosmeticGeneric++
        } else {
            stats.cosmeticSiteSpecific++
            domainPart.split(',').map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("~") }
                .forEach { cosmeticHosts.add(it.lowercase()) }
        }
    }

    // -- Network lines ----------------------------------------

    private fun parseNetworkLine(
        line: String,
        stats: Stats,
        rules: MutableList<ParsedRule>,
        pageExceptions: MutableMap<String, String>,
        pageExceptionsImportant: MutableMap<String, String>,
        badfilterKeys: MutableSet<String>,
        ruleKeys: MutableSet<String>,
    ) {
        var body = line
        val exception = body.startsWith("@@")
        if (exception) body = body.substring(2)

        // Hosts-file forms (no options, no exception marker):
        // "0.0.0.0 host" or a bare host name. A trailing
        // " # comment" is stripped first.
        if (!exception && !body.contains('$') && !body.contains('|') &&
            !body.contains('*') && !body.contains('^') && !body.contains('/')
        ) {
            val host = hostsEntryHost(body.substringBefore(" #"))
            if (host != null) {
                addDomainRule(
                    host, null, exception = false, important = false,
                    redirect = null, keyBody = "||$host^",
                    stats = stats, rules = rules, ruleKeys = ruleKeys,
                )
                return
            }
        }

        val split = splitOptions(body)
        val patternText = split.first
        val options = split.second
        var conditions = OptionWork()
        if (options != null) {
            val outcome = readOptions(options, conditions, stats, exception)
            if (outcome == ReadOutcome.DROP) return
        }
        if (conditions.cosmeticOption) {
            // $elemhide and friends on a network line: the
            // line is a cosmetic directive, never a network
            // exception (spec section 2.3).
            stats.droppedCosmetic++
            return
        }
        val key = canonicalKey(exception, patternText, options)
        if (conditions.badfilter) {
            // $badfilter is read BEFORE the $document branch
            // (review SEC-24): a body cancelling a page
            // exception must not itself be registered AS a
            // page exception.
            badfilterKeys.add(key)
            stats.badfilters++
            return
        }
        if (conditions.documentOption) {
            if (!exception) {
                stats.droppedOptionClass++
                return
            }
            // A $document exception carrying other narrowing
            // options is dropped whole (review SEC-24):
            // honoring only the $document part would widen a
            // scoped exception into a blanket one, the same
            // failure spec section 2.3 forbids for unknown
            // options.
            val narrowed = conditions.partyThird != null ||
                conditions.domainInclude.isNotEmpty() ||
                conditions.domainExclude.isNotEmpty() ||
                conditions.typeInclude.isNotEmpty() ||
                conditions.typeExclude.isNotEmpty() ||
                conditions.methodInclude.isNotEmpty() ||
                conditions.methodExclude.isNotEmpty() ||
                conditions.redirect != null
            if (narrowed) {
                stats.droppedOptionClass++
                return
            }
            val host = domainFormHost(patternText)
            if (host == null) {
                stats.droppedInvalid++
                return
            }
            if (psl.isPublicSuffix(host)) {
                stats.droppedPublicSuffix++
                return
            }
            if (conditions.important) {
                pageExceptionsImportant[host] = key
            } else {
                pageExceptions[host] = key
            }
            stats.pageExceptions++
            return
        }
        val cond = conditions.toConditions()
        val domainHost = domainFormHost(patternText)
        if (domainHost != null) {
            addDomainRule(
                domainHost, cond, exception, conditions.important,
                conditions.redirect, key, stats, rules, ruleKeys,
            )
            return
        }
        if (patternText.isEmpty()) {
            stats.droppedInvalid++
            return
        }
        if (patternText.length >= 2 && patternText.first() == '/' &&
            patternText.last() == '/'
        ) {
            stats.droppedRegex++
            return
        }
        val compiled = CompiledPattern.compile(patternText, conditions.matchCase)
        if (compiled == null) {
            if (patternText.length > CompiledPattern.MAX_PATTERN_LENGTH) {
                stats.droppedPatternTooLong++
            } else {
                stats.droppedRegex++
            }
            return
        }
        var domainOnlyScope = false
        if (compiled.indexToken() == null) {
            // Not soundly indexable. The rule is still kept
            // when it is specific or narrowed (review SEN-21 /
            // SEC-23): a host anchor pins it to one host,
            // conditions are checked before the pattern match,
            // and a specific literal run ("/adserver",
            // "*banner*") goes to the compiler's capped
            // unindexed bucket. What is dropped as too broad
            // is only a line with none of those -- nothing but
            // common URL furniture ("|https://",
            // "@@|https://$important") -- which would match
            // nearly every request and, as an exception,
            // silently disarm every other list.
            // "Narrowed" means the rule cannot match
            // everything (review SEC-28 / SEC-32): a $domain
            // inclusion naming at least one non-public-suffix
            // host, or a host anchor over a complete host
            // that is not itself a public suffix. Party /
            // type / method conditions alone, an anchor over
            // an empty host (||*), and an anchor over a bare
            // suffix (||com^...) do not narrow: || matching
            // starts at ANY label boundary, so those reach
            // every host under the suffix.
            val domainNarrows =
                cond?.domainInclude?.any {
                    !psl.isPublicSuffix(it)
                } == true
            val anchorNarrows =
                hostAnchorHost(patternText)?.let {
                    !psl.isPublicSuffix(it)
                } == true
            val narrowed = domainNarrows || anchorNarrows
            if (!narrowed && !compiled.hasSpecificRun()) {
                stats.droppedTooBroad++
                return
            }
            // Kept by the $domain component ALONE (review
            // SEC-36): the mark below uses the same
            // definition of "anchored" as the keep decision
            // -- an anchor over a public suffix does not
            // narrow, so it does not count as anchored here
            // either.
            if (domainNarrows && !anchorNarrows &&
                !compiled.hasSpecificRun()
            ) {
                domainOnlyScope = true
            }
        }
        // A rule kept ONLY because its $domain inclusion
        // narrows it -- no specific literal, no host anchor --
        // matches everything on its pages, so it carries the
        // domain-only mark: where no page is known (the
        // Service Worker path) its domain condition must not
        // hold, like a $document exception (review SEC-35).
        val effectiveCond = if (cond != null && domainOnlyScope) {
            RuleConditions(
                party = cond.party,
                domainInclude = cond.domainInclude,
                domainExclude = cond.domainExclude,
                typeInclude = cond.typeInclude,
                typeExclude = cond.typeExclude,
                methodInclude = cond.methodInclude,
                methodExclude = cond.methodExclude,
                domainOnlyScope = true,
            )
        } else {
            cond
        }
        rules.add(
            ParsedRule(
                key, null, compiled, effectiveCond, exception,
                conditions.important, conditions.redirect,
            ),
        )
        ruleKeys.add(key)
        if (cond == null && conditions.redirect == null) {
            stats.takenExact++
        } else {
            stats.takenApproximate++
        }
    }

    private fun addDomainRule(
        host: String,
        conditions: RuleConditions?,
        exception: Boolean,
        important: Boolean,
        redirect: RedirectSpec?,
        keyBody: String,
        stats: Stats,
        rules: MutableList<ParsedRule>,
        ruleKeys: MutableSet<String>,
    ) {
        if (!isValidHost(host)) {
            stats.droppedInvalid++
            return
        }
        if (psl.isPublicSuffix(host)) {
            stats.droppedPublicSuffix++
            return
        }
        rules.add(
            ParsedRule(
                keyBody, host, null, conditions, exception, important, redirect,
            ),
        )
        ruleKeys.add(keyBody)
        if (conditions == null && redirect == null) {
            stats.takenExact++
        } else {
            stats.takenApproximate++
        }
    }

    /** The host of a ||host^ pattern, or null when the pattern
     * is not in exact domain form. */
    private fun domainFormHost(patternText: String): String? {
        if (!patternText.startsWith("||") || !patternText.endsWith("^")) {
            return null
        }
        val host = patternText.substring(2, patternText.length - 1)
        if (host.isEmpty() || host.any {
                it == '*' || it == '/' || it == '|' || it == '^' || it == '$'
            }
        ) {
            return null
        }
        return host.lowercase()
    }

    private fun hostsEntryHost(body: String): String? {
        val parts = body.split(WHITESPACE).filter { it.isNotEmpty() }
        val host = when {
            parts.size == 2 && isIpv4(parts[0]) -> parts[1].lowercase()
            parts.size == 1 -> parts[0].lowercase()
            else -> return null
        }
        // A bare token is a hosts entry only if it looks like
        // a host name (has a dot, valid characters).
        if (!host.contains('.')) return null
        return host.takeIf { isValidHost(it) }
    }

    private fun isIpv4(s: String): Boolean {
        val parts = s.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.length <= 3 && it.all { c -> c.isDigit() }
        }
    }

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.startsWith('.') || host.endsWith('.') ||
            host.startsWith('-') || host.endsWith('-')
        ) {
            return false
        }
        return host.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    // -- Options ----------------------------------------------

    private enum class ReadOutcome { OK, DROP }

    private class OptionWork {
        var partyThird: Boolean? = null
        var partyConflict = false
        val domainInclude = LinkedHashSet<String>()
        val domainExclude = LinkedHashSet<String>()
        var domainStar = false
        val typeInclude = LinkedHashSet<ResourceType>()
        val typeExclude = LinkedHashSet<ResourceType>()
        val methodInclude = LinkedHashSet<String>()
        val methodExclude = LinkedHashSet<String>()
        var matchCase = false
        var important = false
        var badfilter = false
        var redirect: RedirectSpec? = null
        var redirectSeen = false
        var documentOption = false
        var cosmeticOption = false

        fun toConditions(): RuleConditions? {
            val party = when (partyThird) {
                true -> Party.THIRD
                false -> Party.FIRST
                null -> null
            }
            val c = RuleConditions(
                party = party,
                domainInclude = domainInclude.ifEmpty { null },
                domainExclude = domainExclude,
                typeInclude = typeInclude.ifEmpty { null },
                typeExclude = typeExclude,
                methodInclude = methodInclude.ifEmpty { null },
                methodExclude = methodExclude,
            )
            return if (c.isUnconditional) null else c
        }
    }

    /**
     * Splits a rule body into pattern and option list. The
     * options begin at the first '$' whose tail parses as an
     * option list (ABP's own reading); a '$' that does not
     * start a parseable tail stays part of the pattern. Only
     * the first few '$' positions are tried (review SEN-3):
     * each attempt copies and splits the tail, so a line of
     * nothing but '$' signs would otherwise cost quadratic
     * time and hold the update lock forever. A real rule's
     * options start at its first or second '$'.
     */
    private fun splitOptions(body: String): Pair<String, List<String>?> {
        var idx = body.indexOf('$')
        var attempts = 0
        while (idx >= 0 && attempts < MAX_OPTION_SPLIT_ATTEMPTS) {
            attempts++
            val tail = body.substring(idx + 1)
            val parsed = parseOptionTail(tail)
            if (parsed != null) return body.substring(0, idx) to parsed
            idx = body.indexOf('$', idx + 1)
        }
        return body to null
    }

    /** The complete host a ||-anchored pattern names, or
     * null when it names none. Complete means the host is
     * TERMINATED -- by a separator, a slash, or the end
     * anchor -- and is a valid host shape: an unterminated
     * fragment ("||ad", "||a*...") is a prefix that matches
     * at any label boundary, not a host (review SEC-34 /
     * SEN-45). */
    private fun hostAnchorHost(patternText: String): String? {
        if (!patternText.startsWith("||")) return null
        val rest = patternText.substring(2)
        val cut = rest.indexOfFirst {
            it == '^' || it == '/' || it == '*'
        }
        val host = when {
            cut >= 0 && rest[cut] == '*' -> return null
            cut >= 0 -> rest.substring(0, cut)
            rest.endsWith("|") -> rest.dropLast(1)
            else -> return null
        }.lowercase()
        if (!isValidHost(host)) return null
        return host
    }

    /** Parses "name=value,~name,..." into raw option strings;
     * null when the tail is not option-shaped at all. */
    private fun parseOptionTail(tail: String): List<String>? {
        if (tail.isEmpty()) return null
        val parts = tail.split(',')
        for (part in parts) {
            val name = part.substringBefore('=').removePrefix("~")
            if (name.isEmpty() || name.length > 24 ||
                !name.all { it.isLetterOrDigit() || it == '-' || it == '_' }
            ) {
                return null
            }
        }
        return parts
    }

    private fun readOptions(
        options: List<String>,
        work: OptionWork,
        stats: Stats,
        exception: Boolean,
    ): ReadOutcome {
        for (raw in options) {
            val negated = raw.startsWith("~")
            val opt = if (negated) raw.substring(1) else raw
            val name = opt.substringBefore('=').lowercase()
            val value = if (opt.contains('=')) {
                opt.substringAfter('=')
            } else {
                null
            }
            // A '~' on an option whose negation has no meaning
            // in this engine must not be silently ignored --
            // ignored, $~document became a page exception and
            // $~important an important rule, the opposite of
            // the writer's intent (review SEC-10). Negation is
            // meaningful only for the party options and for
            // resource-type names (handled in their branches);
            // anywhere else the line is dropped whole.
            if (negated && name !in NEGATABLE_OPTIONS &&
                ResourceType.fromOption(name) == null
            ) {
                stats.droppedInvalid++
                return ReadOutcome.DROP
            }
            when (name) {
                "third-party", "3p" -> {
                    // $third-party sets THIRD, $~third-party
                    // sets FIRST.
                    if (!setParty(work, third = !negated)) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                }
                "1p" -> {
                    // $1p sets FIRST; $~1p is its negation and
                    // sets THIRD (review SEN-15: the negation
                    // was previously ignored, inverting the
                    // rule's meaning).
                    if (!setParty(work, third = negated)) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                }
                "domain", "from" -> {
                    if (value == null ||
                        value.length > MAX_OPTION_VALUE_LENGTH
                    ) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                    val entries = value.split('|')
                    if (entries.size > MAX_DOMAIN_ENTRIES) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                    for (entry in entries) {
                        val e = entry.trim().lowercase()
                        if (e.isEmpty()) continue
                        if (e.contains('*')) work.domainStar = true
                        if (e.startsWith("~")) {
                            work.domainExclude.add(e.substring(1))
                        } else {
                            work.domainInclude.add(e)
                        }
                    }
                }
                "match-case" -> work.matchCase = true
                "important" -> work.important = true
                "badfilter" -> work.badfilter = true
                "redirect", "redirect-rule" -> {
                    if (work.redirectSeen) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                    if (value == null) {
                        // A bare $redirect-rule on an EXCEPTION
                        // is uBlock Origin's redirect canceller:
                        // it names no resource because it only
                        // negates other rules' redirects. Any
                        // other valueless form is malformed.
                        if (name == "redirect-rule" && exception) {
                            work.redirectSeen = true
                            work.redirect = RedirectSpec(
                                stub = null,
                                mode = RedirectMode.REDIRECT_RULE,
                            )
                        } else {
                            stats.droppedInvalid++
                            return ReadOutcome.DROP
                        }
                    } else if (value.length > MAX_OPTION_VALUE_LENGTH) {
                        // An unbounded list-supplied value has
                        // no place in the compiled form
                        // (review SEN-2).
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    } else {
                        work.redirectSeen = true
                        work.redirect = RedirectSpec(
                            stub = StubCatalog.kindFor(value),
                            mode = if (name == "redirect") {
                                RedirectMode.REDIRECT
                            } else {
                                RedirectMode.REDIRECT_RULE
                            },
                        )
                    }
                }
                "rewrite" -> {
                    if (value == null || !value.startsWith("abp-resource:") ||
                        value.length > MAX_OPTION_VALUE_LENGTH ||
                        work.redirectSeen
                    ) {
                        stats.droppedOptionClass++
                        return ReadOutcome.DROP
                    }
                    work.redirectSeen = true
                    val resource = value.removePrefix("abp-resource:")
                    work.redirect = RedirectSpec(
                        stub = StubCatalog.kindFor(resource),
                        mode = RedirectMode.REDIRECT,
                    )
                }
                "method" -> {
                    if (value == null ||
                        value.length > MAX_OPTION_VALUE_LENGTH
                    ) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                    for (entry in value.split('|')) {
                        val e = entry.trim().uppercase()
                        if (e.isEmpty()) continue
                        if (e.startsWith("~")) {
                            work.methodExclude.add(e.substring(1))
                        } else {
                            work.methodInclude.add(e)
                        }
                    }
                }
                "type", "cpt" -> {
                    if (value == null) {
                        stats.droppedInvalid++
                        return ReadOutcome.DROP
                    }
                    for (entry in value.split('|')) {
                        val e = entry.trim().lowercase()
                        if (e.isEmpty()) continue
                        val typeName = e.removePrefix("~")
                        val type = ResourceType.fromOption(typeName)
                        if (type == null) {
                            stats.droppedUnknownOption++
                            return ReadOutcome.DROP
                        }
                        if (e.startsWith("~")) {
                            work.typeExclude.add(type)
                        } else {
                            work.typeInclude.add(type)
                        }
                    }
                }
                "document", "doc" -> work.documentOption = true
                "elemhide", "ehide", "specifichide", "shide",
                "generichide", "ghide" -> work.cosmeticOption = true
                "csp", "removeparam", "header", "websocket",
                "popup", "webrtc" -> {
                    // Option classes whose semantics this
                    // engine cannot honor (spec section 2.3):
                    // the whole line is dropped rather than
                    // widened by ignoring them.
                    stats.droppedOptionClass++
                    return ReadOutcome.DROP
                }
                "collapse" -> Unit // Display hint only; ignoring
                // it cannot widen the rule.
                else -> {
                    val type = ResourceType.fromOption(name)
                    if (type != null) {
                        if (negated) {
                            work.typeExclude.add(type)
                        } else {
                            work.typeInclude.add(type)
                        }
                    } else {
                        stats.droppedUnknownOption++
                        return ReadOutcome.DROP
                    }
                }
            }
        }
        if (work.partyConflict || work.domainStar) {
            stats.droppedInvalid++
            return ReadOutcome.DROP
        }
        return ReadOutcome.OK
    }

    /** False when the line contradicts an earlier party
     * option ($third-party together with $~third-party). */
    private fun setParty(work: OptionWork, third: Boolean): Boolean {
        val current = work.partyThird
        if (current != null && current != third) {
            work.partyConflict = true
            return false
        }
        work.partyThird = third
        return true
    }

    /** Canonical rule identity: exception marker + pattern +
     * sorted options (minus $badfilter itself). */
    private fun canonicalKey(
        exception: Boolean,
        patternText: String,
        options: List<String>?,
    ): String {
        val opts = options
            ?.filter { it.substringBefore('=').removePrefix("~") != "badfilter" }
            ?.sorted()
            ?.joinToString(",")
        return buildString {
            if (exception) append("@@")
            append(patternText)
            if (!opts.isNullOrEmpty()) {
                append('$')
                append(opts)
            }
        }
    }

    /** The fetch interval from the list's own header,
     * clamped to 1..7 days (spec section 3.2). Only a line
     * that IS an Expires header counts (review SEN-15): any
     * comment mentioning "3 days" must not set the interval. */
    private fun parseExpires(line: String): Int? {
        if (!line.startsWith("! Expires:", ignoreCase = true)) return null
        val m = EXPIRES_VALUE.find(line) ?: return null
        val n = m.groupValues[1].toIntOrNull() ?: return null
        val days = if (m.groupValues[2] == "day") n else (n + 23) / 24
        return days.coerceIn(1, 7)
    }

    companion object {

        /**
         * Evaluates a !#if condition over the small environment
         * this app can state truthfully. Returns null when the
         * condition names anything unknown: the section is then
         * dropped whole (spec section 3.4) rather than guessed at.
         * Grammar: identifiers, !, &&, ||, parentheses.
         * Conditions longer than [MAX_CONDITION_LENGTH] are
         * uninterpretable by fiat: the recursive evaluator's
         * depth grows with the input, and a hostile line of
         * nested negations must not be able to exhaust the
         * stack (review round 1, SEC-3). No real list comes
         * anywhere near the cap.
         */
        internal fun evalCondition(condition: String): Boolean? {
            if (condition.length > MAX_CONDITION_LENGTH) return null
            val tokens = ArrayList<String>()
            var i = 0
            while (i < condition.length) {
                val c = condition[i]
                when {
                    c.isWhitespace() -> i++
                    condition.startsWith("&&", i) -> { tokens.add("&&"); i += 2 }
                    condition.startsWith("||", i) -> { tokens.add("||"); i += 2 }
                    c == '!' || c == '(' || c == ')' -> { tokens.add(c.toString()); i++ }
                    c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' -> {
                        var j = i
                        while (j < condition.length &&
                            (condition[j].isLetterOrDigit() || condition[j] == '_' ||
                                condition[j] == '-' || condition[j] == '.')
                        ) {
                            j++
                        }
                        tokens.add(condition.substring(i, j))
                        i = j
                    }
                    else -> return null
                }
            }
            if (tokens.isEmpty()) return null
            val parser = ConditionParser(tokens)
            val result = parser.parseOr() ?: return null
            return if (parser.atEnd()) result else null
        }

        /** Recursive-descent evaluator for !#if conditions (a
         * class because the grammar's functions are mutually
         * recursive). Null from any level means "uninterpretable"
         * and drops the whole section. */
        private class ConditionParser(private val tokens: List<String>) {
            private var pos = 0

            fun atEnd(): Boolean = pos == tokens.size

            private fun peek(): String? = tokens.getOrNull(pos)

            fun parseOr(): Boolean? {
                var v = parseAnd() ?: return null
                while (peek() == "||") {
                    pos++
                    val r = parseAnd() ?: return null
                    v = v || r
                }
                return v
            }

            private fun parseAnd(): Boolean? {
                var v = parsePrimary() ?: return null
                while (peek() == "&&") {
                    pos++
                    val r = parsePrimary() ?: return null
                    v = v && r
                }
                return v
            }

            private fun parsePrimary(): Boolean? {
                return when (val t = peek()) {
                    "(" -> {
                        pos++
                        val v = parseOr() ?: return null
                        if (peek() != ")") return null
                        pos++
                        v
                    }
                    "!" -> {
                        pos++
                        val v = parsePrimary() ?: return null
                        !v
                    }
                    null, "&&", "||", ")" -> null
                    else -> {
                        pos++
                        ENV[t] ?: return null
                    }
                }
            }
        }
        /** One line longer than this is dropped singly: a
         * legitimate rule (pattern cap 512, bounded option
         * values) never approaches it. Internal so the
         * include resolver can mirror the parser exactly:
         * an overlong line is never a directive. */
        internal const val MAX_LINE_LENGTH = 16_384

        /** !#if conditions longer than this are
         * uninterpretable (see evalCondition). */
        private const val MAX_CONDITION_LENGTH = 256

        /** Total lines per list; beyond it the list is
         * overflowed (rejected whole). */
        private const val MAX_LINES = 2_000_000

        /** Rules materialized from ONE list; a list past it
         * is rejected whole rather than adopted truncated. */
        private const val MAX_RULES_PER_LIST = 300_000

        private const val MAX_OPTION_SPLIT_ATTEMPTS = 8

        /** $redirect / $domain / $method values longer than
         * this drop their line. */
        private const val MAX_OPTION_VALUE_LENGTH = 2_048

        /** $domain entries per rule (the compiled form's set
         * caps sit far above this). */
        private const val MAX_DOMAIN_ENTRIES = 256

        /** Option names whose '~' carries meaning. */
        private val NEGATABLE_OPTIONS = setOf("third-party", "3p", "1p")

        private val WHITESPACE = Regex("\\s+")
        private val EXPIRES_VALUE = Regex("""(\d+)\s*(day|hour)""")

        private val COSMETIC_MARKERS = listOf("#@#", "#?#", "#$#", "##")

        /** The !#if environment this app can state truthfully. */
        private val ENV: Map<String, Boolean> = mapOf(
            "env_mobile" to true,
            "env_desktop" to false,
            "env_chromium" to true,
            "env_edge" to false,
            "env_firefox" to false,
            "env_safari" to false,
            "ext_ublock" to false,
            "ext_adguard" to false,
            "ext_abp" to false,
            "adguard" to false,
            "cap_html_filtering" to false,
            "cap_inject_css" to false,
            "cap_redirect" to true,
            "cap_use_mp4" to false,
        )
    }
}
