package com.example.dashwise.services

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.example.dashwise.diagnostics.OfferPipelineLogger
import com.example.dashwise.diagnostics.OfferPipelineStage
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.ui.LiveOfferOverlayState
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Real system-level floating offer overlay over DoorDash / Uber Eats / Shipt using WindowManager.
 * - Positioned near the top so it never blocks bottom Accept / navigation controls.
 * - Color-coded by Smart Rating (Green / Yellow / Orange / Red).
 * - Deduplicates by fingerprint & state so repeated OCR reads never spawn duplicate windows.
 * - Uses a generation token and non-blocking removeView so stale show calls never race with hide().
 */
class FloatingOfferOverlayManager(private val context: Context) {

    private val windowManager: WindowManager by lazy {
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val overlayGeneration = AtomicLong(0L)

    @Volatile
    private var attachedView: View? = null

    @Volatile
    private var lastRenderedKey: String? = null

    val isShowing: Boolean
        get() = attachedView != null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun showOrUpdate(
        state: LiveOfferOverlayState,
        onAccept: () -> Unit,
        onDecline: () -> Unit,
        onCancelAutomation: () -> Unit,
        onDismiss: () -> Unit
    ) {
        if (!canDrawOverlays()) {
            OfferPipelineLogger.shared.logFailure(
                stage = OfferPipelineStage.OVERLAY,
                reason = "Overlay permission (SYSTEM_ALERT_WINDOW) not granted",
                platform = state.offer.platform,
                offerRef = state.offer.anonymousOrderId
            )
            return
        }
        val renderKey = "${state.offer.id}|${state.offer.fingerprint}|${state.isCheckingHold}|${state.isPendingAutomation}|${state.rating.score}"
        if (attachedView != null && lastRenderedKey == renderKey) {
            // Prevent duplicate overlay churn on repeated OCR readings of the same offer
            return
        }
        lastRenderedKey = renderKey
        val token = overlayGeneration.incrementAndGet()

        mainHandler.post {
            if (overlayGeneration.get() != token) return@post
            removeAttachedViewLocked()
            val cardView = buildOverlayCardView(
                state = state,
                onAccept = onAccept,
                onDecline = onDecline,
                onCancelAutomation = onCancelAutomation,
                onDismiss = onDismiss
            )

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(36)
            }

            runCatching {
                windowManager.addView(cardView, params)
                attachedView = cardView
                OfferPipelineLogger.shared.logStage(
                    stage = OfferPipelineStage.OVERLAY,
                    outcome = "RENDERED",
                    platform = state.offer.platform,
                    offerRef = state.offer.anonymousOrderId
                )
            }.onFailure { err ->
                attachedView = null
                lastRenderedKey = null
                OfferPipelineLogger.shared.logFailure(
                    stage = OfferPipelineStage.OVERLAY,
                    reason = "WindowManager.addView failed: ${err.javaClass.simpleName}",
                    platform = state.offer.platform,
                    offerRef = state.offer.anonymousOrderId
                )
            }
        }
    }

    fun hide() {
        val hadPendingOrAttached = attachedView != null || lastRenderedKey != null
        overlayGeneration.incrementAndGet()
        lastRenderedKey = null
        if (!hadPendingOrAttached) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeAttachedViewLocked()
        } else {
            mainHandler.post {
                removeAttachedViewLocked()
            }
        }
    }

    /**
     * Hides the overlay and suspends until WindowManager teardown completes on the Main Thread,
     * guaranteeing the top-positioned overlay can NEVER intercept an automated Decline/Accept tap.
     */
    suspend fun hideAndWait() {
        val hadPendingOrAttached = attachedView != null || lastRenderedKey != null
        overlayGeneration.incrementAndGet()
        lastRenderedKey = null
        if (!hadPendingOrAttached) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeAttachedViewLocked()
            return
        }
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        val posted = mainHandler.post {
            try {
                removeAttachedViewLocked()
            } finally {
                done.complete(Unit)
            }
        }
        if (posted) {
            kotlinx.coroutines.withTimeoutOrNull(400L) { done.await() }
        }
    }

    private fun removeAttachedViewLocked() {
        val current = attachedView ?: return
        attachedView = null
        runCatching { current.visibility = View.GONE }
        runCatching {
            windowManager.removeViewImmediate(current)
        }.onFailure {
            runCatching { windowManager.removeView(current) }
        }
    }

    private fun buildOverlayCardView(
        state: LiveOfferOverlayState,
        onAccept: () -> Unit,
        onDecline: () -> Unit,
        onCancelAutomation: () -> Unit,
        onDismiss: () -> Unit
    ): View {
        val offer = state.offer
        val isBlocked = state.ruleEvaluation.isBlockedMerchant
        val isHold = state.isCheckingHold || state.rating.isRatingWithheld
        val accentInt = when {
            isBlocked -> Color.parseColor("#F87171")
            isHold -> Color.parseColor("#FACC15")
            state.rating.score >= 80 -> Color.parseColor("#34D399")
            state.rating.score >= 70 -> Color.parseColor("#FACC15")
            state.rating.score >= 40 -> Color.parseColor("#FB923C")
            else -> Color.parseColor("#F87171")
        }

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }

        val cardSurfaceColor = Color.parseColor("#171B22")
        val rowBorderColor = Color.parseColor("#232936")
        val slateActionColor = Color.parseColor("#262D3B")
        val primaryTextColor = Color.parseColor("#F4F5F7")
        val secondaryTextColor = Color.parseColor("#A1A6B0")

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F50E1015"))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), rowBorderColor)
            }
            elevation = dp(12).toFloat()
        }

        fun makeRowCard(strokeColor: Int = rowBorderColor, bgColor: Int = cardSurfaceColor): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), strokeColor)
                }
            }
        }

        fun addMetricRow(label: String, value: String, valueColor: Int = secondaryTextColor) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(cardSurfaceColor)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), rowBorderColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            row.addView(TextView(context).apply {
                text = label
                setTextColor(primaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(context).apply {
                text = value
                setTextColor(valueColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(row)
        }

        // Row 1: Platform eyebrow + Decision label + Close button
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, dp(6))
        }
        val tagText = TextView(context).apply {
            text = buildString {
                append(offer.platform.displayName.uppercase(Locale.US))
                if (offer.isAddOn) append(" • ADD-ON")
                else if (offer.isStacked && offer.dropoffCount > 1) append(" • ${offer.dropoffCount}x STACK")
                if (offer.isShopping && offer.shoppingItemCount > 0) append(" • ${offer.shoppingItemCount} ITEMS")
                else if (offer.isShopping) append(" • SHOP")
                if (!offer.platform.supportsAutoTap) {
                    append(if (isBlocked) " • BLOCKED" else " • RATING ONLY")
                } else {
                    append(" • ${state.ruleEvaluation.decisionLabel.uppercase(Locale.US)}")
                }
            }
            setTextColor(secondaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(secondaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(12), dp(4), dp(6), dp(4))
            setOnClickListener { onDismiss() }
        }
        headerRow.addView(tagText)
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        // Row 2: Hero rating + payout + merchant card
        val heroCard = makeRowCard(strokeColor = accentInt).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
        }
        val leftCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        leftCol.addView(TextView(context).apply {
            text = if (isHold) "HOLD — CHECKING" else "✓ ${state.rating.category.label.uppercase(Locale.US)}"
            setTextColor(accentInt)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        })
        leftCol.addView(TextView(context).apply {
            text = if (state.isCheckingHold && state.parsed.offeredPayout == null) {
                "Checking..."
            } else {
                val prefix = if (offer.isAddOn) "+" else ""
                String.format(Locale.US, "%s$%.2f", prefix, offer.offeredPayout)
            }
            setTextColor(primaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.DEFAULT_BOLD
        })
        leftCol.addView(TextView(context).apply {
            text = offer.merchantName
            setTextColor(secondaryTextColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
        })
        state.projectedCombinedSummary?.let { summary ->
            leftCol.addView(TextView(context).apply {
                text = summary
                setTextColor(Color.parseColor("#34D399"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
        }

        val scoreBadge = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(slateActionColor)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), accentInt)
            }
            addView(TextView(context).apply {
                text = if (state.rating.isRatingWithheld) "--" else state.rating.score.toString()
                setTextColor(accentInt)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = if (state.rating.isRatingWithheld) "HOLD" else "SCORE"
                setTextColor(secondaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                gravity = Gravity.CENTER
            })
        }
        heroCard.addView(leftCol)
        heroCard.addView(scoreBadge)
        card.addView(heroCard)

        // Row 3+: Stacked clean iOS metric rows
        addMetricRow(
            label = "Listed distance and time",
            value = String.format(Locale.US, "%.1f mi · %d min", offer.listedMileage, offer.estimatedMinutes)
        )
        addMetricRow(
            label = "Pay per mile (listed)",
            value = if (state.rating.isRatingWithheld) "--" else String.format(Locale.US, "$%.2f", state.rating.dollarsPerMile),
            valueColor = if (state.rating.isRatingWithheld) secondaryTextColor else accentInt
        )
        if (!state.rating.isRatingWithheld) {
            addMetricRow(
                label = "Eff. hourly (after fuel)",
                value = String.format(
                    Locale.US,
                    "$%.0f/hr ($%.0f net)",
                    state.rating.estimatedHourly,
                    state.rating.effectiveHourlyAfterFuel
                )
            )
        }

        if (isHold && (state.holdReason != null || state.rating.withheldReason != null)) {
            card.addView(TextView(context).apply {
                text = "Hold: ${state.holdReason ?: state.rating.withheldReason}"
                setTextColor(Color.parseColor("#FACC15"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2E2710"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#FACC15"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
        }

        val isRatingOnlyPlatform = !offer.platform.supportsAutoTap
        if (!isRatingOnlyPlatform && state.isPendingAutomation) {
            val autoRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(cardSurfaceColor)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), accentInt)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            autoRow.addView(TextView(context).apply {
                text = if (state.pendingAction == AutomationDecisionAction.AUTO_ACCEPT) {
                    "Auto-Accepting..."
                } else {
                    "Auto-Declining..."
                }
                setTextColor(accentInt)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            autoRow.addView(Button(context).apply {
                text = "CANCEL"
                setTextColor(Color.parseColor("#0E1015"))
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FACC15"))
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener { onCancelAutomation() }
            })
            card.addView(autoRow)
        }

        // Row 4: Actionable Accept / Decline buttons (or read-only guidance for Uber Eats / Shipt)
        if (isRatingOnlyPlatform) {
            card.addView(TextView(context).apply {
                text = if (offer.platform == com.example.dashwise.model.DeliveryPlatform.UBER_EATS) {
                    "Accept or decline in Uber"
                } else {
                    "Claim or skip manually in Shipt — order amount adds when finished."
                }
                setTextColor(primaryTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(cardSurfaceColor)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), rowBorderColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
            card.addView(Button(context).apply {
                text = "Dismiss"
                setTextColor(primaryTextColor)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(slateActionColor)
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(50)
                ).apply { topMargin = dp(8) }
                setOnClickListener { onDismiss() }
            })
        } else if (!state.isCheckingHold) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            val declineBtn = Button(context).apply {
                text = "Decline"
                setTextColor(Color.parseColor("#F87171"))
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(slateActionColor)
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener { onDecline() }
            }
            val acceptBtn = Button(context).apply {
                text = "Accept"
                setTextColor(Color.parseColor("#0E1015"))
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#34D399"))
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
                setOnClickListener { onAccept() }
            }
            btnRow.addView(declineBtn)
            btnRow.addView(acceptBtn)
            card.addView(btnRow)
        }

        outer.addView(card)
        return outer
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }
}
