package com.example.dashwise.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.model.DeliveryPlatform
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Real Android AccessibilityService scoped strictly to DoorDash, Uber Eats, and Shipt.
 * - Reads live accessibility node trees across ALL interactive windows (including Uber Driver
 *   floating offer overlays and DoorDash modal offer/decline confirmation sheets).
 * - Aggregates descendant text labels on clickable container buttons (Compose / FrameLayout / LinearLayout)
 *   and records screen bounds for every interactive control.
 * - Captures on-demand API 30+ screenshots strictly inside authorized platform foregrounds for ML Kit OCR fallback.
 * - Dispatches single verified ACTION_CLICK taps (with gesture-tap fallback on exact button bounds when
 *   custom DoorDash/Uber buttons ignore ACTION_CLICK).
 * - Never stores customer addresses, PINs, signatures, or screenshots.
 */
class DashWiseAccessibilityService : AccessibilityService(), LivePlatformHardwareAccess {

    companion object {
        private val SUPPORTED_PACKAGES: Set<String> = DeliveryPlatform.ALL_SUPPORTED_PACKAGES
        private const val MAX_TREE_DEPTH = 30
        private const val MAX_NODES_PER_WINDOW = 420
        private const val MAX_TOTAL_NODES = 760
        private val ACTION_TEXT_HINTS = listOf(
            "accept", "tap to accept", "decline", "confirm", "match", "tap to match", "request",
            "claim", "dismiss", "reject", "close", "no thanks", "pass", "skip", "yes", "go back", "cancel",
            "x", "✕", "×"
        )
        private val COUNTDOWN_TIMER_REGEX = Regex("""\s*\b\d{1,2}:\d{2}\b\s*""")
    }

    private val coordinator: LiveAutomationCoordinator?
        get() = (application as? DashWiseApplication)?.container?.liveCoordinator

    override fun onServiceConnected() {
        super.onServiceConnected()
        coordinator?.onAccessibilityServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventPkg = event.packageName?.toString()
        val activeWindowPkg = rootInActiveWindow?.packageName?.toString()
        // If Uber Driver's "Appear on top" floating offer overlay is currently visible above another app
        // (including DoorDash or Maps), prioritize scanning the floating overlay window so offers aren't masked!
        val overlayPkg = findVisiblePlatformOverlayPackage()
        val pkg = when {
            eventPkg != null && eventPkg in SUPPORTED_PACKAGES -> eventPkg
            overlayPkg != null -> overlayPkg
            activeWindowPkg != null && activeWindowPkg in SUPPORTED_PACKAGES -> activeWindowPkg
            else -> eventPkg ?: activeWindowPkg
        } ?: return

        // Hide floating overlay only if user truly left all supported delivery platform windows
        if (pkg !in SUPPORTED_PACKAGES) {
            if (pkg != applicationContext.packageName &&
                pkg != "com.android.systemui" &&
                !hasAnyVisibleSupportedPlatformWindow()
            ) {
                coordinator?.onPlatformLeftForeground()
            }
            return
        }

        // Forward Shipt/platform toast confirmations and slide-to-deliver scroll gestures
        val eventText = event.text?.joinToString(" ")?.trim().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && eventText.isNotEmpty()) {
            coordinator?.onPlatformInteractionEvent(pkg, eventText, isSlideGesture = false)
        } else if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            coordinator?.onPlatformInteractionEvent(pkg, eventText, isSlideGesture = true)
        }

        val targetPkg = if (overlayPkg != null && overlayPkg != pkg) overlayPkg else pkg
        val snapshot = captureCurrentSnapshotSync(
            preferredPackage = targetPkg,
            preferredWindowId = if (targetPkg == eventPkg) event.windowId else -1,
            eventSourceRoot = if (targetPkg == eventPkg) resolveRootNode(event.source) else null
        )
        if (snapshot.isReadableForeground && !snapshot.isBlankOrError) {
            coordinator?.onLiveScreenSnapshot(snapshot)
        }
    }

    override fun onInterrupt() {
        coordinator?.hideAllOverlays()
    }

    override fun onDestroy() {
        coordinator?.onAccessibilityServiceDisconnected()
        super.onDestroy()
    }

    override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
        return captureCurrentSnapshotSync(preferredPackage = null, preferredWindowId = -1, eventSourceRoot = null)
    }

    override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
        val roots = collectTargetRoots(preferredPackage = null, preferredWindowId = -1, eventSourceRoot = null).second
        var matchedBoundsRect: Rect? = null

        for (root in roots) {
            val target = findMatchingClickableNode(root, control)
            if (target != null) {
                val rect = Rect()
                target.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    matchedBoundsRect = rect
                }
                val clicked = performClickUpTree(target)
                if (clicked) return true
            }
        }

        // Fallback: dispatch a precise single-finger accessibility gesture tap at the control's center bounds
        // (essential for custom DoorDash / Uber Driver Compose & animated buttons that ignore ACTION_CLICK)
        val cx: Float
        val cy: Float
        if (matchedBoundsRect != null && matchedBoundsRect.width() > 0 && matchedBoundsRect.height() > 0) {
            cx = matchedBoundsRect.exactCenterX()
            cy = matchedBoundsRect.exactCenterY()
        } else if (control.hasValidBounds) {
            cx = control.centerX
            cy = control.centerY
        } else {
            return false
        }

        return dispatchSingleTapGesture(cx, cy)
    }

    private fun performClickUpTree(startNode: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = startNode
        var hops = 0
        while (current != null && hops < 4) {
            if (current.isEnabled && (current.isClickable || hasClickAction(current))) {
                val ok = runCatching {
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                if (ok) return true
            }
            current = current.parent
            hops++
        }
        return false
    }

    private suspend fun dispatchSingleTapGesture(x: Float, y: Float): Boolean {
        if (x <= 0f || y <= 0f) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return suspendCancellableCoroutine { cont ->
            val started = runCatching {
                dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
            }.getOrDefault(false)
            if (!started && cont.isActive) {
                cont.resume(false)
            }
        }
    }

    override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val targetPlatform = DeliveryPlatform.fromPackage(expectedPackage) ?: return null
        val isAuthorizedVisible = isPlatformWindowVisible(targetPlatform)
        // Strict security invariant: NEVER take screenshots outside authorized delivery platform foreground/overlay
        if (!isAuthorizedVisible) {
            return null
        }

        return suspendCancellableCoroutine { cont ->
            runCatching {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val bmp = runCatching {
                                val hwBuffer = screenshot.hardwareBuffer
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                                    val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap?.recycle()
                                    swBitmap
                                } finally {
                                    hwBuffer.close()
                                }
                            }.getOrNull()
                            if (cont.isActive) cont.resume(bmp)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun isFloatingPlatformOverlay(
        w: AccessibilityWindowInfo,
        activeWindowLayer: Int,
        activePkg: String?
    ): Boolean {
        val pkg = w.root?.packageName?.toString() ?: return false
        if (pkg !in SUPPORTED_PACKAGES) return false
        if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM) return true
        return activePkg != null &&
            !pkg.equals(activePkg, ignoreCase = true) &&
            w.layer > activeWindowLayer
    }

    private fun findVisiblePlatformOverlayPackage(): String? {
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        val activeWindow = windowList.firstOrNull { it.isActive }
        val activeLayer = activeWindow?.layer ?: 0
        val activePkg = activeWindow?.root?.packageName?.toString() ?: rootInActiveWindow?.packageName?.toString()
        return windowList
            .filter { w -> isFloatingPlatformOverlay(w, activeLayer, activePkg) }
            .maxByOrNull { it.layer }
            ?.root?.packageName?.toString()
    }

    private fun hasAnyVisibleSupportedPlatformWindow(): Boolean {
        val activePkg = rootInActiveWindow?.packageName?.toString()
        if (activePkg != null && activePkg in SUPPORTED_PACKAGES) return true
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        return windowList.any { w ->
            val pkg = w.root?.packageName?.toString()
            pkg != null && pkg in SUPPORTED_PACKAGES
        }
    }

    private fun isPlatformWindowVisible(platform: DeliveryPlatform): Boolean {
        val activePkg = rootInActiveWindow?.packageName?.toString()
        if (activePkg != null && platform.matchesPackage(activePkg)) return true
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        return windowList.any { w ->
            val pkg = w.root?.packageName?.toString()
            pkg != null && platform.matchesPackage(pkg)
        }
    }

    private fun resolveRootNode(source: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = source ?: return null
        var hops = 0
        while (hops < 24) {
            val parent = current.parent ?: return current
            current = parent
            hops++
        }
        return current
    }

    /**
     * Collects all interactive root nodes belonging to the target delivery platform,
     * prioritizing floating offer overlay windows (e.g. Uber Driver "Appear on top"),
     * highest z-layer modal sheets, and the event's source window so offer cards and decline
     * confirmation sheets are always scanned BEFORE underlying map views.
     */
    private fun collectTargetRoots(
        preferredPackage: String?,
        preferredWindowId: Int,
        eventSourceRoot: AccessibilityNodeInfo?
    ): Pair<String, List<AccessibilityNodeInfo>> {
        val activeRoot = rootInActiveWindow
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        val activeWindow = allWindows.firstOrNull { it.isActive }
        val activeLayer = activeWindow?.layer ?: 0
        val activePkg = activeWindow?.root?.packageName?.toString() ?: activeRoot?.packageName?.toString()

        val topPlatformOverlayPkg = allWindows
            .filter { w -> isFloatingPlatformOverlay(w, activeLayer, activePkg) }
            .maxByOrNull { it.layer }
            ?.root?.packageName?.toString()

        val resolvedPackage = when {
            preferredPackage != null && preferredPackage in SUPPORTED_PACKAGES -> preferredPackage
            topPlatformOverlayPkg != null -> topPlatformOverlayPkg
            activeRoot?.packageName?.toString() in SUPPORTED_PACKAGES -> activeRoot?.packageName?.toString().orEmpty()
            else -> allWindows
                .sortedByDescending { it.layer }
                .firstOrNull { it.root?.packageName?.toString() in SUPPORTED_PACKAGES }
                ?.root?.packageName?.toString()
                .orEmpty()
        }

        if (resolvedPackage.isEmpty()) {
            return "" to emptyList()
        }

        val platform = DeliveryPlatform.fromPackage(resolvedPackage)
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = mutableSetOf<Int>()

        // 1. Scan matching interactive windows sorted: floating system overlays FIRST, then highest z-layer
        //    (offer modal/sheet above background map), then event window, then active
        val matchingWindows = allWindows
            .filter { w ->
                val pkg = w.root?.packageName?.toString()
                pkg != null && (pkg.equals(resolvedPackage, ignoreCase = true) || platform?.matchesPackage(pkg) == true)
            }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                    .thenByDescending { it.layer }
                    .thenByDescending { it.id == preferredWindowId }
                    .thenByDescending { it.isActive }
            )

        for (w in matchingWindows) {
            val r = w.root ?: continue
            if (seenWindowIds.add(w.id)) {
                roots.add(r)
            }
        }

        // 2. Include eventSourceRoot if its window wasn't already captured
        if (eventSourceRoot != null) {
            val srcPkg = eventSourceRoot.packageName?.toString().orEmpty()
            val matches = srcPkg.equals(resolvedPackage, ignoreCase = true) || platform?.matchesPackage(srcPkg) == true
            if (matches && seenWindowIds.add(eventSourceRoot.windowId)) {
                roots.add(0, eventSourceRoot)
            }
        }

        // 3. Fallback to rootInActiveWindow if matching and not yet included
        if (activeRoot != null) {
            val actPkg = activeRoot.packageName?.toString().orEmpty()
            val matches = actPkg.equals(resolvedPackage, ignoreCase = true) || platform?.matchesPackage(actPkg) == true
            if (matches && seenWindowIds.add(activeRoot.windowId)) {
                roots.add(activeRoot)
            }
        }

        return resolvedPackage to roots
    }

    private fun captureCurrentSnapshotSync(
        preferredPackage: String?,
        preferredWindowId: Int,
        eventSourceRoot: AccessibilityNodeInfo?
    ): CapturedScreenSnapshot {
        val (pkg, roots) = collectTargetRoots(preferredPackage, preferredWindowId, eventSourceRoot)
        if (pkg.isEmpty() || roots.isEmpty()) {
            return CapturedScreenSnapshot(
                packageName = "",
                screenText = "",
                controls = emptyList(),
                isReadableForeground = false,
                isBlankOrError = true
            )
        }

        val lines = mutableListOf<String>()
        val controls = mutableListOf<CapturedControlNode>()
        val seenControlKeys = mutableSetOf<String>()
        var totalVisited = 0

        for (root in roots) {
            if (totalVisited >= MAX_TOTAL_NODES) break
            var windowVisited = 0

            fun recordControl(node: AccessibilityNodeInfo, label: String, seqId: Int) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val viewId = node.viewIdResourceName ?: "node_$seqId"
                val key = "$viewId|${label.lowercase()}|${rect.left},${rect.top},${rect.right},${rect.bottom}"
                if (seenControlKeys.add(key)) {
                    controls.add(
                        CapturedControlNode(
                            controlId = viewId,
                            label = label,
                            isClickable = true,
                            isEnabled = node.isEnabled,
                            boundsLeft = rect.left,
                            boundsTop = rect.top,
                            boundsRight = rect.right,
                            boundsBottom = rect.bottom
                        )
                    )
                }
            }

            fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > MAX_TREE_DEPTH || windowVisited >= MAX_NODES_PER_WINDOW || totalVisited >= MAX_TOTAL_NODES) {
                    return
                }
                windowVisited++
                totalVisited++

                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val ownLabel = text.ifEmpty { desc }

                if (text.isNotEmpty() && lines.lastOrNull() != text) {
                    lines.add(text)
                }
                if (desc.isNotEmpty() && !desc.equals(text, ignoreCase = true) && lines.lastOrNull() != desc) {
                    lines.add(desc)
                }

                val isNodeClickable = node.isClickable || hasClickAction(node)
                if (isNodeClickable && node.isEnabled) {
                    // Aggregate descendant labels for wrapper buttons (DoorDash / Uber Compose & full-card offer containers!)
                    val effectiveLabel = ownLabel.ifEmpty { collectDescendantLabel(node, maxDepth = 6) }
                    if (effectiveLabel.isNotEmpty() || !node.viewIdResourceName.isNullOrEmpty()) {
                        recordControl(node, effectiveLabel, totalVisited)
                    } else {
                        // Capture unlabeled small clickable icon buttons (e.g. Uber Driver's top-right X decline icon)
                        val iconRect = Rect()
                        node.getBoundsInScreen(iconRect)
                        val w = iconRect.width()
                        val h = iconRect.height()
                        if (w in 32..260 && h in 32..260) {
                            recordControl(node, "", totalVisited)
                        }
                    }
                } else if (ownLabel.isNotEmpty() && isLikelyActionLabel(ownLabel)) {
                    // Non-clickable TextView inside a clickable parent button -> capture clickable parent or self bounds
                    val clickableParent = findClickableSelfOrParent(node)
                    if (clickableParent != null && clickableParent.isEnabled) {
                        recordControl(clickableParent, ownLabel, totalVisited)
                    } else if (node.isEnabled) {
                        // Even if custom view doesn't report isClickable, capture its screen bounds for gesture tap fallback
                        recordControl(node, ownLabel, totalVisited)
                    }
                }

                for (i in 0 until node.childCount) {
                    traverse(node.getChild(i), depth + 1)
                }
            }

            traverse(root, 0)
        }

        val joinedText = lines.joinToString("\n")
        return CapturedScreenSnapshot(
            packageName = pkg,
            screenText = joinedText,
            controls = controls,
            isReadableForeground = pkg.isNotEmpty() && (joinedText.isNotBlank() || controls.isNotEmpty()),
            isBlankOrError = joinedText.isBlank() && controls.isEmpty(),
            capturedAt = System.currentTimeMillis()
        )
    }

    private fun hasClickAction(node: AccessibilityNodeInfo): Boolean {
        return runCatching {
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        }.getOrDefault(false)
    }

    private fun isLikelyActionLabel(label: String): Boolean {
        if (label.length > 36) return false
        val lower = label.lowercase().trim()
        return ACTION_TEXT_HINTS.any { hint ->
            lower == hint || lower.contains(hint)
        }
    }

    private fun collectDescendantLabel(root: AccessibilityNodeInfo, maxDepth: Int): String {
        val parts = mutableListOf<String>()
        val actionParts = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > maxDepth || (parts.size >= 10 && actionParts.size >= 2)) return
            val t = n.text?.toString()?.trim().orEmpty()
            val c = n.contentDescription?.toString()?.trim().orEmpty()
            val best = t.ifEmpty { c }
            if (best.isNotEmpty()) {
                if (isLikelyActionLabel(best) && actionParts.none { it.equals(best, ignoreCase = true) }) {
                    actionParts.add(best)
                }
                if (parts.size < 10 && parts.none { it.equals(best, ignoreCase = true) }) {
                    parts.add(best)
                }
            }
            for (i in 0 until n.childCount) {
                walk(n.getChild(i), d + 1)
            }
        }
        for (i in 0 until root.childCount) {
            walk(root.getChild(i), 1)
        }
        // Always include discovered action labels (e.g. "Accept", "Tap to accept", "Match") even on dense full-card containers
        val combined = (parts + actionParts).distinctBy { it.lowercase() }
        return combined.joinToString(" ").trim()
    }

    private fun findMatchingClickableNode(
        root: AccessibilityNodeInfo,
        target: CapturedControlNode
    ): AccessibilityNodeInfo? {
        var visited = 0
        val targetBounds = Rect(target.boundsLeft, target.boundsTop, target.boundsRight, target.boundsBottom)

        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > MAX_TREE_DEPTH || visited >= MAX_TOTAL_NODES) return null
            visited++

            val viewId = node.viewIdResourceName.orEmpty()
            val ownLabel = (node.text?.toString()?.trim().orEmpty())
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            val descendantLabel = if (ownLabel.isEmpty() && (node.isClickable || hasClickAction(node))) {
                collectDescendantLabel(node, maxDepth = 4)
            } else {
                ""
            }
            val effectiveLabel = ownLabel.ifEmpty { descendantLabel }

            val normalizedEffective = stripCountdownTimer(effectiveLabel)
            val normalizedTarget = stripCountdownTimer(target.label)

            val idMatches = target.controlId.isNotEmpty() &&
                !target.controlId.startsWith("node_") &&
                viewId == target.controlId
            val labelMatches = target.label.isNotEmpty() &&
                (effectiveLabel.equals(target.label, ignoreCase = true) ||
                    (normalizedTarget.isNotEmpty() && normalizedEffective.equals(normalizedTarget, ignoreCase = true)) ||
                    (effectiveLabel.length <= 36 && effectiveLabel.contains(target.label, ignoreCase = true)) ||
                    (normalizedTarget.length >= 4 && normalizedEffective.length <= 36 && normalizedEffective.contains(normalizedTarget, ignoreCase = true)))

            val boundsMatch = if (target.hasValidBounds) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                kotlin.math.abs(rect.left - targetBounds.left) <= 48 &&
                    kotlin.math.abs(rect.top - targetBounds.top) <= 48 &&
                    kotlin.math.abs(rect.right - targetBounds.right) <= 48 &&
                    kotlin.math.abs(rect.bottom - targetBounds.bottom) <= 48
            } else {
                false
            }

            if ((idMatches && (labelMatches || target.label.isEmpty() || boundsMatch)) || labelMatches || (boundsMatch && (node.isClickable || hasClickAction(node)))) {
                val clickable = findClickableSelfOrParent(node)
                if (clickable != null && clickable.isEnabled) return clickable
            }

            for (i in 0 until node.childCount) {
                val found = search(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }
        return search(root, 0)
    }

    private fun stripCountdownTimer(label: String): String {
        return label.replace(COUNTDOWN_TIMER_REGEX, " ").replace(Regex("""\s+"""), " ").trim()
    }

    private fun findClickableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 5) {
            if ((current.isClickable || hasClickAction(current)) && current.isEnabled) return current
            current = current.parent
            hops++
        }
        return null
    }
}
