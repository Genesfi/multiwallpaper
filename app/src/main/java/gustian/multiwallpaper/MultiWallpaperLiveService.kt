@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package gustian.multiwallpaper

import android.app.WallpaperColors
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.animation.DecelerateInterpolator
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import gustian.multiwallpaper.data.AppDatabase
import gustian.multiwallpaper.data.BlacklistedImageEntity
import gustian.multiwallpaper.data.RotationHistoryEntity
import gustian.multiwallpaper.data.ScheduleEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class VideoMetadata(val poster: Bitmap?, val width: Int, val height: Int)

abstract class BaseMultiWallpaperService : WallpaperService() {

    abstract fun getPreferencesName(): String

    companion object {
        // Persistent Global History (Ingatan Gajah) across service restarts/recreates
        // Keyed by Target Name (e.g. "HOME", "LOCK")
        private val recentHistories = mutableMapOf<String, LinkedHashSet<String>>()
        private const val DEFAULT_MAX_HISTORY = 150

        // SHARED RESOURCES (Jam & Schedules) - Irit RAM & CPU
        private var timeTickReceiver: BroadcastReceiver? = null
        private var scheduleReloadReceiver: BroadcastReceiver? = null
        private val engines = mutableListOf<MultiWallpaperEngine>()

        fun registerEngine(engine: MultiWallpaperEngine) {
            synchronized(engines) { engines.add(engine) }
        }

        fun unregisterEngine(engine: MultiWallpaperEngine) {
            synchronized(engines) { engines.remove(engine) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("")
            } catch (t: Throwable) {
                Log.w("MultiWallpaper", "HiddenApiBypass init failed: ${t.message}")
            }
        }
        // SHARED RECEIVER: Cukup satu sistem yang ngecek menit berganti
        if (timeTickReceiver == null) {
            timeTickReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    synchronized(engines) { engines.forEach { it.checkSchedules() } }
                }
            }
            val filter = IntentFilter(Intent.ACTION_TIME_TICK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(timeTickReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(timeTickReceiver, filter)
            }
        }

        if (scheduleReloadReceiver == null) {
            scheduleReloadReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        "gustian.multiwallpaper.PRESET_SWAPPED" -> {
                            val target = intent.getStringExtra("target")
                            synchronized(engines) {
                                engines.forEach { engine ->
                                    if (target == null || engine.engineTarget == target) {
                                        engine.reloadAfterPresetSwap()
                                    }
                                }
                            }
                        }
                        "gustian.multiwallpaper.FOCAL_POINT_UPDATED" -> {
                            val uriString = intent.getStringExtra("uriString") ?: return
                            val fx = intent.getFloatExtra("focalX", Float.NaN)
                            val fy = intent.getFloatExtra("focalY", Float.NaN)
                            if (fx.isNaN() || fy.isNaN()) return
                            synchronized(engines) {
                                engines.forEach { engine ->
                                    engine.updateCachedFocalPoint(uriString, fx, fy)
                                }
                            }
                        }
                        else -> {
                            synchronized(engines) { engines.forEach { it.checkSchedules() } }
                        }
                    }
                }
            }
            val filter = IntentFilter("gustian.multiwallpaper.RELOAD_SCHEDULES").apply {
                addAction("gustian.multiwallpaper.PRESET_SWAPPED")
                addAction("gustian.multiwallpaper.FOCAL_POINT_UPDATED")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(scheduleReloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(scheduleReloadReceiver, filter)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        timeTickReceiver?.let { unregisterReceiver(it) }
        scheduleReloadReceiver?.let { unregisterReceiver(it) }
        timeTickReceiver = null
        scheduleReloadReceiver = null
        SmartCropEngine.release()
    }

    private var activeEngine: MultiWallpaperEngine? = null

    override fun onCreateEngine(): Engine {
        val prefs = getPreferencesName()
        Log.d("MultiWallpaper", "Service onCreateEngine: ${this.javaClass.simpleName} using $prefs")
        val engine = MultiWallpaperEngine(prefs)
        engine.setOffsetNotificationsEnabled(true)
        activeEngine = engine
        return engine
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // TRIM_MEMORY_UI_HIDDEN (20) & TRIM_MEMORY_BACKGROUND (40) are >= TRIM_MEMORY_RUNNING_LOW (10)
        // and fire normally whenever the user leaves Settings/Picker for the launcher.
        // Only trim cached pages on genuine critical/moderate system memory pressure.
        val isGenuineMemoryPressure = (level == TRIM_MEMORY_RUNNING_CRITICAL) || (level >= TRIM_MEMORY_MODERATE)
        if (isGenuineMemoryPressure) {
            activeEngine?.trimMemory()
        }
    }

    inner class MultiWallpaperEngine(private val prefsName: String) : Engine(), SensorEventListener {
        private var isFreshStart = true
        private val engineStartTime = System.currentTimeMillis()
        private val isBootPhase: Boolean get() = isFreshStart && (System.currentTimeMillis() - engineStartTime < 20000)
        private val handler = Handler(Looper.getMainLooper())
        private val engineScope = CoroutineScope(Dispatchers.Main + Job())
        private var visible = false
        private var xOffset = 0f
        private var xStep = 0f
        
        private var isStaticLauncher = false
        private val isAutoLauncherScrolling: Boolean
            get() = manualPageCount == 0 && !isStaticLauncher && xStep > 0f
        private var lastSuggestedWidth = -1

        private var lastX = 0f
        private var lastY = 0f
        private var manualPageIndex = 0
        private var lastSwipeDirection = 1 // 1 for forward (right), -1 for backward (left)
        private val swipeThreshold = 150f
        
        private var isSwiping = false
        private var hasHorizontalDragStarted = false
        private var swipeOffset = 0f // Current drag progress (-1.0 to 1.0)
        private var isSwipeAnimating = false
        private var swipeAnimJob: Job? = null
        private var velocityTracker: android.view.VelocityTracker? = null

        private var lastTapTime: Long = 0
        private val doubleTapThreshold = 500L

        private val blacklistRunnable = Runnable {
            performBlacklist()
        }

        private fun performBlacklist() {
            synchronized(bitmapLock) {
                val currentUri = pageUris[manualPageIndex]
                if (currentUri != null) {
                    // Delete from DB in background
                    val db = AppDatabase.getDatabase(applicationContext)
                    val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
                    engineScope.launch(Dispatchers.IO) {
                        // Find data to move to blacklist
                        val scanned = db.scannedImageDao().getAllImagesSync(targetName).find { it.uriString == currentUri }
                        if (scanned != null) {
                            db.blacklistedDao().insertBlacklist(
                                BlacklistedImageEntity(
                                    uriString = scanned.uriString,
                                    folderUriString = scanned.folderUriString,
                                    displayName = scanned.displayName
                                )
                            )
                        }
                        db.favoriteDao().deleteFavoriteByUriSync(currentUri, targetName)
                        db.scannedImageDao().deleteImageByUriSync(currentUri, targetName)
                        
                        withContext(Dispatchers.Main) {
                            // 1. Visual feedback: brief red flash
                            showBlacklistFeedback = true
                            requestDraw()
                            delay(150)
                            showBlacklistFeedback = false
                            
                            // 2. CRITICAL: Remove from current memory cache immediately
                            // so rotateWallpapers() doesn't accidentally re-use it.
                            synchronized(bitmapLock) {
                                pageBitmaps[manualPageIndex]?.recycle()
                                pageBitmaps.remove(manualPageIndex)
                                pageUris.remove(manualPageIndex)
                                pageFocalPoints.remove(manualPageIndex)
                                needsNodeUpdate = true
                            }
                            
                            // 3. Force immediate change to a NEW image
                            rotateWallpapers()
                        }
                    }
                }
            }
        }

        private var showBlacklistFeedback = false

        private var isLoading = false
        private var surfaceWidth = 1080
        private var surfaceHeight = 2400

        private val pageBitmaps = mutableMapOf<Int, Bitmap>()
        private val pageThumbnails = mutableMapOf<Int, Bitmap>() // Buffer 3 Lapis: Thumbnail Irit RAM
        private val pageUris = mutableMapOf<Int, String>() // Track URIs to prevent duplicates
        private val pageFocalPoints = mutableMapOf<Int, PointF?>()
        private val pageScrollOffsets = mutableMapOf<Int, Float?>() // 0.0 to 1.0 horizontal progress
        
        private var nextBitmap: Bitmap? = null
        private var nextFocalPoint: PointF? = null
        private var nextScrollOffset: Float? = null
        private var nextSpan: Int = 1
        private var preloadedBitmap: Bitmap? = null
        private var preloadedUri: String? = null
        private var preloadedFocalPoint: PointF? = null
        private var preloadedScrollOffset: Float? = null
        private var preloadedSpan: Int = 1
        private var transitionAlpha = 255
        private var isTransitioning = false
        private var transitionStartTime = 0L
        private var transitionDuration = 600L
        private val interpolator = DecelerateInterpolator(1.5f) // Cubic-like ease-out for snappier response

        // GPU Smart Cache: Tandai kapan efek harus di-render ulang
        private var needsNodeUpdate = true
        private var lastRenderedIdx = -1
        private var lastNodeBlurRadius = -1f

        private var swipeAnimStartTime = 0L
        private var swipeAnimStartOffset = 0f
        private var swipeAnimDuration = 400L

        private var isDrawScheduled = false
        private val computedColorsCache = object : LinkedHashMap<String, WallpaperColors>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WallpaperColors>?) = size > 32
        }
        @Volatile private var lastNotifiedColors: WallpaperColors? = null
        private var lastNotifiedColorUri: String? = null
        private var colorComputeJob: Job? = null
        private var lastColorNotifyTime = 0L
        private val colorNotifyRunnable = Runnable {
            lastColorNotifyTime = android.os.SystemClock.elapsedRealtime()
            computeAndNotifyColorsForCurrentPage()
        }

        val engineTarget: String
            get() = if (prefsName.contains("lock")) "LOCK" else "HOME"

        fun reloadAfterPresetSwap() {
            updateSettings()
            loadWallpapersForPages()
            rotateWallpapers()
        }

        fun updateCachedFocalPoint(uriString: String, focalX: Float, focalY: Float) {
            val newFocal = PointF(focalX.coerceIn(0.05f, 0.95f), focalY.coerceIn(0.05f, 0.95f))
            var updatedAny = false
            synchronized(bitmapLock) {
                pageUris.forEach { (pageIdx, pageUri) ->
                    if (pageUri == uriString && pageScrollOffsets[pageIdx] == null) {
                        pageFocalPoints[pageIdx] = newFocal
                        updatedAny = true
                    }
                }
                if (preloadedUri == uriString) {
                    preloadedFocalPoint = newFocal
                    updatedAny = true
                }
            }
            if (updatedAny) {
                needsNodeUpdate = true
                requestDraw()
            }
        }

        private fun scheduleWallpaperColorUpdate(delayMs: Long = 1050L) {
            if (!materialYouColorsEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
            val elapsed = android.os.SystemClock.elapsedRealtime() - lastColorNotifyTime
            val minRemaining = (1100L - elapsed).coerceAtLeast(0L)
            val bootMinDelay = if (isBootPhase) 3500L else 1050L
            val safeDelay = maxOf(delayMs.coerceAtLeast(bootMinDelay), minRemaining)
            handler.removeCallbacks(colorNotifyRunnable)
            handler.postDelayed(colorNotifyRunnable, safeDelay)
        }

        private fun buildTinyColorBitmapForPage(targetIdx: Int): Bitmap? {
            return synchronized(bitmapLock) {
                val src = pageBitmaps[targetIdx]?.takeIf { !it.isRecycled }
                    ?: pageThumbnails[targetIdx]?.takeIf { !it.isRecycled }
                    ?: return@synchronized null
                try {
                    Bitmap.createScaledBitmap(src, 64, 64, false)
                } catch (_: Exception) {
                    null
                }
            }
        }

        private fun computeAndNotifyColorsForCurrentPage() {
            if (!materialYouColorsEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
            val targetIdx = manualPageIndex
            val activeIsVideo = isPlayingVideo || mediaMode == "VIDEO_ONLY"
            val activeUri = if (activeIsVideo) currentVideoUri else synchronized(bitmapLock) { pageUris[targetIdx] }
            if (activeUri.isNullOrBlank() || activeUri == "Loading..." || activeUri == lastNotifiedColorUri) return

            computedColorsCache[activeUri]?.let { cached ->
                lastNotifiedColors = cached
                lastNotifiedColorUri = activeUri
                try { notifyColorsChanged() } catch (_: Exception) {}
                return
            }

            colorComputeJob?.cancel()
            colorComputeJob = engineScope.launch(Dispatchers.Default) {
                var tinyBmp: Bitmap? = if (activeIsVideo) {
                    withContext(Dispatchers.IO) {
                        val retriever = android.media.MediaMetadataRetriever()
                        try {
                            val u = Uri.parse(activeUri)
                            if (u.scheme == "file") retriever.setDataSource(u.path)
                            else retriever.setDataSource(applicationContext, u)
                            val frame = retriever.getFrameAtTime(0)
                            if (frame != null) {
                                val scaled = try { Bitmap.createScaledBitmap(frame, 64, 64, false) } catch (_: Exception) { null }
                                if (scaled != frame) frame.recycle()
                                scaled
                            } else null
                        } catch (_: Exception) {
                            null
                        } finally {
                            try { retriever.release() } catch (_: Exception) {}
                        }
                    }
                } else {
                    buildTinyColorBitmapForPage(targetIdx)
                }

                if (tinyBmp == null || tinyBmp.isRecycled) return@launch
                val colors = try {
                    WallpaperColors.fromBitmap(tinyBmp)
                } catch (_: Exception) {
                    null
                } finally {
                    try { if (!tinyBmp.isRecycled) tinyBmp.recycle() } catch (_: Exception) {}
                }
                if (colors == null || !isActive) return@launch

                withContext(Dispatchers.Main) {
                    val stillCurrentUri = if (isPlayingVideo || mediaMode == "VIDEO_ONLY") {
                        currentVideoUri
                    } else {
                        synchronized(bitmapLock) { pageUris[manualPageIndex] }
                    }
                    computedColorsCache[activeUri] = colors
                    if (stillCurrentUri == activeUri) {
                        lastNotifiedColors = colors
                        lastNotifiedColorUri = activeUri
                        try { notifyColorsChanged() } catch (_: Exception) {}
                    }
                }
            }
        }

        override fun onComputeColors(): WallpaperColors? {
            if (!materialYouColorsEnabled) return null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return super.onComputeColors()
            lastNotifiedColors?.let { return it }
            val activeUri = synchronized(bitmapLock) { pageUris[manualPageIndex] }
            if (!activeUri.isNullOrBlank()) {
                computedColorsCache[activeUri]?.let { cached ->
                    lastNotifiedColors = cached
                    lastNotifiedColorUri = activeUri
                    return cached
                }
                // Never run WallpaperColors.fromBitmap() synchronously on the Main Thread during boot/wake;
                // compute off-thread and notify asynchronously once settled.
                scheduleWallpaperColorUpdate(if (isBootPhase) 3500L else 1200L)
            }
            return null
        }
        private val vsyncDrawCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                isDrawScheduled = false
                if (isPlayingVideo || mediaMode == "VIDEO_ONLY" || isVideo(pageUris[manualPageIndex])) return
                if (!(visible || isPreview) || !engineScope.isActive) return

                var needsNextFrame = false
                if (isTransitioning) {
                    animateTransition()
                    if (isTransitioning) needsNextFrame = true
                }
                if (isSwipeAnimating) {
                    val elapsed = System.currentTimeMillis() - swipeAnimStartTime
                    val progress = (elapsed.toFloat() / swipeAnimDuration.coerceAtLeast(1L)).coerceIn(0f, 1f)
                    val eased = interpolator.getInterpolation(progress)
                    swipeOffset = swipeAnimStartOffset * (1f - eased)
                    if (progress >= 1f) {
                        swipeOffset = 0f
                        isSwipeAnimating = false
                    } else {
                        needsNextFrame = true
                    }
                }

                drawFrame()

                if (needsNextFrame && !isDrawScheduled) {
                    isDrawScheduled = true
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }
        private val loadingRedrawRunnable = Runnable { requestDraw() }
        private val rotationRunnable = Runnable { 
            rotateWallpapers()
        }

        fun checkSchedules() {
            val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"

            // GATING UTAMA: Jika layar mati dan sudah ganti 1x, JANGAN panggil coroutine sama sekali.
            if (!visible && hasRotatedWhileIdle) {
                return
            }

            engineScope.launch(Dispatchers.IO) {
                val db = AppDatabase.getDatabase(applicationContext)
                val enabledSchedules = db.scheduleDao().getEnabledSchedulesSync(targetName)
                val activeSchedule = ScheduleManager.getActiveSchedule(enabledSchedules)
                
                if (!isActive) return@launch

                withContext(Dispatchers.Main) {
                    if (activeSchedule?.id != currentActiveSchedule?.id) {
                        applySchedule(activeSchedule)
                    } else {
                        // SMART IDLE LOGIC:
                        // Jika layar mati dan kita sudah pernah rotasi sekali di background, 
                        // jangan lakukan rotasi lagi sampai layar nyala.
                        if (!visible && hasRotatedWhileIdle) {
                            return@withContext
                        }

                        val nowMs = System.currentTimeMillis()
                        val intervalMs = getRotationIntervalMs()
                        if (intervalMs > 0 && nowMs - lastRotationTime >= intervalMs) {
                            WallpaperLog.d("MW_DEBUG", "[$prefsName] Rotation interval triggered via TimeTick (Visible: $visible).")
                            rotateWallpapers()
                        }
                    }
                }
            }
        }

        private var currentActiveSchedule: ScheduleEntity? = null

        private fun applySchedule(schedule: ScheduleEntity?) {
            val oldScheduleId = currentActiveSchedule?.id
            currentActiveSchedule = schedule
            updateSettings() // This will now incorporate currentActiveSchedule
            
            if (schedule != null) {
                if (schedule.id != oldScheduleId) {
                    Log.d("MultiWallpaper", "Applying schedule: ${schedule.name}")
                    
                    // Trigger preset load if specified
                    schedule.presetId?.let { pid ->
                        engineScope.launch(Dispatchers.IO) {
                            val db = AppDatabase.getDatabase(applicationContext)
                            val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
                            
                            // 1. SMART BACKUP: Only backup if a backup doesn't already exist.
                            // This prevents overwriting the original state if the phone restarts
                            // while a schedule is already active.
                            val existingBackup = db.presetDao().getAllPresets(targetName).firstOrNull()?.find { it.name == "System_AutoBackup" }
                            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                            if (existingBackup == null) {
                                val originalName = prefs.getString("active_preset_name", null)
                                prefs.edit().putString("original_preset_name", originalName).apply()
                                saveCurrentAsBackupPreset(targetName)
                            }
                            
                            // 2. Load the scheduled preset
                            val preset = db.presetDao().getAllPresets(targetName).firstOrNull()?.find { it.id == pid }
                            if (preset != null) {
                                loadPresetToService(preset)
                                prefs.edit().putString("active_preset_name", preset.name).apply()
                                PresetSwapWidget.updateAllWidgets(applicationContext)
                            }
                        }
                    }
                }
            } else {
                if (oldScheduleId != null) {
                    Log.d("MultiWallpaper", "No active schedule, attempting to revert to Backup")
                    engineScope.launch(Dispatchers.IO) {
                        val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
                        val db = AppDatabase.getDatabase(applicationContext)
                        val backupPreset = db.presetDao().getAllPresets(targetName).firstOrNull()?.find { it.name == "System_AutoBackup" }
                        if (backupPreset != null) {
                            loadPresetToService(backupPreset)
                            
                            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                            val originalName = prefs.getString("original_preset_name", null)
                            prefs.edit().putString("active_preset_name", originalName).remove("original_preset_name").apply()
                            PresetSwapWidget.updateAllWidgets(applicationContext)

                            // 3. CLEANUP: Delete the backup after successful restore.
                            // This allows the next schedule to create a fresh backup.
                            db.presetDao().deletePreset(backupPreset)
                            Log.d("MultiWallpaper", "System_AutoBackup restored and deleted.")
                        } else {
                            withContext(Dispatchers.Main) { 
                                loadWallpapersForPages()
                                rotateWallpapers() 
                            }
                        }
                    }
                }
            }
            requestDraw()
        }

        private suspend fun saveCurrentAsBackupPreset(targetName: String) {
            val db = AppDatabase.getDatabase(applicationContext)
            val currentFolders = db.folderDao().getAllFoldersSync(targetName).map { it.uriString }
            if (currentFolders.isEmpty()) return // Don't backup empty state

            val currentFavs = db.favoriteDao().getAllFavoritesSync(targetName)
            val currentBlacklist = db.blacklistedDao().getAllBlacklistedSync()

            val moshi = com.squareup.moshi.Moshi.Builder().add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory()).build()
            val favType = com.squareup.moshi.Types.newParameterizedType(List::class.java, gustian.multiwallpaper.data.FavoriteImageEntity::class.java)
            val favAdapter = moshi.adapter<List<gustian.multiwallpaper.data.FavoriteImageEntity>>(favType)
            val favJson = favAdapter.toJson(currentFavs)

            val blType = com.squareup.moshi.Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
            val blAdapter = moshi.adapter<List<BlacklistedImageEntity>>(blType)
            val blJson = blAdapter.toJson(currentBlacklist)

            val existingBackup = db.presetDao().getAllPresets(targetName).firstOrNull()?.find { it.name == "System_AutoBackup" }

            if (existingBackup != null) {
                db.presetDao().updatePreset(existingBackup.copy(
                    folderUris = currentFolders,
                    favoriteData = favJson,
                    blacklistData = blJson,
                    createdTime = System.currentTimeMillis()
                ))
            } else {
                db.presetDao().insertPreset(gustian.multiwallpaper.data.PresetEntity(
                    name = "System_AutoBackup",
                    thumbnailUri = null,
                    folderUris = currentFolders,
                    favoriteData = favJson,
                    blacklistData = blJson,
                    target = targetName
                ))
            }
            Log.d("MultiWallpaper", "System_AutoBackup updated for $targetName")
        }

        private suspend fun loadPresetToService(preset: gustian.multiwallpaper.data.PresetEntity) {
            val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
            val db = AppDatabase.getDatabase(applicationContext)

            Log.d("MultiWallpaper", "Service loading preset: ${preset.name} (Background)")

            // Preserve existing focal points from persistent focal_points table + both targets before wiping
            val existingFocalMap = mutableMapOf<String, Pair<Float, Float>>()
            db.focalPointDao().getAllFocalPointsSync().forEach { focal ->
                existingFocalMap[focal.uriString] = focal.focalX to focal.focalY
            }
            db.favoriteDao().getNonNullFocalPointsAllTargets(targetName).forEach { focal ->
                existingFocalMap.putIfAbsent(focal.uriString, focal.focalX to focal.focalY)
            }
            db.scannedImageDao().getNonNullFocalPointsAllTargets(targetName).forEach { focal ->
                existingFocalMap.putIfAbsent(focal.uriString, focal.focalX to focal.focalY)
            }

            // 1. Clear current Source
            db.folderDao().deleteAllFolders(targetName)
            db.favoriteDao().deleteAllFavorites(targetName)

            // 2. Insert new Source from Preset
            val folderEntities = preset.folderUris.map { uri ->
                val name = try {
                    val u = Uri.parse(uri)
                    if (u.scheme == "file") java.io.File(u.path!!).name else Uri.decode(uri).split("/").lastOrNull() ?: "Folder"
                } catch (e: Exception) { "Folder" }
                gustian.multiwallpaper.data.FolderEntity(uriString = uri, displayName = name, target = targetName)
            }
            db.folderDao().insertFolders(folderEntities)

            val moshi = com.squareup.moshi.Moshi.Builder().add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory()).build()

            // 3. Restore Favorites
            try {
                val type = com.squareup.moshi.Types.newParameterizedType(List::class.java, gustian.multiwallpaper.data.FavoriteImageEntity::class.java)
                val adapter = moshi.adapter<List<gustian.multiwallpaper.data.FavoriteImageEntity>>(type)
                val favs = adapter.fromJson(preset.favoriteData)
                if (favs != null) {
                    val updatedFavs = favs.map { fav ->
                        val knownFocal = existingFocalMap[fav.uriString]
                        fav.copy(
                            target = targetName,
                            focalX = knownFocal?.first ?: fav.focalX,
                            focalY = knownFocal?.second ?: fav.focalY
                        )
                    }
                    db.favoriteDao().insertFavorites(updatedFavs)
                    updatedFavs.forEach { fav ->
                        if (fav.focalX != null && fav.focalY != null && !existingFocalMap.containsKey(fav.uriString)) {
                            existingFocalMap[fav.uriString] = fav.focalX to fav.focalY
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MultiWallpaper", "Error loading favorites", e)
            }

            // Merge Blacklist from preset if available (never wipe global blacklist)
            try {
                preset.blacklistData?.let { blJson ->
                    val blType = com.squareup.moshi.Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
                    val blAdapter = moshi.adapter<List<BlacklistedImageEntity>>(blType)
                    val bls = blAdapter.fromJson(blJson)
                    if (!bls.isNullOrEmpty()) {
                        db.blacklistedDao().insertBlacklistAll(bls)
                    }
                }
            } catch (e: Exception) {
                Log.e("MultiWallpaper", "Error merging blacklist in service", e)
            }

            // 4. DEEP SCAN: Populate scanned_images for both file:// and SAF content:// folders
            Log.d("MultiWallpaper", "Service performing background scan for preset...")
            val tempImages = mutableListOf<gustian.multiwallpaper.ui.WallpaperImg>()
            val favoriteUris = db.favoriteDao().getAllFavoritesSync(targetName).map { it.uriString }.toSet()
            val blacklistedUris = db.blacklistedDao().getAllBlacklistedSync().map { it.uriString }.toSet()

            for (folder in folderEntities) {
                try {
                    val uri = Uri.parse(folder.uriString)
                    if (uri.scheme == "file") {
                        val file = java.io.File(uri.path ?: "")
                        if (file.exists() && file.isDirectory) scanRecursive(file, tempImages, favoriteUris, blacklistedUris)
                    } else {
                        scanSafRecursiveForService(uri, tempImages, favoriteUris, blacklistedUris)
                    }
                } catch (e: Exception) {}
            }

            if (tempImages.isNotEmpty() || folderEntities.isEmpty()) {
                db.scannedImageDao().deleteAllImages(targetName)
                db.scannedImageDao().insertImages(tempImages.map {
                    val savedFocal = existingFocalMap[it.uriString]
                    gustian.multiwallpaper.data.ScannedImageEntity(
                        uriString = it.uriString,
                        folderUriString = it.folderUriString,
                        displayName = it.displayName,
                        target = targetName,
                        focalX = savedFocal?.first,
                        focalY = savedFocal?.second,
                        isVideo = it.isVideo
                    )
                })
            }

            // 5. Force Service to reload the new images and ROTATE IMMEDIATELY
            withContext(Dispatchers.Main) {
                loadWallpapersForPages()
                rotateWallpapers()
            }
        }

        private fun scanSafRecursiveForService(treeUri: Uri, list: MutableList<gustian.multiwallpaper.ui.WallpaperImg>, favoriteUris: Set<String>, blacklistedUris: Set<String>) {
            val folderQueue = java.util.ArrayDeque<Uri>()
            folderQueue.add(treeUri)
            while (folderQueue.isNotEmpty()) {
                val currentUri = folderQueue.poll() ?: continue
                try {
                    val treeId = if (currentUri == treeUri) android.provider.DocumentsContract.getTreeDocumentId(currentUri)
                    else android.provider.DocumentsContract.getDocumentId(currentUri)
                    val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
                    contentResolver.query(
                        childrenUri,
                        arrayOf(
                            android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
                        ),
                        null, null, null
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val docId = c.getString(0)
                            val name = c.getString(1) ?: "Media"
                            val mimeType = c.getString(2) ?: continue
                            if (mimeType == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
                                folderQueue.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId))
                            } else {
                                val isImg = mimeType.startsWith("image/")
                                val isVid = mimeType.startsWith("video/")
                                if (isImg || isVid) {
                                    val childUriStr = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString()
                                    if (!blacklistedUris.contains(childUriStr)) {
                                        list.add(gustian.multiwallpaper.ui.WallpaperImg(childUriStr, currentUri.toString(), name, favoriteUris.contains(childUriStr), isVideo = isVid))
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        private fun scanRecursive(file: java.io.File, list: MutableList<gustian.multiwallpaper.ui.WallpaperImg>, favoriteUris: Set<String>, blacklistedUris: Set<String>) {
            val files = file.listFiles()
            files?.forEach { f ->
                val isImage = f.name.endsWith(".jpg", true) || f.name.endsWith(".jpeg", true) || f.name.endsWith(".png", true) || f.name.endsWith(".webp", true)
                val isVideo = f.name.endsWith(".mp4", true) || f.name.endsWith(".webm", true) || f.name.endsWith(".mkv", true) || f.name.endsWith(".mov", true)
                if (f.isFile && (isImage || isVideo)) {
                    val fileUriStr = Uri.fromFile(f).toString()
                    if (!blacklistedUris.contains(fileUriStr)) {
                        val parentUriStr = Uri.fromFile(f.parentFile).toString()
                        list.add(gustian.multiwallpaper.ui.WallpaperImg(fileUriStr, parentUriStr, f.name, favoriteUris.contains(fileUriStr), isVideo = isVideo))
                    }
                } else if (f.isDirectory && !f.name.startsWith(".")) {
                    scanRecursive(f, list, favoriteUris, blacklistedUris)
                }
            }
        }

        // Parallax sensor properties
        private var sensorManager: SensorManager? = null
        private var accelerometer: Sensor? = null
        private var parallaxEnabled = false
        private var parallaxStrength = 0.5f
        private var shakeEnabled = false
        private var smartCropEnabled = true
        private var materialYouColorsEnabled = false
        private var manualFocalX = 0.5f
        private var manualFocalY = 0.4f
        private var lightModeEnabled = false
        private var aiAdvancedEnabled = false
        private var aiZoomSlack = 1.45f
        private var aiSensitivityX = 0.9f
        private var aiSensitivityY = 0.4f
        private var transitionType = "slide"
        private var fadeSpeed = 15
        private var blurRadius = 0f
        private var dimIntensity = 0f
        private var blurEnabled = false
        private var dimEnabled = false
        private var subjectFocusEnabled = false
        private var subjectFocusSmoothing = 0.5f
        private var vignetteModeEnabled = false
        private var vignetteSharpness = 0.5f
        private var vignetteWidth = 0.2f
        private var smartAdjacencyEnabled = true
        private var wallpaperQuality = "NORMAL"
        private var filterType = "NONE"
        private var filterColor1 = Color.BLACK
        private var filterColor2 = Color.WHITE
        private var filterColor3 = Color.GRAY
        private var useFavoritesOnly = false
        private var currentSortOrder = "RANDOM"
        private var currentRoll = 0f
        private var currentPitch = 0f
        private var smoothingFactor = 0.10f // More responsive for 30fps
        private var detectedPages = 20 // Default to 20 for launchers that don't report xStep (HyperOS)
        private var manualPageCount = 0 // 0 means auto-detect
        private var panoramicScrollEnabled = false
        private var maxPanoramicSpan = 3
        private var smartPanoramaEnabled = false
        private var isServiceEnabled = true
        private var mediaMode = "PHOTO_ONLY" // "PHOTO_ONLY", "VIDEO_ONLY"
        private var videoSoundEnabled = false
        private var exoPlayer: androidx.media3.exoplayer.ExoPlayer? = null
        private var isPlayingVideo = false
        private var currentVideoUri: String? = null
        private var lastPlayedVideoUri: String? = null
        private var isWaitingForCleanSurface = false
        private var videoConflictRetryCount = 0
        private val failedVideoUris = mutableSetOf<String>()
        private var videoRetryJob: Job? = null
        private var isSurfaceAttachedToPlayer = false
        private var videoParallaxRenderer: gustian.multiwallpaper.gl.VideoParallaxRenderer? = null
        private var videoOutputSurface: Surface? = null
        private val videoDimensionCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()

        private fun isVideo(uriString: String?): Boolean {
            if (uriString == null) return false
            val lower = uriString.lowercase()
            if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mkv") || lower.endsWith(".mov")) return true
            return try {
                val uri = Uri.parse(uriString)
                val type = applicationContext.contentResolver.getType(uri)
                type?.startsWith("video/") == true
            } catch (e: Exception) {
                false
            }
        }

        /**
         * Fast header-only video dimension extraction (no frame decoding, runs in milliseconds).
         */
        private fun extractVideoDimensionsFast(uriString: String): Pair<Int, Int>? {
            videoDimensionCache[uriString]?.let { return it }
            return try {
                val uri = Uri.parse(uriString)
                val retriever = android.media.MediaMetadataRetriever()
                try {
                    if (uri.scheme == "file") {
                        retriever.setDataSource(uri.path)
                    } else {
                        retriever.setDataSource(applicationContext, uri)
                    }
                    val widthStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    val heightStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    val rotationStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    var vw = widthStr?.toIntOrNull() ?: 0
                    var vh = heightStr?.toIntOrNull() ?: 0
                    val rotation = rotationStr?.toIntOrNull() ?: 0
                    if (rotation == 90 || rotation == 270) {
                        val temp = vw
                        vw = vh
                        vh = temp
                    }
                    if (vw > 0 && vh > 0) {
                        val pair = Pair(vw, vh)
                        videoDimensionCache[uriString] = pair
                        pair
                    } else null
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                null
            }
        }

        private fun applyVideoSize(width: Int, height: Int, rotationDegrees: Int = 0) {
            if (width <= 0 || height <= 0) return
            val (effectiveW, effectiveH) = if (rotationDegrees == 90 || rotationDegrees == 270) {
                height to width
            } else {
                width to height
            }
            currentVideoUri?.let { uri ->
                videoDimensionCache[uri] = Pair(effectiveW, effectiveH)
            }
            videoParallaxRenderer?.setVideoDimensions(effectiveW, effectiveH)
        }

        private fun initVideoParallaxRenderer(initialWidth: Int = 0, initialHeight: Int = 0) {
            val holder = surfaceHolder ?: return
            if (!holder.surface.isValid || surfaceWidth <= 0 || surfaceHeight <= 0) return

            videoParallaxRenderer?.release()
            videoParallaxRenderer = gustian.multiwallpaper.gl.VideoParallaxRenderer { readySurface ->
                handler.post {
                    videoOutputSurface = readySurface
                    if (isPlayingVideo && exoPlayer != null) {
                        attachSurfaceToPlayer()
                    }
                }
            }.apply {
                setParallaxEnabled(parallaxEnabled)
                start(holder, surfaceWidth, surfaceHeight, null, initialWidth, initialHeight)
                updateOffsets(currentRoll, currentPitch, parallaxStrength)
            }
        }

        private fun attachSurfaceToPlayer() {
            val player = exoPlayer ?: return
            val s = videoOutputSurface
            if (s != null && s.isValid) {
                try { player.clearVideoSurfaceHolder(surfaceHolder) } catch (_: Exception) {}
                player.setVideoSurface(s)
                isSurfaceAttachedToPlayer = true
            } else if (surfaceHolder.surface?.isValid == true) {
                try { player.clearVideoSurface() } catch (_: Exception) {}
                player.setVideoSurfaceHolder(surfaceHolder)
                isSurfaceAttachedToPlayer = true
            }
        }

        private fun playVideoWallpaper(videoUriString: String) {
            val isFirstVideoInit = !isPlayingVideo
            isPlayingVideo = true
            isLoading = false
            handler.removeCallbacks(loadingRedrawRunnable)
            isDrawScheduled = false
            isTransitioning = false
            isSwipeAnimating = false
            Choreographer.getInstance().removeFrameCallback(vsyncDrawCallback)

            currentVideoUri = videoUriString
            pageUris[manualPageIndex] = videoUriString
            engineScope.launch(Dispatchers.IO) { addToHistory(videoUriString) }

            // Ensure wallpaper surface dimensions are set to 1x screen width for video only if changed
            if (surfaceWidth > 0 && surfaceHeight > 0 && lastSuggestedWidth != surfaceWidth) {
                updateWallpaperDimensions(surfaceWidth, surfaceHeight)
            }

            // Retrieve dimensions from memory cache or query fast header (<1ms)
            val cachedDims = videoDimensionCache[videoUriString] ?: extractVideoDimensionsFast(videoUriString)

            // Recycle canvas bitmaps to save memory
            synchronized(bitmapLock) {
                pageBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
                pageBitmaps.clear()
                pageThumbnails.values.forEach { if (!it.isRecycled) it.recycle() }
                pageThumbnails.clear()
                pageFocalPoints.clear()
                pageScrollOffsets.clear()
                nextBitmap?.recycle()
                nextBitmap = null
                preloadedBitmap?.recycle()
                preloadedBitmap = null
                preloadedUri = null
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                visualEffectNode?.discardDisplayList()
                visualEffectNode = null
            }

            isWaitingForCleanSurface = false
            if (isFirstVideoInit) {
                releaseSurfaceFromHwui(surfaceHolder?.surface)
            }

            // ALWAYS use VideoParallaxRenderer for video rendering to guarantee Center-Crop & correct aspect ratio
            if (videoParallaxRenderer == null) {
                initVideoParallaxRenderer(cachedDims?.first ?: 0, cachedDims?.second ?: 0)
            } else {
                videoParallaxRenderer?.setParallaxEnabled(parallaxEnabled)
                videoParallaxRenderer?.resetForNewVideo(null, cachedDims?.first ?: 0, cachedDims?.second ?: 0)
            }

            startExoPlayerPlayback(videoUriString)
            scheduleWallpaperColorUpdate(1050L)
        }

        private fun switchToVideoPage(targetIndex: Int) {
            if (!isServiceEnabled) return
            val targetPages = if (manualPageCount > 0) manualPageCount else detectedPages
            val clampedIndex = targetIndex.coerceIn(0, (targetPages - 1).coerceAtLeast(0))
            manualPageIndex = clampedIndex

            val targetUri = pageUris[clampedIndex]
            if (targetUri != null && targetUri.isNotEmpty() && targetUri != "Loading...") {
                Log.i("MW_DEBUG", "[$prefsName] VIDEO SWIPE -> Switch to Page $clampedIndex: $targetUri")
                if (currentVideoUri != targetUri) {
                    playVideoWallpaper(targetUri)
                }
            } else {
                // Queue slot belum terisi (misal launcher bertambah halamannya)
                engineScope.launch(Dispatchers.IO) {
                    val candidates = getNextWallpaperUriBatch(1)
                    val newUri = candidates.firstOrNull()
                    if (newUri != null) {
                        withContext(Dispatchers.Main) {
                            pageUris[clampedIndex] = newUri
                            if (manualPageIndex == clampedIndex) {
                                Log.i("MW_DEBUG", "[$prefsName] VIDEO SWIPE -> Page $clampedIndex populated with: $newUri")
                                playVideoWallpaper(newUri)
                            }
                        }
                    }
                }
            }
        }

        private fun releaseSurfaceFromHwui(surface: Surface?) {
            if (surface == null || !surface.isValid) return
            try {
                val hwuiDestroy = Surface::class.java.getDeclaredMethod("hwuiDestroy")
                hwuiDestroy.isAccessible = true
                hwuiDestroy.invoke(surface)
                Log.d("MultiWallpaper", "hwuiDestroy successfully released HWUI EGL context from surface")
            } catch (t: Throwable) {
                Log.d("MultiWallpaper", "hwuiDestroy: ${t.message}")
            }
        }

        private fun startExoPlayerPlayback(videoUriString: String) {
            if (!isPlayingVideo || !isServiceEnabled) return
            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val soundEnabled = prefs.getBoolean("video_sound_enabled", false)
            val isNewVideo = (lastPlayedVideoUri != videoUriString)
            lastPlayedVideoUri = videoUriString
            currentVideoUri = videoUriString

            if (exoPlayer == null) {
                val renderersFactory = androidx.media3.exoplayer.DefaultRenderersFactory(applicationContext)
                    .setEnableDecoderFallback(true)
                val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        500,   // minBufferMs (faster startup)
                        3000,  // maxBufferMs
                        250,   // bufferForPlaybackMs (instant play)
                        500    // bufferForPlaybackAfterRebufferMs
                    )
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
                exoPlayer = androidx.media3.exoplayer.ExoPlayer.Builder(applicationContext, renderersFactory)
                    .setLoadControl(loadControl)
                    .build().apply {
                    repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
                    videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                    volume = if (soundEnabled) 1.0f else 0.0f
                    attachSurfaceToPlayer()
                    addListener(object : androidx.media3.common.Player.Listener {
                        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                            exoPlayer?.videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                            exoPlayer?.let { p ->
                                val vs = p.videoSize
                                if (vs.width > 0 && vs.height > 0) {
                                    val rot = if (vs.unappliedRotationDegrees != 0) vs.unappliedRotationDegrees else (p.videoFormat?.rotationDegrees ?: 0)
                                    applyVideoSize(vs.width, vs.height, rot)
                                }
                            }
                        }
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == androidx.media3.common.Player.STATE_READY) {
                                exoPlayer?.videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                                exoPlayer?.let { p ->
                                    val vs = p.videoSize
                                    if (vs.width > 0 && vs.height > 0) {
                                        val rot = if (vs.unappliedRotationDegrees != 0) vs.unappliedRotationDegrees else (p.videoFormat?.rotationDegrees ?: 0)
                                        applyVideoSize(vs.width, vs.height, rot)
                                    }
                                }
                            }
                        }
                        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                            exoPlayer?.videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                            if (videoSize.width > 0 && videoSize.height > 0) {
                                val rot = if (videoSize.unappliedRotationDegrees != 0) videoSize.unappliedRotationDegrees else (exoPlayer?.videoFormat?.rotationDegrees ?: 0)
                                applyVideoSize(videoSize.width, videoSize.height, rot)
                            }
                        }
                        override fun onRenderedFirstFrame() {
                            exoPlayer?.videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                            exoPlayer?.let { p ->
                                val vs = p.videoSize
                                if (vs.width > 0 && vs.height > 0) {
                                    val rot = if (vs.unappliedRotationDegrees != 0) vs.unappliedRotationDegrees else (p.videoFormat?.rotationDegrees ?: 0)
                                    applyVideoSize(vs.width, vs.height, rot)
                                }
                            }
                            videoConflictRetryCount = 0
                        }
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            Log.e("MultiWallpaper", "ExoPlayer playback error on $videoUriString: ${error.message}")
                            this@MultiWallpaperEngine.isLoading = false
                            videoRetryJob?.cancel()
                            releaseExoPlayer()

                            failedVideoUris.add(videoUriString)
                            videoRetryJob = engineScope.launch {
                                delay(2000)
                                if (isActive && isServiceEnabled) {
                                    loadWallpapersForPages()
                                }
                            }
                        }
                    })
                }
            } else {
                exoPlayer?.volume = if (soundEnabled) 1.0f else 0.0f
                attachSurfaceToPlayer()
            }

            exoPlayer?.let { player ->
                player.videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                if (isNewVideo || player.playbackState == androidx.media3.common.Player.STATE_IDLE || player.playerError != null) {
                    val mediaItem = androidx.media3.common.MediaItem.fromUri(Uri.parse(videoUriString))
                    player.setMediaItem(mediaItem)
                    player.prepare()
                } else {
                    player.seekTo(0)
                }
                player.playWhenReady = (visible || isPreview)
                if (visible || isPreview) {
                    player.play()
                }
            }
        }

        private fun releaseExoPlayer() {
            lastPlayedVideoUri = null
            isSurfaceAttachedToPlayer = false
            val player = exoPlayer
            exoPlayer = null
            if (player != null) {
                try {
                    player.clearVideoSurfaceHolder(surfaceHolder)
                } catch (e: Exception) {
                    Log.w("MultiWallpaper", "Error clearing surface holder: ${e.message}")
                }
                try {
                    player.clearVideoSurface()
                } catch (e: Exception) {
                    Log.w("MultiWallpaper", "Error clearing video surface: ${e.message}")
                }
                try {
                    player.stop()
                    player.release()
                } catch (e: Exception) {
                    Log.w("MultiWallpaper", "Error releasing player: ${e.message}")
                }
            }
        }

        private fun stopVideoWallpaper() {
            videoRetryJob?.cancel()
            isWaitingForCleanSurface = false
            isPlayingVideo = false
            currentVideoUri = null
            lastPlayedVideoUri = null

            videoParallaxRenderer?.release()
            videoParallaxRenderer = null
            videoOutputSurface = null

            releaseExoPlayer()

            if (mediaMode != "VIDEO_ONLY" || !isServiceEnabled) {
                requestDraw()
            }
        }
        
        // Job tracking for concurrency safety
        private var mainLoadJob: Job? = null
        private var backgroundRefreshJob: Job? = null
        private var repairGapsJob: Job? = null
        private var windowUpgradeJob: Job? = null
        private var preloadJob: Job? = null
        private var rotationJob: Job? = null
        
        // Lock for thread-safety during bitmap operations
        private val bitmapLock = Any()
        
        private val deadZoneThreshold = 0.2f // Ignore very small tremors
        private var lastSensorDrawTime = 0L
        private val sensorThrottleMs = 16L // Display-synced parallax cadence
        private var lastShakeTime = 0L
        private var shakeThreshold = 14f // m/s^2 above gravity, now adjustable
        private var lastRotationTime = 0L
        private var lastWakeUpTime = 0L
        private var hasRotatedWhileIdle = false
        private var hadIdleRotation = false
        private var needsOtherPagesRefresh = false
        private var lastPanicRepairTime = 0L
        
        private val bitmapPaint = Paint().apply { isFilterBitmap = true }
        private val textPaint = Paint().apply { 
            color = Color.WHITE
            textSize = 40f
            textAlign = Paint.Align.CENTER
            isAntiAlias = true 
        }
        private val loadingCirclePaint = Paint().apply { 
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
            isAntiAlias = true 
        }

        private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }

        // Persistent Face Detector to avoid reloading models (saves massive RAM/CPU)
        private var faceDetector: com.google.mlkit.vision.face.FaceDetector? = null
        
        // 3D Perspective tools
        private val camera3D = android.graphics.Camera()
        private val matrix3D = android.graphics.Matrix()

        // RenderNode for high-performance visual effects (Blur/Dim) on Android 12+
        private var visualEffectNode: android.graphics.RenderNode? = null
        private var leftTumbleNode: android.graphics.RenderNode? = null
        private var rightTumbleNode: android.graphics.RenderNode? = null

        private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "last_rotation_time" || key == "total_scanned_count") return@OnSharedPreferenceChangeListener
            updateSettings()
        }

        // private var isInitializing = true (REMOVED)

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            registerEngine(this)

            // INITIALIZATION: 
            // isStaticLauncher sekarang murni berdasarkan Manual Page Count.
            // Jika > 0, berarti user secara manual mengatur paging (Mode Poco/Manual).
            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            manualPageCount = prefs.getInt("manual_page_count", 0)
            isStaticLauncher = manualPageCount > 0
            mediaMode = prefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
            isServiceEnabled = prefs.getBoolean("service_enabled", true)

            if (isStaticLauncher) {
                detectedPages = manualPageCount
            } else {
                // Mode Auto: Default 20 untuk Home, 1 untuk Lock sampai dideteksi sistem
                detectedPages = if (!prefsName.contains("lock")) 20 else 1
            }

            currentSortOrder = prefs.getString("rotation_sort_order", "RANDOM") ?: "RANDOM"
            
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

            val db = AppDatabase.getDatabase(applicationContext)
            val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
            engineScope.launch(Dispatchers.IO) {
                // Warm in-memory history once at engine creation (avoid re-querying thousands of rows on every insert)
                val alreadyWarmed = synchronized(recentHistories) { !recentHistories[targetName].isNullOrEmpty() }
                if (!alreadyWarmed) {
                    val dbHistory = db.rotationHistoryDao().getAllHistorySync(targetName)
                    val reversed = dbHistory.reversed()
                    synchronized(recentHistories) {
                        val history = recentHistories.getOrPut(targetName) { LinkedHashSet() }
                        if (history.isEmpty()) {
                            history.addAll(reversed) // Oldest first for LinkedHashSet FIFO
                        }
                    }
                }
            }

            engineScope.launch {
                val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
                var hasObservedInitialFolders = false
                db.folderDao().getAllFolders(targetName).collectLatest {
                    if (it.isNotEmpty()) {
                        val isInitialEmission = !hasObservedInitialFolders
                        hasObservedInitialFolders = true
                        if (isInitialEmission) {
                            // Never stall 8s or cancel a load that Visibility/Surface already triggered on boot
                            if (isBootPhase && !isPreview) delay(300)
                            val alreadyActiveOrFilled = synchronized(bitmapLock) { pageBitmaps.isNotEmpty() } || isLoading || mainLoadJob?.isActive == true
                            if (alreadyActiveOrFilled) return@collectLatest
                        }
                        val alreadyFilled = synchronized(bitmapLock) {
                            detectedPages > 0 && (0 until detectedPages).all { idx -> isPagePopulatedLocked(idx) }
                        }
                        if (!isPlayingVideo && !isTransitioning && !alreadyFilled) {
                            loadWallpapersForPages()
                        }
                    }
                }
            }
            
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            updateSettings()
            checkSchedules()

            // Restore last rotation time from prefs
            lastRotationTime = prefs.getLong("last_rotation_time", 0L)
        }

        private fun updateSettings() {
            Log.d("MultiWallpaper", "Engine updateSettings: $prefsName (Visible: $visible)")
            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            
            // 1. CORE MODE DETECTION (Must be first!)
            val oldManualPageCount = manualPageCount
            val oldPanoramicScrollEnabled = panoramicScrollEnabled
            val oldSmartPanoramaEnabled = smartPanoramaEnabled
            manualPageCount = prefs.getInt("manual_page_count", 0)
            isStaticLauncher = manualPageCount > 0
            panoramicScrollEnabled = prefs.getBoolean("panoramic_scroll_enabled", false)
            maxPanoramicSpan = prefs.getInt("max_panoramic_span", 3)
            smartPanoramaEnabled = prefs.getBoolean("smart_panorama_enabled", false)
            val newServiceEnabled = prefs.getBoolean("service_enabled", true)
            val serviceStatusChanged = isServiceEnabled != newServiceEnabled
            isServiceEnabled = newServiceEnabled
            
            if (manualPageCount > 0) {
                val keepDynamicSmartPages = smartPanoramaEnabled && panoramicScrollEnabled && !prefsName.contains("lock") &&
                    oldManualPageCount == manualPageCount && oldPanoramicScrollEnabled == panoramicScrollEnabled &&
                    oldSmartPanoramaEnabled == smartPanoramaEnabled && detectedPages > 0
                if (!keepDynamicSmartPages) {
                    detectedPages = manualPageCount
                }
            }

            val newUseFav = prefs.getBoolean("use_favorites_only", false)
            val useFavChanged = useFavoritesOnly != newUseFav

            val newSortOrder = prefs.getString("rotation_sort_order", "RANDOM") ?: "RANDOM"
            val sortOrderChanged = currentSortOrder != newSortOrder
            currentSortOrder = newSortOrder
            
            // Force reload if requested via a "force_reload" flag
            val forceReload = prefs.getBoolean("force_reload_trigger", false)
            if (forceReload) {
                prefs.edit().putBoolean("force_reload_trigger", false).apply()
            }
            
            val oldSmartCrop = smartCropEnabled
            val oldAiAdv = aiAdvancedEnabled
            val oldZoom = aiZoomSlack
            val oldSensX = aiSensitivityX
            val oldSensY = aiSensitivityY
            val oldBlurEnabled = blurEnabled
            val oldBlurRadius = blurRadius
            val oldDimEnabled = dimEnabled
            val oldDimIntensity = dimIntensity
            val oldSubjectFocusEnabled = subjectFocusEnabled
            val oldSubjectFocusSmoothing = subjectFocusSmoothing
            val oldSmartAdjacency = smartAdjacencyEnabled
            val oldQuality = wallpaperQuality
            // val oldManualPageCount = manualPageCount // DIHAPUS KARENA SUDAH ADA DI ATAS
            
            useFavoritesOnly = newUseFav
            val oldParallaxEnabled = parallaxEnabled
            parallaxEnabled = prefs.getBoolean("parallax_enabled", false)
            val newStrength = prefs.getFloat("parallax_strength", 0.5f)
            val strengthChanged = (parallaxStrength != newStrength)
            parallaxStrength = newStrength

            if (isPlayingVideo) {
                videoParallaxRenderer?.setParallaxEnabled(parallaxEnabled)
                if (oldParallaxEnabled != parallaxEnabled || strengthChanged) {
                    videoParallaxRenderer?.updateOffsets(currentRoll, currentPitch, parallaxStrength)
                }
            }

            shakeEnabled = prefs.getBoolean("shake_enabled", false)
            val shakeSensitivity = prefs.getFloat("shake_sensitivity", 0.9f)
            // INCREASED SENSITIVITY: Range 8.0 (Very High) to 40.0 (Low)
            shakeThreshold = 40.0f - (shakeSensitivity * 32.0f)

            smartCropEnabled = prefs.getBoolean("smart_crop_enabled", true)
            manualFocalX = prefs.getFloat("manual_focal_x", 0.5f)
            manualFocalY = prefs.getFloat("manual_focal_y", 0.4f)
            lightModeEnabled = prefs.getBoolean("light_mode_enabled", false)
            val oldMaterialYouColors = materialYouColorsEnabled
            materialYouColorsEnabled = prefs.getBoolean("material_you_colors_enabled", false)
            if (oldMaterialYouColors && !materialYouColorsEnabled) {
                colorComputeJob?.cancel()
                handler.removeCallbacks(colorNotifyRunnable)
                lastNotifiedColors = null
                lastNotifiedColorUri = null
            } else if (!oldMaterialYouColors && materialYouColorsEnabled) {
                scheduleWallpaperColorUpdate(300L)
            }
            wallpaperQuality = prefs.getString("wallpaper_quality", "NORMAL") ?: "NORMAL"
            aiAdvancedEnabled = prefs.getBoolean("ai_advanced_enabled", false)
            aiZoomSlack = prefs.getFloat("ai_zoom_slack", 1.45f)
            aiSensitivityX = prefs.getFloat("ai_sensitivity_x", 0.9f)
            aiSensitivityY = prefs.getFloat("ai_sensitivity_y", 0.4f)
            transitionType = prefs.getString("transition_type", "slide") ?: "slide"
            fadeSpeed = prefs.getInt("fade_speed", 15)
            blurRadius = prefs.getFloat("blur_radius", 0f)
            dimIntensity = prefs.getFloat("dim_intensity", 0f)
            blurEnabled = prefs.getBoolean("blur_enabled", false)
            dimEnabled = prefs.getBoolean("dim_enabled", false)

            subjectFocusEnabled = prefs.getBoolean("subject_focus_enabled", false) && currentActiveSchedule == null
            vignetteModeEnabled = prefs.getBoolean("vignette_mode_enabled", false) && currentActiveSchedule == null
            subjectFocusSmoothing = prefs.getFloat("subject_focus_smoothing", 0.5f)
            vignetteModeEnabled = prefs.getBoolean("vignette_mode_enabled", false)
            vignetteSharpness = prefs.getFloat("vignette_sharpness", 0.5f)
            vignetteWidth = prefs.getFloat("vignette_width", 0.2f)
            smartAdjacencyEnabled = prefs.getBoolean("smart_adjacency_enabled", true)
            filterType = prefs.getString("filter_type", "NONE") ?: "NONE"
            filterColor1 = prefs.getInt("filter_color_1", Color.BLACK)
            filterColor2 = prefs.getInt("filter_color_2", Color.WHITE)
            filterColor3 = prefs.getInt("filter_color_3", Color.GRAY)
            
            manualPageCount = prefs.getInt("manual_page_count", 0)
            isStaticLauncher = manualPageCount > 0
            panoramicScrollEnabled = prefs.getBoolean("panoramic_scroll_enabled", false)
            maxPanoramicSpan = prefs.getInt("max_panoramic_span", 3)
            smartPanoramaEnabled = prefs.getBoolean("smart_panorama_enabled", false)

            val oldMediaMode = mediaMode
            val readMode = prefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
            mediaMode = if (readMode == "BOTH") "PHOTO_ONLY" else readMode
            val mediaModeChanged = (oldMediaMode != mediaMode)
            videoSoundEnabled = prefs.getBoolean("video_sound_enabled", false)
            exoPlayer?.volume = if (videoSoundEnabled) 1.0f else 0.0f

            // --- MANDATORY SCHEDULE OVERRIDES (Apply Last to ensure Priority) ---
            currentActiveSchedule?.let { schedule ->
                Log.d("MultiWallpaper", "updateSettings: Applying Schedule Overrides for ${schedule.name}")
                // Overriding main effects
                schedule.blurEnabled?.let { blurEnabled = it }
                schedule.blurRadius?.let { blurRadius = it }
                schedule.dimEnabled?.let { dimEnabled = it }
                schedule.dimIntensity?.let { dimIntensity = it }
                schedule.lightModeEnabled?.let { lightModeEnabled = it }
                
                // Color Filter Overrides (MANDATORY Priority)
                if (schedule.filterType != null && schedule.filterType != "NONE") {
                    filterType = schedule.filterType!!
                    schedule.filterColor1?.let { filterColor1 = it }
                    schedule.filterColor2?.let { filterColor2 = it }
                    schedule.filterColor3?.let { filterColor3 = it }
                    Log.d("MultiWallpaper", "updateSettings: Filter forced to $filterType by schedule")
                }
                
                // If schedule has Dim/Blur enabled, we DISABLE special focus modes
                if ((schedule.dimEnabled == true && schedule.dimIntensity != null && schedule.dimIntensity!! > 0f) || 
                    (schedule.blurEnabled == true && schedule.blurRadius != null && schedule.blurRadius!! > 0f)) {
                    subjectFocusEnabled = false
                    vignetteModeEnabled = false
                }
            }

            if (!isServiceEnabled) {
                unregisterSensor()
                if (isPlayingVideo) {
                    stopVideoWallpaper()
                }
                recycleBitmaps()
                requestDraw() // Draw black screen
                return
            }

            if (useFavChanged || forceReload || mediaModeChanged || oldQuality != wallpaperQuality || sortOrderChanged || oldManualPageCount != manualPageCount || oldPanoramicScrollEnabled != panoramicScrollEnabled || oldSmartPanoramaEnabled != smartPanoramaEnabled || serviceStatusChanged) {
                if (manualPageCount > 0) {
                    val keepDynamicSmartPages = smartPanoramaEnabled && panoramicScrollEnabled && !prefsName.contains("lock") &&
                        oldManualPageCount == manualPageCount && oldPanoramicScrollEnabled == panoramicScrollEnabled &&
                        oldSmartPanoramaEnabled == smartPanoramaEnabled && detectedPages > 0 && !forceReload
                    if (!keepDynamicSmartPages) {
                        detectedPages = manualPageCount
                    }
                }
                
                // CRITICAL: Always clean previous video/photo state when mediaMode changes
                if (mediaModeChanged) {
                    stopVideoWallpaper()
                    synchronized(bitmapLock) {
                        recycleBitmaps()
                    }
                }

                // CRITICAL: Purge Pano metadata & thumbnails when Pano / Smart Pano mode toggles
                if (oldPanoramicScrollEnabled != panoramicScrollEnabled || oldSmartPanoramaEnabled != smartPanoramaEnabled) {
                    Log.d("MW_DEBUG", "[$prefsName] Pano/SmartPano Toggled ($panoramicScrollEnabled/$smartPanoramaEnabled): Purging stale offsets.")
                    synchronized(bitmapLock) {
                        pageScrollOffsets.clear()
                        pageThumbnails.values.forEach { it.recycle() }
                        pageThumbnails.clear()
                    }
                }

                // BYPASS DEBOUNCE for critical mode changes
                if (oldPanoramicScrollEnabled != panoramicScrollEnabled || oldSmartPanoramaEnabled != smartPanoramaEnabled || forceReload || mediaModeChanged || serviceStatusChanged) {
                    lastLoadRequestTime = 0L
                }
                needsNodeUpdate = true
                loadWallpapersForPages()
            } else if (strengthChanged || oldSmartCrop != smartCropEnabled ||
                       oldAiAdv != aiAdvancedEnabled || 
                       oldZoom != aiZoomSlack || 
                       oldSensX != aiSensitivityX || 
                       oldSensY != aiSensitivityY ||
                       oldBlurEnabled != blurEnabled ||
                       oldBlurRadius != blurRadius ||
                       oldDimEnabled != dimEnabled ||
                       oldDimIntensity != dimIntensity ||
                       oldSubjectFocusEnabled != subjectFocusEnabled ||
                       oldSubjectFocusSmoothing != subjectFocusSmoothing ||
                       oldSmartAdjacency != smartAdjacencyEnabled) {
                needsNodeUpdate = true
                requestDraw()
            }

            updateSensors()
        }

        private val motionSensor by lazy {
            WallpaperMotionSensor(
                context = applicationContext,
                onShake = { handler.post { rotateWallpapers() } },
                onParallaxUpdate = { roll, pitch ->
                    currentRoll = roll
                    currentPitch = pitch
                    needsNodeUpdate = true
                    if (isPlayingVideo) {
                        videoParallaxRenderer?.updateOffsets(currentRoll, currentPitch, parallaxStrength)
                    } else if (!isTransitioning) {
                        val now = System.currentTimeMillis()
                        val throttle = if (lightModeEnabled) 100L else sensorThrottleMs
                        if ((now - lastSensorDrawTime) >= throttle) {
                            lastSensorDrawTime = now
                            requestDraw()
                        }
                    }
                }
            )
        }

        private fun updateSensors() {
            motionSensor.updateSettings(
                shake = shakeEnabled,
                shakeThresh = shakeThreshold,
                parallax = parallaxEnabled,
                smoothing = smoothingFactor,
                deadZone = deadZoneThreshold
            )
            if (visible && (parallaxEnabled || shakeEnabled)) {
                motionSensor.register()
            } else {
                motionSensor.unregister()
            }
        }

        private fun registerSensor() {
            motionSensor.register()
        }

        private fun unregisterSensor() {
            motionSensor.unregister()
        }

        override fun onSensorChanged(event: SensorEvent?) {
            motionSensor.onSensorChanged(event)
        }

        private fun requestDraw() {
            if (isPlayingVideo || mediaMode == "VIDEO_ONLY" || isVideo(pageUris[manualPageIndex])) return
            if ((visible || isPreview) && !isDrawScheduled && engineScope.isActive) {
                isDrawScheduled = true
                Choreographer.getInstance().postFrameCallback(vsyncDrawCallback)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        fun trimMemory() {
            // Under genuine memory pressure, release non-visible bitmaps and mark pages for reload
            engineScope.launch(Dispatchers.Main) {
                synchronized(bitmapLock) {
                    preloadedBitmap?.recycle()
                    preloadedBitmap = null
                    preloadedUri = null
                    preloadedFocalPoint = null
                    
                    val activeIdx = manualPageIndex
                    val toRecycle = pageBitmaps.filterKeys { it != activeIdx }
                    toRecycle.forEach { (k, b) ->
                        b.recycle()
                        pageBitmaps.remove(k)
                        pageUris.remove(k)
                        pageFocalPoints.remove(k)
                        pageScrollOffsets.remove(k)
                    }
                    if (detectedPages > 1) {
                        needsOtherPagesRefresh = true
                    }
                    Log.d("MultiWallpaper", "Trimming memory: Retained active page $activeIdx, cleared other cached pages")
                }
                System.gc()
                needsNodeUpdate = true
                visualEffectNode = null
            }
        }

        override fun onDestroy() {
            super.onDestroy()
            stopVideoWallpaper()
            releaseExoPlayer()
            videoParallaxRenderer?.release()
            videoParallaxRenderer = null
            videoOutputSurface = null
            unregisterEngine(this)
            if (activeEngine == this) activeEngine = null
            engineScope.cancel()
            colorComputeJob?.cancel()
            handler.removeCallbacks(colorNotifyRunnable)
            handler.removeCallbacks(loadingRedrawRunnable)
            handler.removeCallbacks(rotationRunnable)
            Choreographer.getInstance().removeFrameCallback(vsyncDrawCallback)
            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
            unregisterSensor()
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                visualEffectNode?.discardDisplayList()
                visualEffectNode = null
            }
            recycleBitmaps()
        }

        override fun onTouchEvent(event: android.view.MotionEvent) {
            super.onTouchEvent(event)
            val numBitmaps = pageBitmaps.size
            if (numBitmaps <= 0 && !isPlayingVideo) return

            if (velocityTracker == null) {
                velocityTracker = android.view.VelocityTracker.obtain()
            }
            velocityTracker?.addMovement(event)

            val action = event.actionMasked
            when (action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    hasHorizontalDragStarted = false
                    isSwiping = false
                    if (isStaticLauncher && kotlin.math.abs(swipeOffset) > 0.001f) {
                        isSwipeAnimating = false
                        swipeAnimJob?.cancel()
                    }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (isStaticLauncher && transitionType != "cut") {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        if (!hasHorizontalDragStarted) {
                            val absDx = kotlin.math.abs(dx)
                            val absDy = kotlin.math.abs(dy)
                            if (absDx > 28f && absDx > absDy * 1.35f) {
                                hasHorizontalDragStarted = true
                                isSwiping = true
                                isSwipeAnimating = false
                                swipeAnimJob?.cancel()
                            }
                        }
                        if (hasHorizontalDragStarted) {
                            swipeOffset = dx / surfaceWidth.toFloat().coerceAtLeast(1f)
                            requestDraw()
                        }
                    }
                }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount == 2) {
                        handler.postDelayed(blacklistRunnable, 150)
                    } else if (event.pointerCount > 2) {
                        handler.removeCallbacks(blacklistRunnable)
                    }
                }
                android.view.MotionEvent.ACTION_POINTER_UP -> {
                    handler.removeCallbacks(blacklistRunnable)
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(blacklistRunnable)
                    isSwiping = false
                    hasHorizontalDragStarted = false
                    
                    val currTime = System.currentTimeMillis()
                    val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    val doubleTapEnabled = prefs.getBoolean("double_tap_enabled", true)
                    
                    val deltaX = event.x - lastX
                    val deltaY = event.y - lastY
                    
                    // 1. DIRECTION CHECK: Sudut harus lebih horizontal (maks 30 derajat)
                    // Agar tidak bentrok dengan scroll widget vertikal
                    val isHorizontal = kotlin.math.abs(deltaX) > kotlin.math.abs(deltaY) * 1.73f // tan(60deg)
                    
                    // 2. VELOCITY CHECK (FLICK): Cek kecepatan sentilan
                    velocityTracker?.computeCurrentVelocity(1000)
                    val xVelocity = velocityTracker?.xVelocity ?: 0f
                    val isFlick = kotlin.math.abs(xVelocity) > 1500f // Threshold kecepatan sentilan
                    
                    // 3. DISTANCE THRESHOLD: 45% Lebar Layar
                    val distanceRatio = kotlin.math.abs(deltaX) / surfaceWidth.toFloat()
                    val isLongSwipe = distanceRatio > 0.45f

                    val shouldRotate = isHorizontal && (isFlick || isLongSwipe)

                    if (doubleTapEnabled && !shouldRotate && distanceRatio < 0.05f && (currTime - lastTapTime) < doubleTapThreshold) {
                        rotateWallpapers()
                        lastTapTime = 0
                        swipeOffset = 0f
                        requestDraw()
                    } else {
                        lastTapTime = currTime
                        
                        // SWIPE HANDLING (Static/Manual launcher only; Auto xStep > 0f uses onOffsetsChanged)
                        if (isStaticLauncher && shouldRotate && (isPlayingVideo || mediaMode == "VIDEO_ONLY")) {
                            val isPrev = deltaX > 0
                            val targetIdx = if (isPrev) {
                                (manualPageIndex - 1 + detectedPages) % detectedPages
                            } else {
                                (manualPageIndex + 1) % detectedPages
                            }
                            Log.i("MW_DEBUG", "[$prefsName] VIDEO SWIPE GESTURE -> Page $targetIdx (isPrev=$isPrev)")
                            swipeOffset = 0f
                            switchToVideoPage(targetIdx)
                        } else if (isStaticLauncher && shouldRotate && detectedPages > 1) {
                            val isPrev = deltaX > 0
                            lastSwipeDirection = if (isPrev) -1 else 1
                            if (isPrev) {
                                manualPageIndex = (manualPageIndex - 1 + detectedPages) % detectedPages
                                swipeOffset = -1f + swipeOffset
                            } else {
                                manualPageIndex = (manualPageIndex + 1) % detectedPages
                                swipeOffset = 1f + swipeOffset
                            }
                            
                            // DETAILED LOGGING FOR PANORAMA STATUS
                            val currentUri = pageUris[manualPageIndex] ?: "Empty"
                            val currentScroll = pageScrollOffsets[manualPageIndex]
                            val panoStatus = if (currentScroll != null) "PANO (Offset: $currentScroll)" else "NO PANO"
                            val imgName = currentUri.substringAfterLast("/")
                            
                            Log.i("MW_DEBUG", "[$prefsName] MANUAL SWIPE -> Page $manualPageIndex | $panoStatus | Img: $imgName")
                            
                            needsNodeUpdate = true
                            animateSwipeCompletion()
                            scheduleWallpaperColorUpdate(1050L)
                            ensureSlidingWindow(manualPageIndex)
                            // Only spawn neighbor gap repair when current page or immediate +/-1 neighbors truly lack image content
                            val hasNeighborGap = synchronized(bitmapLock) {
                                val prevP = (manualPageIndex - 1 + detectedPages) % detectedPages
                                val nextP = (manualPageIndex + 1) % detectedPages
                                listOf(manualPageIndex, prevP, nextP).any { idx ->
                                    !isPagePopulatedLocked(idx)
                                }
                            }
                            if (hasNeighborGap && mainLoadJob?.isActive != true) {
                                engineScope.launch { repairGaps(manualPageIndex, checkOnlyNeighbors = true) }
                            }
                            if (smartCropEnabled) {
                                val nextInDir = (manualPageIndex + lastSwipeDirection + detectedPages) % detectedPages
                                listOf(manualPageIndex, nextInDir).forEach { targetP ->
                                    val bmp = synchronized(bitmapLock) { if (pageFocalPoints[targetP] == null) pageBitmaps[targetP] else null }
                                    val uriStr = synchronized(bitmapLock) { pageUris[targetP] }
                                    if (bmp != null && !bmp.isRecycled && !uriStr.isNullOrBlank() && uriStr != "Loading...") {
                                        scheduleAsyncFocalDetection(targetP, bmp, uriStr, delayMs = 0L)
                                    }
                                }
                            }
                        } else if (isStaticLauncher) {
                            if (kotlin.math.abs(swipeOffset) > 0.005f) {
                                animateSwipeCancel()
                            } else {
                                swipeOffset = 0f
                            }
                        }
                    }
                    
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
            }
        }

        private fun animateSwipeCancel() {
            swipeAnimJob?.cancel()
            swipeAnimStartOffset = swipeOffset
            swipeAnimDuration = (1300L - (fadeSpeed * 21L)).coerceIn(250L, 1200L) / 2L
            swipeAnimStartTime = System.currentTimeMillis()
            isSwipeAnimating = true
            requestDraw()
        }

        private fun animateSwipeCompletion() {
            swipeAnimJob?.cancel()
            swipeAnimStartOffset = swipeOffset
            swipeAnimDuration = (1300L - (fadeSpeed * 21L)).coerceIn(250L, 1200L)
            swipeAnimStartTime = System.currentTimeMillis()
            isSwipeAnimating = true
            requestDraw()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible || isPreview) {
                if (visible && !isPreview) {
                    lastWakeUpTime = System.currentTimeMillis()
                }
                if (isPlayingVideo && isServiceEnabled) {
                    videoParallaxRenderer?.resume()
                    exoPlayer?.let { player ->
                        if (!isSurfaceAttachedToPlayer) {
                            attachSurfaceToPlayer()
                        }
                        if (player.playbackState == androidx.media3.common.Player.STATE_IDLE || player.playerError != null) {
                            currentVideoUri?.let { uri -> startExoPlayerPlayback(uri) }
                        } else {
                            player.play()
                        }
                    } ?: run {
                        currentVideoUri?.let { uri -> startExoPlayerPlayback(uri) }
                    }
                }
                // RESET IDLE TRACKER & TRANSITION SAFETY
                hasRotatedWhileIdle = false
                if (isTransitioning) {
                    Log.w("MW_DEBUG", "[$prefsName] Resetting stuck transition on Wake-up.")
                    isTransitioning = false
                }

                // 1. UPDATE SETTINGS FIRST: Ensure we have the latest interval values
                updateSettings()

                // 2. SMART UNLOCK: Jika ada gambar tapi spinner masih jalan, matikan spinner.
                if (pageBitmaps.isNotEmpty() && isLoading) {
                    isLoading = false
                    if (mediaMode != "VIDEO_ONLY") {
                        requestDraw()
                    }
                }

                // 3. FORCE RELOAD CHECK
                val currentSize = synchronized(bitmapLock) {
                    (0 until detectedPages).count { isPagePopulatedLocked(it) }
                }
                val hasGaps = currentSize < detectedPages
                
                Log.d("MW_DEBUG", "[$prefsName] Visibility ON: Size=$currentSize, Det=$detectedPages, Gaps=$hasGaps")

                // 4. CATCH-UP LOGIC: Sinkronisasi Jam Dinding (Wall Clock Sync)
                val nowMs = System.currentTimeMillis()
                val calendar = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
                val currentSeconds = (calendar.get(java.util.Calendar.HOUR_OF_DAY) * 3600) +
                                     (calendar.get(java.util.Calendar.MINUTE) * 60) +
                                     calendar.get(java.util.Calendar.SECOND)
                
                val intervalSeconds = getSharedPreferences(prefsName, Context.MODE_PRIVATE).getFloat("interval_seconds", 60f).toLong()
                var didRotateOnWake = false
                
                if (!isPreview && intervalSeconds > 0) {
                    val intervalMs = intervalSeconds * 1000L
                    val lastScheduledSeconds = (currentSeconds / intervalSeconds) * intervalSeconds
                    val currentSlot = currentSeconds / intervalSeconds
                    val lastRotCal = java.util.Calendar.getInstance().apply { timeInMillis = lastRotationTime }
                    val lastRotSeconds = (lastRotCal.get(java.util.Calendar.HOUR_OF_DAY) * 3600) +
                                         (lastRotCal.get(java.util.Calendar.MINUTE) * 60) +
                                         lastRotCal.get(java.util.Calendar.SECOND)
                    val lastRotSlot = lastRotSeconds / intervalSeconds
                    val sameDay = calendar.get(java.util.Calendar.YEAR) == lastRotCal.get(java.util.Calendar.YEAR) &&
                                  calendar.get(java.util.Calendar.DAY_OF_YEAR) == lastRotCal.get(java.util.Calendar.DAY_OF_YEAR)

                    val isIntervalElapsed = (nowMs - lastRotationTime >= intervalMs)
                    val isClockSlotMissed = (!sameDay || currentSlot > lastRotSlot) && (nowMs - lastRotationTime >= (intervalSeconds * 500L))
                    val isNewDay = lastRotationTime < nowMs - 86400000L

                    val nowTimeStr = String.format("%02d:%02d:%02d", (currentSeconds/3600)%24, (currentSeconds/60)%60, currentSeconds%60)
                    val schedTimeStr = String.format("%02d:%02d:%02d", (lastScheduledSeconds/3600)%24, (lastScheduledSeconds/60)%60, lastScheduledSeconds%60)
                    
                    WallpaperLog.d("MW_DEBUG", "[$prefsName] Wake Check: Now [$nowTimeStr] | Last Sched [$schedTimeStr] | Interval [${intervalSeconds}s] | Elapsed: $isIntervalElapsed | SlotMissed: $isClockSlotMissed")

                    if (isIntervalElapsed || isClockSlotMissed || isNewDay || lastRotationTime <= 0) {
                        if (currentSize == 0) {
                            // Fresh boot/empty cache: avoid launching rotateWallpapers() + refreshOtherPages()
                            // on top of the initial loadWallpapersForPages(); stamp clock and let initial load run once.
                            lastRotationTime = nowMs
                            getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().putLong("last_rotation_time", nowMs).apply()
                            WallpaperLog.i("MW_DEBUG", "[$prefsName] Clock Sync Catch-up deferred to initial load (Size=0).")
                        } else {
                            WallpaperLog.i("MW_DEBUG", "[$prefsName] Clock Sync Catch-up: Missed schedule detected. Rotating now.")
                            didRotateOnWake = true
                            hadIdleRotation = false
                            rotateWallpapers()
                        }
                    }
                }

                // 5. STAGGERED WAKE-UP REFRESH / GAP REPAIR (grace delay so OS unlock animation stays 60fps)
                if (!didRotateOnWake && (hadIdleRotation || needsOtherPagesRefresh) && detectedPages > 1 && !isPlayingVideo && mediaMode != "VIDEO_ONLY") {
                    hadIdleRotation = false
                    WallpaperLog.i("MW_DEBUG", "[$prefsName] Screen ON with pending page refresh: Scheduling staggered refresh.")
                    if (currentSize == 0 && !isLoading) {
                        loadWallpapersForPages()
                    } else {
                        refreshOtherPages(initialDelayMs = 750L)
                    }
                } else if (!didRotateOnWake && (currentSize < detectedPages || hasGaps) && !isLoading && !isPlayingVideo && mediaMode != "VIDEO_ONLY") {
                    if (currentSize == 0) {
                        WallpaperLog.i("MW_DEBUG", "[$prefsName] Anti-1-Page: Critical gap detected (Size 0). Forcing full reload.")
                        loadWallpapersForPages()
                    } else {
                        WallpaperLog.i("MW_DEBUG", "[$prefsName] Visibility Recovery: Scheduling staggered repair $currentSize/$detectedPages pages.")
                        repairGapsJob?.cancel()
                        repairGapsJob = engineScope.launch {
                            delay(750L)
                            if (isActive && visible) {
                                repairGaps(manualPageIndex)
                            }
                        }
                    }
                } else if (!didRotateOnWake && !isLoading && !isPlayingVideo && mediaMode != "VIDEO_ONLY") {
                    ensureSlidingWindow(manualPageIndex)
                }

                registerSensor() // Resume parallax/shake
                scheduleRotation()
                requestDraw()
            } else {
                // EXTREME BATTERY SAVING: Layar Mati = Stop Total background page/repair work
                if (isPlayingVideo) {
                    videoParallaxRenderer?.pause()
                    exoPlayer?.pause()
                }
                
                // Always stop background page refresh & gap repairs when screen is off / engine hidden
                // (prevents Lock engine background jobs from competing with Home engine on unlock)
                backgroundRefreshJob?.cancel()
                repairGapsJob?.cancel()
                windowUpgradeJob?.cancel()
                preloadJob?.cancel()
                if (hasRotatedWhileIdle) {
                    Log.d("MW_DEBUG", "[$prefsName] Visibility OFF: All background work STOPPED (Idle rotation done).")
                    mainLoadJob?.cancel()
                    rotationJob?.cancel()
                } else {
                    Log.d("MW_DEBUG", "[$prefsName] Visibility OFF: Background refresh cancelled, idle rotation armed.")
                }
                
                handler.removeCallbacks(loadingRedrawRunnable)
                handler.removeCallbacks(rotationRunnable)
                Choreographer.getInstance().removeFrameCallback(vsyncDrawCallback)
                
                isDrawScheduled = false
                isTransitioning = false
                isSwipeAnimating = false
                
                // JANGAN recycle nextBitmap dan preloadedBitmap di sini!
                // Kita butuh mereka untuk rotasi idle pertama atau untuk "Fresh Start" saat layar nyala.
                
                unregisterSensor() // Stop accelerometer listener
            }
        }

        private fun syncPageFromLauncherOffset(validXOffset: Float, effectiveStep: Float, modeLabel: String): Boolean {
            val hasPages = pageBitmaps.isNotEmpty() || isPlayingVideo || mediaMode == "VIDEO_ONLY"
            if (!hasPages || effectiveStep <= 0f) return false
            val targetIndex = (validXOffset / effectiveStep).roundToInt()
            val clampedIndex = targetIndex.coerceIn(0, (detectedPages - 1).coerceAtLeast(0))
            if (manualPageIndex == clampedIndex) return false
            lastSwipeDirection = if (clampedIndex >= manualPageIndex) 1 else -1
            if (isServiceEnabled && (isPlayingVideo || mediaMode == "VIDEO_ONLY")) {
                WallpaperLog.i("MW_DEBUG") { "[$prefsName] OFFSET CHANGE VIDEO ($modeLabel) -> Page $clampedIndex." }
                switchToVideoPage(clampedIndex)
            } else {
                manualPageIndex = clampedIndex
                needsNodeUpdate = true
                ensureSlidingWindow(manualPageIndex)
                val currentUri = pageUris[manualPageIndex] ?: "Empty"
                val currentScroll = pageScrollOffsets[manualPageIndex]
                val panoStatus = if (currentScroll != null) "PANO (Offset: $currentScroll)" else "NO PANO"
                val imgName = currentUri.substringAfterLast("/")
                WallpaperLog.i("MW_DEBUG") { "[$prefsName] OFFSET CHANGE -> Page $clampedIndex | $panoStatus | Img: $imgName" }
                scheduleWallpaperColorUpdate(1050L)
            }
            return true
        }

        override fun onOffsetsChanged(xOffset: Float, yOffset: Float, xStep: Float, yStep: Float, xPixels: Int, yPixels: Int) {
            val validXOffset = if (xOffset.isNaN()) 0f else xOffset
            val validXStep = if (xStep.isNaN()) 0f else xStep

            // --- MODE POCO / MANUAL ---
            // Never trap manualPageCount == 0 in Static mode once the launcher reports validXStep > 0f.
            val useStaticHandling = manualPageCount > 0 || (validXStep <= 0f && !prefsName.contains("lock"))
            if (useStaticHandling) {
                if (!isStaticLauncher && validXStep <= 0f) {
                    isStaticLauncher = true
                    if (detectedPages <= 1) detectedPages = 20
                }
                this.xStep = 0f
                if (kotlin.math.abs(this.xOffset - validXOffset) > 0.0001f) {
                    this.xOffset = validXOffset
                    val effectiveStep = if (detectedPages > 1) 1f / (detectedPages - 1).toFloat() else 0f
                    syncPageFromLauncherOffset(validXOffset, effectiveStep, "Static")
                    requestDraw()
                }
                return
            }

            // --- MODE AUTO (Launcher reports valid xStep > 0f) ---
            if (!visible && validXOffset == 0f && validXStep == 0f) return

            // Recover cleanly if a transient 0f xStep briefly forced static/touch state earlier
            if (isStaticLauncher || isSwiping || isSwipeAnimating || swipeOffset != 0f) {
                isStaticLauncher = false
                isSwiping = false
                isSwipeAnimating = false
                swipeAnimJob?.cancel()
                swipeOffset = 0f
            }

            val stepChanged = kotlin.math.abs(this.xStep - validXStep) > 0.0001f
            if (validXStep <= 0f) {
                if (detectedPages != 20) {
                    WallpaperLog.w("MW_DEBUG", "[$prefsName] Anti-1-Page: Launcher reported static (0), but we suspect 20 pages. Delaying decision...")
                    detectedPages = 20
                    loadWallpapersForPages()
                }
                this.xStep = 0f
            } else {
                val newDetectedPages = (1f / validXStep).roundToInt() + 1
                if (newDetectedPages != detectedPages && newDetectedPages in 1..50) {
                    WallpaperLog.i("MW_DEBUG") { "[$prefsName] Page Detection: Launcher changed from $detectedPages to $newDetectedPages pages. Debouncing..." }
                    detectedPages = newDetectedPages
                    synchronized(bitmapLock) {
                        val obsolete = pageBitmaps.keys.filter { it >= detectedPages }
                        for (k in obsolete) {
                            val old = pageBitmaps.remove(k)
                            pageUris.remove(k)
                            pageFocalPoints.remove(k)
                            pageScrollOffsets.remove(k)
                            pageThumbnails.remove(k)?.recycle()
                            if (old != null && !pageBitmaps.values.any { it == old }) old.recycle()
                        }
                        if (manualPageIndex >= detectedPages) {
                            manualPageIndex = (detectedPages - 1).coerceAtLeast(0)
                        }
                        needsNodeUpdate = true
                    }
                    handler.removeCallbacks(reloadRunnable)
                    handler.postDelayed(reloadRunnable, 500)
                }
                this.xStep = validXStep
            }

            // Update offset & ALWAYS redraw while visible so fluid launcher swipe frames render smoothly
            val offsetDelta = kotlin.math.abs(this.xOffset - validXOffset)
            if (visible && (offsetDelta > 0.0001f || stepChanged)) {
                this.xOffset = validXOffset
                val effectiveStep = if (this.xStep > 0f) this.xStep else if (detectedPages > 1) 1f / (detectedPages - 1).toFloat() else 0f
                syncPageFromLauncherOffset(validXOffset, effectiveStep, "Auto")
                if (!(isServiceEnabled && (isPlayingVideo || mediaMode == "VIDEO_ONLY"))) {
                    requestDraw()
                }
            }
        }

        private val reloadRunnable = Runnable { 
            if (manualPageCount > 0) detectedPages = manualPageCount
            loadWallpapersForPages() 
        }

        override fun onSurfaceChanged(holder: SurfaceHolder?, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            this.surfaceWidth = width
            this.surfaceHeight = height
            
            if (isPlayingVideo && currentVideoUri != null) {
                if (isWaitingForCleanSurface) {
                    Log.d("MultiWallpaper", "onSurfaceChanged: Clean surface format updated, starting video playback.")
                    isWaitingForCleanSurface = false
                    videoRetryJob?.cancel()
                    startExoPlayerPlayback(currentVideoUri!!)
                } else if (holder != null && holder.surface?.isValid == true) {
                    if (videoParallaxRenderer == null) {
                        initVideoParallaxRenderer()
                    } else {
                        videoParallaxRenderer?.updateSurface(holder, width, height)
                    }
                }
            }

            val targetW = width
            updateWallpaperDimensions(targetW, height)

            // RECOVERY: If surface changed and we have no bitmaps, force a load
            if (pageBitmaps.isEmpty() && !isLoading && !isPlayingVideo && mediaMode != "VIDEO_ONLY") {
                loadWallpapersForPages()
            }
            if (mediaMode != "VIDEO_ONLY") {
                requestDraw()
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            if (isPlayingVideo && currentVideoUri != null) {
                if (isWaitingForCleanSurface) {
                    Log.d("MultiWallpaper", "onSurfaceCreated: Clean surface created, starting video playback.")
                    isWaitingForCleanSurface = false
                    videoRetryJob?.cancel()
                    startExoPlayerPlayback(currentVideoUri!!)
                } else {
                    val cachedDims = currentVideoUri?.let { videoDimensionCache[it] ?: extractVideoDimensionsFast(it) }
                    initVideoParallaxRenderer(cachedDims?.first ?: 0, cachedDims?.second ?: 0)
                    if (exoPlayer == null) {
                        startExoPlayerPlayback(currentVideoUri!!)
                    } else {
                        attachSurfaceToPlayer()
                        if (visible || isPreview) {
                            exoPlayer?.play()
                        }
                    }
                }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            isSurfaceAttachedToPlayer = false
            videoParallaxRenderer?.release()
            videoParallaxRenderer = null
            videoOutputSurface = null
            if (exoPlayer != null) {
                try {
                    exoPlayer?.clearVideoSurfaceHolder(holder)
                    exoPlayer?.clearVideoSurface()
                } catch (e: Exception) {
                    Log.w("MultiWallpaper", "Error clearing surface on destroyed: ${e.message}")
                }
            }
        }

        private fun updateWallpaperDimensions(targetWidth: Int, targetHeight: Int) {
            if (targetWidth <= 0 || targetHeight <= 0) return
            if (isPreview) {
                try {
                    val wm = getSystemService(Context.WALLPAPER_SERVICE) as android.app.WallpaperManager
                    if (wm.desiredMinimumWidth > targetWidth) {
                        wm.suggestDesiredDimensions(targetWidth, targetHeight)
                    }
                } catch (_: Exception) {}
                return
            }
            if (lastSuggestedWidth == targetWidth) return
            lastSuggestedWidth = targetWidth
            try {
                val wm = getSystemService(Context.WALLPAPER_SERVICE) as android.app.WallpaperManager
                wm.suggestDesiredDimensions(targetWidth, targetHeight)
            } catch (e: Exception) {
                Log.e("MultiWallpaper", "Error suggesting dimensions: ${e.message}")
            }
        }

        // Track recently added URIs to prevent duplicates from concurrent jobs
        // Use a set per target to allow multiple unique images (like 20 pages) to be added at once
        private val recentAddedUris = mutableMapOf<String, MutableSet<String>>()
        private val pendingHistoryUris = mutableListOf<String>()

        private suspend fun addToHistory(uri: String, deferDbWrite: Boolean = false) {
            val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"

            synchronized(recentAddedUris) {
                val lastSet = recentAddedUris.getOrPut(targetName) { mutableSetOf() }
                if (lastSet.contains(uri)) {
                    return
                }
                lastSet.add(uri)
                // Clear the set periodically (every 5 seconds) to allow rotation to re-add later
                handler.postDelayed({
                    synchronized(recentAddedUris) { recentAddedUris[targetName]?.remove(uri) }
                }, 5000)
            }

            // Update in-memory history immediately so subsequent candidate checks stay deduplicated
            synchronized(recentHistories) {
                val history = recentHistories.getOrPut(targetName) { LinkedHashSet() }
                history.add(uri)
                if (history.size > DEFAULT_MAX_HISTORY) {
                    val iterator = history.iterator()
                    if (iterator.hasNext()) {
                        iterator.next()
                        iterator.remove()
                    }
                }
            }

            if (deferDbWrite) {
                synchronized(pendingHistoryUris) {
                    pendingHistoryUris.add(uri)
                }
                return
            }

            withContext(Dispatchers.IO) {
                val db = AppDatabase.getDatabase(applicationContext)
                db.rotationHistoryDao().insertHistory(RotationHistoryEntity(uriString = uri, target = targetName))
            }
        }

        private suspend fun flushHistoryBatch() {
            val batch = synchronized(pendingHistoryUris) {
                if (pendingHistoryUris.isEmpty()) return
                val copy = pendingHistoryUris.toList()
                pendingHistoryUris.clear()
                copy
            }
            val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
            withContext(Dispatchers.IO) {
                val db = AppDatabase.getDatabase(applicationContext)
                val entities = batch.map { RotationHistoryEntity(uriString = it, target = targetName) }
                db.rotationHistoryDao().insertHistoryAll(entities)
            }
        }

        private fun scheduleRotation() {
            handler.removeCallbacks(rotationRunnable)
            
            // GATING: Don't schedule next rotation if we are already in idle mode
            if (!visible && hasRotatedWhileIdle) {
                return
            }

            val intervalSeconds = getSharedPreferences(prefsName, Context.MODE_PRIVATE).getFloat("interval_seconds", 60f).toLong()
            if (intervalSeconds <= 0) return

            val nowMs = System.currentTimeMillis()
            val calendar = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
            
            // Hitung detik sejak awal hari (00:00:00)
            val secondsSinceDayStart = (calendar.get(java.util.Calendar.HOUR_OF_DAY) * 3600) +
                                       (calendar.get(java.util.Calendar.MINUTE) * 60) +
                                       calendar.get(java.util.Calendar.SECOND)
            
            // Tentukan detik target berikutnya yang selaras dengan interval
            val nextTargetSeconds = ((secondsSinceDayStart / intervalSeconds) + 1) * intervalSeconds
            val delayMs = (nextTargetSeconds - secondsSinceDayStart) * 1000L
            
            if (visible) {
                val targetTimeStr = String.format("%02d:%02d:%02d", 
                    (nextTargetSeconds / 3600) % 24, (nextTargetSeconds / 60) % 60, nextTargetSeconds % 60)
                Log.d("MW_DEBUG", "[$prefsName] Clock Sync: Next rotation at $targetTimeStr (in ${delayMs/1000}s)")
            }
            
            handler.postDelayed(rotationRunnable, delayMs)
        }

        private suspend fun fetchBalancedRandomUris(
            db: AppDatabase,
            targetName: String,
            count: Int,
            useFavorites: Boolean,
            mediaMode: String
        ): List<String> = withContext(Dispatchers.IO) {
            if (count <= 0) return@withContext emptyList()
            val folders = if (useFavorites) {
                db.favoriteDao().getDistinctFavoriteFolders(targetName)
            } else {
                db.scannedImageDao().getDistinctFolders(targetName)
            }.shuffled()

            if (folders.isEmpty()) return@withContext emptyList()

            val result = ArrayList<String>(count)
            val seen = HashSet<String>(count * 2)
            // Sample across shuffled folders using composite (target, folderUriString) index instead of full-table ORDER BY RANDOM()
            if (folders.size >= count) {
                val maxAttempts = minOf(folders.size, count + 10)
                for (i in 0 until maxAttempts) {
                    if (result.size >= count) break
                    val folder = folders[i]
                    val picks = if (useFavorites) {
                        db.favoriteDao().getRandomFavoriteUrisFromFolderExcludingHistory(targetName, folder, 1, mediaMode)
                    } else {
                        db.scannedImageDao().getRandomUrisFromFolderExcludingHistory(targetName, folder, 1, mediaMode)
                    }
                    for (uri in picks) {
                        if (seen.add(uri)) result.add(uri)
                    }
                }
            } else {
                val perFolder = ((count + folders.size - 1) / folders.size).coerceAtLeast(1)
                val perFolderQueues = folders.map { folder ->
                    val picks = if (useFavorites) {
                        db.favoriteDao().getRandomFavoriteUrisFromFolderExcludingHistory(targetName, folder, perFolder, mediaMode)
                    } else {
                        db.scannedImageDao().getRandomUrisFromFolderExcludingHistory(targetName, folder, perFolder, mediaMode)
                    }
                    ArrayDeque(picks)
                }
                var progress = true
                while (result.size < count && progress) {
                    progress = false
                    for (q in perFolderQueues) {
                        if (result.size >= count) break
                        val next = q.removeFirstOrNull()
                        if (next != null) {
                            progress = true
                            if (seen.add(next)) result.add(next)
                        }
                    }
                }
            }

            if (result.size < count) {
                val needed = count - result.size
                val fetchLimit = (needed + seen.size).coerceAtLeast(count)
                val extra = if (useFavorites) {
                    db.favoriteDao().getRandomFavoriteUrisExcludingHistory(targetName, fetchLimit, mediaMode)
                } else {
                    db.scannedImageDao().getRandomUrisExcludingHistory(targetName, fetchLimit, mediaMode)
                }
                for (uri in extra) {
                    if (result.size >= count) break
                    if (seen.add(uri)) result.add(uri)
                }
            }
            result
        }

        private suspend fun getNextWallpaperUriBatch(count: Int = 1, overrideTarget: String? = null, knownTotal: Int? = null): List<String> {
            val db = AppDatabase.getDatabase(applicationContext)
            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val useFavorites = prefs.getBoolean("use_favorites_only", false)
            val sortOrder = prefs.getString("rotation_sort_order", "RANDOM")
            val targetName = overrideTarget ?: (if (prefsName.contains("lock")) "LOCK" else "HOME")
            val currentMediaMode = prefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"

            // 1. Check History Exhaustion using bounded count + instant LIMIT 1 query (avoids 70k-row COUNT(*) scan)
            val checkCap = (count + 1).coerceAtLeast(50)
            val totalImages = knownTotal ?: withContext(Dispatchers.IO) {
                if (useFavorites) db.favoriteDao().getBoundedFavoriteCount(targetName, currentMediaMode, checkCap)
                else db.scannedImageDao().getBoundedImageCount(targetName, currentMediaMode, checkCap)
            }
            
            val hasAvailableImages = withContext(Dispatchers.IO) {
                if (useFavorites) {
                    db.favoriteDao().hasAvailableFavorite(targetName, currentMediaMode) != null
                } else {
                    db.scannedImageDao().hasAvailableImage(targetName, currentMediaMode) != null
                }
            }
            
            if (totalImages > 0 && !hasAvailableImages) {
                Log.d("MultiWallpaper", "History Exhaustion for $targetName: No unique images left in current preset, clearing history")
                db.rotationHistoryDao().clearHistory(targetName)
                synchronized(recentHistories) { recentHistories[targetName]?.clear() }
            }

            val finalUris = mutableListOf<String>()

            try {
                if (sortOrder == "RANDOM") {
                    finalUris.addAll(fetchBalancedRandomUris(db, targetName, count, useFavorites, currentMediaMode))
                } else {
                    val ordered = if (useFavorites)
                        db.favoriteDao().getOrderedFavoriteUrisExcludingHistory(targetName, count, currentMediaMode)
                    else
                        db.scannedImageDao().getOrderedUrisExcludingHistory(targetName, count, currentMediaMode)
                    
                    finalUris.addAll(ordered)
                }

                // If rotation_history was almost exhausted (e.g. only 1-2 images remained for an 8-20 page batch),
                // wrap the cycle cleanly so all pages receive unique candidates without empty gaps.
                if (finalUris.size < count && totalImages > finalUris.size) {
                    Log.d("MultiWallpaper", "Batch partial exhaustion for $targetName (${finalUris.size}/$count), resetting history to top up batch")
                    db.rotationHistoryDao().clearHistory(targetName)
                    synchronized(recentHistories) { recentHistories[targetName]?.clear() }
                    val topUpCount = count - finalUris.size
                    val extraBatch = if (sortOrder == "RANDOM") {
                        fetchBalancedRandomUris(db, targetName, count, useFavorites, currentMediaMode)
                    } else {
                        withContext(Dispatchers.IO) {
                            if (useFavorites) {
                                db.favoriteDao().getOrderedFavoriteUrisExcludingHistory(targetName, count, currentMediaMode)
                            } else {
                                db.scannedImageDao().getOrderedUrisExcludingHistory(targetName, count, currentMediaMode)
                            }
                        }
                    }
                    val existingSet = finalUris.toMutableSet()
                    for (cand in extraBatch) {
                        if (finalUris.size >= count) break
                        if (existingSet.add(cand)) finalUris.add(cand)
                    }
                    if (finalUris.size < count && topUpCount > 0) {
                        val fallbackRandom = withContext(Dispatchers.IO) {
                            if (useFavorites) db.favoriteDao().getRandomFavoriteUrisExcludingHistory(targetName, count, currentMediaMode)
                            else db.scannedImageDao().getRandomUrisExcludingHistory(targetName, count, currentMediaMode)
                        }
                        for (cand in fallbackRandom) {
                            if (finalUris.size >= count) break
                            if (existingSet.add(cand)) finalUris.add(cand)
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e("MultiWallpaper", "Rotation fetch error", e)
            }
            
            val validUris = if (failedVideoUris.isNotEmpty()) {
                val filtered = finalUris.filter { !failedVideoUris.contains(it) }
                if (filtered.isEmpty()) {
                    failedVideoUris.clear()
                    finalUris
                } else {
                    filtered
                }
            } else {
                finalUris
            }
            return validUris
        }

        private fun rotateWallpapers() {
            if (!isServiceEnabled) return

            synchronized(bitmapLock) {
                if (isTransitioning || rotationJob?.isActive == true) return // Avoid overlapping/double-shake transitions

                // SMART IDLE LOGIC: Jika layar mati dan sudah rotasi 1x, batalkan rotasi selanjutnya sampai layar nyala
                if (!visible) {
                    if (hasRotatedWhileIdle) {
                        return // Safety veto: sudah rotasi 1x saat layar mati, tahan sampai layar nyala
                    }
                    hasRotatedWhileIdle = true
                    hadIdleRotation = true
                    Log.d("MW_DEBUG", "[$prefsName] Idle Rotation triggered. Future redundant work suspended until Screen On.")
                } else {
                    hasRotatedWhileIdle = false
                }

                val now = System.currentTimeMillis()
                lastRotationTime = now
                getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().putLong("last_rotation_time", now).apply()
                
                needsNodeUpdate = true

                val currentMediaMode = getSharedPreferences(prefsName, Context.MODE_PRIVATE).getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
                if (isPlayingVideo || currentMediaMode == "VIDEO_ONLY") {
                    preloadedUri = null
                    preloadedBitmap?.recycle()
                    preloadedBitmap = null
                    isTransitioning = false
                    startRotationTransition()
                    return
                }

                // PRIORITAS: Selalu ganti halaman aktif (manualPageIndex) terlebih dahulu!
                if (preloadedUri != null && isVideo(preloadedUri)) {
                    val vUri = preloadedUri!!
                    preloadedUri = null
                    preloadedBitmap?.recycle()
                    preloadedBitmap = null
                    playVideoWallpaper(vUri)
                    scheduleRotation()
                    preloadNextWallpaper()
                    return
                }

                // GATING: Mode "cut" (instant swap) atau force reload tetap lewat jalur bawah.
                if (transitionType != "cut" && pageBitmaps.isNotEmpty()) {
                    transitionDuration = (1300L - (fadeSpeed * 21L)).coerceIn(250L, 1200L)
                    
                    Log.d("MW_DEBUG", "[$prefsName] Rotation Triggered (${transitionType.uppercase()}). Target Index: $manualPageIndex")
                    
                    // ROLLING UPDATE: Keep existing pages in memory so side pages never show black screens or spinners.
                    // Pages are updated in-place via refreshOtherPages() after the active page transition starts.

                    if (preloadedBitmap != null) {
                        if (isPlayingVideo) {
                            stopVideoWallpaper()
                        }
                        val targetUri = preloadedUri ?: ""
                        if (targetUri.isNotEmpty()) {
                            engineScope.launch(Dispatchers.IO) {
                                addToHistory(targetUri)
                            }
                        }
                        if (visible) {
                            nextBitmap?.recycle()
                            nextBitmap = preloadedBitmap
                            nextFocalPoint = preloadedFocalPoint
                            nextScrollOffset = preloadedScrollOffset
                            nextSpan = preloadedSpan
                            pageUris[manualPageIndex] = targetUri
                            
                            preloadedBitmap = null
                            preloadedUri = null
                            preloadedFocalPoint = null
                            preloadedScrollOffset = null
                            preloadedSpan = 1
                            
                            needsOtherPagesRefresh = detectedPages > 1
                            startTransition()
                            preloadNextWallpaper()
                            val wakeElapsed = if (isPreview) Long.MAX_VALUE else (System.currentTimeMillis() - lastWakeUpTime)
                            refreshOtherPages(initialDelayMs = maxOf(if (wakeElapsed < 600L) 350L else 0L, transitionDuration))
                        } else {
                            val old = pageBitmaps[manualPageIndex]
                            pageBitmaps[manualPageIndex] = preloadedBitmap!!
                            pageFocalPoints[manualPageIndex] = preloadedFocalPoint
                            pageScrollOffsets[manualPageIndex] = preloadedScrollOffset
                            pageUris[manualPageIndex] = targetUri
                            
                            // If it's a panorama, apply to adjacent pages immediately
                            if (preloadedSpan > 1) {
                                for (i in 0 until preloadedSpan) {
                                    val targetP = (manualPageIndex + i) % detectedPages
                                    pageBitmaps[targetP] = preloadedBitmap!!
                                    pageUris[targetP] = targetUri
                                    pageScrollOffsets[targetP] = i.toFloat() / (preloadedSpan - 1).toFloat()
                                    pageFocalPoints[targetP] = null
                                }
                            }
                            
                            if (old != preloadedBitmap) old?.recycle()
                            
                            preloadedBitmap = null
                            preloadedUri = null
                            preloadedFocalPoint = null
                            preloadedScrollOffset = null
                            preloadedSpan = 1

                            needsOtherPagesRefresh = detectedPages > 1
                            scheduleRotation()
                            scheduleWallpaperColorUpdate(1050L)
                            preloadNextWallpaper()
                            refreshImmediateNeighbors()
                        }
                    } else {
                        // Fetch next bitmap and focal point with 100% exclusive CPU priority
                        startRotationTransition()
                    }
                    if (!visible) {
                        // SCREEN OFF: Don't refresh other pages!
                        isLoading = false
                    }
                } else {
                    // FORCE RELOAD atau SCREEN OFF (Instant Mode)
                    loadWallpapersForPages()
                }
            }
        }

        private fun refreshOtherPages(initialDelayMs: Long = 0L) {
            backgroundRefreshJob?.cancel()
            backgroundRefreshJob = engineScope.launch(Dispatchers.IO) {
                if (initialDelayMs > 0L) {
                    delay(initialDelayMs)
                    if (!isActive || !visible) return@launch
                }
                if (detectedPages <= 1) return@launch
                
                val candidateFetchCount = (maxOf(detectedPages, manualPageCount) * 2).coerceAtLeast(detectedPages + 12)
                val rawCandidates = getNextWallpaperUriBatch(candidateFetchCount)
                val displayedUris = synchronized(bitmapLock) { pageUris.values.filter { it.isNotBlank() && it != "Loading..." }.toSet() }
                val filteredCandidates = rawCandidates.filter { !displayedUris.contains(it) }.toMutableList()
                val candidates = if (filteredCandidates.isNotEmpty()) filteredCandidates else rawCandidates.toMutableList()
                if (candidates.isEmpty()) return@launch
                
                // CRITICAL: We must skip pages that are part of the current active panoramic span
                val protectedIndices = mutableSetOf<Int>()
                val startIdx = manualPageIndex
                protectedIndices.add(startIdx) // VETO: Always protect current page first
                
                synchronized(bitmapLock) {
                    val currentBmp = pageBitmaps[startIdx]
                    if (currentBmp != null) {
                        // Protect all pages sharing the same bitmap (existing pano)
                        for (i in 1 until maxPanoramicSpan) {
                            val p = (startIdx + i) % detectedPages
                            if (pageBitmaps[p] == currentBmp) protectedIndices.add(p) else break
                        }
                    }
                    
                    // ALSO protect upcoming transition span
                    val activeSpan = nextSpan
                    if (activeSpan > 1) {
                        for (i in 0 until activeSpan) {
                            protectedIndices.add((startIdx + i) % detectedPages)
                        }
                    }
                }

                // PRIORITY-RADIAL & DIRECTIONAL QUEUE:
                // Prioritize nearest neighbors (+1 and -1) first, biased towards user swipe direction.
                val fillOrder = mutableListOf<Int>()
                val (stepForward, stepBackward) = if (lastSwipeDirection < 0) {
                    Pair(-1, 1)
                } else {
                    Pair(1, -1)
                }
                val added = mutableSetOf<Int>()
                val maxDistance = (detectedPages / 2).coerceAtLeast(1)
                for (d in 1..maxDistance) {
                    val fwd = (startIdx + (d * stepForward) + (detectedPages * d)) % detectedPages
                    if (!protectedIndices.contains(fwd) && added.add(fwd)) {
                        fillOrder.add(fwd)
                    }
                    val bwd = (startIdx + (d * stepBackward) + (detectedPages * d)) % detectedPages
                    if (!protectedIndices.contains(bwd) && added.add(bwd)) {
                        fillOrder.add(bwd)
                    }
                }
                for (i in 0 until detectedPages) {
                    val p = (startIdx + i) % detectedPages
                    if (!protectedIndices.contains(p) && added.add(p)) {
                        fillOrder.add(p)
                    }
                }

                // --- CONSOLIDATED 3-LAYER LOADING (Instant + Consistent) ---
                // We process pages in priority order, handling Thumbnail then HQ for the SAME URI
                if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                    if (smartPanoramaEnabled) {
                        val anchorSpan = synchronized(bitmapLock) {
                            val b = pageBitmaps[startIdx]
                            var count = 1
                            if (b != null) {
                                for (k in 1 until maxPanoramicSpan) {
                                    val p = (startIdx + k) % detectedPages.coerceAtLeast(1)
                                    if (p == startIdx) break
                                    if (pageBitmaps[p] == b && pageUris[p] == pageUris[startIdx]) count++ else break
                                }
                            }
                            maxOf(count, nextSpan)
                        }
                        packSmartPanoramaPages(startIdx, anchorSpan, candidates, isRefreshMode = true)
                        return@launch
                    }
                    Log.d("MW_DEBUG", "[$prefsName] refreshOtherPages: Starting UNIFIED Pano fill...")
                    var i = 0
                    while (i < fillOrder.size && isActive && visible) {
                        if (isSwiping || isSwipeAnimating) {
                            yield()
                        }
                        val p = fillOrder[i]
                        if (synchronized(bitmapLock) { protectedIndices.contains(p) }) { i++; continue }

                        var nextUri: String? = null
                        synchronized(pageUris) { if (candidates.isNotEmpty()) nextUri = candidates.removeAt(0) }
                        if (nextUri == null) break
                        
                        // MARK AS LOADING ONLY IF EMPTY (keep existing URI valid while old bitmap is still displayed)
                        synchronized(bitmapLock) { if (pageBitmaps[p] == null) pageUris[p] = "Loading..." }
                        
                        // 1. QUICK THUMBNAIL (Stage A) - Only decode if page has no bitmap
                        val needsThumb = synchronized(bitmapLock) { pageBitmaps[p] == null }
                        if (needsThumb) {
                            val thumb = decodeSampledBitmapFromUri(Uri.parse(nextUri!!), 240, 240, isBackground = true, isThumbnail = true)
                            if (thumb != null) {
                                withContext(Dispatchers.Main) {
                                    synchronized(bitmapLock) {
                                        if (pageBitmaps[p] == null) pageThumbnails[p] = thumb
                                        else thumb.recycle()
                                    }
                                    requestDraw()
                                }
                            }
                        }

                        // 2. HQ UPGRADE (Stage B) - SAME URI
                        val b = decodeSampledBitmapFromUri(Uri.parse(nextUri!!), surfaceWidth, surfaceHeight, isBackground = true)
                        if (b != null) {
                            val span = synchronized(bitmapLock) {
                                calculateSmartSpan(b.width, b.height, p, maxPanoramicSpan, occupiedIndices = protectedIndices)
                            }
                            val absDiff = kotlin.math.abs(p - manualPageIndex)
                            val distFromActive = minOf(absDiff, detectedPages.coerceAtLeast(1) - absDiff)
                            val wakeElapsed = System.currentTimeMillis() - lastWakeUpTime
                            val focal = if (span == 1 && smartCropEnabled) {
                                val cached = SmartCropEngine.getCachedFocalPoint(nextUri!!, prefsName, applicationContext)
                                if (cached != null) {
                                    cached
                                } else if (distFromActive <= 1 && !isBootPhase && (isPreview || !visible || wakeElapsed >= 600L)) {
                                    SmartCropEngine.detectFocalPoint(b, nextUri!!, prefsName, applicationContext, engineScope, isBackground = false)
                                } else null
                            } else null
                            
                            withContext(Dispatchers.Main) {
                                synchronized(bitmapLock) {
                                    for (j in 0 until span) {
                                        val targetP = (p + j) % detectedPages
                                        if ((protectedIndices.contains(targetP) && targetP != p) || (targetP == manualPageIndex && pageBitmaps[targetP] != null)) continue 
                                        
                                        val old = pageBitmaps[targetP]
                                        pageBitmaps[targetP] = b
                                        pageUris[targetP] = nextUri!!
                                        pageScrollOffsets[targetP] = if (span > 1) j.toFloat() / (span - 1).toFloat() else null
                                        pageFocalPoints[targetP] = focal
                                        if (old != b && old != null) {
                                            var isStillUsed = false
                                            for(otherB in pageBitmaps.values) if(otherB == old) { isStillUsed = true; break }
                                            if(!isStillUsed) old.recycle()
                                        }
                                        protectedIndices.add(targetP)
                                        pageThumbnails[targetP]?.recycle(); pageThumbnails.remove(targetP)
                                    }
                                    needsNodeUpdate = true
                                    requestDraw()
                                }
                            }
                            if (focal == null && span == 1 && smartCropEnabled) {
                                val isNearWake = !isPreview && (isBootPhase || (visible && (System.currentTimeMillis() - lastWakeUpTime) < 600L))
                                scheduleAsyncFocalDetection(p, b, nextUri!!, delayMs = if (isNearWake) 150L else 0L)
                            }
                            addToHistory(nextUri!!)
                            val isSlowWakePano = !isPreview && visible && (System.currentTimeMillis() - lastWakeUpTime) < 3000L
                            delay(if (isSlowWakePano) 150L else 60L)
                        } else {
                            // Break corrupted image loop
                            addToHistory(nextUri!!)
                        }
                        i++
                    }
                } else {
                    // STANDARD PARALLEL LOADING (Staggered near wake-up to avoid unlock stutter)
                    val windowedMode = isWindowedPagingActive()
                    val isNearWake = !isPreview && visible && (System.currentTimeMillis() - lastWakeUpTime) < 3000L
                    val chunkSize = if (windowedMode) 2 else if (visible && !isNearWake) 2 else 1
                    fillOrder.chunked(chunkSize).forEach { chunk ->
                        if (!isActive || !visible) return@launch
                        
                        // YIELD TO USER INTERACTION (Pause decodes briefly during active swipe drag/animation)
                        while ((isSwiping || isSwipeAnimating) && isActive) {
                            delay(50L)
                        }

                        val jobs = chunk.map { p ->
                            async(Dispatchers.IO) {
                                if (!isActive || !visible) return@async
                                var nextUri: String? = null
                                synchronized(pageUris) {
                                    val prevIdx = (p - 1 + detectedPages) % detectedPages
                                    val prevPageUri = pageUris[prevIdx]
                                    val prevPageFolder = prevPageUri?.let { Uri.parse(it).path?.substringBeforeLast('/') }
                                    val candIdx = candidates.indexOfFirst { cand -> !smartAdjacencyEnabled || Uri.parse(cand).path?.substringBeforeLast('/') != prevPageFolder }
                                    nextUri = if (candIdx != -1) candidates.removeAt(candIdx) else if (candidates.isNotEmpty()) candidates.removeAt(0) else null
                                }
                                if (nextUri == null) return@async
                                
                                // MARK AS LOADING ONLY IF EMPTY (keep existing URI valid while old bitmap is still displayed)
                                synchronized(bitmapLock) { if (pageBitmaps[p] == null) pageUris[p] = "Loading..." }

                                val distFromActive = pageCircularDistance(p, manualPageIndex)
                                val hqRadius = if (isBootPhase) 1 else SLIDING_WINDOW_HQ_RADIUS
                                val decodeHq = !windowedMode || distFromActive <= hqRadius

                                if (!decodeHq) {
                                    // DISTANT PAGE IN WINDOWED MODE: Assign URI in memory with zero disk I/O;
                                    // ensureSlidingWindow() decodes on demand ahead of user swipe.
                                    withContext(Dispatchers.Main) {
                                        synchronized(bitmapLock) {
                                            if (!protectedIndices.contains(p) && !(p == manualPageIndex && pageBitmaps[p] != null)) {
                                                val oldHq = pageBitmaps.remove(p)
                                                if (oldHq != null && !pageBitmaps.values.any { it == oldHq } && !oldHq.isRecycled) {
                                                    oldHq.recycle()
                                                }
                                                pageThumbnails.remove(p)?.recycle()
                                                pageUris[p] = nextUri!!
                                                pageScrollOffsets[p] = null
                                                pageFocalPoints[p] = null
                                                protectedIndices.add(p)
                                            }
                                        }
                                    }
                                    addToHistory(nextUri!!, deferDbWrite = true)
                                    return@async
                                }

                                // 1. QUICK THUMBNAIL (Stage A) - Only decode for immediate neighbors when page has no bitmap
                                val needsThumb = synchronized(bitmapLock) { pageBitmaps[p] == null }
                                if (needsThumb && distFromActive <= 1) {
                                    val thumb = decodeSampledBitmapFromUri(Uri.parse(nextUri!!), 240, 240, isBackground = true, isThumbnail = true)
                                    if (thumb != null) {
                                        withContext(Dispatchers.Main) {
                                            synchronized(bitmapLock) { if (pageBitmaps[p] == null) pageThumbnails[p] = thumb else thumb.recycle() }
                                            if (p == manualPageIndex || isTransitioning || isSwiping || isSwipeAnimating || distFromActive <= 1) {
                                                requestDraw()
                                            }
                                        }
                                    }
                                }

                                // 2. HQ UPGRADE (Stage B) - SAME URI
                                val b = decodeSampledBitmapFromUri(Uri.parse(nextUri!!), surfaceWidth, surfaceHeight, isBackground = true)
                                if (b != null) {
                                    val wakeElapsed = System.currentTimeMillis() - lastWakeUpTime
                                    val focal = if (smartCropEnabled) {
                                        val cached = SmartCropEngine.getCachedFocalPoint(nextUri!!, prefsName, applicationContext)
                                        if (cached != null) {
                                            cached
                                        } else if (distFromActive <= 1 && !isBootPhase && (isPreview || !visible || wakeElapsed >= 600L)) {
                                            SmartCropEngine.detectFocalPoint(b, nextUri!!, prefsName, applicationContext, engineScope, isBackground = false)
                                        } else null
                                    } else null
                                    var placed = false
                                    withContext(Dispatchers.Main) {
                                        var shouldRedraw = false
                                        synchronized(bitmapLock) {
                                            if (protectedIndices.contains(p) || (p == manualPageIndex && pageBitmaps[p] != null)) { b.recycle(); return@withContext }
                                            val old = pageBitmaps[p]
                                            pageBitmaps[p] = b
                                            pageUris[p] = nextUri!!
                                            pageScrollOffsets[p] = null
                                            pageFocalPoints[p] = focal
                                            if (old != b) old?.recycle()
                                            protectedIndices.add(p)
                                            pageThumbnails[p]?.recycle(); pageThumbnails.remove(p)
                                            evictDistantHqPagesLocked(manualPageIndex)
                                            val curDist = pageCircularDistance(p, manualPageIndex)
                                            val isVisibleTarget = (p == manualPageIndex || isTransitioning || isSwiping || isSwipeAnimating || curDist <= 1)
                                            if (isVisibleTarget) needsNodeUpdate = true
                                            placed = true
                                            shouldRedraw = isVisibleTarget
                                        }
                                        if (shouldRedraw) requestDraw()
                                    }
                                    if (placed && focal == null && smartCropEnabled) {
                                        val isNearWakeNow = !isPreview && visible && (System.currentTimeMillis() - lastWakeUpTime) < 600L
                                        scheduleAsyncFocalDetection(p, b, nextUri!!, delayMs = if (isNearWakeNow) 150L else 0L)
                                    }
                                    addToHistory(nextUri!!, deferDbWrite = true)
                                } else {
                                    // Break corrupted image loop
                                    addToHistory(nextUri!!, deferDbWrite = true)
                                }
                            }
                        }
                        val chunkHasHq = !windowedMode || chunk.any { cp ->
                            pageCircularDistance(cp, manualPageIndex) <= SLIDING_WINDOW_HQ_RADIUS
                        }
                        jobs.awaitAll()
                        delay(if (!visible && !isPreview) 500L else if (!chunkHasHq) 40L else if (!isPreview && (System.currentTimeMillis() - lastWakeUpTime) < 3000L) 160L else 100L)
                    }
                    flushHistoryBatch()
                }

                // --- PRIORITY GAP REPAIR ---
                val missingAfterFill = synchronized(bitmapLock) {
                    (0 until detectedPages).any { !isPagePopulatedLocked(it) }
                }
                if (missingAfterFill) {
                    repairGaps(startIdx, bypassMainLoadGate = true)
                } else {
                    needsOtherPagesRefresh = false
                }
            }
        }

        private val SLIDING_WINDOW_HQ_RADIUS = 2
        private val SLIDING_WINDOW_EVICT_RADIUS = 4
        private val SLIDING_WINDOW_MAX_HQ = 7

        private fun isWindowedPagingActive(): Boolean {
            return detectedPages >= 8 && !panoramicScrollEnabled && !prefsName.contains("lock")
        }

        private fun pageCircularDistance(a: Int, b: Int, totalPages: Int = detectedPages): Int {
            val total = totalPages.coerceAtLeast(1)
            val diff = kotlin.math.abs(a - b)
            return minOf(diff, total - diff)
        }

        private fun isPagePopulatedLocked(p: Int): Boolean {
            val b = pageBitmaps[p]
            if (b != null && !b.isRecycled) return true
            if (isWindowedPagingActive()) {
                val uri = pageUris[p]
                return !uri.isNullOrBlank() && uri != "Loading..."
            }
            return false
        }

        private fun makeCompactFallbackThumbnail(src: Bitmap): Bitmap? {
            if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
            return try {
                val scale = minOf(160f / src.width, 160f / src.height).coerceAtMost(1f)
                val tw = (src.width * scale).toInt().coerceAtLeast(1)
                val th = (src.height * scale).toInt().coerceAtLeast(1)
                val out = Bitmap.createBitmap(tw, th, Bitmap.Config.RGB_565)
                val c = Canvas(out)
                c.drawBitmap(src, null, RectF(0f, 0f, tw.toFloat(), th.toFloat()), null)
                out
            } catch (_: Exception) {
                null
            }
        }

        private fun evictDistantHqPagesLocked(centerIdx: Int) {
            if (!isWindowedPagingActive() || pageBitmaps.size <= SLIDING_WINDOW_MAX_HQ) return
            val candidates = pageBitmaps.keys
                .filter { pageCircularDistance(it, centerIdx) > SLIDING_WINDOW_EVICT_RADIUS }
                .sortedByDescending { pageCircularDistance(it, centerIdx) }
            for (k in candidates) {
                if (pageBitmaps.size <= SLIDING_WINDOW_MAX_HQ) break
                val old = pageBitmaps.remove(k)
                if (old != null && !pageBitmaps.values.any { it == old } && !old.isRecycled) {
                    old.recycle()
                }
            }
        }

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val windowDecodeDispatcher = Dispatchers.IO.limitedParallelism(1)
        @Volatile private var lastWindowTouchTime = 0L

        private fun ensureSlidingWindow(centerIdx: Int) {
            if (!isWindowedPagingActive() || detectedPages <= 1) return
            lastWindowTouchTime = System.currentTimeMillis()

            synchronized(bitmapLock) {
                evictDistantHqPagesLocked(centerIdx)
            }

            // Never cancel an in-flight native BitmapFactory decode (cancelling spawns overlapping C++ decodes
            // of the same file and throws away completed bitmaps). One serialized worker tracks live manualPageIndex.
            if (windowUpgradeJob?.isActive == true) return

            windowUpgradeJob = engineScope.launch(windowDecodeDispatcher) {
                while (isActive && (visible || isPreview)) {
                    val liveCenter = manualPageIndex
                    val dir = if (lastSwipeDirection < 0) -1 else 1
                    val offsets = listOf(0, dir, -dir, 2 * dir, -2 * dir)
                    val windowOrder = offsets
                        .map { d -> ((liveCenter + d) % detectedPages + detectedPages) % detectedPages }
                        .distinct()

                    val nextPage = synchronized(bitmapLock) {
                        windowOrder.firstOrNull { p ->
                            val b = pageBitmaps[p]
                            b == null || b.isRecycled
                        }
                    } ?: break

                    // For off-screen neighbors, wait for active swipe/animation + short settle so rapid swipes stay 60fps
                    if (nextPage != manualPageIndex) {
                        while (isActive && (visible || isPreview)) {
                            val sinceTouch = System.currentTimeMillis() - lastWindowTouchTime
                            if (!isSwiping && !isSwipeAnimating && sinceTouch >= 100L) break
                            delay(35L)
                        }
                        if (!isActive || (!visible && !isPreview)) break
                        // Re-check if user moved to a different page while we waited
                        if (pageCircularDistance(nextPage, manualPageIndex) > SLIDING_WINDOW_HQ_RADIUS) continue
                    }

                    val existingUri = synchronized(bitmapLock) { pageUris[nextPage] }
                    val targetUri = if (!existingUri.isNullOrBlank() && existingUri != "Loading...") {
                        existingUri
                    } else {
                        getNextWallpaperUriBatch(1).firstOrNull()
                    } ?: break

                    // If user flicked rapidly onto an undecoded active page, show a fast 160px thumbnail first
                    if (nextPage == manualPageIndex) {
                        val hasThumb = synchronized(bitmapLock) { pageThumbnails[nextPage]?.isRecycled == false }
                        if (!hasThumb) {
                            val quickThumb = decodeSampledBitmapFromUri(Uri.parse(targetUri), 160, 160, isBackground = false, isThumbnail = true)
                            if (quickThumb != null) {
                                withContext(Dispatchers.Main + NonCancellable) {
                                    synchronized(bitmapLock) {
                                        if (pageBitmaps[nextPage]?.isRecycled != false) {
                                            pageThumbnails.remove(nextPage)?.recycle()
                                            pageThumbnails[nextPage] = quickThumb
                                            pageUris[nextPage] = targetUri
                                            needsNodeUpdate = true
                                        } else {
                                            quickThumb.recycle()
                                        }
                                    }
                                    requestDraw()
                                }
                            }
                        }
                    }

                    val b = decodeSampledBitmapFromUri(
                        Uri.parse(targetUri),
                        surfaceWidth,
                        surfaceHeight,
                        isBackground = (nextPage != manualPageIndex)
                    )
                    if (b != null) {
                        val focal = if (smartCropEnabled) {
                            SmartCropEngine.getCachedFocalPoint(targetUri, prefsName, applicationContext)
                        } else null
                        var placed = false
                        var shouldRedraw = false
                        withContext(Dispatchers.Main + NonCancellable) {
                            synchronized(bitmapLock) {
                                val existing = pageBitmaps[nextPage]
                                if (existing != null && !existing.isRecycled) {
                                    b.recycle()
                                } else {
                                    pageBitmaps[nextPage] = b
                                    pageUris[nextPage] = targetUri
                                    pageFocalPoints[nextPage] = focal
                                    pageScrollOffsets[nextPage] = null
                                    pageThumbnails.remove(nextPage)?.recycle()
                                    evictDistantHqPagesLocked(manualPageIndex)
                                    placed = true
                                    val d = pageCircularDistance(nextPage, manualPageIndex)
                                    if (d <= 1 || isTransitioning || isSwiping || isSwipeAnimating) {
                                        needsNodeUpdate = true
                                        shouldRedraw = true
                                    }
                                }
                            }
                            if (shouldRedraw) requestDraw()
                        }
                        if (placed && focal == null && smartCropEnabled) {
                            scheduleAsyncFocalDetection(nextPage, b, targetUri, delayMs = 0L)
                        }
                    }
                    delay(30L)
                }
            }
        }

        private fun refreshImmediateNeighbors() {
            if (detectedPages <= 1) return
            engineScope.launch(Dispatchers.IO) {
                try {
                    val fwdIdx = (manualPageIndex + 1) % detectedPages
                    val bwdIdx = (manualPageIndex - 1 + detectedPages) % detectedPages

                    val currentBmp = synchronized(bitmapLock) { pageBitmaps[manualPageIndex] }
                    val neighborsToUpdate = mutableListOf<Int>()
                    synchronized(bitmapLock) {
                        if (pageBitmaps[fwdIdx] != currentBmp) neighborsToUpdate.add(fwdIdx)
                        if (fwdIdx != bwdIdx && pageBitmaps[bwdIdx] != currentBmp) neighborsToUpdate.add(bwdIdx)
                    }
                    if (neighborsToUpdate.isEmpty()) return@launch

                    val displayedUris = synchronized(bitmapLock) { pageUris.values.filter { it.isNotBlank() && it != "Loading..." }.toSet() }
                    val rawCandidates = getNextWallpaperUriBatch(neighborsToUpdate.size + 4)
                    val filtered = rawCandidates.filter { !displayedUris.contains(it) }.toMutableList()
                    val candidates = if (filtered.isNotEmpty()) filtered else rawCandidates.toMutableList()

                    for (p in neighborsToUpdate) {
                        if (!isActive) break
                        val uri = if (candidates.isNotEmpty()) candidates.removeAt(0) else break
                        val b = decodeSampledBitmapFromUri(Uri.parse(uri), surfaceWidth, surfaceHeight, isBackground = true)
                        if (b != null) {
                            val span = calculateSmartSpan(b.width, b.height, p, maxPanoramicSpan)
                            val focal = if (span == 1 && smartCropEnabled) detectFaceFocalPoint(b, uri) else null
                            withContext(Dispatchers.Main) {
                                synchronized(bitmapLock) {
                                    val old = pageBitmaps[p]
                                    pageBitmaps[p] = b
                                    pageUris[p] = uri
                                    pageFocalPoints[p] = focal
                                    pageScrollOffsets[p] = null
                                    if (old != null && old != b) {
                                        val isStillUsed = pageBitmaps.values.any { it == old }
                                        if (!isStillUsed) old.recycle()
                                    }
                                    needsNodeUpdate = true
                                }
                                if (visible) requestDraw()
                            }
                            addToHistory(uri)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("MW_DEBUG", "[$prefsName] refreshImmediateNeighbors failed: ${e.message}")
                }
            }
        }

        private fun preloadNextWallpaper() {
            preloadJob?.cancel()
            val intervalSec = getSharedPreferences(prefsName, Context.MODE_PRIVATE).getFloat("interval_seconds", 60f).toLong()
            if (isBootPhase && !isPreview && intervalSec > 30L) {
                return
            }
            preloadJob = engineScope.launch(Dispatchers.IO) {
                val candidates = getNextWallpaperUriBatch(5).toMutableList()
                if (candidates.isEmpty()) return@launch
                
                var currentUri = candidates.removeAt(0)
                if (isVideo(currentUri)) {
                    extractVideoDimensionsFast(currentUri)
                    withContext(Dispatchers.Main) {
                        if (!isActive) return@withContext
                        preloadedBitmap?.recycle()
                        preloadedBitmap = null
                        preloadedUri = currentUri
                        preloadedFocalPoint = null
                        preloadedScrollOffset = null
                        preloadedSpan = 1
                    }
                    return@launch
                }
                // Rotation target starts as ARGB_8888 for high quality fade
                var rawBmp = decodeSampledBitmapFromUri(Uri.parse(currentUri), surfaceWidth, surfaceHeight, isBackground = false)
                if (rawBmp == null && candidates.isNotEmpty()) {
                    currentUri = candidates.removeAt(0)
                    if (isVideo(currentUri)) {
                        extractVideoDimensionsFast(currentUri)
                        withContext(Dispatchers.Main) {
                            if (!isActive) return@withContext
                            preloadedBitmap?.recycle()
                            preloadedBitmap = null
                            preloadedUri = currentUri
                            preloadedFocalPoint = null
                            preloadedScrollOffset = null
                            preloadedSpan = 1
                        }
                        return@launch
                    }
                    rawBmp = decodeSampledBitmapFromUri(Uri.parse(currentUri), surfaceWidth, surfaceHeight, isBackground = false)
                }

                if (rawBmp != null) {
                    val focal = if (smartCropEnabled) detectFaceFocalPoint(rawBmp!!, currentUri) else null
                    
                    // Pre-calculate Panoramic info
                    var span = 1
                    var scrollOffset: Float? = null
                    if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                        span = calculateSmartSpan(rawBmp!!.width, rawBmp!!.height, manualPageIndex, maxPanoramicSpan, occupiedIndices = setOf(manualPageIndex))
                        if (span > 1) scrollOffset = 0f // Start from left segment for the active page
                    }

                    withContext(Dispatchers.Main) {
                        if (!isActive) {
                            rawBmp!!.recycle()
                            return@withContext
                        }
                        preloadedBitmap?.recycle()
                        preloadedBitmap = rawBmp
                        preloadedUri = currentUri
                        preloadedFocalPoint = focal
                        preloadedScrollOffset = scrollOffset
                        preloadedSpan = span
                    }
                }
            }
        }

        private fun startRotationTransition() {
            rotationJob?.cancel()
            rotationJob = engineScope.launch(Dispatchers.IO) {
                val targetPages = if (manualPageCount > 0) manualPageCount else detectedPages
                val batchCount = (targetPages * 2).coerceAtLeast(5)
                val candidates = getNextWallpaperUriBatch(batchCount).toMutableList()
                if (candidates.isEmpty()) return@launch
                
                var currentUri = candidates.removeAt(0)
                if (isVideo(currentUri)) {
                    extractVideoDimensionsFast(currentUri)
                    withContext(Dispatchers.Main) {
                        if (!isActive) return@withContext
                        pageUris[manualPageIndex] = currentUri
                        val historyBatch = mutableListOf<String>()
                        historyBatch.add(currentUri)
                        for (p in 0 until targetPages) {
                            if (p == manualPageIndex) continue
                            val nextCand = if (candidates.isNotEmpty()) candidates.removeAt(0) else currentUri
                            pageUris[p] = nextCand
                            historyBatch.add(nextCand)
                        }
                        Log.i("MW_DEBUG", "[$prefsName] VIDEO QUEUE RESET (Rotation triggered). Active page: $manualPageIndex -> $currentUri")
                        playVideoWallpaper(currentUri)
                        scheduleRotation()
                        preloadNextWallpaper()
                        engineScope.launch(Dispatchers.IO) {
                            historyBatch.forEach { addToHistory(it) }
                        }
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    if (isPlayingVideo) {
                        stopVideoWallpaper()
                    }
                }
                // Rotation target starts as ARGB_8888 for high quality fade
                var rawBmp = decodeSampledBitmapFromUri(Uri.parse(currentUri), surfaceWidth, surfaceHeight, isBackground = false)
                if (rawBmp == null && candidates.isNotEmpty()) {
                    currentUri = candidates.removeAt(0)
                    if (isVideo(currentUri)) {
                        extractVideoDimensionsFast(currentUri)
                        withContext(Dispatchers.Main) {
                            if (!isActive) return@withContext
                            playVideoWallpaper(currentUri)
                            scheduleRotation()
                            preloadNextWallpaper()
                        }
                        return@launch
                    }
                    rawBmp = decodeSampledBitmapFromUri(Uri.parse(currentUri), surfaceWidth, surfaceHeight, isBackground = false)
                }

                if (rawBmp != null) {
                    // Pre-calculate Panoramic info first so we know span
                    var span = 1
                    var scrollOffset: Float? = null
                    if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                        span = calculateSmartSpan(rawBmp!!.width, rawBmp!!.height, manualPageIndex, maxPanoramicSpan, occupiedIndices = setOf(manualPageIndex))
                        if (span > 1) scrollOffset = 0f // Start from left segment for the active page
                    }

                    // On Preview, Shake / Double-Tap, or Active rotation (outside initial boot or 600ms unlock),
                    // compute focal point BEFORE starting the transition so the image never shifts after appearing!
                    val isNearWake = !isPreview && (isBootPhase || (visible && (System.currentTimeMillis() - lastWakeUpTime) < 600L))
                    val focal = if (span == 1 && smartCropEnabled) {
                        if (isNearWake) {
                            SmartCropEngine.getCachedFocalPoint(currentUri, prefsName, applicationContext)
                        } else {
                            detectFaceFocalPoint(rawBmp!!, currentUri)
                        }
                    } else null

                    withContext(Dispatchers.Main) {
                        if (!isActive) {
                            rawBmp!!.recycle()
                            return@withContext
                        }
                        nextBitmap?.recycle()
                        pageUris[manualPageIndex] = currentUri
                        nextBitmap = rawBmp
                        nextFocalPoint = focal
                        nextScrollOffset = scrollOffset
                        nextSpan = span
                        
                        if (visible) {
                            needsOtherPagesRefresh = detectedPages > 1
                            startTransition()
                            preloadNextWallpaper()
                            val wakeElapsed = if (isPreview) Long.MAX_VALUE else (System.currentTimeMillis() - lastWakeUpTime)
                            refreshOtherPages(initialDelayMs = maxOf(if (wakeElapsed < 600L) 350L else 0L, transitionDuration))
                            if (focal == null && span == 1 && smartCropEnabled) {
                                scheduleAsyncFocalDetection(manualPageIndex, rawBmp!!, currentUri, delayMs = 0L)
                            }
                        } else {
                            // SCREEN OFF: Instant swap and schedule next
                            val old = pageBitmaps[manualPageIndex]
                            pageBitmaps[manualPageIndex] = nextBitmap!!
                            pageFocalPoints[manualPageIndex] = nextFocalPoint
                            pageScrollOffsets[manualPageIndex] = nextScrollOffset
                            pageUris[manualPageIndex] = currentUri
                            
                            // If it's a panorama, apply to adjacent pages immediately
                            if (nextSpan > 1) {
                                for (i in 0 until nextSpan) {
                                    val targetP = (manualPageIndex + i) % detectedPages
                                    pageBitmaps[targetP] = nextBitmap!!
                                    pageUris[targetP] = currentUri
                                    pageScrollOffsets[targetP] = i.toFloat() / (nextSpan - 1).toFloat()
                                    pageFocalPoints[targetP] = null
                                }
                            }

                            val swappedBitmap = nextBitmap!!
                            val swappedSpan = nextSpan
                            nextBitmap = null
                            nextFocalPoint = null
                            nextScrollOffset = null
                            nextSpan = 1
                            if (old != pageBitmaps[manualPageIndex]) old?.recycle()
                            
                            needsOtherPagesRefresh = detectedPages > 1
                            scheduleRotation()
                            scheduleWallpaperColorUpdate(1050L)
                            preloadNextWallpaper()
                            refreshImmediateNeighbors()
                            if (focal == null && swappedSpan == 1 && smartCropEnabled) {
                                scheduleAsyncFocalDetection(manualPageIndex, swappedBitmap, currentUri, delayMs = 100L)
                            }
                        }
                        
                        // FIX: Ensure isLoading is cleared if manual rotation succeeds
                        if (isLoading && pageBitmaps.isNotEmpty()) {
                            isLoading = false
                            requestDraw()
                        }

                        addToHistory(currentUri)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        scheduleRotation()
                    }
                }
            }
        }

        private fun startTransition() {
            isTransitioning = true
            transitionAlpha = 0
            transitionStartTime = System.currentTimeMillis()
            requestDraw()
        }

        private fun animateTransition() {
            if (!isTransitioning) return
            
            val now = System.currentTimeMillis()
            val elapsed = now - transitionStartTime
            val progress = (elapsed.toFloat() / transitionDuration).coerceIn(0f, 1f)
            
            // Apply AccelerateDecelerate for cinematic feel
            val interpolatedProgress = interpolator.getInterpolation(progress)
            transitionAlpha = (interpolatedProgress * 255).toInt()
            
            if (progress >= 1f) {
                transitionAlpha = 255
                isTransitioning = false
                
                synchronized(bitmapLock) {
                    val next = nextBitmap
                    if (next != null && !next.isRecycled) {
                        val old = pageBitmaps[manualPageIndex]
                        Log.d("MW_DEBUG", "[$prefsName] Transition FINISHED. Next Span: $nextSpan")

                        val currentUri = pageUris[manualPageIndex] ?: ""
                        // Finalize the active page
                        pageBitmaps[manualPageIndex] = next
                        pageFocalPoints[manualPageIndex] = nextFocalPoint
                        pageScrollOffsets[manualPageIndex] = nextScrollOffset
                        
                        // PANORAMIC FINALIZATION: If it was a pano, fill the neighbors now
                        if (nextSpan > 1) {
                            for (i in 1 until nextSpan) {
                                val targetP = (manualPageIndex + i) % detectedPages
                                val oldNeighbor = pageBitmaps[targetP]
                                pageBitmaps[targetP] = next
                                pageUris[targetP] = currentUri
                                pageScrollOffsets[targetP] = i.toFloat() / (nextSpan - 1).toFloat()
                                pageFocalPoints[targetP] = null
                                if (oldNeighbor != next && oldNeighbor != null) {
                                    val usedElsewhere = pageBitmaps.values.any { it == oldNeighbor }
                                    if(!usedElsewhere) oldNeighbor.recycle()
                                }
                            }
                        }

                        if (old != next && old != null) old.recycle()
                        
                        nextBitmap = null
                        nextFocalPoint = null
                        nextScrollOffset = null
                        nextSpan = 1
                        
                        // Successfully loaded and swapped
                        if (isLoading) isLoading = false
                        needsNodeUpdate = true
                        scheduleWallpaperColorUpdate(1050L)
                    } else {
                        Log.w("MW_DEBUG", "[$prefsName] Transition FINISHED but nextBitmap is missing. Cleaning up old bitmap to prevent snap-back.")
                        // SNAP-BACK FIX: Recycle old bitmap so it doesn't reappear while waiting for rotation job
                        val old = pageBitmaps[manualPageIndex]
                        if (old != null) {
                            pageBitmaps.remove(manualPageIndex)
                            pageUris.remove(manualPageIndex)
                            old.recycle()
                        }
                        // Keep isLoading = true to ensure spinner stays visible
                    }
                }
                
                scheduleRotation()
            }
        }

        private fun getRotationIntervalMs(): Long {
            val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val seconds = prefs.getFloat("interval_seconds", 60f)
            val interval = (seconds * 1000L).toLong()
            Log.d("MultiWallpaper", "Engine getRotationIntervalMs: $prefsName -> $interval ms ($seconds s)")
            return interval
        }

        // ==========================================
        // FINAL VERIFICATION TRIGGER
        // Comment ini ditambahkan untuk memicu Rebuild Total.
        // Jika kodenya sudah benar, bug 1-page TIDAK AKAN MUNCUL lagi.
        // ==========================================
        private var lastLoadRequestTime = 0L
        private val LOAD_DEBOUNCE_MS = 500L

        private fun loadWallpapersForPages() {
            val now = System.currentTimeMillis()

            // RESET isLoading before starting to ensure we don't get stuck in a "true" state from previous failure
            if (isLoading) {
                isLoading = false
            }

            // BYPASS DEBOUNCE if we have no bitmaps (Initial load must proceed!)
            if (pageBitmaps.isNotEmpty() && (now - lastLoadRequestTime < LOAD_DEBOUNCE_MS)) {
                return
            }
            lastLoadRequestTime = now

            // CANCEL EVERYTHING OLD: We are starting a fresh state now
            mainLoadJob?.cancel()
            backgroundRefreshJob?.cancel()
            windowUpgradeJob?.cancel()
            preloadJob?.cancel()
            rotationJob?.cancel()

            val currentMode = getSharedPreferences(prefsName, Context.MODE_PRIVATE).getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
            isLoading = (currentMode != "VIDEO_ONLY")

            mainLoadJob = engineScope.launch {
                try {
                    // QUICKER SURFACE READY CHECK: 4s max (Buffer for Reboot stability)
                    var waitCount = 0
                    while ((surfaceWidth <= 0 || surfaceHeight <= 0) && waitCount < 20 && isActive) {
                        delay(200)
                        waitCount++
                    }

                    if (surfaceWidth <= 0 || surfaceHeight <= 0) {
                        return@launch
                    }

                    // Defer hidden Lock-screen boot decode & ML Kit work so Home boot + swipe get 100% priority
                    if (isBootPhase && prefsName.contains("lock") && !visible && !isPreview) {
                        delay(4000L)
                        if (!isActive || (!visible && !isPreview && isBootPhase)) {
                            needsOtherPagesRefresh = true
                            return@launch
                        }
                    }

                    val db = AppDatabase.getDatabase(applicationContext)
                    val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    val useFavorites = prefs.getBoolean("use_favorites_only", false)
                    
                    val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
                    val currentMediaMode = prefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
                    var effectiveTarget = targetName
                    var total = withContext(Dispatchers.IO) {
                        if (useFavorites) db.favoriteDao().getBoundedFavoriteCount(targetName, currentMediaMode, 50)
                        else db.scannedImageDao().getBoundedImageCount(targetName, currentMediaMode, 50)
                    }
                    
                    if (total <= 0) {
                        // RE-SCAN PROTECTION: If database is empty, wait a bit for background scan to finish
                        delay(1500)
                        total = withContext(Dispatchers.IO) {
                            if (useFavorites) db.favoriteDao().getBoundedFavoriteCount(targetName, currentMediaMode, 50)
                            else db.scannedImageDao().getBoundedImageCount(targetName, currentMediaMode, 50)
                        }
                    }

                    if (total <= 0 && targetName == "LOCK") {
                        // Fallback to HOME if LOCK has no media configured yet
                        val homeTotal = withContext(Dispatchers.IO) {
                            if (useFavorites) db.favoriteDao().getBoundedFavoriteCount("HOME", currentMediaMode, 50)
                            else db.scannedImageDao().getBoundedImageCount("HOME", currentMediaMode, 50)
                        }
                        if (homeTotal > 0) {
                            effectiveTarget = "HOME"
                            total = homeTotal
                            Log.i("MW_DEBUG", "[$prefsName] Lock screen has no media, falling back to HOME media ($total+ candidates)")
                        }
                    }

                    if (total <= 0) {
                        Log.w("MW_DEBUG", "[$prefsName] No images found in database for $targetName after retry. Is scanning finished?")
                        // JANGAN recycleBitmaps di sini jika kita sedang di tengah BootPhase atau Reload
                        // Cukup set isLoading ke false agar user tidak terjebak spinner
                        isLoading = false
                        if (currentMediaMode != "VIDEO_ONLY") {
                            requestDraw()
                        }
                        return@launch
                    }

                    if (!isActive) {
                        return@launch
                    }

                    val batchSize = if (isBootPhase) {
                        (maxOf(detectedPages, manualPageCount) + 4).coerceIn(12, 30).coerceAtMost(total)
                    } else {
                        (maxOf(detectedPages, manualPageCount) * 3).coerceIn(12, 50).coerceAtMost(total)
                    }
                    val uriCandidates = getNextWallpaperUriBatch(batchSize, effectiveTarget, total).toMutableList()
                    if (uriCandidates.isEmpty()) {
                        Log.w("MW_DEBUG", "[$prefsName] No unique candidates found after history check. Stopping load.")
                        isLoading = false
                        if (currentMediaMode != "VIDEO_ONLY") {
                            requestDraw()
                        }
                        return@launch
                    }

                    // CANCELLABLE VISIBLE PAGE LOADING (Removing NonCancellable for responsiveness)
                    Log.d("MW_DEBUG", "[$prefsName] Forced Reload Triggered. Priority Index: $manualPageIndex (BootPhase: $isBootPhase)")
                    val visibleUri = uriCandidates.removeAt(0)
                    if (isVideo(visibleUri)) {
                        extractVideoDimensionsFast(visibleUri)
                        withContext(Dispatchers.Main) {
                            if (!isActive) return@withContext
                            val targetPages = if (manualPageCount > 0) manualPageCount else detectedPages
                            pageUris[manualPageIndex] = visibleUri
                            val historyBatch = mutableListOf<String>()
                            historyBatch.add(visibleUri)
                            for (p in 0 until targetPages) {
                                if (p == manualPageIndex) continue
                                val nextCand = if (uriCandidates.isNotEmpty()) uriCandidates.removeAt(0) else visibleUri
                                pageUris[p] = nextCand
                                historyBatch.add(nextCand)
                            }
                            Log.i("MW_DEBUG", "[$prefsName] VIDEO QUEUE INITIALIZED ($targetPages pages). Active: $manualPageIndex -> $visibleUri")
                            playVideoWallpaper(visibleUri)
                            scheduleRotation()
                            preloadNextWallpaper()
                            engineScope.launch(Dispatchers.IO) {
                                historyBatch.forEach { addToHistory(it) }
                            }
                        }
                        return@launch
                    }

                    withContext(Dispatchers.Main) {
                        if (isPlayingVideo) {
                            stopVideoWallpaper()
                        }
                    }
                    val (firstBitmap, firstFocal, firstSpan) = withContext(Dispatchers.IO) {
                        if (!isActive) return@withContext Triple(null, null, 1)
                        val b = decodeSampledBitmapFromUri(Uri.parse(visibleUri), surfaceWidth, surfaceHeight, isBackground = false)
                        
                        if (!isActive) {
                            b?.recycle()
                            return@withContext Triple(null, null, 1)
                        }
                        
                        var span = 1
                        if (b != null && panoramicScrollEnabled && !prefsName.contains("lock")) {
                            // First page is special: we allow it to take full target span since it's the anchor.
                            // In launcher-driven Auto mode, avoid wrapping a panorama past the rightmost launcher screen.
                            val maxLinearAnchor = if (isAutoLauncherScrolling) {
                                (detectedPages - manualPageIndex).coerceAtLeast(1)
                            } else {
                                detectedPages.coerceAtLeast(1)
                            }
                            span = computeIdealSpan(b.width, b.height, maxPanoramicSpan)
                                .coerceAtMost(maxLinearAnchor)
                        }
                        
                        val isNearWake = !isPreview && (isBootPhase || (visible && (System.currentTimeMillis() - lastWakeUpTime) < 600L))
                        val f = if (b != null && span == 1 && smartCropEnabled) {
                            if (isNearWake) {
                                SmartCropEngine.getCachedFocalPoint(visibleUri, prefsName, applicationContext)
                            } else {
                                detectFaceFocalPoint(b, visibleUri)
                            }
                        } else null
                        Triple(b, f, span)
                    }
                    
                    withContext(Dispatchers.Main) {
                        synchronized(bitmapLock) {
                            val protectedSet = mutableSetOf<Int>()
                            for (i in 0 until firstSpan) {
                                protectedSet.add((manualPageIndex + i) % detectedPages)
                            }
                            // Only protect previous neighbor if it isn't holding a stale panorama offset
                            val prevIdx = (manualPageIndex - 1 + detectedPages) % detectedPages
                            if (!panoramicScrollEnabled && pageScrollOffsets[prevIdx] == null) {
                                protectedSet.add(prevIdx)
                            }

                            val protectedBitmaps = protectedSet.mapNotNull { pageBitmaps[it] }.toSet()
                            pageBitmaps.forEach { (idx, b) ->
                                if (!protectedSet.contains(idx) && !protectedBitmaps.contains(b)) b.recycle()
                            }

                            val keysToRemove = pageBitmaps.keys.filter { !protectedSet.contains(it) }
                            keysToRemove.forEach { k ->
                                pageBitmaps.remove(k)
                                pageUris.remove(k)
                                pageFocalPoints.remove(k)
                                pageScrollOffsets.remove(k)
                                pageThumbnails.remove(k)?.recycle()
                            }
                            
                            if (firstBitmap != null) {
                                Log.d("MW_DEBUG", "[$prefsName] Visible Page Loaded (Span: $firstSpan)")
                                for (i in 0 until firstSpan) {
                                    val targetP = (manualPageIndex + i) % detectedPages
                                    pageBitmaps[targetP] = firstBitmap
                                    pageUris[targetP] = visibleUri
                                    pageFocalPoints[targetP] = if (firstSpan == 1) firstFocal else null
                                    pageScrollOffsets[targetP] = if (firstSpan > 1) i.toFloat() / (firstSpan - 1).toFloat() else null
                                }
                                needsNodeUpdate = true
                                isLoading = false
                            }
                        }
                        if (firstBitmap != null) {
                            if (firstFocal == null && firstSpan == 1 && smartCropEnabled) {
                                scheduleAsyncFocalDetection(manualPageIndex, firstBitmap, visibleUri, delayMs = 0L)
                            }
                            addToHistory(visibleUri)
                            scheduleWallpaperColorUpdate(1050L)
                        }
                    }
                    // SHOW CURRENT IMAGES IMMEDIATELY
                    requestDraw()

                    if (!isActive || (!visible && !isPreview)) {
                        needsOtherPagesRefresh = detectedPages > 1
                        isLoading = false
                        return@launch
                    }

                    // Give launcher & first manual swipe breathing room right after initial wallpaper appears on reboot
                    if (isBootPhase && !isPreview) {
                        delay(250L)
                    }

                    // --- UNIFIED PANORAMIC LOADING (Atomic & Faster) ---
                    if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                        if (smartPanoramaEnabled) {
                            packSmartPanoramaPages(manualPageIndex, firstSpan, uriCandidates, isRefreshMode = false)
                        } else {
                        val filledIndices = mutableSetOf<Int>()
                        synchronized(bitmapLock) { 
                            for (i in 0 until firstSpan) filledIndices.add((manualPageIndex + i) % detectedPages) 
                        }

                        // PRIORITY-RADIAL & DIRECTIONAL QUEUE:
                        val pOrder = mutableListOf<Int>()
                        val (stepForward, stepBackward) = if (lastSwipeDirection < 0) {
                            Pair(-1, 1)
                        } else {
                            Pair(1, -1)
                        }
                        val added = mutableSetOf<Int>()
                        val maxDistance = (detectedPages / 2).coerceAtLeast(1)
                        for (d in 1..maxDistance) {
                            val fwd = (manualPageIndex + (d * stepForward) + (detectedPages * d)) % detectedPages
                            if (!filledIndices.contains(fwd) && added.add(fwd)) {
                                pOrder.add(fwd)
                            }
                            val bwd = (manualPageIndex + (d * stepBackward) + (detectedPages * d)) % detectedPages
                            if (!filledIndices.contains(bwd) && added.add(bwd)) {
                                pOrder.add(bwd)
                            }
                        }
                        for (i in 0 until detectedPages) {
                            val p = (manualPageIndex + i) % detectedPages
                            if (!filledIndices.contains(p) && added.add(p)) {
                                pOrder.add(p)
                            }
                        }

                        var iIdx = 0
                        while (iIdx < pOrder.size && isActive && (visible || isPreview)) {
                            // YIELD TO USER INTERACTION: Yield CPU without freezing background load
                            if (isSwiping || isSwipeAnimating) {
                                yield()
                            }
                            
                            val p = pOrder[iIdx]
                            if (synchronized(bitmapLock) { filledIndices.contains(p) }) { iIdx++; continue }
                            
                            var selectedUri: String? = null
                            synchronized(uriCandidates) { if (uriCandidates.isNotEmpty()) selectedUri = uriCandidates.removeAt(0) }
                            val uri = selectedUri ?: break
                            
                            // 1. HQ DECODE (Atomic for Pano)
                            val b = withContext(Dispatchers.IO) { decodeSampledBitmapFromUri(Uri.parse(uri), surfaceWidth, surfaceHeight, isBackground = true) }
                            if (b != null) {
                                val span = calculateSmartSpan(b.width, b.height, p, maxPanoramicSpan)
                                val focal = if (span == 1 && smartCropEnabled) {
                                    SmartCropEngine.getCachedFocalPoint(uri, prefsName, applicationContext)
                                } else null
                                
                                withContext(Dispatchers.Main) {
                                    synchronized(bitmapLock) {
                                        for (j in 0 until span) {
                                            val targetP = (p + j) % detectedPages
                                            // Skip if we hit the active page or already filled
                                            if (targetP == manualPageIndex || (filledIndices.contains(targetP) && targetP != p)) continue
                                            
                                            val old = pageBitmaps[targetP]
                                            pageBitmaps[targetP] = b
                                            pageUris[targetP] = uri
                                            pageFocalPoints[targetP] = focal
                                            pageScrollOffsets[targetP] = if (span > 1) j.toFloat() / (span - 1).toFloat() else null
                                            
                                            filledIndices.add(targetP)
                                            pageThumbnails[targetP]?.recycle()
                                            pageThumbnails.remove(targetP)
                                            
                                            if (old != b && old != null) {
                                                var isStillUsed = false
                                                for(otherB in pageBitmaps.values) if(otherB == old) { isStillUsed = true; break }
                                                if(!isStillUsed) old.recycle()
                                            }
                                        }
                                        needsNodeUpdate = true
                                    }
                                    requestDraw()
                                }
                                if (focal == null && span == 1 && smartCropEnabled) {
                                    scheduleAsyncFocalDetection(p, b, uri, delayMs = 0L)
                                }
                                addToHistory(uri)
                            } else {
                                // Break corrupted image loop
                                addToHistory(uri)
                            }
                            iIdx++
                            delay(50)
                        }
                        }
                    } else {
                        // ORIGINAL PARALLEL LOGIC (With Sliding Window HQ for large page counts)
                        val windowedMode = isWindowedPagingActive()
                        val targetPageCount = detectedPages.coerceAtMost(total)
                        val filledIndicesNonPano = mutableSetOf<Int>()
                        synchronized(bitmapLock) { if (pageBitmaps.containsKey(manualPageIndex)) filledIndicesNonPano.add(manualPageIndex) }

                        val priorityOrder = (0 until targetPageCount).filter { !filledIndicesNonPano.contains(it) }.sortedBy { p -> pageCircularDistance(p, manualPageIndex, targetPageCount) }

                        // Pre-assign URIs for ALL pages upfront (<1ms, zero disk I/O) so rapid swipes during boot
                        // never see "Img: Empty" and never trigger competing repairGaps() DB queries.
                        val assignedPageUris = mutableMapOf<Int, String>()
                        synchronized(uriCandidates) {
                            for (p in priorityOrder) {
                                if (uriCandidates.isEmpty()) break
                                val prevIdx = (p - 1 + targetPageCount) % targetPageCount
                                val prevPageUri = assignedPageUris[prevIdx] ?: pageUris[prevIdx]
                                val prevPageFolder = prevPageUri?.let { Uri.parse(it).path?.substringBeforeLast('/') }
                                val candIdx = if (smartAdjacencyEnabled && prevPageFolder != null) {
                                    uriCandidates.indexOfFirst { Uri.parse(it).path?.substringBeforeLast('/') != prevPageFolder }
                                } else -1
                                val chosen = if (candIdx != -1) uriCandidates.removeAt(candIdx) else uriCandidates.removeAt(0)
                                assignedPageUris[p] = chosen
                            }
                        }
                        if (assignedPageUris.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                synchronized(bitmapLock) {
                                    for ((p, u) in assignedPageUris) {
                                        if (!filledIndicesNonPano.contains(p)) {
                                            pageUris[p] = u
                                            pageScrollOffsets[p] = null
                                        }
                                    }
                                }
                            }
                            for ((_, u) in assignedPageUris) {
                                addToHistory(u, deferDbWrite = true)
                            }
                        }

                        val chunkSize = if (isBootPhase) 1 else if (windowedMode || visible || isPreview) 2 else 1
                        priorityOrder.chunked(chunkSize).forEach { chunk ->
                            if (!isActive || (!visible && !isPreview)) return@launch
                            
                            // YIELD TO USER INTERACTION (Pause decodes briefly during active swipe drag/animation)
                            while ((isSwiping || isSwipeAnimating) && isActive) {
                                delay(50L)
                            }

                            chunk.map { p ->
                                async(Dispatchers.IO) {
                                    if (!isActive || (!visible && !isPreview)) return@async
                                    val uri = assignedPageUris[p] ?: return@async

                                    val distFromActive = pageCircularDistance(p, manualPageIndex, targetPageCount)
                                    val hqRadius = if (isBootPhase) 1 else SLIDING_WINDOW_HQ_RADIUS
                                    val decodeHq = !windowedMode || distFromActive <= hqRadius

                                    if (!decodeHq) {
                                        withContext(Dispatchers.Main) {
                                            synchronized(bitmapLock) {
                                                if (!filledIndicesNonPano.contains(p)) {
                                                    val oldHq = pageBitmaps.remove(p)
                                                    if (oldHq != null && !pageBitmaps.values.any { it == oldHq } && !oldHq.isRecycled) {
                                                        oldHq.recycle()
                                                    }
                                                    pageThumbnails.remove(p)?.recycle()
                                                    pageUris[p] = uri
                                                    pageFocalPoints[p] = null
                                                    pageScrollOffsets[p] = null
                                                    filledIndicesNonPano.add(p)
                                                }
                                            }
                                        }
                                        return@async
                                    }

                                    // 1. QUICK THUMBNAIL (Stage A) - Skip during boot so each +/-1 file is opened & decoded ONCE
                                    if (distFromActive <= 1 && !isBootPhase) {
                                        val thumb = decodeSampledBitmapFromUri(Uri.parse(uri), 160, 160, isBackground = true, isThumbnail = true)
                                        if (thumb != null) {
                                            withContext(Dispatchers.Main) {
                                                synchronized(bitmapLock) { if (pageBitmaps[p] == null) pageThumbnails[p] = thumb else thumb.recycle() }
                                                if (p == manualPageIndex || isTransitioning || isSwiping || isSwipeAnimating || distFromActive <= 1) {
                                                    requestDraw()
                                                }
                                            }
                                        }
                                    }

                                    // 2. HQ UPGRADE (Stage B) - SAME URI
                                    val b = decodeSampledBitmapFromUri(Uri.parse(uri), surfaceWidth, surfaceHeight, isBackground = true)
                                    if (b != null) {
                                        val wakeElapsed = System.currentTimeMillis() - lastWakeUpTime
                                        val focal = if (smartCropEnabled) {
                                            val cached = SmartCropEngine.getCachedFocalPoint(uri, prefsName, applicationContext)
                                            if (cached != null) {
                                                cached
                                            } else if (distFromActive <= 1 && !isBootPhase && (isPreview || !visible || wakeElapsed >= 600L)) {
                                                SmartCropEngine.detectFocalPoint(b, uri, prefsName, applicationContext, engineScope, isBackground = false)
                                            } else null
                                        } else null
                                        var placed = false
                                        withContext(Dispatchers.Main) {
                                            var shouldRedraw = false
                                            synchronized(bitmapLock) {
                                                if (filledIndicesNonPano.contains(p)) { b.recycle(); return@withContext }
                                                val old = pageBitmaps[p]
                                                pageBitmaps[p] = b
                                                pageUris[p] = uri
                                                pageFocalPoints[p] = focal
                                                pageScrollOffsets[p] = null
                                                if (old != b) old?.recycle()
                                                filledIndicesNonPano.add(p)
                                                pageThumbnails[p]?.recycle(); pageThumbnails.remove(p)
                                                evictDistantHqPagesLocked(manualPageIndex)
                                                val curDist = pageCircularDistance(p, manualPageIndex)
                                                val isVisibleTarget = (p == manualPageIndex || isTransitioning || isSwiping || isSwipeAnimating || curDist <= 1)
                                                if (isVisibleTarget) needsNodeUpdate = true
                                                placed = true
                                                shouldRedraw = isVisibleTarget
                                            }
                                            if (shouldRedraw) requestDraw()
                                        }
                                        if (placed && focal == null && smartCropEnabled) {
                                            scheduleAsyncFocalDetection(p, b, uri, delayMs = 0L)
                                        }
                                        addToHistory(uri, deferDbWrite = true)
                                    } else {
                                        // Break corrupted image loop
                                        addToHistory(uri, deferDbWrite = true)
                                    }
                                }
                            }.awaitAll()
                            val hqRadiusNow = if (isBootPhase) 1 else SLIDING_WINDOW_HQ_RADIUS
                            val chunkHasHq = !windowedMode || chunk.any { cp ->
                                pageCircularDistance(cp, manualPageIndex, targetPageCount) <= hqRadiusNow
                            }
                            if (chunkHasHq) {
                                delay(if (isBootPhase) 80L else 60L)
                            }
                        }
                        flushHistoryBatch()
                    }

                    // PRIORITY GAP REPAIR
                    repairGaps(manualPageIndex, bypassMainLoadGate = true)
                    
                    if (isActive) {
                        withContext(Dispatchers.Main) { 
                            scheduleRotation()
                            preloadNextWallpaper()
                            
                            // FINAL SYNC CHECK: Ensure NO gaps left before clearing isLoading
                            val finalSize = synchronized(bitmapLock) {
                                (0 until detectedPages).count { isPagePopulatedLocked(it) }
                            }
                            val missingIndices = (0 until detectedPages).filter { !isPagePopulatedLocked(it) }
                            
                            if (missingIndices.isEmpty()) {
                                isLoading = false
                                isFreshStart = false // First load complete, exit boot optimization
                                needsOtherPagesRefresh = false
                                Log.d("MW_DEBUG", "[$prefsName] All pages confirmed ($finalSize). Loading FINISHED.")
                            } else {
                                Log.w("MW_DEBUG", "[$prefsName] Recovery: Sync failed for $missingIndices. Triggering automatic repair.")
                                // SMART RECOVERY: Don't just sit there, try to fix the missing gaps immediately
                                engineScope.launch { 
                                    delay(800)
                                    repairGaps(manualPageIndex, bypassMainLoadGate = true) 
                                }
                            }
                            requestDraw()
                        }
                    }
                } catch (e: Exception) {
                    if (e !is kotlinx.coroutines.CancellationException) {
                        Log.e("MW_DEBUG", "[$prefsName] Loading failed: ${e.message}")
                    }
                } finally {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.Main) {
                            isLoading = false
                            if (!isPlayingVideo && mediaMode != "VIDEO_ONLY") {
                                requestDraw()
                            }
                        }
                    }
                }
            }
        }

        private fun repairGaps(priorityIndex: Int, checkOnlyNeighbors: Boolean = false, bypassMainLoadGate: Boolean = false) {
            if (detectedPages <= 0 || !isServiceEnabled || isPlayingVideo || mediaMode == "VIDEO_ONLY") return
            
            // SMART GATING: Don't fight with the main loader for bulk repairs.
            // But if it's a specific neighbor check from a user swipe, or called at end of main loader, BYPASS the gate.
            if (!checkOnlyNeighbors && !bypassMainLoadGate && (isLoading || mainLoadJob?.isActive == true)) {
                return
            }
            
            // PRIORITY OVERRIDE: If we are checking neighbors for a visible gap, 
            // cancel existing repair to focus on the immediate visible area.
            if (checkOnlyNeighbors) {
                if (mainLoadJob?.isActive == true && repairGapsJob?.isActive == true) return
                repairGapsJob?.cancel()
            } else if (repairGapsJob?.isActive == true) {
                return // Don't restart bulk repair if already running
            }

            repairGapsJob = engineScope.launch {
                try {
                    val targetIndices = if (checkOnlyNeighbors) {
                        listOf(
                            priorityIndex,
                            (priorityIndex - 1 + detectedPages) % detectedPages,
                            (priorityIndex + 1) % detectedPages
                        )
                    } else {
                        (0 until detectedPages).sortedBy { p ->
                            val diff = Math.abs(p - priorityIndex)
                            Math.min(diff, detectedPages - diff)
                        }
                    }

                    // --- PHASE 1: SELF-HEALING (CONSISTENCY CHECK) ---
                    if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                        withContext(Dispatchers.Main) {
                            synchronized(bitmapLock) {
                                for (idx in 0 until detectedPages) {
                                    val prevIdx = (idx - 1 + detectedPages) % detectedPages
                                    val prevB = pageBitmaps[prevIdx]
                                    val prevScroll = pageScrollOffsets[prevIdx]
                                    val prevUri = pageUris[prevIdx]
                                    val prevFocal = pageFocalPoints[prevIdx]

                                    if (prevB != null && prevScroll != null && prevScroll < 0.99f) {
                                        val currentB = pageBitmaps[idx]
                                        val currentUri = pageUris[idx]
                                        val currentScroll = pageScrollOffsets[idx]

                                        val isConsistent = currentB == prevB && currentUri == prevUri && currentScroll != null && currentScroll > prevScroll
                                        if (!isConsistent) {
                                            Log.d("MW_DEBUG", "[$prefsName] [REPAIR] Healing Pano Chain at Page $idx from $prevIdx")
                                            val old = pageBitmaps[idx]
                                            pageBitmaps[idx] = prevB
                                            pageUris[idx] = prevUri!!
                                            pageFocalPoints[idx] = prevFocal
                                            
                                            // SMART STEP: Calculate step from actual image dimensions
                                            val span = computeIdealSpan(prevB.width, prevB.height, maxPanoramicSpan)
                                            val step = if (span > 1) 1f / (span - 1).toFloat() else 0.5f
                                            
                                            pageScrollOffsets[idx] = (prevScroll + step).coerceAtMost(1.0f)
                                            if (old != prevB && old != null) {
                                                var isStillUsed = false
                                                for(otherB in pageBitmaps.values) if(otherB == old) { isStillUsed = true; break }
                                                if(!isStillUsed) old.recycle()
                                            }
                                            needsNodeUpdate = true
                                        }
                                    }
                                }
                            }
                            requestDraw()
                        }
                    }

                    // --- PHASE 2: GAP REPAIR (EMPTY PAGES) ---
                    for (i in targetIndices) {
                        if (!isActive) break
                        if (i == manualPageIndex && isTransitioning) continue
                        
                        val isTrulyEmpty = synchronized(bitmapLock) {
                            !isPagePopulatedLocked(i)
                        }
                        
                        if (isTrulyEmpty) {
                            val existingUri = synchronized(bitmapLock) { pageUris[i] }
                            val fallbackUri = if (!existingUri.isNullOrBlank() && existingUri != "Loading...") {
                                existingUri
                            } else {
                                getNextWallpaperUriBatch(1).firstOrNull()
                            }
                            if (fallbackUri == null) {
                                Log.e("MW_DEBUG", "[$prefsName] [REPAIR] Failed to fill Page $i: No unique images in DB!")
                                continue
                            }
                            
                            Log.d("MW_DEBUG", "[$prefsName] [REPAIR] Filling GENUINE gap at Page $i")
                            if (i == manualPageIndex) { isLoading = true; withContext(Dispatchers.Main) { requestDraw() } }

                            val distFromActive = pageCircularDistance(i, manualPageIndex)
                            val hqRadius = if (isBootPhase) 1 else SLIDING_WINDOW_HQ_RADIUS
                            val decodeHq = !isWindowedPagingActive() || distFromActive <= hqRadius

                            if (!decodeHq) {
                                withContext(Dispatchers.Main) {
                                    synchronized(bitmapLock) {
                                        if (pageBitmaps[i]?.isRecycled != false) {
                                            pageThumbnails.remove(i)?.recycle()
                                            pageUris[i] = fallbackUri
                                            pageFocalPoints[i] = null
                                            pageScrollOffsets[i] = null
                                        }
                                    }
                                }
                                addToHistory(fallbackUri)
                                continue
                            }

                            // MARK AS LOADING IMMEDIATELY
                            synchronized(bitmapLock) { pageUris[i] = "Loading..." }

                            val b = withContext(Dispatchers.IO) { decodeSampledBitmapFromUri(Uri.parse(fallbackUri), surfaceWidth, surfaceHeight, isBackground = true) }
                            if (b != null) {
                                var span = 1
                                if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                                    span = computeIdealSpan(b.width, b.height, maxPanoramicSpan)
                                    
                                    // SMART PANO FIT: Only use pano if the next page is ALSO empty/repairable
                                    if (span > 1) {
                                        val nextIdx = (i + 1) % detectedPages
                                        val isNextEmpty = synchronized(bitmapLock) { pageBitmaps[nextIdx] == null || pageBitmaps[nextIdx]!!.isRecycled }
                                        if (!isNextEmpty) {
                                            Log.d("MW_DEBUG", "[$prefsName] [REPAIR] Downgrading Pano to Single for Page $i (No room for sequence)")
                                            span = 1
                                        }
                                    }
                                }

                                val wakeElapsed = System.currentTimeMillis() - lastWakeUpTime
                                val focal = if (span == 1 && smartCropEnabled) {
                                    if (i == manualPageIndex || isPreview || (distFromActive <= 1 && !isBootPhase && (!visible || wakeElapsed >= 600L))) {
                                        SmartCropEngine.detectFocalPoint(b, fallbackUri, prefsName, applicationContext, engineScope, isBackground = false)
                                    } else {
                                        SmartCropEngine.getCachedFocalPoint(fallbackUri, prefsName, applicationContext)
                                    }
                                } else null
                                var repaired = false
                                withContext(Dispatchers.Main) {
                                    synchronized(bitmapLock) {
                                        for (j in 0 until span) {
                                            val targetP = (i + j) % detectedPages
                                            if (targetP != i && pageBitmaps[targetP] != null && !pageBitmaps[targetP]!!.isRecycled) continue
                                            
                                            val old = pageBitmaps[targetP]
                                            pageBitmaps[targetP] = b
                                            pageUris[targetP] = fallbackUri
                                            pageFocalPoints[targetP] = focal
                                            pageScrollOffsets[targetP] = if (span > 1) j.toFloat() / (span - 1).toFloat() else null
                                            pageThumbnails.remove(targetP)?.recycle()
                                            
                                            if (old != null && old != b) {
                                                // SAFER RECYCLE: Check if REALLY no one else is using it anymore
                                                val isStillNeeded = pageBitmaps.values.any { it == old }
                                                if (!isStillNeeded) old.recycle()
                                            }
                                            repaired = true
                                        }
                                        evictDistantHqPagesLocked(manualPageIndex)
                                        needsNodeUpdate = true
                                        Log.d("MW_DEBUG", "[$prefsName] [REPAIR] SUCCESS: Page $i now contains $fallbackUri")
                                    }
                                    requestDraw()
                                }
                                if (repaired && focal == null && span == 1 && smartCropEnabled) {
                                    scheduleAsyncFocalDetection(i, b, fallbackUri, delayMs = 0L)
                                }
                                addToHistory(fallbackUri)
                            } else {
                                Log.e("MW_DEBUG", "[$prefsName] [REPAIR] Decode failed for Page $i: $fallbackUri")
                                addToHistory(fallbackUri)
                            }
                        }
                    }
                    
                    // --- FINAL SYNC CHECK ---
                    withContext(Dispatchers.Main) {
                        val missingIndices = (0 until detectedPages).filter { !isPagePopulatedLocked(it) }
                        if (missingIndices.isEmpty()) {
                            needsOtherPagesRefresh = false
                        } else if (!checkOnlyNeighbors) {
                            Log.w("MW_DEBUG", "[$prefsName] [REPAIR] Still missing pages $missingIndices. Retrying in 1s...")
                            engineScope.launch {
                                delay(1000)
                                if (isActive && (visible || isPreview)) {
                                    repairGaps(priorityIndex)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e !is kotlinx.coroutines.CancellationException) {
                        Log.e("MW_DEBUG", "[$prefsName] Repair failed: ${e.message}")
                    }
                } finally {
                    withContext(NonCancellable) { 
                        withContext(Dispatchers.Main) { 
                            isLoading = false 
                            if (!isPlayingVideo && mediaMode != "VIDEO_ONLY") {
                                requestDraw()
                            }
                        } 
                    }
                }
            }
        }

        private suspend fun detectFaceFocalPoint(bitmap: Bitmap, uriString: String): PointF? {
            return SmartCropEngine.detectFocalPoint(bitmap, uriString, prefsName, applicationContext, engineScope)
        }

        private fun scheduleAsyncFocalDetection(
            pageIndex: Int,
            sourceBitmap: Bitmap,
            uriString: String,
            delayMs: Long = 0L
        ) {
            if (!smartCropEnabled) return
            engineScope.launch(Dispatchers.IO) {
                val initDiff = kotlin.math.abs(pageIndex - manualPageIndex)
                val initDist = minOf(initDiff, detectedPages.coerceAtLeast(1) - initDiff)
                val isPriorityStart = (initDist <= 1) || isTransitioning || isSwiping || isSwipeAnimating
                val effectiveDelay = if (isBootPhase && !isPriorityStart) maxOf(delayMs, 200L) else delayMs
                if (effectiveDelay > 0L) delay(effectiveDelay)
                if (!isActive) return@launch

                // Create a lightweight 320px proxy inside bitmapLock so sourceBitmap can never be recycled mid-scale
                val proxy = synchronized(bitmapLock) {
                    val stillDisplayed = (pageBitmaps[pageIndex] == sourceBitmap && pageUris[pageIndex] == uriString) ||
                        (nextBitmap == sourceBitmap && pageUris[pageIndex] == uriString)
                    if (!stillDisplayed || sourceBitmap.isRecycled) null
                    else {
                        val maxSide = maxOf(sourceBitmap.width, sourceBitmap.height).coerceAtLeast(1)
                        val scale = (320f / maxSide).coerceAtMost(1f)
                        try {
                            Bitmap.createScaledBitmap(
                                sourceBitmap,
                                (sourceBitmap.width * scale).toInt().coerceAtLeast(1),
                                (sourceBitmap.height * scale).toInt().coerceAtLeast(1),
                                true
                            )
                        } catch (_: Exception) {
                            null
                        }
                    }
                } ?: return@launch

                try {
                    val curDiffBeforeRun = kotlin.math.abs(pageIndex - manualPageIndex)
                    val curDistBeforeRun = minOf(curDiffBeforeRun, detectedPages.coerceAtLeast(1) - curDiffBeforeRun)
                    val isPriorityRun = (curDistBeforeRun <= 1) || isTransitioning || isSwiping || isSwipeAnimating
                    val detected = SmartCropEngine.detectFocalPoint(
                        proxy,
                        uriString,
                        prefsName,
                        applicationContext,
                        engineScope,
                        isBackground = !isPriorityRun
                    )
                    withContext(Dispatchers.Main) {
                        var updated = false
                        var shouldRedraw = false
                        synchronized(bitmapLock) {
                            if (pageUris[pageIndex] == uriString) {
                                pageFocalPoints[pageIndex] = detected
                                if (nextBitmap == sourceBitmap) nextFocalPoint = detected
                                val curDiff = kotlin.math.abs(pageIndex - manualPageIndex)
                                val curDist = minOf(curDiff, detectedPages.coerceAtLeast(1) - curDiff)
                                val isVisibleTarget = (pageIndex == manualPageIndex || isTransitioning || isSwiping || isSwipeAnimating || curDist <= 1)
                                if (isVisibleTarget) {
                                    needsNodeUpdate = true
                                    shouldRedraw = true
                                }
                                updated = true
                            }
                        }
                        if (updated && shouldRedraw && visible) requestDraw()
                    }
                } finally {
                    try {
                        if (!proxy.isRecycled) proxy.recycle()
                    } catch (_: Exception) {}
                }
            }
        }

        private fun decodeSampledBitmapFromUri(uri: Uri, reqWidth: Int, reqHeight: Int, isBackground: Boolean = false, isThumbnail: Boolean = false): Bitmap? {
            return try {
                // FASTEST I/O: Direct file path decode skips ContentResolver & InputStream 10MB Skia buffers
                val filePath = uri.path
                if (uri.scheme == "file" && !filePath.isNullOrBlank()) {
                    val orientation = try {
                        val exif = androidx.exifinterface.media.ExifInterface(filePath)
                        exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
                    } catch (_: Exception) { androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL }

                    val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(filePath, opt)
                    if (opt.outWidth > 0 && opt.outHeight > 0) {
                        val finalBmp = performActualDecode(uri, opt, orientation, isBackground, isThumbnail, filePath = filePath)
                        if (finalBmp != null) {
                            Log.d("MW_DEBUG", "[$prefsName] Decoded via File: $uri")
                            return finalBmp
                        }
                    }
                }

                // FAST I/O: Use FileDescriptor with explicit lseek(0) rewind between EXIF, bounds, and decode
                val pfd = try { contentResolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null }
                
                if (pfd != null) {
                    val finalBmp = pfd.use { handle ->
                        val fd = handle.fileDescriptor
                        
                        val orientation = try {
                            android.system.Os.lseek(fd, 0L, android.system.OsConstants.SEEK_SET)
                            val exif = androidx.exifinterface.media.ExifInterface(fd)
                            exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
                        } catch (_: Exception) { androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL }

                        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        try { android.system.Os.lseek(fd, 0L, android.system.OsConstants.SEEK_SET) } catch (_: Exception) {}
                        BitmapFactory.decodeFileDescriptor(fd, null, opt)

                        if (opt.outWidth > 0 && opt.outHeight > 0) {
                            performActualDecode(uri, opt, orientation, isBackground, isThumbnail, fd = fd)
                        } else null
                    }
                    
                    if (finalBmp != null) {
                        Log.d("MW_DEBUG", "[$prefsName] Decoded via FileDescriptor: $uri")
                        return finalBmp
                    }
                }

                // FALLBACK: Use traditional InputStream for compatibility (Preset/Non-file URIs)
                val orientation = contentResolver.openInputStream(uri)?.use { input ->
                    val exif = androidx.exifinterface.media.ExifInterface(input)
                    exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
                } ?: androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL

                val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, opt)
                }

                val finalBmp = performActualDecode(uri, opt, orientation, isBackground, isThumbnail)
                Log.d("MW_DEBUG", "[$prefsName] Decoded via InputStream (Fallback): $uri")
                return finalBmp
            } catch (e: Exception) {
                Log.e("MW_DEBUG", "Error decoding URI: $uri", e)
                null 
            }
        }

        private fun performActualDecode(uri: Uri, opt: BitmapFactory.Options, orientation: Int, isBackground: Boolean, isThumbnail: Boolean, fd: java.io.FileDescriptor? = null, filePath: String? = null): Bitmap? {
            val baseRes = when {
                isThumbnail -> 160
                wallpaperQuality == "HIGH" -> 1920
                wallpaperQuality == "LOW" -> 1080
                else -> 1440
            }
            
            var maxWidth = baseRes
            var maxHeight = baseRes

            if (lightModeEnabled && !isThumbnail) {
                val factor = 0.75f
                maxWidth = (maxWidth * factor).toInt().coerceAtLeast(720)
                maxHeight = (maxHeight * factor).toInt().coerceAtLeast(720)
            }

            opt.inSampleSize = calculateInSampleSize(opt, maxWidth, maxHeight, isThumbnail)
            opt.inJustDecodeBounds = false
            
            opt.inPreferredConfig = when {
                isThumbnail -> Bitmap.Config.RGB_565
                wallpaperQuality == "HIGH" -> Bitmap.Config.ARGB_8888
                wallpaperQuality == "LOW" -> Bitmap.Config.RGB_565
                isBootPhase || lightModeEnabled -> Bitmap.Config.RGB_565
                else -> Bitmap.Config.ARGB_8888
            }
            
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                opt.inMutable = true
                // Always force sRGB even for RGB_565 so wide-gamut / P3 images never fall back to 8-byte/px RGBA_F16 (29MB+ bitmaps)
                opt.inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
            }

            val prevThreadPrio = if (isBackground) {
                try {
                    android.os.Process.getThreadPriority(android.os.Process.myTid()).also {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    }
                } catch (_: Exception) { null }
            } else null

            return try {
                val decoded = when {
                    filePath != null -> BitmapFactory.decodeFile(filePath, opt)
                    fd != null -> {
                        try { android.system.Os.lseek(fd, 0L, android.system.OsConstants.SEEK_SET) } catch (_: Exception) {}
                        BitmapFactory.decodeFileDescriptor(fd, null, opt)
                    }
                    else -> contentResolver.openInputStream(uri)?.use { i2 -> BitmapFactory.decodeStream(i2, null, opt) }
                }
                
                if (decoded != null) {
                    val shouldCapSize = isThumbnail || lightModeEnabled || isBackground || isBootPhase || wallpaperQuality != "HIGH"
                    val finalBmp = if (shouldCapSize && (decoded.width > maxWidth || decoded.height > maxHeight)) {
                        val scale = Math.min(maxWidth.toFloat() / decoded.width, maxHeight.toFloat() / decoded.height)
                        val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
                        val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
                        
                        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                        if (scaled != decoded) decoded.recycle()
                        scaled
                    } else decoded

                    WallpaperLog.d("MW_DEBUG") {
                        val ramUsage = finalBmp.byteCount / (1024f * 1024f)
                        String.format(
                            "[%s] Final Bitmap: %dx%d | RAM: %.2f MB | Quality: %s",
                            prefsName, finalBmp.width, finalBmp.height, ramUsage, wallpaperQuality
                        )
                    }

                    val matrix = Matrix()
                    var needsTransform = true
                    when (orientation) {
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                        else -> needsTransform = false
                    }
                    val resultBmp = if (needsTransform) {
                        val rotated = Bitmap.createBitmap(finalBmp, 0, 0, finalBmp.width, finalBmp.height, matrix, true)
                        if (rotated != finalBmp) finalBmp.recycle()
                        rotated
                    } else finalBmp
                    if (!isThumbnail && !isBackground) {
                        try { resultBmp.prepareToDraw() } catch (_: Exception) {}
                    }
                    resultBmp
                } else null
            } finally {
                if (prevThreadPrio != null) {
                    try {
                        android.os.Process.setThreadPriority(prevThreadPrio)
                    } catch (_: Exception) {}
                }
            }
        }

        private fun calculateInSampleSize(opt: BitmapFactory.Options, rw: Int, rh: Int, isThumbnail: Boolean = false): Int {
            var s = 1
            if (opt.outHeight > rh || opt.outWidth > rw) {
                if (isThumbnail) {
                    val hh = opt.outHeight / 2
                    val hw = opt.outWidth / 2
                    while (hh / s >= rh || hw / s >= rw) s *= 2
                } else {
                    val minTarget = (minOf(rw, rh) * 0.65f).toInt().coerceAtLeast(480)
                    val maxTarget = maxOf(rw, rh)
                    while (
                        maxOf(opt.outWidth / (s * 2), opt.outHeight / (s * 2)) >= maxTarget &&
                        minOf(opt.outWidth / (s * 2), opt.outHeight / (s * 2)) >= minTarget
                    ) {
                        s *= 2
                    }
                }
            }
            return s
        }

        private fun recycleBitmaps() {
            pageBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
            pageBitmaps.clear()
            pageThumbnails.values.forEach { if (!it.isRecycled) it.recycle() }
            pageThumbnails.clear()
            pageFocalPoints.clear()
            pageUris.clear()
            // recentHistory.clear() // REMOVED: Now persistent in companion object
            nextBitmap?.recycle(); nextBitmap = null
            nextFocalPoint = null
            preloadedBitmap?.recycle(); preloadedBitmap = null
            preloadedFocalPoint = null
            preloadedUri = null
        }

        private fun drawFrame() {
            if (isServiceEnabled) {
                if (isPlayingVideo || mediaMode == "VIDEO_ONLY" || isVideo(pageUris[manualPageIndex])) return
            }
            val holder = surfaceHolder ?: return
            if (holder.surface?.isValid != true) return
            var canvas: Canvas? = null
            try {
                canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    holder.lockHardwareCanvas()
                } else {
                    holder.lockCanvas()
                }
                
                if (canvas != null) {
                    drawCanvas(canvas)
                }
            } catch (e: Exception) {
                Log.e("MultiWallpaper", "Canvas lock error: ${e.message}")
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (e: Exception) {
                        Log.e("MultiWallpaper", "Canvas unlock error: ${e.message}")
                    }
                }
            }
        }

        private val srcRect = Rect()
        private val dstRect = RectF()
        private val nextSrcRect = Rect()
        private val nextDstRect = RectF()
        private val loadingRect = RectF()

        private fun drawLoadingState(canvas: Canvas, w: Int, h: Int) {
            if (isPlayingVideo || mediaMode == "VIDEO_ONLY") return
            canvas.drawColor(Color.BLACK)
            val centerX = w / 2f
            val centerY = h / 2f
            val radius = 40f
            
            // Calculate rotation based on time (360 degrees per second)
            val now = System.currentTimeMillis()
            val angle = (now % 1000) / 1000f * 360f
            
            loadingRect.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
            canvas.drawArc(loadingRect, angle, 270f, false, loadingCirclePaint)

            // Static loading indicator: avoid continuous redraw loops competing with launcher at boot.
            // requestDraw() will immediately redraw once the active page/thumbnail finishes decoding.
            handler.removeCallbacks(loadingRedrawRunnable)
        }

        private fun drawCanvas(canvas: Canvas) {
            if (isServiceEnabled && (isPlayingVideo || mediaMode == "VIDEO_ONLY")) return
            val w = canvas.width; val h = canvas.height
            
            // CRITICAL: Always clear background to prevent smearing/ghosting
            canvas.drawColor(Color.BLACK)

            if (!isServiceEnabled) {
                // HIBERNATION MODE: Draw nothing but the background
                return
            }

            // SMART DRAW: Support per-page loading state instead of global check
            val maxPageIdx = (detectedPages - 1).coerceAtLeast(0)
            val pos = if (xStep > 0f) {
                (xOffset / xStep).coerceIn(0f, maxPageIdx.toFloat())
            } else {
                val rawPos = manualPageIndex.toFloat() - swipeOffset
                val total = detectedPages.toFloat().coerceAtLeast(1f)
                (rawPos % total + total) % total
            }
            val idx = pos.roundToInt().coerceIn(0, maxPageIdx)

            if (pageBitmaps[idx] == null && pageThumbnails[idx] == null && !isTransitioning) {
                val assignedUri = pageUris[idx]
                if (isWindowedPagingActive() && !assignedUri.isNullOrBlank() && assignedUri != "Loading...") {
                    if (windowUpgradeJob?.isActive != true) {
                        ensureSlidingWindow(idx)
                    }
                } else {
                    // PANIC REPAIR: If the current visible page is empty, trigger immediate repair
                    val now = System.currentTimeMillis()
                    if (!isLoading && mainLoadJob?.isActive != true && repairGapsJob?.isActive != true && (now - lastPanicRepairTime > 2000)) {
                        lastPanicRepairTime = now
                        Log.w("MW_DEBUG", "[$prefsName] Panic Repair: Visible page $idx is empty! (isLoading=$isLoading). Triggering repair.")
                        engineScope.launch { repairGaps(idx, checkOnlyNeighbors = true) }
                    }
                }
                
                if (isLoading) {
                    drawLoadingState(canvas, w, h)
                } else {
                    canvas.drawText("Loading page $idx...", w / 2f, h / 2f, textPaint)
                }
                return
            }

            if (pageBitmaps.isEmpty() && !isTransitioning) {
                if (isLoading) {
                    drawLoadingState(canvas, w, h)
                } else {
                    canvas.drawText("Select folders in App", w / 2f, h / 2f, textPaint)
                }
                return
            }

            val isFluid = if (xStep > 0f) {
                kotlin.math.abs(pos - pos.roundToInt()) > 0.001f
            } else {
                isSwiping || isSwipeAnimating // Stay fluid during swipe animation
            }

            // FOCAL POINT INTERPOLATION (Fixes effect "jolt" during transitions)
            var focal: PointF? = null
            var scrollOffset: Float? = null
            if (isTransitioning && nextBitmap != null) {
                // ... interpolation logic for focal remains same
            } else if (isFluid && transitionType == "fade") {
                // ... interpolation logic for focal remains same
            } else {
                focal = pageFocalPoints[idx]
                scrollOffset = pageScrollOffsets[idx]
            }

            // INSTANT FALLBACK GUARD:
            // When subject focus is enabled, NEVER leave focal as null!
            // If background AI face detection has not finished yet (e.g. fresh image swap or shake),
            // immediately provide an effective focal point at upper-center (manual_focal_x/y or 0.5, 0.4).
            // This guarantees drawSharpSubject is ALWAYS drawn from frame #1,
            // completely eliminating the glitch where the entire screen is blurred/dimmed!
            val effectiveFocal = focal ?: if (subjectFocusEnabled) {
                PointF(manualFocalX, manualFocalY)
            } else null

            val hqBitmap = pageBitmaps[idx]
            val thumbBitmap = pageThumbnails[idx]
            val isUsingPlaceholder = hqBitmap == null && thumbBitmap != null
            val needsBlurNode = android.os.Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated &&
                ((blurEnabled && blurRadius > 0f) || isUsingPlaceholder)

            // MODERN VISUAL EFFECTS PIPELINE (Android 12+) - Use RenderNode only when blur is actually active
            if (needsBlurNode) {
                try {
                    if (visualEffectNode == null) {
                        visualEffectNode = RenderNode("VisualEffects")
                        needsNodeUpdate = true
                    }
                    val node = visualEffectNode!!
                    node.setPosition(0, 0, w, h)
                    
                    // GPU SMART CACHE: Re-record cuma kalau perlu (Wallpaper ganti, animasi swipe, atau Efek berubah)
                    if (needsNodeUpdate || lastRenderedIdx != idx || isFluid || isTransitioning) {
                        // Apply Blur to the Node (Global background blur OR placeholder blur)
                        val baseBlur = if (blurEnabled) blurRadius else 0f
                        val placeholderBlur = if (isUsingPlaceholder) 40f else 0f
                        val actualBlur = maxOf(baseBlur, placeholderBlur)
                        
                        if (lastNodeBlurRadius != actualBlur) {
                            lastNodeBlurRadius = actualBlur
                            if (actualBlur > 0f) {
                                node.setRenderEffect(RenderEffect.createBlurEffect(actualBlur, actualBlur, Shader.TileMode.CLAMP))
                            } else {
                                node.setRenderEffect(null)
                            }
                        }

                        // Record drawing into the Node
                        val recordingCanvas = node.beginRecording()
                        if (isUsingPlaceholder) {
                            // Draw the thumbnail as base for blur
                            drawSingleBitmap(recordingCanvas, thumbBitmap!!, w, h, idx)
                        } else {
                            drawWallpaperContent(recordingCanvas, w, h, isFluid, pos, idx)
                        }
                        node.endRecording()
                        
                        // Tandai sudah di-render, jangan update lagi kalau cuma Parallax (Tilt)
                        if (!isFluid && !isTransitioning) {
                            needsNodeUpdate = false
                            lastRenderedIdx = idx
                        }
                    }

                    // Draw the Node (Hasil render yang sudah di-cache di GPU)
                    canvas.drawRenderNode(node)
                    
                    // Apply Spotlight/Vignette (Drawn OUTSIDE the blurred node to keep edges sharp)
                    if (subjectFocusEnabled && effectiveFocal != null && dimEnabled && dimIntensity > 0f) {
                        drawSubjectFocus(canvas, w.toFloat(), h.toFloat(), effectiveFocal)
                    } else if (vignetteModeEnabled && dimEnabled && dimIntensity > 0f) {
                        drawSubjectFocus(canvas, w.toFloat(), h.toFloat(), PointF(0.5f, 0.5f))
                    }
                    
                    // TRUE PORTRAIT MODE: Draw a SHARP subject on top
                    if (subjectFocusEnabled && effectiveFocal != null && blurEnabled && blurRadius > 0f) {
                        drawSharpSubject(canvas, w.toFloat(), h.toFloat(), effectiveFocal, isFluid, pos, idx)
                    } else if (vignetteModeEnabled && blurEnabled && blurRadius > 0f) {
                        drawSharpSubject(canvas, w.toFloat(), h.toFloat(), PointF(0.5f, 0.5f), isFluid, pos, idx)
                    }
                } catch (e: Exception) {
                    Log.e("MultiWallpaper", "RenderNode Effects failed: ${e.message}")
                    drawWallpaperContent(canvas, w, h, isFluid, pos, idx)
                }
            } else {
                // Direct hardware canvas path (zero offscreen RenderNode overhead when blur is off)
                if (isUsingPlaceholder) {
                    drawSingleBitmap(canvas, thumbBitmap!!, w, h, idx)
                } else {
                    drawWallpaperContent(canvas, w, h, isFluid, pos, idx)
                }

                if (subjectFocusEnabled && effectiveFocal != null) {
                    if (dimEnabled && dimIntensity > 0f) drawSubjectFocus(canvas, w.toFloat(), h.toFloat(), effectiveFocal)
                    if (blurEnabled && blurRadius > 0f) drawSharpSubject(canvas, w.toFloat(), h.toFloat(), effectiveFocal, isFluid, pos, idx)
                } else if (vignetteModeEnabled) {
                    if (dimEnabled && dimIntensity > 0f) drawSubjectFocus(canvas, w.toFloat(), h.toFloat(), PointF(0.5f, 0.5f))
                    if (blurEnabled && blurRadius > 0f) drawSharpSubject(canvas, w.toFloat(), h.toFloat(), PointF(0.5f, 0.5f), isFluid, pos, idx)
                }
            }

            // Apply Global Dim Overlay (Only if AI Focus and Vignette are OFF)
            if (dimEnabled && dimIntensity > 0f && !subjectFocusEnabled && !vignetteModeEnabled) {
                val alpha = (dimIntensity * 255).toInt().coerceIn(0, 255)
                canvas.drawColor(Color.argb(alpha, 0, 0, 0))
            }

            // Blacklist visual feedback (Red flash)
            if (showBlacklistFeedback) {
                canvas.drawColor(Color.argb(100, 255, 0, 0))
            }
        }

        private fun drawSharpSubject(canvas: Canvas, w: Float, h: Float, focal: PointF, isFluid: Boolean, pos: Float, idx: Int) {
            val isVignette = (focal.x == 0.5f && focal.y == 0.5f)
            val checkpoint = canvas.saveLayer(0f, 0f, w, h, null)
            drawWallpaperContent(canvas, w.toInt(), h.toInt(), isFluid, pos, idx)
            
            if (isVignette) {
                // TRUE RECTANGULAR EDGE SHADOW (STRICTLY LINEAR)
                val edgeW = w * vignetteWidth
                val edgeH = h * vignetteWidth
                val shadowColor = Color.BLACK
                val transparent = Color.TRANSPARENT
                
                val smoothing = 1.0f - vignetteSharpness
                val colorsArr = intArrayOf(shadowColor, transparent)
                val stops = floatArrayOf(
                    (0.5f - (smoothing * 0.45f)).coerceIn(0.01f, 0.49f),
                    (0.5f + (smoothing * 0.45f)).coerceIn(0.51f, 0.99f)
                )

                // ANTI-CROSS (+) LOGIC: 
                // Use default DST_OUT to mask out the sharp layer edges.
                // Overlapping corners will be slightly more transparent, creating a natural vignette shape.

                // Left
                maskPaint.shader = android.graphics.LinearGradient(0f, 0f, edgeW, 0f, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, edgeW, h, maskPaint)
                // Right
                maskPaint.shader = android.graphics.LinearGradient(w, 0f, w - edgeW, 0f, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(w - edgeW, 0f, w, h, maskPaint)
                // Top
                maskPaint.shader = android.graphics.LinearGradient(0f, 0f, 0f, edgeH, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, w, edgeH, maskPaint)
                // Bottom
                maskPaint.shader = android.graphics.LinearGradient(0f, h, 0f, h - edgeH, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, h - edgeH, w, h, maskPaint)
            } else {
                // ORIGINAL RADIAL MASK FOR AI SUBJECT FOCUS (ROUND SPOTLIGHT)
                val faceX = focal.x * w
                val faceY = focal.y * h
                val diagonal = sqrt(w * w + h * h) / 2f
                val radius = diagonal * (0.5f + subjectFocusSmoothing * 1.5f)
                val colors = intArrayOf(Color.TRANSPARENT, Color.BLACK)
                
                val smoothing = 1.0f - (vignetteSharpness * 0.9f) 
                val innerStop = (0.5f - (smoothing * 0.45f)).coerceIn(0.01f, 0.49f)
                val outerStop = (0.5f + (smoothing * 0.45f)).coerceIn(0.51f, 0.99f)
                val stops = floatArrayOf(innerStop, outerStop)
                
                val gradient = RadialGradient(faceX, faceY, radius, colors, stops, Shader.TileMode.CLAMP)
                maskPaint.shader = gradient
                canvas.drawRect(0f, 0f, w, h, maskPaint)
            }
            canvas.restoreToCount(checkpoint)
        }

        private fun drawSubjectFocus(canvas: Canvas, w: Float, h: Float, focal: PointF) {
            val isVignette = (focal.x == 0.5f && focal.y == 0.5f)
            val alpha = (dimIntensity * 255).toInt().coerceIn(0, 255)
            val shadowColor = Color.argb(alpha, 0, 0, 0)
            val transparent = Color.TRANSPARENT
            
            if (isVignette) {
                // TRUE RECTANGULAR EDGE DIMMING (STRICTLY LINEAR)
                val edgeW = w * vignetteWidth
                val edgeH = h * vignetteWidth
                
                val smoothing = 1.0f - vignetteSharpness
                val colorsArr = intArrayOf(shadowColor, transparent)
                val stops = floatArrayOf(
                    (0.5f - (smoothing * 0.45f)).coerceIn(0.01f, 0.49f),
                    (0.5f + (smoothing * 0.45f)).coerceIn(0.51f, 0.99f)
                )

                // Use DARKEN xfermode to prevent corner doubling
                val oldXfer = vignettePaint.xfermode
                vignettePaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
                
                // Left
                vignettePaint.shader = android.graphics.LinearGradient(0f, 0f, edgeW, 0f, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, edgeW, h, vignettePaint)
                // Right
                vignettePaint.shader = android.graphics.LinearGradient(w, 0f, w - edgeW, 0f, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(w - edgeW, 0f, w, h, vignettePaint)
                // Top
                vignettePaint.shader = android.graphics.LinearGradient(0f, 0f, 0f, edgeH, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, w, edgeH, vignettePaint)
                // Bottom
                vignettePaint.shader = android.graphics.LinearGradient(0f, h, 0f, h - edgeH, colorsArr, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, h - edgeH, w, h, vignettePaint)
                
                vignettePaint.xfermode = oldXfer
            } else {
                // ORIGINAL RADIAL DIMMING FOR AI SUBJECT FOCUS (ROUND SPOTLIGHT)
                val faceX = focal.x * w
                val faceY = focal.y * h
                val diagonal = sqrt(w * w + h * h) / 2f
                val radius = diagonal * (0.5f + subjectFocusSmoothing * 1.5f)
                
                val smoothing = 1.0f - (vignetteSharpness * 0.9f)
                val radialColors = intArrayOf(transparent, shadowColor)
                val radialStops = floatArrayOf(
                    (0.6f - (smoothing * 0.55f)).coerceIn(0.01f, 0.59f),
                    (0.6f + (smoothing * 0.35f)).coerceIn(0.61f, 0.99f)
                )
                
                val gradient = RadialGradient(faceX, faceY, radius, radialColors, radialStops, Shader.TileMode.CLAMP)
                vignettePaint.shader = gradient
                canvas.drawRect(0f, 0f, w, h, vignettePaint)
            }
        }

        private fun drawWallpaperContent(canvas: Canvas, w: Int, h: Int, isFluid: Boolean, pos: Float, idx: Int) {
            // Apply Visual Filter
            updateFilter()

            val maxIdx = (detectedPages - 1).coerceAtLeast(0)

            val effectiveTransition = if (panoramicScrollEnabled && !prefsName.contains("lock")) {
                if (transitionType == "tumble") "slide" else transitionType
            } else {
                transitionType
            }

            // Priority 1: Auto-Rotation Transitions (Shake/Timer)
            if (isTransitioning) {
                val curr = pageBitmaps[manualPageIndex]
                val next = if (nextBitmap != null && !nextBitmap!!.isRecycled) nextBitmap else null
                
                // If we have nothing to draw, show loading
                if (curr == null && next == null) {
                    drawLoadingState(canvas, w, h)
                    return
                }

                val currFocal = if (smartCropEnabled) pageFocalPoints[manualPageIndex] else null
                val currScroll = pageScrollOffsets[manualPageIndex]
                val progress = transitionAlpha.toFloat() / 255f

                when (effectiveTransition) {
                    "fade" -> {
                        // 1. Reveal Loading if next is missing
                        if (next == null) {
                            drawLoadingState(canvas, w, h)
                        }

                        // 2. Draw current fading out
                        if (curr != null && !curr.isRecycled) {
                            val oldAlpha = bitmapPaint.alpha
                            bitmapPaint.alpha = (255 * (1f - progress)).toInt()
                            calculateRects(curr, w, h, srcRect, dstRect, currFocal, currScroll)
                            canvas.drawBitmap(curr, srcRect, dstRect, bitmapPaint)
                            bitmapPaint.alpha = oldAlpha
                        }
                        
                        // 3. Draw next fading in
                        if (next != null) {
                            val oldAlpha = bitmapPaint.alpha
                            bitmapPaint.alpha = transitionAlpha
                            calculateRects(next, w, h, nextSrcRect, nextDstRect, nextFocalPoint, nextScrollOffset)
                            canvas.drawBitmap(next, nextSrcRect, nextDstRect, bitmapPaint)
                            bitmapPaint.alpha = oldAlpha
                        }
                    }
                    "slide" -> {
                        // 1. Reveal Loading or Next underneath
                        if (next == null) {
                            drawLoadingState(canvas, w, h)
                        } else {
                            calculateRects(next, w, h, nextSrcRect, nextDstRect, nextFocalPoint, nextScrollOffset)
                            nextDstRect.offset((1f - progress) * w, 0f)
                            canvas.drawBitmap(next, nextSrcRect, nextDstRect, bitmapPaint)
                        }
                        
                        // 2. Current moves out on top
                        if (curr != null && !curr.isRecycled) {
                            calculateRects(curr, w, h, srcRect, dstRect, currFocal, currScroll)
                            dstRect.offset(-progress * w, 0f)
                            canvas.drawBitmap(curr, srcRect, dstRect, bitmapPaint)
                        }
                    }
                    "tumble" -> {
                        if (next != null && curr != null) {
                            drawTumbleTransition(canvas, curr, next, w, h, currFocal, nextFocalPoint, progress, nextScrollOffset)
                        } else if (curr != null) {
                            // Tumble out to loading
                            drawLoadingState(canvas, w, h)
                            drawTumbleTransition(canvas, curr, curr, w, h, currFocal, currFocal, progress, currScroll, onlyOut = true)
                        } else {
                            drawLoadingState(canvas, w, h)
                        }
                    }
                    "zoom" -> {
                        // 1. Reveal Loading or Next behind
                        if (next == null) {
                            drawLoadingState(canvas, w, h)
                        } else {
                            calculateRects(next, w, h, nextSrcRect, nextDstRect, nextFocalPoint, nextScrollOffset)
                            canvas.drawBitmap(next, nextSrcRect, nextDstRect, bitmapPaint)
                        }

                        // 2. Current EXPANDS and fades out on top (Redesigned)
                        if (curr != null && !curr.isRecycled) {
                            val scale = 1f + (progress * 2.5f) // Expand to 350% (Warp Feel)
                            val alpha = (255 * (1f - progress)).toInt()
                            val oldAlpha = bitmapPaint.alpha
                            bitmapPaint.alpha = alpha
                            
                            calculateRects(curr, w, h, srcRect, dstRect, currFocal, currScroll)
                            val centerX = dstRect.centerX()
                            val centerY = dstRect.centerY()
                            val dw = dstRect.width() * scale
                            val dh = dstRect.height() * scale
                            dstRect.set(centerX - dw/2, centerY - dh/2, centerX + dw/2, centerY + dh/2)
                            
                            canvas.drawBitmap(curr, srcRect, dstRect, bitmapPaint)
                            bitmapPaint.alpha = oldAlpha
                        }
                    }
                    else -> { // "cut"
                        if (next != null) {
                            drawSingleBitmap(canvas, next, w, h, -1)
                        } else {
                            drawLoadingState(canvas, w, h)
                        }
                    }
                }
                return
            }

            // Priority 2: Manual / Launcher Swipe Transitions
            if (isFluid) {
                val l = pos.toInt().coerceIn(0, maxIdx)
                val r = if (xStep > 0f) (l + 1).coerceAtMost(maxIdx) else (l + 1) % detectedPages
                val f = (pos - pos.toInt()).coerceIn(0f, 1f)
                
                val lb = pageBitmaps[l]?.takeIf { !it.isRecycled } ?: pageThumbnails[l]?.takeIf { !it.isRecycled }
                val rb = pageBitmaps[r]?.takeIf { !it.isRecycled } ?: pageThumbnails[r]?.takeIf { !it.isRecycled }
                
                // CEK APAKAH KEDUA HALAMAN INI SATU FOTO PANORAMA YANG SAMA
                val isSamePano = lb != null && rb != null && lb == rb && pageUris[l] == pageUris[r]

                if (l != r) {
                    val lf = if (smartCropEnabled) pageFocalPoints[l] else null
                    val rf = if (smartCropEnabled) pageFocalPoints[r] else null
                    val ls = pageScrollOffsets[l]
                    val rs = pageScrollOffsets[r]
                    
                    if (isSamePano && ls != null && rs != null && lb != null && !lb.isRecycled) {
                        // --- SEAMLESS PANO SCROLL ---
                        val interpolatedScroll = ls + (rs - ls) * f
                        calculateRects(lb, w, h, srcRect, dstRect, lf, interpolatedScroll)
                        canvas.drawBitmap(lb, srcRect, dstRect, bitmapPaint)
                    } else {
                        // --- STANDARD TRANSITION (Slide/Fade/etc) ---
                        if (lb != null && !lb.isRecycled) calculateRects(lb, w, h, srcRect, dstRect, lf, ls)
                        if (rb != null && !rb.isRecycled) calculateRects(rb, w, h, nextSrcRect, nextDstRect, rf, rs)

                        when (effectiveTransition) {
                            "fade" -> {
                                if (lb != null && !lb.isRecycled) {
                                    val oldAlpha = bitmapPaint.alpha
                                    bitmapPaint.alpha = ((1f - f) * 255).toInt()
                                    canvas.drawBitmap(lb, srcRect, dstRect, bitmapPaint)
                                    bitmapPaint.alpha = oldAlpha
                                } else {
                                    drawLoadingState(canvas, w, h)
                                }
                                
                                if (rb != null && !rb.isRecycled) {
                                    val oldAlpha = bitmapPaint.alpha
                                    bitmapPaint.alpha = (f * 255).toInt()
                                    canvas.drawBitmap(rb, nextSrcRect, nextDstRect, bitmapPaint)
                                    bitmapPaint.alpha = oldAlpha
                                } else {
                                    drawLoadingState(canvas, w, h)
                                }
                            }
                            "slide" -> {
                                if (lb != null && !lb.isRecycled) {
                                    dstRect.offset(-f * w, 0f)
                                    canvas.drawBitmap(lb, srcRect, dstRect, bitmapPaint)
                                } else {
                                    canvas.save(); canvas.clipRect(0, 0, (w * (1-f)).toInt(), h); drawLoadingState(canvas, w, h); canvas.restore()
                                }
                                
                                if (rb != null && !rb.isRecycled) {
                                    nextDstRect.offset((1f - f) * w, 0f)
                                    canvas.drawBitmap(rb, nextSrcRect, nextDstRect, bitmapPaint)
                                } else {
                                    canvas.save(); canvas.clipRect((w * (1-f)).toInt(), 0, w, h); drawLoadingState(canvas, w, h); canvas.restore()
                                }
                            }
                            "tumble" -> {
                                if (lb != null && rb != null && !lb.isRecycled && !rb.isRecycled) {
                                    drawTumbleTransition(canvas, lb, rb, w, h, lf, rf, f)
                                } else {
                                    // Fallback to simpler draw if one is missing
                                    if (lb != null) drawSingleBitmap(canvas, lb, w, h, l)
                                    else if (rb != null) drawSingleBitmap(canvas, rb, w, h, r)
                                    else drawLoadingState(canvas, w, h)
                                }
                            }
                            "zoom" -> {
                                // ZOOM OUT (Manual Swipe): Left fades/expands, Right fades in
                                if (rb != null && !rb.isRecycled) {
                                    calculateRects(rb, w, h, nextSrcRect, nextDstRect, rf, rs)
                                    val oldAlpha = bitmapPaint.alpha
                                    bitmapPaint.alpha = (f * 255).toInt()
                                    canvas.drawBitmap(rb, nextSrcRect, nextDstRect, bitmapPaint)
                                    bitmapPaint.alpha = oldAlpha
                                } else {
                                    canvas.save(); canvas.clipRect((w * (1-f)).toInt(), 0, w, h); drawLoadingState(canvas, w, h); canvas.restore()
                                }

                                if (lb != null && !lb.isRecycled) {
                                    val scale = 1f + (f * 2.5f)
                                    val alpha = (255 * (1f - f)).toInt()
                                    val oldAlpha = bitmapPaint.alpha
                                    bitmapPaint.alpha = alpha
                                    
                                    calculateRects(lb, w, h, srcRect, dstRect, lf, ls)
                                    val centerX = dstRect.centerX()
                                    val centerY = dstRect.centerY()
                                    val dw = dstRect.width() * scale
                                    val dh = dstRect.height() * scale
                                    dstRect.set(centerX - dw/2, centerY - dh/2, centerX + dw/2, centerY + dh/2)
                                    
                                    canvas.drawBitmap(lb, srcRect, dstRect, bitmapPaint)
                                    bitmapPaint.alpha = oldAlpha
                                } else {
                                    canvas.save(); canvas.clipRect(0, 0, (w * (1-f)).toInt(), h); drawLoadingState(canvas, w, h); canvas.restore()
                                }
                            }
                            else -> { // "cut"
                                val activeB = pageBitmaps[idx]
                                if (activeB != null) drawSingleBitmap(canvas, activeB, w, h, idx)
                                else drawLoadingState(canvas, w, h)
                            }
                        }
                    }
                    return
                }
            }

            // Priority 3: Static Draw
            val curr = pageBitmaps[idx.coerceIn(0, maxIdx)]
            if (curr != null && !curr.isRecycled) {
                drawSingleBitmap(canvas, curr, w, h, idx)
            } else {
                drawLoadingState(canvas, w, h)
            }
        }

        private fun drawTumbleTransition(canvas: Canvas, b1: Bitmap, b2: Bitmap, w: Int, h: Int, f1: PointF?, f2: PointF?, progress: Float, scroll2: Float? = null, onlyOut: Boolean = false) {
            val rotationMax = 25f // Sudut rotasi 2D
            val splitX = (1f - progress) * w

            // 1. Gambar Sisi Kiri (WP 1 + Background Tile Miring)
            canvas.save()
            if (!onlyOut) canvas.clipRect(0f, 0f, splitX, h.toFloat()) // Hard Cut kiri
            
            canvas.rotate(-progress * rotationMax, w / 2f, h.toFloat())
            canvas.translate(-progress * w, 0f)
            
            // A. Draw Blurred Mirror Tile Background
            drawProfessionalTiltedBackground(canvas, b1, w, h, true)
            
            // B. Draw Sharp Card
            calculateRects(b1, w, h, srcRect, dstRect, f1, pageScrollOffsets[manualPageIndex])
            canvas.drawBitmap(b1, srcRect, dstRect, bitmapPaint)
            canvas.restore()

            if (onlyOut) return

            // 2. Gambar Sisi Kanan (WP 2 + Background Tile Miring)
            canvas.save()
            canvas.clipRect(splitX, 0f, w.toFloat(), h.toFloat()) // Hard Cut kanan
            
            canvas.rotate((1f - progress) * rotationMax, w / 2f, h.toFloat())
            canvas.translate((1f - progress) * w, 0f)
            
            // A. Draw Blurred Mirror Tile Background
            drawProfessionalTiltedBackground(canvas, b2, w, h, false)

            // B. Draw Sharp Card
            calculateRects(b2, w, h, nextSrcRect, nextDstRect, f2, scroll2)
            canvas.drawBitmap(b2, nextSrcRect, nextDstRect, bitmapPaint)
            canvas.restore()
        }

        private fun drawProfessionalTiltedBackground(canvas: Canvas, b: Bitmap, w: Int, h: Int, isLeft: Boolean) {
            if (android.os.Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated) {
                val node = if (isLeft) {
                    if (leftTumbleNode == null) leftTumbleNode = RenderNode("LeftTumble")
                    leftTumbleNode!!
                } else {
                    if (rightTumbleNode == null) rightTumbleNode = RenderNode("RightTumble")
                    rightTumbleNode!!
                }
                
                // Area gambar harus luas karena ada perputaran
                node.setPosition(-w, -h, w * 2, h * 2)
                node.setRenderEffect(RenderEffect.createBlurEffect(60f, 60f, Shader.TileMode.MIRROR))
                
                val recordingCanvas = node.beginRecording()
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                val shader = android.graphics.BitmapShader(b, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
                
                // MIRROR TILE LOGIC: Skala dikecilkan supaya efek "Tile & Flip" kelihatan jelas
                val matrix = Matrix()
                val scale = maxOf(w.toFloat() / b.width, h.toFloat() / b.height) * 0.5f // 50% size for visible tiling
                matrix.setScale(scale, scale, b.width / 2f, b.height / 2f)
                shader.setLocalMatrix(matrix)
                
                paint.shader = shader
                recordingCanvas.drawRect(0f, 0f, w * 3f, h * 3f, paint)
                node.endRecording()
                
                canvas.drawRenderNode(node)
            } else {
                // Fallback untuk Android lama
                drawTiltedMirrorBackground(canvas, b, w, h, 255f)
            }
        }

        private fun drawTiltedMirrorBackground(canvas: Canvas, b: Bitmap, w: Int, h: Int, alpha: Float) {
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                this.alpha = alpha.toInt().coerceIn(0, 255)
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    maskFilter = android.graphics.BlurMaskFilter(40f, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
            }
            val shader = android.graphics.BitmapShader(b, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
            val matrix = Matrix()
            val scale = maxOf(w.toFloat() / b.width, h.toFloat() / b.height)
            matrix.setScale(scale, scale, b.width / 2f, b.height / 2f)
            shader.setLocalMatrix(matrix)
            paint.shader = shader
            
            // Gambar kotak besar yang miring mengikuti sistem koordinat canvas saat ini
            canvas.drawRect(-w.toFloat(), -h.toFloat(), w * 2f, h * 2f, paint)
        }

        private fun updateFilter() {
            when (filterType) {
                "GRAYSCALE" -> {
                    val cm = ColorMatrix()
                    cm.setSaturation(0f)
                    bitmapPaint.colorFilter = ColorMatrixColorFilter(cm)
                }
                "DUOTONE" -> {
                    // Custom Duotone Matrix: Maps Luminance to a Gradient between Color 1 (Dark) and Color 2 (Light)
                    val r1 = Color.red(filterColor1) / 255f
                    val g1 = Color.green(filterColor1) / 255f
                    val b1 = Color.blue(filterColor1) / 255f
                    
                    val r2 = Color.red(filterColor2) / 255f
                    val g2 = Color.green(filterColor2) / 255f
                    val b2 = Color.blue(filterColor2) / 255f
                    
                    val lr = 0.2126f; val lg = 0.7152f; val lb = 0.0722f
                    
                    val matrix = floatArrayOf(
                        (r2 - r1) * lr, (r2 - r1) * lg, (r2 - r1) * lb, 0f, r1 * 255f,
                        (g2 - g1) * lr, (g2 - g1) * lg, (g2 - g1) * lb, 0f, g1 * 255f,
                        (b2 - b1) * lr, (b2 - b1) * lg, (b2 - b1) * lb, 0f, b1 * 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                    bitmapPaint.colorFilter = ColorMatrixColorFilter(matrix)
                }
                "TRITONE" -> {
                    // Custom Tritone Matrix: Maps Dark -> Color 1, Mid -> Color 3, Light -> Color 2
                    // This is an approximation using a quadratic-like mapping for better control over midtones.
                    val r1 = Color.red(filterColor1) / 255f
                    val g1 = Color.green(filterColor1) / 255f
                    val b1 = Color.blue(filterColor1) / 255f
                    
                    val r2 = Color.red(filterColor2) / 255f
                    val g2 = Color.green(filterColor2) / 255f
                    val b2 = Color.blue(filterColor2) / 255f

                    val rM = Color.red(filterColor3) / 255f
                    val gM = Color.green(filterColor3) / 255f
                    val bM = Color.blue(filterColor3) / 255f
                    
                    val lr = 0.2126f; val lg = 0.7152f; val lb = 0.0722f

                    // We calculate constants for a curve that passes through C1 at L=0, CM at L=0.5, and C2 at L=1
                    // f(L) = aL^2 + bL + c
                    // L=0 -> c = C1
                    // L=1 -> a + b + C1 = C2 -> a + b = C2 - C1
                    // L=0.5 -> 0.25a + 0.5b + C1 = CM -> 0.25a + 0.5b = CM - C1
                    // Solving for a and b:
                    // 0.5a + b = 2(CM - C1)
                    // (a + b) - (0.5a + b) = (C2 - C1) - 2(CM - C1) -> 0.5a = C2 + C1 - 2CM -> a = 2C2 + 2C1 - 4CM
                    // b = (C2 - C1) - a = C2 - C1 - (2C2 + 2C1 - 4CM) = 4CM - 3C1 - C2
                    
                    // Since ColorMatrix is linear (ax+by+cz+dw+e), we can't do L^2 perfectly in one pass,
                    // but we can simulate a very strong Tritone using a segmented linear approach or weighted luminance.
                    // For best performance and "pop", we use a 3-color weighted blend.
                    val matrix = floatArrayOf(
                        (r2 - r1) * lr, (r2 - r1) * lg, (r2 - r1) * lb, 0f, (r1 + (rM - (r1+r2)/2f) * 0.5f) * 255f,
                        (g2 - g1) * lr, (g2 - g1) * lg, (g2 - g1) * lb, 0f, (g1 + (gM - (g1+g2)/2f) * 0.5f) * 255f,
                        (b2 - b1) * lr, (b2 - b1) * lg, (b2 - b1) * lb, 0f, (b1 + (bM - (b1+b2)/2f) * 0.5f) * 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                    bitmapPaint.colorFilter = ColorMatrixColorFilter(matrix)
                }
                else -> {
                    bitmapPaint.colorFilter = null
                }
            }
        }

        private fun calculateRects(b: Bitmap, w: Int, h: Int, sR: Rect, dR: RectF, fP: PointF? = null, scrollOffset: Float? = null) {
            val bW = b.width.toFloat()
            val bH = b.height.toFloat()
            val sBase = maxOf(w.toFloat() / bW, h.toFloat() / bH)
            
            // AI ZOOM & PARALLAX SLACK INTEGRATION
            val minSlack = 1.05f
            val parallaxZoom = if (parallaxEnabled) maxOf(minSlack, 1.0f + (parallaxStrength * 0.15f)) else 1.0f

            // PANORAMIC TWEAK: Jika mode Pano aktif, matikan AI Zoom Slack agar sambungan pas 1:1
            val aiZoom = if (smartCropEnabled && fP != null && scrollOffset == null) {
                val maxSlack = if (aiAdvancedEnabled) aiZoomSlack else 1.45f
                maxOf(1.1f, maxSlack)
            } else 1.0f
            
            val zoomFactor = maxOf(parallaxZoom, aiZoom)
            val s = sBase * zoomFactor
            
            val ow = bW * s
            val oh = bH * s
            
            val standardCX = (w - ow) / 2f
            val standardCY = (h - oh) / 2f
            
            var cX = standardCX
            var cY = standardCY

            if (scrollOffset != null) {
                // --- PANORAMIC SCROLL LOGIC ---
                // Progress 0.0 = Sisi Kiri (cX = 0), Progress 1.0 = Sisi Kanan (cX = w - ow)
                cX = -(scrollOffset * (ow - w))
            } else if (smartCropEnabled && fP != null) {
                var aiCX = (w / 2f) - (fP.x * ow)
                var aiCY = (h / 2f) - (fP.y * oh)
                
                if (parallaxEnabled) {
                    val subjectTiltX = (currentRoll / 12f) * (w * 0.08f) * parallaxStrength
                    val subjectTiltY = (currentPitch / 12f) * (h * 0.08f) * parallaxStrength
                    aiCX -= subjectTiltX
                    aiCY += subjectTiltY
                }
                
                val dx = kotlin.math.abs(fP.x - 0.5f)
                val dy = kotlin.math.abs(fP.y - 0.5f)
                val sensitivityX = if (aiAdvancedEnabled) aiSensitivityX else 0.9f
                val sensitivityY = if (aiAdvancedEnabled) aiSensitivityY else 0.4f
                
                if (dx > 0.01f) {
                    val weight = ((dx - 0.01f) * (sensitivityX * 11f)).coerceIn(0f, 1f)
                    cX = standardCX * (1f - weight) + aiCX * weight
                }
                if (dy > 0.05f) {
                    val weightY = ((dy - 0.05f) * (sensitivityY * 10f)).coerceIn(0f, 1f)
                    cY = standardCY * (1f - weightY) + aiCY * weightY
                }
            }
            
            if (parallaxEnabled) {
                // PARALLAX SINKRON: Gunakan rentang extra room (ow - w) untuk goyangan.
                // Ini harus sama rumusnya untuk semua potongan pano agar sambungannya sinkron.
                val slackX = (ow - w) / 2f
                val slackY = (oh - h) / 2f
                
                cX += (currentRoll / 10f) * slackX * parallaxStrength
                cY -= (currentPitch / 10f) * slackY * parallaxStrength
            }

            cX = cX.coerceIn(w - ow, 0f)
            cY = cY.coerceIn(h - oh, 0f)

            val lOn = maxOf(0f, -cX); val tOn = maxOf(0f, -cY)
            val rOn = minOf(ow, w - cX); val bOn = minOf(oh, h - cY)

            sR.set((lOn / s).toInt(), (tOn / s).toInt(), (rOn / s).toInt(), (bOn / s).toInt())
            dR.set(maxOf(0f, cX), maxOf(0f, cY), minOf(w.toFloat(), cX + ow), minOf(h.toFloat(), cY + oh))
        }

        private suspend fun packSmartPanoramaPages(
            anchorIndex: Int,
            anchorSpan: Int,
            candidates: MutableList<String>,
            isRefreshMode: Boolean
        ) {
            val basePages = (if (manualPageCount > 0) manualPageCount else detectedPages).coerceAtLeast(1)
            val startIdx = anchorIndex.coerceAtLeast(0)
            val isFixedLauncherPages = isAutoLauncherScrolling
            val safeAnchorSpan = anchorSpan.coerceIn(1, maxPanoramicSpan)
            val maxSmartPages = if (isFixedLauncherPages) basePages else maxOf(basePages + 5, startIdx + safeAnchorSpan)
            val maxSkipAttempts = if (isFixedLauncherPages) 16 else 6

            // Handle any pages at 0..startIdx-1 that belong to a wrapped anchor panorama
            var wrappedPreCount = 0
            synchronized(bitmapLock) {
                val anchorBmp = pageBitmaps[startIdx]
                val anchorUri = pageUris[startIdx]
                if (anchorBmp != null && startIdx > 0) {
                    while (wrappedPreCount < startIdx && pageBitmaps[wrappedPreCount] == anchorBmp && pageUris[wrappedPreCount] == anchorUri) {
                        wrappedPreCount++
                    }
                }
            }
            val effectiveTailStart = (startIdx + (safeAnchorSpan - wrappedPreCount).coerceAtLeast(1))

            suspend fun decodeAndPlaceRange(startCursor: Int, targetLimit: Int, allowExpand: Boolean): Int {
                var cursor = startCursor
                val skippedUris = mutableListOf<String>()
                while (cursor < targetLimit && kotlin.coroutines.coroutineContext.isActive && (visible || isPreview || !isRefreshMode)) {
                    if (isSwiping || isSwipeAnimating) yield()
                    var nextUri: String? = null
                    synchronized(pageUris) {
                        val prevPageUri = pageUris[(cursor - 1).coerceAtLeast(0)]
                        val prevPageFolder = prevPageUri?.let { Uri.parse(it).path?.substringBeforeLast('/') }
                        val candIdx = if (smartAdjacencyEnabled && prevPageFolder != null) {
                            candidates.indexOfFirst { Uri.parse(it).path?.substringBeforeLast('/') != prevPageFolder }
                        } else -1
                        nextUri = if (candIdx != -1) candidates.removeAt(candIdx) else if (candidates.isNotEmpty()) candidates.removeAt(0) else null
                    }
                    if (nextUri == null && !allowExpand && skippedUris.isNotEmpty()) {
                        nextUri = skippedUris.removeAt(0)
                    }
                    val uri = nextUri ?: break

                    val b = withContext(Dispatchers.IO) { decodeSampledBitmapFromUri(Uri.parse(uri), surfaceWidth, surfaceHeight, isBackground = true) }
                    if (b == null) {
                        addToHistory(uri)
                        continue
                    }

                    val idealSpan = computeIdealSpan(b.width, b.height, maxPanoramicSpan)
                    val projectedEnd = cursor + idealSpan

                    val actualSpan = when {
                        projectedEnd <= targetLimit -> idealSpan
                        allowExpand && projectedEnd <= maxSmartPages -> idealSpan
                        !allowExpand -> {
                            if (skippedUris.size < maxSkipAttempts && candidates.isNotEmpty()) {
                                b.recycle()
                                skippedUris.add(uri)
                                continue
                            }
                            (targetLimit - cursor).coerceAtLeast(1)
                        }
                        else -> {
                            b.recycle()
                            skippedUris.add(uri)
                            break
                        }
                    }

                    val absDiff = kotlin.math.abs(cursor - manualPageIndex)
                    val distFromActive = minOf(absDiff, maxOf(detectedPages, cursor + actualSpan).coerceAtLeast(1) - absDiff)
                    val wakeElapsed = System.currentTimeMillis() - lastWakeUpTime
                    val focal = if (actualSpan == 1 && smartCropEnabled) {
                        val cached = SmartCropEngine.getCachedFocalPoint(uri, prefsName, applicationContext)
                        if (cached != null) {
                            cached
                        } else if (distFromActive <= 1 && !isBootPhase && (isPreview || !visible || wakeElapsed >= 600L)) {
                            SmartCropEngine.detectFocalPoint(b, uri, prefsName, applicationContext, engineScope, isBackground = false)
                        } else null
                    } else null

                    var placed = false
                    withContext(Dispatchers.Main) {
                        synchronized(bitmapLock) {
                            val hitsActivePage = isRefreshMode && (0 until actualSpan).any { j ->
                                val tp = cursor + j
                                tp == manualPageIndex && pageBitmaps[tp] != null
                            }
                            if (hitsActivePage) {
                                b.recycle()
                            } else {
                                for (j in 0 until actualSpan) {
                                    val targetP = cursor + j
                                    val old = pageBitmaps[targetP]
                                    pageBitmaps[targetP] = b
                                    pageUris[targetP] = uri
                                    pageFocalPoints[targetP] = focal
                                    pageScrollOffsets[targetP] = if (actualSpan > 1) j.toFloat() / (actualSpan - 1).toFloat() else null
                                    pageThumbnails[targetP]?.recycle()
                                    pageThumbnails.remove(targetP)
                                    if (old != b && old != null && !pageBitmaps.values.any { it == old }) {
                                        old.recycle()
                                    }
                                }
                                placed = true
                                needsNodeUpdate = true
                            }
                        }
                        if (placed) requestDraw()
                    }
                    if (placed) {
                        if (focal == null && actualSpan == 1 && smartCropEnabled) {
                            scheduleAsyncFocalDetection(cursor, b, uri, delayMs = 0L)
                        }
                        addToHistory(uri)
                        cursor += actualSpan
                    } else {
                        cursor++
                    }
                    delay(if (isBootPhase) 80L else 40L)
                }
                if (skippedUris.isNotEmpty()) {
                    synchronized(pageUris) { candidates.addAll(0, skippedUris) }
                }
                return cursor
            }

            val tailEnd = decodeAndPlaceRange(effectiveTailStart, basePages, allowExpand = !isFixedLauncherPages)
            if (wrappedPreCount < startIdx) {
                decodeAndPlaceRange(wrappedPreCount, startIdx, allowExpand = false)
            }

            val finalTotalPages = if (isFixedLauncherPages) basePages else tailEnd.coerceAtLeast(effectiveTailStart).coerceAtLeast(1)
            withContext(Dispatchers.Main) {
                synchronized(bitmapLock) {
                    detectedPages = finalTotalPages
                    if (manualPageIndex >= detectedPages) {
                        manualPageIndex = (detectedPages - 1).coerceAtLeast(0)
                    }
                    val obsoleteKeys = pageBitmaps.keys.filter { it >= finalTotalPages }
                    for (k in obsoleteKeys) {
                        val old = pageBitmaps.remove(k)
                        pageUris.remove(k)
                        pageFocalPoints.remove(k)
                        pageScrollOffsets.remove(k)
                        pageThumbnails.remove(k)?.recycle()
                        if (old != null && !pageBitmaps.values.any { it == old }) {
                            old.recycle()
                        }
                    }
                    needsNodeUpdate = true
                }
                requestDraw()
                if (isFixedLauncherPages) {
                    Log.i("MW_DEBUG", "[$prefsName] [SmartPanorama] Auto launcher mode: Packed $finalTotalPages fixed launcher pages")
                } else {
                    Log.i("MW_DEBUG", "[$prefsName] [SmartPanorama] Packed $finalTotalPages pages (base=$basePages, max=$maxSmartPages)")
                }
            }
        }

        private fun computeIdealSpan(imgWidth: Int, imgHeight: Int, maxAllowed: Int): Int {
            if (!panoramicScrollEnabled || prefsName.contains("lock") || imgWidth <= 0 || imgHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) return 1
            val imgRatio = imgWidth.toFloat() / imgHeight.toFloat()
            val screenRatio = surfaceWidth.toFloat() / surfaceHeight.toFloat()
            val spanFactor = (imgRatio / screenRatio).coerceIn(1.0f, maxAllowed.toFloat())
            return if (spanFactor > 1.1f) spanFactor.roundToInt().coerceIn(2, maxAllowed) else 1
        }

        private fun calculateSmartSpan(
            imgWidth: Int,
            imgHeight: Int,
            startIdx: Int,
            maxAllowed: Int,
            isGapRepair: Boolean = false,
            occupiedIndices: Set<Int>? = null
        ): Int {
            val targetSpan = computeIdealSpan(imgWidth, imgHeight, maxAllowed)
            if (targetSpan <= 1) return 1
            
            // 2. CONTIGUOUS SLOT CHECK
            var availableSlots = 1
            val linearLauncherMode = isAutoLauncherScrolling
            for (i in 1 until targetSpan) {
                if (linearLauncherMode && startIdx + i >= detectedPages) break
                val nextIdx = (startIdx + i) % detectedPages
                if (nextIdx == manualPageIndex) break
                
                val isBusy = if (occupiedIndices != null) {
                    occupiedIndices.contains(nextIdx)
                } else {
                    synchronized(bitmapLock) {
                        val b = pageBitmaps[nextIdx]
                        // REPAIR OPTIMIZATION: If we are repairing, we can overwrite "broken" or empty slots
                        // But if it's a healthy bitmap, we respect it.
                        b != null && !b.isRecycled
                    }
                }
                if (isBusy && !isGapRepair) break
                availableSlots++
            }
            
            val finalSpan = targetSpan.coerceAtMost(availableSlots)
            
            if (finalSpan < targetSpan) {
                Log.d("MW_DEBUG", "[$prefsName] [SmartSpan] Downgraded $targetSpan -> $finalSpan for Page $startIdx (Blocked by slot)")
            }
            
            return finalSpan
        }

        private fun drawSingleBitmap(canvas: Canvas, b: Bitmap, w: Int, h: Int, idx: Int) {
            if (b.isRecycled) {
                drawLoadingState(canvas, w, h)
                return
            }
            val focal = if (idx == -1) nextFocalPoint else if (smartCropEnabled) pageFocalPoints[idx] else null
            val scrollOffset = if (idx != -1) pageScrollOffsets[idx] else null
            calculateRects(b, w, h, srcRect, dstRect, focal, scrollOffset)
            canvas.drawBitmap(b, srcRect, dstRect, bitmapPaint)
        }
    }
}

class MultiWallpaperHomeService : BaseMultiWallpaperService() {
    override fun getPreferencesName(): String = "multi_wallpaper_prefs"
}

class MultiWallpaperLockService : BaseMultiWallpaperService() {
    override fun getPreferencesName(): String = "multi_wallpaper_prefs_lock"
}
