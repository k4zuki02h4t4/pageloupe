package jp.kaleidpixel.pageloupe

import java.net.URI

/**
 * Resolves `!#include` directives in a fetched filter list
 * (spec adblock-spec.md section 3.4, "include の解決";
 * owner decision 2026-11-29). Some lists are shells whose
 * whole body lives in sibling files (RU AdList,
 * PersianBlocker); without resolution they parse to zero
 * rules while the UI shows them on.
 *
 * The rules, deliberately minimal:
 * - Only includes inside `!#if` sections that are ACTIVE
 *   are followed. Section tracking and condition
 *   evaluation are the parser's own
 *   ([FilterListParser.SectionTracker] /
 *   [FilterListParser.evalCondition]), shared verbatim,
 *   and lines longer than the parser's line cap are never
 *   directives, exactly as in the parser. Includes in
 *   inactive sections are left in place; the parser drops
 *   them with the section, and no request is made.
 * - A reference is resolved against the URL of the file
 *   that contains it and must stay on the root list's
 *   scheme and host -- the distributor the user consented
 *   to. "Host" is the project's usual notion
 *   ([PageFeaturePolicy.hostOf], the same one consent and
 *   redirect checks use; it does not distinguish ports).
 *   Anything else fails the whole list: a silently
 *   partial list is exactly the failure mode this exists
 *   to avoid.
 * - Resolution has NO depth or count cap (owner
 *   decision). Each distinct URL is expanded once, so
 *   cycles and repeated references terminate. The bounds
 *   are totals only: the tree's decoded bytes may not
 *   exceed [TOTAL_BYTE_BUDGET] (the cap a single list
 *   lives under), and the tree must finish within
 *   [TREE_BUDGET_MS] -- a failure bound for pathological
 *   trees of tiny files, not a limit any real list
 *   approaches.
 * - An included file must be section-balanced: a stray
 *   !#else / !#endif, or a section left open at its end,
 *   would act on the PARENT's sections in the merged
 *   text the parser reads, so it fails the list instead.
 * - Expansion is iterative (an explicit frame stack), so
 *   chain depth costs heap, never call stack.
 * - Any failure (fetch, validation, budget, balance)
 *   throws [IncludeException]; the caller treats it
 *   exactly like a fetch failure and keeps the previous
 *   version.
 *
 * Pure and JVM-testable: the actual fetching is injected
 * as [fetchText], which must throw on any failure and
 * return the decoded body otherwise.
 */
object FilterIncludeResolver {

    class IncludeException(message: String) : Exception(message)

    /** Total decoded bytes for one list's whole include
     * tree. Mirrors AdBlockFetcher's per-list cap: an
     * include tree is one list, so it lives under the
     * same budget as one list. */
    const val TOTAL_BYTE_BUDGET = 12 * 1024 * 1024

    /** Wall-clock budget for one list's whole tree. Each
     * fetch has its own deadline in the fetcher; this one
     * bounds the SUM, so a chain of tiny files cannot hold
     * an update open indefinitely. */
    const val TREE_BUDGET_MS = 300_000L

    private const val INCLUDE_PREFIX = "!#include"

    /**
     * Returns [rootText] with every active include replaced
     * by the (recursively resolved) content of its target.
     * [rootUrl] is the URL [rootText] was fetched from.
     */
    fun resolve(
        rootUrl: String,
        rootText: String,
        fetchText: (String) -> String,
        byteBudget: Int = TOTAL_BYTE_BUDGET,
        deadlineNanos: Long =
            System.nanoTime() + TREE_BUDGET_MS * 1_000_000L,
    ): String {
        if (!rootText.contains(INCLUDE_PREFIX)) return rootText
        val rootHost = PageFeaturePolicy.hostOf(rootUrl)
            ?: throw IncludeException("list URL has no host")
        val state = State(rootHost, fetchText, byteBudget, deadlineNanos)
        state.addBytes(rootText)
        return state.expand(rootUrl, rootText)
    }

    /** True when [text] holds at least one include inside
     * an active section. The engine records this fact per
     * list (from the freshly fetched ROOT text) and stops
     * sending conditional requests for such lists: a 304
     * on the root cannot vouch for include targets. */
    fun containsActiveInclude(text: String): Boolean {
        if (!text.contains(INCLUDE_PREFIX)) return false
        val sections = FilterListParser.SectionTracker()
        for (raw in text.lineSequence()) {
            if (raw.length > FilterListParser.MAX_LINE_LENGTH) continue
            val line = raw.trim()
            if (sections.accept(line)) continue
            if (line.startsWith(INCLUDE_PREFIX) && sections.active) {
                return true
            }
        }
        return false
    }

    /** UTF-8 byte count without materializing the bytes
     * (an unpaired surrogate counts as the 3-byte
     * replacement the encoder would emit). Internal: the
     * engine compares it against a stored file's length
     * before paying for a full read. */
    internal fun utf8Length(s: String): Int {
        var n = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c < '\u0080' -> n += 1
                c < '\u0800' -> n += 2
                c.isHighSurrogate() && i + 1 < s.length &&
                    s[i + 1].isLowSurrogate() -> {
                    n += 4
                    i++
                }
                else -> n += 3
            }
            i++
        }
        return n
    }

    private class Frame(
        val baseUrl: String,
        val lines: Iterator<String>,
        val sections: FilterListParser.SectionTracker,
        val isRoot: Boolean,
    )

    private class State(
        private val rootHost: String,
        private val fetchText: (String) -> String,
        private val byteBudget: Int,
        private val deadlineNanos: Long,
    ) {
        private val expanded = HashSet<String>()
        private var totalBytes = 0

        fun addBytes(text: String) {
            totalBytes += utf8Length(text)
            if (totalBytes > byteBudget) {
                throw IncludeException("include tree exceeds the size cap")
            }
        }

        fun expand(rootUrl: String, rootText: String): String {
            expanded.add(rootUrl)
            val out = StringBuilder(rootText.length)
            var wroteLine = false
            fun emit(raw: String) {
                if (wroteLine) out.append('\n')
                wroteLine = true
                out.append(raw)
            }
            val stack = ArrayDeque<Frame>()
            stack.addLast(
                Frame(
                    rootUrl,
                    rootText.lineSequence().iterator(),
                    FilterListParser.SectionTracker(),
                    isRoot = true,
                ),
            )
            while (stack.isNotEmpty()) {
                val frame = stack.last()
                if (!frame.lines.hasNext()) {
                    stack.removeLast()
                    if (!frame.isRoot &&
                        (frame.sections.depth != 0 ||
                            frame.sections.underflowed)
                    ) {
                        throw IncludeException(
                            "included file has unbalanced sections",
                        )
                    }
                    continue
                }
                val raw = frame.lines.next()
                if (raw.length > FilterListParser.MAX_LINE_LENGTH) {
                    // The parser drops such lines before any
                    // directive handling; they are content
                    // here too, never directives.
                    emit(raw)
                    continue
                }
                val line = raw.trim()
                when {
                    frame.sections.accept(line) -> emit(raw)
                    line.startsWith(INCLUDE_PREFIX) &&
                        frame.sections.active -> {
                        val target = resolveTarget(frame.baseUrl, line)
                        if (target in expanded) {
                            // Already expanded once: a cycle
                            // or a repeated reference. Emits
                            // nothing; the content is in the
                            // merged text from its first site.
                            continue
                        }
                        if (System.nanoTime() - deadlineNanos > 0) {
                            throw IncludeException(
                                "include tree exceeded its time budget",
                            )
                        }
                        val sub = try {
                            fetchText(target)
                        } catch (e: Exception) {
                            throw IncludeException(
                                "include fetch failed: " +
                                    e.javaClass.simpleName,
                            )
                        }
                        addBytes(sub)
                        expanded.add(target)
                        stack.addLast(
                            Frame(
                                target,
                                sub.lineSequence().iterator(),
                                FilterListParser.SectionTracker(),
                                isRoot = false,
                            ),
                        )
                    }
                    else -> emit(raw)
                }
            }
            return out.toString()
        }

        /** Resolves one include reference against the URL
         * of the file containing it and validates the
         * result against the root distributor. */
        private fun resolveTarget(baseUrl: String, line: String): String {
            val ref = line.removePrefix(INCLUDE_PREFIX).trim()
            if (ref.isEmpty() || ref.any { it.isWhitespace() }) {
                throw IncludeException("malformed include reference")
            }
            val resolved = try {
                URI(baseUrl).resolve(ref).normalize()
            } catch (e: Exception) {
                throw IncludeException("unresolvable include reference")
            }
            if (!resolved.scheme.equals("https", ignoreCase = true)) {
                throw IncludeException("include leaves https")
            }
            val host = PageFeaturePolicy.hostOf(resolved.toString())
            if (host == null || host != rootHost) {
                throw IncludeException("include leaves the distributor host")
            }
            return resolved.toString()
        }
    }
}
