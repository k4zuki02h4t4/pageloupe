package jp.kaleidpixel.pageloupe

import android.content.Context
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * On-disk state for ad blocking (spec adblock-spec.md
 * section 3.5): the compiled rule set, one raw text per list,
 * one key-hash file per list (the sudden-change guard's
 * memory), and a metadata JSON the settings page renders.
 * Everything lives in filesDir/adblock/ and every write is
 * atomic (AtomicFileWrite), so a crash mid-update leaves
 * either the old or the new state, never a torn one.
 *
 * The raw texts are kept so an update only refetches the
 * lists that are due, and so a compiled-format version bump
 * can recompile from them instead of refetching (spec
 * section 3.5's fallback, strengthened). Startup still reads
 * ONLY the compiled form.
 */
object AdBlockStore {

    enum class ListStatus {
        OK, FAILED, REJECTED_SENTINEL, REJECTED_CAP,
        REJECTED_STALE, PENDING_CONSENT, NEVER_FETCHED,
    }

    class ListMeta(
        val id: String,
        var etag: String? = null,
        var lastModified: String? = null,
        var lastCheckEpochMs: Long = 0,
        var lastSuccessEpochMs: Long = 0,
        /** When the latest fetch attempt failed. A failed
         * list becomes due again after a short retry interval
         * instead of waiting out its full Expires interval
         * (review round 2, senior minor). */
        var lastFailureEpochMs: Long = 0,
        var expiresDays: Int? = null,
        var status: ListStatus = ListStatus.NEVER_FETCHED,
        var takenRules: Int = 0,
        var title: String? = null,
        /** The list's root file carries active !#include
         * directives (recorded from the fetched root text
         * at each successful fetch). Such lists are always
         * fetched WITHOUT conditional requests: a 304 on
         * the root cannot vouch for the include targets
         * (spec section 3.4; review round 1, SEN-1). */
        var hasIncludes: Boolean = false,
        /** Whether [hasIncludes] has ever been recorded.
         * Meta written before the field existed has no
         * JSON key for it, which reads back as "unknown",
         * NOT as false: an unknown list gets one
         * unconditional fetch (or a one-time scan of its
         * stored root on a 304) so the fact is established
         * from the real root text (review round 2,
         * SEN-R2-1). The key is written only once known,
         * so a list that was merely carried through a meta
         * write stays unknown. */
        var hasIncludesKnown: Boolean = false,
    )

    class Meta(
        val lists: MutableMap<String, ListMeta> = LinkedHashMap(),
        var compiledAtEpochMs: Long = 0,
        /** The list ids the stored compiled form was built
         * from (including any the gates rejected during that
         * build). The engine compares it with the current
         * contributing set to know whether a recompile would
         * change anything (review PER-1). */
        var compiledFromIds: Set<String> = emptySet(),
        /** The subset of [compiledFromIds] actually in the
         * compiled form (the gates' survivors). A 304 for a
         * list outside this set must not flip its recorded
         * rejection back to OK (review PER-24). */
        var compiledAcceptedIds: Set<String> = emptySet(),
        /** Drop totals of the last compile, for the settings
         * page (spec section 3.4: what was dropped is
         * recorded; review SEN-21). */
        var droppedByCap: Int = 0,
        var removedByBadfilter: Int = 0,
        var droppedTooBroad: Int = 0,
    )

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "adblock").apply { mkdirs() }

    private fun compiledFile(ctx: Context): File = File(dir(ctx), "compiled.bin")

    private fun metaFile(ctx: Context): File = File(dir(ctx), "meta.json")

    private fun keysFile(ctx: Context, listId: String): File =
        File(dir(ctx), "keys-$listId.bin")

    private fun rawFile(ctx: Context, listId: String): File =
        File(dir(ctx), "raw-$listId.txt")

    // -- Raw list texts -----------------------------------------

    fun readRaw(ctx: Context, listId: String): String? {
        val f = rawFile(ctx, listId)
        if (!f.isFile) return null
        return try {
            f.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    /** Existence only, without reading the text: the update
     * flow's cheap path asks this for every list. */
    fun hasRaw(ctx: Context, listId: String): Boolean =
        rawFile(ctx, listId).isFile

    /** Byte length of the stored text, without reading it:
     * the update flow compares it against a fresh body
     * before paying for a full read (review round 2,
     * PER-10). */
    fun rawLength(ctx: Context, listId: String): Long? {
        val f = rawFile(ctx, listId)
        return if (f.isFile) f.length() else null
    }

    fun hasCompiled(ctx: Context): Boolean = compiledFile(ctx).isFile

    fun writeRaw(ctx: Context, listId: String, text: String) {
        AtomicFileWrite.write(rawFile(ctx, listId)) { it.write(text) }
    }

    // -- Compiled set -----------------------------------------

    fun readCompiled(ctx: Context): ByteArray? {
        val f = compiledFile(ctx)
        if (!f.isFile) return null
        return try {
            f.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    fun writeCompiled(ctx: Context, bytes: ByteArray) {
        AtomicFileWrite.writeStream(compiledFile(ctx)) { it.write(bytes) }
    }

    // -- Rule-key hashes (the update guard's memory) ----------
    //
    // The guard needs |previous ∩ new| over rule keys. Storing
    // every key string would cost megabytes; storing sorted
    // 64-bit hashes costs 8 bytes a rule and answers the same
    // question (a 64-bit collision across ~10^5 keys is a
    // ~10^-10 event, and a collision only ever inflates the
    // overlap slightly).

    fun readKeyHashes(ctx: Context, listId: String): LongArray? {
        val f = keysFile(ctx, listId)
        if (!f.isFile) return null
        return try {
            val bytes = f.readBytes()
            if (bytes.size % 8 != 0) return null
            val out = LongArray(bytes.size / 8)
            val input = DataInputStream(bytes.inputStream())
            for (i in out.indices) out[i] = input.readLong()
            out
        } catch (e: Exception) {
            null
        }
    }

    fun writeKeyHashes(ctx: Context, listId: String, hashes: LongArray) {
        val sorted = hashes.sortedArray()
        AtomicFileWrite.writeStream(keysFile(ctx, listId)) { stream ->
            val out = DataOutputStream(stream)
            for (h in sorted) out.writeLong(h)
            out.flush()
        }
    }

    fun deleteListData(ctx: Context, listId: String) {
        keysFile(ctx, listId).delete()
        rawFile(ctx, listId).delete()
    }

    /** FNV-1a 64 over the key string; deterministic across
     * runs and devices, which is all the guard needs. */
    fun keyHash(key: String): Long {
        var h = -3750763034362895579L // FNV offset basis
        for (b in key.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xFF)
            h *= 1099511628211L // FNV prime
        }
        return h
    }

    /** |new ∩ previous| / |new| as an exact count pair, from
     * hash sets. Returns (overlap, newSize). */
    fun overlap(previous: LongArray, newHashes: Collection<Long>): Int {
        if (previous.isEmpty()) return 0
        val set = HashSet<Long>(previous.size * 2)
        for (h in previous) set.add(h)
        return newHashes.count { it in set }
    }

    // -- Metadata ----------------------------------------------

    fun readMeta(ctx: Context): Meta {
        val f = metaFile(ctx)
        if (!f.isFile) return Meta()
        return try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val fromIds = LinkedHashSet<String>()
            val fromArr = root.optJSONArray("compiledFrom")
            if (fromArr != null) {
                for (i in 0 until fromArr.length()) {
                    fromArr.optString(i).ifEmpty { null }?.let { fromIds.add(it) }
                }
            }
            val acceptedIds = LinkedHashSet<String>()
            val acceptedArr = root.optJSONArray("compiledAccepted")
            if (acceptedArr != null) {
                for (i in 0 until acceptedArr.length()) {
                    acceptedArr.optString(i).ifEmpty { null }
                        ?.let { acceptedIds.add(it) }
                }
            }
            val meta = Meta(
                compiledAtEpochMs = root.optLong("compiledAt", 0),
                compiledFromIds = fromIds,
                compiledAcceptedIds = acceptedIds,
                droppedByCap = root.optInt("droppedByCap", 0),
                removedByBadfilter = root.optInt("removedByBadfilter", 0),
                droppedTooBroad = root.optInt("droppedTooBroad", 0),
            )
            val lists = root.optJSONObject("lists") ?: return meta
            for (id in lists.keys()) {
                meta.lists[id] =
                    listMetaFromJson(id, lists.getJSONObject(id))
            }
            meta
        } catch (e: Exception) {
            Meta()
        }
    }

    fun writeMeta(ctx: Context, meta: Meta) {
        val root = JSONObject()
        root.put("compiledAt", meta.compiledAtEpochMs)
        val fromArr = org.json.JSONArray()
        for (id in meta.compiledFromIds) fromArr.put(id)
        root.put("compiledFrom", fromArr)
        val acceptedArr = org.json.JSONArray()
        for (id in meta.compiledAcceptedIds) acceptedArr.put(id)
        root.put("compiledAccepted", acceptedArr)
        root.put("droppedByCap", meta.droppedByCap)
        root.put("removedByBadfilter", meta.removedByBadfilter)
        root.put("droppedTooBroad", meta.droppedTooBroad)
        val lists = JSONObject()
        for ((id, m) in meta.lists) {
            lists.put(id, listMetaToJson(m))
        }
        root.put("lists", lists)
        AtomicFileWrite.write(metaFile(ctx)) { it.write(root.toString()) }
    }

    /** One list's meta as JSON. The hasIncludes key is
     * written ONLY once the fact is known, so pre-field
     * meta (and entries never actually established) keep
     * reading back as unknown. Internal for the store's
     * unit tests. */
    internal fun listMetaToJson(m: ListMeta): JSONObject {
        val o = JSONObject()
        o.put("etag", m.etag ?: "")
        o.put("lastModified", m.lastModified ?: "")
        o.put("lastCheck", m.lastCheckEpochMs)
        o.put("lastSuccess", m.lastSuccessEpochMs)
        o.put("lastFailure", m.lastFailureEpochMs)
        if (m.expiresDays != null) o.put("expiresDays", m.expiresDays)
        o.put("status", m.status.name)
        o.put("takenRules", m.takenRules)
        o.put("title", m.title ?: "")
        if (m.hasIncludesKnown) o.put("hasIncludes", m.hasIncludes)
        return o
    }

    /** Inverse of [listMetaToJson]. A missing hasIncludes
     * key means the fact was never recorded: unknown, not
     * false (review round 2, SEN-R2-1). */
    internal fun listMetaFromJson(id: String, o: JSONObject): ListMeta =
        ListMeta(
            id = id,
            etag = o.optString("etag").ifEmpty { null },
            lastModified = o.optString("lastModified").ifEmpty { null },
            lastCheckEpochMs = o.optLong("lastCheck", 0),
            lastSuccessEpochMs = o.optLong("lastSuccess", 0),
            lastFailureEpochMs = o.optLong("lastFailure", 0),
            expiresDays = if (o.has("expiresDays")) {
                o.optInt("expiresDays")
            } else {
                null
            },
            status = try {
                ListStatus.valueOf(o.optString("status"))
            } catch (e: Exception) {
                ListStatus.NEVER_FETCHED
            },
            takenRules = o.optInt("takenRules", 0),
            title = o.optString("title").ifEmpty { null },
            hasIncludes = o.optBoolean("hasIncludes", false),
            hasIncludesKnown = o.has("hasIncludes"),
        )
}
