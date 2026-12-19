package com.tgpowersuite.app.tv.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Window
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tgpowersuite.app.tv.ui.components.TvBadge
import com.tgpowersuite.app.tv.ui.components.TvDpadTextField
import com.tgpowersuite.app.tv.ui.components.TvFocusPill
import com.tgpowersuite.app.tv.ui.components.TvSurfaceCard
import com.tgpowersuite.app.tv.ui.components.TvThumbBox
import com.tgpowersuite.app.tv.ui.models.TvContinueItem
import com.tgpowersuite.app.tv.ui.models.TvDialogItem
import com.tgpowersuite.app.tv.ui.models.TvFormatters
import com.tgpowersuite.app.tv.ui.models.TvMediaItem
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TvTokens
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class TvCinemaFilter(val label: String) {
    ALL("All Videos"),
    MOVIES("Movies"),
    SERIES("Series"),
}

enum class TvCinemaSort(val label: String) {
    NEWEST("Newest"),
    SIZE("Largest"),
    NAME("A-Z"),
}

enum class TvCinemaViewMode {
    LARGE,
    COMPACT,
    STANDARD,
}

private enum class DockChatFilter(val label: String) {
    ALL("All"),
    CHANNELS("Channels"),
    CHATS("Chats"),
    GROUPS("Groups"),
    BOTS("Bots"),
    SAVED("Saved"),
    CONTACTS("Contacts"),
}

private data class CinemaSeriesGroup(
    val showTitle: String,
    val seasons: Map<Int, List<TvMediaItem>>,
    val totalCount: Int,
    val latestEpoch: Long,
)

private data class CinemaYearGroup(
    val yearLabel: String,
    val videos: List<TvMediaItem>,
    val totalBytes: Long,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvCinemaContent(
    dialogs: List<TvDialogItem>,
    selectedChatId: Long?,
    selectedChatName: String,
    videos: List<TvMediaItem>,
    continueItems: List<TvContinueItem>,
    loading: Boolean,
    onSelectChat: (Long?, String) -> Unit,
    onRefresh: () -> Unit,
    onPlay: (TvMediaItem, Long) -> Unit,
    onPlayVlc: (TvMediaItem, Long) -> Unit = onPlay,
    onDownload: (TvMediaItem) -> Unit,
    thumbProvider: @Composable (Long, Long) -> ImageBitmap? = { _, _ -> null },
    chatPhotoProvider: @Composable (Long) -> ImageBitmap? = { null },
    initialFilter: TvCinemaFilter = TvCinemaFilter.ALL,
    initialSort: TvCinemaSort = TvCinemaSort.NEWEST,
    initialViewMode: TvCinemaViewMode = TvCinemaViewMode.COMPACT,
    initialShowChatDock: Boolean = true,
    onFilterChange: (TvCinemaFilter) -> Unit = {},
    onSortChange: (TvCinemaSort) -> Unit = {},
    onViewModeChange: (TvCinemaViewMode) -> Unit = {},
    onToggleChatDock: (Boolean) -> Unit = {},
) {
    val p = LocalTPotPalette.current

    var filter by remember { mutableStateOf(initialFilter) }
    var sort by remember { mutableStateOf(initialSort) }
    var searchQuery by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    var viewMode by remember { mutableStateOf(initialViewMode) }
    var showChatDock by remember { mutableStateOf(initialShowChatDock) }
    val dockListState = rememberLazyListState()
    val bentoListState = rememberLazyListState()

    var selectedSeriesTitle by remember { mutableStateOf<String?>(null) }
    var selectedSeasonNum by remember { mutableStateOf<Int?>(null) }
    var selectedYearLabel by remember { mutableStateOf<String?>(null) }

    val filteredVideos = remember(videos, filter, sort, searchQuery) {
        val q = searchQuery.trim().lowercase(Locale.US)
        val base = videos.filter { item ->
            val matchesQuery = q.isEmpty() || item.title.lowercase(Locale.US).contains(q) || item.filename.lowercase(Locale.US).contains(q)
            val matchesType = when (filter) {
                TvCinemaFilter.ALL -> true
                TvCinemaFilter.MOVIES -> item.episodeInfo == null
                TvCinemaFilter.SERIES -> item.episodeInfo != null
            }
            matchesQuery && matchesType
        }
        when (sort) {
            TvCinemaSort.NEWEST -> base.sortedByDescending { it.dateEpoch }
            TvCinemaSort.SIZE -> base.sortedByDescending { it.sizeBytes }
            TvCinemaSort.NAME -> base.sortedBy { it.title.lowercase(Locale.US) }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(p.bgRoot)) {
        val isWideDesktop = maxWidth >= 1200.dp

        Column(modifier = Modifier.fillMaxSize()) {
            // Responsive Toolbar: 1-row Web UI layout at >=1200dp (1920x1080), 2-row at <1200dp (960x540)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(p.bgSurface.copy(alpha = 0.88f))
                    .padding(horizontal = TvTokens.ScreenPadding, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isWideDesktop) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TvFocusPill(
                            label = if (showChatDock) "Close Chat" else "Open Chat",
                            icon = Icons.AutoMirrored.Rounded.Chat,
                            selected = showChatDock,
                            onClick = {
                                showChatDock = !showChatDock
                                onToggleChatDock(showChatDock)
                            },
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(p.bgRoot.copy(alpha = 0.85f))
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(999.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(p.accentBright))
                            Text(
                                text = "# $selectedChatName",
                                color = p.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        // Minimal Single-Line Segmented Filter Bar
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(p.bgRoot.copy(alpha = 0.9f))
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(999.dp))
                                .padding(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            TvCinemaFilter.entries.forEach { f ->
                                val active = filter == f
                                val label = if (f == TvCinemaFilter.SERIES) "Series" else f.label
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(
                                            when {
                                                active && p.isDark -> Color.White
                                                active -> p.textPrimary
                                                else -> Color.Transparent
                                            },
                                        )
                                        .clickable {
                                            filter = f
                                            onFilterChange(f)
                                        }
                                        .focusable()
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = label,
                                        color = when {
                                            active && p.isDark -> Color(0xFF09131A)
                                            active -> p.bgSurface
                                            else -> p.textSecondary
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    )
                                }
                            }
                        }
                        TvFocusPill(
                            label = "Date: ${sort.label}",
                            icon = Icons.AutoMirrored.Rounded.Sort,
                            selected = false,
                            onClick = {
                                val entries = TvCinemaSort.entries
                                sort = entries[(sort.ordinal + 1) % entries.size]
                                onSortChange(sort)
                            },
                        )
                        if (searchExpanded) {
                            Row(
                                modifier = Modifier
                                    .width(220.dp)
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(p.bgRoot)
                                    .border(1.dp, p.accent, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(16.dp))
                                Box(modifier = Modifier.weight(1f)) {
                                    if (searchQuery.isEmpty()) {
                                        Text("Search archive...", color = p.textMuted, fontSize = 12.sp)
                                    }
                                    BasicTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        singleLine = true,
                                        textStyle = TextStyle(color = p.textPrimary, fontSize = 12.sp),
                                        cursorBrush = SolidColor(p.accentBright),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                TvFocusPill(
                                    label = "",
                                    icon = Icons.Rounded.Close,
                                    contentDescription = "Close search",
                                    selected = false,
                                    onClick = {
                                        searchQuery = ""
                                        searchExpanded = false
                                    },
                                )
                            }
                        } else {
                            TvFocusPill(
                                label = "",
                                icon = Icons.Rounded.Search,
                                contentDescription = "Search archive",
                                selected = false,
                                onClick = { searchExpanded = true },
                            )
                        }
                        TvFocusPill(
                            label = "",
                            icon = Icons.Rounded.Refresh,
                            contentDescription = "Refresh Cinema",
                            selected = false,
                            onClick = onRefresh,
                        )
                        Spacer(Modifier.weight(1f))
                        CinemaViewSwitcher(
                            viewMode = viewMode,
                            onSelect = {
                                viewMode = it
                                onViewModeChange(it)
                            },
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TvFocusPill(
                            label = if (showChatDock) "Close Chat" else "Chats",
                            icon = Icons.AutoMirrored.Rounded.Chat,
                            selected = showChatDock,
                            onClick = { showChatDock = !showChatDock },
                        )
                        TvBadge(
                            text = "# $selectedChatName · ${filteredVideos.size}",
                            bgColor = p.accentDim,
                            textColor = p.accentBright,
                        )
                        TvCinemaFilter.entries.forEach { f ->
                            TvFocusPill(label = f.label, selected = filter == f, onClick = { filter = f })
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (searchExpanded) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(p.bgRoot)
                                    .border(1.dp, p.accent, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(16.dp))
                                Box(modifier = Modifier.weight(1f)) {
                                    if (searchQuery.isEmpty()) {
                                        Text("Search archive...", color = p.textMuted, fontSize = 12.sp)
                                    }
                                    BasicTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        singleLine = true,
                                        textStyle = TextStyle(color = p.textPrimary, fontSize = 12.sp),
                                        cursorBrush = SolidColor(p.accentBright),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                TvFocusPill(
                                    label = "",
                                    icon = Icons.Rounded.Close,
                                    contentDescription = "Close search",
                                    selected = false,
                                    onClick = {
                                        searchQuery = ""
                                        searchExpanded = false
                                    },
                                )
                            }
                        } else {
                            Spacer(Modifier.weight(1f))
                            TvFocusPill(
                                label = "",
                                icon = Icons.Rounded.Search,
                                contentDescription = "Search archive",
                                selected = false,
                                onClick = { searchExpanded = true },
                            )
                        }
                        TvFocusPill(
                            label = sort.label,
                            icon = Icons.AutoMirrored.Rounded.Sort,
                            selected = false,
                            onClick = {
                                val entries = TvCinemaSort.entries
                                sort = entries[(sort.ordinal + 1) % entries.size]
                            },
                        )
                        CinemaViewSwitcher(
                            viewMode = viewMode,
                            onSelect = {
                                viewMode = it
                                onViewModeChange(it)
                            },
                        )
                        TvFocusPill(
                            label = "",
                            icon = Icons.Rounded.Refresh,
                            contentDescription = "Refresh Cinema",
                            selected = false,
                            onClick = onRefresh,
                        )
                    }
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderSubtle))

        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AnimatedVisibility(visible = showChatDock) {
                var dockSearch by remember { mutableStateOf("") }
                var dockSearchExpanded by remember { mutableStateOf(false) }
                var dockFilter by remember { mutableStateOf(DockChatFilter.ALL) }

                val dockDialogs = remember(dialogs, dockSearch, dockFilter) {
                    val q = dockSearch.trim().lowercase(Locale.US)
                    dialogs.filter { d ->
                        if (d.kind == "saved_messages") return@filter false
                        val matchesQuery = q.isEmpty() ||
                            d.title.lowercase(Locale.US).contains(q) ||
                            (d.username?.lowercase(Locale.US)?.contains(q) == true)
                        val matchesType = when (dockFilter) {
                            DockChatFilter.ALL -> true
                            DockChatFilter.CHANNELS -> d.kind == "channel"
                            DockChatFilter.CHATS -> d.kind == "user" || d.kind == "private"
                            DockChatFilter.GROUPS -> d.kind == "group" || d.kind == "supergroup"
                            DockChatFilter.BOTS -> d.kind == "bot"
                            DockChatFilter.SAVED -> false
                            DockChatFilter.CONTACTS -> d.kind == "contact" || d.kind == "user"
                        }
                        matchesQuery && matchesType
                    }
                }
                val savedDialog = remember(dialogs) { dialogs.firstOrNull { it.kind == "saved_messages" } }

                val dockWidth = (this@BoxWithConstraints.maxWidth * 0.24f).coerceIn(276.dp, 325.dp)
                Column(
                    modifier = Modifier
                        .width(dockWidth)
                        .fillMaxHeight()
                        .padding(start = 12.dp, top = 12.dp, bottom = 12.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(p.bgSurface.copy(alpha = 0.92f))
                        .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Replicated Web Chat Dock Header (no close dock button inside dock; non-squishing compact controls)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            tint = p.accentBlue,
                            modifier = Modifier.size(14.dp).rotate(-12f),
                        )
                        Text(
                            text = "Telegram Chats",
                            color = p.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(p.accentDim.copy(alpha = 0.7f))
                                .border(1.dp, p.accent.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(dialogs.size.toString(), color = p.accentBright, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.weight(1f))
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (dockSearchExpanded) p.accentDim else p.bgRoot.copy(alpha = 0.55f))
                                .border(1.dp, if (dockSearchExpanded) p.accent else p.borderSubtle, RoundedCornerShape(8.dp))
                                .clickable {
                                    if (dockSearchExpanded) {
                                        dockSearch = ""
                                        dockSearchExpanded = false
                                    } else {
                                        dockSearchExpanded = true
                                    }
                                }
                                .focusable(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (dockSearchExpanded) Icons.Rounded.Close else Icons.Rounded.Search,
                                contentDescription = if (dockSearchExpanded) "Close chat search" else "Search chats",
                                tint = if (dockSearchExpanded) p.accentBright else p.textSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.bgRoot.copy(alpha = 0.55f))
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
                                .clickable(onClick = onRefresh)
                                .focusable(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh chats",
                                tint = p.textSecondary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    // Expandable Emerald-bordered Search Pill (hidden by default, toggled by Search icon)
                    AnimatedVisibility(visible = dockSearchExpanded) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.bgRoot.copy(alpha = 0.85f))
                                .border(1.dp, p.accent, RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(15.dp))
                            Box(modifier = Modifier.weight(1f)) {
                                if (dockSearch.isEmpty()) {
                                    Text("Search chats, @user, or t.me link...", color = p.textMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                BasicTextField(
                                    value = dockSearch,
                                    onValueChange = { dockSearch = it },
                                    singleLine = true,
                                    textStyle = TextStyle(color = p.textPrimary, fontSize = 12.sp),
                                    cursorBrush = SolidColor(p.accentBright),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close search",
                                tint = p.textSecondary,
                                modifier = Modifier
                                    .size(15.dp)
                                    .clickable {
                                        dockSearch = ""
                                        dockSearchExpanded = false
                                    },
                            )
                        }
                    }

                    // Small, minimal one-line category selector (All, Channels, Chats, Groups, Bots, Saved, Contacts)
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(DockChatFilter.entries, key = { it.name }) { f ->
                            val selected = dockFilter == f
                            val chipInteraction = remember { MutableInteractionSource() }
                            val chipFocused by chipInteraction.collectIsFocusedAsState()
                            Box(
                                modifier = Modifier
                                    .height(24.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) p.accent else p.bgRoot.copy(alpha = 0.55f))
                                    .border(
                                        width = if (chipFocused) 1.5.dp else 1.dp,
                                        color = when {
                                            chipFocused -> p.accentBright
                                            selected -> p.accent
                                            else -> p.borderSubtle
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                    )
                                    .clickable(interactionSource = chipInteraction, indication = null) { dockFilter = f }
                                    .focusable(interactionSource = chipInteraction)
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = f.label,
                                    color = if (selected) p.onAccent else p.textSecondary,
                                    fontSize = 10.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    LazyColumn(
                        state = dockListState,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (dockFilter == DockChatFilter.ALL || dockFilter == DockChatFilter.SAVED) {
                            item(key = "saved_messages") {
                                val isSelected = selectedChatId == null || selectedChatId == savedDialog?.chatId
                                TvSurfaceCard(
                                    selected = isSelected,
                                    onClick = { onSelectChat(null, "Saved Messages") },
                                    cornerRadius = TvTokens.CardRadiusSmall,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(
                                                when {
                                                    isSelected && p.isDark -> Color(0xFF282B30)
                                                    isSelected -> p.bgSurfaceAlt
                                                    else -> p.bgSurfaceAlt.copy(alpha = 0.5f)
                                                },
                                            )
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(28.dp)
                                                .clip(CircleShape)
                                                .background(p.bgRoot.copy(alpha = 0.85f))
                                                .border(1.dp, p.accentBlue.copy(alpha = 0.45f), CircleShape),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(Icons.Rounded.Bookmark, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(14.dp))
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text("Saved Messages (Personal Cloud)", color = p.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                                Icon(Icons.Rounded.PushPin, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(11.dp))
                                            }
                                            Text(savedDialog?.username?.let { "@$it" } ?: "Personal Cloud", color = p.textSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                                        }
                                        if (isSelected) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                                        }
                                    }
                                }
                            }
                        }

                        items(dockDialogs, key = { it.chatId }) { dlg ->
                            val hasUnread = dlg.unreadCount > 0
                            val isSelected = selectedChatId == dlg.chatId
                            val avatarLabel = remember(dlg.title, dlg.kind) {
                                if (dlg.kind == "channel" || dlg.kind == "group") "#"
                                else dlg.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "C"
                            }
                            val interaction = remember { MutableInteractionSource() }
                            val focused by interaction.collectIsFocusedAsState()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(TvTokens.CardRadiusSmall))
                                    .background(
                                        when {
                                            isSelected && p.isDark -> Color(0xFF282B30)
                                            isSelected -> p.bgSurfaceAlt
                                            hasUnread -> p.bgSurface
                                            else -> Color.Transparent
                                        },
                                    )
                                    .border(
                                        width = if (focused) 2.dp else if (hasUnread || isSelected) 1.dp else 0.dp,
                                        color = when {
                                            focused -> p.accentBright
                                            isSelected -> p.borderSubtle
                                            hasUnread -> p.borderSubtle
                                            else -> Color.Transparent
                                        },
                                        shape = RoundedCornerShape(TvTokens.CardRadiusSmall),
                                    )
                                    .clickable(interactionSource = interaction, indication = null) {
                                        onSelectChat(dlg.chatId, dlg.title)
                                    }
                                    .focusable(interactionSource = interaction),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (hasUnread) {
                                    Box(
                                        modifier = Modifier
                                            .width(3.dp)
                                            .height(36.dp)
                                            .background(p.accentBlue),
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(horizontal = if (hasUnread) 7.dp else 8.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val chatPhoto = chatPhotoProvider(dlg.chatId)
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .background(p.bgSurfaceAlt)
                                            .border(1.dp, p.borderSubtle, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (chatPhoto != null) {
                                            Image(
                                                bitmap = chatPhoto,
                                                contentDescription = dlg.title,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            Text(avatarLabel, color = p.accentBright, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            if (hasUnread) {
                                                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(p.accentBlue))
                                            }
                                            Text(
                                                text = dlg.title,
                                                color = p.textPrimary,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (dlg.kind == "bot") {
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(4.dp))
                                                        .border(1.dp, p.accentBlue.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                                ) {
                                                    Text("BOT", color = p.accentBlue, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                        Text(
                                            text = dlg.username?.let { "@$it" } ?: dlg.kind,
                                            color = p.textMuted,
                                            fontSize = 9.sp,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (hasUnread) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(p.accentBlue)
                                                .padding(horizontal = 7.dp, vertical = 1.dp),
                                        ) {
                                            Text(dlg.unreadCount.toString(), color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxHeight().padding(14.dp)) {
                val mediaWidth = maxWidth
                val sidebarWidth = (mediaWidth * 0.19f).coerceIn(190.dp, 260.dp)
                val splitCols = adaptiveGridCols((mediaWidth - sidebarWidth - 14.dp).coerceAtLeast(320.dp), viewMode)
                if (loading && filteredVideos.isEmpty()) {
                    CinemaSkeletonGrid(columns = adaptiveGridCols(mediaWidth, viewMode))
                } else if (filteredVideos.isEmpty()) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("No videos found in this view", color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("Switch chat or press Refresh to scan Telegram media.", color = p.textSecondary, fontSize = 13.sp)
                    }
                } else {
                    when (filter) {
                        TvCinemaFilter.SERIES -> {
                            val seriesGroups = remember(filteredVideos) { buildSeriesGroups(filteredVideos) }
                            val activeSeries = seriesGroups.firstOrNull { it.showTitle == selectedSeriesTitle } ?: seriesGroups.firstOrNull()
                            val activeSeason = activeSeries?.seasons?.keys?.sorted()?.let { keys ->
                                if (selectedSeasonNum in keys) selectedSeasonNum else keys.firstOrNull()
                            }
                            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                LazyColumn(modifier = Modifier.width(sidebarWidth).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item { Text("Web Series (${seriesGroups.size})", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                                    items(seriesGroups, key = { it.showTitle }) { show ->
                                        TvSurfaceCard(
                                            selected = activeSeries?.showTitle == show.showTitle,
                                            onClick = {
                                                selectedSeriesTitle = show.showTitle
                                                selectedSeasonNum = show.seasons.keys.minOrNull()
                                            },
                                        ) {
                                            Column(modifier = Modifier.fillMaxWidth().padding(11.dp)) {
                                                Text(show.showTitle, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${show.seasons.size} Seasons · ${show.totalCount} Ep", color = p.accent, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                            }
                                        }
                                    }
                                }
                                Column(modifier = Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (activeSeries != null) {
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            item { Text(activeSeries.showTitle, color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                                            items(activeSeries.seasons.keys.sorted()) { sNum ->
                                                TvFocusPill(
                                                    label = "S%02d (%d)".format(sNum, activeSeries.seasons[sNum]?.size ?: 0),
                                                    selected = activeSeason == sNum,
                                                    onClick = { selectedSeasonNum = sNum },
                                                )
                                            }
                                        }
                                        CinemaCardsArea(
                                            videos = activeSeries.seasons[activeSeason].orEmpty(),
                                            isGrid = true,
                                            columns = splitCols,
                                            onPlay = { onPlay(it, 0L) },
                                            onPlayVlc = { onPlayVlc(it, 0L) },
                                            onDownload = onDownload,
                                            thumbProvider = thumbProvider,
                                        )
                                    }
                                }
                            }
                        }

                        TvCinemaFilter.MOVIES -> {
                            val yearGroups = remember(filteredVideos) { buildMovieYearGroups(filteredVideos) }
                            val activeYear = yearGroups.firstOrNull { it.yearLabel == selectedYearLabel } ?: yearGroups.firstOrNull()
                            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                LazyColumn(modifier = Modifier.width(sidebarWidth).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item { Text("Movie Catalog (${yearGroups.size})", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                                    items(yearGroups, key = { it.yearLabel }) { yg ->
                                        TvSurfaceCard(
                                            selected = activeYear?.yearLabel == yg.yearLabel,
                                            onClick = { selectedYearLabel = yg.yearLabel },
                                        ) {
                                            Column(modifier = Modifier.fillMaxWidth().padding(11.dp)) {
                                                Text("${yg.yearLabel} Movies", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                                Text("${yg.videos.size} titles · ${TvFormatters.formatBytes(yg.totalBytes)}", color = p.accent, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                            }
                                        }
                                    }
                                }
                                Column(modifier = Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (activeYear != null) {
                                        Text("${activeYear.yearLabel} Movies", color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                        CinemaCardsArea(
                                            videos = activeYear.videos,
                                            isGrid = true,
                                            columns = splitCols,
                                            onPlay = { onPlay(it, 0L) },
                                            onPlayVlc = { onPlayVlc(it, 0L) },
                                            onDownload = onDownload,
                                            thumbProvider = thumbProvider,
                                        )
                                    }
                                }
                            }
                        }

                        TvCinemaFilter.ALL -> {
                            val grouped = remember(filteredVideos) { groupByDateLabel(filteredVideos) }
                            val cols = adaptiveGridCols(mediaWidth, viewMode)
                            val bentoRows = remember(grouped, cols) { packBentoDateRows(grouped, cols) }
                            LazyColumn(
                                state = bentoListState,
                                contentPadding = PaddingValues(bottom = 20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(bentoRows, key = { row -> row.joinToString("_") { "${it.first.first}_${it.second}" } }) { bentoRow ->
                                    val usedCols = bentoRow.sumOf { it.second }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        bentoRow.forEach { (group, groupSpan) ->
                                            val (dateLabel, dateSubtitle, itemsInGroup) = group
                                            Column(
                                                modifier = Modifier
                                                    .weight(groupSpan.toFloat())
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(p.bgSurface.copy(alpha = 0.48f))
                                                    .border(1.dp, p.borderSubtle, RoundedCornerShape(10.dp))
                                                    .padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(p.accentBright))
                                                    Text(dateLabel, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    if (dateSubtitle.isNotBlank() && dateSubtitle != dateLabel) {
                                                        Text(dateSubtitle, color = p.textMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                                                    }
                                                }
                                                itemsInGroup.chunked(groupSpan).forEach { rowItems ->
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        rowItems.forEach { item ->
                                                            Box(modifier = Modifier.weight(1f)) {
                                                                TvCinemaMediaCard(
                                                                    item = item,
                                                                    isGrid = true,
                                                                    thumb = thumbProvider(item.chatId, item.messageId),
                                                                    onPlay = { onPlay(item, 0L) },
                                                                    onPlayVlc = { onPlayVlc(item, 0L) },
                                                                    onDownload = { onDownload(item) },
                                                                )
                                                            }
                                                        }
                                                        repeat(groupSpan - rowItems.size) {
                                                            Spacer(Modifier.weight(1f))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (usedCols < cols) {
                                            Spacer(Modifier.weight((cols - usedCols).toFloat()))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun CinemaCardsArea(
    videos: List<TvMediaItem>,
    isGrid: Boolean,
    columns: Int,
    onPlay: (TvMediaItem) -> Unit,
    onPlayVlc: (TvMediaItem) -> Unit,
    onDownload: (TvMediaItem) -> Unit,
    thumbProvider: @Composable (Long, Long) -> ImageBitmap?,
) {
    val cols = if (isGrid) columns else 1
    LazyVerticalGrid(
        columns = GridCells.Fixed(cols),
        contentPadding = PaddingValues(bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(TvTokens.CardGap),
        verticalArrangement = Arrangement.spacedBy(TvTokens.CardGap),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(videos, key = { "${it.chatId}_${it.messageId}" }) { item ->
            TvCinemaMediaCard(
                item = item,
                isGrid = isGrid,
                thumb = thumbProvider(item.chatId, item.messageId),
                onPlay = { onPlay(item) },
                onPlayVlc = { onPlayVlc(item) },
                onDownload = { onDownload(item) },
            )
        }
    }
}

@Composable
private fun TvCinemaMediaCard(
    item: TvMediaItem,
    isGrid: Boolean,
    thumb: ImageBitmap?,
    onPlay: () -> Unit,
    onPlayVlc: () -> Unit,
    onDownload: () -> Unit,
) {
    val p = LocalTPotPalette.current
    val ep = item.episodeInfo
    val resLabel = remember(item.height, item.title) {
        when {
            item.height >= 2160 || item.title.contains("2160p", true) || item.title.contains("4k", true) -> "4K"
            item.height >= 1080 || item.title.contains("1080p", true) -> "1080P"
            item.height >= 720 || item.title.contains("720p", true) -> "720P"
            else -> "HD"
        }
    }
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) TvTokens.CardFocusScale else 1f, label = "mediaCardScale")

    Surface(
        modifier = Modifier
            .scale(scale)
            .clip(RoundedCornerShape(TvTokens.CardRadius))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onPlay)
            .focusable(interactionSource = interactionSource),
        shape = RoundedCornerShape(TvTokens.CardRadius),
        color = p.bgSurface,
        shadowElevation = if (focused) 10.dp else 0.dp,
        border = BorderStroke(
            width = if (focused) TvTokens.FocusRingWidth else TvTokens.BorderThin,
            color = if (focused) p.accentBright else p.borderSubtle,
        ),
    ) {
        if (isGrid) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                    TvThumbBox(bitmap = thumb, modifier = Modifier.fillMaxSize())
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)))),
                    )
                    Row(
                        modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TvBadge(resLabel, p.accent, p.onAccent)
                        if (ep != null) TvBadge("S%02d".format(ep.season), p.accentDim, p.accentBright)
                    }
                    if (ep != null) {
                        TvBadge("EP%02d".format(ep.episode), p.accent, p.onAccent, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.7f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = TvFormatters.formatBytes(item.sizeBytes),
                            color = Color.White,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.7f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = TvFormatters.formatDurationSecs(item.durationSecs),
                            color = Color.White,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(item.title, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        val playInteraction = remember { MutableInteractionSource() }
                        val playFocused by playInteraction.collectIsFocusedAsState()
                        val vlcInteraction = remember { MutableInteractionSource() }
                        val vlcFocused by vlcInteraction.collectIsFocusedAsState()
                        val moreInteraction = remember { MutableInteractionSource() }
                        val moreFocused by moreInteraction.collectIsFocusedAsState()
                        var menuOpen by remember { mutableStateOf(false) }

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(30.dp)
                                .scale(if (playFocused) 1.04f else 1f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (playFocused) p.accent.copy(alpha = 0.28f) else p.accentDim.copy(alpha = 0.5f))
                                .border(
                                    width = if (playFocused) TvTokens.FocusRingWidth else 1.dp,
                                    color = if (playFocused) p.accentBright else p.accent.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(6.dp),
                                )
                                .clickable(interactionSource = playInteraction, indication = null, onClick = onPlay)
                                .focusable(interactionSource = playInteraction),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = p.accentBright, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(3.dp))
                            Text("Play", color = p.accentBright, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(30.dp)
                                .scale(if (vlcFocused) 1.04f else 1f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    when {
                                        vlcFocused -> p.accentAmber.copy(alpha = 0.25f)
                                        p.isDark -> Color(0xFF261A06)
                                        else -> p.accentAmber.copy(alpha = 0.14f)
                                    },
                                )
                                .border(
                                    width = if (vlcFocused) TvTokens.FocusRingWidth else 1.dp,
                                    color = if (vlcFocused) p.accentBright else p.accentAmber.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(6.dp),
                                )
                                .clickable(interactionSource = vlcInteraction, indication = null, onClick = onPlayVlc)
                                .focusable(interactionSource = vlcInteraction),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = p.accentAmber, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(3.dp))
                            Text("VLC", color = p.accentAmber, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }

                        Box {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .scale(if (moreFocused) 1.06f else 1f)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(p.bgSurfaceAlt.copy(alpha = 0.8f))
                                    .border(
                                        width = if (moreFocused) TvTokens.FocusRingWidth else 1.dp,
                                        color = if (moreFocused) p.accentBright else p.borderSubtle,
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    .clickable(interactionSource = moreInteraction, indication = null) { menuOpen = true }
                                    .focusable(interactionSource = moreInteraction),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "More actions", tint = p.textSecondary, modifier = Modifier.size(15.dp))
                            }
                            DropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                                containerColor = p.bgSurface,
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Download", color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                                    leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        onDownload()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TvBadge(resLabel, p.accent, p.onAccent)
                Text(item.title, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(TvFormatters.formatDurationSecs(item.durationSecs), color = p.textSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Text(TvFormatters.formatBytes(item.sizeBytes), color = p.textSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                TvFocusPill(label = "Stream", icon = Icons.Rounded.PlayArrow, selected = true, onClick = onPlay)
                TvFocusPill(label = "DL", icon = Icons.Rounded.Download, selected = false, onClick = onDownload)
            }
        }
    }
}

private fun buildSeriesGroups(videos: List<TvMediaItem>): List<CinemaSeriesGroup> {
    val byShow = linkedMapOf<String, MutableMap<Int, MutableList<TvMediaItem>>>()
    videos.forEach { item ->
        val ep = item.episodeInfo ?: return@forEach
        val showMap = byShow.getOrPut(ep.showTitle) { sortedMapOf() }
        showMap.getOrPut(ep.season) { mutableListOf() }.add(item)
    }
    return byShow.map { (show, seasons) ->
        val sortedSeasons = seasons.mapValues { (_, list) -> list.sortedBy { it.episodeInfo?.episode ?: 0 } }
        val latest = seasons.values.flatten().maxOfOrNull { it.dateEpoch } ?: 0L
        CinemaSeriesGroup(show, sortedSeasons, seasons.values.sumOf { it.size }, latest)
    }.sortedByDescending { it.latestEpoch }
}

private fun buildMovieYearGroups(videos: List<TvMediaItem>): List<CinemaYearGroup> {
    val yearRegex = Regex("(19\\d{2}|20\\d{2})")
    val cal = Calendar.getInstance()
    val byYear = linkedMapOf<String, MutableList<TvMediaItem>>()
    videos.forEach { item ->
        val matchYear = yearRegex.findAll(item.filename.ifBlank { item.title }).lastOrNull()?.value
        val yr = matchYear ?: run {
            cal.timeInMillis = item.dateEpoch * 1000L
            cal.get(Calendar.YEAR).toString()
        }
        byYear.getOrPut(yr) { mutableListOf() }.add(item)
    }
    return byYear.map { (yr, list) ->
        CinemaYearGroup(yr, list, list.sumOf { it.sizeBytes })
    }.sortedByDescending { it.yearLabel }
}

private fun groupByDateLabel(videos: List<TvMediaItem>): List<Triple<String, String, List<TvMediaItem>>> {
    val todayCal = Calendar.getInstance()
    val msgCal = Calendar.getInstance()
    val subFmt = SimpleDateFormat("MMM d, yyyy", Locale.US)
    val sameYearFmt = SimpleDateFormat("EEE, MMM d", Locale.US)
    val otherYearFmt = SimpleDateFormat("EEE, MMM d, yyyy", Locale.US)
    val groups = linkedMapOf<String, Pair<String, MutableList<TvMediaItem>>>()
    videos.forEach { item ->
        msgCal.timeInMillis = item.dateEpoch * 1000L
        val sameYear = todayCal.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR)
        val dayDiff = todayCal.get(Calendar.DAY_OF_YEAR) - msgCal.get(Calendar.DAY_OF_YEAR)
        val dateObj = Date(item.dateEpoch * 1000L)
        val label = when {
            sameYear && dayDiff == 0 -> "Today"
            sameYear && dayDiff == 1 -> "Yesterday"
            sameYear -> sameYearFmt.format(dateObj)
            else -> otherYearFmt.format(dateObj)
        }
        val subtitle = if (label == "Today" || label == "Yesterday") subFmt.format(dateObj) else ""
        groups.getOrPut(label) { subtitle to mutableListOf() }.second.add(item)
    }
    return groups.entries.map { Triple(it.key, it.value.first, it.value.second) }
}

private fun packBentoDateRows(
    groups: List<Triple<String, String, List<TvMediaItem>>>,
    maxCols: Int,
): List<List<Pair<Triple<String, String, List<TvMediaItem>>, Int>>> {
    val rows = mutableListOf<List<Pair<Triple<String, String, List<TvMediaItem>>, Int>>>()
    var currentRow = mutableListOf<Pair<Triple<String, String, List<TvMediaItem>>, Int>>()
    var used = 0
    for (g in groups) {
        val span = g.third.size.coerceIn(1, maxCols)
        if (used + span > maxCols && currentRow.isNotEmpty()) {
            rows.add(currentRow)
            currentRow = mutableListOf()
            used = 0
        }
        currentRow.add(g to span)
        used += span
        if (used >= maxCols) {
            rows.add(currentRow)
            currentRow = mutableListOf()
            used = 0
        }
    }
    if (currentRow.isNotEmpty()) rows.add(currentRow)
    return rows
}

private fun adaptiveGridCols(availableWidth: Dp, mode: TvCinemaViewMode): Int {
    val targetCardWidth = when (mode) {
        TvCinemaViewMode.LARGE -> 305.dp
        TvCinemaViewMode.STANDARD -> 230.dp
        TvCinemaViewMode.COMPACT -> 185.dp
    }
    return (availableWidth / targetCardWidth).toInt().coerceIn(1, 7)
}

@Composable
private fun CinemaViewSwitcher(
    viewMode: TvCinemaViewMode,
    onSelect: (TvCinemaViewMode) -> Unit,
) {
    val p = LocalTPotPalette.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(p.bgRoot.copy(alpha = 0.92f))
            .border(1.dp, p.borderSubtle, RoundedCornerShape(8.dp))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        TvCinemaViewMode.entries.forEach { mode ->
            val selected = viewMode == mode
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            val tint = when {
                selected && p.isDark -> Color(0xFF09131A)
                selected -> p.bgSurface
                else -> p.textSecondary
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        when {
                            selected && p.isDark -> Color(0xFFEDEDED)
                            selected -> p.textPrimary
                            else -> Color.Transparent
                        },
                    )
                    .border(
                        width = if (focused) 1.5.dp else 0.dp,
                        color = if (focused) p.accentBright else Color.Transparent,
                        shape = RoundedCornerShape(6.dp),
                    )
                    .clickable(interactionSource = interaction, indication = null) { onSelect(mode) }
                    .focusable(interactionSource = interaction),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(15.dp)) {
                    val strokeW = 1.4.dp.toPx()
                    when (mode) {
                        TvCinemaViewMode.LARGE -> {
                            val gap = size.width * 0.16f
                            val cell = (size.width - gap) / 2f
                            val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                            for (row in 0..1) {
                                for (col in 0..1) {
                                    drawRoundRect(
                                        color = tint,
                                        topLeft = Offset(col * (cell + gap), row * (cell + gap)),
                                        size = Size(cell, cell),
                                        cornerRadius = r,
                                        style = Stroke(width = strokeW),
                                    )
                                }
                            }
                        }
                        TvCinemaViewMode.COMPACT -> {
                            drawRoundRect(
                                color = tint,
                                topLeft = Offset.Zero,
                                size = size,
                                cornerRadius = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx()),
                                style = Stroke(width = strokeW),
                            )
                            val pad = size.width * 0.22f
                            val step = (size.width - pad * 2f) / 2f
                            val dotR = 1.15.dp.toPx()
                            for (row in 0..2) {
                                for (col in 0..2) {
                                    drawCircle(
                                        color = tint,
                                        radius = dotR,
                                        center = Offset(pad + col * step, pad + row * step),
                                    )
                                }
                            }
                        }
                        TvCinemaViewMode.STANDARD -> {
                            val gap = size.width * 0.16f
                            val cell = (size.width - gap) / 2f
                            val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                            val innerPad = cell * 0.28f
                            val innerSize = cell - innerPad * 2f
                            for (row in 0..1) {
                                for (col in 0..1) {
                                    val x = col * (cell + gap)
                                    val y = row * (cell + gap)
                                    drawRoundRect(
                                        color = tint,
                                        topLeft = Offset(x, y),
                                        size = Size(cell, cell),
                                        cornerRadius = r,
                                        style = Stroke(width = strokeW),
                                    )
                                    drawRoundRect(
                                        color = tint.copy(alpha = 0.72f),
                                        topLeft = Offset(x + innerPad, y + innerPad),
                                        size = Size(innerSize, innerSize),
                                        cornerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx()),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CinemaSkeletonGrid(columns: Int) {
    val p = LocalTPotPalette.current
    val pulse = rememberInfiniteTransition(label = "skeletonPulse")
    val alpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.78f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "skeletonAlpha",
    )
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns.coerceAtLeast(1)),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(columns * 2) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(TvTokens.CardRadius))
                    .background(p.bgSurface.copy(alpha = 0.6f))
                    .border(1.dp, p.borderSubtle, RoundedCornerShape(TvTokens.CardRadius)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .background(p.bgSurfaceAlt.copy(alpha = alpha)),
                )
                Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(modifier = Modifier.fillMaxWidth(0.72f).height(12.dp).clip(RoundedCornerShape(4.dp)).background(p.bgSurfaceAlt.copy(alpha = alpha)))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(modifier = Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(6.dp)).background(p.bgSurfaceAlt.copy(alpha = alpha)))
                        Box(modifier = Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(6.dp)).background(p.bgSurfaceAlt.copy(alpha = alpha)))
                    }
                }
            }
        }
    }
}
