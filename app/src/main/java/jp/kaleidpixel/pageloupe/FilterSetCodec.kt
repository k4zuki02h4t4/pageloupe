package jp.kaleidpixel.pageloupe

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The compiled on-disk form of a [FilterSet] (spec
 * adblock-spec.md section 3.5): startup reads this and never
 * parses list text. The format carries a version; a mismatch
 * makes [read] return null and the engine rebuilds the set
 * from the kept raw list texts, without fetching (until
 * then, requests pass through).
 *
 * Patterns are stored as their source text and recompiled on
 * load -- the compiled form is a deterministic function of the
 * source, and recompiling ten thousand short patterns is far
 * cheaper than serializing their fragment trees. The token
 * index is likewise rebuilt on load; the stored rules are
 * already cap-filtered, so the rebuild reproduces the
 * compiled set exactly.
 */
object FilterSetCodec {

    /** Version 2 dropped the $redirect resource NAME from
     * the stored form (only the resolved stub kind is kept;
     * review SEN-2). Version 3 adds the conditions'
     * domain-only-scope mark (review SEC-35). An older file
     * reads as null and the set is rebuilt from the kept
     * raw texts. */
    const val FORMAT_VERSION = 3
    private const val MAGIC = "PLF1"

    fun write(set: FilterSet): ByteArray {
        // The writer enforces every bound the reader checks
        // (review SEC-20): a set the reader would refuse --
        // e.g. more than 1024 conditional rules on one host
        // suffix -- must fail HERE, as an update failure with
        // the previous set kept, not be written successfully
        // and then read back as null on every startup.
        require(set.listIds.size <= 1024) { "too many lists" }
        require(set.domainConditional.size <=
            FilterSetCompiler.MAX_TOTAL_RULES) { "too many suffixes" }
        for ((_, rules) in set.domainConditional) {
            require(
                rules.size <=
                    FilterSetCompiler.MAX_CONDITIONAL_PER_SUFFIX,
            ) { "too many rules per suffix" }
        }
        require(set.patterns.size <=
            FilterSetCompiler.MAX_TOTAL_RULES) { "too many patterns" }
        val buffer = ByteArrayOutputStream()
        val out = DataOutputStream(buffer)
        out.writeBytes(MAGIC)
        out.writeInt(FORMAT_VERSION)
        out.writeInt(set.listIds.size)
        for (id in set.listIds) out.writeUTF(id)
        writePackedMap(out, set.domainBlockPlain)
        writePackedMap(out, set.domainAllowPlain)
        out.writeInt(set.domainConditional.size)
        for ((suffix, rules) in set.domainConditional) {
            out.writeUTF(suffix)
            out.writeInt(rules.size)
            for (rule in rules) {
                writeConditions(out, rule.conditions)
                out.writeBoolean(rule.exception)
                out.writeBoolean(rule.important)
                writeRedirect(out, rule.redirect)
                out.writeInt(rule.listIndex)
                out.writeInt(rule.order)
            }
        }
        out.writeInt(set.patterns.size)
        for (rule in set.patterns) {
            out.writeUTF(rule.pattern.source)
            out.writeBoolean(rule.pattern.matchCase)
            writeConditions(out, rule.conditions)
            out.writeBoolean(rule.exception)
            out.writeBoolean(rule.important)
            writeRedirect(out, rule.redirect)
            out.writeInt(rule.listIndex)
            out.writeInt(rule.order)
        }
        writeStringSet(out, set.pageExceptions)
        writeStringSet(out, set.pageExceptionsImportant)
        out.flush()
        return buffer.toByteArray()
    }

    /** Null on any malformation or version mismatch: the
     * engine then rebuilds the set from the kept raw texts
     * (no fetch) on its next update. */
    fun read(bytes: ByteArray): FilterSet? {
        return try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val magic = ByteArray(4)
            input.readFully(magic)
            if (String(magic, Charsets.US_ASCII) != MAGIC) return null
            if (input.readInt() != FORMAT_VERSION) return null
            val listIdCount = input.readInt()
            if (listIdCount !in 0..1024) return null
            val listIds = List(listIdCount) { input.readUTF() }
            val domainBlockPlain = readPackedMap(input)
            val domainAllowPlain = readPackedMap(input)
            val condCount = input.readInt()
            if (condCount !in 0..FilterSetCompiler.MAX_TOTAL_RULES) return null
            val domainConditional = LinkedHashMap<String, List<DomainRule>>()
            repeat(condCount) {
                val suffix = input.readUTF()
                val ruleCount = input.readInt()
                if (ruleCount !in
                    0..FilterSetCompiler.MAX_CONDITIONAL_PER_SUFFIX
                ) {
                    return null
                }
                val rules = ArrayList<DomainRule>(ruleCount)
                repeat(ruleCount) {
                    val conditions = readConditions(input)
                    val exception = input.readBoolean()
                    val important = input.readBoolean()
                    val redirect = readRedirect(input)
                    val listIndex = input.readInt()
                    val order = input.readInt()
                    rules.add(
                        DomainRule(
                            suffix, conditions, exception, important,
                            redirect, listIndex, order,
                        ),
                    )
                }
                domainConditional[suffix] = rules
            }
            val patternCount = input.readInt()
            if (patternCount !in 0..FilterSetCompiler.MAX_TOTAL_RULES) {
                return null
            }
            val rawPatterns = ArrayList<PatternRule>(patternCount)
            repeat(patternCount) {
                val source = input.readUTF()
                val matchCase = input.readBoolean()
                val compiled = CompiledPattern.compile(source, matchCase)
                    ?: return null
                val conditions = readConditions(input)
                val exception = input.readBoolean()
                val important = input.readBoolean()
                val redirect = readRedirect(input)
                val listIndex = input.readInt()
                val order = input.readInt()
                rawPatterns.add(
                    PatternRule(
                        compiled, conditions, exception, important,
                        redirect, listIndex, order, id = rawPatterns.size,
                    ),
                )
            }
            val pageExceptions = readStringSet(input)
            val pageExceptionsImportant = readStringSet(input)
            // Rebuild the token index exactly as the compiler
            // did (the stored rules are already cap-filtered).
            val index = HashMap<String, MutableList<PatternRule>>()
            val unindexed = ArrayList<PatternRule>()
            for (rule in rawPatterns) {
                val token = rule.pattern.indexToken()
                if (token == null) {
                    unindexed.add(rule)
                } else {
                    index.getOrPut(token) { ArrayList() }.add(rule)
                }
            }
            FilterSet(
                domainBlockPlain = domainBlockPlain,
                domainAllowPlain = domainAllowPlain,
                domainConditional = domainConditional,
                patterns = rawPatterns,
                patternIndex = index,
                unindexedPatterns = unindexed,
                pageExceptions = pageExceptions,
                pageExceptionsImportant = pageExceptionsImportant,
                listIds = listIds,
            )
        } catch (e: Exception) {
            null
        }
    }

    // -- Pieces -------------------------------------------------

    private fun writePackedMap(out: DataOutputStream, map: Map<String, Int>) {
        out.writeInt(map.size)
        for ((host, packed) in map) {
            out.writeUTF(host)
            out.writeInt(packed)
        }
    }

    private fun readPackedMap(input: DataInputStream): Map<String, Int> {
        val count = input.readInt()
        require(count in 0..FilterSetCompiler.MAX_TOTAL_RULES) {
            "packed map count"
        }
        val map = LinkedHashMap<String, Int>(count)
        repeat(count) {
            val host = input.readUTF()
            map[host] = input.readInt()
        }
        return map
    }

    private fun writeStringSet(out: DataOutputStream, set: Set<String>) {
        // The write side enforces the same caps the read side
        // checks (review SEN-2): a set the reader would refuse
        // must fail HERE, inside the update's failure
        // handling, not strand the file unreadable.
        require(set.size <= FilterSetCompiler.MAX_TOTAL_RULES) {
            "string set too large to store"
        }
        out.writeInt(set.size)
        for (s in set) out.writeUTF(s)
    }

    private fun readStringSet(input: DataInputStream): Set<String> {
        val count = input.readInt()
        require(count in 0..FilterSetCompiler.MAX_TOTAL_RULES) {
            "string set count"
        }
        val set = HashSet<String>(count)
        repeat(count) { set.add(input.readUTF()) }
        return set
    }

    private fun writeConditions(out: DataOutputStream, c: RuleConditions?) {
        out.writeBoolean(c != null)
        if (c == null) return
        out.writeByte(
            when (c.party) {
                null -> -1
                Party.FIRST -> 0
                Party.THIRD -> 1
            },
        )
        writeNullableStringSet(out, c.domainInclude)
        writeStringSet(out, c.domainExclude)
        writeNullableTypeSet(out, c.typeInclude)
        out.writeInt(c.typeExclude.size)
        for (t in c.typeExclude) out.writeByte(t.ordinal)
        writeNullableStringSet(out, c.methodInclude)
        writeStringSet(out, c.methodExclude)
        out.writeBoolean(c.domainOnlyScope)
    }

    private fun readConditions(input: DataInputStream): RuleConditions? {
        if (!input.readBoolean()) return null
        val party = when (input.readByte().toInt()) {
            -1 -> null
            0 -> Party.FIRST
            1 -> Party.THIRD
            else -> throw IllegalArgumentException("party")
        }
        val domainInclude = readNullableStringSet(input)
        val domainExclude = readStringSet(input)
        val typeInclude = readNullableTypeSet(input)
        val typeExclude = readTypeSet(input)
        val methodInclude = readNullableStringSet(input)
        val methodExclude = readStringSet(input)
        val domainOnlyScope = input.readBoolean()
        return RuleConditions(
            party = party,
            domainInclude = domainInclude,
            domainExclude = domainExclude,
            typeInclude = typeInclude,
            typeExclude = typeExclude,
            methodInclude = methodInclude,
            methodExclude = methodExclude,
            domainOnlyScope = domainOnlyScope,
        )
    }

    private fun writeNullableStringSet(
        out: DataOutputStream,
        set: Set<String>?,
    ) {
        require(set == null || set.size <= 4096) {
            "nullable string set too large to store"
        }
        out.writeInt(set?.size ?: -1)
        if (set != null) for (s in set) out.writeUTF(s)
    }

    private fun readNullableStringSet(input: DataInputStream): Set<String>? {
        val count = input.readInt()
        if (count == -1) return null
        require(count in 0..4096) { "nullable string set count" }
        val set = LinkedHashSet<String>(count)
        repeat(count) { set.add(input.readUTF()) }
        return set
    }

    private fun writeNullableTypeSet(
        out: DataOutputStream,
        set: Set<ResourceType>?,
    ) {
        out.writeInt(set?.size ?: -1)
        if (set != null) for (t in set) out.writeByte(t.ordinal)
    }

    private fun readNullableTypeSet(
        input: DataInputStream,
    ): Set<ResourceType>? {
        val count = input.readInt()
        if (count == -1) return null
        require(count in 0..ResourceType.entries.size) { "type set count" }
        val set = LinkedHashSet<ResourceType>(count)
        repeat(count) {
            val ordinal = input.readByte().toInt()
            require(ordinal in ResourceType.entries.indices) { "type ordinal" }
            set.add(ResourceType.entries[ordinal])
        }
        return set
    }

    private fun readTypeSet(input: DataInputStream): Set<ResourceType> =
        readNullableTypeSet(input) ?: emptySet()

    private fun writeRedirect(out: DataOutputStream, r: RedirectSpec?) {
        out.writeBoolean(r != null)
        if (r == null) return
        out.writeByte(r.stub?.ordinal ?: -1)
        out.writeByte(r.mode.ordinal)
    }

    private fun readRedirect(input: DataInputStream): RedirectSpec? {
        if (!input.readBoolean()) return null
        val stubOrdinal = input.readByte().toInt()
        val stub = if (stubOrdinal == -1) {
            null
        } else {
            require(stubOrdinal in StubKind.entries.indices) { "stub ordinal" }
            StubKind.entries[stubOrdinal]
        }
        val modeOrdinal = input.readByte().toInt()
        require(modeOrdinal in RedirectMode.entries.indices) { "mode ordinal" }
        return RedirectSpec(stub, RedirectMode.entries[modeOrdinal])
    }
}
