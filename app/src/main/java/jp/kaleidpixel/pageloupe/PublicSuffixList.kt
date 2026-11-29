package jp.kaleidpixel.pageloupe

import java.io.ByteArrayInputStream
import java.io.DataInputStream

/**
 * The Public Suffix List, bundled with the app (spec
 * adblock-spec.md section 2.4) and updated only with app
 * updates, never by the list-update job: the job must not gain
 * a new unsigned data source. Source data is MPL-2.0
 * (publicsuffix.org); app/make_psl_bin.py compiles it into the
 * bundled binary form and docs/dependencies.md records the
 * version.
 *
 * The list answers the two questions ad blocking needs:
 * whether a host IS a public suffix (a rule pointing at one is
 * far too broad and is dropped at compile time), and the
 * registrable domain of a host (the "same site" unit the
 * $third-party decision and the stub scope compare). The
 * prevailing-rule algorithm is the one publicsuffix.org
 * specifies: an exception rule wins over everything; otherwise
 * the longest matching rule (exact or wildcard) is the public
 * suffix; if nothing matches, the rightmost label is.
 *
 * Pure and immutable after construction; hosts are expected
 * already lowercased (callers normalize). IP literals and
 * single-label hosts are their own site unit.
 */
class PublicSuffixList private constructor(
    private val exact: Set<String>,
    private val wildcard: Set<String>,
    private val exception: Set<String>,
) {

    /** True when [host] itself is a public suffix (or a single
     * label, which the implicit "*" rule makes one). */
    fun isPublicSuffix(host: String): Boolean {
        if (host.isEmpty()) return false
        // A malformed host (an empty label anywhere) counts
        // as suffix-side (review SEC-34): the implicit '*'
        // rule would otherwise resolve its public suffix to
        // the empty label and let the shape slip through
        // guards that ask this question.
        if (host.startsWith('.') || host.endsWith('.') ||
            host.contains("..")
        ) {
            return true
        }
        if (!host.contains('.')) return true
        return publicSuffix(host) == host
    }

    /**
     * The public suffix of [host]: the part below which names
     * are registrable by unrelated parties ("co.jp" for
     * "www.example.co.jp"). Null for an empty host.
     *
     * Candidates are substrings taken at label boundaries
     * (one substring per candidate), not split-and-rejoined
     * label lists: this runs on the request path, and the
     * join form built a quadratic pile of intermediate
     * strings per call (review PER-5).
     */
    fun publicSuffix(host: String): String? {
        if (host.isEmpty()) return null
        if (isIpLiteral(host)) return host
        // Label start offsets, plus the end as a sentinel.
        val starts = ArrayList<Int>()
        starts.add(0)
        for (i in host.indices) {
            if (host[i] == '.') starts.add(i + 1)
        }
        // Exception rules prevail: the suffix is the rule minus
        // its leftmost label.
        for (s in starts.indices) {
            val candidate = host.substring(starts[s])
            if (candidate in exception) {
                return if (s + 1 < starts.size) {
                    host.substring(starts[s + 1])
                } else {
                    candidate
                }
            }
        }
        // Longest matching exact or wildcard rule wins.
        for (s in starts.indices) {
            val candidate = host.substring(starts[s])
            if (candidate in exact) return candidate
            if (s + 1 < starts.size) {
                val wild = host.substring(starts[s + 1])
                if (wild in wildcard) return candidate
            }
        }
        // Implicit "*" rule: the rightmost label.
        return host.substring(starts.last())
    }

    /**
     * The registrable domain ("example.co.jp" for
     * "www.example.co.jp"): the public suffix plus one label.
     * A host that IS a public suffix is its own registrable
     * domain, as are IP literals and single-label hosts.
     */
    fun registrableDomain(host: String): String {
        if (host.isEmpty()) return host
        if (isIpLiteral(host)) return host
        val suffix = publicSuffix(host) ?: return host
        if (suffix == host) return host
        // The suffix occupies the host's tail; the registrable
        // domain adds the one label in front of it.
        val suffixStart = host.length - suffix.length
        if (suffixStart <= 0) return host
        val labelStart = host.lastIndexOf('.', suffixStart - 2) + 1
        return host.substring(labelStart)
    }

    /** Same site = same registrable domain. */
    fun sameSite(a: String, b: String): Boolean =
        a == b || registrableDomain(a) == registrableDomain(b)

    companion object {
        /** An empty list: every registrable domain degrades
         * to "last two labels" through the implicit rule.
         * Returned when the bundled data fails to parse; the
         * engine treats that as a failed load and keeps the
         * whole feature OFF rather than decide with a
         * degraded list (review SEC-8). */
        val EMPTY: PublicSuffixList =
            PublicSuffixList(emptySet(), emptySet(), emptySet())

        private fun isIpLiteral(host: String): Boolean {
            // IPv6 literals arrive bracketed or bare; either way
            // a ':' gives them away. IPv4 is four numeric labels.
            if (host.contains(':')) return true
            val parts = host.split('.')
            return parts.size == 4 && parts.all {
                it.isNotEmpty() && it.length <= 3 && it.all { c -> c.isDigit() }
            }
        }

        /**
         * Parses the bundled binary form (see
         * app/make_psl_bin.py for the format). Throws on a
         * malformed input; the caller treats that as "no PSL"
         * and ad blocking stays off rather than guessing.
         */
        fun parse(bytes: ByteArray): PublicSuffixList {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val magic = ByteArray(4)
            input.readFully(magic)
            require(String(magic, Charsets.US_ASCII) == "PSL1") { "bad psl magic" }
            fun section(): Set<String> {
                val count = input.readInt()
                require(count in 0..100_000) { "bad psl count" }
                val set = HashSet<String>(count)
                repeat(count) {
                    val len = input.readUnsignedShort()
                    val data = ByteArray(len)
                    input.readFully(data)
                    set.add(String(data, Charsets.UTF_8))
                }
                return set
            }
            return PublicSuffixList(section(), section(), section())
        }
    }
}
