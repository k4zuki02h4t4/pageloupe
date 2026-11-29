package jp.kaleidpixel.pageloupe

/**
 * The pure arithmetic of receiving a large evaluateJavascript
 * result in bounded pieces (audit run-3, SEN-384).
 *
 * The bridge materializes a script's return value in the app
 * process before any Kotlin code can look at it, so a length
 * check on the RECEIVED string cannot bound what the process
 * already allocated: a page that replaces JSON.stringify can
 * hand back a string of any length. The defence is to never
 * ask for the whole string at once: the script stores its
 * result page-side and first returns only its LENGTH (a
 * number, checked against the cap before anything else
 * crosses), then the app pulls fixed-size slices, each one
 * checked to be exactly the length requested. Every single
 * bridge crossing is then bounded by [CHUNK_CHARS] (plus its
 * JSON escaping), and the accumulated total by the reported
 * length, itself capped.
 */
object BridgeChunks {

    /** Payload characters per pull. The bridge JSON-escapes
     * the slice on its way over, so the crossing can be a
     * few times this in the worst case — still two orders of
     * magnitude below the caps this guards. */
    const val CHUNK_CHARS = 50_000

    /** Whether a reported total length may be pulled at
     * all: positive and within [cap]. A non-positive report
     * means the script did not produce a result. */
    fun acceptTotal(total: Int, cap: Int): Boolean = total in 1..cap

    /** The exclusive end of the pull starting at [from]. */
    fun chunkEnd(total: Int, from: Int): Int = minOf(total, from + CHUNK_CHARS)

    /** Whether a delivered slice's length is acceptable for
     * the pull starting at [from]: exactly the requested
     * length, or one unit short — the page-side pull cuts
     * one unit short rather than split a surrogate pair,
     * and the caller advances by what actually arrived, so
     * no character is skipped or taken twice. Anything
     * else (longer than asked, shorter by more, empty
     * before the end) means the slice was not taken as
     * asked and the result is refused whole. */
    fun chunkLengthOk(total: Int, from: Int, actual: Int): Boolean {
        val expected = chunkEnd(total, from) - from
        return actual == expected || (actual == expected - 1 && actual >= 1)
    }
}
