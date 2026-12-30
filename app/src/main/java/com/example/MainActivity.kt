package com.example

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.MainViewModel
import com.example.ui.components.AutoRefreshOnResume
import com.example.ui.components.HydrogenBrandMark
import com.example.ui.screens.ConvertScreen
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.outlined.Visibility
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.YoHydrogenTheme

object Routes {
    const val VIEWER = "viewer"
    const val TERMINAL = "terminal"
    const val HOME = "home"
    const val CONVERT = "convert"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
}

private data class NavDestinationItem(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val navDestinations = listOf(
    NavDestinationItem(Routes.CONVERT, R.string.nav_home, Icons.Filled.Home, Icons.Outlined.Home, "nav_home"),
    NavDestinationItem(Routes.HISTORY, R.string.nav_history, Icons.Filled.History, Icons.Outlined.History, "nav_history"),
    NavDestinationItem(Routes.VIEWER, R.string.nav_viewer, Icons.Filled.Visibility, Icons.Outlined.Visibility, "nav_viewer"),
    NavDestinationItem(Routes.TERMINAL, R.string.nav_terminal, Icons.Filled.Terminal, Icons.Outlined.Terminal, "nav_terminal"),
    NavDestinationItem(Routes.SETTINGS, R.string.nav_settings, Icons.Filled.Settings, Icons.Outlined.Settings, "nav_settings")
)

/** File sent by "Open with", waiting for the viewer. */
val viewRequest = androidx.compose.runtime.mutableStateOf<Uri?>(null)

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )

        openIncoming(intent)

        setContent {
            YoHydrogenTheme {
                YoHydrogenApp(
                    viewModel = viewModel
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIncoming(intent)
    }

    /** "Open with" and "Share" both show the file in the viewer. */
    @Suppress("DEPRECATION")
    private fun openIncoming(intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        if (intent.getBooleanExtra("opened", false)) return
        // Reopening from Recents replays the old intent. That is not a new "Open with"
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // Calendar dates, contacts and messages are system records, not files
        val type = intent.type.orEmpty()
        val system = setOf("com.android.calendar", "com.android.contacts", "contacts", "sms", "mms", "mms-sms", "call_log")
        if (type.startsWith("time/") || type.startsWith("vnd.android") || intent.data?.authority in system) return
        val uri = intent.data
            ?: intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM).takeIf { action == Intent.ACTION_SEND }
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        if (uri == null) {
            android.widget.Toast.makeText(this, "No file received from that app", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        intent.putExtra("opened", true)
        viewRequest.value = uri
    }
}

@Composable
fun YoHydrogenApp(
    viewModel: MainViewModel
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }

    val convertState by viewModel.convertState.collectAsStateWithLifecycle()
    val options by viewModel.options.collectAsStateWithLifecycle()
    val allHistory by viewModel.allHistory.collectAsStateWithLifecycle()
    val viewerItems by viewModel.viewerItems.collectAsStateWithLifecycle()
    val filteredRecent by viewModel.filteredRecent.collectAsStateWithLifecycle()
    val homeRecent by viewModel.homeRecent.collectAsStateWithLifecycle()
    val historyQuery by viewModel.historyQuery.collectAsStateWithLifecycle()
    val historyFilter by viewModel.historyFilter.collectAsStateWithLifecycle()
    val toastMessage by viewModel.toastMessage.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val refreshTick by viewModel.refreshTick.collectAsStateWithLifecycle()

    AutoRefreshOnResume {
        viewModel.refreshAppData(fromAutoResume = true)
    }

    val locationLabel = remember(options) { viewModel.currentLocationLabel() }

    fun navigateTo(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    val openFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.addUris(uris)
            navigateTo(Routes.CONVERT)
        }
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.addUris(uris, defaultMergeImages = uris.size >= 2)
            navigateTo(Routes.CONVERT)
        }
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.setCustomFolderUri(treeUri)
        }
    }

    LaunchedEffect(viewRequest.value, currentDestination == null) {
        if (viewRequest.value != null && currentDestination != null) navigateTo(Routes.VIEWER)
    }

    LaunchedEffect(toastMessage) {
        val msg = toastMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeToast()
        }
    }

    val supportedMimeFilters = remember {
        arrayOf(
            "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "text/plain",
            "text/csv",
            "text/comma-separated-values",
            "image/*"
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp && maxHeight >= 480.dp
        val showAllLabels = maxWidth >= 400.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp
                    ) {
                        navDestinations.forEach { dest ->
                            val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                            NavigationBarItem(
                                colors = androidx.compose.material3.NavigationBarItemDefaults.colors(
                                    selectedIconColor = androidx.compose.ui.graphics.Color.White,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primary
                                ),
                                selected = selected,
                                alwaysShowLabel = showAllLabels,
                                onClick = { navigateTo(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes), maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        header = {
                            HydrogenBrandMark(
                                size = 28.dp,
                                modifier = Modifier.padding(top = 8.dp, bottom = 12.dp)
                            )
                        },
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        Spacer(modifier = Modifier.weight(0.1f))
                        navDestinations.forEach { dest ->
                            val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes), maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }

                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                NavHost(
                    navController = navController,
                    startDestination = Routes.CONVERT,
                    modifier = Modifier
                        .widthIn(
                            max = if (currentDestination?.route == Routes.VIEWER || currentDestination?.route == Routes.TERMINAL) {
                                Dp.Unspecified
                            } else 720.dp
                        )
                        .fillMaxSize()
                ) {
                    composable(Routes.HOME) {
                        HomeScreen(
                            history = allHistory,
                            onStartConvert = { navigateTo(Routes.CONVERT) },
                            onMergeImages = {
                                pickImagesLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            onViewHistory = { navigateTo(Routes.HISTORY) },
                            onOpenRecord = { rec ->
                                rec.outputUris.firstOrNull()?.let { u ->
                                    viewModel.openFile(Uri.parse(u), rec.primaryMimeType)
                                }
                            },
                            isRefreshing = isRefreshing,
                            onRefresh = { viewModel.refreshAppData() }
                        )
                    }

                    composable(Routes.CONVERT) {
                        ConvertScreen(
                            uiState = convertState,
                            recent = homeRecent,
                            onOpenRecent = { entry ->
                                when (entry) {
                                    is com.example.ui.RecentEntry.Converted -> {
                                        entry.record.outputUris.firstOrNull()?.let { u ->
                                            viewModel.openFile(Uri.parse(u), entry.record.primaryMimeType)
                                        }
                                    }
                                    is com.example.ui.RecentEntry.Viewed -> {
                                        val localUri = viewModel.localUriForViewed(entry.file)
                                        if (localUri != null) {
                                            viewRequest.value = localUri
                                            navigateTo(Routes.VIEWER)
                                        }
                                    }
                                }
                            },
                            outputLocationLabel = locationLabel,
                            onBrowseFiles = { openFilesLauncher.launch(supportedMimeFilters) },
                            onPickImages = {
                                pickImagesLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            onChangeFolder = { pickFolderLauncher.launch(null) },
                            onRemoveFile = viewModel::removeQueuedFile,
                            onClearQueue = viewModel::clearQueue,
                            onSelectTarget = viewModel::selectTarget,
                            onToggleMergeImages = viewModel::setMergeImages,
                            onStartConversion = viewModel::startConversion,
                            onConvertMore = viewModel::resetResultState,
                            onOpenOutput = { ref -> viewModel.openFile(ref.uri, ref.mimeType) },
                            onShareOutput = { ref -> viewModel.shareFile(ref.uri, ref.mimeType, ref.fileName) },
                            isRefreshing = isRefreshing,
                            onRefresh = { viewModel.refreshAppData() }
                        )
                    }

                    composable(Routes.HISTORY) {
                        HistoryScreen(
                            entries = filteredRecent,
                            totalEntryCount = allHistory.size + viewerItems.size,
                            query = historyQuery,
                            filter = historyFilter,
                            onQueryChange = viewModel::setHistoryQuery,
                            onFilterChange = viewModel::setHistoryFilter,
                            onOpenRecord = { rec ->
                                rec.outputUris.firstOrNull()?.let { u ->
                                    viewModel.openFile(Uri.parse(u), rec.primaryMimeType)
                                }
                            },
                            onShareRecord = { rec ->
                                val uriStr = rec.outputUris.firstOrNull() ?: return@HistoryScreen
                                val name = rec.outputNames.firstOrNull() ?: rec.sourceName
                                viewModel.shareFile(Uri.parse(uriStr), rec.primaryMimeType, name)
                            },
                            onDeleteRecord = viewModel::deleteHistoryItem,
                            onOpenViewed = { file ->
                                val localUri = viewModel.localUriForViewed(file)
                                if (localUri != null) {
                                    viewRequest.value = localUri
                                    navigateTo(Routes.VIEWER)
                                }
                            },
                            onShareViewed = viewModel::shareViewedItem,
                            onDeleteViewed = viewModel::deleteViewedItem,
                            onClearAll = viewModel::clearHistory,
                            isRefreshing = isRefreshing,
                            refreshTick = refreshTick,
                            onRefresh = { viewModel.refreshAppData() }
                        )
                    }

                    composable(Routes.VIEWER) {
                        com.example.ui.screens.ViewerScreen(
                            isRefreshing = isRefreshing,
                            refreshTick = refreshTick,
                            onRefresh = { viewModel.refreshAppData() },
                            onSendToConvert = { uri ->
                                viewModel.addUris(listOf(uri))
                                navigateTo(Routes.CONVERT)
                            },
                            onShareUri = { uri, mime, name ->
                                viewModel.shareFile(uri, mime, name)
                            }
                        )
                    }

                    composable(Routes.TERMINAL) {
                        com.example.ui.screens.ToolsScreen(
                            customTreeUri = options.customTreeUri
                        )
                    }

                    composable(Routes.SETTINGS) {
                        SettingsScreen(
                            options = options,
                            outputLocationLabel = locationLabel,
                            onPickFolder = { pickFolderLauncher.launch(null) },
                            onResetFolder = { viewModel.setCustomFolderUri(null) },
                            onSelectPdfScale = viewModel::setPdfRenderScale,
                            onSelectPageSize = viewModel::setPdfPageSize,
                            onChangeImageQuality = viewModel::setImageQuality
                        )
                    }
                }
                }
            }
        }
    }
}
