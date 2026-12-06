package gustian.multiwallpaper.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import gustian.multiwallpaper.SmartCropEngine
import gustian.multiwallpaper.data.*
import gustian.multiwallpaper.MediaModeWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger

enum class SettingTarget { HOME, LOCK }

class HomeViewModel(application: Application) : AndroidViewModel(application) {
    private val db = AppDatabase.getDatabase(application)
    private val folderDao = db.folderDao()
    private val favoriteDao = db.favoriteDao()
    private val presetDao = db.presetDao()
    private val scannedImageDao = db.scannedImageDao()
    private val blacklistedDao = db.blacklistedDao()
    private val historyDao = db.rotationHistoryDao()
    private val scheduleDao = db.scheduleDao()
    private val presetMutex = Mutex()
    private val customPaletteDao = db.customPaletteDao()
    private val focalPointDao = db.focalPointDao()

    private val _settingsTarget = MutableStateFlow(SettingTarget.HOME)
    val settingsTarget = _settingsTarget.asStateFlow()

    private var currentPrefs: android.content.SharedPreferences? = application.getSharedPreferences("multi_wallpaper_prefs", Context.MODE_PRIVATE)

    val folders: StateFlow<List<FolderEntity>> = settingsTarget.flatMapLatest { target ->
        folderDao.getAllFolders(target.name)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favorites: StateFlow<List<FavoriteImageEntity>> = settingsTarget.flatMapLatest { target ->
        favoriteDao.getAllFavorites(target.name)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val presets: StateFlow<List<PresetEntity>> = settingsTarget.flatMapLatest { target ->
        presetDao.getAllPresets(target.name)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val schedules: StateFlow<List<ScheduleEntity>> = settingsTarget.flatMapLatest { target ->
        scheduleDao.getAllSchedules(target.name)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val blacklisted: StateFlow<List<BlacklistedImageEntity>> = blacklistedDao.getAllBlacklisted()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val focalPointsMap: StateFlow<Map<String, FocalPointEntity>> = focalPointDao.getAllEntitiesFlow()
        .map { list -> list.associateBy { it.uriString } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val _aiPreScanState = MutableStateFlow(AiPreScanState())
    val aiPreScanState: StateFlow<AiPreScanState> = _aiPreScanState.asStateFlow()
    private var aiPreScanJob: Job? = null

    private val _scannedImages = MutableStateFlow<List<WallpaperImg>>(emptyList())
    val scannedImages: StateFlow<List<WallpaperImg>> = _scannedImages.asStateFlow()

    val folderStatsMap: StateFlow<Map<String, FolderStats>> = combine(
        folders,
        scannedImages
    ) { folderList, images ->
        val byFolder = HashMap<String, FolderBucket>()
        var totalPhotos = 0
        var totalVideos = 0
        for (img in images) {
            if (img.isVideo) totalVideos++ else totalPhotos++
            val bucket = byFolder.getOrPut(img.folderUriString) { FolderBucket(firstUri = img.uriString) }
            if (img.isVideo) bucket.videos++ else bucket.photos++
        }
        val result = HashMap<String, FolderStats>(folderList.size + 1)
        result["__TOTAL__"] = FolderStats(totalPhotos, totalVideos, images.firstOrNull()?.uriString)
        for (f in folderList) {
            val fUri = f.uriString
            val exact = byFolder[fUri]
            var photos = 0
            var videos = 0
            var previewUri = exact?.firstUri
            for ((subUri, bucket) in byFolder) {
                if (subUri == fUri || subUri.startsWith(fUri)) {
                    photos += bucket.photos
                    videos += bucket.videos
                    if (previewUri == null) previewUri = bucket.firstUri
                }
            }
            result[fUri] = FolderStats(photos, videos, previewUri)
        }
        result
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _selectedFolderIds = MutableStateFlow<Set<Int>>(emptySet())
    val selectedFolderIds = _selectedFolderIds.asStateFlow()

    private val _selectedGalleryUris = MutableStateFlow<Set<String>>(emptySet())
    val selectedGalleryUris = _selectedGalleryUris.asStateFlow()

    // Settings States
    private val _intervalSeconds = MutableStateFlow(60f)
    val intervalSeconds = _intervalSeconds.asStateFlow()

    private val _serviceEnabled = MutableStateFlow(true)
    val serviceEnabled = _serviceEnabled.asStateFlow()

    private val _useFavoritesOnly = MutableStateFlow(false)
    val useFavoritesOnly = _useFavoritesOnly.asStateFlow()

    private val _transitionType = MutableStateFlow("slide")
    val transitionType = _transitionType.asStateFlow()

    private val _mediaMode = MutableStateFlow("PHOTO_ONLY") // "PHOTO_ONLY", "VIDEO_ONLY"
    val mediaMode = _mediaMode.asStateFlow()

    private val _videoSoundEnabled = MutableStateFlow(false)
    val videoSoundEnabled = _videoSoundEnabled.asStateFlow()

    private val _doubleTapEnabled = MutableStateFlow(true)
    val doubleTapEnabled = _doubleTapEnabled.asStateFlow()

    private val _fadeSpeed = MutableStateFlow(15)
    val fadeSpeed = _fadeSpeed.asStateFlow()

    private val _parallaxEnabled = MutableStateFlow(false)
    val parallaxEnabled = _parallaxEnabled.asStateFlow()

    private val _parallaxStrength = MutableStateFlow(0.5f)
    val parallaxStrength = _parallaxStrength.asStateFlow()

    private val _shakeEnabled = MutableStateFlow(false)
    val shakeEnabled = _shakeEnabled.asStateFlow()

    private val _shakeSensitivity = MutableStateFlow(0.9f)
    val shakeSensitivity = _shakeSensitivity.asStateFlow()

    private val _smartCropEnabled = MutableStateFlow(true)
    val smartCropEnabled = _smartCropEnabled.asStateFlow()

    private val _lightModeEnabled = MutableStateFlow(false)
    val lightModeEnabled = _lightModeEnabled.asStateFlow()

    private val _materialYouColorsEnabled = MutableStateFlow(false)
    val materialYouColorsEnabled = _materialYouColorsEnabled.asStateFlow()

    private val _wallpaperQuality = MutableStateFlow("NORMAL")
    val wallpaperQuality = _wallpaperQuality.asStateFlow()

    private val _aiAdvancedEnabled = MutableStateFlow(false)
    val aiAdvancedEnabled = _aiAdvancedEnabled.asStateFlow()

    private val _aiZoomSlack = MutableStateFlow(1.45f)
    val aiZoomSlack = _aiZoomSlack.asStateFlow()

    private val _aiSensitivityX = MutableStateFlow(0.9f)
    val aiSensitivityX = _aiSensitivityX.asStateFlow()

    private val _aiSensitivityY = MutableStateFlow(0.4f)
    val aiSensitivityY = _aiSensitivityY.asStateFlow()

    private val _gallerySortType = MutableStateFlow("NAME")
    val gallerySortType = _gallerySortType.asStateFlow()

    private val _gallerySortOrder = MutableStateFlow("DESC")
    val gallerySortOrder = _gallerySortOrder.asStateFlow()

    private val _galleryMediaFilter = MutableStateFlow("ALL") // "ALL", "PHOTO", "VIDEO"
    val galleryMediaFilter = _galleryMediaFilter.asStateFlow()

    private val _webtoonViewMode = MutableStateFlow(false)
    val webtoonViewMode = _webtoonViewMode.asStateFlow()

    private val _selectedGalleryFolderUris = MutableStateFlow<Set<String>>(emptySet())
    val selectedGalleryFolderUris = _selectedGalleryFolderUris.asStateFlow()

    private val _gallerySearchQuery = MutableStateFlow("")
    val gallerySearchQuery = _gallerySearchQuery.asStateFlow()

    @OptIn(FlowPreview::class)
    val debouncedSearchQuery = gallerySearchQuery
        .debounce(400)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    private val _isGalleryLoading = MutableStateFlow(true)
    val isGalleryLoading: StateFlow<Boolean> = _isGalleryLoading.asStateFlow()
    @Volatile private var hasLoadedScannedFromDb = false

    val groupedGalleryImages: StateFlow<List<Pair<String, List<WallpaperImg>>>> = combine(
        scannedImages,
        gallerySortType,
        gallerySortOrder,
        debouncedSearchQuery,
        galleryMediaFilter
    ) { images, sortType, sortOrder, query, mediaFilter ->
        _isGalleryLoading.value = true
        val folderNames = HashMap<String, String>()
        fun resolveFolderName(uriStr: String): String = folderNames.getOrPut(uriStr) {
            try {
                val uri = Uri.parse(uriStr)
                if (uri.scheme == "file") java.io.File(uri.path ?: "").name
                else Uri.decode(uriStr).split("/").lastOrNull { it.isNotBlank() } ?: "Folder"
            } catch (_: Exception) { "Folder" }
        }

        val byMedia = when (mediaFilter) {
            "PHOTO" -> images.filter { !it.isVideo }
            "VIDEO" -> images.filter { it.isVideo }
            else -> images
        }
        val filtered = if (query.isBlank()) byMedia
        else {
            val q = query.trim()
            byMedia.filter { img ->
                img.displayName.contains(q, ignoreCase = true) ||
                    resolveFolderName(img.folderUriString).contains(q, ignoreCase = true)
            }
        }

        val groups = filtered.groupBy { it.folderUriString }
        val sortedList = when (sortType) {
            "NAME" -> {
                groups.keys.forEach { resolveFolderName(it) }
                groups.entries.toList().let { list ->
                    if (sortOrder == "DESC") list.sortedByDescending { folderNames[it.key] ?: "" }
                    else list.sortedBy { folderNames[it.key] ?: "" }
                }
            }
            "DATE" -> groups.entries.toList().let { list ->
                if (sortOrder == "DESC") list.sortedByDescending { it.value.maxOfOrNull { img -> img.date } ?: 0L }
                else list.sortedBy { it.value.maxOfOrNull { img -> img.date } ?: 0L }
            }
            "STAR" -> groups.entries.toList().let { list ->
                if (sortOrder == "DESC") list.sortedByDescending { it.value.any { img -> img.isFavorite } }
                else list.sortedBy { it.value.any { img -> img.isFavorite } }
            }
            else -> groups.entries.toList()
        }
        val result = sortedList.map { it.key to it.value }
        if (hasLoadedScannedFromDb) {
            _isGalleryLoading.value = false
        }
        result
    }.flowOn(Dispatchers.Default)
     .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _activePresetName = MutableStateFlow<String?>(null)
    val activePresetName = _activePresetName.asStateFlow()

    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == "active_preset_name") {
            _activePresetName.value = prefs.getString("active_preset_name", null)
        }
    }

    private val _isLoadingPreset = MutableStateFlow(false)
    val isLoadingPreset = _isLoadingPreset.asStateFlow()

    private val _pendingGalleryJump = MutableStateFlow<WallpaperImg?>(null)
    val pendingGalleryJump = _pendingGalleryJump.asStateFlow()

    fun requestOpenInGallery(img: WallpaperImg) {
        if (_gallerySearchQuery.value.isNotEmpty()) {
            _gallerySearchQuery.value = ""
        }
        val currentMediaFilter = _galleryMediaFilter.value
        if ((currentMediaFilter == "PHOTO" && img.isVideo) || (currentMediaFilter == "VIDEO" && !img.isVideo)) {
            setGalleryMediaFilter("ALL")
        }
        _pendingGalleryJump.value = img
    }

    fun clearPendingGalleryJump() {
        _pendingGalleryJump.value = null
    }

    private val _blurRadius = MutableStateFlow(0f)
    val blurRadius = _blurRadius.asStateFlow()

    private val _dimIntensity = MutableStateFlow(0f)
    val dimIntensity = _dimIntensity.asStateFlow()

    private val _blurEnabled = MutableStateFlow(false)
    val blurEnabled = _blurEnabled.asStateFlow()

    private val _dimEnabled = MutableStateFlow(false)
    val dimEnabled = _dimEnabled.asStateFlow()

    private val _subjectFocusEnabled = MutableStateFlow(false)
    val subjectFocusEnabled = _subjectFocusEnabled.asStateFlow()

    private val _subjectFocusSmoothing = MutableStateFlow(0.5f)
    val subjectFocusSmoothing = _subjectFocusSmoothing.asStateFlow()

    private val _vignetteModeEnabled = MutableStateFlow(false)
    val vignetteModeEnabled = _vignetteModeEnabled.asStateFlow()

    private val _vignetteSharpness = MutableStateFlow(0.5f)
    val vignetteSharpness = _vignetteSharpness.asStateFlow()

    private val _vignetteWidth = MutableStateFlow(0.2f)
    val vignetteWidth = _vignetteWidth.asStateFlow()

    private val _latestVersionInfo = MutableStateFlow<UpdateInfo?>(null)
    val latestVersionInfo = _latestVersionInfo.asStateFlow()

    private val _isCheckingUpdate = MutableStateFlow(false)
    val isCheckingUpdate = _isCheckingUpdate.asStateFlow()

    private val _updateMessage = MutableStateFlow<String?>(null)
    val updateMessage = _updateMessage.asStateFlow()

    private val _smartAdjacencyEnabled = MutableStateFlow(true)
    val smartAdjacencyEnabled = _smartAdjacencyEnabled.asStateFlow()

    private val _rotationSortOrder = MutableStateFlow("RANDOM")
    val rotationSortOrder = _rotationSortOrder.asStateFlow()

    private val _historyLimit = MutableStateFlow(150)
    val historyLimit = _historyLimit.asStateFlow()

    private val _autoLimitEnabled = MutableStateFlow(false)
    val autoLimitEnabled = _autoLimitEnabled.asStateFlow()

    val historyCount = settingsTarget.flatMapLatest { target ->
        historyDao.getHistoryCount(target.name)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    
    private val _manualFocalX = MutableStateFlow(0.5f)
    val manualFocalX = _manualFocalX.asStateFlow()

    private val _manualFocalY = MutableStateFlow(0.4f)
    val manualFocalY = _manualFocalY.asStateFlow()

    private val _manualPageCount = MutableStateFlow(0)
    val manualPageCount = _manualPageCount.asStateFlow()

    private val _panoramicScrollEnabled = MutableStateFlow(false)
    val panoramicScrollEnabled = _panoramicScrollEnabled.asStateFlow()

    private val _maxPanoramicSpan = MutableStateFlow(3)
    val maxPanoramicSpan = _maxPanoramicSpan.asStateFlow()

    private val _smartPanoramaEnabled = MutableStateFlow(false)
    val smartPanoramaEnabled = _smartPanoramaEnabled.asStateFlow()

    private val _filterType = MutableStateFlow("NONE")
    val filterType = _filterType.asStateFlow()

    val customPalettes: StateFlow<List<CustomPaletteEntity>> = _filterType.flatMapLatest { type ->
        if (type == "DUOTONE" || type == "TRITONE") customPaletteDao.getPalettesByType(type)
        else flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _filterColor1 = MutableStateFlow(0xFF000000.toInt()) // Default Black
    val filterColor1 = _filterColor1.asStateFlow()

    private val _filterColor2 = MutableStateFlow(0xFFFFFFFF.toInt()) // Default White
    val filterColor2 = _filterColor2.asStateFlow()

    private val _filterColor3 = MutableStateFlow(0xFF808080.toInt()) // Default Gray (for Tritone Midtone)
    val filterColor3 = _filterColor3.asStateFlow()

    private val _historyList = MutableStateFlow<List<String>>(emptyList())
    val historyList: StateFlow<List<String>> = _historyList.asStateFlow()

    private val _isLoadingHistory = MutableStateFlow(false)
    val isLoadingHistory: StateFlow<Boolean> = _isLoadingHistory.asStateFlow()

    private var hasMoreHistory = true
    private var historyLoadJob: Job? = null
    private val savedHistoryScroll = mutableMapOf<SettingTarget, Pair<Int, Int>>()

    fun saveHistoryScrollPosition(target: SettingTarget, index: Int, offset: Int) {
        if (index >= 0) {
            savedHistoryScroll[target] = index to offset.coerceAtLeast(0)
        }
    }

    fun getSavedHistoryScrollPosition(target: SettingTarget): Pair<Int, Int> {
        return savedHistoryScroll[target] ?: (0 to 0)
    }

    fun resetAndLoadHistory(initialLimit: Int = 100) {
        historyLoadJob?.cancel()
        _isLoadingHistory.value = false
        _historyList.value = emptyList()
        hasMoreHistory = true
        loadMoreHistory(pageSize = initialLimit.coerceIn(100, 5000))
    }

    fun loadMoreHistory(pageSize: Int = 100) {
        if (_isLoadingHistory.value || !hasMoreHistory) return
        _isLoadingHistory.value = true
        
        var job: Job? = null
        job = viewModelScope.launch(Dispatchers.IO) {
            try {
                val targetName = _settingsTarget.value.name
                val currentSize = _historyList.value.size
                val limit = pageSize.coerceIn(100, 5000)
                val more = historyDao.getHistoryPaged(targetName, limit, currentSize)
                
                if (more.isNotEmpty()) {
                    val currentList = _historyList.value
                    val newUnique = if (currentList.isEmpty()) {
                        more
                    } else {
                        val existing = currentList.toHashSet()
                        more.filter { !existing.contains(it) }
                    }
                    _historyList.value = currentList + newUnique
                    hasMoreHistory = more.size == limit
                } else {
                    hasMoreHistory = false
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.e("HomeViewModel", "Error loading more history", e)
                hasMoreHistory = false
            } finally {
                if (historyLoadJob === job) {
                    _isLoadingHistory.value = false
                }
            }
        }
        historyLoadJob = job
    }

    fun hasMoreHistory(): Boolean = hasMoreHistory

    fun setSettingsTarget(target: SettingTarget) {
        currentPrefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        hasLoadedScannedFromDb = false
        _isGalleryLoading.value = true
        _settingsTarget.value = target
        val prefsName = if (target == SettingTarget.HOME) "multi_wallpaper_prefs" else "multi_wallpaper_prefs_lock"
        Log.d("MultiWallpaper", "ViewModel setSettingsTarget: $target using $prefsName")
        currentPrefs = getApplication<Application>().getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        currentPrefs?.registerOnSharedPreferenceChangeListener(prefsListener)
        loadSettings()
    }

    private fun loadSettings() {
        val prefs = currentPrefs ?: return
        _serviceEnabled.value = prefs.getBoolean("service_enabled", true)
        _activePresetName.value = prefs.getString("active_preset_name", null)
        _intervalSeconds.value = prefs.getFloat("interval_seconds", 60f)
        _useFavoritesOnly.value = prefs.getBoolean("use_favorites_only", false)
        _transitionType.value = prefs.getString("transition_type", "slide") ?: "slide"
        _doubleTapEnabled.value = prefs.getBoolean("double_tap_enabled", true)
        _fadeSpeed.value = prefs.getInt("fade_speed", 15)
        _parallaxEnabled.value = prefs.getBoolean("parallax_enabled", false)
        _parallaxStrength.value = prefs.getFloat("parallax_strength", 0.5f)
        _shakeEnabled.value = prefs.getBoolean("shake_enabled", false)
        _shakeSensitivity.value = prefs.getFloat("shake_sensitivity", 0.9f)
        _smartCropEnabled.value = prefs.getBoolean("smart_crop_enabled", true)
        _lightModeEnabled.value = prefs.getBoolean("light_mode_enabled", false)
        _materialYouColorsEnabled.value = prefs.getBoolean("material_you_colors_enabled", false)
        _wallpaperQuality.value = prefs.getString("wallpaper_quality", "NORMAL") ?: "NORMAL"
        _aiAdvancedEnabled.value = prefs.getBoolean("ai_advanced_enabled", false)
        _aiZoomSlack.value = prefs.getFloat("ai_zoom_slack", 1.45f)
        _aiSensitivityX.value = prefs.getFloat("ai_sensitivity_x", 0.9f)
        _aiSensitivityY.value = prefs.getFloat("ai_sensitivity_y", 0.4f)
        _gallerySortType.value = prefs.getString("gallery_sort_type", "NAME") ?: "NAME"
        _gallerySortOrder.value = prefs.getString("gallery_sort_order", "DESC") ?: "DESC"
        _galleryMediaFilter.value = prefs.getString("gallery_media_filter", "ALL") ?: "ALL"
        _webtoonViewMode.value = prefs.getBoolean("gallery_webtoon_mode", false)
        _blurRadius.value = prefs.getFloat("blur_radius", 0f)
        _dimIntensity.value = prefs.getFloat("dim_intensity", 0f)
        _blurEnabled.value = prefs.getBoolean("blur_enabled", false)
        _dimEnabled.value = prefs.getBoolean("dim_enabled", false)
        _subjectFocusEnabled.value = prefs.getBoolean("subject_focus_enabled", false)
        _subjectFocusSmoothing.value = prefs.getFloat("subject_focus_smoothing", 0.5f)
        _vignetteModeEnabled.value = prefs.getBoolean("vignette_mode_enabled", false)
        _vignetteSharpness.value = prefs.getFloat("vignette_sharpness", 0.5f)
        _vignetteWidth.value = prefs.getFloat("vignette_width", 0.2f)
        _smartAdjacencyEnabled.value = prefs.getBoolean("smart_adjacency_enabled", true)
        _rotationSortOrder.value = prefs.getString("rotation_sort_order", "RANDOM") ?: "RANDOM"
        _historyLimit.value = prefs.getInt("history_limit", 150)
        _autoLimitEnabled.value = prefs.getBoolean("auto_limit_enabled", false)
        _manualFocalX.value = prefs.getFloat("manual_focal_x", 0.5f)
        _manualFocalY.value = prefs.getFloat("manual_focal_y", 0.4f)
        _manualPageCount.value = prefs.getInt("manual_page_count", 0)
        _panoramicScrollEnabled.value = prefs.getBoolean("panoramic_scroll_enabled", false)
        _maxPanoramicSpan.value = prefs.getInt("max_panoramic_span", 3)
        _smartPanoramaEnabled.value = prefs.getBoolean("smart_panorama_enabled", false)
        _filterType.value = prefs.getString("filter_type", "NONE") ?: "NONE"
        _filterColor1.value = prefs.getInt("filter_color_1", 0xFF000000.toInt())
        _filterColor2.value = prefs.getInt("filter_color_2", 0xFFFFFFFF.toInt())
        _filterColor3.value = prefs.getInt("filter_color_3", 0xFF808080.toInt())
        val readMode = prefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
        _mediaMode.value = if (readMode == "BOTH") "PHOTO_ONLY" else readMode
        _videoSoundEnabled.value = prefs.getBoolean("video_sound_enabled", false)
        
        if (_autoLimitEnabled.value) {
            _historyLimit.value = _scannedImages.value.size.coerceAtLeast(150)
        }
    }

    fun copySettingsFromOther() {
        val otherPrefsName = if (_settingsTarget.value == SettingTarget.HOME) "multi_wallpaper_prefs_lock" else "multi_wallpaper_prefs"
        val otherPrefs = getApplication<Application>().getSharedPreferences(otherPrefsName, Context.MODE_PRIVATE)
        val current = currentPrefs ?: return
        
        current.edit().apply {
            putBoolean("service_enabled", otherPrefs.getBoolean("service_enabled", true))
            putFloat("interval_seconds", otherPrefs.getFloat("interval_seconds", 60f))
            putBoolean("use_favorites_only", otherPrefs.getBoolean("use_favorites_only", false))
            putString("transition_type", otherPrefs.getString("transition_type", "slide"))
            putString("media_mode", otherPrefs.getString("media_mode", "BOTH"))
            putBoolean("video_sound_enabled", otherPrefs.getBoolean("video_sound_enabled", false))
            putBoolean("double_tap_enabled", otherPrefs.getBoolean("double_tap_enabled", true))
            putInt("fade_speed", otherPrefs.getInt("fade_speed", 15))
            putBoolean("parallax_enabled", otherPrefs.getBoolean("parallax_enabled", false))
            putFloat("parallax_strength", otherPrefs.getFloat("parallax_strength", 0.5f))
            putBoolean("shake_enabled", otherPrefs.getBoolean("shake_enabled", false))
            putFloat("shake_sensitivity", otherPrefs.getFloat("shake_sensitivity", 0.9f))
            putBoolean("smart_crop_enabled", otherPrefs.getBoolean("smart_crop_enabled", true))
            putBoolean("light_mode_enabled", otherPrefs.getBoolean("light_mode_enabled", false))
            putString("wallpaper_quality", otherPrefs.getString("wallpaper_quality", "NORMAL"))
            putBoolean("ai_advanced_enabled", otherPrefs.getBoolean("ai_advanced_enabled", false))
            putFloat("ai_zoom_slack", otherPrefs.getFloat("ai_zoom_slack", 1.45f))
            putFloat("ai_sensitivity_x", otherPrefs.getFloat("ai_sensitivity_x", 0.9f))
            putFloat("ai_sensitivity_y", otherPrefs.getFloat("ai_sensitivity_y", 0.4f))
            putFloat("blur_radius", otherPrefs.getFloat("blur_radius", 0f))
            putFloat("dim_intensity", otherPrefs.getFloat("dim_intensity", 0f))
            putBoolean("blur_enabled", otherPrefs.getBoolean("blur_enabled", false))
            putBoolean("dim_enabled", otherPrefs.getBoolean("dim_enabled", false))
            putBoolean("subject_focus_enabled", otherPrefs.getBoolean("subject_focus_enabled", false))
            putFloat("subject_focus_smoothing", otherPrefs.getFloat("subject_focus_smoothing", 0.5f))
            putBoolean("vignette_mode_enabled", otherPrefs.getBoolean("vignette_mode_enabled", false))
            putFloat("vignette_sharpness", otherPrefs.getFloat("vignette_sharpness", 0.5f))
            putFloat("vignette_width", otherPrefs.getFloat("vignette_width", 0.2f))
            putBoolean("smart_adjacency_enabled", otherPrefs.getBoolean("smart_adjacency_enabled", true))
            putString("rotation_sort_order", otherPrefs.getString("rotation_sort_order", "RANDOM"))
            putInt("history_limit", otherPrefs.getInt("history_limit", 150))
            putBoolean("auto_limit_enabled", otherPrefs.getBoolean("auto_limit_enabled", false))
            putFloat("manual_focal_x", otherPrefs.getFloat("manual_focal_x", 0.5f))
            putFloat("manual_focal_y", otherPrefs.getFloat("manual_focal_y", 0.4f))
            putString("filter_type", otherPrefs.getString("filter_type", "NONE"))
            putInt("filter_color_1", otherPrefs.getInt("filter_color_1", 0xFF000000.toInt()))
            putInt("filter_color_2", otherPrefs.getInt("filter_color_2", 0xFFFFFFFF.toInt()))
            putInt("manual_page_count", otherPrefs.getInt("manual_page_count", 0))
            putBoolean("panoramic_scroll_enabled", otherPrefs.getBoolean("panoramic_scroll_enabled", false))
            putInt("max_panoramic_span", otherPrefs.getInt("max_panoramic_span", 3))
            putBoolean("smart_panorama_enabled", otherPrefs.getBoolean("smart_panorama_enabled", false))
            putBoolean("force_reload_trigger", true)
            apply()
        }
        loadSettings()
        Toast.makeText(getApplication(), "Settings copied from ${if (_settingsTarget.value == SettingTarget.HOME) "Lock" else "Home"}", Toast.LENGTH_SHORT).show()
    }

    fun setManualFocalPoint(x: Float, y: Float) {
        currentPrefs?.edit()
            ?.putFloat("manual_focal_x", x)
            ?.putFloat("manual_focal_y", y)
            ?.apply()
        _manualFocalX.value = x
        _manualFocalY.value = y
    }

    fun setManualPageCount(count: Int) {
        currentPrefs?.edit()
            ?.putInt("manual_page_count", count)
            ?.putBoolean("force_reload_trigger", true)
            ?.apply()
        _manualPageCount.value = count
    }

    fun setPanoramicScrollEnabled(enabled: Boolean) {
        currentPrefs?.edit()
            ?.putBoolean("panoramic_scroll_enabled", enabled)
            ?.putBoolean("force_reload_trigger", true)
            ?.apply()
        _panoramicScrollEnabled.value = enabled
    }

    fun setMaxPanoramicSpan(span: Int) {
        currentPrefs?.edit()
            ?.putInt("max_panoramic_span", span)
            ?.putBoolean("force_reload_trigger", true)
            ?.apply()
        _maxPanoramicSpan.value = span
    }

    fun setSmartPanoramaEnabled(enabled: Boolean) {
        currentPrefs?.edit()
            ?.putBoolean("smart_panorama_enabled", enabled)
            ?.putBoolean("force_reload_trigger", true)
            ?.apply()
        _smartPanoramaEnabled.value = enabled
    }

    private var scanJob: Job? = null
    private val _isUiVisible = MutableStateFlow(true)

    fun setUiVisible(visible: Boolean) {
        if (visible && _scannedImages.value.isEmpty()) {
            _isGalleryLoading.value = true
        }
        _isUiVisible.value = visible
    }

    init {
        loadSettings()
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            _isUiVisible.flatMapLatest { uiVisible ->
                if (!uiVisible) {
                    flowOf(null)
                } else {
                    settingsTarget.flatMapLatest { target ->
                        scannedImageDao.getAllImages(target.name)
                    }
                }
            }.conflate().collect { entities ->
                if (entities == null) return@collect
                val targetName = _settingsTarget.value.name
                val images = withContext(Dispatchers.Default) {
                    val favUris = withContext(Dispatchers.IO) {
                        favoriteDao.getAllFavoritesSync(targetName).map { it.uriString }.toSet()
                    }
                    entities.map {
                        WallpaperImg(
                            it.uriString,
                            it.folderUriString,
                            it.displayName,
                            favUris.contains(it.uriString),
                            it.dateModified,
                            it.focalX,
                            it.focalY,
                            it.isVideo
                        )
                    }
                }
                hasLoadedScannedFromDb = true
                _scannedImages.value = images
                if (images.isEmpty()) _isGalleryLoading.value = false
                if (currentPrefs?.getInt("total_scanned_count", -1) != images.size) {
                    currentPrefs?.edit()?.putInt("total_scanned_count", images.size)?.apply()
                }
                
                if (_autoLimitEnabled.value) {
                    _historyLimit.value = images.size.coerceAtLeast(150)
                }
            }
        }

        val knownFolderUrisByTarget = mutableMapOf<String, Set<String>>()
        viewModelScope.launch {
            @OptIn(FlowPreview::class)
            settingsTarget.flatMapLatest { target ->
                folderDao.getAllFolders(target.name).map { target.name to it }
            }.debounce(1500).collect { (targetName, folderList) ->
                val currentSet = folderList.map { it.uriString }.toSet()
                val prevSet = knownFolderUrisByTarget[targetName]
                knownFolderUrisByTarget[targetName] = currentSet
                val hasScannedRows = withContext(Dispatchers.IO) {
                    scannedImageDao.getImageCount(targetName, "BOTH") > 0
                }
                if (prevSet == null && hasScannedRows) {
                    // Initial app launch with existing DB cache: skip redundant 70k-file rescan
                    return@collect
                }
                if (prevSet != currentSet || !hasScannedRows) {
                    scanFolders()
                }
            }
        }
    }

    // File Explorer State
    private val _currentPath = MutableStateFlow<File?>(Environment.getExternalStorageDirectory())
    val currentPath = _currentPath.asStateFlow()

    private val _currentPathItems = MutableStateFlow<List<FileItem>>(emptyList())
    val currentPathItems = _currentPathItems.asStateFlow()

    private val _selectedFolders = MutableStateFlow<Set<Uri>>(emptySet())
    val selectedFolders = _selectedFolders.asStateFlow()

    private val _isAllSelected = MutableStateFlow(false)
    val isAllSelected = _isAllSelected.asStateFlow()

    fun navigateTo(directory: java.io.File) {
        _currentPath.value = directory
        refreshCurrentPath()
    }

    fun navigateBack(): Boolean {
        val parent = _currentPath.value?.parentFile
        val root = Environment.getExternalStorageDirectory()
        if (parent != null && parent.absolutePath.startsWith(root.absolutePath) && parent.absolutePath != root.parentFile?.absolutePath) {
            navigateTo(parent)
            return true
        }
        return false
    }

    fun refreshCurrentPath() {
        viewModelScope.launch(Dispatchers.IO) {
            val items = mutableListOf<FileItem>()
            try {
                val path = _currentPath.value ?: return@launch
                val files = path.listFiles()
                files?.forEach { file ->
                    if (file.isDirectory && !file.name.startsWith(".")) {
                        // Find a preview image for this folder
                        val previewUri = file.listFiles()?.firstOrNull {
                            val n = it.name.lowercase()
                            n.endsWith(".jpg") || n.endsWith(".png") || n.endsWith(".webp")
                        }?.let { Uri.fromFile(it) }

                        items.add(FileItem(file.name, Uri.fromFile(file), true, previewUri))
                    }
                }
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Failed to list files", e)
            }
            _currentPathItems.value = items.sortedBy { it.name }
            updateAllSelectedState()
        }
    }

    private fun updateAllSelectedState() {
        val currentItems = _currentPathItems.value
        if (currentItems.isEmpty()) {
            _isAllSelected.value = false
            return
        }
        _isAllSelected.value = currentItems.all { _selectedFolders.value.contains(it.uri) }
    }

    fun toggleSelectAll() {
        val newState = !_isAllSelected.value
        _isAllSelected.value = newState
        val currentItems = _currentPathItems.value
        val currentSelected = _selectedFolders.value.toMutableSet()

        if (newState) {
            currentItems.forEach { currentSelected.add(it.uri) }
        } else {
            currentItems.forEach { currentSelected.remove(it.uri) }
        }
        _selectedFolders.value = currentSelected
    }

    fun toggleFolderSelection(uri: Uri) {
        val current = _selectedFolders.value.toMutableSet()
        if (current.contains(uri)) current.remove(uri) else current.add(uri)
        _selectedFolders.value = current
        updateAllSelectedState()
    }

    fun toggleFolderIdSelection(id: Int) {
        val current = _selectedFolderIds.value.toMutableSet()
        if (current.contains(id)) current.remove(id) else current.add(id)
        _selectedFolderIds.value = current
    }

    fun clearFolderIdSelection() {
        _selectedFolderIds.value = emptySet()
    }

    fun toggleGalleryUriSelection(uri: String) {
        val current = _selectedGalleryUris.value.toMutableSet()
        if (current.contains(uri)) current.remove(uri) else current.add(uri)
        _selectedGalleryUris.value = current
    }

    fun clearGallerySelection() {
        _selectedGalleryUris.value = emptySet()
    }

    private suspend fun resolveFocalPoint(uriString: String, targetName: String): FocalPointProjection? {
        return focalPointDao.getFocalPoint(uriString)
            ?: scannedImageDao.getFocalPointAnyTarget(uriString, targetName)
            ?: favoriteDao.getFocalPointAnyTarget(uriString, targetName)
    }

    private suspend fun collectSyncedFocalMap(targetName: String): MutableMap<String, Pair<Float, Float>> {
        val focalMap = mutableMapOf<String, Pair<Float, Float>>()
        favoriteDao.getNonNullFocalPointsAllTargets(targetName).forEach { focal ->
            focalMap[focal.uriString] = focal.focalX to focal.focalY
        }
        scannedImageDao.getNonNullFocalPointsAllTargets(targetName).forEach { focal ->
            focalMap[focal.uriString] = focal.focalX to focal.focalY
        }
        focalPointDao.getAllFocalPointsSync().forEach { focal ->
            focalMap[focal.uriString] = focal.focalX to focal.focalY
        }
        return focalMap
    }

    fun addSelectedToFavorites() {
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            val uris = _selectedGalleryUris.value
            val images = _scannedImages.value.filter { uris.contains(it.uriString) }

            images.forEach { img ->
                if (!img.isFavorite) {
                    val cachedFocal = if (img.focalX == null || img.focalY == null) {
                        resolveFocalPoint(img.uriString, targetName)
                    } else null
                    favoriteDao.insertFavorite(
                        FavoriteImageEntity(
                            uriString = img.uriString,
                            folderUriString = img.folderUriString,
                            displayName = img.displayName,
                            target = targetName,
                            focalX = img.focalX ?: cachedFocal?.focalX,
                            focalY = img.focalY ?: cachedFocal?.focalY,
                            isVideo = img.isVideo
                        )
                    )
                }
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(getApplication(), "${images.size} items added to favorites", Toast.LENGTH_SHORT).show()
                clearGallerySelection()
                val updatedList = _scannedImages.value.map {
                    if (uris.contains(it.uriString)) it.copy(isFavorite = true) else it
                }
                _scannedImages.value = updatedList
            }
        }
    }

    fun toggleFavoriteFolder(folderUri: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            val folderImages = _scannedImages.value.filter { it.folderUriString == folderUri }
            val isCurrentlyFavorite = folderImages.any { it.isFavorite }

            if (isCurrentlyFavorite) {
                folderImages.forEach { favoriteDao.deleteFavoriteByUri(it.uriString, targetName) }
            } else {
                folderImages.forEach { img ->
                    val cachedFocal = if (img.focalX == null || img.focalY == null) {
                        resolveFocalPoint(img.uriString, targetName)
                    } else null
                    favoriteDao.insertFavorite(
                        FavoriteImageEntity(
                            uriString = img.uriString,
                            folderUriString = img.folderUriString,
                            displayName = img.displayName,
                            target = targetName,
                            focalX = img.focalX ?: cachedFocal?.focalX,
                            focalY = img.focalY ?: cachedFocal?.focalY,
                            isVideo = img.isVideo
                        )
                    )
                }
            }

            withContext(Dispatchers.Main) {
                val updatedList = _scannedImages.value.map {
                    if (it.folderUriString == folderUri) it.copy(isFavorite = !isCurrentlyFavorite) else it
                }
                _scannedImages.value = updatedList
            }
        }
    }

    fun confirmMultiSelect() {
        val uris = _selectedFolders.value.toList()
        if (uris.isNotEmpty()) {
            addFolders(uris)
            _selectedFolders.value = emptySet()
        }
    }

    fun setMediaMode(mode: String) {
        currentPrefs?.edit()?.putString("media_mode", mode)
            ?.putBoolean("force_reload_trigger", true)
            ?.apply()
        _mediaMode.value = mode
        if (mode == "VIDEO_ONLY" || mode == "BOTH") {
            scanFolders()
        }
        triggerReload()
        try {
            MediaModeWidget.updateAllWidgets(getApplication())
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Failed to update MediaModeWidget", e)
        }
    }

    fun setVideoSoundEnabled(enabled: Boolean) {
        currentPrefs?.edit()?.putBoolean("video_sound_enabled", enabled)?.apply()
        _videoSoundEnabled.value = enabled
        triggerReload()
    }

    fun setTransitionType(type: String) {
        currentPrefs?.edit()?.putString("transition_type", type)?.apply()
        _transitionType.value = type
    }

    fun setServiceEnabled(enabled: Boolean) {
        currentPrefs?.edit()?.putBoolean("service_enabled", enabled)?.apply()
        _serviceEnabled.value = enabled
    }

    fun setIntervalSeconds(seconds: Float) {
        val capped = seconds.coerceAtLeast(5f)
        currentPrefs?.edit()?.putFloat("interval_seconds", capped)?.apply()
        _intervalSeconds.value = capped
    }

    fun setUseFavoritesOnly(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("use_favorites_only", enable)
            ?.putBoolean("force_reload_trigger", true) // Force service to react
            ?.apply()
        _useFavoritesOnly.value = enable
    }

    fun setHistoryLimit(limit: Int) {
        if (!_autoLimitEnabled.value) {
            val cappedLimit = limit.coerceIn(10, 8000)
            currentPrefs?.edit()?.putInt("history_limit", cappedLimit)?.apply()
            _historyLimit.value = cappedLimit
        }
    }

    fun setAutoLimitEnabled(enabled: Boolean) {
        currentPrefs?.edit()?.putBoolean("auto_limit_enabled", enabled)?.apply()
        _autoLimitEnabled.value = enabled
        if (enabled) {
            _historyLimit.value = _scannedImages.value.size.coerceAtLeast(150)
        } else {
            val savedLimit = currentPrefs?.getInt("history_limit", 150) ?: 150
            _historyLimit.value = savedLimit
        }
    }

    fun removeFromHistory(uri: String) {
        _historyList.value = _historyList.value.filter { it != uri }
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            historyDao.deleteHistoryByUri(uri, targetName)
        }
    }

    fun removeMultipleFromHistory(uris: List<String>) {
        val uriSet = uris.toSet()
        _historyList.value = _historyList.value.filter { !uriSet.contains(it) }
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            historyDao.deleteMultipleHistoryByUri(uris, targetName)
        }
    }

    suspend fun getHistoryPaged(target: String, limit: Int, offset: Int): List<String> {
        return historyDao.getHistoryPaged(target, limit, offset)
    }

    fun setDoubleTapEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("double_tap_enabled", enable)?.apply()
        _doubleTapEnabled.value = enable
    }

    fun setFadeSpeed(speed: Int) {
        currentPrefs?.edit()?.putInt("fade_speed", speed)?.apply()
        _fadeSpeed.value = speed
    }

    fun setParallaxEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("parallax_enabled", enable)?.apply()
        _parallaxEnabled.value = enable
    }

    fun setParallaxStrength(strength: Float) {
        currentPrefs?.edit()?.putFloat("parallax_strength", strength)?.apply()
        _parallaxStrength.value = strength
    }

    fun setShakeEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("shake_enabled", enable)?.apply()
        _shakeEnabled.value = enable
    }

    fun setShakeSensitivity(value: Float) {
        currentPrefs?.edit()?.putFloat("shake_sensitivity", value)?.apply()
        _shakeSensitivity.value = value
    }

    fun setSmartCropEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("smart_crop_enabled", enable)?.apply()
        _smartCropEnabled.value = enable
    }

    fun setLightModeEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("light_mode_enabled", enable)?.apply()
        _lightModeEnabled.value = enable
    }

    fun setMaterialYouColorsEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("material_you_colors_enabled", enable)?.apply()
        _materialYouColorsEnabled.value = enable
    }

    fun setWallpaperQuality(quality: String) {
        currentPrefs?.edit()?.putString("wallpaper_quality", quality)?.apply()
        _wallpaperQuality.value = quality
    }

    fun setAiAdvancedEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("ai_advanced_enabled", enable)?.apply()
        _aiAdvancedEnabled.value = enable
    }

    fun setAiZoomSlack(value: Float) {
        currentPrefs?.edit()?.putFloat("ai_zoom_slack", value)?.apply()
        _aiZoomSlack.value = value
    }

    fun setAiSensitivityX(value: Float) {
        currentPrefs?.edit()?.putFloat("ai_sensitivity_x", value)?.apply()
        _aiSensitivityX.value = value
    }

    fun setAiSensitivityY(value: Float) {
        currentPrefs?.edit()?.putFloat("ai_sensitivity_y", value)?.apply()
        _aiSensitivityY.value = value
    }

    fun setBlurRadius(value: Float) {
        currentPrefs?.edit()?.putFloat("blur_radius", value)?.apply()
        _blurRadius.value = value
    }

    fun setDimIntensity(value: Float) {
        currentPrefs?.edit()?.putFloat("dim_intensity", value)?.apply()
        _dimIntensity.value = value
    }

    fun setBlurEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("blur_enabled", enable)?.apply()
        _blurEnabled.value = enable
    }

    fun setDimEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("dim_enabled", enable)?.apply()
        _dimEnabled.value = enable
    }

    fun setSmartAdjacencyEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("smart_adjacency_enabled", enable)?.apply()
        _smartAdjacencyEnabled.value = enable
        if (enable && _rotationSortOrder.value != "RANDOM") {
            setRotationSortOrder("RANDOM")
        }
    }

    fun setRotationSortOrder(order: String) {
        currentPrefs?.edit()?.putString("rotation_sort_order", order)?.apply()
        _rotationSortOrder.value = order
        if (order == "FOLDER" && _smartAdjacencyEnabled.value) {
            setSmartAdjacencyEnabled(false)
        }
    }

    fun setSubjectFocusEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("subject_focus_enabled", enable)?.apply()
        _subjectFocusEnabled.value = enable
        if (enable && _vignetteModeEnabled.value) {
            setVignetteModeEnabled(false)
        }
    }

    fun setVignetteModeEnabled(enable: Boolean) {
        currentPrefs?.edit()?.putBoolean("vignette_mode_enabled", enable)?.apply()
        _vignetteModeEnabled.value = enable
        if (enable && _subjectFocusEnabled.value) {
            setSubjectFocusEnabled(false)
        }
    }

    fun setVignetteSharpness(value: Float) {
        currentPrefs?.edit()?.putFloat("vignette_sharpness", value)?.apply()
        _vignetteSharpness.value = value
    }

    fun setVignetteWidth(value: Float) {
        currentPrefs?.edit()?.putFloat("vignette_width", value)?.apply()
        _vignetteWidth.value = value
    }

    fun setSubjectFocusSmoothing(value: Float) {
        currentPrefs?.edit()?.putFloat("subject_focus_smoothing", value)?.apply()
        _subjectFocusSmoothing.value = value
    }

    fun setFilterType(type: String) {
        currentPrefs?.edit()?.putString("filter_type", type)?.apply()
        _filterType.value = type
    }

    fun setFilterColor1(color: Int) {
        currentPrefs?.edit()?.putInt("filter_color_1", color)?.apply()
        _filterColor1.value = color
    }

    fun setFilterColor2(color: Int) {
        currentPrefs?.edit()?.putInt("filter_color_2", color)?.apply()
        _filterColor2.value = color
    }

    fun setFilterColor3(color: Int) {
        currentPrefs?.edit()?.putInt("filter_color_3", color)?.apply()
        _filterColor3.value = color
    }

    fun saveCustomPalette(name: String) {
        viewModelScope.launch {
            val type = _filterType.value
            if (type == "DUOTONE" || type == "TRITONE") {
                customPaletteDao.insertPalette(CustomPaletteEntity(
                    name = name,
                    color1 = _filterColor1.value,
                    color2 = _filterColor2.value,
                    color3 = if (type == "TRITONE") _filterColor3.value else null,
                    type = type
                ))
            }
        }
    }

    fun deleteCustomPalette(palette: CustomPaletteEntity) {
        viewModelScope.launch {
            customPaletteDao.deletePalette(palette)
        }
    }

    fun checkForUpdates() {
        viewModelScope.launch(Dispatchers.IO) {
            _isCheckingUpdate.value = true
            _updateMessage.value = null
            try {
                val url = java.net.URL("https://api.github.com/repos/Genesfi/multiwallpaper/releases/latest")
                val connection = url.openConnection() as java.net.HttpURLConnection
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
                
                if (connection.responseCode == 200) {
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = org.json.JSONObject(response)
                    val tagName = json.getString("tag_name")
                    val body = json.getString("body")
                    val htmlUrl = json.getString("html_url")
                    
                    // Normalize versions by removing EVERYTHING except numbers and dots
                    // This makes "v.1.1.0", "v1.1.0", and "1.1.0" all become "1.1.0"
                    fun normalize(v: String): String = v.replace(Regex("[^0-9.]"), "").trim('.')
                    
                    val currentVersion = normalize(gustian.multiwallpaper.BuildConfig.VERSION_NAME)
                    val latestVersionFromGit = normalize(tagName)

                    withContext(Dispatchers.Main) {
                        if (currentVersion == latestVersionFromGit) {
                            _updateMessage.value = "Your version is up to date (v${gustian.multiwallpaper.BuildConfig.VERSION_NAME})"
                        } else {
                            _latestVersionInfo.value = UpdateInfo(tagName, body, htmlUrl)
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        _updateMessage.value = "Unable to check updates (Server error)"
                    }
                }
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Failed to check for updates", e)
                withContext(Dispatchers.Main) {
                    _updateMessage.value = "Network error: ${e.message}"
                }
            } finally {
                _isCheckingUpdate.value = false
            }
        }
    }

    fun dismissUpdateDialog() {
        _latestVersionInfo.value = null
        _updateMessage.value = null
    }

    fun blacklistCurrentUri(uri: String, folderUri: String, displayName: String) {
        _historyList.value = _historyList.value.filter { it != uri }
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            blacklistedDao.insertBlacklist(BlacklistedImageEntity(uri, folderUri, displayName))
            favoriteDao.deleteFavoriteByUriSync(uri, targetName)
            scannedImageDao.deleteImageByUriSync(uri, targetName)
            historyDao.deleteHistoryByUri(uri, targetName)
        }
    }

    fun blacklistSelectedImages() {
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            val uris = _selectedGalleryUris.value
            val images = _scannedImages.value.filter { uris.contains(it.uriString) }

            images.forEach { img ->
                blacklistedDao.insertBlacklist(
                    BlacklistedImageEntity(
                        uriString = img.uriString,
                        folderUriString = img.folderUriString,
                        displayName = img.displayName
                    )
                )
                favoriteDao.deleteFavoriteByUriSync(img.uriString, targetName)
                scannedImageDao.deleteImageByUriSync(img.uriString, targetName)
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(getApplication(), "${images.size} items blacklisted", Toast.LENGTH_SHORT).show()
                clearGallerySelection()
            }
        }
    }

    fun restoreBlacklistedImage(entity: BlacklistedImageEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            blacklistedDao.deleteBlacklist(entity)
            // Trigger a re-scan in background but don't force a heavy service reload immediately
            scanFolders()
        }
    }

    suspend fun saveCurrentAsBackupPreset(targetName: String) {
        val currentFolders = folderDao.getAllFoldersSync(targetName).map { it.uriString }
        if (currentFolders.isEmpty()) return

        val currentFavs = favoriteDao.getAllFavoritesSync(targetName)
        val currentBlacklist = blacklistedDao.getAllBlacklistedSync()
        
        val moshi = com.squareup.moshi.Moshi.Builder().add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory()).build()
        
        val favType = com.squareup.moshi.Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java)
        val favAdapter = moshi.adapter<List<FavoriteImageEntity>>(favType)
        val favJson = favAdapter.toJson(currentFavs)

        val blType = com.squareup.moshi.Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
        val blAdapter = moshi.adapter<List<BlacklistedImageEntity>>(blType)
        val blJson = blAdapter.toJson(currentBlacklist)

        val currentImages = _scannedImages.value
        val imgCount = currentImages.count { !it.isVideo }
        val vidCount = currentImages.count { it.isVideo }

        val existingBackup = presetDao.getAllPresets(targetName).first().find { it.name == "System_AutoBackup" }
        
        if (existingBackup != null) {
            presetDao.updatePreset(existingBackup.copy(
                folderUris = currentFolders,
                favoriteData = favJson,
                blacklistData = blJson,
                imageCount = imgCount,
                videoCount = vidCount,
                createdTime = System.currentTimeMillis()
            ))
        } else {
            presetDao.insertPreset(PresetEntity(
                name = "System_AutoBackup",
                thumbnailUri = null,
                folderUris = currentFolders,
                favoriteData = favJson,
                blacklistData = blJson,
                target = targetName,
                imageCount = imgCount,
                videoCount = vidCount
            ))
        }
    }

    suspend fun saveCurrentAsPresetSuspend(name: String) = withContext(Dispatchers.IO) {
        val targetName = _settingsTarget.value.name
        val currentFolders = folderDao.getAllFoldersSync(targetName).map { it.uriString }
        val currentFavs = favoriteDao.getAllFavoritesSync(targetName)
        val currentBlacklist = blacklistedDao.getAllBlacklistedSync()
        val currentImages = _scannedImages.value
        val imgCount = currentImages.count { !it.isVideo }
        val vidCount = currentImages.count { it.isVideo }
        val thumb = currentFavs.firstOrNull()?.uriString ?: currentImages.firstOrNull()?.uriString

        val moshi = com.squareup.moshi.Moshi.Builder().add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory()).build()
        
        val favType = com.squareup.moshi.Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java)
        val favAdapter = moshi.adapter<List<FavoriteImageEntity>>(favType)
        val favJson = favAdapter.toJson(currentFavs)

        val blType = com.squareup.moshi.Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
        val blAdapter = moshi.adapter<List<BlacklistedImageEntity>>(blType)
        val blJson = blAdapter.toJson(currentBlacklist)

        val existingList = presetDao.getAllPresets(targetName).first()
        val existing = existingList.find { it.name.equals(name, ignoreCase = true) }
        if (existing != null) {
            val updated = existing.copy(
                thumbnailUri = thumb,
                folderUris = currentFolders,
                favoriteData = favJson,
                blacklistData = blJson,
                target = targetName,
                imageCount = imgCount,
                videoCount = vidCount,
                createdTime = System.currentTimeMillis()
            )
            presetDao.updatePreset(updated)
        } else {
            val preset = PresetEntity(
                name = name,
                thumbnailUri = thumb,
                folderUris = currentFolders,
                favoriteData = favJson,
                blacklistData = blJson,
                target = targetName,
                imageCount = imgCount,
                videoCount = vidCount
            )
            presetDao.insertPreset(preset)
        }
        _activePresetName.value = name
    }

    fun saveCurrentAsPreset(name: String) {
        viewModelScope.launch {
            presetMutex.withLock {
                saveCurrentAsPresetSuspend(name)
                currentPrefs?.edit()?.putString("active_preset_name", name)?.apply()
                _activePresetName.value = name
                gustian.multiwallpaper.PresetSwapWidget.updateAllWidgets(getApplication())
                triggerReload()
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(getApplication(), "Preset '$name' saved", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun updateActivePreset() {
        val name = _activePresetName.value ?: return
        saveCurrentAsPreset(name)
    }

    fun setGallerySortType(type: String) {
        currentPrefs?.edit()?.putString("gallery_sort_type", type)?.apply()
        _gallerySortType.value = type
    }

    fun setGallerySortOrder(order: String) {
        currentPrefs?.edit()?.putString("gallery_sort_order", order)?.apply()
        _gallerySortOrder.value = order
    }

    fun setGalleryMediaFilter(filter: String) {
        currentPrefs?.edit()?.putString("gallery_media_filter", filter)?.apply()
        _galleryMediaFilter.value = filter
    }

    fun setWebtoonViewMode(enabled: Boolean) {
        currentPrefs?.edit()?.putBoolean("gallery_webtoon_mode", enabled)?.apply()
        _webtoonViewMode.value = enabled
    }

    suspend fun detectSmartCropForImage(uriString: String, forceRefresh: Boolean = false): Pair<Float, Float>? {
        val targetName = _settingsTarget.value.name
        val focal = SmartCropEngine.detectFocalPointFromUri(
            uriString = uriString,
            targetName = targetName,
            context = getApplication(),
            scope = viewModelScope,
            forceRefresh = forceRefresh
        ) ?: return null
        if (forceRefresh) {
            broadcastFocalPointUpdated(uriString, focal.x, focal.y)
        }
        return focal.x to focal.y
    }

    fun updateManualFocalPoint(uriString: String, x: Float, y: Float) {
        val cx = x.coerceIn(0.05f, 0.95f)
        val cy = y.coerceIn(0.05f, 0.95f)
        viewModelScope.launch(Dispatchers.IO) {
            SmartCropEngine.saveManualFocalPoint(uriString, cx, cy, getApplication())
            broadcastFocalPointUpdated(uriString, cx, cy)
        }
    }

    fun startAiPreScan() {
        if (aiPreScanJob?.isActive == true) {
            Toast.makeText(getApplication(), "AI Pre-scan is already running", Toast.LENGTH_SHORT).show()
            return
        }
        aiPreScanJob = viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            val candidates = scannedImageDao.getAllImagesSync(targetName)
                .filter { !it.isVideo }
                .map { it.uriString }
                .distinct()

            if (candidates.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), "No photos found to scan", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            // Never overwrite existing AI results or manual pins (isManual = true)
            val existingUris = focalPointDao.getAllFocalPointsSync().map { it.uriString }.toSet()
            val pendingUris = candidates.filter { !existingUris.contains(it) }

            if (pendingUris.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        getApplication(),
                        "All ${candidates.size} photos already have AI/Pin coordinates",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            val total = pendingUris.size
            val counter = AtomicInteger(0)
            _aiPreScanState.value = AiPreScanState(isRunning = true, processed = 0, total = total)

            try {
                val semaphore = Semaphore(2)
                coroutineScope {
                    pendingUris.map { uriStr ->
                        async {
                            semaphore.withPermit {
                                yield()
                                SmartCropEngine.detectFocalPointFromUri(
                                    uriString = uriStr,
                                    targetName = targetName,
                                    context = getApplication(),
                                    scope = viewModelScope,
                                    forceRefresh = false,
                                    isBackground = true
                                )
                                val done = counter.incrementAndGet()
                                _aiPreScanState.value = AiPreScanState(
                                    isRunning = true,
                                    processed = done,
                                    total = total
                                )
                            }
                        }
                    }.awaitAll()
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        getApplication(),
                        "AI Pre-scan finished ($total photos)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e("HomeViewModel", "AI Pre-scan failed", e)
            } finally {
                _aiPreScanState.value = AiPreScanState()
            }
        }
    }

    fun cancelAiPreScan() {
        aiPreScanJob?.cancel()
        aiPreScanJob = null
        _aiPreScanState.value = AiPreScanState()
        Toast.makeText(getApplication(), "AI Pre-scan stopped", Toast.LENGTH_SHORT).show()
    }

    private fun broadcastFocalPointUpdated(uriString: String, x: Float, y: Float) {
        val app = getApplication<Application>()
        app.sendBroadcast(
            Intent("gustian.multiwallpaper.FOCAL_POINT_UPDATED").apply {
                setPackage(app.packageName)
                putExtra("uriString", uriString)
                putExtra("focalX", x)
                putExtra("focalY", y)
            }
        )
    }

    fun setGallerySearchQuery(query: String) {
        _gallerySearchQuery.value = query
    }

    fun toggleGalleryFolderSelection(uri: String) {
        val current = _selectedGalleryFolderUris.value.toMutableSet()
        if (current.contains(uri)) current.remove(uri) else current.add(uri)
        _selectedGalleryFolderUris.value = current
    }

    fun clearGalleryFolderSelection() {
        _selectedGalleryFolderUris.value = emptySet()
    }

    fun toggleFavoriteSelectedFolders() {
        viewModelScope.launch {
            val folderUris = _selectedGalleryFolderUris.value
            if (folderUris.isEmpty()) return@launch

            // Check if ANY image in these folders is NOT a favorite
            val allImagesInSelected = scannedImages.value.filter { folderUris.contains(it.folderUriString) }
            val allFav = allImagesInSelected.all { it.isFavorite }

            if (allFav) {
                // Unstar all in these folders
                allImagesInSelected.forEach { toggleFavorite(it) }
            } else {
                // Star all in these folders
                allImagesInSelected.filter { !it.isFavorite }.forEach { toggleFavorite(it) }
            }
            clearGalleryFolderSelection()
        }
    }

    fun loadPreset(preset: PresetEntity) {
        viewModelScope.launch {
            _isLoadingPreset.value = true
            try {
                presetMutex.withLock {
                    val targetName = _settingsTarget.value.name
                    // Auto-save current state to the PREVIOUS active preset before switching
                    _activePresetName.value?.let { activeName ->
                        saveCurrentAsPresetSuspend(activeName)
                    }

                    withContext(Dispatchers.IO) {
                        // Fetch latest preset row in case a concurrent save/CloudSync updated it
                        val activeTargetPreset = presetDao.getAllPresets(targetName).first()
                            .find { it.id == preset.id } ?: preset
                        currentPrefs?.edit()?.putString("active_preset_name", activeTargetPreset.name)?.apply()
                        _activePresetName.value = activeTargetPreset.name
                        val existingPresetFocalMap = collectSyncedFocalMap(targetName)

                        folderDao.deleteAllFolders(targetName)
                        favoriteDao.deleteAllFavorites(targetName)
                        // Preserve existing global blacklist and merge preset blacklist entries below

                        val folderEntities = activeTargetPreset.folderUris.map { uri ->
                            val name = try {
                                val u = Uri.parse(uri)
                                if (u.scheme == "file") java.io.File(u.path!!).name else Uri.decode(uri).split("/").lastOrNull() ?: "Folder"
                            } catch (e: Exception) { "Folder" }
                            FolderEntity(uriString = uri, displayName = name, target = targetName)
                        }
                        folderDao.insertFolders(folderEntities)

                        val moshi = com.squareup.moshi.Moshi.Builder().add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory()).build()

                        // Restore Favorites (preserving synced focal coordinates if already pinned/detected)
                        var favoriteCount = 0
                        try {
                            val favType = com.squareup.moshi.Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java)
                            val favAdapter = moshi.adapter<List<FavoriteImageEntity>>(favType)
                            val favs = favAdapter.fromJson(activeTargetPreset.favoriteData)

                            if (favs != null) {
                                val updatedFavs = favs.map { fav ->
                                    val knownFocal = existingPresetFocalMap[fav.uriString]
                                    fav.copy(
                                        target = targetName,
                                        focalX = knownFocal?.first ?: fav.focalX,
                                        focalY = knownFocal?.second ?: fav.focalY
                                    )
                                }
                                favoriteDao.insertFavorites(updatedFavs)
                                favoriteCount = favs.size
                            }
                        } catch (e: Exception) {
                            Log.e("HomeViewModel", "Error loading favorites from preset", e)
                        }

                        // Merge Blacklist from preset (preserving existing global blacklist entries)
                        try {
                            activeTargetPreset.blacklistData?.let { blJson ->
                                val blType = com.squareup.moshi.Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
                                val blAdapter = moshi.adapter<List<BlacklistedImageEntity>>(blType)
                                val bls = blAdapter.fromJson(blJson)
                                if (!bls.isNullOrEmpty()) {
                                    blacklistedDao.insertBlacklistAll(bls)
                                }
                            }
                        } catch (e: Exception) {
                            Log.e("HomeViewModel", "Error loading blacklist from preset", e)
                        }

                        // Auto-Fallback: If preset has no favorites, disable "Use Favorites Only"
                        if (favoriteCount == 0 && _useFavoritesOnly.value) {
                            setUseFavoritesOnly(false)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(getApplication(), "Favorites Only turned OFF (No favorites in preset)", Toast.LENGTH_SHORT).show()
                            }
                        }

                        // Re-scan to update cached images for the new preset folders
                        scanFoldersSync()
                    }
                    triggerReload()
                    gustian.multiwallpaper.PresetSwapWidget.updateAllWidgets(getApplication())
                }
            } finally {
                _isLoadingPreset.value = false
            }
        }
    }

    private enum class FileCheckResult { EXISTS, NOT_FOUND, ACCESS_DENIED }

    private suspend fun scanFoldersSync() {
        val targetName = _settingsTarget.value.name
        val foldersList = folderDao.getAllFoldersSync(targetName)
        val tempImages = mutableListOf<WallpaperImg>()

        // Preserve existing focal points across BOTH targets (HOME & LOCK) so rescanning never wipes AI Face coordinates
        val existingScanned = scannedImageDao.getAllImagesSync(targetName)
        val existingFocalMap = collectSyncedFocalMap(targetName)

        // Deep-Sync: Get all current entries to verify disk existence
        val favoriteEntities = favoriteDao.getAllFavoritesSync(targetName)

        val blacklistedEntities = blacklistedDao.getAllBlacklistedSync()

        val favoriteUris = mutableSetOf<String>()
        // NEVER auto-purge blacklist during folder scans (SAF permissions may be revoked on debug reinstall/restore)
        val blacklistedUris = blacklistedEntities.map { it.uriString }.toSet()

        // 1. Verify Favorites existence on disk (only delete if truly deleted, NOT on permission/SAF errors)
        favoriteEntities.forEach { fav ->
            when (verifyFileExistsDetailed(Uri.parse(fav.uriString))) {
                FileCheckResult.EXISTS, FileCheckResult.ACCESS_DENIED -> {
                    favoriteUris.add(fav.uriString)
                }
                FileCheckResult.NOT_FOUND -> {
                    favoriteDao.deleteFavoriteByUriSync(fav.uriString, targetName)
                    Log.d("HomeViewModel", "Deep-Sync: Removed deleted favorite: ${fav.displayName}")
                }
            }
        }

        var hadFolderAccessError = false
        for (folder in foldersList) {
            yield()
            try {
                val uri = Uri.parse(folder.uriString)
                if (uri.scheme == "file") {
                    val root = java.io.File(uri.path ?: "")
                    if (root.exists() && root.isDirectory) {
                        val children = root.listFiles()
                        if (children == null) {
                            hadFolderAccessError = true
                        } else {
                            scanRecursive(root, folder.uriString, tempImages, favoriteUris, blacklistedUris)
                        }
                    } else if (!hasFileStorageAccess()) {
                        hadFolderAccessError = true
                    }
                } else {
                    val ok = scanSafRecursive(uri, folder.uriString, tempImages, favoriteUris, blacklistedUris)
                    if (!ok) hadFolderAccessError = true
                }
            } catch (e: Exception) {
                hadFolderAccessError = true
                Log.e("HomeViewModel", "Scan error", e)
            }
        }

        yield()
        // If folders failed to scan due to missing SAF/storage permissions after reinstall/restore,
        // keep the existing cached scanned_images instead of wiping them to empty.
        if (tempImages.isEmpty() && foldersList.isNotEmpty() && hadFolderAccessError && existingScanned.isNotEmpty()) {
            Log.w("HomeViewModel", "Skipping scanned_images overwrite due to storage/SAF permission error")
            return
        }

        // Sync with Database Cache while preserving focalX & focalY
        scannedImageDao.deleteAllImages(targetName)
        scannedImageDao.insertImages(tempImages.map {
            val savedFocal = existingFocalMap[it.uriString]
            ScannedImageEntity(
                uriString = it.uriString,
                folderUriString = it.folderUriString,
                displayName = it.displayName,
                target = targetName,
                dateModified = it.date,
                focalX = savedFocal?.first ?: it.focalX,
                focalY = savedFocal?.second ?: it.focalY,
                isVideo = it.isVideo
            )
        })
    }

    private fun hasFileStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    private fun verifyFileExistsDetailed(uri: Uri): FileCheckResult {
        return try {
            if (uri.scheme == "file") {
                if (!hasFileStorageAccess()) return FileCheckResult.ACCESS_DENIED
                val f = java.io.File(uri.path ?: "")
                when {
                    f.exists() -> FileCheckResult.EXISTS
                    f.parentFile?.exists() == true && f.parentFile?.canRead() == true -> FileCheckResult.NOT_FOUND
                    else -> FileCheckResult.ACCESS_DENIED
                }
            } else {
                val pfd = getApplication<Application>().contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    pfd.close()
                    FileCheckResult.EXISTS
                } else {
                    FileCheckResult.ACCESS_DENIED
                }
            }
        } catch (_: FileNotFoundException) {
            FileCheckResult.NOT_FOUND
        } catch (_: SecurityException) {
            FileCheckResult.ACCESS_DENIED
        } catch (_: Exception) {
            FileCheckResult.ACCESS_DENIED
        }
    }

    suspend fun getPresetsJson(): String? = withContext(Dispatchers.IO) {
        try {
            val targetName = _settingsTarget.value.name
            val allPresets = presetDao.getAllPresets(targetName).first()
            val moshi = com.squareup.moshi.Moshi.Builder()
                .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
                .build()
            val type = com.squareup.moshi.Types.newParameterizedType(List::class.java, PresetEntity::class.java)
            moshi.adapter<List<PresetEntity>>(type).toJson(allPresets)
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Failed to generate presets JSON", e)
            null
        }
    }

    fun importPresets(json: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val targetName = _settingsTarget.value.name
                val moshi = com.squareup.moshi.Moshi.Builder()
                    .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
                    .build()
                val type = com.squareup.moshi.Types.newParameterizedType(List::class.java, PresetEntity::class.java)
                val imported = moshi.adapter<List<PresetEntity>>(type).fromJson(json)

                imported?.forEach {
                    presetDao.insertPreset(it.copy(id = 0, target = targetName))
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), "Imported ${imported?.size ?: 0} presets", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Import fail", e)
            }
        }
    }

    suspend fun getFullBackupJson(): String? = withContext(Dispatchers.IO) {
        try {
            val app = getApplication<Application>()
            val homePrefs = app.getSharedPreferences("multi_wallpaper_prefs", Context.MODE_PRIVATE)
            val lockPrefs = app.getSharedPreferences("multi_wallpaper_prefs_lock", Context.MODE_PRIVATE)
            
            val moshi = com.squareup.moshi.Moshi.Builder()
                .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
                .build()

            val folderListAdapter = moshi.adapter<List<FolderEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, FolderEntity::class.java))
            val favoriteListAdapter = moshi.adapter<List<FavoriteImageEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java))
            val presetListAdapter = moshi.adapter<List<PresetEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, PresetEntity::class.java))
            val scheduleListAdapter = moshi.adapter<List<ScheduleEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, ScheduleEntity::class.java))
            val scannedImageListAdapter = moshi.adapter<List<ScannedImageEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, ScannedImageEntity::class.java))
            val paletteListAdapter = moshi.adapter<List<CustomPaletteEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, CustomPaletteEntity::class.java))
            val blacklistedListAdapter = moshi.adapter<List<BlacklistedImageEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java))
            val focalPointListAdapter = moshi.adapter<List<FocalPointEntity>>(com.squareup.moshi.Types.newParameterizedType(List::class.java, FocalPointEntity::class.java))

            val root = org.json.JSONObject()
            root.put("backup_version", 2)
            root.put("timestamp", System.currentTimeMillis())

            suspend fun exportTarget(target: String, prefs: SharedPreferences): org.json.JSONObject {
                val obj = org.json.JSONObject()
                val settingsObj = org.json.JSONObject()
                prefs.all.forEach { (k, v) -> settingsObj.put(k, v ?: "") }
                obj.put("settings", settingsObj)
                obj.put("folders", org.json.JSONArray(folderListAdapter.toJson(folderDao.getAllFoldersSync(target))))
                obj.put("favorites", org.json.JSONArray(favoriteListAdapter.toJson(favoriteDao.getAllFavoritesSync(target))))
                obj.put("presets", org.json.JSONArray(presetListAdapter.toJson(presetDao.getAllPresets(target).first())))
                obj.put("schedules", org.json.JSONArray(scheduleListAdapter.toJson(scheduleDao.getAllSchedules(target).first())))
                obj.put("scanned_images", org.json.JSONArray(scannedImageListAdapter.toJson(scannedImageDao.getAllImagesSync(target))))
                return obj
            }

            root.put("home", exportTarget("HOME", homePrefs))
            root.put("lock", exportTarget("LOCK", lockPrefs))

            val globalObj = org.json.JSONObject()
            val palettes = customPaletteDao.getPalettesByType("DUOTONE").first() + 
                           customPaletteDao.getPalettesByType("TRITONE").first()
            val blacklisted = blacklistedDao.getAllBlacklistedSync()
            val focalPoints = focalPointDao.getAllEntitiesSync()
            globalObj.put("palettes", org.json.JSONArray(paletteListAdapter.toJson(palettes)))
            globalObj.put("blacklisted", org.json.JSONArray(blacklistedListAdapter.toJson(blacklisted)))
            globalObj.put("focal_points", org.json.JSONArray(focalPointListAdapter.toJson(focalPoints)))
            root.put("global", globalObj)

            root.toString(2)
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Failed to generate full backup", e)
            null
        }
    }

    fun importFullBackup(json: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val app = getApplication<Application>()
                val homePrefs = app.getSharedPreferences("multi_wallpaper_prefs", Context.MODE_PRIVATE)
                val lockPrefs = app.getSharedPreferences("multi_wallpaper_prefs_lock", Context.MODE_PRIVATE)
                
                val moshi = com.squareup.moshi.Moshi.Builder()
                    .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
                    .build()
                val map = moshi.adapter(Map::class.java).fromJson(json) as? Map<String, Any> ?: return@launch

                val version = (map["backup_version"] as? Number)?.toInt() ?: 1

                if (version >= 2 || map.containsKey("home") || map.containsKey("lock")) {
                    // Unified v2 backup with HOME and LOCK
                    (map["home"] as? Map<*, *>)?.let { targetMap ->
                        @Suppress("UNCHECKED_CAST")
                        restoreTargetData("HOME", targetMap as Map<String, Any>, homePrefs, moshi)
                    }

                    (map["lock"] as? Map<*, *>)?.let { targetMap ->
                        @Suppress("UNCHECKED_CAST")
                        restoreTargetData("LOCK", targetMap as Map<String, Any>, lockPrefs, moshi)
                    }

                    // Restore Global Shared Data (Palettes & Blacklist)
                    (map["global"] as? Map<*, *>)?.let { globalMap ->
                        (globalMap["palettes"] as? List<*>)?.let { list ->
                            customPaletteDao.deleteAllPalettes()
                            val adapter = moshi.adapter(CustomPaletteEntity::class.java)
                            list.forEach { item ->
                                val p = adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))
                                if (p != null) customPaletteDao.insertPalette(p.copy(id = 0))
                            }
                        }

                        (globalMap["blacklisted"] as? List<*>)?.let { list ->
                            val adapter = moshi.adapter(BlacklistedImageEntity::class.java)
                            val restored = list.mapNotNull { item ->
                                adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))
                            }
                            if (restored.isNotEmpty()) {
                                blacklistedDao.insertBlacklistAll(restored)
                            }
                        }

                        (globalMap["focal_points"] as? List<*>)?.let { list ->
                            val adapter = moshi.adapter(FocalPointEntity::class.java)
                            val restored = list.mapNotNull { item ->
                                adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))
                            }
                            if (restored.isNotEmpty()) {
                                focalPointDao.upsertAll(restored)
                            }
                        }
                    }
                } else {
                    // Legacy v1 backup (single target)
                    val targetName = _settingsTarget.value.name
                    val prefs = currentPrefs ?: homePrefs
                    restoreTargetData(targetName, map, prefs, moshi)

                    (map["palettes"] as? List<*>)?.let { list ->
                        customPaletteDao.deleteAllPalettes()
                        val adapter = moshi.adapter(CustomPaletteEntity::class.java)
                        list.forEach { item ->
                            val p = adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))
                            if (p != null) customPaletteDao.insertPalette(p.copy(id = 0))
                        }
                    }
                }

                // Trigger wallpaper reload for both Home and Lock services
                homePrefs.edit().putBoolean("force_reload_trigger", true).apply()
                lockPrefs.edit().putBoolean("force_reload_trigger", true).apply()

                withContext(Dispatchers.Main) {
                    loadSettings()
                    Toast.makeText(getApplication(), "Full Data Restored (Home & Lock)!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Import fail", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private suspend fun restoreTargetData(
        targetName: String,
        targetMap: Map<String, Any>,
        prefs: SharedPreferences,
        moshi: com.squareup.moshi.Moshi
    ) {
        // 1. Restore Folders (Clean wipe first)
        (targetMap["folders"] as? List<*>)?.let { list ->
            folderDao.deleteAllFolders(targetName)
            val adapter = moshi.adapter(FolderEntity::class.java)
            val entities = list.mapNotNull { item ->
                adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))?.copy(id = 0, target = targetName)
            }
            if (entities.isNotEmpty()) folderDao.insertFolders(entities)
        }

        // 2. Restore Favorites (Clean wipe first)
        (targetMap["favorites"] as? List<*>)?.let { list ->
            favoriteDao.deleteAllFavorites(targetName)
            val adapter = moshi.adapter(FavoriteImageEntity::class.java)
            val entities = list.mapNotNull { item ->
                adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))?.copy(target = targetName)
            }
            if (entities.isNotEmpty()) favoriteDao.insertFavorites(entities)
        }

        // 3. Restore Presets (Clean wipe first)
        (targetMap["presets"] as? List<*>)?.let { list ->
            presetDao.deleteAllPresets(targetName)
            val adapter = moshi.adapter(PresetEntity::class.java)
            list.forEach { item ->
                val p = adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))
                if (p != null) presetDao.insertPreset(p.copy(id = 0, target = targetName))
            }
        }

        // 4. Restore Schedules (Clean wipe first)
        (targetMap["schedules"] as? List<*>)?.let { list ->
            scheduleDao.deleteAllSchedules(targetName)
            val adapter = moshi.adapter(ScheduleEntity::class.java)
            list.forEach { item ->
                val s = adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))
                if (s != null) scheduleDao.insertSchedule(s.copy(id = 0, target = targetName))
            }
        }

        // 5. Restore Settings (SharedPreferences)
        (targetMap["settings"] as? Map<*, *>)?.let { settings ->
            val editor = prefs.edit().clear()
            settings.forEach { (k, v) ->
                val key = k.toString()
                when (v) {
                    is Boolean -> editor.putBoolean(key, v)
                    is Float -> editor.putFloat(key, v)
                    is Number -> {
                        if (v is Int) editor.putInt(key, v)
                        else if (v is Long) editor.putLong(key, v)
                        else if (v.toDouble() == v.toLong().toDouble()) editor.putInt(key, v.toInt())
                        else editor.putFloat(key, v.toFloat())
                    }
                    is String -> editor.putString(key, v)
                }
            }
            editor.apply()
        }

        // 6. Restore Scanned Images (Clean wipe first)
        (targetMap["scanned_images"] as? List<*>)?.let { list ->
            scannedImageDao.deleteAllImages(targetName)
            val adapter = moshi.adapter(ScannedImageEntity::class.java)
            val entities = list.mapNotNull { item ->
                adapter.fromJson(moshi.adapter(Any::class.java).toJson(item))?.copy(target = targetName)
            }
            if (entities.isNotEmpty()) {
                scannedImageDao.insertImages(entities)
                val restoredFocals = entities.mapNotNull { e ->
                    if (e.focalX != null && e.focalY != null) {
                        FocalPointEntity(e.uriString, e.focalX, e.focalY)
                    } else null
                }
                if (restoredFocals.isNotEmpty()) focalPointDao.upsertAll(restoredFocals)
            }
        }
    }

    fun triggerReload() {
        Log.d("MultiWallpaper", "ViewModel triggerReload for ${if (_settingsTarget.value == SettingTarget.HOME) "Home" else "Lock"}")
        currentPrefs?.edit()?.putBoolean("force_reload_trigger", true)?.apply()
        Toast.makeText(getApplication(), "Wallpaper reload triggered", Toast.LENGTH_SHORT).show()
    }

    private val _selectedPresetIds = MutableStateFlow<Set<Int>>(emptySet())
    val selectedPresetIds = _selectedPresetIds.asStateFlow()

    fun togglePresetSelection(id: Int) {
        val current = _selectedPresetIds.value.toMutableSet()
        if (current.contains(id)) current.remove(id) else current.add(id)
        _selectedPresetIds.value = current
    }

    fun clearPresetSelection() {
        _selectedPresetIds.value = emptySet()
    }

    fun deleteSelectedPresets() {
        viewModelScope.launch(Dispatchers.IO) {
            val ids = _selectedPresetIds.value
            ids.forEach { id ->
                val preset = presets.value.find { it.id == id }
                if (preset != null) {
                    if (_activePresetName.value == preset.name) {
                        _activePresetName.value = null
                        currentPrefs?.edit()?.remove("active_preset_name")?.apply()
                    }
                    presetDao.deletePreset(preset)
                }
            }
            gustian.multiwallpaper.PresetSwapWidget.updateAllWidgets(getApplication())
            withContext(Dispatchers.Main) {
                clearPresetSelection()
            }
        }
    }

    fun deletePreset(preset: PresetEntity) {
        viewModelScope.launch {
            if (_activePresetName.value == preset.name) {
                _activePresetName.value = null
                currentPrefs?.edit()?.remove("active_preset_name")?.apply()
            }
            presetDao.deletePreset(preset)
            gustian.multiwallpaper.PresetSwapWidget.updateAllWidgets(getApplication())
        }
    }

    fun addSchedule(schedule: ScheduleEntity) {
        viewModelScope.launch {
            scheduleDao.insertSchedule(schedule)
            triggerScheduleReload()
        }
    }

    fun updateSchedule(schedule: ScheduleEntity) {
        viewModelScope.launch {
            scheduleDao.updateSchedule(schedule)
            triggerScheduleReload()
        }
    }

    fun deleteSchedule(schedule: ScheduleEntity) {
        viewModelScope.launch {
            scheduleDao.deleteSchedule(schedule)
            triggerScheduleReload()
        }
    }

    fun toggleSchedule(schedule: ScheduleEntity) {
        viewModelScope.launch {
            scheduleDao.updateSchedule(schedule.copy(isEnabled = !schedule.isEnabled))
            triggerScheduleReload()
        }
    }

    private fun triggerScheduleReload() {
        val intent = Intent("gustian.multiwallpaper.RELOAD_SCHEDULES").apply {
            setPackage(getApplication<Application>().packageName)
        }
        getApplication<Application>().sendBroadcast(intent)
    }

    fun addFolders(uris: List<Uri>) {
        viewModelScope.launch(Dispatchers.IO) {
            val addedCount = presetMutex.withLock {
                val targetName = _settingsTarget.value.name
                val contentResolver = getApplication<Application>().contentResolver
                val currentFolderUris = folderDao.getAllFoldersSync(targetName).map { it.uriString }.toSet()
                val foldersToInsert = mutableListOf<FolderEntity>()

                uris.forEach { uri ->
                    try {
                        val uriStr = uri.toString()
                        if (currentFolderUris.contains(uriStr)) return@forEach // Skip duplicates

                        var displayName = "Folder"
                        if (uri.scheme == "file") {
                            displayName = java.io.File(uri.path ?: "").name
                        } else {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            val documentId = DocumentsContract.getTreeDocumentId(uri)
                            val documentUri = DocumentsContract.buildDocumentUriUsingTree(uri, documentId)
                            val cursor = contentResolver.query(
                                documentUri,
                                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                                null, null, null
                            )
                            cursor?.use { c -> if (c.moveToFirst()) displayName = c.getString(0) ?: "Folder" }
                        }
                        foldersToInsert.add(FolderEntity(uriString = uri.toString(), displayName = displayName, target = targetName))
                    } catch (e: Exception) {
                        Log.e("HomeViewModel", "Prepare folder fail: $uri", e)
                    }
                }

                if (foldersToInsert.isNotEmpty()) {
                    folderDao.insertFolders(foldersToInsert)
                }
                foldersToInsert.size
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(getApplication(), "$addedCount folders added!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun deleteFolder(folder: FolderEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            presetMutex.withLock {
                val targetName = _settingsTarget.value.name
                folderDao.deleteFolder(folder)
                favoriteDao.deleteFavoritesByFolderUri(folder.uriString, targetName)
            }
        }
    }

    fun deleteSelectedFolders() {
        viewModelScope.launch(Dispatchers.IO) {
            presetMutex.withLock {
                val targetName = _settingsTarget.value.name
                val selectedIds = _selectedFolderIds.value.toList()
                val currentFolders = folderDao.getAllFoldersSync(targetName)
                val folderUrisToDelete = currentFolders.filter { selectedIds.contains(it.id) }.map { it.uriString }

                selectedIds.forEach { folderDao.deleteFolderById(it) }
                folderUrisToDelete.forEach { uri -> favoriteDao.deleteFavoritesByFolderUri(uri, targetName) }

                withContext(Dispatchers.Main) {
                    clearFolderIdSelection()
                }
            }
        }
    }

    fun clearAllFolders() {
        viewModelScope.launch(Dispatchers.IO) {
            presetMutex.withLock {
                val targetName = _settingsTarget.value.name
                currentPrefs?.edit()?.remove("active_preset_name")?.apply()
                _activePresetName.value = null
                gustian.multiwallpaper.PresetSwapWidget.updateAllWidgets(getApplication())
                folderDao.deleteAllFolders(targetName)
                favoriteDao.deleteAllFavorites(targetName)
                withContext(Dispatchers.Main) {
                    clearFolderIdSelection()
                }
            }
        }
    }

    fun toggleFavorite(img: WallpaperImg) {
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = _settingsTarget.value.name
            val exists = favoriteDao.isFavoriteSync(img.uriString, targetName)
            if (exists) {
                favoriteDao.deleteFavoriteByUri(img.uriString, targetName)
            } else {
                val cachedFocal = if (img.focalX == null || img.focalY == null) {
                    resolveFocalPoint(img.uriString, targetName)
                } else null
                favoriteDao.insertFavorite(
                    FavoriteImageEntity(
                        uriString = img.uriString,
                        folderUriString = img.folderUriString,
                        displayName = img.displayName,
                        target = targetName,
                        focalX = img.focalX ?: cachedFocal?.focalX,
                        focalY = img.focalY ?: cachedFocal?.focalY,
                        isVideo = img.isVideo
                    )
                )
            }
            val currentList = _scannedImages.value.toMutableList()
            val index = currentList.indexOfFirst { it.uriString == img.uriString }
            if (index != -1) {
                currentList[index] = currentList[index].copy(isFavorite = !exists)
                _scannedImages.value = currentList
            }
        }
    }

    fun scanFolders() {
        scanJob?.cancel()
        scanJob = viewModelScope.launch(Dispatchers.IO) {
            _isScanning.value = true
            try {
                scanFoldersSync()
            } finally {
                _isScanning.value = false
            }
        }
    }

    private fun scanRecursive(file: java.io.File, rootUri: String, list: MutableList<WallpaperImg>, favoriteUris: Set<String>, blacklistedUris: Set<String>) {
        val files = file.listFiles()
        files?.forEach { f ->
            val isImage = f.name.endsWith(".jpg", true) || f.name.endsWith(".jpeg", true) || f.name.endsWith(".png", true) || f.name.endsWith(".webp", true)
            val isVideo = f.name.endsWith(".mp4", true) || f.name.endsWith(".webm", true) || f.name.endsWith(".mkv", true) || f.name.endsWith(".mov", true)
            if (f.isFile && (isImage || isVideo)) {
                val fileUriStr = Uri.fromFile(f).toString()
                if (!blacklistedUris.contains(fileUriStr)) {
                    // Use immediate parent as folderUriString for better search/grouping
                    val parentUriStr = Uri.fromFile(f.parentFile).toString()
                    list.add(WallpaperImg(fileUriStr, parentUriStr, f.name, favoriteUris.contains(fileUriStr), f.lastModified(), isVideo = isVideo))
                }
            } else if (f.isDirectory && !f.name.startsWith(".")) {
                scanRecursive(f, rootUri, list, favoriteUris, blacklistedUris)
            }
        }
    }

    private fun scanSafRecursive(treeUri: Uri, rootUriStr: String, list: MutableList<WallpaperImg>, favoriteUris: Set<String>, blacklistedUris: Set<String>): Boolean {
        val folderQueue = java.util.ArrayDeque<Uri>()
        folderQueue.add(treeUri)
        var rootSucceeded = false
        while (folderQueue.isNotEmpty()) {
            val currentUri = folderQueue.poll() ?: continue
            try {
                val treeId = if (currentUri == treeUri) DocumentsContract.getTreeDocumentId(currentUri)
                else DocumentsContract.getDocumentId(currentUri)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
                val context = getApplication<Application>()
                val cursor = context.contentResolver.query(
                    childrenUri, 
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID, 
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME, 
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    ), 
                    null, 
                    null, 
                    null
                )
                cursor?.use { c ->
                    if (currentUri == treeUri) rootSucceeded = true
                    while (c.moveToNext()) {
                        val docId = c.getString(0)
                        val name = c.getString(1) ?: "Media"
                        val mimeType = c.getString(2)
                        val lastMod = c.getLong(3)
                        if (mimeType != null) {
                            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                                folderQueue.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, docId))
                            } else {
                                val isImage = mimeType.startsWith("image/")
                                val isVideo = mimeType.startsWith("video/")
                                if (isImage || isVideo) {
                                    val childUriStr = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString()
                                    if (!blacklistedUris.contains(childUriStr)) {
                                        // For SAF, the currentUri is the immediate parent
                                        list.add(WallpaperImg(childUriStr, currentUri.toString(), name, favoriteUris.contains(childUriStr), lastMod, isVideo = isVideo))
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: SecurityException) {
                if (currentUri == treeUri) return false
            } catch (e: Exception) {
                if (currentUri == treeUri) return false
            }
        }
        return rootSucceeded
    }
}

data class WallpaperImg(
    val uriString: String,
    val folderUriString: String,
    val displayName: String,
    val isFavorite: Boolean,
    val date: Long = 0,
    val focalX: Float? = null,
    val focalY: Float? = null,
    val isVideo: Boolean = false
)

data class FileItem(
    val name: String,
    val uri: Uri,
    val isDirectory: Boolean,
    val previewUri: Uri? = null
)

data class UpdateInfo(
    val tagName: String,
    val changelog: String,
    val downloadUrl: String
)

data class AiPreScanState(
    val isRunning: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0
)

data class FolderStats(
    val photoCount: Int,
    val videoCount: Int,
    val previewUri: String?
)

private class FolderBucket(
    var photos: Int = 0,
    var videos: Int = 0,
    val firstUri: String? = null
)
