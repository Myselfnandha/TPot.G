package com.tgpowersuite.app.tv.ui.screens

import com.tgpowersuite.app.tv.ui.components.TvSidePanel
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Window
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.tgpowersuite.app.tv.ui.components.TvActionButton
import com.tgpowersuite.app.tv.ui.components.TvActiveTopicBar
import com.tgpowersuite.app.tv.ui.components.TvBadge
import com.tgpowersuite.app.tv.ui.components.TvDpadTextField
import com.tgpowersuite.app.tv.ui.components.TvFocusPill
import com.tgpowersuite.app.tv.ui.components.TvIconButton
import com.tgpowersuite.app.tv.ui.components.TvPrimaryButton
import com.tgpowersuite.app.tv.ui.components.TvSecondaryButton
import com.tgpowersuite.app.tv.ui.components.TvSurfaceCard
import com.tgpowersuite.app.tv.ui.components.TvThumbBox
import com.tgpowersuite.app.tv.ui.components.TvTopicSelectorPane
import com.tgpowersuite.app.tv.ui.models.TvContinueItem
import com.tgpowersuite.app.tv.ui.models.TvDialogItem
import com.tgpowersuite.app.tv.ui.models.TvFormatters
import com.tgpowersuite.app.tv.ui.models.TvForumTopicItem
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

enum class DockChatFilter(val label: String) {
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

/**
 * Platform-provided back handler hook so shared Compose UI (`tv-ui-shared`) can intercept
 * system back presses on Android without pulling `androidx.activity` into desktop `:tv-preview`.
 */
val LocalTvBackHandler = compositionLocalOf<@Composable (enabled: Boolean, onBack: () -> Unit) -> Unit> {
    { _, _ -> }
}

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
    thumbProvider: @Composable (Long, Long) -> ImageBitmap? = { _, _ -> null },
    chatPhotoProvider: @Composable (Long) -> ImageBitmap? = { null },
    initialFilter: TvCinemaFilter = TvCinemaFilter.ALL,
    initialSort: TvCinemaSort = TvCinemaSort.NEWEST,
    initialViewMode: TvCinemaViewMode = TvCinemaViewMode.COMPACT,
    initialShowChatDock: Boolean = true,
    initialSearchQuery: String = "",
    initialSeriesTitle: String? = null,
    initialSeasonNum: Int? = null,
    initialYearLabel: String? = null,
    initialDockFilter: DockChatFilter = DockChatFilter.ALL,
    initialDockSearch: String = "",
    onFilterChange: (TvCinemaFilter) -> Unit = {},
    onSortChange: (TvCinemaSort) -> Unit = {},
    onViewModeChange: (TvCinemaViewMode) -> Unit = {},
    onToggleChatDock: (Boolean) -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onSeriesSelectionChange: (String?, Int?) -> Unit = { _, _ -> },
    onYearSelectionChange: (String?) -> Unit = {},
    onDockFilterChange: (DockChatFilter) -> Unit = {},
    onDockSearchChange: (String) -> Unit = {},
    selfUserId: Long? = null,
    isVisible: Boolean = true,
    loadNotice: String? = null,
    topics: List<TvForumTopicItem> = emptyList(),
    selectedTopic: TvForumTopicItem? = null,
    showTopicPicker: Boolean = false,
    loadingTopics: Boolean = false,
    onSelectTopic: (TvForumTopicItem?) -> Unit = {},
    onBackToTopics: () -> Unit = {},
) {
    val p = LocalTPotPalette.current

    var filter by remember { mutableStateOf(initialFilter) }
    var sort by remember { mutableStateOf(initialSort) }
    var searchQuery by remember { mutableStateOf(initialSearchQuery) }
    var searchExpanded by remember { mutableStateOf(initialSearchQuery.isNotBlank()) }
    var viewMode by remember { mutableStateOf(initialViewMode) }
    var dockSearch by remember { mutableStateOf(initialDockSearch) }
    var dockSearchExpanded by remember { mutableStateOf(initialDockSearch.isNotBlank()) }
    var dockFilter by remember { mutableStateOf(initialDockFilter) }
    val dockListState = rememberLazyListState()


    var selectedSeriesTitle by remember { mutableStateOf(initialSeriesTitle) }
    var selectedSeasonNum by remember { mutableStateOf(initialSeasonNum) }
    var selectedYearLabel by remember { mutableStateOf(initialYearLabel) }

    val isSelectedForum = remember(dialogs, selectedChatId) {
        dialogs.firstOrNull { it.chatId == selectedChatId }?.isForum == true
    }

    val inDrillDown = filter == TvCinemaFilter.SERIES ||
        filter == TvCinemaFilter.MOVIES ||
        selectedSeriesTitle != null ||
        selectedYearLabel != null
    LocalTvBackHandler.current(isSelectedForum && topics.isNotEmpty() && !showTopicPicker && !inDrillDown) {
        onBackToTopics()
    }
    LocalTvBackHandler.current(inDrillDown) {
        selectedSeriesTitle = null
        selectedSeasonNum = null
        onSeriesSelectionChange(null, null)
        selectedYearLabel = null
        onYearSelectionChange(null)
        if (filter != TvCinemaFilter.ALL) {
            filter = TvCinemaFilter.ALL
            onFilterChange(TvCinemaFilter.ALL)
        }
    }

    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val firstMediaPlayFocus = remember { FocusRequester() }
    val restoreMediaFocus = remember { FocusRequester() }
    val mediaAreaFocus = remember { FocusRequester() }
    val sidebarFirstFocus = remember { FocusRequester() }
    val selectedChatFocus = remember { FocusRequester() }
    val firstVisibleChatFocus = remember { FocusRequester() }
    val firstChipFocus = remember { FocusRequester() }
    val topicFirstFocus = remember { FocusRequester() }
    var didRequestInitialFocus by remember { mutableStateOf(false) }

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
            TvCinemaSort.NEWEST -> base.sortedWith(compareByDescending<TvMediaItem> { it.dateEpoch }.thenByDescending { it.messageId })
            TvCinemaSort.SIZE -> base.sortedWith(compareByDescending<TvMediaItem> { it.sizeBytes }.thenByDescending { it.messageId })
            TvCinemaSort.NAME -> base.sortedWith(compareBy<TvMediaItem> { it.title.lowercase(Locale.US) }.thenBy { it.messageId })
        }
    }

    var cinemaHasFocus by remember { mutableStateOf(false) }
    var wasCinemaVisible by remember { mutableStateOf(isVisible) }
    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(p.bgRoot).onFocusChanged { cinemaHasFocus = it.hasFocus }) {
        val isCompact = maxWidth < 700.dp
        val isWideDesktop = maxWidth >= 1200.dp
        var showChatDock by remember(isCompact) { mutableStateOf(if (isCompact) false else initialShowChatDock) }

        LocalTvBackHandler.current(isCompact && showChatDock) {
            showChatDock = false
            onToggleChatDock(false)
        }
        val focusMediaArea: () -> Boolean = {
            restoreMediaFocus.tryTvFocus() || firstMediaPlayFocus.tryTvFocus() || mediaAreaFocus.tryTvFocus()
        }
        val focusDownFromFilterBar: () -> Boolean = {
            when {
                showTopicPicker -> topicFirstFocus.tryTvFocus()
                !isCompact && (filter == TvCinemaFilter.MOVIES || filter == TvCinemaFilter.SERIES) ->
                    sidebarFirstFocus.tryTvFocus() || focusMediaArea()
                else -> focusMediaArea()
            }
        }
        LaunchedEffect(isVisible, showTopicPicker, showChatDock, loading, filteredVideos.isNotEmpty()) {
            val returningToCinema = isVisible && !wasCinemaVisible
            wasCinemaVisible = isVisible
            if (isVisible && (!didRequestInitialFocus || returningToCinema)) {
                didRequestInitialFocus = true
                withFrameNanos { }
                if (!cinemaHasFocus) {
                    val focused = when {
                        showTopicPicker -> topicFirstFocus.tryTvFocus()
                        !loading && filteredVideos.isNotEmpty() -> focusMediaArea()
                        showChatDock -> selectedChatFocus.tryTvFocus() || firstVisibleChatFocus.tryTvFocus()
                        else -> focusMediaArea()
                    }
                    if (!focused) {
                        didRequestInitialFocus = false
                    }
                }
            }
        }
        val filterBarDownModifier = Modifier.onPreviewKeyEvent { ev ->
            if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown) {
                focusDownFromFilterBar()
            } else {
                false
            }
        }
        val renderChatDock: @Composable (Modifier) -> Unit = { panelModifier ->
            val primaryDockTabs = remember {
                listOf(
                    DockChatFilter.ALL,
                    DockChatFilter.CHANNELS,
                    DockChatFilter.CHATS,
                    DockChatFilter.GROUPS,
                )
            }
            val dockDialogs = remember(dialogs, dockSearch, dockFilter, selfUserId) {
                val q = dockSearch.trim().lowercase(Locale.US)
                dialogs.filter { d ->
                    if (d.kind == "saved_messages" || d.kind == "saved" || (selfUserId != null && d.chatId == selfUserId)) {
                        return@filter false
                    }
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
            val savedDialog = remember(dialogs, selfUserId) {
                dialogs.firstOrNull {
                    it.kind == "saved_messages" || it.kind == "saved" || (selfUserId != null && it.chatId == selfUserId)
                }
            }
            val resolvedSavedChatId = savedDialog?.chatId ?: selfUserId
            val allSourcesCount = remember(dialogs) { dialogs.size }

            Column(
                modifier = panelModifier
                    .focusGroup()
                    .background(p.bgSurface.copy(alpha = if (isCompact) 0.99f else 0.96f))
                    .padding(horizontal = 12.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Sources header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Sources",
                            color = p.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(p.accentDim.copy(alpha = if (p.isDark) 0.75f else 0.9f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = allSourcesCount.toString(),
                                color = if (p.isDark) p.accentBright else p.accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TvIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = "Refresh chats",
                            compact = true,
                            loading = loading,
                            onClick = onRefresh,
                        )
                        TvIconButton(
                            icon = Icons.Rounded.Close,
                            contentDescription = "Hide sources",
                            compact = true,
                            onClick = {
                                showChatDock = false
                                onToggleChatDock(false)
                            },
                        )
                    }
                }

                // Clean always-visible search input
                var dockSearchFocused by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(p.bgRoot.copy(alpha = if (p.isDark) 0.75f else 0.92f))
                        .border(
                            width = if (dockSearchFocused) 2.dp else 1.dp,
                            color = if (dockSearchFocused) p.accentBright else p.borderSubtle,
                            shape = RoundedCornerShape(10.dp),
                        )
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = if (dockSearchFocused) p.accentBright else p.textMuted,
                        modifier = Modifier.size(15.dp),
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        if (dockSearch.isEmpty()) {
                            Text(
                                text = "Search sources...",
                                color = p.textMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TvGatedSearchField(
                            value = dockSearch,
                            onValueChange = {
                                dockSearch = it
                                onDockSearchChange(it)
                                dockSearchExpanded = it.isNotBlank()
                            },
                            textStyle = TextStyle(color = p.textPrimary, fontSize = 12.sp),
                            cursorColor = p.accent,
                            onFocusStateChange = { dockSearchFocused = it },
                        )
                    }
                    if (dockSearch.isNotEmpty()) {
                        val clearInteraction = remember { MutableInteractionSource() }
                        val clearFocused by clearInteraction.collectIsFocusedAsState()
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(if (clearFocused) p.accent.copy(alpha = 0.2f) else Color.Transparent)
                                .clickable(interactionSource = clearInteraction, indication = null) {
                                    dockSearch = ""
                                    onDockSearchChange("")
                                    dockSearchExpanded = false
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear search",
                                tint = p.textSecondary,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }

                // Underline filter tabs: All | Channels | Chats | Groups
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    primaryDockTabs.forEachIndexed { chipIdx, f ->
                        val active = dockFilter == f
                        val tabInteraction = remember { MutableInteractionSource() }
                        val tabFocused by tabInteraction.collectIsFocusedAsState()
                        Column(
                            modifier = Modifier
                                .then(if (chipIdx == 0) Modifier.focusRequester(firstChipFocus) else Modifier)
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown) {
                                        firstVisibleChatFocus.tryTvFocus() || selectedChatFocus.tryTvFocus()
                                    } else {
                                        false
                                    }
                                }
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (tabFocused) p.accent.copy(alpha = 0.14f) else Color.Transparent)
                                .clickable(interactionSource = tabInteraction, indication = null) {
                                    dockFilter = f
                                    onDockFilterChange(f)
                                }
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = f.label,
                                color = when {
                                    active -> if (p.isDark) p.accentBright else p.accent
                                    tabFocused -> p.textPrimary
                                    else -> p.textSecondary
                                },
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                            )
                            Box(
                                modifier = Modifier
                                    .width(if (active) 28.dp else 0.dp)
                                    .height(2.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (active) p.accent else Color.Transparent),
                            )
                        }
                    }
                }
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderSubtle))

                val showSavedInDock = dockFilter == DockChatFilter.ALL || dockFilter == DockChatFilter.SAVED
                val allSourcesSelected = selectedChatId == null
                val savedIsSelected = resolvedSavedChatId != null && selectedChatId == resolvedSavedChatId
                val hasSelectedInDock = (showSavedInDock && (allSourcesSelected || savedIsSelected)) ||
                    dockDialogs.any { it.chatId == selectedChatId }
                val firstVisibleLazyIdx by remember(dockListState) {
                    derivedStateOf {
                        dockListState.layoutInfo.visibleItemsInfo
                            .firstOrNull { it.offset >= -it.size / 2 }
                            ?.index ?: dockListState.firstVisibleItemIndex
                    }
                }

                LazyColumn(
                    state = dockListState,
                    modifier = Modifier.weight(1f).fillMaxWidth().focusGroup(),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    // Pinned All sources row
                    if (dockFilter == DockChatFilter.ALL) {
                        item(key = "all_sources") {
                            val attachFocus = allSourcesSelected || !hasSelectedInDock
                            val attachFirstVisible = firstVisibleLazyIdx == 0
                            val rowInteraction = remember { MutableInteractionSource() }
                            val rowFocused by rowInteraction.collectIsFocusedAsState()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (attachFocus) Modifier.focusRequester(selectedChatFocus) else Modifier)
                                    .then(if (attachFirstVisible) Modifier.focusRequester(firstVisibleChatFocus) else Modifier)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        when {
                                            rowFocused -> p.accent.copy(alpha = if (p.isDark) 0.24f else 0.16f)
                                            allSourcesSelected -> p.accentDim
                                            else -> Color.Transparent
                                        },
                                    )
                                    .border(
                                        width = if (rowFocused) 2.dp else 0.dp,
                                        color = if (rowFocused) p.accentBright else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight && (showTopicPicker || (!loading && filteredVideos.isNotEmpty()))) {
                                            focusDownFromFilterBar()
                                        } else {
                                            false
                                        }
                                    }
                                    .clickable(interactionSource = rowInteraction, indication = null) {
                                        onSelectChat(null, "All sources")
                                        if (isCompact) {
                                            showChatDock = false
                                            onToggleChatDock(false)
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(p.accent.copy(alpha = if (p.isDark) 0.22f else 0.16f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.GridView,
                                        contentDescription = null,
                                        tint = if (p.isDark) p.accentBright else p.accent,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                                Text(
                                    text = "All sources",
                                    color = p.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (allSourcesSelected) FontWeight.Bold else FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(p.bgSurfaceAlt)
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = allSourcesCount.toString(),
                                        color = p.textSecondary,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }

                    // Pinned Saved Messages row
                    if (showSavedInDock) {
                        item(key = "saved_messages") {
                            val attachFocus = savedIsSelected
                            val attachFirstVisible = firstVisibleLazyIdx == (if (dockFilter == DockChatFilter.ALL) 1 else 0)
                            val rowInteraction = remember { MutableInteractionSource() }
                            val rowFocused by rowInteraction.collectIsFocusedAsState()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(if (attachFocus) Modifier.focusRequester(selectedChatFocus) else Modifier)
                                    .then(if (attachFirstVisible) Modifier.focusRequester(firstVisibleChatFocus) else Modifier)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        when {
                                            rowFocused -> p.accent.copy(alpha = if (p.isDark) 0.24f else 0.16f)
                                            savedIsSelected -> p.accentDim
                                            else -> Color.Transparent
                                        },
                                    )
                                    .border(
                                        width = if (rowFocused) 2.dp else 0.dp,
                                        color = if (rowFocused) p.accentBright else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight && (showTopicPicker || (!loading && filteredVideos.isNotEmpty()))) {
                                            focusDownFromFilterBar()
                                        } else {
                                            false
                                        }
                                    }
                                    .clickable(interactionSource = rowInteraction, indication = null) {
                                        onSelectChat(resolvedSavedChatId, savedDialog?.title ?: "Saved Messages")
                                        if (isCompact) {
                                            showChatDock = false
                                            onToggleChatDock(false)
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(p.accentBlue.copy(alpha = if (p.isDark) 0.22f else 0.14f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Bookmark,
                                        contentDescription = null,
                                        tint = p.accentBlue,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                                Text(
                                    text = "Saved Messages",
                                    color = p.textPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (savedIsSelected) FontWeight.Bold else FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (savedDialog != null && savedDialog.unreadCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(p.bgSurfaceAlt)
                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = savedDialog.unreadCount.toString(),
                                            color = p.textSecondary,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.PushPin,
                                        contentDescription = null,
                                        tint = p.textMuted,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                        }
                    }

                    // Channel / Chat / Group rows with colored circular badges
                    itemsIndexed(dockDialogs, key = { _, it -> it.chatId }) { idx, dlg ->
                        val hasUnread = dlg.unreadCount > 0
                        val isSelected = selectedChatId == dlg.chatId
                        val attachFocus = isSelected || (!hasSelectedInDock && !showSavedInDock && idx == 0)
                        val offset = (if (dockFilter == DockChatFilter.ALL) 1 else 0) + (if (showSavedInDock) 1 else 0)
                        val attachFirstVisible = (idx + offset) == firstVisibleLazyIdx
                        val avatarLabel = remember(dlg.title, dlg.kind) {
                            dlg.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "#"
                        }
                        val badgeColor = remember(dlg.chatId) {
                            val palette = listOf(
                                Color(0xFF0EA5E9),
                                Color(0xFF10B981),
                                Color(0xFF8B5CF6),
                                Color(0xFFF59E0B),
                                Color(0xFFEF4444),
                                Color(0xFF06B6D4),
                                Color(0xFFEC4899),
                                Color(0xFF14B8A6),
                            )
                            palette[((dlg.chatId % palette.size) + palette.size).toInt() % palette.size]
                        }
                        val interaction = remember { MutableInteractionSource() }
                        val focused by interaction.collectIsFocusedAsState()
                        val pressed by interaction.collectIsPressedAsState()
                        val rowScale by animateFloatAsState(
                            targetValue = when {
                                pressed -> TvTokens.PressScale
                                focused -> TvTokens.FocusScale
                                else -> 1f
                            },
                            label = "dockDialogRowScale",
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (attachFocus) Modifier.focusRequester(selectedChatFocus) else Modifier)
                                .then(if (attachFirstVisible) Modifier.focusRequester(firstVisibleChatFocus) else Modifier)
                                .zIndex(if (focused) 1f else 0f)
                                .scale(rowScale)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        focused -> p.accent.copy(alpha = if (p.isDark) 0.24f else 0.16f)
                                        isSelected -> p.accentDim
                                        else -> Color.Transparent
                                    },
                                )
                                .border(
                                    width = if (focused) 2.dp else 0.dp,
                                    color = if (focused) p.accentBright else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight && (showTopicPicker || (!loading && filteredVideos.isNotEmpty()))) {
                                        focusDownFromFilterBar()
                                    } else {
                                        false
                                    }
                                }
                                .clickable(interactionSource = interaction, indication = null) {
                                    onSelectChat(dlg.chatId, dlg.title)
                                    if (isCompact) {
                                        showChatDock = false
                                        onToggleChatDock(false)
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val chatPhoto = chatPhotoProvider(dlg.chatId)
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(badgeColor),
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
                                    Text(
                                        text = avatarLabel,
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                            Text(
                                text = dlg.title,
                                color = if (isSelected) p.textPrimary else p.textSecondary,
                                fontSize = 13.sp,
                                fontWeight = if (isSelected || hasUnread) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (hasUnread) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(p.accentBlue)
                                        .padding(horizontal = 6.dp, vertical = 1.dp),
                                ) {
                                    Text(
                                        text = dlg.unreadCount.toString(),
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom Connected status dot
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderSubtle))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(p.accent),
                    )
                    Text(
                        text = if (loading) "Syncing..." else "Connected",
                        color = p.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            if (loadNotice != null) {
                Text(
                    text = loadNotice,
                    color = p.accentAmber,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                )
            }
            // Main Library header (shown above the media pane when sources dock is hidden or inline on desktop)
            val renderLibraryHeader: @Composable () -> Unit = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Row 1: Bold Library heading on left, clean search bar on right
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (!showChatDock) {
                                TvActionButton(
                                    label = "Sources",
                                    icon = Icons.AutoMirrored.Rounded.Chat,
                                    primary = false,
                                    compact = true,
                                    onClick = {
                                        showChatDock = true
                                        onToggleChatDock(true)
                                    },
                                )
                            }
                            Text(
                                text = "Library",
                                color = p.textPrimary,
                                fontSize = if (isCompact) 22.sp else 26.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                            if (selectedChatName.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(p.accentDim)
                                        .padding(horizontal = 10.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = "$selectedChatName · ${filteredVideos.size}",
                                        color = if (p.isDark) p.accentBright else p.accent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        var libSearchFocused by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .widthIn(min = if (isCompact) 140.dp else 220.dp, max = if (isCompact) 180.dp else 300.dp)
                                .height(38.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(p.bgSurface)
                                .border(
                                    width = if (libSearchFocused) 2.dp else 1.dp,
                                    color = if (libSearchFocused) p.accentBright else p.borderSubtle,
                                    shape = RoundedCornerShape(999.dp),
                                )
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = if (libSearchFocused) p.accentBright else p.textMuted,
                                modifier = Modifier.size(16.dp),
                            )
                            Box(modifier = Modifier.weight(1f)) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = "Search library...",
                                        color = p.textMuted,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                    )
                                }
                                TvGatedSearchField(
                                    value = searchQuery,
                                    onValueChange = {
                                        searchQuery = it
                                        onSearchQueryChange(it)
                                        searchExpanded = it.isNotBlank()
                                    },
                                    textStyle = TextStyle(color = p.textPrimary, fontSize = 13.sp),
                                    cursorColor = p.accent,
                                    onFocusStateChange = { libSearchFocused = it },
                                )
                            }
                            if (searchQuery.isNotEmpty()) {
                                TvIconButton(
                                    icon = Icons.Rounded.Close,
                                    contentDescription = "Clear search",
                                    compact = true,
                                    onClick = {
                                        searchQuery = ""
                                        onSearchQueryChange("")
                                        searchExpanded = false
                                    },
                                )
                            }
                        }
                    }

                    // Row 2: Segmented pills (All videos | Movies | Series) + Sort + Grid/List toggle + Refresh
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(p.bgSurface)
                                .border(1.dp, p.borderSubtle, RoundedCornerShape(999.dp))
                                .padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            TvCinemaFilter.entries.forEach { f ->
                                val active = filter == f
                                val label = when (f) {
                                    TvCinemaFilter.ALL -> "All videos"
                                    TvCinemaFilter.MOVIES -> "Movies"
                                    TvCinemaFilter.SERIES -> "Series"
                                }
                                val tabInteraction = remember { MutableInteractionSource() }
                                val tabFocused by tabInteraction.collectIsFocusedAsState()
                                val tabPressed by tabInteraction.collectIsPressedAsState()
                                val tabScale by animateFloatAsState(
                                    targetValue = when {
                                        tabPressed -> TvTokens.PressScale
                                        tabFocused -> TvTokens.FocusScale
                                        else -> 1f
                                    },
                                    label = "cinemaFilterTabScale",
                                )
                                Box(
                                    modifier = Modifier
                                        .then(filterBarDownModifier)
                                        .zIndex(if (tabFocused) 1f else 0f)
                                        .scale(tabScale)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(
                                            when {
                                                active -> p.accent
                                                tabFocused -> p.accent.copy(alpha = if (p.isDark) 0.22f else 0.14f)
                                                else -> Color.Transparent
                                            },
                                        )
                                        .border(
                                            width = if (tabFocused) 2.dp else 0.dp,
                                            color = if (tabFocused) (if (active) p.onAccent else p.accentBright) else Color.Transparent,
                                            shape = RoundedCornerShape(999.dp),
                                        )
                                        .clickable(interactionSource = tabInteraction, indication = null) {
                                            filter = f
                                            onFilterChange(f)
                                        }
                                        .padding(horizontal = 14.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = label,
                                        color = when {
                                            active -> p.onAccent
                                            tabFocused -> p.textPrimary
                                            else -> p.textSecondary
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.weight(1f))

                        TvSecondaryButton(
                            label = sort.label,
                            icon = Icons.AutoMirrored.Rounded.Sort,
                            compact = true,
                            modifier = filterBarDownModifier,
                            onClick = {
                                val entries = TvCinemaSort.entries
                                sort = entries[(sort.ordinal + 1) % entries.size]
                                onSortChange(sort)
                            },
                        )
                        CinemaViewSwitcher(
                            viewMode = viewMode,
                            modifier = filterBarDownModifier,
                            onSelect = {
                                viewMode = it
                                onViewModeChange(it)
                            },
                        )
                        TvIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = "Refresh Cinema",
                            compact = true,
                            loading = loading,
                            modifier = filterBarDownModifier,
                            onClick = onRefresh,
                        )
                    }
                }
            }

            val renderMediaBody: @Composable (Dp) -> Unit = { mediaWidth ->
                val sidebarWidth = (mediaWidth * 0.19f).coerceIn(190.dp, 260.dp)
                val splitCols = if (isCompact) {
                    adaptiveGridCols(mediaWidth, viewMode)
                } else {
                    adaptiveGridCols((mediaWidth - sidebarWidth - 14.dp).coerceAtLeast(320.dp), viewMode)
                }
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    renderLibraryHeader()
                    if (showTopicPicker) {
                        TvTopicSelectorPane(
                            topics = topics,
                            selectedTopic = selectedTopic,
                            loading = loadingTopics,
                            onSelectTopic = onSelectTopic,
                            initialFocusRequester = topicFirstFocus,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        if (isSelectedForum && topics.isNotEmpty()) {
                            TvActiveTopicBar(
                                selectedTopic = selectedTopic,
                                onBackToTopics = onBackToTopics,
                            )
                        }
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            if (loading && filteredVideos.isEmpty()) {
                        CinemaSkeletonGrid(columns = adaptiveGridCols(mediaWidth, viewMode))
                    } else if (filteredVideos.isEmpty()) {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(if (loadNotice != null) "Library unavailable" else "No matching videos", color = p.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            TvSecondaryButton("Refresh", onRefresh)
                        }
                    } else {
                        when (filter) {
                            TvCinemaFilter.SERIES -> {
                                val seriesGroups = remember(filteredVideos) { buildSeriesGroups(filteredVideos) }
                                val activeSeries = seriesGroups.firstOrNull { it.showTitle == selectedSeriesTitle } ?: seriesGroups.firstOrNull()
                                val activeSeason = activeSeries?.seasons?.keys?.sorted()?.let { keys ->
                                    if (selectedSeasonNum in keys) selectedSeasonNum else keys.firstOrNull()
                                }
                                if (isCompact) {
                                    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            items(seriesGroups, key = { it.showTitle }) { show ->
                                                TvFocusPill(
                                                    label = "${show.showTitle} (${show.totalCount})",
                                                    selected = activeSeries?.showTitle == show.showTitle,
                                                    onClick = {
                                                        selectedSeriesTitle = show.showTitle
                                                        val firstSeason = show.seasons.keys.minOrNull()
                                                        selectedSeasonNum = firstSeason
                                                        onSeriesSelectionChange(show.showTitle, firstSeason)
                                                    },
                                                )
                                            }
                                        }
                                        if (activeSeries != null) {
                                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                items(activeSeries.seasons.keys.sorted()) { sNum ->
                                                    TvFocusPill(
                                                        label = "S%02d (%d)".format(sNum, activeSeries.seasons[sNum]?.size ?: 0),
                                                        selected = activeSeason == sNum,
                                                        onClick = {
                                                            selectedSeasonNum = sNum
                                                            onSeriesSelectionChange(activeSeries.showTitle, sNum)
                                                        },
                                                    )
                                                }
                                            }
                                            CinemaCardsArea(
                                                videos = activeSeries.seasons[activeSeason].orEmpty(),
                                                history = continueItems,
                                                visible = isVisible,
                                                columns = splitCols,
                                                onPlay = onPlay,
                                                onPlayVlc = onPlayVlc,
                                                thumbProvider = thumbProvider,
                                                entryRequest = 0,
                                                firstPlayFocusRequester = firstMediaPlayFocus,
                                                restoreFocusRequester = restoreMediaFocus,
                                                mediaAreaFocusRequester = mediaAreaFocus,
                                                leftDockFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) selectedChatFocus else null,
                                                leftDockFallbackFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) firstVisibleChatFocus else null,
                                            )
                                        }
                                    }
                                } else {
                                    Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                        LazyColumn(modifier = Modifier.width(sidebarWidth).fillMaxHeight().focusGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            item { Text("Web Series (${seriesGroups.size})", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                                            itemsIndexed(seriesGroups, key = { _, it -> it.showTitle }) { idx, show ->
                                                TvSurfaceCard(
                                                    modifier = Modifier
                                                        .then(if (idx == 0) Modifier.focusRequester(sidebarFirstFocus) else Modifier)
                                                        .onPreviewKeyEvent { ev ->
                                                            if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionLeft && showChatDock) {
                                                                selectedChatFocus.tryTvFocus() || firstVisibleChatFocus.tryTvFocus()
                                                            } else {
                                                                false
                                                            }
                                                        },
                                                    selected = activeSeries?.showTitle == show.showTitle,
                                                    onClick = {
                                                        selectedSeriesTitle = show.showTitle
                                                        val firstSeason = show.seasons.keys.minOrNull()
                                                        selectedSeasonNum = firstSeason
                                                        onSeriesSelectionChange(show.showTitle, firstSeason)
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
                                                            onClick = {
                                                            selectedSeasonNum = sNum
                                                            onSeriesSelectionChange(activeSeries.showTitle, sNum)
                                                        },
                                                        )
                                                    }
                                                }
                                                CinemaCardsArea(
                                                    videos = activeSeries.seasons[activeSeason].orEmpty(),
                                                    history = continueItems,
                                                    visible = isVisible,
                                                    columns = splitCols,
                                                    onPlay = onPlay,
                                                    onPlayVlc = onPlayVlc,
                                                    thumbProvider = thumbProvider,
                                                    entryRequest = 0,
                                                    firstPlayFocusRequester = firstMediaPlayFocus,
                                                    restoreFocusRequester = restoreMediaFocus,
                                                    mediaAreaFocusRequester = mediaAreaFocus,
                                                    leftDockFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) selectedChatFocus else null,
                                                leftDockFallbackFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) firstVisibleChatFocus else null,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            TvCinemaFilter.MOVIES -> {
                                val yearGroups = remember(filteredVideos) { buildMovieYearGroups(filteredVideos) }
                                val activeYear = yearGroups.firstOrNull { it.yearLabel == selectedYearLabel } ?: yearGroups.firstOrNull()
                                if (isCompact) {
                                    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            items(yearGroups, key = { it.yearLabel }) { yg ->
                                                TvFocusPill(
                                                    label = "${yg.yearLabel} (${yg.videos.size})",
                                                    selected = activeYear?.yearLabel == yg.yearLabel,
                                                    onClick = {
                                                        selectedYearLabel = yg.yearLabel
                                                        onYearSelectionChange(yg.yearLabel)
                                                    },
                                                )
                                            }
                                        }
                                        if (activeYear != null) {
                                            CinemaCardsArea(
                                                videos = activeYear.videos,
                                                history = continueItems,
                                                visible = isVisible,
                                                columns = splitCols,
                                                onPlay = onPlay,
                                                onPlayVlc = onPlayVlc,
                                                thumbProvider = thumbProvider,
                                                entryRequest = 0,
                                                firstPlayFocusRequester = firstMediaPlayFocus,
                                                restoreFocusRequester = restoreMediaFocus,
                                                mediaAreaFocusRequester = mediaAreaFocus,
                                                leftDockFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) selectedChatFocus else null,
                                                leftDockFallbackFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) firstVisibleChatFocus else null,
                                            )
                                        }
                                    }
                                } else {
                                    Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                        LazyColumn(modifier = Modifier.width(sidebarWidth).fillMaxHeight().focusGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            item { Text("Movie Catalog (${yearGroups.size})", color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                                            itemsIndexed(yearGroups, key = { _, it -> it.yearLabel }) { idx, yg ->
                                                TvSurfaceCard(
                                                    modifier = Modifier
                                                        .then(if (idx == 0) Modifier.focusRequester(sidebarFirstFocus) else Modifier)
                                                        .onPreviewKeyEvent { ev ->
                                                            if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionLeft && showChatDock) {
                                                                selectedChatFocus.tryTvFocus() || firstVisibleChatFocus.tryTvFocus()
                                                            } else {
                                                                false
                                                            }
                                                        },
                                                    selected = activeYear?.yearLabel == yg.yearLabel,
                                                    onClick = {
                                                        selectedYearLabel = yg.yearLabel
                                                        onYearSelectionChange(yg.yearLabel)
                                                    },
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
                                                    history = continueItems,
                                                    visible = isVisible,
                                                    columns = splitCols,
                                                    onPlay = onPlay,
                                                    onPlayVlc = onPlayVlc,
                                                    thumbProvider = thumbProvider,
                                                    entryRequest = 0,
                                                    firstPlayFocusRequester = firstMediaPlayFocus,
                                                    restoreFocusRequester = restoreMediaFocus,
                                                    mediaAreaFocusRequester = mediaAreaFocus,
                                                    leftDockFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) selectedChatFocus else null,
                                                leftDockFallbackFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) firstVisibleChatFocus else null,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            TvCinemaFilter.ALL -> CinemaCardsArea(
                                videos = filteredVideos,
                                columns = adaptiveGridCols(mediaWidth, viewMode),
                                grouped = sort == TvCinemaSort.NEWEST,
                                history = continueItems,
                                visible = isVisible,
                                onPlay = onPlay,
                                onPlayVlc = onPlayVlc,
                                thumbProvider = thumbProvider,
                                entryRequest = 0,
                                firstPlayFocusRequester = firstMediaPlayFocus,
                                restoreFocusRequester = restoreMediaFocus,
                                mediaAreaFocusRequester = mediaAreaFocus,
                                leftDockFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) selectedChatFocus else null,
                                                leftDockFallbackFocusRequester = if (showChatDock && (isCompact || filter == TvCinemaFilter.ALL)) firstVisibleChatFocus else null,
                            )
                        }
                    }
                }
                }
                }
            }

            if (isCompact) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(12.dp)) {
                        renderMediaBody(maxWidth)
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showChatDock,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.55f))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    showChatDock = false
                                    onToggleChatDock(false)
                                },
                        ) {
                            renderChatDock(
                                Modifier
                                    .fillMaxSize()
                                    .padding(10.dp)
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {},
                                    ),
                            )
                        }
                    }
                }
            } else {
                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    AnimatedVisibility(visible = showChatDock) {
                        val dockWidth = (this@BoxWithConstraints.maxWidth * 0.21f).coerceIn(250.dp, 300.dp)
                        Row(modifier = Modifier.width(dockWidth).fillMaxHeight()) {
                            renderChatDock(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                            Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(p.borderSubtle))
                        }
                    }

                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .focusGroup()
                            .background(p.bgRoot)
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    ) {
                        renderMediaBody(maxWidth)
                    }
                }
            }
        }
    }
}

// Older Compose builds return Unit. Newer builds can explicitly deny the request.
private fun FocusRequester.tryTvFocus(): Boolean = runCatching {
    val result: Any? = requestFocus()
    result != false
}.getOrDefault(false)

private data class Shelf(val key: String, val title: String, val media: List<TvMediaItem>)
private val TvMediaItem.mediaKey get() = "$chatId:$messageId"

private fun dateShelves(videos: List<TvMediaItem>, now: Calendar): List<Shelf> {
    val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = now.timeZone }
    val pretty = SimpleDateFormat("EEE, MMM d, yyyy", Locale.getDefault()).apply { timeZone = now.timeZone }
    val today = iso.format(now.time)
    val yesterday = iso.format((now.clone() as Calendar).apply { add(Calendar.DATE, -1) }.time)
    return videos.groupBy { iso.format(Date(it.dateEpoch * 1000L)) }.map { (key, entries) ->
        val date = pretty.format(Date(entries.first().dateEpoch * 1000L))
        Shelf(key, when (key) {
            today -> "Today · $date"
            yesterday -> "Yesterday · $date"
            else -> date
        }, entries)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CinemaCardsArea(
    videos: List<TvMediaItem>,
    columns: Int,
    history: List<TvContinueItem>,
    onPlay: (TvMediaItem, Long) -> Unit,
    onPlayVlc: (TvMediaItem, Long) -> Unit,
    thumbProvider: @Composable (Long, Long) -> ImageBitmap?,
    entryRequest: Int,
    firstPlayFocusRequester: FocusRequester,
    restoreFocusRequester: FocusRequester,
    mediaAreaFocusRequester: FocusRequester,
    leftDockFocusRequester: FocusRequester?,
    leftDockFallbackFocusRequester: FocusRequester? = null,
    visible: Boolean,
    grouped: Boolean = false,
) {
    val p = LocalTPotPalette.current
    val source = videos.firstOrNull()?.chatId
    var now by remember { mutableStateOf(Calendar.getInstance()) }
    LaunchedEffect(visible, grouped) {
        while (visible && grouped) {
            val next = Calendar.getInstance()
            if (next.timeZone != now.timeZone || next.get(Calendar.DAY_OF_YEAR) != now.get(Calendar.DAY_OF_YEAR)
                || next.get(Calendar.YEAR) != now.get(Calendar.YEAR)) now = next
            kotlinx.coroutines.delay(60_000L)
        }
    }
    val shelves = remember(videos, grouped, now) {
        if (grouped) dateShelves(videos, now) else listOf(Shelf("flat", "", videos))
    }
    val progress = remember(history) { history.associateBy { it.chatId to it.messageId } }
    val grid = rememberLazyGridState()
    var anchor by remember(source) { mutableStateOf<String?>(null) }
    var detail by remember(source) { mutableStateOf<String?>(null) }
    var wasVisible by remember { mutableStateOf(visible) }
    var wasDetailOpen by remember { mutableStateOf(false) }
    var restoreAfterPlay by remember(source) { mutableStateOf(false) }
    val first = shelves.firstOrNull()?.media?.firstOrNull()?.mediaKey
    LaunchedEffect(source, entryRequest) { if (entryRequest > 0) grid.scrollToItem(0) }
    LaunchedEffect(visible) {
        val returning = visible && !wasVisible
        wasVisible = visible
        if (returning && restoreAfterPlay && anchor != null) {
            restoreAfterPlay = false
            withFrameNanos { }
            if (!restoreFocusRequester.tryTvFocus()) firstPlayFocusRequester.tryTvFocus()
        }
    }
    LaunchedEffect(detail) {
        val closed = wasDetailOpen && detail == null
        wasDetailOpen = detail != null
        if (closed && visible && !restoreAfterPlay && anchor != null) {
            withFrameNanos { }
            if (!restoreFocusRequester.tryTvFocus()) firstPlayFocusRequester.tryTvFocus()
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = grid,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(TvTokens.CardGap),
        verticalArrangement = Arrangement.spacedBy(TvTokens.CardGap),
        modifier = Modifier.fillMaxSize().focusRequester(mediaAreaFocusRequester).focusGroup(),
    ) {
        shelves.forEach { shelf ->
            if (grouped) {
                item(key = "date:" + shelf.key, span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(shelf.title, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("${shelf.media.size}", color = p.textMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        Box(Modifier.weight(1f).height(1.dp).background(p.borderSubtle))
                    }
                }
            }
            itemsIndexed(shelf.media, key = { _, video -> video.mediaKey }) { index, video ->
                val watch = progress[video.chatId to video.messageId]
                val duration = watch?.durationMs?.takeIf { it > 0 } ?: video.durationSecs * 1000L
                val fraction = if (duration > 0) ((watch?.positionMs ?: 0L).toFloat() / duration).coerceIn(0f, 1f) else 0f
                val quality = when {
                    video.height >= 2160 -> "4K"
                    video.height > 0 -> "${video.height}p"
                    else -> null
                }
                val dateLabel = remember(video.dateEpoch) {
                    if (video.dateEpoch > 0L) {
                        SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(video.dateEpoch * 1000L))
                    } else null
                }
                val meta = listOfNotNull(
                    video.episodeInfo?.let { "S%02dE%02d".format(it.season, it.episode) } ?: dateLabel,
                    quality,
                    if (video.sizeBytes > 0) TvFormatters.formatBytes(video.sizeBytes) else null,
                ).joinToString(" · ")
                val cardInteraction = remember { MutableInteractionSource() }
                val cardFocused by cardInteraction.collectIsFocusedAsState()
                val cardPressed by cardInteraction.collectIsPressedAsState()
                val cardScale by animateFloatAsState(
                    targetValue = when {
                        cardPressed -> TvTokens.PressScale
                        cardFocused -> TvTokens.FocusScale
                        else -> 1f
                    },
                    label = "libraryCardScale",
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (first == video.mediaKey) Modifier.focusRequester(firstPlayFocusRequester) else Modifier)
                        .then(if (anchor == video.mediaKey) Modifier.focusRequester(restoreFocusRequester) else Modifier)
                        .zIndex(if (cardFocused) 1f else 0f)
                        .scale(cardScale)
                        .onFocusChanged { if (it.isFocused) anchor = video.mediaKey }
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft &&
                                index % columns == 0 && leftDockFocusRequester != null) {
                                leftDockFocusRequester.tryTvFocus() ||
                                    (leftDockFallbackFocusRequester?.tryTvFocus() == true)
                            } else false
                        }
                        .clip(RoundedCornerShape(10.dp))
                        .combinedClickable(
                            interactionSource = cardInteraction,
                            indication = null,
                            onLongClickLabel = "Quick play",
                            onLongClick = {
                                anchor = video.mediaKey
                                val resumeMs = watch?.let {
                                    if (it.durationMs <= 0 || it.positionMs < it.durationMs) it.positionMs.coerceAtLeast(0L) else 0L
                                } ?: 0L
                                restoreAfterPlay = true
                                onPlay(video, resumeMs)
                            },
                            onClick = {
                                anchor = video.mediaKey
                                detail = video.mediaKey
                            },
                        ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(10.dp))
                            .border(
                                width = if (cardFocused) 2.5.dp else 0.dp,
                                color = if (cardFocused) p.accentBright else Color.Transparent,
                                shape = RoundedCornerShape(10.dp),
                            ),
                    ) {
                        TvThumbBox(
                            if (video.hasThumb) thumbProvider(video.chatId, video.messageId) else null,
                            Modifier.fillMaxSize(),
                        )
                        if (video.durationSecs > 0) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(8.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.Black.copy(alpha = 0.78f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = TvFormatters.formatDurationSecs(video.durationSecs),
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        if (fraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .background(Color.Black.copy(alpha = 0.45f)),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction)
                                        .fillMaxHeight()
                                        .background(p.accent),
                                )
                            }
                        }
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 1.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = video.title,
                                color = p.textPrimary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "···",
                                color = p.textMuted,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        Text(
                            text = meta.ifBlank { "Video" },
                            color = p.textMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
    val video = videos.firstOrNull { it.mediaKey == detail }
    if (video != null && visible) {
        val watch = progress[video.chatId to video.messageId]
        val resume = watch?.let { if (it.durationMs <= 0 || it.positionMs < it.durationMs) it.positionMs.coerceAtLeast(0L) else 0L } ?: 0L
        TvSidePanel(video.title, { detail = null }) { primary ->
                Text(video.filename, color = p.textSecondary, fontSize = 14.sp)
                Text(listOfNotNull(video.height.takeIf { it > 0 }?.let { "${it}p" },
                    video.sizeBytes.takeIf { it > 0 }?.let { TvFormatters.formatBytes(it) },
                    video.durationSecs.takeIf { it > 0 }?.let { TvFormatters.formatDurationSecs(it) }
                ).joinToString(" · "), color = p.accentBright, fontSize = 14.sp)
                TvPrimaryButton(if (resume > 0) "Resume · " + TvFormatters.formatDurationSecs((resume / 1000L).toInt()) else "Play",
                    { detail = null; restoreAfterPlay = true; onPlay(video, resume) }, primary)
                if (resume > 0) TvSecondaryButton("Start over", { detail = null; restoreAfterPlay = true; onPlay(video, 0L) }, Modifier.fillMaxWidth())
                TvSecondaryButton("Open in VLC", { detail = null; restoreAfterPlay = true; onPlayVlc(video, resume) }, Modifier.fillMaxWidth())
                video.episodeInfo?.let { ep ->
                    val next = remember(videos, ep) {
                        videos.filter { candidate -> candidate.episodeInfo?.let {
                            it.showTitle == ep.showTitle && it.season == ep.season && it.episode > ep.episode
                        } == true }.minByOrNull { it.episodeInfo!!.episode }
                    }
                    if (next != null) TvSecondaryButton("Play next · E${next.episodeInfo?.episode}", {
                        detail = null
                        restoreAfterPlay = true
                        onPlay(next, 0L)
                    }, Modifier.fillMaxWidth())
                }
                Text("Hold OK on a card for quick play", color = p.textMuted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun TvGatedSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    textStyle: TextStyle,
    cursorColor: Color,
    modifier: Modifier = Modifier,
    onFocusStateChange: (Boolean) -> Unit = {},
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var isEditing by remember { mutableStateOf(false) }

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        readOnly = !isEditing,
        singleLine = true,
        textStyle = textStyle,
        cursorBrush = SolidColor(cursorColor),
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged {
                onFocusStateChange(it.isFocused)
                if (!it.isFocused) isEditing = false
            }
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (!isEditing) {
                            isEditing = true
                            keyboard?.show()
                            true
                        } else {
                            false
                        }
                    }
                    Key.Back, Key.Escape -> {
                        if (isEditing) {
                            isEditing = false
                            keyboard?.hide()
                            true
                        } else {
                            false
                        }
                    }
                    Key.DirectionDown -> {
                        isEditing = false
                        keyboard?.hide()
                        focusManager.moveFocus(FocusDirection.Down)
                        true
                    }
                    Key.DirectionUp -> {
                        isEditing = false
                        keyboard?.hide()
                        focusManager.moveFocus(FocusDirection.Up)
                        true
                    }
                    Key.DirectionLeft -> {
                        if (!isEditing) {
                            focusManager.moveFocus(FocusDirection.Left)
                            true
                        } else {
                            false
                        }
                    }
                    Key.DirectionRight -> {
                        if (!isEditing) {
                            focusManager.moveFocus(FocusDirection.Right)
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            },
    )
}

private fun Modifier.dpadTextFieldNav(
    focusManager: FocusManager,
    keyboard: SoftwareKeyboardController?,
): Modifier = onPreviewKeyEvent { ev ->
    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
    when (ev.key) {
        Key.DirectionDown -> {
            keyboard?.hide()
            focusManager.moveFocus(FocusDirection.Down)
            true
        }
        Key.DirectionUp -> {
            keyboard?.hide()
            focusManager.moveFocus(FocusDirection.Up)
            true
        }
        Key.Back, Key.Escape -> {
            keyboard?.hide()
            false
        }
        Key.DirectionCenter, Key.Enter -> {
            keyboard?.show()
            false
        }
        else -> false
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
    val yearRegex = Regex("""(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])""")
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

private fun adaptiveGridCols(availableWidth: Dp, mode: TvCinemaViewMode): Int {
    val minWidth = when (mode) {
        TvCinemaViewMode.LARGE -> 280.dp
        TvCinemaViewMode.STANDARD -> 220.dp
        TvCinemaViewMode.COMPACT -> 190.dp
    }
    val gap = TvTokens.CardGap
    return ((availableWidth - 12.dp + gap) / (minWidth + gap)).toInt().coerceIn(1, 6)
}

@Composable
private fun CinemaViewSwitcher(
    viewMode: TvCinemaViewMode,
    onSelect: (TvCinemaViewMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalTPotPalette.current
    Row(
        modifier = modifier
            .focusGroup()
            .clip(RoundedCornerShape(TvTokens.ButtonRadiusSmall))
            .background(p.bgRoot.copy(alpha = 0.92f))
            .border(1.dp, p.borderSubtle, RoundedCornerShape(TvTokens.ButtonRadiusSmall))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        TvCinemaViewMode.entries.forEach { mode ->
            val selected = viewMode == mode
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            val pressed by interaction.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = when {
                    pressed -> TvTokens.PressScale
                    focused -> TvTokens.FocusScale
                    else -> 1f
                },
                label = "viewSwitchScale",
            )
            val tint = when {
                focused -> p.textPrimary
                selected && p.isDark -> Color(0xFF09131A)
                selected -> p.bgSurface
                else -> p.textSecondary
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .zIndex(if (focused) 1f else 0f)
                    .scale(scale)
                    .clip(RoundedCornerShape(TvTokens.ButtonRadiusSmall))
                    .background(
                        when {
                            focused -> p.accent.copy(alpha = 0.24f)
                            selected && p.isDark -> Color(0xFFEDEDED)
                            selected -> p.textPrimary
                            else -> Color.Transparent
                        },
                    )
                    .border(
                        width = if (focused) 2.5.dp else 0.dp,
                        color = if (focused) p.accentBright else Color.Transparent,
                        shape = RoundedCornerShape(TvTokens.ButtonRadiusSmall),
                    )
                    .clickable(interactionSource = interaction, indication = null) { onSelect(mode) },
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
        horizontalArrangement = Arrangement.spacedBy(TvTokens.CardGap),
        verticalArrangement = Arrangement.spacedBy(TvTokens.CardGap),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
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
