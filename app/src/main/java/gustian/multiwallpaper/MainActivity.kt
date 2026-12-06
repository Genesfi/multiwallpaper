package gustian.multiwallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.ScaleFactor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.pager.*
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import coil.Coil
import coil.compose.AsyncImage
import gustian.multiwallpaper.data.FolderEntity
import gustian.multiwallpaper.data.PresetEntity
import gustian.multiwallpaper.data.ScheduleEntity
import kotlin.math.roundToInt
import java.util.Locale
import gustian.multiwallpaper.ui.HomeViewModel
import gustian.multiwallpaper.ui.WallpaperImg
import gustian.multiwallpaper.ui.theme.MyApplicationTheme

import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import android.util.Log
import android.provider.Settings
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.draw.drawWithContent
import android.graphics.Shader as AndroidShader
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val imageLoader = ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .crossfade(true)
            .build()
        Coil.setImageLoader(imageLoader)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                PermissionRequestWrapper {
                    MainLayout()
                }
            }
        }
    }
}

@Composable
fun PermissionRequestWrapper(content: @Composable () -> Unit) {
    val context = LocalContext.current
    var hasStoragePermission by remember { 
        mutableStateOf(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true)
    }
    val launcher = rememberLauncherForActivityResult(contract = ActivityResultContracts.StartActivityForResult()) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) hasStoragePermission = Environment.isExternalStorageManager()
    }
    if (!hasStoragePermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                Icon(Icons.Default.Storage, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Permission Required", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text("App needs storage access to scan for wallpapers.", textAlign = TextAlign.Center, fontSize = 14.sp)
                Spacer(modifier = Modifier.height(24.dp))
                Button(onClick = { launcher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }) { Text("Grant Permission") }
            }
        }
    } else content()
}

enum class NavigationTab { FOLDERS, GALLERY, FAVORITES, SETTINGS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchTopBar(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        delay(60)
        focusRequester.requestFocus()
        keyboardController?.show()
    }
    TopAppBar(
        title = {
            TextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text(placeholder, fontSize = 16.sp) },
                singleLine = true,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
            )
        },
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close search")
            }
        },
        actions = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Close, contentDescription = "Clear search")
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainLayout() {
    val viewModel: HomeViewModel = viewModel()
    val activity = LocalContext.current as? ComponentActivity
    DisposableEffect(activity) {
        val lifecycle = activity?.lifecycle
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_START) {
                viewModel.setUiVisible(true)
            } else if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                viewModel.setUiVisible(false)
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    var currentTab by remember { mutableStateOf(NavigationTab.FOLDERS) }
    var showMultiSelectDialog by remember { mutableStateOf(false) }
    val selectedFolderIds by viewModel.selectedFolderIds.collectAsState()
    val selectedGalleryUris by viewModel.selectedGalleryUris.collectAsState()
    val selectedGalleryFolderUris by viewModel.selectedGalleryFolderUris.collectAsState()
    val gallerySearchQuery by viewModel.gallerySearchQuery.collectAsState()
    val gallerySortType by viewModel.gallerySortType.collectAsState()
    val gallerySortOrder by viewModel.gallerySortOrder.collectAsState()
    val galleryMediaFilter by viewModel.galleryMediaFilter.collectAsState()
    val isLoadingPreset by viewModel.isLoadingPreset.collectAsState()
    val latestVersionInfo by viewModel.latestVersionInfo.collectAsState()
    val updateMessage by viewModel.updateMessage.collectAsState()
    val settingsTarget by viewModel.settingsTarget.collectAsState()
    var selectedSettingsCategory by remember { mutableStateOf<SettingsCategory?>(null) }
    var settingsSearchActive by remember { mutableStateOf(false) }
    var settingsSearchQuery by remember { mutableStateOf("") }
    var gallerySearchActive by remember { mutableStateOf(false) }
    var showRotationHistoryDialog by remember { mutableStateOf(false) }
    val pendingGalleryJump by viewModel.pendingGalleryJump.collectAsState()
    val aiPreScanState by viewModel.aiPreScanState.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(pendingGalleryJump) {
        if (pendingGalleryJump != null) {
            showRotationHistoryDialog = false
            gallerySearchActive = false
            currentTab = NavigationTab.GALLERY
        }
    }

    BackHandler(enabled = currentTab == NavigationTab.SETTINGS && (settingsSearchActive || selectedSettingsCategory != null)) {
        if (settingsSearchActive) {
            settingsSearchActive = false
            settingsSearchQuery = ""
        } else {
            selectedSettingsCategory = null
        }
    }

    BackHandler(enabled = currentTab == NavigationTab.GALLERY && gallerySearchActive) {
        gallerySearchActive = false
        viewModel.setGallerySearchQuery("")
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            if (currentTab == NavigationTab.SETTINGS && settingsSearchActive) {
                SearchTopBar(
                    query = settingsSearchQuery,
                    placeholder = "Search settings...",
                    onQueryChange = { settingsSearchQuery = it },
                    onClose = {
                        settingsSearchActive = false
                        settingsSearchQuery = ""
                    }
                )
            } else if (currentTab == NavigationTab.GALLERY && gallerySearchActive) {
                SearchTopBar(
                    query = gallerySearchQuery,
                    placeholder = "Search gallery...",
                    onQueryChange = { viewModel.setGallerySearchQuery(it) },
                    onClose = {
                        gallerySearchActive = false
                        viewModel.setGallerySearchQuery("")
                    }
                )
            } else if (currentTab == NavigationTab.SETTINGS && selectedSettingsCategory != null) {
                val activeCat = selectedSettingsCategory!!
                TopAppBar(
                    title = {
                        Text(
                            activeCat.title,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 20.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { selectedSettingsCategory = null }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Settings")
                        }
                    },
                    actions = {
                        val isHome = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.HOME
                        Surface(
                            onClick = {
                                viewModel.setSettingsTarget(
                                    if (isHome) gustian.multiwallpaper.ui.SettingTarget.LOCK
                                    else gustian.multiwallpaper.ui.SettingTarget.HOME
                                )
                            },
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.padding(end = 12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    if (isHome) Icons.Default.Home else Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (isHome) "HOME" else "LOCK",
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
                )
            } else {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        if (currentTab == NavigationTab.SETTINGS) "Settings" else "Multi Wallpaper",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 20.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    if (currentTab == NavigationTab.FOLDERS && selectedFolderIds.isNotEmpty()) {
                        IconButton(onClick = { viewModel.clearFolderIdSelection() }) { Icon(Icons.Default.Close, null) }
                    } else if (currentTab == NavigationTab.GALLERY && (selectedGalleryUris.isNotEmpty() || selectedGalleryFolderUris.isNotEmpty())) {
                        IconButton(onClick = { viewModel.clearGallerySelection(); viewModel.clearGalleryFolderSelection() }) { Icon(Icons.Default.Close, null) }
                    } else if (currentTab == NavigationTab.GALLERY && gallerySearchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setGallerySearchQuery("") }) { Icon(Icons.Default.Close, null) }
                    } else {
                        IconButton(onClick = { 
                            val service = if (settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK)
                                MultiWallpaperLockService::class.java
                            else 
                                MultiWallpaperHomeService::class.java
                            triggerLiveWallpaperSelection(context, service) 
                        }) { Icon(Icons.Default.Wallpaper, null, tint = MaterialTheme.colorScheme.primary) }
                    }
                },
                actions = {
                    if (currentTab == NavigationTab.FOLDERS && selectedFolderIds.isNotEmpty()) {
                        IconButton(onClick = { viewModel.deleteSelectedFolders() }) { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) }
                    } else if (currentTab == NavigationTab.GALLERY && selectedGalleryUris.isNotEmpty()) {
                        IconButton(onClick = { viewModel.blacklistSelectedImages() }) { Icon(Icons.Default.Block, null, tint = MaterialTheme.colorScheme.error) }
                        IconButton(onClick = { viewModel.addSelectedToFavorites() }) { Icon(Icons.Default.Star, null, tint = Color(0xFFEAB308)) }
                    } else if (currentTab == NavigationTab.GALLERY && selectedGalleryFolderUris.isNotEmpty()) {
                        IconButton(onClick = { viewModel.toggleFavoriteSelectedFolders() }) { Icon(Icons.Default.Star, null, tint = Color(0xFFEAB308)) }
                    } else if (currentTab == NavigationTab.GALLERY) {
                        IconButton(onClick = { gallerySearchActive = true }) {
                            Icon(Icons.Default.Search, null, tint = MaterialTheme.colorScheme.primary)
                        }
                        
                        IconButton(onClick = { 
                            val nextOrder = if (gallerySortOrder == "DESC") "ASC" else "DESC"
                            viewModel.setGallerySortOrder(nextOrder)
                        }) { 
                            Icon(
                                if (gallerySortOrder == "DESC") Icons.Default.VerticalAlignBottom else Icons.Default.VerticalAlignTop, 
                                null, 
                                tint = MaterialTheme.colorScheme.primary
                            ) 
                        }

                        var showSortMenu by remember { mutableStateOf(false) }
                        Box {
                            val isFilterActive = galleryMediaFilter != "ALL"
                            IconButton(onClick = { showSortMenu = true }) { 
                                Icon(
                                    Icons.AutoMirrored.Filled.Sort, 
                                    null, 
                                    tint = if (isFilterActive) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary 
                                ) 
                            }
                            DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                Text(
                                    "MEDIA FILTER",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                )
                                listOf("ALL" to "All Media", "PHOTO" to "Photos Only", "VIDEO" to "Videos Only").forEach { (filter, label) ->
                                    DropdownMenuItem(
                                        text = { 
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(label)
                                                if (galleryMediaFilter == filter) {
                                                    Spacer(Modifier.width(8.dp))
                                                    Icon(Icons.Default.Check, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                                }
                                            }
                                        }, 
                                        onClick = { viewModel.setGalleryMediaFilter(filter); showSortMenu = false }
                                    )
                                }

                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                                Text(
                                    "SORT BY",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                )
                                listOf("NAME" to "Name", "DATE" to "Date Added", "STAR" to "Star First").forEach { (type, label) ->
                                    DropdownMenuItem(
                                        text = { 
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(label)
                                                if (gallerySortType == type) {
                                                    Spacer(Modifier.width(8.dp))
                                                    Icon(Icons.Default.Check, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                                }
                                            }
                                        }, 
                                        onClick = { viewModel.setGallerySortType(type); showSortMenu = false }
                                    )
                                }
                            }
                        }
                    } else if (currentTab == NavigationTab.SETTINGS) {
                        IconButton(onClick = { showRotationHistoryDialog = true }) {
                            Icon(Icons.Default.History, contentDescription = "Rotation History", tint = MaterialTheme.colorScheme.onSurface)
                        }
                        IconButton(onClick = { settingsSearchActive = true }) {
                            Icon(Icons.Default.Search, contentDescription = "Search settings", tint = MaterialTheme.colorScheme.onSurface)
                        }
                        IconButton(onClick = {
                            viewModel.scanFolders()
                            viewModel.triggerReload()
                        }) { Icon(Icons.Default.Refresh, null, tint = MaterialTheme.colorScheme.primary) }
                    } else if (currentTab == NavigationTab.FOLDERS) {
                        IconButton(onClick = { showRotationHistoryDialog = true }) {
                            Icon(Icons.Default.History, contentDescription = "Rotation History", tint = MaterialTheme.colorScheme.onSurface)
                        }
                        IconButton(onClick = {
                            viewModel.scanFolders()
                            viewModel.triggerReload()
                        }) { Icon(Icons.Default.Refresh, null, tint = MaterialTheme.colorScheme.primary) }
                    } else {
                        IconButton(onClick = { 
                            viewModel.scanFolders()
                            viewModel.triggerReload()
                        }) { Icon(Icons.Default.Refresh, null, tint = MaterialTheme.colorScheme.primary) }
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
            }
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                listOf(
                    NavigationTab.FOLDERS to Icons.Default.Folder,
                    NavigationTab.GALLERY to Icons.Default.Image,
                    NavigationTab.FAVORITES to Icons.Default.Star,
                    NavigationTab.SETTINGS to Icons.Default.Settings
                ).forEach { (tab, icon) ->
                    NavigationBarItem(
                        selected = currentTab == tab,
                        onClick = { 
                            currentTab = tab
                            viewModel.clearFolderIdSelection()
                            viewModel.clearGallerySelection()
                        },
                        icon = { Icon(icon, null) },
                        label = { Text(tab.name.lowercase().replaceFirstChar { it.uppercase() }, fontSize = 11.sp) }
                    )
                }
            }
        },
        floatingActionButton = {
            if (currentTab == NavigationTab.FOLDERS) {
                FloatingActionButton(onClick = { viewModel.refreshCurrentPath(); showMultiSelectDialog = true }, containerColor = MaterialTheme.colorScheme.primary) {
                    Icon(Icons.Default.Checklist, "Mark Folders")
                }
            }
        }
    ) { paddingValues ->
        Box(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
            Column(modifier = Modifier.fillMaxSize()) {
                AnimatedVisibility(visible = aiPreScanState.isRunning) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Pre-scanning AI Crop: ${aiPreScanState.processed} / ${aiPreScanState.total}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                TextButton(
                                    onClick = { viewModel.cancelAiPreScan() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp)
                                ) {
                                    Text("Stop", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            val progress = if (aiPreScanState.total > 0) {
                                (aiPreScanState.processed.toFloat() / aiPreScanState.total.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                            )
                        }
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    AnimatedContent(targetState = currentTab, label = "Tab") { tab ->
                        when (tab) {
                            NavigationTab.FOLDERS -> FolderScreen(viewModel)
                            NavigationTab.GALLERY -> GalleryScreen(viewModel)
                            NavigationTab.FAVORITES -> FavoritesScreen(viewModel)
                            NavigationTab.SETTINGS -> SettingsScreen(
                                viewModel = viewModel,
                                selectedCategory = selectedSettingsCategory,
                                onSelectCategory = { selectedSettingsCategory = it },
                                searchQuery = settingsSearchQuery,
                                onOpenRotationHistory = { showRotationHistoryDialog = true }
                            )
                        }
                    }
                }
            }
            if (showMultiSelectDialog) MultiFolderSelectDialog(viewModel, { showMultiSelectDialog = false })
            if (showRotationHistoryDialog) {
                RotationHistoryDialog(
                    viewModel = viewModel,
                    onDismiss = { showRotationHistoryDialog = false }
                )
            }

            if (isLoadingPreset) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.5f))
                        .clickable(enabled = false) { },
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(48.dp),
                                color = MaterialTheme.colorScheme.primary,
                                strokeWidth = 4.dp
                            )
                            Spacer(modifier = Modifier.height(24.dp))
                            Text(
                                text = "Switching Preset...",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Updating wallpaper collection",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // Update Available Dialog
            latestVersionInfo?.let { info ->
                AlertDialog(
                    onDismissRequest = { viewModel.dismissUpdateDialog() },
                    title = { Text("What's New in ${info.tagName}") },
                    text = { 
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Text(info.changelog, style = MaterialTheme.typography.bodyMedium)
                        }
                    },
                    confirmButton = {
                        val currentContext = LocalContext.current
                        Button(onClick = { 
                            currentContext.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                            viewModel.dismissUpdateDialog()
                        }) {
                            Text("Download Update")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismissUpdateDialog() }) {
                            Text("Later")
                        }
                    },
                    shape = RoundedCornerShape(16.dp)
                )
            }

            // Up-to-date or Info Dialog
            updateMessage?.let { msg ->
                AlertDialog(
                    onDismissRequest = { viewModel.dismissUpdateDialog() },
                    title = { Text("Update Check") },
                    text = { Text(msg) },
                    confirmButton = {
                        TextButton(onClick = { viewModel.dismissUpdateDialog() }) {
                            Text("OK")
                        }
                    },
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }
    }
}

@Composable
fun MultiFolderSelectDialog(viewModel: HomeViewModel, onDismiss: () -> Unit) {
    val items by viewModel.currentPathItems.collectAsState()
    val currentPath by viewModel.currentPath.collectAsState()
    val selected by viewModel.selectedFolders.collectAsState()
    val isAllSelected by viewModel.isAllSelected.collectAsState()
    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth().height(600.dp), shape = RoundedCornerShape(24.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { if (!viewModel.navigateBack()) onDismiss() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
                    Text("Select Folders", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { viewModel.toggleSelectAll() }) { Text(if (isAllSelected) "None" else "All") }
                }
                Surface(color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                    val pathText = currentPath?.absolutePath?.replace("/storage/emulated/0", "Internal") ?: "Internal"
                    Text(text = pathText, modifier = Modifier.padding(8.dp), style = MaterialTheme.typography.labelSmall)
                }
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(items) { item ->
                        val isSelected = selected.contains(item.uri)
                        Row(modifier = Modifier.fillMaxWidth().clickable { viewModel.navigateTo(java.io.File(item.uri.path ?: "")) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = isSelected, onCheckedChange = { viewModel.toggleFolderSelection(item.uri) })
                            Box(modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                if (item.previewUri != null) {
                                    AsyncImage(model = item.previewUri, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                } else {
                                    Icon(if (isSelected) Icons.Filled.Folder else Icons.Outlined.Folder, null, modifier = Modifier.align(Alignment.Center))
                                }
                            }
                            Text(item.name, modifier = Modifier.weight(1f).padding(start = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Default.ChevronRight, null)
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(enabled = selected.isNotEmpty(), onClick = { viewModel.confirmMultiSelect(); onDismiss() }) { Text("Add (${selected.size})") }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FolderScreen(viewModel: HomeViewModel) {
    val settingsTarget by viewModel.settingsTarget.collectAsState()
    val folders by viewModel.folders.collectAsState(initial = emptyList())
    val isScanning by viewModel.isScanning.collectAsState()
    val selectedIds by viewModel.selectedFolderIds.collectAsState()
    val folderStatsMap by viewModel.folderStatsMap.collectAsState()
    val presets by viewModel.presets.collectAsState(initial = emptyList())
    val activePresetName by viewModel.activePresetName.collectAsState()
    val selectedPresetIds by viewModel.selectedPresetIds.collectAsState()

    Column(modifier = Modifier.fillMaxSize()) {
        // Target Switcher at Top
        TargetSwitcher(
            selectedTarget = settingsTarget,
            onTargetSelected = { viewModel.setSettingsTarget(it) }
        )
        
        FolderScreen(
            folders = folders,
            isScanning = isScanning,
            selectedIds = selectedIds,
            folderStatsMap = folderStatsMap,
            scannedImagesProvider = { viewModel.scannedImages.value },
            presets = presets,
            activePresetName = activePresetName,
            onDeleteFolder = { viewModel.deleteFolder(it) },
            onScan = { viewModel.scanFolders() },
            onClearAllFolders = { viewModel.clearAllFolders() },
            onToggleFolderIdSelection = { viewModel.toggleFolderIdSelection(it) },
            onUpdateActivePreset = { viewModel.updateActivePreset() },
            onSavePreset = { viewModel.saveCurrentAsPreset(it) },
            onLoadPreset = { viewModel.loadPreset(it) },
            onDeletePreset = { viewModel.deletePreset(it) },
            selectedPresetIds = selectedPresetIds,
            onTogglePresetSelection = { viewModel.togglePresetSelection(it) },
            onDeleteSelectedPresets = { viewModel.deleteSelectedPresets() },
            onClearPresetSelection = { viewModel.clearPresetSelection() },
            onPreScanAi = { viewModel.startAiPreScan() },
            onAddClick = null
        )
    }
}

@Composable
fun TargetSwitcher(
    selectedTarget: gustian.multiwallpaper.ui.SettingTarget,
    onTargetSelected: (gustian.multiwallpaper.ui.SettingTarget) -> Unit
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
    ) {
        Row(modifier = Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DoubleTapTargetButton(
                label = "Home Sources",
                icon = Icons.Default.Home,
                isSelected = selectedTarget == gustian.multiwallpaper.ui.SettingTarget.HOME,
                onSingleTap = { onTargetSelected(gustian.multiwallpaper.ui.SettingTarget.HOME) },
                onDoubleTap = { 
                    onTargetSelected(gustian.multiwallpaper.ui.SettingTarget.HOME)
                    triggerLiveWallpaperSelection(context, MultiWallpaperHomeService::class.java)
                },
                modifier = Modifier.weight(1f)
            )
            DoubleTapTargetButton(
                label = "Lock Sources",
                icon = Icons.Default.Lock,
                isSelected = selectedTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK,
                onSingleTap = { onTargetSelected(gustian.multiwallpaper.ui.SettingTarget.LOCK) },
                onDoubleTap = { 
                    onTargetSelected(gustian.multiwallpaper.ui.SettingTarget.LOCK)
                    triggerLiveWallpaperSelection(context, MultiWallpaperLockService::class.java)
                },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
fun DoubleTapTargetButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isSelected: Boolean,
    onSingleTap: () -> Unit,
    onDoubleTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    var lastClickTime by remember { mutableLongStateOf(0L) }

    Surface(
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current
            ) {
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastClickTime < 400L) {
                    // DOUBLE TAP DETECTED
                    onDoubleTap()
                    lastClickTime = 0L // Reset to prevent triple-tap firing twice
                } else {
                    // SINGLE TAP - Run INSTANTLY
                    onSingleTap()
                    lastClickTime = currentTime
                }
            },
        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

fun formatMediaSummary(photoCount: Int, videoCount: Int): String {
    return when {
        photoCount > 0 && videoCount > 0 -> {
            val photoStr = "$photoCount " + if (photoCount == 1) "image" else "images"
            val videoStr = "$videoCount " + if (videoCount == 1) "video" else "videos"
            "$photoStr • $videoStr"
        }
        videoCount > 0 -> {
            "$videoCount " + if (videoCount == 1) "video" else "videos"
        }
        photoCount > 0 -> {
            "$photoCount " + if (photoCount == 1) "image" else "images"
        }
        else -> "0 images"
    }
}

@Composable
fun rememberThumbRequest(uriString: String, sizePx: Int = 280): coil.request.ImageRequest {
    val context = LocalContext.current
    return remember(uriString, sizePx) {
        coil.request.ImageRequest.Builder(context)
            .data(Uri.parse(uriString))
            .size(sizePx)
            .allowRgb565(true)
            .crossfade(false)
            .build()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FolderScreen(
    folders: List<FolderEntity>,
    isScanning: Boolean = false,
    onDeleteFolder: (FolderEntity) -> Unit = {},
    onScan: () -> Unit = {},
    onAddClick: (() -> Unit)? = null,
    selectedIds: Set<Int> = emptySet(),
    folderStatsMap: Map<String, gustian.multiwallpaper.ui.FolderStats> = emptyMap(),
    scannedImagesProvider: () -> List<WallpaperImg> = { emptyList() },
    presets: List<PresetEntity> = emptyList(),
    activePresetName: String? = null,
    onClearAllFolders: () -> Unit = {},
    onToggleFolderIdSelection: (Int) -> Unit = {},
    onUpdateActivePreset: () -> Unit = {},
    onSavePreset: (String) -> Unit = {},
    onLoadPreset: (PresetEntity) -> Unit = {},
    onDeletePreset: (PresetEntity) -> Unit = {},
    selectedPresetIds: Set<Int> = emptySet(),
    onTogglePresetSelection: (Int) -> Unit = {},
    onDeleteSelectedPresets: () -> Unit = {},
    onClearPresetSelection: () -> Unit = {},
    onPreScanAi: () -> Unit = {}
) {
    var showPresetDialog by remember { mutableStateOf(false) }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var presetName by remember { mutableStateOf("") }
    
    val grouped = remember(folders) { 
        folders.groupBy { 
            val uri = Uri.parse(it.uriString)
            if (uri.scheme == "file") java.io.File(uri.path ?: "").parentFile?.name ?: "Root" else "SAF Root" 
        } 
    }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        // Redesigned Header: Two Rows
        Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "SOURCES (${folders.size})",
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (activePresetName != null) {
                        IconButton(onClick = onUpdateActivePreset, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.CloudSync, contentDescription = "Update Preset", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        }
                    }
                    IconButton(onClick = { showSavePresetDialog = true }, enabled = folders.isNotEmpty(), modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Save, contentDescription = "Save Preset", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = { showPresetDialog = true }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.CollectionsBookmark, contentDescription = "Presets", modifier = Modifier.size(20.dp))
                    }
                    
                    var showMoreMenu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { showMoreMenu = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.MoreVert, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        }
                        DropdownMenu(expanded = showMoreMenu, onDismissRequest = { showMoreMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Re-Scan All") },
                                onClick = { onScan(); showMoreMenu = false },
                                leadingIcon = { Icon(Icons.Default.Refresh, null, modifier = Modifier.size(18.dp)) }
                            )
                            DropdownMenuItem(
                                text = { Text("Pre-scan AI Crop") },
                                onClick = { onPreScanAi(); showMoreMenu = false },
                                leadingIcon = { Icon(Icons.Default.CenterFocusStrong, null, modifier = Modifier.size(18.dp)) }
                            )
                            DropdownMenuItem(
                                text = { Text("Clear All Folders") },
                                onClick = { onClearAllFolders(); showMoreMenu = false },
                                leadingIcon = { Icon(Icons.Default.DeleteSweep, null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error) }
                            )
                        }
                    }
                    
                    onAddClick?.let {
                        IconButton(onClick = it, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.Add, contentDescription = "Add Folder", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(4.dp)
                ) {
                    val totalStats = folderStatsMap["__TOTAL__"]
                    val totalPhotos = totalStats?.photoCount ?: 0
                    val totalVideos = totalStats?.videoCount ?: 0
                    val totalSummary = remember(totalPhotos, totalVideos) {
                        if (totalPhotos > 0 && totalVideos > 0) {
                            "Total: $totalPhotos Images • $totalVideos Videos"
                        } else if (totalVideos > 0) {
                            "Total: $totalVideos Videos"
                        } else {
                            "Total: $totalPhotos Images"
                        }
                    }
                    Text(
                        totalSummary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                
                if (activePresetName != null) {
                    Text(
                        "Preset: $activePresetName",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                } else if (presets.isNotEmpty()) {
                    Text(
                        "${presets.size} Presets available",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { showPresetDialog = true }
                    )
                }
            }
        }
        
        if (showSavePresetDialog) {
            AlertDialog(
                onDismissRequest = { showSavePresetDialog = false },
                title = { Text("Save Preset") },
                text = {
                    Column {
                        OutlinedTextField(
                            value = presetName,
                            onValueChange = { presetName = it },
                            label = { Text("Preset Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        val totalStats = folderStatsMap["__TOTAL__"]
                        val savePhotos = totalStats?.photoCount ?: 0
                        val saveVideos = totalStats?.videoCount ?: 0
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Includes: ${formatMediaSummary(savePhotos, saveVideos)} (${folders.size} folders)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        if (presetName.isNotBlank()) {
                            onSavePreset(presetName)
                            presetName = ""
                            showSavePresetDialog = false
                        }
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { showSavePresetDialog = false }) { Text("Cancel") }
                }
            )
        }

        if (showPresetDialog) {
            val presetScannedSnapshot = remember { scannedImagesProvider() }
            PresetManagerDialog(
                presets = presets,
                scannedImages = presetScannedSnapshot,
                selectedIds = selectedPresetIds,
                onToggleSelection = onTogglePresetSelection,
                onDeleteSelected = onDeleteSelectedPresets,
                onLoadPreset = onLoadPreset,
                onDeletePreset = onDeletePreset,
                onClearAllFolders = onClearAllFolders,
                onDismiss = { 
                    onClearPresetSelection()
                    showPresetDialog = false 
                }
            )
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            grouped.forEach { (parent, parentFolders) ->
                val isExp = expanded[parent] ?: true
                item {
                    Card(onClick = { expanded[parent] = !isExp }, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
                        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Source, null, tint = MaterialTheme.colorScheme.primary)
                            Text(parent, modifier = Modifier.weight(1f).padding(horizontal = 12.dp), fontWeight = FontWeight.Bold)
                            Icon(if (isExp) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                        }
                    }
                }
                if (isExp) {
                    items(parentFolders, key = { it.id }) { f ->
                        val sel = selectedIds.contains(f.id)
                        val stats = folderStatsMap[f.uriString]
                        val folderPhotos = stats?.photoCount ?: 0
                        val folderVideos = stats?.videoCount ?: 0
                        val folderPreview = stats?.previewUri
                        
                        Card(modifier = Modifier.padding(start = 16.dp).combinedClickable(onClick = { if (selectedIds.isNotEmpty()) onToggleFolderIdSelection(f.id) }, onLongClick = { onToggleFolderIdSelection(f.id) }), colors = CardDefaults.cardColors(containerColor = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)) {
                            Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (selectedIds.isNotEmpty()) Checkbox(sel, { onToggleFolderIdSelection(f.id) }) 
                                else {
                                    Box(modifier = Modifier.size(36.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                        if (folderPreview != null) {
                                            AsyncImage(model = rememberThumbRequest(folderPreview, 128), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                        } else {
                                            Icon(Icons.Default.Folder, null, modifier = Modifier.align(Alignment.Center), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (folderVideos > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(2.dp)
                                                    .size(14.dp)
                                                    .background(Color.Black.copy(alpha = 0.7f), CircleShape),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    Icons.Default.PlayArrow,
                                                    contentDescription = "Video",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(9.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(f.displayName, style = MaterialTheme.typography.bodyMedium)
                                    Text(formatMediaSummary(folderPhotos, folderVideos), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                                if (selectedIds.isEmpty()) IconButton(onClick = { onDeleteFolder(f) }) { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PresetManagerDialog(viewModel: HomeViewModel, onDismiss: () -> Unit) {
    val presets by viewModel.presets.collectAsState(initial = emptyList())
    val scannedImages by viewModel.scannedImages.collectAsState()
    val selectedIds by viewModel.selectedPresetIds.collectAsState()
    
    PresetManagerDialog(
        presets = presets,
        scannedImages = scannedImages,
        selectedIds = selectedIds,
        onToggleSelection = { viewModel.togglePresetSelection(it) },
        onDeleteSelected = { viewModel.deleteSelectedPresets() },
        onLoadPreset = { viewModel.loadPreset(it) },
        onDeletePreset = { viewModel.deletePreset(it) },
        onClearAllFolders = { viewModel.clearAllFolders() },
        onDismiss = {
            viewModel.clearPresetSelection()
            onDismiss()
        }
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PresetManagerDialog(
    presets: List<PresetEntity>,
    scannedImages: List<WallpaperImg>,
    selectedIds: Set<Int>,
    onToggleSelection: (Int) -> Unit,
    onDeleteSelected: () -> Unit,
    onLoadPreset: (PresetEntity) -> Unit,
    onDeletePreset: (PresetEntity) -> Unit,
    onClearAllFolders: () -> Unit,
    onDismiss: () -> Unit
) {
    var presetToDelete by remember { mutableStateOf<PresetEntity?>(null) }
    var showBulkDeleteConfirm by remember { mutableStateOf(false) }

    if (showBulkDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBulkDeleteConfirm = false },
            title = { Text("Delete Selected Presets?") },
            text = { Text("Are you sure you want to delete ${selectedIds.size} selected presets? This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = { 
                        onDeleteSelected()
                        showBulkDeleteConfirm = false 
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showBulkDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }
    
    if (presetToDelete != null) {
        AlertDialog(
            onDismissRequest = { presetToDelete = null },
            title = { Text("Delete Preset?") },
            text = { Text("Are you sure you want to delete '${presetToDelete?.name}'? This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = { 
                        onDeletePreset(presetToDelete!!)
                        presetToDelete = null 
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { presetToDelete = null }) { Text("Cancel") }
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectedIds.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onDeleteSelected() }) { // Shortcut delete or just use long text?
                             Icon(Icons.Default.Delete, "Bulk Delete", tint = MaterialTheme.colorScheme.error)
                        }
                        Text("${selectedIds.size} Selected", style = MaterialTheme.typography.titleMedium)
                    }
                    TextButton(onClick = { showBulkDeleteConfirm = true }) {
                         Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    Text("Presets")
                    TextButton(onClick = { 
                        onClearAllFolders()
                        onDismiss()
                    }) {
                        Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("New Preset")
                    }
                }
            }
        },
        text = {
            if (presets.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) {
                    Text("No presets saved yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(presets, key = { it.id ?: 0 }) { preset ->
                        val isSelected = selectedIds.contains(preset.id)
                        val matchingImgs = remember(preset.folderUris, scannedImages) {
                            scannedImages.filter { img -> preset.folderUris.any { fUri -> img.uriString.startsWith(fUri) } }
                        }
                        val presetPhotos = remember(preset, matchingImgs) {
                            if (preset.imageCount > 0 || preset.videoCount > 0) preset.imageCount
                            else matchingImgs.count { !it.isVideo }
                        }
                        val presetVideos = remember(preset, matchingImgs) {
                            if (preset.imageCount > 0 || preset.videoCount > 0) preset.videoCount
                            else matchingImgs.count { it.isVideo }
                        }
                        val hasVideo = presetVideos > 0 || isVideoUri(preset.thumbnailUri) || preset.favoriteData.contains("\"isVideo\":true") || preset.favoriteData.contains("\"isVideo\": true")

                        Card(
                            modifier = Modifier.fillMaxWidth().combinedClickable(
                                onClick = {
                                    if (selectedIds.isNotEmpty()) {
                                        onToggleSelection(preset.id!!)
                                    } else {
                                        onLoadPreset(preset)
                                        onDismiss()
                                    }
                                },
                                onLongClick = {
                                    onToggleSelection(preset.id!!)
                                }
                            ),
                            colors = if (isSelected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors()
                        ) {
                            Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                    if (preset.thumbnailUri != null) {
                                        AsyncImage(
                                            model = Uri.parse(preset.thumbnailUri),
                                            contentDescription = null,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop
                                        )
                                    } else {
                                        Icon(Icons.Default.Collections, null, modifier = Modifier.align(Alignment.Center), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (hasVideo) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomStart)
                                                .padding(3.dp)
                                                .size(16.dp)
                                                .background(Color.Black.copy(alpha = 0.7f), CircleShape),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Default.PlayArrow,
                                                contentDescription = "Video",
                                                tint = Color.White,
                                                modifier = Modifier.size(10.dp)
                                            )
                                        }
                                    }
                                    if (isSelected) {
                                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))) {
                                            Icon(Icons.Default.Check, null, modifier = Modifier.align(Alignment.Center), tint = MaterialTheme.colorScheme.onPrimary)
                                        }
                                    }
                                }
                                Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(preset.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false))
                                        if (hasVideo) {
                                            Spacer(Modifier.width(6.dp))
                                            Surface(
                                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                                shape = RoundedCornerShape(4.dp)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Icon(
                                                        Icons.Default.PlayArrow,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                                        modifier = Modifier.size(10.dp)
                                                    )
                                                    Spacer(Modifier.width(2.dp))
                                                    Text(
                                                        if (presetVideos > 0) "$presetVideos Videos" else "Video",
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = MaterialTheme.colorScheme.onTertiaryContainer
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    val mediaSummary = if (presetPhotos > 0 || presetVideos > 0) {
                                        formatMediaSummary(presetPhotos, presetVideos)
                                    } else if (hasVideo) {
                                        "Contains videos"
                                    } else null

                                    val subtitle = if (mediaSummary != null) {
                                        "${preset.folderUris.size} folders • $mediaSummary"
                                    } else {
                                        "${preset.folderUris.size} folders"
                                    }
                                    Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (selectedIds.isEmpty()) {
                                    IconButton(onClick = { presetToDelete = preset }) {
                                        Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}


@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(viewModel: HomeViewModel) {
    val settingsTarget by viewModel.settingsTarget.collectAsState()
    val allGrouped by viewModel.groupedGalleryImages.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val isGalleryLoading by viewModel.isGalleryLoading.collectAsState()
    val selectedUris by viewModel.selectedGalleryUris.collectAsState()
    val selectedFolderUris by viewModel.selectedGalleryFolderUris.collectAsState()
    val searchQuery by viewModel.gallerySearchQuery.collectAsState()
    val webtoonViewMode by viewModel.webtoonViewMode.collectAsState()
    val pendingGalleryJump by viewModel.pendingGalleryJump.collectAsState()
    val focalPointsMap by viewModel.focalPointsMap.collectAsState()
    val manualFocalUris = remember(focalPointsMap) { focalPointsMap.filterValues { it.isManual }.keys }
    val context = LocalContext.current

    var viewerOpenIndex by remember { mutableStateOf<Int?>(null) }
    var highlightedUri by remember { mutableStateOf<String?>(null) }
    var pendingScrollTarget by remember { mutableStateOf<Triple<Int, String, String>?>(null) }
    
    var currentPage by remember { mutableIntStateOf(1) }
    val itemsPerPage = 20
    var showJumpDialog by remember { mutableStateOf(false) }

    val totalPages = remember(allGrouped) { (allGrouped.size + itemsPerPage - 1) / itemsPerPage.coerceAtLeast(1) }
    val pagerState = rememberPagerState(pageCount = { totalPages.coerceAtLeast(1) })

    // Sync currentPage with pagerState
    LaunchedEffect(pagerState.currentPage) {
        currentPage = pagerState.currentPage + 1
    }

    // Sync pagerState with currentPage (Jump to Page)
    LaunchedEffect(currentPage) {
        val targetPage = (currentPage - 1).coerceIn(0, totalPages.coerceAtLeast(1) - 1)
        if (pagerState.currentPage != targetPage) {
            pagerState.animateScrollToPage(targetPage)
        }
    }

    // Reset currentPage when allGrouped size changes significantly or target changes
    LaunchedEffect(allGrouped.size, settingsTarget) {
        if (currentPage > totalPages && totalPages > 0) {
            currentPage = totalPages
        }
    }

    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val expandedCount = expanded.values.count { it }

    LaunchedEffect(pendingGalleryJump, allGrouped, isGalleryLoading, isScanning) {
        val targetImg = pendingGalleryJump ?: return@LaunchedEffect
        val groupIndex = allGrouped.indexOfFirst { (folderUri, imgs) ->
            imgs.any { it.uriString == targetImg.uriString } || folderUri == targetImg.folderUriString
        }
        if (groupIndex != -1) {
            val targetPage = groupIndex / itemsPerPage
            val matchedFolderUri = allGrouped[groupIndex].first
            expanded[matchedFolderUri] = true
            highlightedUri = targetImg.uriString
            pendingScrollTarget = Triple(targetPage, matchedFolderUri, targetImg.uriString)
            currentPage = targetPage + 1
            if (pagerState.currentPage != targetPage) {
                pagerState.scrollToPage(targetPage)
            }
            viewModel.clearPendingGalleryJump()
        } else if (!isGalleryLoading && !isScanning) {
            kotlinx.coroutines.delay(350)
            if (pendingGalleryJump == targetImg) {
                viewModel.clearPendingGalleryJump()
                Toast.makeText(context, "Folder not found in current Gallery target", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(highlightedUri) {
        if (highlightedUri != null) {
            kotlinx.coroutines.delay(2800)
            highlightedUri = null
        }
    }
    
    Column(modifier = Modifier.fillMaxSize()) {
        TargetSwitcher(
            selectedTarget = settingsTarget,
            onTargetSelected = { viewModel.setSettingsTarget(it) }
        )

        if (isScanning || isGalleryLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        PullToRefreshBox(
            isRefreshing = isScanning,
            onRefresh = { viewModel.scanFolders() },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (allGrouped.isEmpty() && (isGalleryLoading || isScanning)) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = if (isScanning) "Scanning library..." else "Loading gallery...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (allGrouped.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (searchQuery.isNotBlank()) "No matches for \"$searchQuery\"" else "No media found • Pull down to rescan",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                beyondViewportPageCount = 0,
                userScrollEnabled = true,
                key = { page -> "page_$page" } // Help Pager keep track
            ) { page ->
                val pageIndex = page + 1
                // Use key(allGrouped) to force re-calculation if allGrouped changes (sorting/filtering)
                val pagedGroups = remember(allGrouped, pageIndex) {
                    allGrouped
                        .drop((pageIndex - 1) * itemsPerPage)
                        .take(itemsPerPage)
                }
                val listState = rememberLazyListState()

                LaunchedEffect(pendingScrollTarget, pagedGroups, expanded[pendingScrollTarget?.second]) {
                    val scrollTarget = pendingScrollTarget
                    if (scrollTarget != null && scrollTarget.first == page) {
                        val (_, matchedFolderUri, targetUri) = scrollTarget
                        if (expanded[matchedFolderUri] == true) {
                            var itemIdx = 0
                            var foundItemIdx = -1
                            for ((fUri, fImgs) in pagedGroups) {
                                if (fUri == matchedFolderUri) {
                                    val imgPos = fImgs.indexOfFirst { it.uriString == targetUri }
                                    foundItemIdx = if (imgPos != -1) itemIdx + 1 + (imgPos / 3) else itemIdx
                                    break
                                }
                                itemIdx += if (expanded[fUri] == true) 1 + ((fImgs.size + 2) / 3) else 1
                            }
                            if (foundItemIdx != -1) {
                                listState.animateScrollToItem(foundItemIdx)
                                pendingScrollTarget = null
                            }
                        }
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 12.dp,
                        bottom = if (expandedCount > 0) 76.dp else 16.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    pagedGroups.forEach { (uri, imgs) ->
                        val isExp = expanded[uri] ?: false
                        val anyFav = imgs.any { it.isFavorite }
                        val isSelected = selectedFolderUris.contains(uri)

                        val headerContent: @Composable () -> Unit = {
                            val name = remember(uri) {
                                val u = try { Uri.parse(uri) } catch (e: Exception) { null }
                                if (u?.scheme == "file") java.io.File(u.path ?: "").name
                                else Uri.decode(uri).split("/").lastOrNull() ?: "Folder"
                            }
                            Card(
                                modifier = Modifier.combinedClickable(
                                    onClick = {
                                        if (selectedFolderUris.isNotEmpty()) viewModel.toggleGalleryFolderSelection(uri)
                                        else expanded[uri] = !(expanded[uri] ?: false)
                                    },
                                    onLongClick = { viewModel.toggleGalleryFolderSelection(uri) }
                                ),
                                border = BorderStroke(1.dp, if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                                colors = CardDefaults.cardColors(containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                            ) {
                                Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (selectedFolderUris.isNotEmpty()) Checkbox(isSelected, { viewModel.toggleGalleryFolderSelection(uri) })
                                    val photoCount = remember(imgs) { imgs.count { !it.isVideo } }
                                    val videoCount = remember(imgs) { imgs.count { it.isVideo } }

                                    Box(modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                        val firstImg = imgs.firstOrNull()
                                        if (firstImg != null) {
                                            AsyncImage(model = rememberThumbRequest(firstImg.uriString, 128), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                        } else {
                                            Icon(if (isExp) Icons.Default.FolderOpen else Icons.Default.Folder, null, modifier = Modifier.align(Alignment.Center), tint = MaterialTheme.colorScheme.primary)
                                        }
                                        if (videoCount > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(2.dp)
                                                    .size(15.dp)
                                                    .background(Color.Black.copy(alpha = 0.7f), CircleShape),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    Icons.Default.PlayArrow,
                                                    contentDescription = "Video",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(10.dp)
                                                )
                                            }
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                        Text(name, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(formatMediaSummary(photoCount, videoCount), style = MaterialTheme.typography.labelSmall)
                                    }
                                    IconButton(onClick = { viewModel.toggleFavoriteFolder(uri) }) { Icon(if (anyFav) Icons.Default.Star else Icons.Default.StarOutline, null, tint = if (anyFav) Color(0xFFEAB308) else MaterialTheme.colorScheme.onSurfaceVariant) }
                                    Icon(if (isExp) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                                }
                            }
                        }

                        if (isExp) {
                            stickyHeader(key = uri) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.background)
                                        .padding(bottom = 2.dp)
                                ) {
                                    headerContent()
                                }
                            }
                        } else {
                            item(key = uri) {
                                headerContent()
                            }
                        }
                    if (isExp) {
                        val chunks = imgs.chunked(3)
                        items(chunks.size, key = { i -> "$uri-row-$i" }) { i ->
                            Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                chunks[i].forEach { img ->
                                    val sel = selectedUris.contains(img.uriString)
                                    val isHighlighted = highlightedUri == img.uriString
                                    Box(modifier = Modifier.weight(1f).aspectRatio(0.85f).clip(RoundedCornerShape(12.dp)).then(
                                        if (isHighlighted) Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                                        else Modifier
                                    ).background(if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant).combinedClickable(
                                        onClick = { 
                                            if (selectedUris.isNotEmpty()) viewModel.toggleGalleryUriSelection(img.uriString) 
                                            else {
                                                var offset = 0
                                                var foundIdx = -1
                                                for ((fUri, fImgs) in allGrouped) {
                                                    if (fUri == uri) {
                                                        val local = fImgs.indexOfFirst { it.uriString == img.uriString }
                                                        if (local != -1) {
                                                            foundIdx = offset + local
                                                            break
                                                        }
                                                    }
                                                    offset += fImgs.size
                                                }
                                                if (foundIdx != -1) viewerOpenIndex = foundIdx
                                            }
                                        }, 
                                        onLongClick = { viewModel.toggleGalleryUriSelection(img.uriString) }
                                    )) {
                                        AsyncImage(model = rememberThumbRequest(img.uriString, 280), contentDescription = null, modifier = Modifier.fillMaxSize().alpha(if (sel) 0.6f else 1f), contentScale = ContentScale.Crop)
                                        if (img.isVideo) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(4.dp)
                                                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(10.dp))
                                                    Spacer(Modifier.width(2.dp))
                                                    Text("VIDEO", color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                        if (img.isFavorite) Icon(Icons.Default.Star, null, tint = Color.Yellow, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(16.dp))
                                        val focalEntry = focalPointsMap[img.uriString]
                                        val hasFocal = focalEntry != null || (img.focalX != null && img.focalY != null)
                                        if (!img.isVideo && hasFocal) {
                                            val isManual = focalEntry?.isManual == true
                                            Surface(
                                                color = if (isManual) Color(0xFFD97706).copy(alpha = 0.92f)
                                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                                shape = RoundedCornerShape(4.dp),
                                                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                                            ) {
                                                Text(
                                                    text = if (isManual) "PIN" else "AI",
                                                    color = Color.White,
                                                    fontSize = 8.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                        if (sel) Icon(Icons.Default.CheckCircle, null, tint = Color.White, modifier = Modifier.align(Alignment.Center).size(32.dp))
                                    }
                                }
                                repeat(3 - chunks[i].size) { Spacer(modifier = Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
            }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = expandedCount > 0,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                Surface(
                    onClick = { expanded.clear() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shadowElevation = 6.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Default.UnfoldLess, contentDescription = "Collapse all folders", modifier = Modifier.size(18.dp))
                        Text(
                            text = if (expandedCount > 1) "Collapse All ($expandedCount)" else "Collapse",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (totalPages > 1) {
            Surface(
                tonalElevation = 2.dp,
                shadowElevation = 8.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        enabled = currentPage > 1,
                        onClick = { currentPage-- }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBackIos, null)
                    }

                    TextButton(onClick = { showJumpDialog = true }) {
                        Text(
                            "Page $currentPage of $totalPages",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    IconButton(
                        enabled = currentPage < totalPages,
                        onClick = { currentPage++ }
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowForwardIos, null)
                    }
                }
            }
        }
    }
    
    if (viewerOpenIndex != null && allGrouped.isNotEmpty()) {
        val allFlattenedImgs = remember(allGrouped) { allGrouped.flatMap { it.second } }
        if (allFlattenedImgs.isNotEmpty()) {
            ImageDetailDialog(
                images = allFlattenedImgs,
                initialIndex = viewerOpenIndex!!.coerceIn(0, allFlattenedImgs.size - 1),
                onDismiss = { viewerOpenIndex = null },
                onToggleFavorite = { viewModel.toggleFavorite(it) },
                onBlacklist = { img ->
                    viewModel.blacklistCurrentUri(img.uriString, img.folderUriString, img.displayName)
                },
                isWebtoonMode = webtoonViewMode,
                onToggleWebtoonMode = { viewModel.setWebtoonViewMode(!webtoonViewMode) },
                onDetectSmartCrop = { targetImg, force -> viewModel.detectSmartCropForImage(targetImg.uriString, force) },
                onUpdateManualFocal = { targetImg, x, y -> viewModel.updateManualFocalPoint(targetImg.uriString, x, y) },
                manualFocalUris = manualFocalUris,
                isLockTarget = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK
            )
        }
    }

    if (showJumpDialog) {
        JumpToPageDialog(
            currentPage = currentPage,
            totalPages = totalPages,
            onDismiss = { showJumpDialog = false },
            onJump = { page ->
                currentPage = page
                showJumpDialog = false
            }
        )
    }
}

@Composable
fun JumpToPageDialog(
    currentPage: Int,
    totalPages: Int,
    onDismiss: () -> Unit,
    onJump: (Int) -> Unit
) {
    var text by remember { mutableStateOf(currentPage.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Jump to Page") },
        text = {
            Column {
                Text("Enter page number (1-$totalPages):", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.all { char -> char.isDigit() }) text = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val page = text.toIntOrNull()
                    if (page != null && page in 1..totalPages) {
                        onJump(page)
                    }
                }
            ) {
                Text("Go")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun FavoritesScreen(viewModel: HomeViewModel) {
    val settingsTarget by viewModel.settingsTarget.collectAsState()
    val favorites by viewModel.favorites.collectAsState(initial = emptyList())
    val blacklisted by viewModel.blacklisted.collectAsState(initial = emptyList())
    val webtoonViewMode by viewModel.webtoonViewMode.collectAsState()
    val focalPointsMap by viewModel.focalPointsMap.collectAsState()
    val manualFocalUris = remember(focalPointsMap) { focalPointsMap.filterValues { it.isManual }.keys }
    var selectedFavIndex by remember { mutableIntStateOf(-1) }
    var selectedBlIndex by remember { mutableIntStateOf(-1) }
    
    // Sub-tab state
    var selectedSubTab by remember { mutableIntStateOf(0) } // 0 for Favorites, 1 for Blacklist

    Column(modifier = Modifier.fillMaxSize()) {
        TargetSwitcher(
            selectedTarget = settingsTarget,
            onTargetSelected = { viewModel.setSettingsTarget(it) }
        )

        // --- SUB-TABS NAVIGATION ---
        TabRow(
            selectedTabIndex = selectedSubTab,
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.primary,
            indicator = { tabPositions ->
                TabRowDefaults.SecondaryIndicator(
                    Modifier.tabIndicatorOffset(tabPositions[selectedSubTab]),
                    color = MaterialTheme.colorScheme.primary
                )
            },
            divider = {}
        ) {
            Tab(
                selected = selectedSubTab == 0,
                onClick = { selectedSubTab = 0 },
                text = { 
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Star, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Favorites (${favorites.size})", fontSize = 13.sp, fontWeight = FontWeight.Bold) 
                    }
                }
            )
            Tab(
                selected = selectedSubTab == 1,
                onClick = { selectedSubTab = 1 },
                text = { 
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Block, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Blacklist (${blacklisted.size})", fontSize = 13.sp, fontWeight = FontWeight.Bold) 
                    }
                }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Box(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            if (selectedSubTab == 0) {
                // --- FAVORITES TAB ---
                if (favorites.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { 
                        Text("No Favorites yet", color = MaterialTheme.colorScheme.onSurfaceVariant) 
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(100.dp),
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 32.dp)
                    ) {
                        itemsIndexed(favorites) { index, f ->
                            Box(modifier = Modifier.aspectRatio(0.85f).clip(RoundedCornerShape(16.dp)).clickable { selectedFavIndex = index }) {
                                AsyncImage(model = rememberThumbRequest(f.uriString, 280), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                if (f.isVideo) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(4.dp)
                                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                            .padding(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(10.dp))
                                            Spacer(Modifier.width(2.dp))
                                            Text("VIDEO", color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                                IconButton(
                                    onClick = { viewModel.toggleFavorite(WallpaperImg(f.uriString, f.folderUriString, f.displayName, true, focalX = f.focalX, focalY = f.focalY, isVideo = f.isVideo)) },
                                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f), RoundedCornerShape(8.dp)).size(32.dp)
                                ) { 
                                    Icon(Icons.Default.Star, null, tint = Color(0xFFEAB308), modifier = Modifier.size(18.dp)) 
                                }
                                if (!f.isVideo && f.focalX != null && f.focalY != null) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                        shape = RoundedCornerShape(4.dp),
                                        modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                                    ) {
                                        Text(
                                            "AI",
                                            color = Color.White,
                                            fontSize = 8.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // --- BLACKLIST TAB ---
                if (blacklisted.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { 
                        Text("No blacklisted images", color = MaterialTheme.colorScheme.onSurfaceVariant) 
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(100.dp),
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 32.dp)
                    ) {
                        itemsIndexed(blacklisted) { index, bl ->
                            Box(modifier = Modifier.aspectRatio(0.85f).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.errorContainer).clickable { selectedBlIndex = index }) {
                                AsyncImage(model = rememberThumbRequest(bl.uriString, 280), contentDescription = null, modifier = Modifier.fillMaxSize().alpha(0.6f), contentScale = ContentScale.Crop)
                                IconButton(
                                    onClick = { viewModel.restoreBlacklistedImage(bl) },
                                    modifier = Modifier.align(Alignment.Center).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), CircleShape).size(32.dp)
                                ) {
                                    Icon(Icons.Default.RestoreFromTrash, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    
    // --- DIALOGS ---
    if (selectedFavIndex != -1 && favorites.isNotEmpty()) {
        val favImgs = favorites.map { WallpaperImg(it.uriString, it.folderUriString, it.displayName, true, focalX = it.focalX, focalY = it.focalY, isVideo = it.isVideo) }
        ImageDetailDialog(
            images = favImgs,
            initialIndex = selectedFavIndex.coerceIn(0, favImgs.size - 1),
            onDismiss = { selectedFavIndex = -1 },
            onToggleFavorite = { viewModel.toggleFavorite(it) },
            onBlacklist = { img ->
                viewModel.blacklistCurrentUri(img.uriString, img.folderUriString, img.displayName)
            },
            isWebtoonMode = webtoonViewMode,
            onToggleWebtoonMode = { viewModel.setWebtoonViewMode(!webtoonViewMode) },
            onDetectSmartCrop = { targetImg, force -> viewModel.detectSmartCropForImage(targetImg.uriString, force) },
            onUpdateManualFocal = { targetImg, x, y -> viewModel.updateManualFocalPoint(targetImg.uriString, x, y) },
            onOpenInGallery = { viewModel.requestOpenInGallery(it) },
            manualFocalUris = manualFocalUris,
            isLockTarget = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK
        )
    }

    if (selectedBlIndex != -1 && blacklisted.isNotEmpty()) {
        val blImgs = blacklisted.map { WallpaperImg(it.uriString, it.folderUriString, it.displayName, false) }
        ImageDetailDialog(
            images = blImgs,
            initialIndex = selectedBlIndex.coerceIn(0, blImgs.size - 1),
            onDismiss = { selectedBlIndex = -1 },
            onToggleFavorite = { viewModel.toggleFavorite(it) },
            onBlacklist = null,
            isWebtoonMode = webtoonViewMode,
            onToggleWebtoonMode = { viewModel.setWebtoonViewMode(!webtoonViewMode) },
            onDetectSmartCrop = { targetImg, force -> viewModel.detectSmartCropForImage(targetImg.uriString, force) },
            onUpdateManualFocal = { targetImg, x, y -> viewModel.updateManualFocalPoint(targetImg.uriString, x, y) },
            isLockTarget = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK
        )
    }
}

private enum class SettingsCategory(
    val title: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val keywords: String
) {
    GENERAL(
        "General & Gestures",
        Icons.Default.Tune,
        "enable multiwallpaper service favorites only smart adjacency double tap shake sensitivity blacklist gesture"
    ),
    MEDIA_ROTATION(
        "Media, Pages & Rotation",
        Icons.Default.Slideshow,
        "display mode photo video sound audio page count panoramic wide max pages smart panorama fit interval timing transition slide fade tumble zoom cut speed rotation order history limit cooldown view history"
    ),
    AI_MOTION(
        "AI Smart Crop & Motion",
        Icons.Default.AutoFixHigh,
        "ai smart crop face advanced zoom slack sensitivity manual focal fallback parallax motion strength performance quality low normal high light mode power saver ram battery material you colors"
    ),
    VISUAL_FILTERS(
        "Visual Effects & Filters",
        Icons.Default.BlurOn,
        "subject focus vignette edge dim dimming intensity blur radius sharpness width spotlight color filter grayscale b&w duotone tritone 2-tone 3-tone palette randomize"
    ),
    AUTOMATION(
        "Automation & Schedules",
        Icons.Default.Schedule,
        "automation schedules time preset"
    ),
    BACKUP_PRESETS(
        "Data, Backup & Presets",
        Icons.Default.Storage,
        "backup all restore all export presets import presets data management storage json home lock"
    ),
    ABOUT(
        "About & Updates",
        Icons.Default.Info,
        "about multi wallpaper version check update release history developer github"
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SettingsScreen(
    viewModel: HomeViewModel,
    selectedCategory: SettingsCategory?,
    onSelectCategory: (SettingsCategory?) -> Unit,
    searchQuery: String,
    onOpenRotationHistory: () -> Unit
) {
    val settingsTarget by viewModel.settingsTarget.collectAsState()
    val totalSeconds by viewModel.intervalSeconds.collectAsState()
    val serviceEnabled by viewModel.serviceEnabled.collectAsState()
    val mediaMode by viewModel.mediaMode.collectAsState()
    val videoSoundEnabled by viewModel.videoSoundEnabled.collectAsState()
    val transition by viewModel.transitionType.collectAsState()
    val useFav by viewModel.useFavoritesOnly.collectAsState()
    val doubleTap by viewModel.doubleTapEnabled.collectAsState()
    val fadeSpeed by viewModel.fadeSpeed.collectAsState()
    val parallaxEnabled by viewModel.parallaxEnabled.collectAsState()
    val parallaxStrength by viewModel.parallaxStrength.collectAsState()
    val shakeEnabled by viewModel.shakeEnabled.collectAsState()
    val shakeSensitivity by viewModel.shakeSensitivity.collectAsState()
    val smartCropEnabled by viewModel.smartCropEnabled.collectAsState()
    val lightModeEnabled by viewModel.lightModeEnabled.collectAsState()
    val materialYouColorsEnabled by viewModel.materialYouColorsEnabled.collectAsState()
    val wallpaperQuality by viewModel.wallpaperQuality.collectAsState()
    val aiAdvancedEnabled by viewModel.aiAdvancedEnabled.collectAsState()
    val aiZoomSlack by viewModel.aiZoomSlack.collectAsState()
    val aiSensitivityX by viewModel.aiSensitivityX.collectAsState()
    val aiSensitivityY by viewModel.aiSensitivityY.collectAsState()
    val manualFocalX by viewModel.manualFocalX.collectAsState()
    val manualFocalY by viewModel.manualFocalY.collectAsState()
    val manualPageCount by viewModel.manualPageCount.collectAsState()
    val panoramicScrollEnabled by viewModel.panoramicScrollEnabled.collectAsState()
    val maxPanoramicSpan by viewModel.maxPanoramicSpan.collectAsState()
    val smartPanoramaEnabled by viewModel.smartPanoramaEnabled.collectAsState()
    val smartAdjacencyEnabled by viewModel.smartAdjacencyEnabled.collectAsState()
    val blurRadius by viewModel.blurRadius.collectAsState()
    val dimIntensity by viewModel.dimIntensity.collectAsState()
    val blurEnabled by viewModel.blurEnabled.collectAsState()
    val dimEnabled by viewModel.dimEnabled.collectAsState()
    val subjectFocusEnabled by viewModel.subjectFocusEnabled.collectAsState()
    val subjectFocusSmoothing by viewModel.subjectFocusSmoothing.collectAsState()
    val vignetteModeEnabled by viewModel.vignetteModeEnabled.collectAsState()
    val vignetteSharpness by viewModel.vignetteSharpness.collectAsState()
    val vignetteWidth by viewModel.vignetteWidth.collectAsState()
    val filterType by viewModel.filterType.collectAsState()
    val filterColor1 by viewModel.filterColor1.collectAsState()
    val filterColor2 by viewModel.filterColor2.collectAsState()
    val filterColor3 by viewModel.filterColor3.collectAsState()
    val customPalettes by viewModel.customPalettes.collectAsState()
    val latestVersionInfo by viewModel.latestVersionInfo.collectAsState()
    val isCheckingUpdate by viewModel.isCheckingUpdate.collectAsState()
    val updateMessage by viewModel.updateMessage.collectAsState()
    val historyLimit by viewModel.historyLimit.collectAsState()
    val historyCount by viewModel.historyCount.collectAsState()
    val sortOrder by viewModel.rotationSortOrder.collectAsState()
    val schedules by viewModel.schedules.collectAsState(initial = emptyList())
    val presets by viewModel.presets.collectAsState(initial = emptyList())
    val webtoonViewMode by viewModel.webtoonViewMode.collectAsState()
    
    var unit by remember(totalSeconds) { 
        mutableStateOf(if (totalSeconds < 60) "Sec" else if (totalSeconds < 3600) "Min" else "Hour") 
    }
    val displayValue = remember(totalSeconds, unit) {
        val v = when(unit) {
            "Sec" -> totalSeconds
            "Min" -> totalSeconds / 60
            "Hour" -> totalSeconds / 3600
            else -> totalSeconds
        }
        v.roundToInt()
    }
    
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    
    // --- REAL-TIME PREVIEW STATE ---
    var isDraggingSlider by remember { mutableStateOf(false) }
    val favorites by viewModel.favorites.collectAsState(initial = emptyList())
    val scannedImages by viewModel.scannedImages.collectAsState()
    val previewUri = remember(favorites, scannedImages) {
        favorites.firstOrNull()?.uriString ?: scannedImages.firstOrNull()?.uriString
    }

    val isPreviewActive = isDraggingSlider

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            val trimmedQuery = searchQuery.trim().lowercase()
            val showHub = selectedCategory == null && trimmedQuery.isEmpty()

            // Compact Target Screen bar only on Hub
            if (showHub) {
                Column(modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("TARGET SCREEN", fontWeight = FontWeight.Bold, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                        var showConfirmCopyDialog by remember { mutableStateOf(false) }
                        val otherTargetName = if (settingsTarget == gustian.multiwallpaper.ui.SettingTarget.HOME) "Lock" else "Home"
                        val currentTargetName = if (settingsTarget == gustian.multiwallpaper.ui.SettingTarget.HOME) "Home" else "Lock"

                        TextButton(
                            onClick = { showConfirmCopyDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Copy from $otherTargetName", fontSize = 11.sp)
                        }

                        if (showConfirmCopyDialog) {
                            AlertDialog(
                                onDismissRequest = { showConfirmCopyDialog = false },
                                icon = { Icon(Icons.Default.ContentCopy, null, tint = MaterialTheme.colorScheme.primary) },
                                title = { Text("Copy Settings from $otherTargetName?") },
                                text = {
                                    Text("This will overwrite your current $currentTargetName settings (intervals, effects, filters, etc.) with settings from $otherTargetName.")
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            showConfirmCopyDialog = false
                                            viewModel.copySettingsFromOther()
                                        }
                                    ) {
                                        Text("Copy")
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showConfirmCopyDialog = false }) {
                                        Text("Cancel")
                                    }
                                },
                                shape = RoundedCornerShape(16.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DoubleTapTargetButton(
                            label = "Home",
                            icon = Icons.Default.Home,
                            isSelected = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.HOME,
                            onSingleTap = { viewModel.setSettingsTarget(gustian.multiwallpaper.ui.SettingTarget.HOME) },
                            onDoubleTap = {
                                viewModel.setSettingsTarget(gustian.multiwallpaper.ui.SettingTarget.HOME)
                                triggerLiveWallpaperSelection(context, MultiWallpaperHomeService::class.java)
                            },
                            modifier = Modifier.weight(1f)
                        )
                        DoubleTapTargetButton(
                            label = "Lock",
                            icon = Icons.Default.Lock,
                            isSelected = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK,
                            onSingleTap = { viewModel.setSettingsTarget(gustian.multiwallpaper.ui.SettingTarget.LOCK) },
                            onDoubleTap = {
                                viewModel.setSettingsTarget(gustian.multiwallpaper.ui.SettingTarget.LOCK)
                                triggerLiveWallpaperSelection(context, MultiWallpaperLockService::class.java)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            }

            fun matchesCategory(cat: SettingsCategory): Boolean {
                if (selectedCategory != null) return selectedCategory == cat
                if (trimmedQuery.isEmpty()) return false
                return cat.title.lowercase().contains(trimmedQuery) ||
                    cat.keywords.lowercase().contains(trimmedQuery)
            }

            // --- SCROLLABLE CONTENT ---
            Column(
                modifier = Modifier
                    .weight(1f)
                    .let { if (showHub) it else it.padding(horizontal = 20.dp) }
                    .verticalScroll(scrollState)
            ) {
                if (showHub) {
                    val categorySummaries = mapOf(
                        SettingsCategory.GENERAL to "${if (serviceEnabled) "Active" else "Hibernated"}, double tap ${if (doubleTap) "on" else "off"}, shake ${if (shakeEnabled) "on" else "off"}",
                        SettingsCategory.MEDIA_ROTATION to "${if (mediaMode == "VIDEO_ONLY") "Video" else "Photo"}, $displayValue $unit, ${transition.lowercase()}",
                        SettingsCategory.AI_MOTION to "Face AI ${if (smartCropEnabled) "on" else "off"}, parallax ${if (parallaxEnabled) "on" else "off"}, ${wallpaperQuality.lowercase()}",
                        SettingsCategory.VISUAL_FILTERS to "Blur ${if (blurEnabled) "${blurRadius.toInt()}px" else "off"}, dim ${if (dimEnabled) "${(dimIntensity * 100).toInt()}%" else "off"}, ${filterType.lowercase()}",
                        SettingsCategory.AUTOMATION to if (schedules.isEmpty()) "Time-based schedules & automation" else "${schedules.count { it.isEnabled }}/${schedules.size} active schedule(s)",
                        SettingsCategory.BACKUP_PRESETS to "Full backup & restore, ${presets.size} preset(s)",
                        SettingsCategory.ABOUT to "Multi Wallpaper v${BuildConfig.VERSION_NAME}"
                    )

                    Spacer(modifier = Modifier.height(6.dp))
                    SettingsCategory.entries.forEach { cat ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectCategory(cat) }
                                .padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                cat.icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(Modifier.width(24.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    cat.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Normal,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    categorySummaries[cat] ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenRotationHistory() }
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(24.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Rotation & Release History",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Normal,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "$historyCount image(s) in cooldown • View or release",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )
                    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                        Button(
                            onClick = { triggerLiveWallpaperSelection(context, MultiWallpaperHomeService::class.java) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(14.dp)
                        ) {
                            Icon(Icons.Default.Wallpaper, null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Set Home Wallpaper")
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { triggerLiveWallpaperSelection(context, MultiWallpaperLockService::class.java) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(14.dp)
                        ) {
                            Icon(Icons.Default.Lock, null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Set Lock Wallpaper")
                        }
                    }
                    Spacer(modifier = Modifier.height(32.dp))
                } else {
                    Spacer(modifier = Modifier.height(16.dp))
                    if (trimmedQuery.isNotEmpty() && SettingsCategory.entries.none { matchesCategory(it) }) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(Icons.Default.SearchOff, null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(12.dp))
                            Text("No settings match \"$searchQuery\"", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    if (matchesCategory(SettingsCategory.GENERAL)) {
                        Text("GENERAL SETTINGS", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.height(12.dp))

                // --- Interaction Group ---
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        SettingRow(
                            title = "Enable MultiWallpaper",
                            subtitle = if (serviceEnabled) "Wallpaper service is active" else "Wallpaper is hibernated (RAM free)",
                            checked = serviceEnabled,
                            onCheckedChange = { viewModel.setServiceEnabled(it) }
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(title = "Use Favorites Only", checked = useFav, onCheckedChange = { viewModel.setUseFavoritesOnly(it) })
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(
                            title = "Smart Adjacency locking",
                            subtitle = if (sortOrder == "FOLDER") "Disabled in 'By Folder' order" else "Prevent same folder on adjacent pages",
                            checked = smartAdjacencyEnabled && sortOrder != "FOLDER",
                            onCheckedChange = { if (sortOrder != "FOLDER") viewModel.setSmartAdjacencyEnabled(it) }
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(title = "Double Tap to Change", checked = doubleTap, onCheckedChange = { viewModel.setDoubleTapEnabled(it) })
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(title = "Shake to Change", checked = shakeEnabled, onCheckedChange = { viewModel.setShakeEnabled(it) })
                        
                        if (shakeEnabled) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Shake Sensitivity", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Slider(
                                value = shakeSensitivity,
                                onValueChange = { viewModel.setShakeSensitivity(it) },
                                valueRange = 0.0f..1.0f,
                                steps = 9
                            )
                            Text("${(shakeSensitivity * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
                Text("GESTURE GUIDE", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(10.dp))

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.2f))
                ) {
                    Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.DeleteSweep, null, tint = MaterialTheme.colorScheme.tertiary)
                        Spacer(modifier = Modifier.width(16.dp))
                        Column {
                            Text("Instant Blacklist", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                            val hintText = if (settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK) "Lock Screen" else "Home Screen"
                            Text("Tap with 2 fingers on $hintText to remove current wallpaper from rotation.", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                } // End GENERAL

                if (matchesCategory(SettingsCategory.MEDIA_ROTATION)) {
                Text("WALLPAPER MEDIA TYPE", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("Display Mode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            when (mediaMode) {
                                "VIDEO_ONLY" -> "Only display video live wallpapers"
                                else -> "Only display photo wallpapers"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "PHOTO_ONLY" to "Photo",
                                "VIDEO_ONLY" to "Video"
                            ).forEach { (mode, label) ->
                                val isSelected = (mediaMode == mode || (mode == "PHOTO_ONLY" && mediaMode == "BOTH"))
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { viewModel.setMediaMode(mode) },
                                    label = { Text(label, fontSize = 12.sp) },
                                    leadingIcon = if (isSelected) {
                                        { Icon(Icons.Default.Check, null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        if (mediaMode != "PHOTO_ONLY") {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            SettingRow(
                                title = "Video Audio",
                                subtitle = if (videoSoundEnabled) "Video wallpaper audio enabled" else "Video wallpaper is muted (silent)",
                                checked = videoSoundEnabled,
                                onCheckedChange = { viewModel.setVideoSoundEnabled(it) }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Text("PAGE CONFIGURATION", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(16.dp))

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        val isAuto = manualPageCount == 0
                        SettingRow(
                            title = "Auto-detect Page Count",
                            subtitle = if (isAuto) "System will try to detect pages automatically" else "Using manual count: $manualPageCount pages",
                            checked = isAuto,
                            onCheckedChange = { if (it) viewModel.setManualPageCount(0) else viewModel.setManualPageCount(20) }
                        )
                        
                        if (!isAuto) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Manual Page Count", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Slider(
                                value = manualPageCount.toFloat(),
                                onValueChange = { viewModel.setManualPageCount(it.roundToInt()) },
                                valueRange = 1f..50f,
                                steps = 49
                            )
                            Text("$manualPageCount Pages", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                            
                            if (settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK && manualPageCount > 1) {
                                Text(
                                    "Note: Lock screens usually only have 1 page.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        
                        SettingRow(
                            title = "Panoramic Wide Images",
                            subtitle = "Stretch wide photos across multiple pages",
                            checked = panoramicScrollEnabled,
                            onCheckedChange = { viewModel.setPanoramicScrollEnabled(it) }
                        )
                        
                        if (panoramicScrollEnabled) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Max Pages per Photo", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Slider(
                                value = maxPanoramicSpan.toFloat(),
                                onValueChange = { viewModel.setMaxPanoramicSpan(it.roundToInt()) },
                                valueRange = 2f..10f,
                                steps = 8
                            )
                            Text("$maxPanoramicSpan Pages max", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                            
                            Spacer(modifier = Modifier.height(8.dp))
                            SettingRow(
                                title = "Smart Panorama Page Fit",
                                subtitle = "Auto-adjust total pages (expand/trim) so wide panoramas fit full without cropping",
                                checked = smartPanoramaEnabled,
                                onCheckedChange = { viewModel.setSmartPanoramaEnabled(it) }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Text("TIMING & ROTATION", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Rotation Interval", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            OutlinedTextField(
                                value = displayValue.toString(),
                                onValueChange = {
                                    val v = it.toIntOrNull() ?: 0
                                    val newSec = when (unit) {
                                        "Sec" -> v.toFloat()
                                        "Min" -> (v * 60).toFloat()
                                        "Hour" -> (v * 3600).toFloat()
                                        else -> v.toFloat()
                                    }
                                    viewModel.setIntervalSeconds(newSec)
                                },
                                modifier = Modifier.width(90.dp),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            var expanded by remember { mutableStateOf(false) }
                            Box {
                                Button(onClick = { expanded = true }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                                    Text(unit, fontSize = 12.sp)
                                }
                                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                    listOf("Sec", "Min", "Hour").forEach { u ->
                                        DropdownMenuItem(text = { Text(u) }, onClick = { unit = u; expanded = false })
                                    }
                                }
                            }
                        }

                        Slider(
                            value = displayValue.toFloat().coerceIn(1f, 60f),
                            onValueChange = {
                                val rounded = it.roundToInt()
                                val newSec = when (unit) {
                                    "Sec" -> rounded.toFloat()
                                    "Min" -> (rounded * 60).toFloat()
                                    "Hour" -> (rounded * 3600).toFloat()
                                    else -> rounded.toFloat()
                                }
                                viewModel.setIntervalSeconds(newSec)
                            },
                            valueRange = 1f..60f,
                            steps = 59
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Text("Transition Effect", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("slide" to "Slide", "fade" to "Fade", "tumble" to "Tumble", "zoom" to "Zoom", "cut" to "Cut").forEach { (type, label) ->
                                val selected = transition == type
                                FilterChip(
                                    selected = selected,
                                    onClick = { viewModel.setTransitionType(type) },
                                    label = { Text(label, fontSize = 11.sp) },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    border = null
                                )
                            }
                        }

                        if (transition != "cut") {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text("Transition Speed", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Slider(
                                value = fadeSpeed.toFloat(),
                                onValueChange = { viewModel.setFadeSpeed(it.roundToInt()) },
                                valueRange = 5f..50f,
                                steps = 9
                            )
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Text("Rotation Order", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("RANDOM" to "Random", "FOLDER" to "By Folder").forEach { (type, label) ->
                                val selected = sortOrder == type
                                FilterChip(
                                    selected = selected,
                                    onClick = { viewModel.setRotationSortOrder(type) },
                                    label = { Text(label, fontSize = 12.sp) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    border = null
                                )
                            }
                        }
                        if (sortOrder == "FOLDER") {
                            Text("Smart Adjacency is limited in Folder Order", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        val autoLimitEnabled by viewModel.autoLimitEnabled.collectAsState()

                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Rotation History Limit", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                TextButton(onClick = { onOpenRotationHistory() }, contentPadding = PaddingValues(0.dp)) {
                                    Text("View History ($historyCount)", fontSize = 12.sp)
                                }
                            }

                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                                Column(horizontalAlignment = Alignment.End) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Auto", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Spacer(Modifier.width(4.dp))
                                        Switch(
                                            checked = autoLimitEnabled,
                                            onCheckedChange = { viewModel.setAutoLimitEnabled(it) },
                                            modifier = Modifier.graphicsLayer(scaleX = 0.7f, scaleY = 0.7f)
                                        )
                                    }

                                    Box(modifier = Modifier.width(90.dp).height(42.dp)) {
                                        if (autoLimitEnabled) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                                                shape = RoundedCornerShape(12.dp),
                                                modifier = Modifier.fillMaxSize()
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text("AUTO", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        } else {
                                            OutlinedTextField(
                                                value = historyLimit.toString(),
                                                onValueChange = {
                                                    val v = it.toIntOrNull() ?: 0
                                                    viewModel.setHistoryLimit(v.coerceIn(0, 8000))
                                                },
                                                modifier = Modifier.fillMaxSize(),
                                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                                singleLine = true,
                                                textStyle = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center),
                                                shape = RoundedCornerShape(12.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Slider(
                            value = historyLimit.toFloat().coerceIn(10f, 8000f),
                            onValueChange = { viewModel.setHistoryLimit(it.roundToInt()) },
                            valueRange = 10f..8000f,
                            steps = 799,
                            enabled = !autoLimitEnabled
                        )
                        Text(
                            text = if (autoLimitEnabled) "All ${historyLimit} images (Preset Total)" else "$historyLimit images (Anti-repetition limit)",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (autoLimitEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.End)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                } // End MEDIA_ROTATION

                if (matchesCategory(SettingsCategory.AI_MOTION)) {
                Text("MOTION & PARALLAX", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                // --- Motion Group ---
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        SettingRow(title = "React to Motion (Parallax)", checked = parallaxEnabled, onCheckedChange = { viewModel.setParallaxEnabled(it) })
                        
                        if (parallaxEnabled) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Motion Strength", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Slider(
                                value = parallaxStrength,
                                onValueChange = { viewModel.setParallaxStrength(it) },
                                valueRange = 0.1f..1f,
                                steps = 8
                            )
                            Text("${(parallaxStrength * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Text("AI SMART CONTROLS", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                // --- AI Group ---
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        SettingRow(title = "AI Smart Crop Face", checked = smartCropEnabled, onCheckedChange = { viewModel.setSmartCropEnabled(it) })
                        
                        if (smartCropEnabled) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            SettingRow(
                                title = "Advanced AI Controls", 
                                subtitle = "Unlock fine-tuned crop limits",
                                checked = aiAdvancedEnabled, 
                                onCheckedChange = { viewModel.setAiAdvancedEnabled(it) }
                            )

                            if (aiAdvancedEnabled) {
                                Column(modifier = Modifier.padding(top = 8.dp)) {
                                    Text("AI Zoom Slack (Max Zoom)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Slider(
                                        value = aiZoomSlack,
                                        onValueChange = { viewModel.setAiZoomSlack(it) },
                                        valueRange = 1.1f..2.0f,
                                        steps = 8
                                    )
                                    Text("${(aiZoomSlack * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))

                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text("Horizontal Sensitivity", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Slider(
                                        value = aiSensitivityX,
                                        onValueChange = { viewModel.setAiSensitivityX(it) },
                                        valueRange = 0.1f..1.0f
                                    )
                                    Text("${(aiSensitivityX * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))

                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text("Vertical Sensitivity", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Slider(
                                        value = aiSensitivityY,
                                        onValueChange = { viewModel.setAiSensitivityY(it) },
                                        valueRange = 0.1f..1.0f
                                    )
                                    Text("${(aiSensitivityY * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                                }
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            
                            var showFocalEditor by remember { mutableStateOf(false) }
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable { showFocalEditor = true }.padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text("Adjust Manual Fallback", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyLarge)
                                    Text("Set focus if AI detection fails", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Icon(Icons.Default.Adjust, null, tint = MaterialTheme.colorScheme.primary)
                            }

                            if (showFocalEditor) {
                                ManualFocalEditorDialog(viewModel) { showFocalEditor = false }
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                            val aiPreScanState by viewModel.aiPreScanState.collectAsState()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (aiPreScanState.isRunning) viewModel.cancelAiPreScan()
                                        else viewModel.startAiPreScan()
                                    }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text("Pre-scan AI Crop", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        if (aiPreScanState.isRunning) {
                                            "Scanning ${aiPreScanState.processed} / ${aiPreScanState.total} • Tap to stop"
                                        } else {
                                            "Detect AI crop for unscanned photos (keeps manual pins)"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (aiPreScanState.isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (aiPreScanState.isRunning) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.CenterFocusStrong, null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Text("PERFORMANCE", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                // --- Performance Group ---
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("Wallpaper Quality", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("LOW", "NORMAL", "HIGH").forEach { q ->
                                val selected = wallpaperQuality == q
                                FilterChip(
                                    selected = selected,
                                    onClick = { viewModel.setWallpaperQuality(q) },
                                    label = { Text(q, fontSize = 11.sp) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                        selectedLabelColor = MaterialTheme.colorScheme.primary
                                    )
                                )
                            }
                        }
                        val qualityDesc = when(wallpaperQuality) {
                            "LOW" -> "Lowest RAM usage, RGB_565 format (16-bit), reduced resolution."
                            "HIGH" -> "Maximum sharpness, ARGB_8888 format (32-bit), highest resolution."
                            else -> "Balanced RAM & quality. Uses 32-bit for active page only."
                        }
                        Text(qualityDesc, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))

                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(title = "Power Saver (Light Mode)", subtitle = "Saves battery & RAM", checked = lightModeEnabled, onCheckedChange = { viewModel.setLightModeEnabled(it) })
                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(
                            title = "Material You Wallpaper Colors",
                            subtitle = "Sync system theme from wallpaper (off by default to prevent UI reloads)",
                            checked = materialYouColorsEnabled,
                            onCheckedChange = { viewModel.setMaterialYouColorsEnabled(it) }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                } // End AI_MOTION

                if (matchesCategory(SettingsCategory.VISUAL_FILTERS)) {
                Text("VISUAL EFFECTS", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                // --- Visual Group ---
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        SettingRow(
                            title = "AI Subject Focus",
                            subtitle = "Effects follow the subject's face",
                            checked = subjectFocusEnabled,
                            onCheckedChange = { viewModel.setSubjectFocusEnabled(it) }
                        )
                        
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        SettingRow(
                            title = "Vignette Mode (Edge Focus)",
                            subtitle = "Edge-mask focusing on screen center",
                            checked = vignetteModeEnabled,
                            onCheckedChange = { viewModel.setVignetteModeEnabled(it) }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        SettingRow(
                            title = "Enable Dimming",
                            subtitle = if (subjectFocusEnabled || vignetteModeEnabled) "Edge darkening (Spotlight)" else "Full screen darkening",
                            checked = dimEnabled,
                            onCheckedChange = { viewModel.setDimEnabled(it) }
                        )
                        
                        if (dimEnabled) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Dim Intensity", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Slider(
                                value = dimIntensity,
                                onValueChange = { 
                                    isDraggingSlider = true
                                    viewModel.setDimIntensity(it) 
                                },
                                onValueChangeFinished = { isDraggingSlider = false },
                                valueRange = 0f..1.0f
                            )
                            Text("${(dimIntensity * 100).toInt()}% Intensity", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                        }

                        if (android.os.Build.VERSION.SDK_INT >= 31) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            SettingRow(
                                title = "Enable Blur",
                                subtitle = if (subjectFocusEnabled || vignetteModeEnabled) "Edge bokeh (sharp center)" else "Full screen blur",
                                checked = blurEnabled,
                                onCheckedChange = { viewModel.setBlurEnabled(it) }
                            )
                            
                            if (blurEnabled) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text("Blur Intensity", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Slider(
                                    value = blurRadius,
                                    onValueChange = { 
                                        isDraggingSlider = true
                                        viewModel.setBlurRadius(it) 
                                    },
                                    onValueChangeFinished = { isDraggingSlider = false },
                                    valueRange = 0f..100f
                                )
                                Text("${blurRadius.toInt()}px Radius", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                            }
                        }

                        if (subjectFocusEnabled || vignetteModeEnabled) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            
                            if (vignetteModeEnabled) {
                                Text("Shadow Width (Spread)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Slider(
                                    value = vignetteWidth,
                                    onValueChange = { 
                                        isDraggingSlider = true
                                        viewModel.setVignetteWidth(it) 
                                    },
                                    onValueChangeFinished = { isDraggingSlider = false },
                                    valueRange = 0.05f..0.5f
                                )
                                Text("${(vignetteWidth * 100).toInt()}% Width", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))

                                Spacer(modifier = Modifier.height(8.dp))
                                Text("Shadow Sharpness (Edge Focus)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Slider(
                                    value = vignetteSharpness,
                                    onValueChange = { 
                                        isDraggingSlider = true
                                        viewModel.setVignetteSharpness(it) 
                                    },
                                    onValueChangeFinished = { isDraggingSlider = false },
                                    valueRange = 0.1f..0.9f
                                )
                                Text("${(vignetteSharpness * 100).toInt()}% Sharpness", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                            } else {
                                Text("Spotlight Size (Diameter)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Slider(
                                    value = subjectFocusSmoothing,
                                    onValueChange = { 
                                        isDraggingSlider = true
                                        viewModel.setSubjectFocusSmoothing(it) 
                                    },
                                    onValueChangeFinished = { isDraggingSlider = false },
                                    valueRange = 0.1f..0.9f
                                )
                                Text("${(subjectFocusSmoothing * 100).toInt()}% Size", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))

                                Spacer(modifier = Modifier.height(8.dp))
                                Text("Focus Smoothing (Softness)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                Slider(
                                    value = vignetteSharpness,
                                    onValueChange = { 
                                        isDraggingSlider = true
                                        viewModel.setVignetteSharpness(it) 
                                    },
                                    onValueChangeFinished = { isDraggingSlider = false },
                                    valueRange = 0.1f..0.9f
                                )
                                Text("${(vignetteSharpness * 100).toInt()}% Softness", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.End))
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Text("COLOR FILTERS", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("NONE" to "Off", "GRAYSCALE" to "B&W", "DUOTONE" to "2-tone", "TRITONE" to "3-tone").forEach { (type, label) ->
                                val selected = filterType == type
                                FilterChip(
                                    selected = selected,
                                    onClick = { viewModel.setFilterType(type) },
                                    label = { Text(label, fontSize = 11.sp) },
                                    shape = RoundedCornerShape(8.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    border = null
                                )
                            }
                        }

                        if (filterType == "DUOTONE" || filterType == "TRITONE") {
                            var showPicker1 by remember { mutableStateOf(false) }
                            var showPicker2 by remember { mutableStateOf(false) }
                            var showPicker3 by remember { mutableStateOf(false) }

                            if (showPicker1) {
                                ColorPickerDialog(
                                    initialColor = Color(filterColor1),
                                    onDismiss = { showPicker1 = false },
                                    onColorSelected = { 
                                        viewModel.setFilterColor1(it.toArgb())
                                        showPicker1 = false
                                    }
                                )
                            }
                            if (showPicker2) {
                                ColorPickerDialog(
                                    initialColor = Color(filterColor2),
                                    onDismiss = { showPicker2 = false },
                                    onColorSelected = { 
                                        viewModel.setFilterColor2(it.toArgb())
                                        showPicker2 = false
                                    }
                                )
                            }
                            if (showPicker3) {
                                ColorPickerDialog(
                                    initialColor = Color(filterColor3),
                                    onDismiss = { showPicker3 = false },
                                    onColorSelected = { 
                                        viewModel.setFilterColor3(it.toArgb())
                                        showPicker3 = false
                                    }
                                )
                            }

                            Spacer(modifier = Modifier.height(16.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Dark/Shadow", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.height(4.dp))
                                    ColorPickerButton(color = Color(filterColor1), onClick = { showPicker1 = true })
                                }
                                
                                if (filterType == "TRITONE") {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Midtone", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                        Spacer(Modifier.height(4.dp))
                                        ColorPickerButton(color = Color(filterColor3), onClick = { showPicker3 = true })
                                    }
                                }
                                
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Light/Highlight", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.height(4.dp))
                                    ColorPickerButton(color = Color(filterColor2), onClick = { showPicker2 = true })
                                }
                            }
                            
                            Spacer(modifier = Modifier.height(16.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Saved Palettes", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                Row {
                                    TextButton(onClick = { 
                                        val randomColor1 = (0xFF000000..0xFFFFFFFF).random().toInt()
                                        val randomColor2 = (0xFF000000..0xFFFFFFFF).random().toInt()
                                        viewModel.setFilterColor1(randomColor1)
                                        viewModel.setFilterColor2(randomColor2)
                                        if (filterType == "TRITONE") {
                                            val randomColor3 = (0xFF000000..0xFFFFFFFF).random().toInt()
                                            viewModel.setFilterColor3(randomColor3)
                                        }
                                    }) {
                                        Icon(Icons.Default.Casino, null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Randomize", fontSize = 10.sp)
                                    }
                                    
                                    var showSaveDialog by remember { mutableStateOf(false) }
                                    TextButton(onClick = { showSaveDialog = true }) {
                                        Icon(Icons.Default.Save, null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Save Current", fontSize = 10.sp)
                                    }
                                    
                                    if (showSaveDialog) {
                                        var paletteName by remember { mutableStateOf("") }
                                        AlertDialog(
                                            onDismissRequest = { showSaveDialog = false },
                                            title = { Text("Save Palette") },
                                            text = {
                                                OutlinedTextField(
                                                    value = paletteName,
                                                    onValueChange = { paletteName = it },
                                                    label = { Text("Palette Name") },
                                                    singleLine = true
                                                )
                                            },
                                            confirmButton = {
                                                Button(onClick = {
                                                    if (paletteName.isNotBlank()) {
                                                        viewModel.saveCustomPalette(paletteName)
                                                        showSaveDialog = false
                                                    }
                                                }) { Text("Save") }
                                            },
                                            dismissButton = {
                                                TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") }
                                            }
                                        )
                                    }
                                }
                            }
                            
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                                // 1. Custom Saved Palettes
                                    items(customPalettes) { palette ->
                                        val isSelected = filterColor1 == palette.color1 && filterColor2 == palette.color2 && (filterType == "DUOTONE" || filterColor3 == palette.color3)
                                        var showDeleteConfirm by remember { mutableStateOf(false) }

                                        if (showDeleteConfirm) {
                                            AlertDialog(
                                                onDismissRequest = { showDeleteConfirm = false },
                                                title = { Text("Delete Palette?") },
                                                text = { Text("Delete '${palette.name}' palette?") },
                                                confirmButton = {
                                                    Button(onClick = { viewModel.deleteCustomPalette(palette); showDeleteConfirm = false }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
                                                },
                                                dismissButton = {
                                                    TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
                                                }
                                            )
                                        }

                                        Card(
                                            onClick = { 
                                                viewModel.setFilterColor1(palette.color1)
                                                viewModel.setFilterColor2(palette.color2)
                                                palette.color3?.let { viewModel.setFilterColor3(it) }
                                            },
                                            modifier = Modifier.width(100.dp),
                                            shape = RoundedCornerShape(8.dp),
                                            border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                        ) {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(6.dp)) {
                                                Row(modifier = Modifier.height(20.dp).fillMaxWidth().clip(RoundedCornerShape(4.dp))) {
                                                    Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(palette.color1)))
                                                    if (palette.color3 != null) Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(palette.color3)))
                                                    Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(palette.color2)))
                                                }
                                                Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                    Text(palette.name, fontSize = 9.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                                    IconButton(onClick = { showDeleteConfirm = true }, modifier = Modifier.size(16.dp)) {
                                                        Icon(Icons.Default.Close, null, modifier = Modifier.size(10.dp), tint = MaterialTheme.colorScheme.error)
                                                    }
                                                }
                                            }
                                        }
                                    }

                                // 2. Default Palettes
                                val palettes = if (filterType == "TRITONE") listOf(
                                    listOf(0xFF000000, 0xFFFFFFFF, 0xFF808080) to "Classic",
                                    listOf(0xFF1A1F2C, 0xFFD8B4FE, 0xFF6D28D9) to "Cyber",
                                    listOf(0xFF2D1B69, 0xFFFB7185, 0xFFBE123C) to "Neon",
                                    listOf(0xFF1E1B4B, 0xFF38BDF8, 0xFF1D4ED8) to "Ocean",
                                    listOf(0xFF431407, 0xFFFCD34D, 0xFFB91C1C) to "Sunset"
                                ) else listOf(
                                    listOf(0xFF000000, 0xFFFFFFFF) to "Classic",
                                    listOf(0xFF1A1F2C, 0xFFD8B4FE) to "Cyber",
                                    listOf(0xFF2D1B69, 0xFFFB7185) to "Neon",
                                    listOf(0xFF1E1B4B, 0xFF38BDF8) to "Ocean",
                                    listOf(0xFF431407, 0xFFFCD34D) to "Sunset"
                                )

                                items(palettes) { (colors, name) ->
                                    val isSelected = filterColor1 == colors[0].toInt() && filterColor2 == colors[1].toInt() && (filterType == "DUOTONE" || filterColor3 == colors[2].toInt())
                                    Card(
                                        onClick = { 
                                            viewModel.setFilterColor1(colors[0].toInt())
                                            viewModel.setFilterColor2(colors[1].toInt())
                                            if (filterType == "TRITONE") viewModel.setFilterColor3(colors[2].toInt())
                                        },
                                        modifier = Modifier.width(100.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(6.dp)) {
                                            Row(modifier = Modifier.height(20.dp).fillMaxWidth().clip(RoundedCornerShape(4.dp))) {
                                                Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(colors[0])))
                                                if (filterType == "TRITONE") Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(colors[2])))
                                                Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(colors[1])))
                                            }
                                            Text(name, fontSize = 10.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                } // End VISUAL_FILTERS

                if (matchesCategory(SettingsCategory.AUTOMATION)) {
                Text("AUTOMATION", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))
                
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Schedules", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            var showScheduleEditor by remember { mutableStateOf(false) }
                            IconButton(onClick = { showScheduleEditor = true }) {
                                Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.primary)
                            }
                            if (showScheduleEditor) {
                                ScheduleEditorDialog(
                                    viewModel = viewModel,
                                    presets = presets,
                                    onDismiss = { showScheduleEditor = false },
                                    onSave = { viewModel.addSchedule(it.copy(target = settingsTarget.name)) }
                                )
                            }
                        }
                        
                        if (schedules.isEmpty()) {
                            Text("No schedules set. Automate your settings by time.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
                        } else {
                            schedules.forEach { schedule ->
                                ScheduleItem(
                                    viewModel = viewModel,
                                    schedule = schedule,
                                    presets = presets,
                                    onToggle = { viewModel.toggleSchedule(schedule) },
                                    onDelete = { viewModel.deleteSchedule(schedule) },
                                    onEdit = { updated -> viewModel.updateSchedule(updated) }
                                )
                                if (schedule != schedules.last()) {
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                } // End AUTOMATION
                
                if (matchesCategory(SettingsCategory.BACKUP_PRESETS)) {
                Text("DATA MANAGEMENT (TOTAL BACKUP - HOME & LOCK)", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("Full Backup & Restore", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            "Saves & restores folders, favorites, blacklist, schedules, presets, palettes, and settings for both Home & Lock.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val scope = rememberCoroutineScope()

                            val fullExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                                uri?.let {
                                    scope.launch {
                                        val json = viewModel.getFullBackupJson()
                                        if (json != null) {
                                            try {
                                                context.contentResolver.openOutputStream(it)?.use { output ->
                                                    output.write(json.toByteArray(Charsets.UTF_8))
                                                    output.flush()
                                                }
                                                Toast.makeText(context, "Full Backup exported (Home & Lock)!", Toast.LENGTH_SHORT).show()
                                            } catch (e: Exception) {
                                                Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                                            }
                                        } else {
                                            Toast.makeText(context, "Export failed: Could not generate backup data", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }

                            val fullImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                                uri?.let {
                                    context.contentResolver.openInputStream(it)?.use { input ->
                                        val json = input.bufferedReader().use { r -> r.readText() }
                                        viewModel.importFullBackup(json)
                                    }
                                }
                            }

                            Button(
                                onClick = { fullExportLauncher.launch("multi_wallpaper_full_backup.json") },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.Backup, null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Backup All")
                            }

                            OutlinedButton(
                                onClick = { fullImportLauncher.launch("application/json") },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.Restore, null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Restore All")
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
                Text("PRESET MANAGEMENT", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "Presets JSON (${if (settingsTarget == gustian.multiwallpaper.ui.SettingTarget.HOME) "Home" else "Lock"})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Export or import saved presets for the active target screen.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val scope = rememberCoroutineScope()

                            val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                                uri?.let {
                                    scope.launch {
                                        val json = viewModel.getPresetsJson()
                                        if (json != null) {
                                            try {
                                                context.contentResolver.openOutputStream(it)?.use { output ->
                                                    output.write(json.toByteArray())
                                                }
                                                Toast.makeText(context, "Presets exported successfully!", Toast.LENGTH_SHORT).show()
                                            } catch (e: Exception) {
                                                Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                }
                            }

                            val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                                uri?.let {
                                    context.contentResolver.openInputStream(it)?.use { input ->
                                        val json = input.bufferedReader().use { r -> r.readText() }
                                        viewModel.importPresets(json)
                                    }
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    val targetName = settingsTarget.name.lowercase()
                                    exportLauncher.launch("multi_wallpaper_presets_$targetName.json")
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.Upload, null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Export")
                            }

                            OutlinedButton(
                                onClick = { importLauncher.launch("application/json") },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.Download, null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Import")
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                } // End BACKUP_PRESETS

                if (matchesCategory(SettingsCategory.ABOUT)) {
                Text("ABOUT", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(12.dp))
                Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Multi Wallpaper Live", fontWeight = FontWeight.Bold)
                        Text("Version ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        Button(
                            onClick = { viewModel.checkForUpdates() },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                            enabled = !isCheckingUpdate,
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
                        ) {
                            if (isCheckingUpdate) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Update, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Check for Update", fontSize = 12.sp)
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        var showHistoryDialog by remember { mutableStateOf(false) }
                        Text(
                            "Release History", 
                            color = MaterialTheme.colorScheme.primary, 
                            fontSize = 12.sp, 
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clickable { showHistoryDialog = true }
                        )
                        
                        if (showHistoryDialog) {
                            AlertDialog(
                                onDismissRequest = { showHistoryDialog = false },
                                title = { Text("Release History") },
                                text = {
                                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                        HistoryItem("v2.1.0", "• Video Live Wallpaper Engine (MP4, MKV, WebM, MOV)\n• Modern Video Player & Scrubbing Seekbar\n• YouTube-Style Double Tap Seek (±5s)\n• Clean Floating Playback Controls\n• File Location & Un-truncated Details Dialog\n• Gallery Media Filter (Photos / Videos / All)")
                                        Spacer(modifier = Modifier.height(12.dp))
                                        HistoryItem("v2.0.0", "• Smart Panoramic Engine & Page Intelligence\n• Automation Hub & Time-Based Scheduling\n• Decoupled Home & Lock Screen Setups\n• Pro Duotone & Tritone Color Palette Manager\n• Panic Repair & Sync Recovery System")
                                        Spacer(modifier = Modifier.height(12.dp))
                                        HistoryItem("v1.1.0", "• Blacklist System (Gesture & Gallery)\n• AI Portrait Mode (Background Blur)\n• GitHub Update Sync\n• Focus Smoothing Control")
                                        Spacer(modifier = Modifier.height(12.dp))
                                        HistoryItem("v1.0.1", "• Critical Memory Leak Fix\n• AI 480px Downscaling Optimization\n• Scalable Database Indexing\n• Hardware Canvas Acceleration")
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = { showHistoryDialog = false }) { Text("Close") }
                                },
                                shape = RoundedCornerShape(16.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Text("Developer: Migi Gustian", style = MaterialTheme.typography.bodyMedium)
                        val context = LocalContext.current
                        Text("GitHub: Genesfi/multiwallpaper", color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Genesfi/multiwallpaper"))) })
                    }
                }
                Spacer(modifier = Modifier.height(40.dp))
                } // End ABOUT
                } // End Sub-page / Search branch
            }
        }

        // --- FULL SCREEN PREVIEW OVERLAY ---
        if (isPreviewActive) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                if (previewUri != null) {
                    // 1. BACKGROUND LAYER (Blurred)
                    AsyncImage(
                        model = previewUri,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize().let { 
                            if (Build.VERSION.SDK_INT >= 31 && blurEnabled && blurRadius > 0f) {
                                it.graphicsLayer {
                                    renderEffect = android.graphics.RenderEffect.createBlurEffect(
                                        blurRadius, blurRadius, android.graphics.Shader.TileMode.CLAMP
                                    ).asComposeRenderEffect()
                                }
                            } else it
                        },
                        contentScale = ContentScale.Crop
                    )
                    
                    // 2. FOREGROUND LAYER (Sharp with Masking)
                    if (vignetteModeEnabled || subjectFocusEnabled) {
                        AsyncImage(
                            model = previewUri,
                            contentDescription = null,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(alpha = 0.99f) // Required for DST_OUT masking
                                .drawWithContent {
                                    drawContent()
                                    val w = size.width
                                    val h = size.height

                                    drawIntoCanvas { canvas ->
                                        val nativeCanvas = canvas.nativeCanvas
                                        val maskPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                                        maskPaint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT)
                                        
                                        val transparent = android.graphics.Color.TRANSPARENT
                                        val black = android.graphics.Color.BLACK

                                        if (vignetteModeEnabled) {
                                            val edgeW = w * vignetteWidth
                                            val edgeH = h * vignetteWidth
                                            val smoothing = 1.0f - vignetteSharpness
                                            
                                            val colorsArr = intArrayOf(black, transparent)
                                            val stops = floatArrayOf(
                                                (0.6f - (smoothing * 0.55f)).coerceIn(0.01f, 0.59f),
                                                (0.6f + (smoothing * 0.35f)).coerceIn(0.61f, 0.99f)
                                            )
                                            
                                            // Left
                                            maskPaint.shader = android.graphics.LinearGradient(0f, 0f, edgeW, 0f, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                            nativeCanvas.drawRect(0f, 0f, edgeW, h, maskPaint)
                                            // Right
                                            maskPaint.shader = android.graphics.LinearGradient(w, 0f, w - edgeW, 0f, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                            nativeCanvas.drawRect(w - edgeW, 0f, w, h, maskPaint)
                                            // Top
                                            maskPaint.shader = android.graphics.LinearGradient(0f, 0f, 0f, edgeH, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                            nativeCanvas.drawRect(0f, 0f, w, edgeH, maskPaint)
                                            // Bottom
                                            maskPaint.shader = android.graphics.LinearGradient(0f, h, 0f, h - edgeH, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                            nativeCanvas.drawRect(0f, h - edgeH, w, h, maskPaint)

                                        } else if (subjectFocusEnabled) {
                                            val faceX = w / 2f
                                            val faceY = h / 2f
                                            val diagonal = kotlin.math.sqrt(w * w + h * h) / 2f
                                            val radius = diagonal * (0.5f + subjectFocusSmoothing * 1.5f)
                                            
                                            val smoothing = 1.0f - (vignetteSharpness * 0.9f)
                                            val colors = intArrayOf(transparent, black)
                                            val radialStops = floatArrayOf(
                                                (0.6f - (smoothing * 0.55f)).coerceIn(0.01f, 0.59f),
                                                (0.6f + (smoothing * 0.35f)).coerceIn(0.61f, 0.99f)
                                            )
                                            
                                            maskPaint.shader = android.graphics.RadialGradient(faceX, faceY, radius, colors, radialStops, android.graphics.Shader.TileMode.CLAMP)
                                            nativeCanvas.drawRect(0f, 0f, w, h, maskPaint)
                                        }
                                    }
                                },
                            contentScale = ContentScale.Crop
                        )
                    }

                    // 3. DIMMING LAYER (Shadows)
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val w = size.width
                        val h = size.height
                        val alpha = (dimIntensity * 255).toInt().coerceIn(0, 255)
                        val shadowColor = android.graphics.Color.argb(alpha, 0, 0, 0)
                        val transparent = android.graphics.Color.TRANSPARENT

                        drawIntoCanvas { canvas ->
                            val nativeCanvas = canvas.nativeCanvas
                            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

                            if (vignetteModeEnabled && dimEnabled) {
                                val edgeW = w * vignetteWidth
                                val edgeH = h * vignetteWidth
                                
                                val smoothing = 1.0f - vignetteSharpness
                                val colorsArr = intArrayOf(shadowColor, transparent)
                                val stops = floatArrayOf(
                                    (0.6f - (smoothing * 0.55f)).coerceIn(0.01f, 0.59f),
                                    (0.6f + (smoothing * 0.35f)).coerceIn(0.61f, 0.99f)
                                )
                                
                                // Left
                                paint.shader = android.graphics.LinearGradient(0f, 0f, edgeW, 0f, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                nativeCanvas.drawRect(0f, 0f, edgeW, h, paint)
                                // Right
                                paint.shader = android.graphics.LinearGradient(w, 0f, w - edgeW, 0f, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                nativeCanvas.drawRect(w - edgeW, 0f, w, h, paint)
                                // Top
                                paint.shader = android.graphics.LinearGradient(0f, 0f, 0f, edgeH, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                nativeCanvas.drawRect(0f, 0f, w, edgeH, paint)
                                // Bottom
                                paint.shader = android.graphics.LinearGradient(0f, h, 0f, h - edgeH, colorsArr, stops, android.graphics.Shader.TileMode.CLAMP)
                                nativeCanvas.drawRect(0f, h - edgeH, w, h, paint)
                            } else if (subjectFocusEnabled && dimEnabled) {
                                val faceX = w / 2f
                                val faceY = h / 2f
                                val diagonal = kotlin.math.sqrt(w * w + h * h) / 2f
                                val radius = diagonal * (0.5f + subjectFocusSmoothing * 1.5f)
                                
                                val smoothing = 1.0f - (vignetteSharpness * 0.9f)
                                val colors = intArrayOf(transparent, shadowColor)
                                val radialStops = floatArrayOf(
                                    (0.6f - (smoothing * 0.55f)).coerceIn(0.01f, 0.59f),
                                    (0.6f + (smoothing * 0.35f)).coerceIn(0.61f, 0.99f)
                                )
                                
                                paint.shader = android.graphics.RadialGradient(faceX, faceY, radius, colors, radialStops, android.graphics.Shader.TileMode.CLAMP)
                                nativeCanvas.drawRect(0f, 0f, w, h, paint)
                            } else if (dimEnabled && !subjectFocusEnabled && !vignetteModeEnabled) {
                                nativeCanvas.drawColor(shadowColor)
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No Images Found for Preview\nAdd some folders first", color = Color.White, textAlign = TextAlign.Center)
                    }
                }
                
                // Indicate this is a preview
                Surface(
                    color = Color.Black.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.align(Alignment.Center).padding(bottom = 120.dp)
                ) {
                    Text(
                        "REAL-TIME PREVIEW",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RotationHistoryDialog(
    viewModel: HomeViewModel,
    onDismiss: () -> Unit
) {
    val settingsTarget by viewModel.settingsTarget.collectAsState()
    val historyCount by viewModel.historyCount.collectAsState()
    val historyList by viewModel.historyList.collectAsState()
    val isLoadingHistory by viewModel.isLoadingHistory.collectAsState()
    val webtoonViewMode by viewModel.webtoonViewMode.collectAsState()
    val favorites by viewModel.favorites.collectAsState(initial = emptyList())
    val scannedImages by viewModel.scannedImages.collectAsState()
    val focalPointsMap by viewModel.focalPointsMap.collectAsState()
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val historyScope = rememberCoroutineScope()
    var restoredForTarget by remember { mutableStateOf<gustian.multiwallpaper.ui.SettingTarget?>(null) }

    LaunchedEffect(settingsTarget) {
        restoredForTarget = null
        val (savedIndex, _) = viewModel.getSavedHistoryScrollPosition(settingsTarget)
        val initialLimit = if (savedIndex > 0) ((savedIndex + 40 + 99) / 100) * 100 else 100
        viewModel.resetAndLoadHistory(initialLimit = initialLimit)
    }

    LaunchedEffect(settingsTarget, historyList.size, isLoadingHistory) {
        if (restoredForTarget != settingsTarget && !isLoadingHistory) {
            if (historyList.isNotEmpty()) {
                val (savedIndex, savedOffset) = viewModel.getSavedHistoryScrollPosition(settingsTarget)
                if (savedIndex > 0 || savedOffset > 0) {
                    gridState.scrollToItem(savedIndex.coerceIn(0, historyList.lastIndex), savedOffset)
                } else if (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0) {
                    gridState.scrollToItem(0)
                }
                restoredForTarget = settingsTarget
            } else if (historyCount == 0) {
                restoredForTarget = settingsTarget
            }
        }
    }

    LaunchedEffect(gridState, settingsTarget, historyList.size, isLoadingHistory, restoredForTarget) {
        snapshotFlow {
            val layoutInfo = gridState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            Triple(
                gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset,
                lastVisible,
                layoutInfo.totalItemsCount
            )
        }.collect { (scrollPos, lastVisible, total) ->
            if (restoredForTarget == settingsTarget && historyList.isNotEmpty()) {
                viewModel.saveHistoryScrollPosition(settingsTarget, scrollPos.first, scrollPos.second)
            }
            if (total > 0 && lastVisible >= total - 12 && !isLoadingHistory && viewModel.hasMoreHistory()) {
                viewModel.loadMoreHistory()
            }
        }
    }

    val selectedUris = remember { mutableStateListOf<String>() }
    var previewIndex by remember { mutableStateOf<Int?>(null) }
    var lastPreviewPageIndex by remember { mutableStateOf<Int?>(null) }

    AlertDialog(
        onDismissRequest = {
            if (selectedUris.isNotEmpty()) selectedUris.clear()
            else onDismiss()
        },
        title = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("History ($historyCount)")
                        Text(
                            if (selectedUris.isEmpty()) "Click to preview • Long press to mark"
                            else "${selectedUris.size} selected",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (selectedUris.isNotEmpty()) {
                        IconButton(onClick = {
                            viewModel.removeMultipleFromHistory(selectedUris.toList())
                            selectedUris.clear()
                            viewModel.resetAndLoadHistory()
                        }) {
                            Icon(Icons.Default.Delete, "Release Selected", tint = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        ) {
                            Row(
                                modifier = Modifier.padding(2.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf(
                                    gustian.multiwallpaper.ui.SettingTarget.HOME to Pair("HOME", Icons.Default.Home),
                                    gustian.multiwallpaper.ui.SettingTarget.LOCK to Pair("LOCK", Icons.Default.Lock)
                                ).forEach { (target, meta) ->
                                    val selected = settingsTarget == target
                                    Surface(
                                        onClick = {
                                            if (!selected) {
                                                selectedUris.clear()
                                                previewIndex = null
                                                viewModel.setSettingsTarget(target)
                                            }
                                        },
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Icon(
                                                meta.second,
                                                contentDescription = null,
                                                tint = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Text(
                                                meta.first,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        text = {
            if (historyList.isEmpty() && !isLoadingHistory) {
                Text("No images in history yet.")
            } else {
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.heightIn(max = 450.dp),
                    contentPadding = PaddingValues(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(
                        items = historyList,
                        key = { _, uri -> uri },
                        contentType = { _, _ -> "history_item" }
                    ) { index, uri ->
                        val isSelected = selectedUris.isNotEmpty() && selectedUris.contains(uri)
                        Box(
                            modifier = Modifier
                                .aspectRatio(0.7f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .combinedClickable(
                                    onClick = {
                                        if (selectedUris.isNotEmpty()) {
                                            if (isSelected) selectedUris.remove(uri) else selectedUris.add(uri)
                                        } else {
                                            previewIndex = index
                                        }
                                    },
                                    onLongClick = {
                                        if (!isSelected) selectedUris.add(uri)
                                    }
                                )
                        ) {
                            AsyncImage(
                                model = rememberThumbRequest(uri, 280),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize().alpha(if (isSelected) 0.6f else 1f),
                                contentScale = ContentScale.Crop
                            )
                            if (isVideoUri(uri)) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.65f),
                                    shape = RoundedCornerShape(4.dp),
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .padding(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            tint = Color.White,
                                            modifier = Modifier.size(10.dp)
                                        )
                                        Spacer(Modifier.width(2.dp))
                                        Text(
                                            "VIDEO",
                                            color = Color.White,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }

                    if (isLoadingHistory) {
                        item(span = { GridItemSpan(3) }) {
                            Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(24.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (selectedUris.isNotEmpty()) selectedUris.clear()
                else onDismiss()
            }) {
                Text(if (selectedUris.isNotEmpty()) "Cancel" else "Close")
            }
        }
    )

    if (previewIndex != null) {
        val manualFocalUris = remember(focalPointsMap) { focalPointsMap.filterValues { it.isManual }.keys }
        val scannedMap = remember(scannedImages) { scannedImages.associateBy { it.uriString } }
        val favMap = remember(favorites) { favorites.associateBy { it.uriString } }
        val historyImgs = remember(historyList, scannedMap, favMap, focalPointsMap) {
            historyList.map { uri ->
                val fp = focalPointsMap[uri]
                val scanned = scannedMap[uri]
                val fav = favMap[uri]
                val rawName = uri.substringAfterLast("/")
                val cleanName = try { Uri.decode(rawName) } catch (_: Exception) { rawName }
                WallpaperImg(
                    uriString = uri,
                    folderUriString = scanned?.folderUriString ?: fav?.folderUriString ?: uri.substringBeforeLast("/"),
                    displayName = scanned?.displayName ?: fav?.displayName ?: cleanName,
                    isFavorite = fav != null,
                    date = scanned?.date ?: 0L,
                    focalX = fp?.focalX ?: scanned?.focalX ?: fav?.focalX,
                    focalY = fp?.focalY ?: scanned?.focalY ?: fav?.focalY,
                    isVideo = scanned?.isVideo ?: fav?.isVideo ?: isVideoUri(uri)
                )
            }
        }

        if (historyImgs.isNotEmpty()) {
            ImageDetailDialog(
                images = historyImgs,
                initialIndex = previewIndex!!.coerceIn(0, historyImgs.size - 1),
                onDismiss = {
                    val lastViewed = lastPreviewPageIndex
                    previewIndex = null
                    lastPreviewPageIndex = null
                    if (lastViewed != null && lastViewed in historyList.indices) {
                        val isAlreadyVisible = gridState.layoutInfo.visibleItemsInfo.any { it.index == lastViewed }
                        if (!isAlreadyVisible) {
                            historyScope.launch {
                                gridState.scrollToItem(lastViewed)
                                viewModel.saveHistoryScrollPosition(settingsTarget, lastViewed, 0)
                            }
                        }
                    }
                },
                onPageChanged = { lastPreviewPageIndex = it },
                onToggleFavorite = { viewModel.toggleFavorite(it) },
                onBlacklist = { img ->
                    viewModel.blacklistCurrentUri(img.uriString, img.folderUriString, img.displayName)
                },
                isWebtoonMode = webtoonViewMode,
                onToggleWebtoonMode = { viewModel.setWebtoonViewMode(!webtoonViewMode) },
                onDetectSmartCrop = { targetImg, force -> viewModel.detectSmartCropForImage(targetImg.uriString, force) },
                onUpdateManualFocal = { targetImg, x, y -> viewModel.updateManualFocalPoint(targetImg.uriString, x, y) },
                onOpenInGallery = { viewModel.requestOpenInGallery(it) },
                manualFocalUris = manualFocalUris,
                isLockTarget = settingsTarget == gustian.multiwallpaper.ui.SettingTarget.LOCK,
                onRelease = { img ->
                    viewModel.removeFromHistory(img.uriString)
                },
                onLoadMore = {
                    if (viewModel.hasMoreHistory()) {
                        viewModel.loadMoreHistory()
                    }
                }
            )
        }
    }
}

@Composable
fun SettingRow(title: String, subtitle: String? = null, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked, onCheckedChange)
    }
}

@Composable
fun HistoryItem(version: String, details: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(version, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 14.sp)
        Text(details, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 18.sp)
    }
}

fun isVideoUri(uriString: String?): Boolean {
    if (uriString == null) return false
    val lower = uriString.lowercase()
    if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mkv") || lower.endsWith(".mov")) return true
    return uriString.contains("video", ignoreCase = true)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun VideoPlayerPreview(
    uri: Uri,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true,
    onPlayerReady: (ExoPlayer?) -> Unit = {},
    onTap: () -> Unit = {}
) {
    val context = LocalContext.current
    val exoPlayer = remember(uri) {
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(1500, 5000, 1000, 1500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_ONE
            videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            prepare()
            playWhenReady = isPlaying
        }
    }

    DisposableEffect(exoPlayer) {
        onPlayerReady(exoPlayer)
        onDispose {
            onPlayerReady(null)
            exoPlayer.stop()
            exoPlayer.release()
        }
    }

    LaunchedEffect(isPlaying) {
        exoPlayer.playWhenReady = isPlaying
        if (!isPlaying) {
            exoPlayer.pause()
        }
    }

    var seekFeedbackSide by remember { mutableStateOf<String?>(null) }
    var feedbackCounter by remember { mutableIntStateOf(0) }

    LaunchedEffect(feedbackCounter) {
        if (seekFeedbackSide != null) {
            delay(650)
            seekFeedbackSide = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { offset ->
                        val isLeft = offset.x < (size.width / 2f)
                        if (isLeft) {
                            val newPos = (exoPlayer.currentPosition - 5000L).coerceAtLeast(0L)
                            exoPlayer.seekTo(newPos)
                            seekFeedbackSide = "LEFT"
                        } else {
                            val targetMax = if (exoPlayer.duration > 0) exoPlayer.duration else Long.MAX_VALUE
                            val newPos = (exoPlayer.currentPosition + 5000L).coerceAtMost(targetMax)
                            exoPlayer.seekTo(newPos)
                            seekFeedbackSide = "RIGHT"
                        }
                        feedbackCounter++
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // YouTube-style Double Tap Seek Indicator Overlay
        AnimatedVisibility(
            visible = seekFeedbackSide != null,
            enter = fadeIn() + scaleIn(initialScale = 0.85f),
            exit = fadeOut(),
            modifier = Modifier
                .align(if (seekFeedbackSide == "LEFT") Alignment.CenterStart else Alignment.CenterEnd)
                .padding(horizontal = 48.dp)
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.65f),
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (seekFeedbackSide == "LEFT") {
                        Icon(
                            Icons.Default.Replay5,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                        Text(
                            text = "-5s",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    } else {
                        Text(
                            text = "+5s",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Icon(
                            Icons.Default.Forward5,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun formatTimeMs(millis: Long): String {
    val totalSeconds = (millis / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

@Composable
fun ImageDetailDialog(
    images: List<WallpaperImg>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onToggleFavorite: (WallpaperImg) -> Unit,
    onBlacklist: ((WallpaperImg) -> Unit)? = null,
    isWebtoonMode: Boolean = false,
    onToggleWebtoonMode: (() -> Unit)? = null,
    onDetectSmartCrop: (suspend (WallpaperImg, Boolean) -> Pair<Float, Float>?)? = null,
    onUpdateManualFocal: ((WallpaperImg, Float, Float) -> Unit)? = null,
    onRelease: ((WallpaperImg) -> Unit)? = null,
    onLoadMore: (() -> Unit)? = null,
    onOpenInGallery: ((WallpaperImg) -> Unit)? = null,
    onPageChanged: ((Int) -> Unit)? = null,
    manualFocalUris: Set<String> = emptySet(),
    isLockTarget: Boolean = false
) {
    val context = LocalContext.current
    val dialogScope = rememberCoroutineScope()
    val removedUris = remember { mutableStateMapOf<String, Boolean>() }
    var fadingOutUri by remember { mutableStateOf<String?>(null) }
    val visibleImages = remember(images, removedUris.keys.toSet()) {
        if (removedUris.isEmpty()) images else images.filter { !removedUris.containsKey(it.uriString) }
    }

    val safeInitial = initialIndex.coerceIn(0, (visibleImages.size - 1).coerceAtLeast(0))
    val pagerState = rememberPagerState(initialPage = safeInitial) { visibleImages.size }
    val webtoonListState = rememberLazyListState(initialFirstVisibleItemIndex = safeInitial)

    val webtoonCurrentIndex by remember(visibleImages.size) {
        derivedStateOf {
            val info = webtoonListState.layoutInfo
            val visibleItems = info.visibleItemsInfo
            if (visibleItems.isEmpty()) {
                webtoonListState.firstVisibleItemIndex.coerceIn(0, (visibleImages.size - 1).coerceAtLeast(0))
            } else {
                val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2
                visibleItems.minByOrNull { item ->
                    kotlin.math.abs((item.offset + item.size / 2) - viewportCenter)
                }?.index?.coerceIn(0, (visibleImages.size - 1).coerceAtLeast(0)) ?: 0
            }
        }
    }

    val currentIndex = if (isWebtoonMode) webtoonCurrentIndex else pagerState.currentPage

    LaunchedEffect(currentIndex) {
        onPageChanged?.invoke(currentIndex)
    }

    fun animateAndRemove(targetImg: WallpaperImg, action: (WallpaperImg) -> Unit) {
        if (fadingOutUri != null) return
        fadingOutUri = targetImg.uriString
        dialogScope.launch {
            delay(220)
            val remaining = visibleImages.size - 1
            if (remaining <= 0) {
                removedUris[targetImg.uriString] = true
                fadingOutUri = null
                action(targetImg)
                onDismiss()
            } else {
                if (currentIndex >= remaining) {
                    val targetPos = (remaining - 1).coerceAtLeast(0)
                    if (isWebtoonMode) webtoonListState.scrollToItem(targetPos)
                    else pagerState.scrollToPage(targetPos)
                }
                removedUris[targetImg.uriString] = true
                fadingOutUri = null
                action(targetImg)
            }
        }
    }

    // Keep position synced when toggling between Slide and Webtoon modes
    LaunchedEffect(isWebtoonMode) {
        if (visibleImages.isNotEmpty()) {
            if (isWebtoonMode) {
                val target = pagerState.currentPage.coerceIn(0, visibleImages.size - 1)
                webtoonListState.scrollToItem(target)
            } else {
                val target = webtoonCurrentIndex.coerceIn(0, visibleImages.size - 1)
                pagerState.scrollToPage(target)
            }
        }
    }

    // Trigger pagination when approaching end of list (e.g. Rotation History)
    LaunchedEffect(currentIndex, visibleImages.size) {
        if (visibleImages.isNotEmpty() && currentIndex >= visibleImages.size - 3) {
            onLoadMore?.invoke()
        }
    }

    // Zoom & Pan states
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    
    val animatedScale by animateFloatAsState(targetValue = scale, label = "zoom_scale")
    val animatedOffsetX by animateFloatAsState(targetValue = offset.x, label = "pan_offset_x")
    val animatedOffsetY by animateFloatAsState(targetValue = offset.y, label = "pan_offset_y")
    
    // Smart Preview state
    var isSmartPreview by remember { mutableStateOf(false) }
    var isEditingFocus by remember { mutableStateOf(false) }
    var isRedetectingAi by remember { mutableStateOf(false) }
    var showLocationDialog by remember { mutableStateOf(false) }

    LaunchedEffect(isSmartPreview) {
        if (!isSmartPreview) isEditingFocus = false
    }

    // UI visibility state - tapping toggles controls for a 100% clean full-screen preview
    var isUiVisible by remember { mutableStateOf(true) }

    // Active video player and playback state tracked per page
    val activePlayers = remember { mutableStateMapOf<Int, ExoPlayer>() }
    val currentVideoPlayer = activePlayers[currentIndex]
    var videoDurationMs by remember { mutableLongStateOf(0L) }
    var videoPositionMs by remember { mutableLongStateOf(0L) }
    var isVideoPlaying by remember { mutableStateOf(true) }
    var isDraggingSlider by remember { mutableStateOf(false) }
    var sliderPosition by remember { mutableFloatStateOf(0f) }

    // Smart Crop settings parity with live wallpaper engine (plus immediate in-memory detection cache)
    val aiPrefs = remember(context, isLockTarget) {
        context.getSharedPreferences(
            if (isLockTarget) "multi_wallpaper_prefs_lock" else "multi_wallpaper_prefs",
            Context.MODE_PRIVATE
        )
    }
    val aiAdvanced = remember(aiPrefs, isLockTarget) { aiPrefs.getBoolean("ai_advanced_enabled", false) }
    val aiZoomSlack = remember(aiPrefs, aiAdvanced, isLockTarget) { if (aiAdvanced) aiPrefs.getFloat("ai_zoom_slack", 1.45f) else 1.45f }
    val aiSensX = remember(aiPrefs, aiAdvanced, isLockTarget) { if (aiAdvanced) aiPrefs.getFloat("ai_sensitivity_x", 0.9f) else 0.9f }
    val aiSensY = remember(aiPrefs, aiAdvanced, isLockTarget) { if (aiAdvanced) aiPrefs.getFloat("ai_sensitivity_y", 0.4f) else 0.4f }
    val detectedFocalCache = remember { mutableStateMapOf<String, Pair<Float, Float>>() }
    val manualPinOverrides = remember { mutableStateMapOf<String, Boolean>() }

    // Auto-detect Smart Crop Face AI coordinates on-demand for current slide + immediate neighbors
    // so swiping next-next renders directly at the resolved crop without a pre-crop -> crop jump.
    val activeImgForAi = visibleImages.getOrNull(currentIndex)
    LaunchedEffect(activeImgForAi?.uriString) {
        isEditingFocus = false
    }
    LaunchedEffect(currentIndex, visibleImages.size, activeImgForAi?.focalX, activeImgForAi?.focalY) {
        val candidateIndices = listOf(
            currentIndex,
            currentIndex + 1,
            currentIndex + 2,
            currentIndex - 1
        ).distinct().filter { it in visibleImages.indices }

        for (idx in candidateIndices) {
            val targetImg = visibleImages.getOrNull(idx) ?: continue
            if (targetImg.isVideo) continue
            val fx = targetImg.focalX
            val fy = targetImg.focalY
            if (fx != null && fy != null) {
                if (!detectedFocalCache.containsKey(targetImg.uriString)) {
                    detectedFocalCache[targetImg.uriString] = fx to fy
                }
            } else if (!detectedFocalCache.containsKey(targetImg.uriString)) {
                val detected = onDetectSmartCrop?.invoke(targetImg, false)
                if (detected != null) {
                    detectedFocalCache[targetImg.uriString] = detected
                }
            }
        }
    }

    // Periodically sync position and duration with current player
    LaunchedEffect(currentVideoPlayer, currentIndex) {
        val player = currentVideoPlayer
        if (player != null) {
            while (isActive) {
                if (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING) {
                    videoDurationMs = player.duration.coerceAtLeast(0L)
                    if (!isDraggingSlider) {
                        videoPositionMs = player.currentPosition.coerceAtLeast(0L)
                    }
                    isVideoPlaying = player.isPlaying
                }
                delay(150)
            }
        } else {
            videoDurationMs = 0L
            videoPositionMs = 0L
            isVideoPlaying = false
        }
    }

    // Auto-hide UI controls after 4 seconds of playback if user is not actively scrubbing
    LaunchedEffect(isUiVisible, isVideoPlaying, isDraggingSlider) {
        if (isUiVisible && isVideoPlaying && !isDraggingSlider) {
            delay(4000)
            isUiVisible = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isStatusBarContrastEnforced = false
                    window.isNavigationBarContrastEnforced = false
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    window.attributes = window.attributes.apply {
                        layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }
            onDispose {}
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { containerSize = it }
                .background(Color.Black)
                .pointerInput(isEditingFocus) {
                    if (!isEditingFocus) {
                        detectTapGestures(
                            onTap = { isUiVisible = !isUiVisible },
                            onDoubleTap = {
                                if (scale > 1.1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                    offset = Offset.Zero
                                }
                            }
                        )
                    }
                }
                .pointerInput(isEditingFocus) {
                    if (!isEditingFocus) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = newScale
                            if (newScale > 1f && containerSize.width > 0 && containerSize.height > 0) {
                                val maxX = (containerSize.width / 2f) * (newScale - 1f)
                                val maxY = (containerSize.height / 2f) * (newScale - 1f)
                                val newOffset = offset + pan
                                offset = Offset(
                                    x = newOffset.x.coerceIn(-maxX, maxX),
                                    y = newOffset.y.coerceIn(-maxY, maxY)
                                )
                            } else {
                                offset = Offset.Zero
                            }
                        }
                    }
                }
        ) {
            if (isWebtoonMode) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = animatedScale
                            scaleY = animatedScale
                            translationX = animatedOffsetX
                            translationY = animatedOffsetY
                        }
                ) {
                    LazyColumn(
                        state = webtoonListState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                        userScrollEnabled = scale <= 1.05f && !isEditingFocus
                    ) {
                        itemsIndexed(visibleImages, key = { _, item -> item.uriString }) { page, itemImg ->
                            val isFadingOut = fadingOutUri == itemImg.uriString
                            val itemFadeAlpha by animateFloatAsState(
                                targetValue = if (isFadingOut) 0f else 1f,
                                animationSpec = tween(durationMillis = 220),
                                label = "blacklist_fade_webtoon"
                            )
                            val itemFadeScale by animateFloatAsState(
                                targetValue = if (isFadingOut) 0.94f else 1f,
                                animationSpec = tween(durationMillis = 220),
                                label = "blacklist_scale_webtoon"
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        alpha = itemFadeAlpha
                                        scaleX = itemFadeScale
                                        scaleY = itemFadeScale
                                    }
                            ) {
                                if (itemImg.isVideo) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(9f / 16f),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        VideoPlayerPreview(
                                            uri = Uri.parse(itemImg.uriString),
                                            modifier = Modifier.fillMaxSize(),
                                            isPlaying = (page == currentIndex),
                                            onPlayerReady = { player ->
                                                if (player != null) {
                                                    activePlayers[page] = player
                                                } else {
                                                    activePlayers.remove(page)
                                                }
                                            },
                                            onTap = { isUiVisible = !isUiVisible }
                                        )
                                    }
                                } else {
                                    val resolvedItemFocal = detectedFocalCache[itemImg.uriString]
                                        ?: if (itemImg.focalX != null && itemImg.focalY != null) (itemImg.focalX to itemImg.focalY) else null
                                    val zoomScale = maxOf(1.1f, aiZoomSlack)
                                    var itemAspect by remember(itemImg.uriString) { mutableStateOf<Float?>(null) }
                                    val itemRequest = remember(itemImg.uriString, context) {
                                        coil.request.ImageRequest.Builder(context)
                                            .data(Uri.parse(itemImg.uriString))
                                            .size(1440, 2560)
                                            .precision(coil.size.Precision.INEXACT)
                                            .build()
                                    }
                                    AsyncImage(
                                        model = itemRequest,
                                        contentDescription = null,
                                        onSuccess = { state ->
                                            val sz = state.painter.intrinsicSize
                                            if (sz.width > 0f && sz.height > 0f) {
                                                itemAspect = (sz.width / sz.height).coerceIn(0.1f, 8f)
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(itemAspect ?: 0.72f)
                                            .clipToBounds()
                                            .graphicsLayer {
                                                if (isSmartPreview && resolvedItemFocal != null) {
                                                    val fx = resolvedItemFocal.first.coerceIn(0f, 1f)
                                                    val fy = resolvedItemFocal.second.coerceIn(0f, 1f)
                                                    val maxTx = size.width * (zoomScale - 1f) / 2f
                                                    val maxTy = size.height * (zoomScale - 1f) / 2f
                                                    val targetTx = ((0.5f - fx) * size.width * zoomScale).coerceIn(-maxTx, maxTx)
                                                    val targetTy = ((0.5f - fy) * size.height * zoomScale).coerceIn(-maxTy, maxTy)
                                                    scaleX = zoomScale
                                                    scaleY = zoomScale
                                                    translationX = targetTx
                                                    translationY = targetTy
                                                }
                                            },
                                        contentScale = ContentScale.FillWidth
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds(),
                    pageSpacing = 16.dp,
                    userScrollEnabled = scale <= 1.05f && !isEditingFocus,
                    beyondViewportPageCount = 1,
                    key = { p -> visibleImages.getOrNull(p)?.uriString ?: "p_$p" }
                ) { page ->
                    // Reset zoom when page changes
                    LaunchedEffect(pagerState.currentPage) {
                        scale = 1f
                        offset = Offset.Zero
                    }

                    val img = visibleImages.getOrNull(page) ?: return@HorizontalPager
                    val isPageFadingOut = fadingOutUri == img.uriString
                    val pageFadeAlpha by animateFloatAsState(
                        targetValue = if (isPageFadingOut) 0f else 1f,
                        animationSpec = tween(durationMillis = 220),
                        label = "blacklist_fade_slide"
                    )
                    val pageFadeScale by animateFloatAsState(
                        targetValue = if (isPageFadingOut) 0.94f else 1f,
                        animationSpec = tween(durationMillis = 220),
                        label = "blacklist_scale_slide"
                    )

                    if (img.isVideo) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    alpha = pageFadeAlpha
                                    scaleX = pageFadeScale
                                    scaleY = pageFadeScale
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            VideoPlayerPreview(
                                uri = Uri.parse(img.uriString),
                                modifier = Modifier.fillMaxSize(),
                                isPlaying = (page == pagerState.currentPage),
                                onPlayerReady = { player ->
                                    if (player != null) {
                                        activePlayers[page] = player
                                    } else {
                                        activePlayers.remove(page)
                                    }
                                },
                                onTap = { isUiVisible = !isUiVisible }
                            )
                        }
                    } else {
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .graphicsLayer {
                                    val isCurrentPage = page == pagerState.currentPage
                                    scaleX = (if (isCurrentPage && !isEditingFocus) animatedScale else 1f) * pageFadeScale
                                    scaleY = (if (isCurrentPage && !isEditingFocus) animatedScale else 1f) * pageFadeScale
                                    translationX = if (isCurrentPage && !isEditingFocus) animatedOffsetX else 0f
                                    translationY = if (isCurrentPage && !isEditingFocus) animatedOffsetY else 0f
                                    alpha = pageFadeAlpha
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            var intrinsicImgSize by remember(img.uriString) {
                                mutableStateOf<androidx.compose.ui.geometry.Size?>(null)
                            }
                            val resolvedFocal = detectedFocalCache[img.uriString]
                                ?: if (img.focalX != null && img.focalY != null) (img.focalX to img.focalY) else null
                            val isActivelyEditingThisPage = isSmartPreview && isEditingFocus && page == pagerState.currentPage
                            val smartZoom = maxOf(1.1f, aiZoomSlack)
                            val previewZoomScale = remember(smartZoom) {
                                object : ContentScale {
                                    override fun computeScaleFactor(srcSize: androidx.compose.ui.geometry.Size, dstSize: androidx.compose.ui.geometry.Size): ScaleFactor {
                                        val sBase = maxOf(dstSize.width / srcSize.width, dstSize.height / srcSize.height)
                                        val s = sBase * smartZoom
                                        return ScaleFactor(s, s)
                                    }
                                }
                            }
                            val previewCropAlignment = remember(resolvedFocal, aiSensX, aiSensY) {
                                if (resolvedFocal != null) {
                                    val fx = resolvedFocal.first.coerceIn(0f, 1f)
                                    val fy = resolvedFocal.second.coerceIn(0f, 1f)
                                    Alignment { size, space, _ ->
                                        val standardCX = (space.width - size.width) / 2f
                                        val standardCY = (space.height - size.height) / 2f
                                        val aiCX = (space.width / 2f) - (fx * size.width)
                                        val aiCY = (space.height / 2f) - (fy * size.height)
                                        val dx = kotlin.math.abs(fx - 0.5f)
                                        val dy = kotlin.math.abs(fy - 0.5f)
                                        val weightX = if (dx > 0.01f) ((dx - 0.01f) * (aiSensX * 11f)).coerceIn(0f, 1f) else 0f
                                        val weightY = if (dy > 0.05f) ((dy - 0.05f) * (aiSensY * 10f)).coerceIn(0f, 1f) else 0f
                                        val cX = (standardCX * (1f - weightX) + aiCX * weightX)
                                            .coerceIn((space.width - size.width).toFloat().coerceAtMost(0f), 0f)
                                        val cY = (standardCY * (1f - weightY) + aiCY * weightY)
                                            .coerceIn((space.height - size.height).toFloat().coerceAtMost(0f), 0f)
                                        IntOffset(cX.roundToInt(), cY.roundToInt())
                                    }
                                } else {
                                    Alignment.Center
                                }
                            }
                            val smartScale = remember(isSmartPreview, isActivelyEditingThisPage, previewZoomScale) {
                                when {
                                    isActivelyEditingThisPage -> ContentScale.Fit
                                    isSmartPreview -> previewZoomScale
                                    else -> ContentScale.Fit
                                }
                            }
                            val smartAlignment = remember(isSmartPreview, isActivelyEditingThisPage, previewCropAlignment) {
                                if (isSmartPreview && !isActivelyEditingThisPage) {
                                    previewCropAlignment
                                } else {
                                    Alignment.Center
                                }
                            }

                            val slideImgRequest = remember(img.uriString, context) {
                                coil.request.ImageRequest.Builder(context)
                                    .data(Uri.parse(img.uriString))
                                    .size(1440, 2560)
                                    .precision(coil.size.Precision.INEXACT)
                                    .build()
                            }
                            AsyncImage(
                                model = slideImgRequest,
                                contentDescription = null,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clipToBounds(),
                                alignment = smartAlignment,
                                contentScale = smartScale,
                                onSuccess = { state ->
                                    intrinsicImgSize = state.painter.intrinsicSize
                                }
                            )

                            if (isActivelyEditingThisPage) {
                                val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                                val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                                val sz = intrinsicImgSize
                                val (drawnLeft, drawnTop, drawnW, drawnH) = if (sz != null && sz.width > 0f && sz.height > 0f) {
                                    val fitScale = minOf(boxW / sz.width, boxH / sz.height)
                                    val dw = (sz.width * fitScale).coerceAtLeast(1f)
                                    val dh = (sz.height * fitScale).coerceAtLeast(1f)
                                    listOf((boxW - dw) / 2f, (boxH - dh) / 2f, dw, dh)
                                } else {
                                    listOf(0f, 0f, boxW, boxH)
                                }
                                val activeFx = (resolvedFocal?.first ?: 0.5f).coerceIn(0.05f, 0.95f)
                                val activeFy = (resolvedFocal?.second ?: 0.4f).coerceIn(0.05f, 0.95f)
                                val density = androidx.compose.ui.platform.LocalDensity.current
                                val reticleRadiusPx = with(density) { 22.dp.toPx() }
                                val dotX = drawnLeft + activeFx * drawnW
                                val dotY = drawnTop + activeFy * drawnH

                                var currentDragPt by remember(img.uriString) { mutableStateOf(Offset(dotX, dotY)) }

                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(img.uriString, drawnLeft, drawnTop, drawnW, drawnH) {
                                            detectTapGestures { pos ->
                                                val fx = ((pos.x - drawnLeft) / drawnW).coerceIn(0.05f, 0.95f)
                                                val fy = ((pos.y - drawnTop) / drawnH).coerceIn(0.05f, 0.95f)
                                                detectedFocalCache[img.uriString] = fx to fy
                                                manualPinOverrides[img.uriString] = true
                                                onUpdateManualFocal?.invoke(img, fx, fy)
                                            }
                                        }
                                        .pointerInput(img.uriString, drawnLeft, drawnTop, drawnW, drawnH) {
                                            detectDragGestures(
                                                onDragStart = { start ->
                                                    currentDragPt = start
                                                    val fx = ((start.x - drawnLeft) / drawnW).coerceIn(0.05f, 0.95f)
                                                    val fy = ((start.y - drawnTop) / drawnH).coerceIn(0.05f, 0.95f)
                                                    detectedFocalCache[img.uriString] = fx to fy
                                                },
                                                onDrag = { change, dragAmount ->
                                                    change.consume()
                                                    currentDragPt += dragAmount
                                                    val fx = ((currentDragPt.x - drawnLeft) / drawnW).coerceIn(0.05f, 0.95f)
                                                    val fy = ((currentDragPt.y - drawnTop) / drawnH).coerceIn(0.05f, 0.95f)
                                                    detectedFocalCache[img.uriString] = fx to fy
                                                },
                                                onDragEnd = {
                                                    val finalPt = detectedFocalCache[img.uriString]
                                                    if (finalPt != null) {
                                                        manualPinOverrides[img.uriString] = true
                                                        onUpdateManualFocal?.invoke(img, finalPt.first, finalPt.second)
                                                    }
                                                }
                                            )
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .offset {
                                                IntOffset(
                                                    (dotX - reticleRadiusPx).roundToInt(),
                                                    (dotY - reticleRadiusPx).roundToInt()
                                                )
                                            }
                                            .size(44.dp)
                                            .background(Color.Black.copy(alpha = 0.35f), CircleShape)
                                            .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .background(Color.White, CircleShape)
                                                .border(1.5.dp, MaterialTheme.colorScheme.primary, CircleShape)
                                        )
                                    }
                                }

                                // Live Picture-in-Picture phone-aspect crop preview updating in real time while adjusting focus
                                val pipAspect = (boxW / boxH).coerceIn(0.40f, 0.75f)
                                val pipWidthDp = 84.dp
                                val pipHeightDp = (84f / pipAspect).dp
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .statusBarsPadding()
                                        .padding(top = 64.dp, end = 14.dp)
                                        .size(width = pipWidthDp, height = pipHeightDp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.Black)
                                        .border(1.5.dp, Color.White.copy(alpha = 0.75f), RoundedCornerShape(12.dp))
                                ) {
                                    AsyncImage(
                                        model = slideImgRequest,
                                        contentDescription = "Live Crop Preview",
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .clipToBounds(),
                                        alignment = previewCropAlignment,
                                        contentScale = if (resolvedFocal != null) previewZoomScale else ContentScale.Crop
                                    )
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .padding(bottom = 5.dp)
                                            .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "PREVIEW",
                                            color = Color.White,
                                            fontSize = 8.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.6.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val img = visibleImages.getOrNull(currentIndex)
            
            if (img != null) {
                // Navigation Overlays (Arrows) - Only in Slide mode when not zoomed/editing and UI is visible
                if (!isWebtoonMode && scale <= 1.05f && !isEditingFocus) {
                    AnimatedVisibility(
                        visible = isUiVisible,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        val scope = rememberCoroutineScope()
                        Box(modifier = Modifier.fillMaxSize()) {
                            if (currentIndex > 0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(60.dp)
                                        .align(Alignment.CenterStart)
                                        .clickable { scope.launch { pagerState.animateScrollToPage(currentIndex - 1) } },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.ChevronLeft,
                                        null,
                                        tint = Color.White.copy(alpha = 0.5f),
                                        modifier = Modifier.size(48.dp)
                                    )
                                }
                            }
                            if (currentIndex < visibleImages.size - 1) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(60.dp)
                                        .align(Alignment.CenterEnd)
                                        .clickable { scope.launch { pagerState.animateScrollToPage(currentIndex + 1) } },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Default.ChevronRight,
                                        null,
                                        tint = Color.White.copy(alpha = 0.5f),
                                        modifier = Modifier.size(48.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Top Bar (Clean floating pills — no heavy dark gradient banner covering images)
                AnimatedVisibility(
                    visible = isUiVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.TopCenter)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(top = 10.dp, bottom = 10.dp, start = 16.dp, end = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                                .border(0.8.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${currentIndex + 1} / ${visibleImages.size}",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val activeFocalReady = detectedFocalCache.containsKey(img.uriString) || (img.focalX != null && img.focalY != null)
                            val isManualPin = manualPinOverrides[img.uriString] ?: manualFocalUris.contains(img.uriString)
                            val statusTag = when {
                                isSmartPreview && !img.isVideo -> if (activeFocalReady) {
                                    if (isManualPin) "Manual Pin" else "AI Fit"
                                } else "AI..."
                                img.isVideo -> "Video"
                                isWebtoonMode -> "Scroll"
                                else -> null
                            }
                            if (statusTag != null) {
                                Text(
                                    text = "• $statusTag",
                                    color = when {
                                        img.isVideo -> Color.White.copy(alpha = 0.8f)
                                        isManualPin && activeFocalReady && isSmartPreview -> Color(0xFFF59E0B)
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (onToggleWebtoonMode != null) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isWebtoonMode) MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                                            else Color.Black.copy(alpha = 0.45f)
                                        )
                                        .border(0.8.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                                        .clickable {
                                            scale = 1f
                                            offset = Offset.Zero
                                            onToggleWebtoonMode()
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (isWebtoonMode) Icons.Default.ViewCarousel else Icons.Default.ViewAgenda,
                                        contentDescription = if (isWebtoonMode) "Switch to Slide View" else "Switch to Scroll View",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f))
                                    .border(0.8.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                                    .clickable { onDismiss() },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Close, null, tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }

                // Center Playback Controls (100% polosan without circular background, drop shadow for high contrast)
                if (img.isVideo && currentVideoPlayer != null) {
                    AnimatedVisibility(
                        visible = isUiVisible,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.align(Alignment.Center)
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    currentVideoPlayer?.let { player ->
                                        val newPos = (player.currentPosition - 5000L).coerceAtLeast(0L)
                                        player.seekTo(newPos)
                                        videoPositionMs = newPos
                                    }
                                },
                                modifier = Modifier.size(56.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Replay5,
                                    contentDescription = "Rewind 5s",
                                    tint = Color.White,
                                    modifier = Modifier.size(36.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(36.dp))

                            IconButton(
                                onClick = {
                                    currentVideoPlayer?.let { player ->
                                        if (player.isPlaying) {
                                            player.pause()
                                            isVideoPlaying = false
                                        } else {
                                            player.play()
                                            isVideoPlaying = true
                                        }
                                    }
                                },
                                modifier = Modifier.size(72.dp)
                            ) {
                                Icon(
                                    imageVector = if (isVideoPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = if (isVideoPlaying) "Pause" else "Play",
                                    tint = Color.White,
                                    modifier = Modifier.size(54.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(36.dp))

                            IconButton(
                                onClick = {
                                    currentVideoPlayer?.let { player ->
                                        val targetMax = if (videoDurationMs > 0) videoDurationMs else Long.MAX_VALUE
                                        val newPos = (player.currentPosition + 5000L).coerceAtMost(targetMax)
                                        player.seekTo(newPos)
                                        videoPositionMs = newPos
                                    }
                                },
                                modifier = Modifier.size(56.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Forward5,
                                    contentDescription = "Forward 5s",
                                    tint = Color.White,
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                        }
                    }
                }

                // Bottom Controls (Direct on screen with generous bottom padding and shadow)
                AnimatedVisibility(
                    visible = isUiVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                androidx.compose.ui.graphics.Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent, 
                                        Color.Black.copy(alpha = 0.55f), 
                                        Color.Black.copy(alpha = 0.92f)
                                    )
                                )
                            )
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp)
                            .padding(top = 16.dp, bottom = 76.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // AI Fit Controls (Re-detect AI + Manual Focus Adjustment)
                        if (!img.isVideo && isSmartPreview) {
                            val activeFocal = detectedFocalCache[img.uriString]
                                ?: if (img.focalX != null && img.focalY != null) (img.focalX to img.focalY) else null
                            if (isEditingFocus) {
                                val pctX = ((activeFocal?.first ?: 0.5f) * 100f).roundToInt()
                                val pctY = ((activeFocal?.second ?: 0.4f) * 100f).roundToInt()
                                Text(
                                    text = "Tap or drag focal point • $pctX%, $pctY%",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.65f),
                                border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.22f)),
                                modifier = Modifier.padding(bottom = 12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .clickable(enabled = !isRedetectingAi) {
                                                dialogScope.launch {
                                                    isRedetectingAi = true
                                                    isEditingFocus = false
                                                    try {
                                                        val refreshed = onDetectSmartCrop?.invoke(img, true)
                                                        if (refreshed != null) {
                                                            detectedFocalCache[img.uriString] = refreshed
                                                            manualPinOverrides[img.uriString] = false
                                                        }
                                                    } finally {
                                                        isRedetectingAi = false
                                                    }
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        if (isRedetectingAi) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        } else {
                                            Icon(
                                                Icons.Default.Refresh,
                                                contentDescription = "Re-detect AI",
                                                tint = Color.White,
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                        Text(
                                            text = if (isRedetectingAi) "Detecting..." else "Re-detect AI",
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }

                                    Box(
                                        modifier = Modifier
                                            .width(1.dp)
                                            .height(16.dp)
                                            .background(Color.White.copy(alpha = 0.22f))
                                    )

                                    Row(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(
                                                if (isEditingFocus) MaterialTheme.colorScheme.primary
                                                else Color.Transparent
                                            )
                                            .clickable {
                                                if (isWebtoonMode) {
                                                    onToggleWebtoonMode?.invoke()
                                                    isEditingFocus = true
                                                } else {
                                                    isEditingFocus = !isEditingFocus
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            if (isEditingFocus) Icons.Default.Check else Icons.Default.CenterFocusStrong,
                                            contentDescription = if (isEditingFocus) "Done adjusting focus" else "Adjust Focus",
                                            tint = Color.White,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Text(
                                            text = if (isEditingFocus) "Done" else "Adjust Focus",
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }

                        // Seek Slider with Timers & Primary Theme Color
                        if (img.isVideo && currentVideoPlayer != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                val displayedPos = if (isDraggingSlider) (sliderPosition * videoDurationMs).toLong() else videoPositionMs
                                Text(
                                    text = formatTimeMs(displayedPos),
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    style = androidx.compose.ui.text.TextStyle(
                                        shadow = androidx.compose.ui.graphics.Shadow(
                                            color = Color.Black.copy(alpha = 0.9f),
                                            offset = Offset(1.5f, 1.5f),
                                            blurRadius = 4f
                                        )
                                    )
                                )

                                val progress = if (videoDurationMs > 0) {
                                    (videoPositionMs.toFloat() / videoDurationMs.toFloat()).coerceIn(0f, 1f)
                                } else 0f

                                Slider(
                                    value = if (isDraggingSlider) sliderPosition else progress,
                                    onValueChange = { frac ->
                                        isDraggingSlider = true
                                        sliderPosition = frac
                                    },
                                    onValueChangeFinished = {
                                        val targetMs = (sliderPosition * videoDurationMs).toLong()
                                        currentVideoPlayer?.seekTo(targetMs)
                                        videoPositionMs = targetMs
                                        isDraggingSlider = false
                                    },
                                    modifier = Modifier.weight(1f).height(24.dp),
                                    colors = SliderDefaults.colors(
                                        thumbColor = MaterialTheme.colorScheme.primary,
                                        activeTrackColor = MaterialTheme.colorScheme.primary,
                                        inactiveTrackColor = Color.White.copy(alpha = 0.35f)
                                    )
                                )

                                Text(
                                    text = formatTimeMs(videoDurationMs),
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    style = androidx.compose.ui.text.TextStyle(
                                        shadow = androidx.compose.ui.graphics.Shadow(
                                            color = Color.Black.copy(alpha = 0.9f),
                                            offset = Offset(1.5f, 1.5f),
                                            blurRadius = 4f
                                        )
                                    )
                                )
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                        }

                        // Title & Action Buttons Row (Direct overlay with shadow & dark circular backings)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val activeFolderLabel = remember(img.folderUriString) {
                                val u = try { Uri.parse(img.folderUriString) } catch (_: Exception) { null }
                                val raw = if (u?.scheme == "file") java.io.File(u.path ?: "").name
                                else Uri.decode(img.folderUriString).split("/").lastOrNull()
                                raw?.takeIf { it.isNotBlank() } ?: "Folder"
                            }
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = activeFolderLabel,
                                    color = Color.White.copy(alpha = 0.78f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    style = androidx.compose.ui.text.TextStyle(
                                        shadow = androidx.compose.ui.graphics.Shadow(
                                            color = Color.Black.copy(alpha = 0.9f),
                                            offset = Offset(1f, 1f),
                                            blurRadius = 3f
                                        )
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = img.displayName,
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        shadow = androidx.compose.ui.graphics.Shadow(
                                            color = Color.Black.copy(alpha = 0.9f),
                                            offset = Offset(1.5f, 1.5f),
                                            blurRadius = 4f
                                        )
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (!img.isVideo) {
                                    IconButton(
                                        onClick = { isSmartPreview = !isSmartPreview },
                                        modifier = Modifier
                                            .size(42.dp)
                                            .background(
                                                if (isSmartPreview) MaterialTheme.colorScheme.primary 
                                                else Color.Black.copy(alpha = 0.6f), 
                                                CircleShape
                                            )
                                            .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                                    ) {
                                        Icon(
                                            if (isSmartPreview) Icons.Default.AutoFixHigh else Icons.Default.AutoFixOff,
                                            contentDescription = "Smart Preview",
                                            modifier = Modifier.size(20.dp),
                                            tint = Color.White
                                        )
                                    }
                                }

                                IconButton(
                                    onClick = { onToggleFavorite(img) },
                                    modifier = Modifier
                                        .size(42.dp)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                        .border(
                                            1.dp, 
                                            if (img.isFavorite) Color(0xFFEAB308).copy(alpha = 0.6f) else Color.White.copy(alpha = 0.25f), 
                                            CircleShape
                                        )
                                ) {
                                    Icon(
                                        if (img.isFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                                        contentDescription = "Favorite",
                                        tint = if (img.isFavorite) Color(0xFFEAB308) else Color.White,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }

                                IconButton(
                                    onClick = { showLocationDialog = true },
                                    modifier = Modifier
                                        .size(42.dp)
                                        .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                        .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                                ) {
                                    Icon(
                                        Icons.Default.FolderOpen,
                                        contentDescription = "File Location",
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                                if (onBlacklist != null) {
                                    IconButton(
                                        onClick = { animateAndRemove(img, onBlacklist) },
                                        modifier = Modifier
                                            .size(42.dp)
                                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                            .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f), CircleShape)
                                    ) {
                                        Icon(
                                            Icons.Default.Block,
                                            contentDescription = "Blacklist",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }

                                if (onRelease != null) {
                                    IconButton(
                                        onClick = { animateAndRemove(img, onRelease) },
                                        modifier = Modifier
                                            .size(42.dp)
                                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                            .border(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f), CircleShape)
                                    ) {
                                        Icon(
                                            Icons.Default.Replay,
                                            contentDescription = "Release from History",
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // File Location Details Dialog Overlay
                if (showLocationDialog) {
                    val currentImg = visibleImages.getOrNull(currentIndex)
                    if (currentImg != null) {
                        val folderRaw = currentImg.folderUriString.ifEmpty { currentImg.uriString }
                        val parsedFolder = Uri.parse(folderRaw)
                        val cleanFolderPath = if (parsedFolder.scheme == "file") parsedFolder.path ?: folderRaw else Uri.decode(folderRaw)

                        val fileRaw = currentImg.uriString
                        val parsedFile = Uri.parse(fileRaw)
                        val cleanFilePath = if (parsedFile.scheme == "file") parsedFile.path ?: fileRaw else Uri.decode(fileRaw)

                        val clipboardManager = LocalClipboardManager.current

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.75f))
                                .clickable { showLocationDialog = false },
                            contentAlignment = Alignment.Center
                        ) {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth(0.92f)
                                    .clickable(enabled = false) {},
                                shape = RoundedCornerShape(20.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surface
                                ),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    // Header
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(36.dp)
                                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f), CircleShape),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    Icons.Default.FolderOpen,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                            Text(
                                                text = "File Details",
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }

                                        IconButton(
                                            onClick = { showLocationDialog = false },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "Close",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    // Media Name
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(
                                            text = "FILE NAME",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = currentImg.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }

                                    // Folder Path Container
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = "FOLDER LOCATION",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Surface(
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            SelectionContainer {
                                                Text(
                                                    text = cleanFolderPath,
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                                        fontSize = 11.5.sp,
                                                        lineHeight = 16.sp
                                                    ),
                                                    modifier = Modifier.padding(10.dp)
                                                )
                                            }
                                        }
                                    }

                                    // Action Buttons
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                clipboardManager.setText(AnnotatedString(cleanFolderPath))
                                                Toast.makeText(context, "Folder path copied", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                                        ) {
                                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Copy Path", fontSize = 12.sp)
                                        }

                                        Button(
                                            onClick = {
                                                openFileLocation(context, currentImg)
                                            },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                                        ) {
                                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Open Folder", fontSize = 12.sp)
                                        }
                                    }

                                    // Direct file viewer button
                                    OutlinedButton(
                                        onClick = {
                                            openFileDirectly(context, currentImg)
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                    ) {
                                        Icon(Icons.Default.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Open File in System Viewer", fontSize = 12.sp)
                                    }

                                    if (onOpenInGallery != null) {
                                        FilledTonalButton(
                                            onClick = {
                                                showLocationDialog = false
                                                onDismiss()
                                                onOpenInGallery(currentImg)
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                        ) {
                                            Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Open Folder in App Gallery", fontSize = 12.sp)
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
fun ManualFocalEditorDialog(viewModel: HomeViewModel, onDismiss: () -> Unit) {
    val favorites by viewModel.favorites.collectAsState(initial = emptyList())
    val scannedImages by viewModel.scannedImages.collectAsState()
    val manualFocalX by viewModel.manualFocalX.collectAsState()
    val manualFocalY by viewModel.manualFocalY.collectAsState()
    
    // Choose a preview image: prefer first photo favorite, then scanned photo, then fallback
    val previewUri = remember(favorites, scannedImages) {
        favorites.firstOrNull { !it.isVideo }?.uriString
            ?: scannedImages.firstOrNull { !it.isVideo }?.uriString
            ?: favorites.firstOrNull()?.uriString
            ?: scannedImages.firstOrNull()?.uriString
    }

    var currentX by remember { mutableFloatStateOf(manualFocalX) }
    var currentY by remember { mutableFloatStateOf(manualFocalY) }

    Dialog(
        onDismissRequest = { onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isStatusBarContrastEnforced = false
                    window.isNavigationBarContrastEnforced = false
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    window.attributes = window.attributes.apply {
                        layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }
            onDispose {}
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (previewUri != null) {
                    AsyncImage(
                        model = Uri.parse(previewUri),
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTransformGestures { _, pan, _, _ ->
                                    val newX = (currentX + pan.x / size.width).coerceIn(0f, 1f)
                                    val newY = (currentY + pan.y / size.height).coerceIn(0f, 1f)
                                    currentX = newX
                                    currentY = newY
                                }
                            }
                            .pointerInput(Unit) {
                                detectTapGestures { offset ->
                                    currentX = (offset.x / size.width).coerceIn(0f, 1f)
                                    currentY = (offset.y / size.height).coerceIn(0f, 1f)
                                }
                            },
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Add some wallpapers first to see preview", color = Color.White)
                    }
                }

                // Focal Point Indicator (Red Circle)
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val centerX = currentX * size.width
                    val centerY = currentY * size.height
                    
                    // Outer glow
                    drawCircle(
                        color = Color.White.copy(alpha = 0.5f),
                        radius = 24.dp.toPx(),
                        center = Offset(centerX, centerY)
                    )
                    // Inner point
                    drawCircle(
                        color = Color.Red,
                        radius = 8.dp.toPx(),
                        center = Offset(centerX, centerY)
                    )
                }

                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                        .statusBarsPadding()
                        .padding(top = 12.dp, start = 20.dp, end = 20.dp, bottom = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Manual Focal Fallback", color = Color.White, fontWeight = FontWeight.Bold)
                        Text("Drag or tap to set focus area", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.background(Color.White.copy(alpha = 0.2f), CircleShape)) {
                        Icon(Icons.Default.Close, null, tint = Color.White)
                    }
                }

                // Bottom Controls
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(24.dp)
                        .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(24.dp))
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "Position: ${(currentX * 100).roundToInt()}% X, ${(currentY * 100).roundToInt()}% Y",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { 
                                currentX = 0.5f
                                currentY = 0.4f
                            },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.3f))
                        ) {
                            Text("Reset", color = Color.White)
                        }
                        Button(
                            onClick = { 
                                viewModel.setManualFocalPoint(currentX, currentY)
                                onDismiss()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save Changes")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ScheduleItem(
    viewModel: HomeViewModel,
    schedule: ScheduleEntity,
    presets: List<PresetEntity>,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onEdit: (ScheduleEntity) -> Unit
) {
    var showEditDialog by remember { mutableStateOf(false) }

    var showDeleteConfirm by remember { mutableStateOf(false) }
    
    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete Schedule?") },
            text = { Text("Delete '${schedule.name}' schedule?") },
            confirmButton = {
                Button(onClick = { onDelete(); showDeleteConfirm = false }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).clickable { showEditDialog = true }) {
            Text(schedule.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
            
            // Format time and days
            val dayNames = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
            val selected = schedule.selectedDays.split(",").filter { it.isNotEmpty() }.map { it.toInt() }
            val dayText = if (selected.size == 7) "Everyday" 
                          else selected.sorted().joinToString(", ") { dayNames[it - 1] }
            
            Text("${schedule.startTime} - ${schedule.endTime} • $dayText", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            
            val presetName = presets.find { it.id == schedule.presetId }?.name ?: "No Preset"
            var effects = ""
            if (schedule.blurEnabled == true) effects += "Blur (${schedule.blurRadius?.toInt()}px) "
            if (schedule.dimEnabled == true) effects += "Dim (${((schedule.dimIntensity ?: 0f) * 100).toInt()}%) "
            if (schedule.filterType != null && schedule.filterType != "NONE") effects += "Filter (${schedule.filterType}) "
            if (schedule.lightModeEnabled == true) effects += "PowerSaver "
            
            Text("Preset: $presetName", style = MaterialTheme.typography.labelSmall)
            if (effects.isNotEmpty()) {
                Text(effects, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        
        Switch(
            checked = schedule.isEnabled,
            onCheckedChange = { onToggle() },
            modifier = Modifier.graphicsLayer(scaleX = 0.8f, scaleY = 0.8f)
        )
        
        IconButton(onClick = { showDeleteConfirm = true }) {
            Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
        }
    }

    if (showEditDialog) {
        ScheduleEditorDialog(
            viewModel = viewModel,
            schedule = schedule,
            presets = presets,
            onDismiss = { showEditDialog = false },
            onSave = { onEdit(it); showEditDialog = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleEditorDialog(
    viewModel: HomeViewModel,
    schedule: ScheduleEntity? = null,
    presets: List<PresetEntity>,
    onDismiss: () -> Unit,
    onSave: (ScheduleEntity) -> Unit
) {
    var name by remember { mutableStateOf(schedule?.name ?: "") }
    var startTime by remember { mutableStateOf(schedule?.startTime ?: "08:00") }
    var endTime by remember { mutableStateOf(schedule?.endTime ?: "17:00") }
    var presetId by remember { mutableStateOf(schedule?.presetId) }
    var blurEnabled by remember { mutableStateOf(schedule?.blurEnabled ?: false) }
    var blurRadius by remember { mutableFloatStateOf(schedule?.blurRadius ?: 20f) }
    var dimEnabled by remember { mutableStateOf(schedule?.dimEnabled ?: false) }
    var dimIntensity by remember { mutableFloatStateOf(schedule?.dimIntensity ?: 0.3f) }
    var lightModeEnabled by remember { mutableStateOf(schedule?.lightModeEnabled ?: false) }
    
    var filterType by remember { mutableStateOf(schedule?.filterType ?: "NONE") }
    var filterColor1 by remember { mutableIntStateOf(schedule?.filterColor1 ?: 0xFF000000.toInt()) }
    var filterColor2 by remember { mutableIntStateOf(schedule?.filterColor2 ?: 0xFFFFFFFF.toInt()) }
    var filterColor3 by remember { mutableIntStateOf(schedule?.filterColor3 ?: 0xFF808080.toInt()) }

    // Fetch custom palettes for the picker
    val customPalettes by viewModel.customPalettes.collectAsState(initial = emptyList())

    val dayNames = listOf("S", "M", "T", "W", "T", "F", "S")
    var selectedDays by remember { 
        mutableStateOf(schedule?.selectedDays?.split(",")?.filter { it.isNotEmpty() }?.map { it.toInt() }?.toSet() ?: setOf(1,2,3,4,5,6,7)) 
    }

    var showStartPicker by remember { mutableStateOf(false) }
    var showEndPicker by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (schedule == null) "New Schedule" else "Edit Schedule") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                
                Spacer(modifier = Modifier.height(16.dp))
                
                // DAY PICKER UI
                Text("Repeat", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    dayNames.forEachIndexed { index, name ->
                        val dayNum = index + 1
                        val isSelected = selectedDays.contains(dayNum)
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                .clickable {
                                    val newSet = selectedDays.toMutableSet()
                                    if (isSelected) {
                                        if (newSet.size > 1) newSet.remove(dayNum)
                                    } else {
                                        newSet.add(dayNum)
                                    }
                                    selectedDays = newSet
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(name, color = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                
                Spacer(modifier = Modifier.height(12.dp))
                
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TimePickerButton(
                        label = "Start",
                        time = startTime,
                        onClick = { showStartPicker = true },
                        modifier = Modifier.weight(1f)
                    )
                    TimePickerButton(
                        label = "End",
                        time = endTime,
                        onClick = { showEndPicker = true },
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                Text("Select Preset", style = MaterialTheme.typography.labelMedium)
                
                var expanded by remember { mutableStateOf(false) }
                Box {
                    val currentPreset = presets.find { it.id == presetId }?.name ?: "None"
                    OutlinedButton(
                        onClick = { expanded = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(currentPreset)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(text = { Text("None") }, onClick = { presetId = null; expanded = false })
                        presets.forEach { p ->
                            DropdownMenuItem(text = { Text(p.name) }, onClick = { presetId = p.id; expanded = false })
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                SettingRow(title = "Enable Blur Override", checked = blurEnabled, onCheckedChange = { blurEnabled = it })
                if (blurEnabled) {
                    Slider(value = blurRadius, onValueChange = { blurRadius = it }, valueRange = 0f..100f)
                }

                SettingRow(title = "Enable Dim Override", checked = dimEnabled, onCheckedChange = { dimEnabled = it })
                if (dimEnabled) {
                    Slider(value = dimIntensity, onValueChange = { dimIntensity = it }, valueRange = 0f..1f)
                }

                SettingRow(title = "Power Saver Mode", checked = lightModeEnabled, onCheckedChange = { lightModeEnabled = it })

                Spacer(modifier = Modifier.height(16.dp))
                Text("Color Filter Override", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                
                Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("NONE" to "Off", "GRAYSCALE" to "B&W", "DUOTONE" to "Duo", "TRITONE" to "Tri").forEach { (type, label) ->
                        FilterChip(
                            selected = filterType == type,
                            onClick = { filterType = type },
                            label = { Text(label, fontSize = 10.sp) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp)
                        )
                    }
                }

                if (filterType == "DUOTONE" || filterType == "TRITONE") {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Select Colors", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    
                    var showS1 by remember { mutableStateOf(false) }
                    var showS2 by remember { mutableStateOf(false) }
                    var showS3 by remember { mutableStateOf(false) }

                    if (showS1) ColorPickerDialog(initialColor = Color(filterColor1), onDismiss = { showS1 = false }, onColorSelected = { filterColor1 = it.toArgb(); showS1 = false })
                    if (showS2) ColorPickerDialog(initialColor = Color(filterColor2), onDismiss = { showS2 = false }, onColorSelected = { filterColor2 = it.toArgb(); showS2 = false })
                    if (showS3) ColorPickerDialog(initialColor = Color(filterColor3), onDismiss = { showS3 = false }, onColorSelected = { filterColor3 = it.toArgb(); showS3 = false })

                    Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(Color(filterColor1)).border(1.dp, Color.White.copy(alpha = 0.3f), CircleShape).clickable { showS1 = true })
                        if (filterType == "TRITONE") {
                            Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(Color(filterColor3)).border(1.dp, Color.White.copy(alpha = 0.3f), CircleShape).clickable { showS3 = true })
                        }
                        Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(Color(filterColor2)).border(1.dp, Color.White.copy(alpha = 0.3f), CircleShape).clickable { showS2 = true })
                        
                        Spacer(modifier = Modifier.weight(1f))
                        
                        // Mini Palettes inside Schedule
                        TextButton(onClick = { 
                            // Quick Cyberpunk Palette
                            filterColor1 = 0xFF1A1F2C.toInt()
                            filterColor2 = 0xFFD8B4FE.toInt()
                            filterColor3 = 0xFF6D28D9.toInt()
                        }) {
                            Text("Cyber", fontSize = 10.sp)
                        }
                    }

                    if (customPalettes.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Your Palettes", style = MaterialTheme.typography.labelSmall)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            items(customPalettes) { p ->
                                Box(
                                    modifier = Modifier
                                        .size(32.dp, 20.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable {
                                            filterColor1 = p.color1
                                            filterColor2 = p.color2
                                            p.color3?.let { filterColor3 = it }
                                        }
                                ) {
                                    Row(modifier = Modifier.fillMaxSize()) {
                                        Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(p.color1)))
                                        if (p.color3 != null) Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(p.color3)))
                                        Box(modifier = Modifier.weight(1f).fillMaxHeight().background(Color(p.color2)))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    ScheduleEntity(
                        id = schedule?.id ?: 0,
                        name = name.ifBlank { "Schedule" },
                        startTime = startTime,
                        endTime = endTime,
                        presetId = presetId,
                        blurEnabled = blurEnabled,
                        blurRadius = blurRadius,
                        dimEnabled = dimEnabled,
                        dimIntensity = dimIntensity,
                        lightModeEnabled = lightModeEnabled,
                        filterType = if (filterType == "NONE") null else filterType,
                        filterColor1 = if (filterType == "NONE") null else filterColor1,
                        filterColor2 = if (filterType == "NONE") null else filterColor2,
                        filterColor3 = if (filterType == "TRITONE") filterColor3 else null,
                        selectedDays = selectedDays.sorted().joinToString(","),
                        target = schedule?.target ?: "HOME"
                    )
                )
                onDismiss() // Automatically close dialog after saving
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )

    if (showStartPicker) {
        WheelTimePickerDialog(
            initialTime = startTime,
            onDismiss = { showStartPicker = false },
            onConfirm = { 
                startTime = it
                showStartPicker = false
            }
        )
    }

    if (showEndPicker) {
        WheelTimePickerDialog(
            initialTime = endTime,
            onDismiss = { showEndPicker = false },
            onConfirm = { 
                endTime = it
                showEndPicker = false
            }
        )
    }
}

@Composable
fun TimePickerButton(
    label: String,
    time: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        Surface(
            modifier = Modifier.fillMaxWidth().height(56.dp).clickable { onClick() },
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            color = Color.Transparent
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(time, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
fun WheelTimePickerDialog(
    initialTime: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val initialHour = initialTime.substringBefore(":").toIntOrNull() ?: 8
    val initialMinute = initialTime.substringAfter(":").toIntOrNull() ?: 0

    var selectedHour by remember { mutableIntStateOf(initialHour) }
    var selectedMinute by remember { mutableIntStateOf(initialMinute) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select Time", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
        text = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                WheelPicker(
                    count = 24,
                    initialIndex = initialHour,
                    onIndexSelected = { selectedHour = it },
                    label = "H",
                    modifier = Modifier.weight(1f)
                )
                Text(":", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(horizontal = 8.dp))
                WheelPicker(
                    count = 60,
                    initialIndex = initialMinute,
                    onIndexSelected = { selectedMinute = it },
                    label = "M",
                    modifier = Modifier.weight(1f)
                )
            }
        },
        confirmButton = {
            Button(onClick = { 
                val timeStr = String.format(Locale.getDefault(), "%02d:%02d", selectedHour, selectedMinute)
                onConfirm(timeStr) 
            }) { Text("Confirm") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun WheelPicker(
    count: Int,
    initialIndex: Int,
    onIndexSelected: (Int) -> Unit,
    label: String,
    modifier: Modifier = Modifier
) {
    val itemHeight = 50.dp // Fixed height for absolute predictability
    val visibleItems = 3   // Reduced to 3 for better focus and easier math
    
    // We want the target item to be exactly in the center (index 1 of 3)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (initialIndex + count * 100) - 1)
    
    // Force snapping to the middle of the container
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) {
            val layoutInfo = listState.layoutInfo
            // Since all items have exact fixed height, we don't need viewport math
            val firstVisibleIndex = listState.firstVisibleItemIndex
            val firstVisibleOffset = listState.firstVisibleItemScrollOffset
            
            // If the first item is more than half hidden, snap to the next one
            val finalIndex = if (firstVisibleOffset > 50) firstVisibleIndex + 1 else firstVisibleIndex
            
            listState.animateScrollToItem(finalIndex, 0)
            // The selected index is always "firstVisible + 1" to be in the center bar
            onIndexSelected((finalIndex + 1) % count)
        }
    }

    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .height(itemHeight * visibleItems)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            // Highlight background - Fixed at exactly the middle item position
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(itemHeight),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f))
            ) {}
            
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                flingBehavior = ScrollableDefaults.flingBehavior()
            ) {
                items(Int.MAX_VALUE) { index ->
                    val actualIndex = index % count
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(itemHeight),
                        contentAlignment = Alignment.Center
                    ) {
                        val isSelected = remember {
                            derivedStateOf {
                                // In a 3-item view, the selected one is at index 'firstVisible + 1'
                                index == listState.firstVisibleItemIndex + 1
                            }
                        }
                        
                        Text(
                            text = String.format(Locale.getDefault(), "%02d", actualIndex),
                            style = if (isSelected.value) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium,
                            color = if (isSelected.value) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                            fontWeight = if (isSelected.value) FontWeight.ExtraBold else FontWeight.Normal
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ColorPickerButton(
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable { onClick() },
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        color = Color.Transparent
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(color)
                    .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = String.format("#%06X", (0xFFFFFF and color.toArgb())),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            Icon(Icons.Default.ColorLens, null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
fun ColorPickerDialog(
    initialColor: Color,
    onDismiss: () -> Unit,
    onColorSelected: (Color) -> Unit
) {
    val hsv = remember { 
        val arr = FloatArray(3)
        android.graphics.Color.colorToHSV(initialColor.toArgb(), arr)
        arr
    }
    
    var hue by remember { mutableFloatStateOf(hsv[0]) }
    var saturation by remember { mutableFloatStateOf(hsv[1]) }
    var value by remember { mutableFloatStateOf(hsv[2]) }

    val currentColor = remember(hue, saturation, value) {
        Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, saturation, value)))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        confirmButton = {
            Button(onClick = { onColorSelected(currentColor) }, modifier = Modifier.padding(end = 16.dp, bottom = 16.dp)) { Text("Select") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.padding(bottom = 16.dp)) { Text("Cancel") }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Pick Color", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(16.dp))

                // 1. Photoshop-style Saturation/Value Box
                Box(
                    modifier = Modifier
                        .size(240.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .pointerInput(hue) {
                            detectTapGestures { offset ->
                                saturation = (offset.x / size.width).coerceIn(0f, 1f)
                                value = (1f - (offset.y / size.height)).coerceIn(0f, 1f)
                            }
                        }
                        .pointerInput(hue) {
                            detectTransformGestures { _, pan, _, _ ->
                                saturation = (saturation + pan.x / size.width).coerceIn(0f, 1f)
                                value = (value - pan.y / size.height).coerceIn(0f, 1f)
                            }
                        }
                ) {
                    // Base color (Hue)
                    val baseColor = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, 1f, 1f)))
                    Box(modifier = Modifier.fillMaxSize().background(baseColor))
                    
                    // Horizontal White Gradient (Saturation)
                    Box(modifier = Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color.White, Color.Transparent))))
                    
                    // Vertical Black Gradient (Value/Brightness)
                    Box(modifier = Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black))))
                    
                    // Selection Cursor (Photoshop Circle)
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cursorX = saturation * size.width
                        val cursorY = (1f - value) * size.height
                        drawCircle(
                            color = if (value > 0.5f) Color.Black else Color.White,
                            radius = 8.dp.toPx(),
                            center = Offset(cursorX, cursorY),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx())
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // 2. Hue Bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)
                            )
                        )
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                hue = (offset.x / size.width * 360f).coerceIn(0f, 360f)
                            }
                        }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, _, _ ->
                                hue = (hue + (pan.x / size.width * 360f)).coerceIn(0f, 360f)
                            }
                        }
                ) {
                    // Hue Cursor
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cursorX = (hue / 360f) * size.width
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(cursorX - 2.dp.toPx(), 0f),
                            size = androidx.compose.ui.geometry.Size(4.dp.toPx(), size.height),
                            style = androidx.compose.ui.graphics.drawscope.Fill
                        )
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(cursorX - 2.dp.toPx(), 0f),
                            size = androidx.compose.ui.geometry.Size(4.dp.toPx(), size.height),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx())
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // 3. Final Result & Hex Input
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(currentColor)
                            .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    
                    var hexInput by remember(currentColor) { 
                        mutableStateOf(String.format("%06X", (0xFFFFFF and currentColor.toArgb()))) 
                    }
                    
                    OutlinedTextField(
                        value = hexInput,
                        onValueChange = { input ->
                            val clean = input.replace("#", "").uppercase().take(6)
                            hexInput = clean
                            if (clean.length == 6) {
                                try {
                                    val parsed = android.graphics.Color.parseColor("#$clean")
                                    val newHsv = FloatArray(3)
                                    android.graphics.Color.colorToHSV(parsed, newHsv)
                                    hue = newHsv[0]
                                    saturation = newHsv[1]
                                    value = newHsv[2]
                                } catch (e: Exception) {}
                            }
                        },
                        prefix = { Text("#") },
                        label = { Text("HEX Code", fontSize = 10.sp) },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
            }
        }
    )
}

private fun triggerLiveWallpaperSelection(context: Context, serviceClass: Class<*> = MultiWallpaperHomeService::class.java) {
    Log.d("MultiWallpaper", "MainActivity trigger selection: ${serviceClass.simpleName}")
    try {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply { 
            putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(context.packageName, serviceClass.name))
        }
        context.startActivity(intent)
    } catch (e: Exception) { 
        Log.e("MultiWallpaper", "MainActivity selection error", e)
        try { 
            context.startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)) 
        } catch (e2: Exception) {} 
    }
}

private fun saveMediaToGallery(context: Context, mediaUri: Uri, displayName: String, isVideo: Boolean = false) {
    try {
        val resolver = context.contentResolver
        val defaultExt = if (isVideo) ".mp4" else ".jpg"
        val name = if (displayName.contains(".")) displayName else "$displayName$defaultExt"
        val mimeType = if (isVideo) "video/mp4" else "image/jpeg"
        val relativeDir = if (isVideo) Environment.DIRECTORY_MOVIES + "/MultiWallpaper" else Environment.DIRECTORY_PICTURES + "/MultiWallpaper"
        val collection = if (isVideo) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "MW_$name")
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values)
        if (uri != null) {
            resolver.openInputStream(mediaUri)?.use { input -> resolver.openOutputStream(uri)?.use { output -> input.copyTo(output) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0); resolver.update(uri, values, null, null)
            }
            Toast.makeText(context, "Saved!", Toast.LENGTH_SHORT).show()
        }
    } catch (e: Exception) {}
}

private fun saveImageToGallery(context: Context, imageUri: Uri, displayName: String) {
    saveMediaToGallery(context, imageUri, displayName, isVideo = false)
}

private fun openFileLocation(context: Context, img: WallpaperImg) {
    val uriStr = img.folderUriString.ifEmpty { img.uriString }
    val parsedUri = Uri.parse(uriStr)
    val folderPath = if (parsedUri.scheme == "file") parsedUri.path ?: "" else Uri.decode(uriStr)

    // Automatically copy folder path to clipboard as a guarantee
    try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("Folder Location", folderPath)
        clipboard?.setPrimaryClip(clip)
    } catch (_: Exception) {}

    val relPath = when {
        folderPath.contains("/storage/emulated/0/") -> folderPath.substringAfter("/storage/emulated/0/").trimStart('/')
        folderPath.contains("/sdcard/") -> folderPath.substringAfter("/sdcard/").trimStart('/')
        else -> ""
    }

    // Relax VM strict mode for file:// URIs
    try {
        val m = android.os.StrictMode::class.java.getMethod("disableDeathOnFileUriExposure")
        m.invoke(null)
    } catch (_: Exception) {
        val builder = android.os.StrictMode.VmPolicy.Builder()
        android.os.StrictMode.setVmPolicy(builder.build())
    }

    // Method 1: If it's a file:// path on local storage
    if (parsedUri.scheme == "file") {
        // Try DocumentsUI for primary storage
        if (relPath.isNotEmpty()) {
            try {
                val docUri = android.provider.DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:$relPath"
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(docUri, "vnd.android.document/directory")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            } catch (_: Exception) {}

            try {
                val rootUri = android.provider.DocumentsContract.buildRootUri("com.android.externalstorage.documents", "primary")
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(rootUri, "vnd.android.document/root")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            } catch (_: Exception) {}
        }

        val targetFile = java.io.File(folderPath)
        val targetFolder = if (targetFile.isDirectory) targetFile else targetFile.parentFile ?: targetFile

        // Try Samsung My Files custom intent
        try {
            val samsungIntent = Intent("samsung.myfiles.intent.action.VIEW").apply {
                putExtra("samsung.myfiles.intent.extra.START_PATH", targetFolder.absolutePath)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(samsungIntent)
            return
        } catch (_: Exception) {}

        // Try direct folder intent (ZArchiver, Mi File Manager, Solid Explorer, etc.)
        val folderUri = Uri.fromFile(targetFolder)
        val folderIntents = listOf(
            Intent(Intent.ACTION_VIEW).apply { setDataAndType(folderUri, "resource/folder") },
            Intent(Intent.ACTION_VIEW).apply { setDataAndType(folderUri, "vnd.android.document/directory") },
            Intent(Intent.ACTION_VIEW).apply { setDataAndType(folderUri, "*/*") }
        )

        for (intent in folderIntents) {
            try {
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Exception) {}
        }
    } else {
        // Method 2: SAF tree URI
        try {
            val docId = try {
                android.provider.DocumentsContract.getTreeDocumentId(parsedUri)
            } catch (_: Exception) {
                null
            }
            val targetUri = if (docId != null) {
                android.provider.DocumentsContract.buildDocumentUriUsingTree(parsedUri, docId)
            } else {
                parsedUri
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return
        } catch (_: Exception) {}
    }

    // Method 3: Launch installed file manager app directly
    val fileManagerPackages = listOf(
        "com.google.android.apps.nbu.files",
        "com.google.android.documentsui",
        "com.android.documentsui",
        "com.sec.android.app.myfiles",
        "com.mi.android.globalFileexplorer",
        "com.android.fileexplorer",
        "com.coloros.filemanager",
        "com.vivo.FileManager",
        "pl.solidexplorer2",
        "ru.zdevs.zarchiver",
        "com.cxinventor.file.explorer",
        "bin.mt.plus"
    )
    for (pkg in fileManagerPackages) {
        try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                Toast.makeText(context, "Opening File Manager (path copied)", Toast.LENGTH_SHORT).show()
                return
            }
        } catch (_: Exception) {}
    }

    // Method 4: Fallback open the file itself with system viewer chooser
    try {
        val fileUri = Uri.parse(img.uriString)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(fileUri, if (img.isVideo) "video/*" else "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, "Open with...")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
        return
    } catch (_: Exception) {}

    Toast.makeText(context, "Folder path copied to clipboard", Toast.LENGTH_SHORT).show()
}

private fun openFileDirectly(context: Context, img: WallpaperImg) {
    try {
        val m = android.os.StrictMode::class.java.getMethod("disableDeathOnFileUriExposure")
        m.invoke(null)
    } catch (_: Exception) {
        val builder = android.os.StrictMode.VmPolicy.Builder()
        android.os.StrictMode.setVmPolicy(builder.build())
    }

    try {
        val fileUri = Uri.parse(img.uriString)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(fileUri, if (img.isVideo) "video/*" else "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, "Open file with...")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    } catch (e: Exception) {
        Toast.makeText(context, "Unable to open file: ${e.message}", Toast.LENGTH_SHORT).show()
    }
}

