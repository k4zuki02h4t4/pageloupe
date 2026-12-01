package tests

import jp.kaleidpixel.pageloupe.ThumbnailGeometry

// JVM tests for the thumbnail capture geometry (v0.50.0): the
// resolved bitmap size, and — the point of the fix — the
// transform that makes WebView.draw render the current
// viewport instead of the document top (which comes back
// blank once the page is scrolled). The transform is pinned
// through the mapping itself: the scroll position must land
// on the bitmap's origin, and one view width must land
// exactly on the bitmap's width. The origin checks use exact
// equality on purpose: the implementation forms the
// translation as -scroll * scale, so map(scroll) is the same
// product subtracted from itself and is exactly zero — if a
// future refactor changes that formulation, switch these to
// the tolerance the width checks already use. Pure
// arithmetic; the draw itself is covered on device.
// Run via the runUnitTests Gradle task.

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

private const val ASPECT = 1.12f

fun main() {
    // No view size yet -> no capture.
    check("zero width", ThumbnailGeometry.capture(0, 2275, 0, 0, ASPECT) == null)
    check("zero height", ThumbnailGeometry.capture(1096, 0, 0, 0, ASPECT) == null)
    check("negative width", ThumbnailGeometry.capture(-1, 2275, 0, 0, ASPECT) == null)

    // Portrait, at rest: full-width 360px bitmap at the card
    // aspect (the viewport is taller than the aspect height,
    // so the aspect rules), and the document origin maps to
    // the bitmap origin.
    val rest = ThumbnailGeometry.capture(1096, 2275, 0, 0, ASPECT)!!
    check("target width", rest.targetW == 360)
    check("target height by aspect", rest.targetH == (360 * ASPECT).toInt())
    check("rest origin x", rest.mapX(0f) == 0f)
    check("rest origin y", rest.mapY(0f) == 0f)
    check("rest view width maps to target", kotlin.math.abs(rest.mapX(1096f) - 360f) < 0.01f)

    // Scrolled: the scroll position lands on the bitmap
    // origin, and the mapping stays linear at the same scale.
    val scrolled = ThumbnailGeometry.capture(1096, 2275, 40, 3801, ASPECT)!!
    check("scrolled origin x", scrolled.mapX(40f) == 0f)
    check("scrolled origin y", scrolled.mapY(3801f) == 0f)
    check("scrolled view width maps to target", kotlin.math.abs(scrolled.mapX(40f + 1096f) - 360f) < 0.01f)
    check("scrolled size same", scrolled.targetW == rest.targetW && scrolled.targetH == rest.targetH)

    // Overscroll (negative offsets) follows the same mapping.
    val over = ThumbnailGeometry.capture(1096, 2275, -12, -30, ASPECT)!!
    check("overscroll origin x", over.mapX(-12f) == 0f)
    check("overscroll origin y", over.mapY(-30f) == 0f)

    // Landscape: the aspect height (in View px) would
    // reach past the viewport bottom, where no tiles are
    // rasterized — the height clamps to the viewport height.
    val land = ThumbnailGeometry.capture(2275, 1096, 0, 0, ASPECT)!!
    val landScale = 360f / 2275
    check("landscape height clamped", land.targetH == (1096 * landScale).toInt())
    check("landscape height below aspect", land.targetH < (360 * ASPECT).toInt())

    // A one-pixel view still resolves (degenerate, but the
    // geometry must not null or zero out).
    val tiny = ThumbnailGeometry.capture(1, 1, 0, 0, ASPECT)!!
    check("tiny view height", tiny.targetH == 360)
    check("tiny view origin", tiny.mapX(0f) == 0f && tiny.mapY(0f) == 0f)

    // Degenerate aspects fall back to a one-pixel height
    // rather than zero or a crash.
    check("zero aspect", ThumbnailGeometry.capture(1096, 2275, 0, 0, 0f)!!.targetH == 1)
    check("negative aspect", ThumbnailGeometry.capture(1096, 2275, 0, 0, -2f)!!.targetH == 1)
    check("nan aspect", ThumbnailGeometry.capture(1096, 2275, 0, 0, Float.NaN)!!.targetH == 1)
    val flat = ThumbnailGeometry.capture(1096, 2275, 0, 0, 0.001f)!!
    check("flat aspect height floor", flat.targetH == 1)

    if (failures > 0) {
        println("ThumbnailGeometryTest: $failures of $checks checks FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ThumbnailGeometryTest: all $checks checks passed")
}
