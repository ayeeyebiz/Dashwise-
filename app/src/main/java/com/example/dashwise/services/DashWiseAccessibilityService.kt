package com.example.dashwise.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.diagnostics.OfferPipelineLogger
import com.example.dashwise.diagnostics.OfferPipelineStage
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
        private val SUPPORTED_PACKAGES: Set<String> = DeliveryPlatform.ACTIVE_LIVE_PACKAGES
        private const val MAX_TREE_DEPTH = 32
        private const val MAX_NODES_PER_WINDOW = 700
        private const val MAX_TOTAL_NODES = 1100
        private const val MAX_DESCENDANT_NODES = 36
        private const val MAX_TRAVERSAL_BUDGET_MS = 500L
        private const val TAP_SEARCH_MAX_NODES = 1400
        private const val TAP_SEARCH_BUDGET_MS = 800L
        private const val CONTENT_EVENT_THROTTLE_MS = 250L
        private const val SCREENSHOT_TIMEOUT_MS = 2_000L
        private const val GESTURE_TAP_TIMEOUT_MS = 1_500L

        private val ACTION_TEXT_HINTS = listOf(
            "accept", "tap to accept", "decline", "confirm", "match", "tap to match", "request",
            "claim", "dismiss", "reject", "close", "no thanks", "pass", "skip", "yes", "go back", "cancel",
            "pause orders", "pause dash", "resume dash", "resume dashing",
            "stop new requests", "pause requests", "take a break", "go offline", "go online", "resume requests",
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
        val packageName: String,
        val bounds: FloatingWindowOcclusionResolver.ScreenBox,
        val isPip: Boolean,
        val windowType: Int,
        val layer: Int
    )

    private val accessibilityExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashwise-a11y-worker").apply { isDaemon = true }
    }
    private val actionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashwise-a11y-action-worker").apply { isDaemon = true }
    }
    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashwise-screenshot-worker").apply { isDaemon = true }
    }
    private val accessibilityDispatcher = accessibilityExecutor.asCoroutineDispatcher()
    private val actionDispatcher = actionExecutor.asCoroutineDispatcher()
    private val mainHandler = Handler(Looper.getMainLooper())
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
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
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
        coordinator?.ensureAccessibilityServiceAttached(this)

        val windowEntries = snapshotWindowsOnce()
        val activeWindow = windowEntries.firstOrNull { it.window.isActive }
        val activeLayer = activeWindow?.layer ?: 0
        val activeRoot = activeWindow?.root ?: runCatching { rootInActiveWindow }.getOrNull()
        val activeWindowPkg = activeWindow?.packageName ?: activeRoot?.packageName?.toString()
        val (screenW, screenH) = getDisplayDimensions()

        val overlayPkg = findVisiblePlatformOverlayPackage(windowEntries, activeLayer, activeWindowPkg)
        val activeIsSupported = activeWindowPkg != null && activeWindowPkg in SUPPORTED_PACKAGES
        val activeIsFloatingForeign = activeWindow != null &&
            activeWindow.packageName !in SUPPORTED_PACKAGES &&
            !isFullscreenForeignApp(activeWindow, screenW, screenH)
        val fallbackVisibleSupportedPkg = if (activeIsFloatingForeign || activeWindow == null) {
            windowEntries
                .filter { it.packageName in SUPPORTED_PACKAGES }
                .maxByOrNull { it.layer }
                ?.packageName
        } else {
            null
        }
        val eventPkg = signal.eventPkg
        val pkg = when {
            // Prioritize a substantial floating platform offer overlay even when another app is underneath
            overlayPkg != null -> overlayPkg
            eventPkg != null && eventPkg in SUPPORTED_PACKAGES -> eventPkg
            activeIsSupported -> activeWindowPkg
            // Keep tracking DoorDash/Shipt even when a floating video/PiP window (e.g. Sling) temporarily holds focus
            fallbackVisibleSupportedPkg != null -> fallbackVisibleSupportedPkg
            else -> eventPkg ?: activeWindowPkg
        } ?: return

        // Hide floating overlay only when a fullscreen non-platform app genuinely replaces DoorDash/Shipt
        // (never because a floating video / PiP window received focus or DoorDash briefly redrew a root)
        if (pkg !in SUPPORTED_PACKAGES) {
            if (!isTransientOrOwnPackage(pkg) &&
                windowEntries.isNotEmpty() &&
                !hasAnyVisibleSupportedPlatformWindow(windowEntries, activeWindowPkg) &&
                hasFullscreenForeignApp(windowEntries, screenW, screenH)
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

        val targetPkg = overlayPkg ?: pkg
        val snapshot = captureCurrentSnapshotSync(
            preferredPackage = targetPkg,
            preferredWindowId = if (targetPkg == eventPkg) signal.windowId else -1,
            preloadedWindows = windowEntries,
            preloadedActiveRoot = activeRoot
        )
        if (snapshot.isReadableForeground && !snapshot.isBlankOrError) {
            coordinator?.onLiveScreenSnapshot(snapshot)
        } else {
            OfferPipelineLogger.shared.logFailure(
                stage = OfferPipelineStage.SCREEN_TEXT,
                reason = "Snapshot unreadable or blank (readable=${snapshot.isReadableForeground}, blank=${snapshot.isBlankOrError})",
                platform = DeliveryPlatform.fromPackage(targetPkg)
            )
        }
    }

    override fun onInterrupt() {
        coordinator?.hideAllOverlays()
    }

    override fun onDestroy() {
        coordinator?.onAccessibilityServiceDisconnected()
        serviceScope.cancel()
        accessibilityDispatcher.close()
        actionDispatcher.close()
        accessibilityExecutor.shutdownNow()
        actionExecutor.shutdownNow()
        screenshotExecutor.shutdownNow()
        super.onDestroy()
    }

    override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot =
        withContext(actionDispatcher) {
            captureCurrentSnapshotSync(
                preferredPackage = null,
                preferredWindowId = -1,
                preloadedWindows = null,
                preloadedActiveRoot = null
            )
        }

    override suspend fun readCurrentSnapshotForPlatform(platform: DeliveryPlatform): CapturedScreenSnapshot =
        withContext(actionDispatcher) {
            captureCurrentSnapshotSync(
                preferredPackage = platform.packageName,
                preferredWindowId = -1,
                preloadedWindows = null,
                preloadedActiveRoot = null
            )
        }

    override fun isPlatformAppInstalled(platform: DeliveryPlatform): Boolean {
        return platform.packageNames.any { pkg ->
            runCatching { packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
        }
    }

    override suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean =
        withContext(actionDispatcher) {
            val launchIntent = platform.packageNames.firstNotNullOfOrNull { pkg ->
                runCatching { packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
            } ?: return@withContext false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            runCatching {
                startActivity(launchIntent)
                true
            }.getOrDefault(false)
        }

    override suspend fun swipeUpBottomSheet(): Boolean =
        withContext(actionDispatcher) {
            val dm = resources.displayMetrics
            val w = dm.widthPixels.coerceAtLeast(720).toFloat()
            val h = dm.heightPixels.coerceAtLeast(1280).toFloat()
            val startX = w * 0.5f
            val startY = h * 0.88f
            val endY = h * 0.34f
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(startX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            withTimeoutOrNull(GESTURE_TAP_TIMEOUT_MS) {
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
                            mainHandler
                        )
                    }.getOrDefault(false)
                    if (!started && cont.isActive) {
                        cont.resume(false)
                    }
                }
            } ?: false
        }

    override suspend fun dispatchTap(control: CapturedControlNode): Boolean =
        withContext(actionDispatcher) {
            val windowEntries = snapshotWindowsOnce()
            val preferredPkg = control.packageName.ifBlank { null }
            val targetPlatform = preferredPkg?.let { DeliveryPlatform.fromPackage(it) }
            val occluders = findObstructingFloatingWindows(
                entries = windowEntries,
                targetPackage = preferredPkg,
                targetPlatform = targetPlatform
            )

            // Controls synthesized directly from on-device ML Kit OCR bounding boxes don't exist in
            // AccessibilityNodeInfo — dispatch a direct gesture tap, avoiding any floating video overlay.
            if (control.controlId.startsWith("ocr_") && control.hasValidBounds) {
                val targetBox = FloatingWindowOcclusionResolver.ScreenBox(
                    control.boundsLeft, control.boundsTop, control.boundsRight, control.boundsBottom
                )
                val safePt = FloatingWindowOcclusionResolver.pickUnobstructedTapPoint(
                    target = targetBox,
                    occluders = occluders,
                    preferredX = control.centerX,
                    preferredY = control.centerY
                )
                if (safePt == null) {
                    OfferPipelineLogger.shared.logFailure(
                        stage = OfferPipelineStage.OVERLAY,
                        reason = "OCR tap blocked by floating window",
                        platform = targetPlatform
                    )
                    coordinator?.onTapBlockedByFloatingWindow(control.label)
                    return@withContext false
                }
                return@withContext dispatchSingleTapGesture(safePt.first, safePt.second)
            }

            val roots = collectTargetRoots(
                preferredPackage = preferredPkg,
                preferredWindowId = -1,
                preloadedWindows = windowEntries,
                preloadedActiveRoot = null
            ).second

            val rankedCandidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
            for (root in roots) {
                rankedCandidates.addAll(findRankedMatchingClickableNodes(root, control, maxCandidates = 3))
            }
            rankedCandidates.sortByDescending { it.second }

            val bestTarget = rankedCandidates.firstOrNull()?.first
            var matchedBoundsRect: Rect? = null
            if (bestTarget != null) {
                val rect = Rect()
                bestTarget.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    matchedBoundsRect = rect
                }
            }

            // Never click an oversized screen/sheet wrapper when we captured a compact button control;
            // fall straight through to a precise gesture tap on the button's exact coordinates instead.
            val matchedIsOversizedWrapper = matchedBoundsRect != null &&
                control.hasValidBounds &&
                !control.isOversizedContainer &&
                (isOversizedWrapperRect(matchedBoundsRect) ||
                    (matchedBoundsRect.width().toLong() * matchedBoundsRect.height().toLong()) >
                    maxOf(control.boundsArea * 3L, 260_000L))

            // 1. Always prefer Binder ACTION_CLICK first (up to 4 compact hops across top candidates):
            //    ACTION_CLICK goes straight to DoorDash/Shipt's window and COMPLETELY bypasses floating videos / PiP!
            val triedTargets = HashSet<AccessibilityNodeInfo>()
            for ((candidate, _) in rankedCandidates.take(3)) {
                if (!triedTargets.add(candidate)) continue
                val candRect = Rect()
                candidate.getBoundsInScreen(candRect)
                val candOversized = candRect.width() > 0 && candRect.height() > 0 &&
                    control.hasValidBounds &&
                    !control.isOversizedContainer &&
                    (isOversizedWrapperRect(candRect) ||
                        (candRect.width().toLong() * candRect.height().toLong()) >
                        maxOf(control.boundsArea * 3L, 260_000L))
                if (candOversized) continue
                if (performClickUpTree(candidate, maxHops = 4)) {
                    return@withContext true
                }
            }

            val gestureX: Float?
            val gestureY: Float?
            val targetBox: FloatingWindowOcclusionResolver.ScreenBox?
            if (matchedBoundsRect != null && !matchedIsOversizedWrapper &&
                matchedBoundsRect.width() > 0 && matchedBoundsRect.height() > 0
            ) {
                gestureX = matchedBoundsRect.exactCenterX()
                gestureY = matchedBoundsRect.exactCenterY()
                targetBox = FloatingWindowOcclusionResolver.ScreenBox(
                    matchedBoundsRect.left, matchedBoundsRect.top, matchedBoundsRect.right, matchedBoundsRect.bottom
                )
            } else if (control.hasValidBounds && !control.isOversizedContainer) {
                gestureX = control.centerX
                gestureY = control.centerY
                targetBox = FloatingWindowOcclusionResolver.ScreenBox(
                    control.boundsLeft, control.boundsTop, control.boundsRight, control.boundsBottom
                )
            } else if (control.hasValidBounds) {
                gestureX = control.centerX
                gestureY = control.centerY
                targetBox = null
            } else {
                gestureX = null
                gestureY = null
                targetBox = null
            }

            // 2. Gesture fallback for custom Compose/animated buttons that ignore ACTION_CLICK.
            //    If a floating video / PiP window covers the button center, tap an unobstructed part of the button;
            //    if the entire button is buried under the video, abort safely instead of tapping Sling!
            if (gestureX != null && gestureY != null) {
                val safePt = FloatingWindowOcclusionResolver.pickUnobstructedTapPoint(
                    target = targetBox,
                    occluders = occluders,
                    preferredX = gestureX,
                    preferredY = gestureY
                )
                if (safePt == null) {
                    coordinator?.onTapBlockedByFloatingWindow(control.label)
                    return@withContext false
                }
                return@withContext dispatchSingleTapGesture(safePt.first, safePt.second)
            }
            false
        }

    private fun isOversizedWrapperRect(rect: Rect): Boolean {
        val w = rect.width()
        val h = rect.height()
        if (w <= 0 || h <= 0) return false
        return (h > 420 && w > 650) || (w.toLong() * h.toLong() > 420_000L)
    }

    private fun performClickUpTree(startNode: AccessibilityNodeInfo, maxHops: Int = 4): Boolean {
        val startRect = Rect()
        startNode.getBoundsInScreen(startRect)
        val startCompact = startRect.width() > 0 && startRect.height() > 0 && !isOversizedWrapperRect(startRect)
        val startArea = if (startCompact) startRect.width().toLong() * startRect.height().toLong() else 0L

        var current: AccessibilityNodeInfo? = startNode
        var hops = 0
        while (current != null && hops < maxHops) {
            if (hops > 0 && startCompact) {
                val parentRect = Rect()
                current.getBoundsInScreen(parentRect)
                val parentArea = parentRect.width().toLong() * parentRect.height().toLong()
                if (isOversizedWrapperRect(parentRect) || (startArea > 0L && parentArea > maxOf(startArea * 4L, 260_000L))) {
                    // Never climb into a giant outer container that swallows ACTION_CLICK without activating the button
                    break
                }
            }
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
        val stroke = GestureDescription.StrokeDescription(path, 0L, 75L)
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
                        mainHandler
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
        val occluders = withContext(accessibilityDispatcher) {
            val entries = snapshotWindowsOnce()
            val activePkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            val isVisible = (activePkg != null && targetPlatform.matchesPackage(activePkg)) ||
                entries.any { targetPlatform.matchesPackage(it.packageName) }
            if (!isVisible) return@withContext null
            findObstructingFloatingWindows(
                entries = entries,
                targetPackage = expectedPackage,
                targetPlatform = targetPlatform
            )
        } ?: return null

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
                                        val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, occluders.isNotEmpty())
                                        hwBitmap?.recycle()
                                        if (swBitmap != null && occluders.isNotEmpty()) {
                                            maskFloatingWindowRegions(swBitmap, occluders)
                                        }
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

    private fun maskFloatingWindowRegions(
        mutableBitmap: Bitmap,
        occluders: List<FloatingWindowOcclusionResolver.ScreenBox>
    ) {
        val canvas = Canvas(mutableBitmap)
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        val bw = mutableBitmap.width.toFloat()
        val bh = mutableBitmap.height.toFloat()
        for (box in occluders) {
            val l = box.left.toFloat().coerceIn(0f, bw)
            val t = box.top.toFloat().coerceIn(0f, bh)
            val r = box.right.toFloat().coerceIn(0f, bw)
            val b = box.bottom.toFloat().coerceIn(0f, bh)
            if (r > l && b > t) {
                canvas.drawRect(l, t, r, b, paint)
            }
        }
    }

    private fun getDisplayDimensions(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private fun isTransientOrOwnPackage(pkg: String): Boolean {
        return pkg == applicationContext.packageName ||
            pkg == "com.android.systemui" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true)
    }

    private fun isFullscreenForeignApp(entry: WindowEntry, screenW: Int, screenH: Int): Boolean {
        if (entry.packageName in SUPPORTED_PACKAGES || isTransientOrOwnPackage(entry.packageName)) return false
        return FloatingWindowOcclusionResolver.isFullscreenForegroundApp(
            isInPictureInPictureMode = entry.isPip,
            isApplicationWindowType = entry.windowType == AccessibilityWindowInfo.TYPE_APPLICATION,
            bounds = entry.bounds,
            screenWidth = screenW,
            screenHeight = screenH
        )
    }

    private fun hasFullscreenForeignApp(entries: List<WindowEntry>, screenW: Int, screenH: Int): Boolean {
        return entries.any { isFullscreenForeignApp(it, screenW, screenH) }
    }

    private fun findObstructingFloatingWindows(
        entries: List<WindowEntry>,
        targetPackage: String?,
        targetPlatform: DeliveryPlatform?
    ): List<FloatingWindowOcclusionResolver.ScreenBox> {
        if (entries.isEmpty()) return emptyList()
        val (screenW, screenH) = getDisplayDimensions()
        val targetLayer = entries
            .filter { entry ->
                (targetPackage != null && entry.packageName.equals(targetPackage, ignoreCase = true)) ||
                    (targetPlatform != null && targetPlatform.matchesPackage(entry.packageName)) ||
                    (targetPackage == null && targetPlatform == null && entry.packageName in SUPPORTED_PACKAGES)
            }
            .maxOfOrNull { it.layer } ?: 0

        return entries.mapNotNull { entry ->
            val isTarget = (targetPackage != null && entry.packageName.equals(targetPackage, ignoreCase = true)) ||
                (targetPlatform != null && targetPlatform.matchesPackage(entry.packageName)) ||
                entry.packageName in SUPPORTED_PACKAGES
            if (isTarget) return@mapNotNull null
            if (entry.packageName == applicationContext.packageName ||
                entry.packageName.contains("inputmethod", ignoreCase = true) ||
                entry.packageName.contains("keyboard", ignoreCase = true)
            ) {
                return@mapNotNull null
            }
            val isFloating = FloatingWindowOcclusionResolver.isFloatingVideoOrOverlay(
                isInPictureInPictureMode = entry.isPip,
                isSystemWindowType = entry.windowType == AccessibilityWindowInfo.TYPE_SYSTEM,
                isApplicationWindowType = entry.windowType == AccessibilityWindowInfo.TYPE_APPLICATION,
                windowLayer = entry.layer,
                targetWindowLayer = targetLayer,
                bounds = entry.bounds,
                screenWidth = screenW,
                screenHeight = screenH
            )
            if (isFloating) entry.bounds else null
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
                val rect = Rect()
                runCatching { w.getBoundsInScreen(rect) }
                val isPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { w.isInPictureInPictureMode }.getOrDefault(false)
                } else {
                    false
                }
                val wType = runCatching { w.type }.getOrDefault(AccessibilityWindowInfo.TYPE_APPLICATION)
                val wLayer = runCatching { w.layer }.getOrDefault(0)
                entries.add(
                    WindowEntry(
                        window = w,
                        root = root,
                        packageName = pkg,
                        bounds = FloatingWindowOcclusionResolver.ScreenBox(rect.left, rect.top, rect.right, rect.bottom),
                        isPip = isPip,
                        windowType = wType,
                        layer = wLayer
                    )
                )
            }
        }
        return entries
    }

    private fun isSubstantialFloatingWindow(entry: WindowEntry): Boolean {
        return entry.bounds.width >= 240 && entry.bounds.height >= 200
    }

    private fun isFloatingPlatformOverlay(
        entry: WindowEntry,
        activeWindowLayer: Int,
        activePkg: String?
    ): Boolean {
        if (entry.packageName !in SUPPORTED_PACKAGES) return false
        if (!isSubstantialFloatingWindow(entry)) return false
        if (entry.windowType == AccessibilityWindowInfo.TYPE_SYSTEM) return true
        return activePkg != null &&
            !entry.packageName.equals(activePkg, ignoreCase = true) &&
            entry.layer > activeWindowLayer
    }

    private fun findVisiblePlatformOverlayPackage(
        entries: List<WindowEntry>,
        activeWindowLayer: Int,
        activePkg: String?
    ): String? {
        return entries
            .filter { entry -> isFloatingPlatformOverlay(entry, activeWindowLayer, activePkg) }
            .maxByOrNull { it.layer }
            ?.packageName
    }

    private fun hasAnyVisibleSupportedPlatformWindow(
        entries: List<WindowEntry>,
        activePkg: String?
    ): Boolean {
        if (activePkg != null && activePkg in SUPPORTED_PACKAGES) return true
        return entries.any { it.packageName in SUPPORTED_PACKAGES }
    }

    private data class TargetRootsResult(
        val packageName: String,
        val roots: List<AccessibilityNodeInfo>,
        val hasSubstantialFloatingOverlay: Boolean
    )

    /**
     * Collects all interactive root nodes belonging to the target delivery platform,
     * prioritizing floating offer overlay windows (e.g. Uber Driver "Appear on top"),
     * highest z-layer modal sheets, and the event's source window so offer cards and decline
     * confirmation sheets are always scanned BEFORE underlying map views.
     */
    private fun collectTargetRootsWithMetadata(
        preferredPackage: String?,
        preferredWindowId: Int,
        preloadedWindows: List<WindowEntry>?,
        preloadedActiveRoot: AccessibilityNodeInfo?
    ): TargetRootsResult {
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
            return TargetRootsResult("", emptyList(), false)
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

        val hasFloating = matchingEntries.any { entry ->
            isFloatingPlatformOverlay(entry, activeLayer, activePkg)
        }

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

        return TargetRootsResult(resolvedPackage, roots, hasFloating)
    }

    private fun collectTargetRoots(
        preferredPackage: String?,
        preferredWindowId: Int,
        preloadedWindows: List<WindowEntry>?,
        preloadedActiveRoot: AccessibilityNodeInfo?
    ): Pair<String, List<AccessibilityNodeInfo>> {
        val result = collectTargetRootsWithMetadata(
            preferredPackage = preferredPackage,
            preferredWindowId = preferredWindowId,
            preloadedWindows = preloadedWindows,
            preloadedActiveRoot = preloadedActiveRoot
        )
        return result.packageName to result.roots
    }

    private fun captureCurrentSnapshotSync(
        preferredPackage: String?,
        preferredWindowId: Int,
        preloadedWindows: List<WindowEntry>?,
        preloadedActiveRoot: AccessibilityNodeInfo?
    ): CapturedScreenSnapshot {
        val targetResult = collectTargetRootsWithMetadata(
            preferredPackage = preferredPackage,
            preferredWindowId = preferredWindowId,
            preloadedWindows = preloadedWindows,
            preloadedActiveRoot = preloadedActiveRoot
        )
        val pkg = targetResult.packageName
        val roots = targetResult.roots
        if (pkg.isEmpty() || roots.isEmpty()) {
            return CapturedScreenSnapshot(
                packageName = "",
                screenText = "",
                controls = emptyList(),
                isReadableForeground = false,
                isBlankOrError = true,
                isFloatingOverlay = false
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
                            boundsBottom = rect.bottom,
                            packageName = pkg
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
                val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    node.stateDescription?.toString()?.trim().orEmpty()
                } else {
                    ""
                }
                val ownLabel = text.ifEmpty { desc }.ifEmpty { stateDesc }

                if (text.isNotEmpty() && lines.lastOrNull() != text) {
                    lines.add(text)
                }
                if (desc.isNotEmpty() && !desc.equals(text, ignoreCase = true) && lines.lastOrNull() != desc) {
                    lines.add(desc)
                }
                if (stateDesc.isNotEmpty() &&
                    !stateDesc.equals(text, ignoreCase = true) &&
                    !stateDesc.equals(desc, ignoreCase = true) &&
                    lines.lastOrNull() != stateDesc
                ) {
                    lines.add(stateDesc)
                }

                val isNodeClickable = node.isClickable || hasClickAction(node)
                if (isNodeClickable && node.isEnabled) {
                    val nodeRect = Rect()
                    node.getBoundsInScreen(nodeRect)
                    val isGiantWrapper = isOversizedWrapperRect(nodeRect)
                    // Aggregate descendant labels ONLY on compact button containers (depth <= 3) —
                    // or Uber's full-card offer containers — so giant DoorDash sheet/header wrappers
                    // NEVER steal "Accept" / "Decline" labels from the real compact buttons inside them!
                    val effectiveLabel = when {
                        ownLabel.isNotEmpty() -> ownLabel
                        !isGiantWrapper -> collectDescendantLabel(node, maxDepth = 3)
                        else -> ""
                    }
                    if (effectiveLabel.isNotEmpty() || (!isGiantWrapper && !node.viewIdResourceName.isNullOrEmpty())) {
                        recordControl(node, effectiveLabel, totalVisited)
                    } else if (!isGiantWrapper) {
                        // Capture unlabeled small clickable icon buttons (e.g. Uber Driver's top-right X decline icon)
                        val w = nodeRect.width()
                        val h = nodeRect.height()
                        if (w in 32..260 && h in 32..260) {
                            recordControl(node, "", totalVisited)
                        }
                    }
                } else if (ownLabel.isNotEmpty() && isLikelyActionLabel(ownLabel)) {
                    // Non-clickable TextView inside a compact clickable button parent -> capture compact parent,
                    // or fall back to the TextView's own compact screen bounds (NEVER attach to a giant wrapper!).
                    val clickableParent = findCompactClickableSelfOrParent(node)
                    if (clickableParent != null && clickableParent.isEnabled) {
                        recordControl(clickableParent, ownLabel, totalVisited)
                    } else if (node.isEnabled) {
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
            capturedAt = System.currentTimeMillis(),
            isFloatingOverlay = targetResult.hasSubstantialFloatingOverlay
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

    private fun findRankedMatchingClickableNodes(
        root: AccessibilityNodeInfo,
        target: CapturedControlNode,
        maxCandidates: Int = 3
    ): List<Pair<AccessibilityNodeInfo, Int>> {
        var visited = 0
        val targetBounds = Rect(target.boundsLeft, target.boundsTop, target.boundsRight, target.boundsBottom)
        val targetArea = if (target.hasValidBounds) {
            targetBounds.width().toLong() * targetBounds.height().toLong()
        } else {
            0L
        }
        val normalizedTarget = stripCountdownTimer(target.label)
        val deadlineUptimeMs = SystemClock.uptimeMillis() + TAP_SEARCH_BUDGET_MS

        val matchesList = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        val seenNodes = HashSet<AccessibilityNodeInfo>()

        fun search(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null ||
                depth > MAX_TREE_DEPTH ||
                visited >= TAP_SEARCH_MAX_NODES ||
                (visited and 15 == 0 && SystemClock.uptimeMillis() >= deadlineUptimeMs)
            ) {
                return
            }
            visited++

            val viewId = node.viewIdResourceName.orEmpty()
            val ownLabel = (node.text?.toString()?.trim().orEmpty())
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            val isSelfClickable = node.isClickable || hasClickAction(node)
            val nodeRect = Rect()
            node.getBoundsInScreen(nodeRect)
            val nodeIsGiant = isOversizedWrapperRect(nodeRect)
            val descendantLabel = if (ownLabel.isEmpty() && isSelfClickable && (!nodeIsGiant || target.isOversizedContainer)) {
                collectDescendantLabel(node, maxDepth = 3)
            } else {
                ""
            }
            val effectiveLabel = ownLabel.ifEmpty { descendantLabel }

            val normalizedOwn = stripCountdownTimer(ownLabel)
            val normalizedEffective = stripCountdownTimer(effectiveLabel)

            val idMatches = target.controlId.isNotEmpty() &&
                !target.controlId.startsWith("node_") &&
                viewId == target.controlId

            val exactOwnLabelMatch = target.label.isNotEmpty() && (
                ownLabel.equals(target.label, ignoreCase = true) ||
                    (normalizedTarget.isNotEmpty() && normalizedOwn.equals(normalizedTarget, ignoreCase = true))
                )
            val exactEffectiveLabelMatch = target.label.isNotEmpty() && (
                effectiveLabel.equals(target.label, ignoreCase = true) ||
                    (normalizedTarget.isNotEmpty() && normalizedEffective.equals(normalizedTarget, ignoreCase = true))
                )
            val partialLabelMatch = target.label.isNotEmpty() && (
                (effectiveLabel.length <= 36 && effectiveLabel.contains(target.label, ignoreCase = true)) ||
                    (normalizedTarget.length >= 4 && normalizedEffective.length <= 36 && normalizedEffective.contains(normalizedTarget, ignoreCase = true))
                )
            val labelMatches = exactOwnLabelMatch || exactEffectiveLabelMatch || partialLabelMatch

            val boundsMatch = if (target.hasValidBounds && nodeRect.width() > 0 && nodeRect.height() > 0) {
                kotlin.math.abs(nodeRect.left - targetBounds.left) <= 56 &&
                    kotlin.math.abs(nodeRect.top - targetBounds.top) <= 56 &&
                    kotlin.math.abs(nodeRect.right - targetBounds.right) <= 56 &&
                    kotlin.math.abs(nodeRect.bottom - targetBounds.bottom) <= 56
            } else {
                false
            }

            if ((idMatches && (labelMatches || target.label.isEmpty() || boundsMatch)) ||
                labelMatches ||
                (boundsMatch && isSelfClickable)
            ) {
                val clickable = if (target.isOversizedContainer) {
                    findClickableSelfOrParent(node)
                } else {
                    findCompactClickableSelfOrParent(node)
                }
                if (clickable != null && clickable.isEnabled && seenNodes.add(clickable)) {
                    val clickRect = Rect()
                    clickable.getBoundsInScreen(clickRect)
                    val clickBoundsMatch = if (target.hasValidBounds && clickRect.width() > 0 && clickRect.height() > 0) {
                        kotlin.math.abs(clickRect.left - targetBounds.left) <= 56 &&
                            kotlin.math.abs(clickRect.top - targetBounds.top) <= 56 &&
                            kotlin.math.abs(clickRect.right - targetBounds.right) <= 56 &&
                            kotlin.math.abs(clickRect.bottom - targetBounds.bottom) <= 56
                    } else {
                        false
                    }
                    var score = 0
                    if (idMatches) score += 110
                    if (boundsMatch || clickBoundsMatch) score += 95
                    if (exactOwnLabelMatch) score += 80
                    else if (exactEffectiveLabelMatch) score += 55
                    else if (partialLabelMatch) score += 20
                    // Prefer deeper, more specific leaf controls over outer container wrappers
                    score += depth * 2
                    // Strongly penalize oversized container wrappers when target had compact button bounds
                    if (targetArea > 0L && clickRect.width() > 0 && clickRect.height() > 0) {
                        val clickArea = clickRect.width().toLong() * clickRect.height().toLong()
                        if (clickArea > targetArea * 3L) {
                            score -= 140
                        }
                    }
                    if (!target.isOversizedContainer && isOversizedWrapperRect(clickRect)) {
                        score -= 220
                    }
                    matchesList.add(clickable to score)
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                search(node.getChild(i), depth + 1)
            }
        }
        search(root, 0)
        return matchesList.sortedByDescending { it.second }.take(maxCandidates)
    }

    private fun stripCountdownTimer(label: String): String {
        return label.replace(COUNTDOWN_TIMER_REGEX, " ").replace(WHITESPACE_REGEX, " ").trim()
    }

    private fun findCompactClickableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val nodeRect = Rect()
        node.getBoundsInScreen(nodeRect)
        val nodeValid = nodeRect.width() > 0 && nodeRect.height() > 0
        val nodeArea = if (nodeValid) nodeRect.width().toLong() * nodeRect.height().toLong() else 0L

        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 4) {
            if ((current.isClickable || hasClickAction(current)) && current.isEnabled) {
                val curRect = Rect()
                current.getBoundsInScreen(curRect)
                if (hops == 0) return current
                val curValid = curRect.width() > 0 && curRect.height() > 0
                if (!curValid) return current
                val curArea = curRect.width().toLong() * curRect.height().toLong()
                val tooLargeForButton = isOversizedWrapperRect(curRect) ||
                    (nodeArea > 0L && curArea > maxOf(nodeArea * 14L, 220_000L) && curRect.height() > 360)
                if (!tooLargeForButton) {
                    return current
                }
                // Stop walking once we hit an oversized wrapper container
                return null
            }
            current = current.parent
            hops++
        }
        return null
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
