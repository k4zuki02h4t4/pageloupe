package jp.kaleidpixel.pageloupe

/**
 * Pure geometry for a tab-thumbnail capture (v0.50.0).
 *
 * WebView.draw renders the document region that falls under
 * the canvas transform, rasterized from the tiles the
 * compositor already holds. With only a scale applied, that
 * region is the TOP of the document — and once the page is
 * scrolled well past it, those tiles are no longer rasterized
 * and the draw comes back as the page's blank background
 * (measured on a real device: a capture at scrollY 3801 and
 * another at 5883 both produced a single-color white bitmap,
 * while scrollY 0 produced the real page). The transform
 * therefore also translates by the scroll offset, asking for
 * the region the user is actually looking at — the current
 * viewport, whose tiles are rasterized by definition — and
 * the same measurement then produced the real content.
 *
 * The transform is handed out as 2D affine matrix values
 * (the nine elements [android.graphics.Matrix.getValues]
 * uses, row-major) rather than as separate scale / translate
 * steps, so the one correct composition lives here and is
 * pinned by unit tests through [Capture.mapX] / [Capture.mapY]:
 * the caller just feeds the values to a Matrix and concats
 * it, with no call order left to get wrong.
 *
 * The capture height never exceeds the viewport height:
 * in landscape or split screen the card-aspect height
 * (viewW x aspect, in View px) can reach past the
 * bottom of the viewport, and that overshoot region has no
 * rasterized tiles either — the same blank-capture failure,
 * partially. The card center-crops, so a shorter capture
 * still fills it.
 */
object ThumbnailGeometry {

    /** Capture width in px; the height follows the card aspect. */
    const val TARGET_WIDTH = 360

    /**
     * One capture's resolved numbers. [matrixValues] maps
     * document (View px) coordinates to bitmap coordinates:
     * the scroll position lands on the bitmap's origin and
     * one view width lands exactly on [targetW].
     */
    class Capture(
        val targetW: Int,
        val targetH: Int,
        val matrixValues: FloatArray
    ) {
        /** Bitmap x for a document x, under [matrixValues]. */
        fun mapX(docX: Float): Float = matrixValues[0] * docX + matrixValues[2]

        /** Bitmap y for a document y, under [matrixValues]. */
        fun mapY(docY: Float): Float = matrixValues[4] * docY + matrixValues[5]
    }

    /**
     * Resolve a capture for a [viewW] x [viewH] WebView
     * scrolled to ([scrollX], [scrollY]), or null when the
     * view has no size yet (nothing drawable to capture).
     * [aspect] is the card's height / width ratio. Scroll
     * offsets may be negative (overscroll); the mapping
     * follows them as-is.
     */
    fun capture(viewW: Int, viewH: Int, scrollX: Int, scrollY: Int, aspect: Float): Capture? {
        if (viewW <= 0 || viewH <= 0) return null
        val scale = TARGET_WIDTH.toFloat() / viewW
        val byAspect = (TARGET_WIDTH * aspect).toInt()
        val byViewport = (viewH * scale).toInt()
        val targetH = minOf(byAspect, byViewport).coerceAtLeast(1)
        // Scale, with the translation folded in as
        // -scroll * scale: document point p lands at
        // scale * (p - scroll), so the current viewport's
        // top-left is the bitmap's origin.
        val values = floatArrayOf(
            scale, 0f, -scrollX * scale,
            0f, scale, -scrollY * scale,
            0f, 0f, 1f
        )
        return Capture(TARGET_WIDTH, targetH, values)
    }
}
