package com.example.dashwise.services

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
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
 *   floating offer overlays and DoorDash modal offer sheets).
 * - Captures on-demand API 30+ screenshots strictly inside authorized platform foregrounds for ML Kit OCR fallback.
 * - Dispatches single verified ACTION_CLICK taps for Accept / Decline / Confirm controls.
 * - Never stores customer addresses, PINs, signatures, or screenshots.
 */
class DashWiseAccessibilityService : AccessibilityService(), LivePlatformHardwareAccess {

    companion object {
        private val SUPPORTED_PACKAGES: Set<String> = DeliveryPlatform.ALL_SUPPORTED_PACKAGES
        private const val MAX_TREE_DEPTH = 26
        private const val MAX_NODES_PER_WINDOW = 260
        private const val MAX_TOTAL_NODES = 480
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
        val pkg = when {
            eventPkg != null && eventPkg in SUPPORTED_PACKAGES -> eventPkg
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

        val snapshot = captureCurrentSnapshotSync(
            preferredPackage = pkg,
            preferredWindowId = event.windowId,
            eventSourceRoot = resolveRootNode(event.source)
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
        for (root in roots) {
            val target = findMatchingClickableNode(root, control)
            if (target != null) {
                val ok = runCatching {
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                if (ok) return true
            }
        }
        return false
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
     * prioritizing floating offer overlay windows, the event's source window, and highest z-layer
     * so offer cards are always scanned before underlying map views.
     */
    private fun collectTargetRoots(
        preferredPackage: String?,
        preferredWindowId: Int,
        eventSourceRoot: AccessibilityNodeInfo?
    ): Pair<String, List<AccessibilityNodeInfo>> {
        val activeRoot = rootInActiveWindow
        val allWindows = runCatching { windows }.getOrNull().orEmpty()

        val resolvedPackage = when {
            preferredPackage != null && preferredPackage in SUPPORTED_PACKAGES -> preferredPackage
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

        // 1. Scan matching interactive windows sorted: event window first, then overlays, then highest layer
        val matchingWindows = allWindows
            .filter { w ->
                val pkg = w.root?.packageName?.toString()
                pkg != null && (pkg.equals(resolvedPackage, ignoreCase = true) || platform?.matchesPackage(pkg) == true)
            }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.id == preferredWindowId }
                    .thenByDescending { it.layer }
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
        var totalVisited = 0

        for (root in roots) {
            if (totalVisited >= MAX_TOTAL_NODES) break
            var windowVisited = 0

            fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > MAX_TREE_DEPTH || windowVisited >= MAX_NODES_PER_WINDOW || totalVisited >= MAX_TOTAL_NODES) {
                    return
                }
                windowVisited++
                totalVisited++

                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = text.ifEmpty { desc }

                if (text.isNotEmpty() && lines.lastOrNull() != text) {
                    lines.add(text)
                }
                if (desc.isNotEmpty() && !desc.equals(text, ignoreCase = true) && lines.lastOrNull() != desc) {
                    lines.add(desc)
                }

                if (node.isClickable && node.isEnabled && (label.isNotEmpty() || !node.viewIdResourceName.isNullOrEmpty())) {
                    controls.add(
                        CapturedControlNode(
                            controlId = node.viewIdResourceName ?: "node_$totalVisited",
                            label = label,
                            isClickable = true,
                            isEnabled = node.isEnabled
                        )
                    )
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

    private fun findMatchingClickableNode(
        root: AccessibilityNodeInfo,
        target: CapturedControlNode
    ): AccessibilityNodeInfo? {
        var visited = 0
        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > MAX_TREE_DEPTH || visited >= MAX_TOTAL_NODES) return null
            visited++

            val viewId = node.viewIdResourceName.orEmpty()
            val label = (node.text?.toString()?.trim().orEmpty())
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }

            val idMatches = target.controlId.isNotEmpty() && !target.controlId.startsWith("node_") && viewId == target.controlId
            val labelMatches = target.label.isNotEmpty() && label.equals(target.label, ignoreCase = true)

            if (idMatches || labelMatches) {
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

    private fun findClickableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 4) {
            if (current.isClickable && current.isEnabled) return current
            current = current.parent
            hops++
        }
        return null
    }
}
