package com.tgpowersuite.app.tv.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TvTokens

enum class TvNavTab(val label: String, val icon: ImageVector) {
    CINEMA("Cinema", Icons.Rounded.Movie),
    DASHBOARD("Dashboard", Icons.Rounded.Radar),
    SETTINGS("Settings", Icons.Rounded.Settings),
}

@Composable
fun TvFocusPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    contentDescription: String? = null,
    badgeCount: Int = 0,
    failedCount: Int = 0,
    accentColor: Color? = null,
) {
    val p = LocalTPotPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) TvTokens.FocusScale else 1f, label = "pillScale")
    val activeAccent = accentColor ?: p.accent

    val bg by animateColorAsState(
        when {
            selected -> activeAccent
            focused -> p.bgSurfaceAlt
            else -> p.bgSurface
        },
        label = "pillBg",
    )
    val borderColor = when {
        focused -> p.accentBright
        selected -> activeAccent
        else -> p.borderSubtle
    }
    val contentColor = if (selected) p.onAccent else p.textPrimary
    val isIconOnly = label.isBlank() && icon != null

    Surface(
        modifier = modifier
            .defaultMinSize(minHeight = TvTokens.MinButtonHeight)
            .scale(scale)
            .clip(RoundedCornerShape(TvTokens.PillRadius))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource),
        shape = RoundedCornerShape(TvTokens.PillRadius),
        color = bg,
        shadowElevation = if (focused) 8.dp else 0.dp,
        border = BorderStroke(if (focused) TvTokens.FocusRingWidth else TvTokens.BorderThin, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = if (isIconOnly) 11.dp else 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isIconOnly) 0.dp else 6.dp, Alignment.CenterHorizontally),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription ?: label.ifBlank { null },
                    tint = contentColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (label.isNotBlank()) {
                Text(
                    text = label,
                    color = contentColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (badgeCount > 0) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (selected) p.onAccent.copy(alpha = 0.2f) else p.accentDim)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = badgeCount.toString(),
                        color = if (selected) p.onAccent else p.accentBright,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (failedCount > 0) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(p.danger),
                )
            }
        }
    }
}

@Composable
fun TvPrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) = TvFocusPill(label = label, selected = true, onClick = onClick, modifier = modifier, icon = icon)

@Composable
fun TvSecondaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) = TvFocusPill(label = label, selected = false, onClick = onClick, modifier = modifier, icon = icon)

@Composable
fun TvSurfaceCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    selected: Boolean = false,
    cornerRadius: Dp = TvTokens.CardRadius,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalTPotPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val scale by animateFloatAsState(
        if (focused && onClick != null) TvTokens.FocusScale else 1f,
        label = "cardScale",
    )

    val borderColor = when {
        focused -> p.accentBright
        selected -> p.accent
        else -> p.borderSubtle
    }
    val borderWidth = if (focused) TvTokens.FocusRingWidth else TvTokens.BorderThin

    val clickMod = if (onClick != null) {
        Modifier
            .scale(scale)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .then(clickMod)
            .clip(RoundedCornerShape(cornerRadius))
            .background(
                if (selected) p.accentDim.copy(alpha = 0.55f) else p.bgSurface.copy(alpha = 0.80f),
            )
            .border(
                borderWidth,
                if (focused || selected) borderColor else p.borderSubtle.copy(alpha = 0.75f),
                RoundedCornerShape(cornerRadius),
            ),
        content = content,
    )
}

@Composable
fun TvBadge(
    text: String,
    bgColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
    }
}

@Composable
fun TvDpadTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    singleLine: Boolean = true,
) {
    val p = LocalTPotPalette.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = if (placeholder.isNotEmpty()) {
            { Text(placeholder, color = p.textMuted, fontSize = 13.sp) }
        } else null,
        singleLine = singleLine,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = p.accentBright,
            unfocusedBorderColor = p.borderSubtle,
            focusedContainerColor = p.bgSurfaceAlt,
            unfocusedContainerColor = p.bgSurfaceAlt,
            focusedTextColor = p.textPrimary,
            unfocusedTextColor = p.textPrimary,
            focusedLabelColor = p.accent,
            unfocusedLabelColor = p.textSecondary,
            cursorColor = p.accentBright,
        ),
        shape = RoundedCornerShape(TvTokens.CardRadiusSmall),
        modifier = modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionDown -> {
                        focusManager.moveFocus(FocusDirection.Down)
                        true
                    }
                    Key.DirectionUp -> {
                        focusManager.moveFocus(FocusDirection.Up)
                        true
                    }
                    Key.DirectionCenter, Key.Enter -> {
                        keyboard?.show()
                        false
                    }
                    else -> false
                }
            },
    )
}

@Composable
fun TvBrandLogo(
    size: Dp = 34.dp,
    titleSizeSp: Int = 17,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val p = LocalTPotPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val mod = if (onClick != null) {
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .focusable(interactionSource = interactionSource)
            .then(
                if (focused) Modifier.border(TvTokens.FocusRingWidth, p.accentBright, RoundedCornerShape(12.dp))
                else Modifier,
            )
            .padding(horizontal = 4.dp, vertical = 2.dp)
    } else Modifier

    Row(modifier = mod, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.linearGradient(
                        colors = listOf(Color(0xFF0EA5E9), Color(0xFF10B981)),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Send,
                contentDescription = "TPot.G",
                tint = Color.White,
                modifier = Modifier.size(size * 0.52f).rotate(-12f),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("TPot.G", color = p.textPrimary, fontSize = titleSizeSp.sp, fontWeight = FontWeight.Bold)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(p.accent.copy(alpha = 0.12f))
                        .border(1.dp, p.accent.copy(alpha = 0.40f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text("PRO", color = p.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, color = p.accent, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
fun TvTopHeader(
    activeTab: TvNavTab,
    onSelectTab: (TvNavTab) -> Unit,
    userLabel: String,
    userStatus: String,
    activeTransfers: Int,
    failedTransfers: Int,
    modifier: Modifier = Modifier,
    updateBadgeLabel: String? = null,
    onClickUpdateBadge: (() -> Unit)? = null,
) {
    val p = LocalTPotPalette.current

    Column(modifier = modifier.fillMaxWidth().background(p.bgSurface.copy(alpha = 0.88f))) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(TvTokens.HeaderHeight)
                .padding(horizontal = TvTokens.ScreenPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TvBrandLogo()

            Spacer(Modifier.weight(1f))

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .background(p.bgRoot.copy(alpha = 0.72f))
                    .border(1.dp, p.borderSubtle.copy(alpha = 0.8f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 5.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvNavTab.entries.forEach { tab ->
                    TvFocusPill(
                        label = tab.label,
                        icon = tab.icon,
                        selected = activeTab == tab,
                        badgeCount = if (tab == TvNavTab.DASHBOARD) activeTransfers else 0,
                        failedCount = if (tab == TvNavTab.DASHBOARD) failedTransfers else 0,
                        onClick = { onSelectTab(tab) },
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            if (updateBadgeLabel != null && onClickUpdateBadge != null) {
                TvFocusPill(
                    label = updateBadgeLabel,
                    icon = Icons.Rounded.Download,
                    selected = true,
                    onClick = onClickUpdateBadge,
                )
            }

            // Telegram Account Badge (profile icon + username badge, non-status-button)
            Row(
                modifier = Modifier
                    .widthIn(max = 200.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(p.bgRoot.copy(alpha = 0.72f))
                    .border(1.dp, p.borderSubtle.copy(alpha = 0.85f), RoundedCornerShape(999.dp))
                    .padding(start = 6.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(p.accentDim)
                        .border(1.dp, p.accent.copy(alpha = 0.5f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Person,
                        contentDescription = "Telegram Account",
                        tint = p.accentBright,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Text(
                    text = userLabel,
                    color = p.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderSubtle.copy(alpha = 0.65f)))
    }
}

@Composable
fun TvThumbBox(
    bitmap: ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    val p = LocalTPotPalette.current
    Box(
        modifier = modifier.background(p.bgSurfaceAlt),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Movie,
                contentDescription = null,
                tint = p.textMuted.copy(alpha = 0.45f),
                modifier = Modifier.size(32.dp),
            )
        }
    }
}

@Composable
fun TvUpdatePromptDialog(
    versionTag: String,
    releaseNotes: String,
    downloadPercent: Int?,
    errorMessage: String?,
    onDownloadAndInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalTPotPalette.current
    val downloadFocus = remember { FocusRequester() }
    LaunchedEffect(downloadPercent) {
        if (downloadPercent == null) {
            runCatching { downloadFocus.requestFocus() }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.68f))
            .clickable(enabled = downloadPercent == null, onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(520.dp)
                .heightIn(max = 540.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(p.bgSurface)
                .border(1.dp, p.accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                .clickable(enabled = false) {}
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier.size(34.dp).clip(CircleShape).background(p.accentDim),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = null, tint = p.accentBright, modifier = Modifier.size(18.dp))
                }
                Column {
                    Text("App Update Available", color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text("Release $versionTag", color = p.accentBright, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
            if (releaseNotes.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(max = 260.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(p.bgRoot.copy(alpha = 0.8f))
                        .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    Text(
                        text = releaseNotes.take(1200),
                        color = p.textSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            if (!errorMessage.isNullOrBlank()) {
                Text(errorMessage, color = p.danger, fontSize = 11.sp)
            }
            if (downloadPercent != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { (downloadPercent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)),
                        color = p.accent,
                        trackColor = p.bgSurfaceAlt,
                    )
                    Text("Downloading APK... $downloadPercent%", color = p.accentBright, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                    TvSecondaryButton(label = "Later", onClick = onDismiss)
                    TvPrimaryButton(
                        label = "Download & Install",
                        icon = Icons.Rounded.Download,
                        onClick = onDownloadAndInstall,
                        modifier = Modifier.focusRequester(downloadFocus),
                    )
                }
            }
        }
    }
}

/**
 * Dedicated full-screen MTProto Booting splash shown after login while the Rust engine initializes.
 */
@Composable
fun TvMtprotoBootingScreen(
    statusText: String = "Booting MTProto Engine...",
) {
    val p = LocalTPotPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.bgRoot)
            .background(
                Brush.verticalGradient(
                    colors = listOf(p.ambientGlow, p.ambientGlowSecondary, Color.Transparent),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(p.bgSurface.copy(alpha = 0.86f))
                .border(1.dp, p.borderSubtle, RoundedCornerShape(12.dp))
                .padding(horizontal = 42.dp, vertical = 32.dp),
        ) {
            TvBrandLogo()
            Text(
                text = statusText,
                color = p.textSecondary,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
            )
            androidx.compose.material3.LinearProgressIndicator(
                modifier = Modifier.width(240.dp).height(4.dp).clip(RoundedCornerShape(999.dp)),
                color = p.accent,
                trackColor = p.bgSurfaceAlt,
            )
        }
    }
}

/**
 * Adaptive 720p-scaled fluid canvas: computes proportional 1280x720 base scale (1.5x on 1080p TVs)
 * and fills the full container edge-to-edge without letterboxing.
 */
@Composable
fun TvFixedCanvas(
    designWidth: Float = 1280f,
    designHeight: Float = 720f,
    overscanPadding: Dp = 0.dp,
    modifier: Modifier = Modifier.fillMaxSize(),
    content: @Composable () -> Unit,
) {
    val p = LocalTPotPalette.current
    val baseDensity = LocalDensity.current
    BoxWithConstraints(
        modifier = modifier
            .background(p.bgRoot)
            .background(
                Brush.verticalGradient(
                    colors = listOf(p.ambientGlow, p.ambientGlowSecondary, Color.Transparent),
                ),
            ),
    ) {
        val widthPx = maxWidth.value * baseDensity.density
        val heightPx = maxHeight.value * baseDensity.density
        val scale = minOf(widthPx / designWidth, heightPx / designHeight).coerceAtLeast(0.25f)
        CompositionLocalProvider(
            LocalDensity provides Density(density = scale, fontScale = 1f),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(overscanPadding),
            ) {
                content()
            }
        }
    }
}
