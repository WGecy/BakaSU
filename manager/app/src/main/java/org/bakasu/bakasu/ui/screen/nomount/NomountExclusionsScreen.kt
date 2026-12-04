package org.bakasu.bakasu.ui.screen.nomount

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.twotone.Error
import androidx.compose.material.icons.twotone.SearchOff
import androidx.compose.material3.CheckableDropdownMenuItem
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.Collator
import kotlinx.coroutines.launch
import org.bakasu.bakasu.R
import org.bakasu.bakasu.ui.component.ConfirmResult
import org.bakasu.bakasu.ui.component.PackageIcon
import org.bakasu.bakasu.ui.component.material.ExpressiveScaffold
import org.bakasu.bakasu.ui.component.material.FolkIconButton
import org.bakasu.bakasu.ui.component.material.SegmentedColumn
import org.bakasu.bakasu.ui.component.material.SegmentedListItem
import org.bakasu.bakasu.ui.component.material.SegmentedTextField
import org.bakasu.bakasu.ui.component.material.TopBarBackButton
import org.bakasu.bakasu.ui.component.material.expressiveTopAppBarColors
import org.bakasu.bakasu.ui.component.material.rememberListFabExpanded
import org.bakasu.bakasu.ui.component.rememberConfirmDialog
import org.bakasu.bakasu.ui.navigation.LocalNavigator
import org.bakasu.bakasu.ui.theme.CardConfig
import org.bakasu.bakasu.ui.theme.ThemeConfig
import org.bakasu.bakasu.ui.theme.blurEffect
import org.bakasu.bakasu.ui.theme.blurSource
import org.bakasu.bakasu.ui.viewmodel.ExclusionApp
import org.bakasu.bakasu.ui.viewmodel.ExclusionSortType
import org.bakasu.bakasu.ui.viewmodel.NomountViewModel
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

/**
 * Order the exclusion rows for display.
 *
 * Rows that are already selected are ranked first and keep their relative
 * order, so the picker does not reshuffle while the user is working through
 * it: the primary comparator only decides inside each rank.
 */
internal fun sortExclusionApps(
    apps: List<ExclusionApp>,
    sort: ExclusionSortType,
    reversed: Boolean,
    saved: Set<Int>,
): List<ExclusionApp> {
    val collator = Collator.getInstance()
    val primary: Comparator<ExclusionApp> = when (sort) {
        ExclusionSortType.NAME -> compareBy(collator, ExclusionApp::label)
        ExclusionSortType.PACKAGE_NAME -> compareBy(ExclusionApp::packageName)
        ExclusionSortType.INSTALL_TIME -> compareBy { app: ExclusionApp -> app.firstInstallTime }
        ExclusionSortType.UPDATE_TIME -> compareBy { app: ExclusionApp -> app.lastUpdateTime }
    }
    val rest = primary
        .thenBy(ExclusionApp::packageName)
        .thenBy(ExclusionApp::uid)
        .let { if (reversed) it.reversed() else it }
    return apps.sortedWith(
        Comparator { left, right ->
            val rank = (left.uid in saved).compareTo(right.uid in saved)
            if (rank != 0) -rank else rest.compare(left, right)
        },
    )
}

/** Apply the search field and the scope switches to the exclusion rows. */
internal fun filterExclusionApps(
    apps: List<ExclusionApp>,
    query: String,
    showSystemApps: Boolean,
    selectedOnly: Boolean,
    selected: Set<Int>,
): List<ExclusionApp> {
    val term = query.trim()
    return apps.filter { app ->
        val inScope = if (selectedOnly) {
            app.uid in selected
        } else {
            showSystemApps || !app.isSystem
        }
        inScope && (
            term.isEmpty() ||
                app.label.contains(term, ignoreCase = true) ||
                app.packageName.contains(term, ignoreCase = true)
            )
    }
}

/** Invert the selection of the rows the user can currently see. */
internal fun invertVisibleExclusions(selected: Set<Int>, visible: Set<Int>): Set<Int> = (selected - visible) + (visible - selected)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NomountExclusionsScreen() {
    val viewModel = koinViewModel<NomountViewModel>()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.current
    val themeConfig: ThemeConfig = koinInject()
    val cardConfig: CardConfig = koinInject()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val listState = rememberLazyListState()
    val pullToRefreshState = rememberPullToRefreshState()
    val scope = rememberCoroutineScope()
    val fabExpanded by rememberListFabExpanded(listState)
    val confirm = rememberConfirmDialog()
    val profilesTitle = stringResource(R.string.nomount_follow_profiles)
    val profilesSummary = stringResource(R.string.nomount_follow_profiles_summary)

    LaunchedEffect(Unit) { viewModel.loadApps() }

    // Only leave once the write landed: popping on the click would hide a
    // rejected rule set behind a screen that no longer exists.
    LaunchedEffect(state.exclusionsSaved) {
        if (state.exclusionsSaved) {
            viewModel.consumeExclusionsSaved()
            navigator.pop()
        }
    }

    val savedSelection = remember(state.status?.uids) { state.status?.uids.orEmpty().toSet() }
    var selected by remember(state.status?.uids) { mutableStateOf(savedSelection) }
    var query by rememberSaveable { mutableStateOf("") }
    var sortType by rememberSaveable { mutableStateOf(ExclusionSortType.NAME) }
    var reversed by rememberSaveable { mutableStateOf(false) }
    var selectedOnly by rememberSaveable { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var actionsMenuOpen by remember { mutableStateOf(false) }
    var importingProfiles by remember { mutableStateOf(false) }

    val canEdit = state.status != null && !state.readError && !state.isWriting &&
        !importingProfiles
    val showSave = canEdit && selected != savedSelection
    val visibleApps = remember(
        state.apps,
        query,
        state.showSystemApps,
        selectedOnly,
        selected,
        sortType,
        reversed,
        savedSelection,
    ) {
        sortExclusionApps(
            apps = filterExclusionApps(
                apps = state.apps,
                query = query,
                showSystemApps = state.showSystemApps,
                selectedOnly = selectedOnly,
                selected = selected,
            ),
            sort = sortType,
            reversed = reversed,
            saved = savedSelection,
        )
    }
    val visibleUids = remember(visibleApps) { visibleApps.map { it.uid }.toSet() }

    // Keep the first row in view when the filter changes; otherwise the list
    // stays scrolled into a section the query no longer shows.
    LaunchedEffect(query, sortType, reversed, selectedOnly, state.showSystemApps) {
        if (listState.firstVisibleItemIndex != 0) listState.scrollToItem(0)
    }

    // A running write owns the selection: leave before it lands and the
    // kernel is left with a half-applied rule set.
    BackHandler(enabled = state.isWriting || state.exclusionsSaved) {}

    val chromeColor = if (themeConfig.isEnableBlur) {
        Color.Transparent
    } else {
        MaterialTheme.colorScheme.surfaceContainer.copy(cardConfig.cardAlpha)
    }

    ExpressiveScaffold(
        containerColor = Color.Transparent,
        topBar = {
            Column(modifier = Modifier.blurEffect()) {
                LargeFlexibleTopAppBar(
                    title = { Text(stringResource(R.string.nomount_exclusions_title)) },
                    navigationIcon = {
                        TopBarBackButton(
                            onClick = {
                                // Same guard as the system back gesture: a running write owns
                                // the selection until it lands.
                                if (!state.isWriting && !state.exclusionsSaved) navigator.pop()
                            },
                        )
                    },
                    actions = {
                        Box {
                            FolkIconButton(onClick = { sortMenuOpen = true }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Sort,
                                    contentDescription = stringResource(R.string.menu_sort),
                                )
                            }
                            DropdownMenuPopup(
                                expanded = sortMenuOpen,
                                onDismissRequest = { sortMenuOpen = false },
                            ) {
                                DropdownMenuGroup(shapes = MenuDefaults.groupShapes()) {
                                    ExclusionSortType.entries.forEachIndexed { index, item ->
                                        SelectableDropdownMenuItem(
                                            selected = sortType == item,
                                            onClick = {
                                                sortType = item
                                                sortMenuOpen = false
                                            },
                                            text = { Text(stringResource(item.displayNameRes)) },
                                            shapes = MenuDefaults.itemShape(
                                                index = index,
                                                count = ExclusionSortType.entries.size,
                                            ),
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                DropdownMenuGroup(shapes = MenuDefaults.groupShapes()) {
                                    SelectableDropdownMenuItem(
                                        selected = !reversed,
                                        onClick = {
                                            reversed = false
                                            sortMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.sort_asc)) },
                                        shapes = MenuDefaults.itemShape(index = 0, count = 2),
                                    )
                                    SelectableDropdownMenuItem(
                                        selected = reversed,
                                        onClick = {
                                            reversed = true
                                            sortMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.sort_desc)) },
                                        shapes = MenuDefaults.itemShape(index = 1, count = 2),
                                    )
                                }
                            }
                        }
                        Box {
                            FolkIconButton(onClick = { actionsMenuOpen = true }) {
                                Icon(
                                    Icons.Filled.MoreVert,
                                    contentDescription = stringResource(R.string.settings),
                                )
                            }
                            DropdownMenuPopup(
                                expanded = actionsMenuOpen,
                                onDismissRequest = { actionsMenuOpen = false },
                            ) {
                                DropdownMenuGroup(shapes = MenuDefaults.groupShapes()) {
                                    CheckableDropdownMenuItem(
                                        checked = state.showSystemApps,
                                        onCheckedChange = {
                                            viewModel.setShowSystemApps(it)
                                            actionsMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.nomount_show_system_apps)) },
                                        shapes = MenuDefaults.itemShape(index = 0, count = 2),
                                    )
                                    CheckableDropdownMenuItem(
                                        checked = selectedOnly,
                                        onCheckedChange = {
                                            selectedOnly = it
                                            actionsMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.nomount_selected_only)) },
                                        shapes = MenuDefaults.itemShape(index = 1, count = 2),
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                DropdownMenuGroup(shapes = MenuDefaults.groupShapes()) {
                                    SelectableDropdownMenuItem(
                                        selected = false,
                                        enabled = canEdit && visibleUids.isNotEmpty(),
                                        onClick = {
                                            selected = selected + visibleUids
                                            actionsMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.nomount_select_all)) },
                                        shapes = MenuDefaults.itemShape(index = 0, count = 4),
                                    )
                                    SelectableDropdownMenuItem(
                                        selected = false,
                                        enabled = canEdit && visibleUids.isNotEmpty(),
                                        onClick = {
                                            selected = invertVisibleExclusions(selected, visibleUids)
                                            actionsMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.nomount_invert_selection)) },
                                        shapes = MenuDefaults.itemShape(index = 1, count = 4),
                                    )
                                    SelectableDropdownMenuItem(
                                        selected = false,
                                        enabled = canEdit && selected.isNotEmpty(),
                                        onClick = {
                                            selected = selected - visibleUids
                                            actionsMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.nomount_clear_selection)) },
                                        shapes = MenuDefaults.itemShape(index = 2, count = 4),
                                    )
                                    SelectableDropdownMenuItem(
                                        selected = false,
                                        enabled = !state.isWriting,
                                        onClick = {
                                            viewModel.refreshAll()
                                            actionsMenuOpen = false
                                        },
                                        text = { Text(stringResource(R.string.nomount_refresh)) },
                                        shapes = MenuDefaults.itemShape(index = 3, count = 4),
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                DropdownMenuGroup(shapes = MenuDefaults.groupShapes()) {
                                    SelectableDropdownMenuItem(
                                        selected = false,
                                        enabled = canEdit && state.apps.isNotEmpty(),
                                        onClick = {
                                            actionsMenuOpen = false
                                            scope.launch {
                                                val result = confirm.awaitConfirm(
                                                    title = profilesTitle,
                                                    content = profilesSummary,
                                                )
                                                if (result !is ConfirmResult.Confirmed) return@launch
                                                importingProfiles = true
                                                try {
                                                    selected = selected +
                                                        viewModel.profileExcludedUids(state.showSystemApps)
                                                } finally {
                                                    importingProfiles = false
                                                }
                                            }
                                        },
                                        text = { Text(stringResource(R.string.nomount_follow_profiles)) },
                                        shapes = MenuDefaults.itemShape(index = 0, count = 1),
                                    )
                                }
                            }
                        }
                    },
                    colors = expressiveTopAppBarColors(
                        containerColor = chromeColor,
                        scrolledContainerColor = chromeColor,
                    ),
                    scrollBehavior = scrollBehavior,
                )
            }
        },
        floatingActionButton = {
            // Collapse the save button while the user scrolls through the list:
            // it would otherwise cover the rows they are reading.
            if (showSave && fabExpanded) {
                ExtendedFloatingActionButton(
                    modifier = Modifier.padding(WindowInsets.navigationBars.asPaddingValues()),
                    onClick = { viewModel.saveExclusions(selected.sorted()) },
                    icon = { Icon(Icons.Filled.Check, contentDescription = null) },
                    text = { Text(stringResource(R.string.nomount_save)) },
                )
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .blurSource()
                .padding(inner)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
        ) {
            if (state.actionError) {
                Text(
                    text = stringResource(R.string.nomount_action_failed_summary),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            SegmentedColumn(modifier = Modifier.padding(horizontal = 16.dp)) {
                item {
                    SegmentedTextField(
                        label = stringResource(R.string.nomount_search_apps),
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.nomount_selected_count, selected.size),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                FolkIconButton(
                    enabled = canEdit && visibleUids.isNotEmpty(),
                    onClick = { selected = selected + visibleUids },
                ) {
                    Icon(
                        Icons.Filled.SelectAll,
                        contentDescription = stringResource(R.string.nomount_select_all),
                    )
                }
                FolkIconButton(
                    enabled = canEdit && visibleUids.isNotEmpty(),
                    onClick = { selected = invertVisibleExclusions(selected, visibleUids) },
                ) {
                    Icon(
                        Icons.Filled.SwapVert,
                        contentDescription = stringResource(R.string.nomount_invert_selection),
                    )
                }
                FolkIconButton(
                    enabled = canEdit && selected.isNotEmpty(),
                    onClick = { selected = selected - visibleUids },
                ) {
                    Icon(
                        Icons.Filled.Deselect,
                        contentDescription = stringResource(R.string.nomount_clear_selection),
                    )
                }
            }

            PullToRefreshBox(
                state = pullToRefreshState,
                isRefreshing = state.appsLoading && state.apps.isNotEmpty(),
                onRefresh = { viewModel.refreshAll() },
                indicator = {
                    PullToRefreshDefaults.LoadingIndicator(
                        state = pullToRefreshState,
                        isRefreshing = state.appsLoading && state.apps.isNotEmpty(),
                        // The content column already sits below the top bar, so the
                        // indicator needs no extra inset padding.
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when {
                    state.readError -> EmptyMessage(
                        icon = Icons.TwoTone.Error,
                        title = stringResource(R.string.nomount_read_error),
                    )

                    // A refresh keeps the rows on screen; only the first load
                    // has nothing to show yet.
                    state.appsLoading && state.apps.isEmpty() -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) { LoadingIndicator() }

                    visibleApps.isEmpty() -> EmptyMessage(
                        icon = Icons.TwoTone.SearchOff,
                        title = stringResource(
                            when {
                                selectedOnly && selected.isEmpty() -> R.string.nomount_no_selected_apps
                                query.isNotBlank() || selectedOnly -> R.string.nomount_no_matching_apps
                                else -> R.string.nomount_no_apps
                            },
                        ),
                    )

                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 8.dp,
                            bottom = 96.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        itemsIndexed(visibleApps, key = { _, app -> app.uid }) { _, app ->
                            val checked = app.uid in selected
                            SegmentedListItem(
                                checked = checked,
                                onCheckedChange = { nowChecked ->
                                    selected = if (nowChecked) {
                                        selected + app.uid
                                    } else {
                                        selected - app.uid
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = canEdit,
                                leadingContent = {
                                    PackageIcon(
                                        packageName = app.packageName,
                                        contentDescription = app.label,
                                        modifier = Modifier.size(40.dp),
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = app.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        if (app.appCount > 1) {
                                            stringResource(
                                                R.string.nomount_app_uid_grouped,
                                                app.packageName,
                                                app.uid,
                                                app.appCount,
                                            )
                                        } else {
                                            stringResource(
                                                R.string.nomount_app_uid,
                                                app.packageName,
                                                app.uid,
                                            )
                                        },
                                    )
                                },
                                trailingContent = {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyMessage(
    icon: ImageVector,
    title: String,
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
