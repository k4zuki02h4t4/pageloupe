package jp.kaleidpixel.pageloupe

/**
 * Pure summary of a strided pixel sample from a captured
 * thumbnail (v0.50.0). The Android-side glue samples the
 * bitmap on a grid; this object only counts.
 *
 * The point is [isUniform]: a capture that caught an
 * unpainted or un-rasterized frame comes back as a single
 * color (measured on device: every sampled pixel equal).
 * Callers treat a uniform capture as suspect — [decide]
 * makes it change nothing at all (no in-memory adoption, no
 * dirty-flag clear, no persist), so a later capture can
 * replace it and a good image is never displaced by a blank
 * one. A page that really is one flat color pays for this
 * with a placeholder after a restart instead of a persisted
 * blank card, which reads the same.
 * [Summary.distinct] is capped while counting (the set
 * stops growing at 4096 entries — it feeds a debug log
 * line); [isUniform] does not depend on it.
 */
object ThumbnailSampler {

    /** Counts over one sample set, for the debug log. */
    data class Summary(
        val distinct: Int,
        val cornerCount: Int,
        val sampleCount: Int
    )

    /**
     * Summarize [sampled] pixels (row-major, any stride).
     * The "corner" is the first pixel: the fraction matching
     * it is what the debug log reports. An empty sample
     * summarizes to zeros.
     */
    fun summarize(sampled: IntArray): Summary {
        if (sampled.isEmpty()) return Summary(0, 0, 0)
        val corner = sampled[0]
        val distinct = HashSet<Int>()
        var cornerCount = 0
        for (p in sampled) {
            if (distinct.size < 4096) distinct.add(p)
            if (p == corner) cornerCount++
        }
        return Summary(distinct.size, cornerCount, sampled.size)
    }

    /**
     * Whether every pixel in [sampled] is the same color —
     * the flat-color test [decide] consumes. Kept separate
     * from [summarize] so the per-capture path pays no
     * distinct-counting (the counts exist for the debug log
     * and are computed only when it is enabled). An empty
     * sample is not uniform: no evidence.
     */
    fun isUniform(sampled: IntArray): Boolean {
        if (sampled.isEmpty()) return false
        val first = sampled[0]
        for (p in sampled) if (p != first) return false
        return true
    }

    /**
     * Sample a [width] x [height] image on a grid of [step]
     * px in both axes, reading pixels through [pixel]. The
     * result is row-major over the grid points; [summarize]
     * reads its first entry as the corner pixel, and
     * [isUniform] does not care about the order. Kept here,
     * rather than next to the Bitmap it usually reads, so
     * the grid arithmetic is unit-testable with a fake
     * [pixel].
     */
    fun sampleGrid(width: Int, height: Int, step: Int, pixel: (Int, Int) -> Int): IntArray {
        if (width <= 0 || height <= 0 || step <= 0) return IntArray(0)
        val cols = (width + step - 1) / step
        val rows = (height + step - 1) / step
        val out = IntArray(cols * rows)
        var i = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                out[i++] = pixel(x, y)
                x += step
            }
            y += step
        }
        return out
    }

    /**
     * Whether a capture taken at ([scrollX], [scrollY]) —
     * the WebView's own scroll offsets, in View px — counts
     * as taken at the top of the page for [decide]'s persist
     * gate. Overscroll (negative values) still counts as the
     * top; any positive offset in either axis does not. A
     * page that scrolls an inner element instead of the
     * document keeps both offsets at zero wherever it is
     * scrolled to — that case is indistinguishable here and
     * is accepted (see REVIEW.md, SEN-6).
     */
    fun isAtTop(scrollX: Int, scrollY: Int): Boolean = scrollX <= 0 && scrollY <= 0

    /** What one capture's outcome means for the tab. */
    data class Decision(
        /** Replace the in-memory thumbnail with this capture. */
        val adopt: Boolean,
        /** Clear the tab's thumbnail-dirty flag. */
        val clearDirty: Boolean,
        /**
         * The capture side's condition for persisting: a
         * necessary condition, not the final word. The
         * persist step applies its own exclusions on top
         * (secret tab, still loading, uncommitted home).
         */
        val persist: Boolean
    )

    /**
     * The capture decision (v0.50.0), as one pure function so
     * the invariant is pinned by tests instead of only by
     * device checks: a uniform (flat-color) capture is
     * suspect — adopt nothing (an existing image stays, and
     * with no image the placeholder / persisted-image
     * load-back stays in charge), clear nothing (a later
     * capture retakes the tab), persist nothing. Any other
     * capture is adopted as the in-memory image, and clears
     * the dirty flag unless the page is still loading (a
     * mid-load capture is retaken after the finish — SEN-16).
     * It is persisted only when it was taken at the top of
     * the page ([atTop]): a restored tab reopens at the top,
     * so the persisted card shows the top too (owner
     * decision, SEN-6). A capture taken further down updates
     * only the in-memory image; the persisted top shot — or
     * the placeholder, if none was ever taken — stays.
     */
    fun decide(uniform: Boolean, isLoading: Boolean, atTop: Boolean): Decision {
        if (uniform) return Decision(adopt = false, clearDirty = false, persist = false)
        return Decision(adopt = true, clearDirty = !isLoading, persist = atTop)
    }
}
