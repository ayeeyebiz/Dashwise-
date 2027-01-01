package com.example.ui.theme

import androidx.compose.ui.graphics.Color
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory

// Midnight Theme Design Tokens (exact spec palette)
val MidnightBackground = Color(0xFF0E1015)
val MidnightSurface = Color(0xFF141820)
val MidnightCard = Color(0xFF1B1F28)
val MidnightCardElevated = Color(0xFF232836)
val MidnightOutline = Color(0xFF2C3344)
val MidnightOutlineSubtle = Color(0xFF202532)

val MidnightTextPrimary = Color(0xFFF4F5F7)
val MidnightTextSecondary = Color(0xFFA1A6B0)
val MidnightTextMuted = Color(0xFF6F7685)

val DashGreen = Color(0xFF34D399)
val DashGreenContainer = Color(0xFF112F26)
val DashYellow = Color(0xFFFACC15)
val DashYellowContainer = Color(0xFF2E2710)
val DashOrange = Color(0xFFFB923C)
val DashOrangeContainer = Color(0xFF331F12)
val DashRed = Color(0xFFF87171)
val DashRedContainer = Color(0xFF32171B)
val DashCyan = Color(0xFF38BDF8)
val DashCyanContainer = Color(0xFF102836)

// Clean iOS-inspired dark surface tokens matching reference screenshots
val IosCardSurface = Color(0xFF171B22)
val IosRowBorder = Color(0xFF232936)
val IosActionSlate = Color(0xFF262D3B)
val IosSegmentedTrack = Color(0xFF141820)
val IosSwitchOffTrack = Color(0xFF2C3344)

fun ratingColor(score: Int): Color = when {
    score >= 80 -> DashGreen
    score >= 70 -> DashYellow
    score >= 40 -> DashOrange
    else -> DashRed
}

fun ratingContainerColor(score: Int): Color = when {
    score >= 80 -> DashGreenContainer
    score >= 70 -> DashYellowContainer
    score >= 40 -> DashOrangeContainer
    else -> DashRedContainer
}

fun ratingCategoryColor(category: RatingCategory): Color = when (category) {
    RatingCategory.EXCELLENT, RatingCategory.VERY_GOOD -> DashGreen
    RatingCategory.GOOD -> DashYellow
    RatingCategory.MARGINAL, RatingCategory.POOR -> DashOrange
    RatingCategory.REJECT -> DashRed
}

fun offerStatusColor(status: OfferStatus): Color = when {
    status.isCompletedOrReconciled() || status == OfferStatus.ACCEPTED || status.isActiveDelivery() -> DashGreen
    status == OfferStatus.DECLINED || status == OfferStatus.CANCELED -> DashRed
    status == OfferStatus.NEEDS_REVIEW || status == OfferStatus.OUTCOME_UNKNOWN -> DashOrange
    else -> DashYellow
}
