package com.tgpowersuite.app.tv.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Centralized 10-foot TV layout & interaction tokens (shared by Android TV & Desktop Live Preview).
 * Edit these values to customize spacing, card geometry, and D-pad focus feel.
 */
object TvTokens {
    val HeaderHeight = 60.dp
    val ScreenPadding = 24.dp
    val CardGap = 14.dp
    val SectionGap = 18.dp
    val MinButtonHeight = 40.dp
    val CardMinWidth = 220.dp

    val CardRadius = 10.dp
    val CardRadiusSmall = 8.dp
    val ButtonRadius = 10.dp
    val ButtonRadiusSmall = 8.dp
    val PillRadius = 22.dp

    val BorderThin = 1.dp
    val FocusRingWidth = 2.dp
    val FocusRingWidthFilled = 2.5.dp
    const val FocusScale = 1.04f
    const val PressScale = 0.96f
    const val CardFocusScale = 1.05f
}
