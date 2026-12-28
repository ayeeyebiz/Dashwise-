package com.example.dashwise.services

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Real Android AccessibilityService scoped strictly to DoorDash, Uber Eats, and Shipt.
 * - Reads live accessibility node trees first (fast, low CPU/battery).
 * - Captures on-demand API 30+ screenshots strictly inside authorized platform foregrounds for ML Kit OCR fallback.
 * - Dispatches single verified ACTION_CLICK taps for Accept / Decline / Confirm controls.
 * - Never stores customer addresses, PINs, signatures, or screenshots.
 */
class DashWiseAccessibilityService : AccessibilityService(), LivePlatformHardwareAccess {

    companion object {
        private val SUPPORTED_PACKAGES = setOf(
            "com.dd.driver",
            "com.ubercab.driver",
            "com.shipt.shopper"
        )
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_NODES = 350
    }

    private val coordinator: LiveAutomationCoordinator?
        get() = (application as? DashWiseApplication)?.container?.liveCoordinator

    override fun onServiceConnected() {
        super.onServiceConnected()
        coordinator?.onAccessibilityServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: rootInActiveWindow?.packageName?.toString()
        if (pkg == null) return

        // Hide floating overlay immediately if user left supported delivery platforms
        if (pkg !in SUPPORTED_PACKAGES) {
            if (pkg != applicationContext.packageName) {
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

        val snapshot = captureCurrentSnapshotSync()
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
        return captureCurrentSnapshotSync()
    }

    override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = findMatchingClickableNode(root, control) ?: return false
        return runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
    }

    override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val livePkg = rootInActiveWindow?.packageName?.toString() ?: return null
        // Strict security invariant: NEVER take screenshots outside authorized delivery platform foreground
        if (livePkg !in SUPPORTED_PACKAGES || !livePkg.equals(expectedPackage, ignoreCase = true)) {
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

    private fun captureCurrentSnapshotSync(): CapturedScreenSnapshot {
        val root = rootInActiveWindow
            ?: return CapturedScreenSnapshot(
                packageName = "",
                screenText = "",
                controls = emptyList(),
                isReadableForeground = false,
                isBlankOrError = true
            )

        val pkg = root.packageName?.toString().orEmpty()
        val lines = mutableListOf<String>()
        val controls = mutableListOf<CapturedControlNode>()
        var visited = 0

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_TREE_DEPTH || visited >= MAX_NODES) return
            visited++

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
                        controlId = node.viewIdResourceName ?: "node_$visited",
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
        val joinedText = lines.joinToString("\n")
        return CapturedScreenSnapshot(
            packageName = pkg,
            screenText = joinedText,
            controls = controls,
            isReadableForeground = pkg.isNotEmpty() && joinedText.isNotBlank(),
            isBlankOrError = joinedText.isBlank(),
            capturedAt = System.currentTimeMillis()
        )
    }

    private fun findMatchingClickableNode(
        root: AccessibilityNodeInfo,
        target: CapturedControlNode
    ): AccessibilityNodeInfo? {
        var visited = 0
        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > MAX_TREE_DEPTH || visited >= MAX_NODES) return null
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
