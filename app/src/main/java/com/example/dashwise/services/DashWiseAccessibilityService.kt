package com.example.dashwise.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.model.DeliveryPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Real Android AccessibilityService scoped strictly to DoorDash, Uber Eats, and Shipt.
 * - ZERO Binder IPC or tree traversal on the Main UI Thread: onAccessibilityEvent only records
 *   lightweight event metadata and schedules a coalesced capture on a dedicated background worker.
 * - Deduplicates AccessibilityWindowInfo.root IPC lookups and enforces a 250ms per-scan time budget
 *   so noisy Google Maps / Dasher / Uber animations can never freeze or ANR DashWise.
 * - Captures on-demand API 30+ screenshots on a background executor (never mainExecutor) with a
 *   strict 2-second timeout so a dropped system callback can never hold pipeline locks indefinitely.
 * - Dispatches single verified ACTION_CLICK taps (with timeout-bounded gesture-tap fallback).
 * - Never stores customer addresses, PINs, signatures, or screenshots.
 */
class DashWiseAccessibilityService : AccessibilityService(), LivePlatformHardwareAccess {

    companion object {
        private val SUPPORTED_PACKAGES: Set<String> = DeliveryPlatform.ALL_SUPPORTED_PACKAGES
        private const val MAX_TREE_DEPTH = 30
        private const val MAX_NODES_PER_WINDOW = 420
        private const val MAX_TOTAL_NODES = 760
        private const val MAX_DESCENDANT_NODES = 36
        private const val MAX_TRAVERSAL_BUDGET_MS = 250L
        private const val CONTENT_EVENT_THROTTLE_MS = 250L
        private const val SCREENSHOT_TIMEOUT_MS = 2_000L
        private const val GESTURE_TAP_TIMEOUT_MS = 1_500L

        private val ACTION_TEXT_HINTS = listOf(
            "accept", "tap to accept", "decline", "confirm", "match", "tap to match", "request",
            "claim", "dismiss", "reject", "close", "no thanks", "pass", "skip", "yes", "go back", "cancel",
            "x", "✕", "×"
        )
        private val COUNTDOWN_TIMER_REGEX = Regex("""\s*\b\d{1,2}:\d{2}\b\s*""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }

    private data class PendingEventSignal(
        val eventPkg: String?,
        val eventType: Int,
        val windowId: Int,
        val eventText: String,
        val urgent: Boolean,
        val receivedUptimeMs: Long
    )

    private data class WindowEntry(
        val window: AccessibilityWindowInfo,
        val root: AccessibilityNodeInfo,
        val packageName: String
    )

    private val accessibilityExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashwise-a11y-worker").apply { isDaemon = true }
    }
    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashwise-screenshot-worker").apply { isDaemon = true }
    }
    private val accessibilityDispatcher = accessibilityExecutor.asCoroutineDispatcher()
    private val serviceScope = CoroutineScope(SupervisorJob() + accessibilityDispatcher)

    private val latestPendingEvent = AtomicReference<PendingEventSignal?>(null)
    @Volatile
    private var scheduledDrainJob: Job? = null
    @Volatile
    private var lastContentCaptureUptimeMs: Long = 0L

    private val coordinator: LiveAutomationCoordinator?
        get() = (application as? DashWiseApplication)?.container?.liveCoordinator

    override fun onServiceConnected() {
        super.onServiceConnected()
        coordinator?.onAccessibilityServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // CRITICAL: Runs on Android's Main UI Thread (shared with MainActivity).
        // Do ZERO Binder IPC (no rootInActiveWindow, no windows, no event.source traversal) here!
        val eventPkg = event.packageName?.toString()
        val eventType = event.eventType
        val windowId = event.windowId
        val isUrgent = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED

        val eventText = if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            event.text?.joinToString(" ")?.trim().orEmpty()
        } else {
            ""
        }

        val signal = PendingEventSignal(
            eventPkg = eventPkg,
            eventType = eventType,
            windowId = windowId,
            eventText = eventText,
            urgent = isUrgent,
            receivedUptimeMs = SystemClock.uptimeMillis()
        )
        val previous = latestPendingEvent.getAndSet(signal)
        // Preserve urgency if a noisy content event immediately followed a state-change event
        if (!isUrgent && previous != null && previous.urgent) {
            latestPendingEvent.compareAndSet(signal, signal.copy(urgent = true))
        }

        scheduleBackgroundDrain(immediate = isUrgent)
    }

    private fun scheduleBackgroundDrain(immediate: Boolean) {
        val currentJob = scheduledDrainJob
        if (currentJob != null && currentJob.isActive) {
            if (!immediate) return
            // An urgent state change arrived while a throttled delay may be waiting; launch drain
            // on the single-threaded accessibilityDispatcher (executes sequentially without overlap).
        }
        scheduledDrainJob = serviceScope.launch {
            while (true) {
                val pending = latestPendingEvent.getAndSet(null) ?: break
                if (!pending.urgent) {
                    val elapsed = SystemClock.uptimeMillis() - lastContentCaptureUptimeMs
                    val waitMs = CONTENT_EVENT_THROTTLE_MS - elapsed
                    if (waitMs > 0L) {
                        delay(waitMs)
                        // Re-check if a newer signal superseded this one while waiting
                        val newer = latestPendingEvent.getAndSet(null) ?: pending
                        processEventOnWorker(newer)
                        continue
                    }
                }
                processEventOnWorker(pending)
            }
        }
    }

    private fun processEventOnWorker(signal: PendingEventSignal) {
        lastContentCaptureUptimeMs = SystemClock.uptimeMillis()

        val windowEntries = snapshotWindowsOnce()
        val activeWindow = windowEntries.firstOrNull { it.window.isActive }
        val activeLayer = activeWindow?.window?.layer ?: 0
        val activeRoot = activeWindow?.root ?: runCatching { rootInActiveWindow }.getOrNull()
        val activeWindowPkg = activeWindow?.packageName ?: activeRoot?.packageName?.toString()

        val overlayPkg = findVisiblePlatformOverlayPackage(windowEntries, activeLayer, activeWindowPkg)
        val eventPkg = signal.eventPkg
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
                !hasAnyVisibleSupportedPlatformWindow(windowEntries, activeWindowPkg)
            ) {
                coordinator?.onPlatformLeftForeground()
            }
            return
        }

        // Forward Shipt/platform toast confirmations and slide-to-deliver scroll gestures
        if (signal.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && signal.eventText.isNotEmpty()) {
            coordinator?.onPlatformInteractionEvent(pkg, signal.eventText, isSlideGesture = false)
        } else if (signal.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            coordinator?.onPlatformInteractionEvent(pkg, signal.eventText, isSlideGesture = true)
        }

        val targetPkg = if (overlayPkg != null && overlayPkg != pkg) overlayPkg else pkg
        val snapshot = captureCurrentSnapshotSync(
            preferredPackage = targetPkg,
            preferredWindowId = if (targetPkg == eventPkg) signal.windowId else -1,
            preloadedWindows = windowEntries,
            preloadedActiveRoot = activeRoot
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
        serviceScope.cancel()
        accessibilityDispatcher.close()
        accessibilityExecutor.shutdownNow()
        screenshotExecutor.shutdownNow()
        super.onDestroy()
    }

    override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot =
        withContext(accessibilityDispatcher) {
            captureCurrentSnapshotSync(
                preferredPackage = null,
                preferredWindowId = -1,
                preloadedWindows = null,
                preloadedActiveRoot = null
            )
        }

    override suspend fun dispatchTap(control: CapturedControlNode): Boolean =
        withContext(accessibilityDispatcher) {
            val roots = collectTargetRoots(
                preferredPackage = null,
                preferredWindowId = -1,
                preloadedWindows = null,
                preloadedActiveRoot = null
            ).second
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
                    if (clicked) return@withContext true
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
                return@withContext false
            }

            dispatchSingleTapGesture(cx, cy)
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

        return withTimeoutOrNull(GESTURE_TAP_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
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
        } ?: false
    }

    override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val targetPlatform = DeliveryPlatform.fromPackage(expectedPackage) ?: return null
        val isAuthorizedVisible = withContext(accessibilityDispatcher) {
            isPlatformWindowVisible(targetPlatform)
        }
        // Strict security invariant: NEVER take screenshots outside authorized delivery platform foreground/overlay
        if (!isAuthorizedVisible) {
            return null
        }

        return withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    // CRITICAL: Run callback + 10MB hardware->software bitmap copy on screenshotExecutor, NEVER mainExecutor!
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        screenshotExecutor,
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
                                if (cont.isActive) {
                                    cont.resume(bmp)
                                } else {
                                    bmp?.recycle()
                                }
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
    }

    private fun snapshotWindowsOnce(): List<WindowEntry> {
        val rawWindows = runCatching { windows }.getOrNull().orEmpty()
        if (rawWindows.isEmpty()) return emptyList()
        val entries = ArrayList<WindowEntry>(rawWindows.size)
        for (w in rawWindows) {
            val root = runCatching { w.root }.getOrNull() ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isNotEmpty()) {
                entries.add(WindowEntry(w, root, pkg))
            }
        }
        return entries
    }

    private fun isFloatingPlatformOverlay(
        entry: WindowEntry,
        activeWindowLayer: Int,
        activePkg: String?
    ): Boolean {
        if (entry.packageName !in SUPPORTED_PACKAGES) return false
        if (entry.window.type == AccessibilityWindowInfo.TYPE_SYSTEM) return true
        return activePkg != null &&
            !entry.packageName.equals(activePkg, ignoreCase = true) &&
            entry.window.layer > activeWindowLayer
    }

    private fun findVisiblePlatformOverlayPackage(
        entries: List<WindowEntry>,
        activeWindowLayer: Int,
        activePkg: String?
    ): String? {
        return entries
            .filter { entry -> isFloatingPlatformOverlay(entry, activeWindowLayer, activePkg) }
            .maxByOrNull { it.window.layer }
            ?.packageName
    }

    private fun hasAnyVisibleSupportedPlatformWindow(
        entries: List<WindowEntry>,
        activePkg: String?
    ): Boolean {
        if (activePkg != null && activePkg in SUPPORTED_PACKAGES) return true
        return entries.any { it.packageName in SUPPORTED_PACKAGES }
    }

    private fun isPlatformWindowVisible(platform: DeliveryPlatform): Boolean {
        val activePkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (activePkg != null && platform.matchesPackage(activePkg)) return true
        val entries = snapshotWindowsOnce()
        return entries.any { platform.matchesPackage(it.packageName) }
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
        preloadedWindows: List<WindowEntry>?,
        preloadedActiveRoot: AccessibilityNodeInfo?
    ): Pair<String, List<AccessibilityNodeInfo>> {
        val entries = preloadedWindows ?: snapshotWindowsOnce()
        val activeEntry = entries.firstOrNull { it.window.isActive }
        val activeRoot = preloadedActiveRoot ?: activeEntry?.root ?: runCatching { rootInActiveWindow }.getOrNull()
        val activeLayer = activeEntry?.window?.layer ?: 0
        val activePkg = activeEntry?.packageName ?: activeRoot?.packageName?.toString()

        val topPlatformOverlayPkg = findVisiblePlatformOverlayPackage(entries, activeLayer, activePkg)

        val resolvedPackage = when {
            preferredPackage != null && preferredPackage in SUPPORTED_PACKAGES -> preferredPackage
            topPlatformOverlayPkg != null -> topPlatformOverlayPkg
            activePkg != null && activePkg in SUPPORTED_PACKAGES -> activePkg
            else -> entries
                .sortedByDescending { it.window.layer }
                .firstOrNull { it.packageName in SUPPORTED_PACKAGES }
                ?.packageName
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
        val matchingEntries = entries
            .filter { entry ->
                entry.packageName.equals(resolvedPackage, ignoreCase = true) ||
                    platform?.matchesPackage(entry.packageName) == true
            }
            .sortedWith(
                compareByDescending<WindowEntry> { it.window.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                    .thenByDescending { it.window.layer }
                    .thenByDescending { it.window.id == preferredWindowId }
                    .thenByDescending { it.window.isActive }
            )

        for (entry in matchingEntries) {
            if (seenWindowIds.add(entry.window.id)) {
                roots.add(entry.root)
            }
        }

        // 2. Fallback to rootInActiveWindow if matching and not yet included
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
        preloadedWindows: List<WindowEntry>?,
        preloadedActiveRoot: AccessibilityNodeInfo?
    ): CapturedScreenSnapshot {
        val (pkg, roots) = collectTargetRoots(
            preferredPackage = preferredPackage,
            preferredWindowId = preferredWindowId,
            preloadedWindows = preloadedWindows,
            preloadedActiveRoot = preloadedActiveRoot
        )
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
        val deadlineUptimeMs = SystemClock.uptimeMillis() + MAX_TRAVERSAL_BUDGET_MS

        for (root in roots) {
            if (totalVisited >= MAX_TOTAL_NODES || SystemClock.uptimeMillis() >= deadlineUptimeMs) break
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
                if (node == null ||
                    depth > MAX_TREE_DEPTH ||
                    windowVisited >= MAX_NODES_PER_WINDOW ||
                    totalVisited >= MAX_TOTAL_NODES ||
                    (totalVisited and 15 == 0 && SystemClock.uptimeMillis() >= deadlineUptimeMs)
                ) {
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

                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (windowVisited >= MAX_NODES_PER_WINDOW || totalVisited >= MAX_TOTAL_NODES) break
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
        var visited = 0
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > maxDepth || visited >= MAX_DESCENDANT_NODES || (parts.size >= 10 && actionParts.size >= 2)) {
                return
            }
            visited++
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
            val count = n.childCount
            for (i in 0 until count) {
                if (visited >= MAX_DESCENDANT_NODES) break
                walk(n.getChild(i), d + 1)
            }
        }
        val rootChildren = root.childCount
        for (i in 0 until rootChildren) {
            if (visited >= MAX_DESCENDANT_NODES) break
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
        val deadlineUptimeMs = SystemClock.uptimeMillis() + MAX_TRAVERSAL_BUDGET_MS

        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null ||
                depth > MAX_TREE_DEPTH ||
                visited >= MAX_TOTAL_NODES ||
                (visited and 15 == 0 && SystemClock.uptimeMillis() >= deadlineUptimeMs)
            ) {
                return null
            }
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

            val count = node.childCount
            for (i in 0 until count) {
                val found = search(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }
        return search(root, 0)
    }

    private fun stripCountdownTimer(label: String): String {
        return label.replace(COUNTDOWN_TIMER_REGEX, " ").replace(WHITESPACE_REGEX, " ").trim()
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
