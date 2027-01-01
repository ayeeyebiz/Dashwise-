package com.example.dashwise.services

/**
 * Pure geometry and window-classification helper used by DashWiseAccessibilityService
 * when another app (e.g. Sling TV, YouTube, sports player) floats in Picture-in-Picture
 * or as an overlay window on top of DoorDash or Shipt.
 */
object FloatingWindowOcclusionResolver {

    data class ScreenBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val area: Long get() = width.toLong() * height.toLong()
        val isValid: Boolean get() = width > 0 && height > 0

        fun contains(x: Float, y: Float, marginPx: Int = 0): Boolean {
            if (!isValid) return false
            return x >= (left - marginPx) &&
                x <= (right + marginPx) &&
                y >= (top - marginPx) &&
                y <= (bottom + marginPx)
        }
    }

    /**
     * Returns true when a non-platform window represents a floating video / PiP / pop-up overlay
     * rather than a fullscreen app or thin system status/navigation bar.
     */
    fun isFloatingVideoOrOverlay(
        isInPictureInPictureMode: Boolean,
        isSystemWindowType: Boolean,
        isApplicationWindowType: Boolean,
        windowLayer: Int,
        targetWindowLayer: Int,
        bounds: ScreenBox,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!bounds.isValid) return false
        if (isInPictureInPictureMode) return true

        val screenArea = screenWidth.toLong().coerceAtLeast(1L) * screenHeight.toLong().coerceAtLeast(1L)
        val isNearlyFullscreen = bounds.area >= (screenArea * 85L) / 100L
        if (isNearlyFullscreen) return false

        // Ignore thin top/bottom status/navigation bars and gesture pills.
        val isThinHorizontalBar = bounds.width >= (screenWidth * 80) / 100 && bounds.height <= 180
        val isThinVerticalBar = bounds.height >= (screenHeight * 80) / 100 && bounds.width <= 140
        if (isThinHorizontalBar || isThinVerticalBar) return false

        // Ignore tiny decorative bubbles/handles that cannot swallow button taps.
        if (bounds.width < 120 || bounds.height < 100) return false

        if (isSystemWindowType) return true
        return isApplicationWindowType && windowLayer > targetWindowLayer
    }

    /**
     * Returns true when a non-platform window is genuinely occupying the screen as a fullscreen
     * foreground app (meaning the driver truly navigated away from DoorDash/Shipt).
     */
    fun isFullscreenForegroundApp(
        isInPictureInPictureMode: Boolean,
        isApplicationWindowType: Boolean,
        bounds: ScreenBox,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (isInPictureInPictureMode || !isApplicationWindowType) return false
        if (!bounds.isValid || screenWidth <= 0 || screenHeight <= 0) return false
        val screenArea = screenWidth.toLong() * screenHeight.toLong()
        return bounds.area >= (screenArea * 60L) / 100L
    }

    /**
     * Returns true if the given display coordinate lies inside any obstructing floating window.
     */
    fun isPointObstructed(
        x: Float,
        y: Float,
        occluders: List<ScreenBox>,
        marginPx: Int = 6
    ): Boolean {
        if (occluders.isEmpty()) return false
        return occluders.any { it.contains(x, y, marginPx) }
    }

    /**
     * Finds the best unobstructed display coordinate to tap inside [target].
     * - Returns `(preferredX, preferredY)` unchanged when unobstructed.
     * - If a floating video/PiP window covers the center of a wide button (e.g. "Accept" or
     *   "Decline this offer"), selects an inset point on the visible part of the button.
     * - Returns `null` when the entire button is buried under a floating window so DashWise
     *   never taps the video app by mistake.
     */
    fun pickUnobstructedTapPoint(
        target: ScreenBox?,
        occluders: List<ScreenBox>,
        preferredX: Float,
        preferredY: Float,
        marginPx: Int = 6
    ): Pair<Float, Float>? {
        if (!isPointObstructed(preferredX, preferredY, occluders, marginPx)) {
            return preferredX to preferredY
        }
        if (target == null || !target.isValid) {
            return null
        }

        val w = target.width.toFloat()
        val h = target.height.toFloat()
        val edgePadX = (w * 0.12f).coerceIn(6f, 28f).coerceAtMost(w * 0.4f)
        val edgePadY = (h * 0.18f).coerceIn(6f, 24f).coerceAtMost(h * 0.4f)

        val xFractions = floatArrayOf(0.5f, 0.25f, 0.75f, 0.12f, 0.88f, 0.38f, 0.62f)
        val yFractions = floatArrayOf(0.5f, 0.28f, 0.72f)

        val minX = target.left + edgePadX
        val maxX = target.right - edgePadX
        val minY = target.top + edgePadY
        val maxY = target.bottom - edgePadY

        var bestPoint: Pair<Float, Float>? = null
        var bestScore = Float.NEGATIVE_INFINITY

        for (yf in yFractions) {
            val cy = (target.top + h * yf).coerceIn(minY, maxY)
            for (xf in xFractions) {
                val cx = (target.left + w * xf).coerceIn(minX, maxX)
                if (!isPointObstructed(cx, cy, occluders, marginPx)) {
                    // Prefer points closest to the button center, with bonus clearance from occluders
                    val minClearance = occluders.minOf { box -> distanceToBoxEdge(cx, cy, box) }
                    val distFromPreferred = kotlin.math.hypot(cx - preferredX, cy - preferredY)
                    val score = minClearance.coerceAtMost(80f) - distFromPreferred * 0.2f
                    if (score > bestScore) {
                        bestScore = score
                        bestPoint = cx to cy
                    }
                }
            }
        }
        return bestPoint
    }

    private fun distanceToBoxEdge(x: Float, y: Float, box: ScreenBox): Float {
        val dx = when {
            x < box.left -> box.left - x
            x > box.right -> x - box.right
            else -> 0f
        }
        val dy = when {
            y < box.top -> box.top - y
            y > box.bottom -> y - box.bottom
            else -> 0f
        }
        return kotlin.math.hypot(dx, dy)
    }
}
