package gustian.multiwallpaper

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import gustian.multiwallpaper.data.AppDatabase
import gustian.multiwallpaper.data.BlacklistedImageEntity
import gustian.multiwallpaper.data.FavoriteImageEntity
import gustian.multiwallpaper.data.FolderEntity
import gustian.multiwallpaper.data.ScannedImageEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Home-screen widget providing 1-tap cycling through saved presets independently for Home & Lock.
 * Keeps goAsync() strictly limited to the fast metadata swap (<100ms) to avoid Broadcast ANRs,
 * reads only non-null focal points from Room, and serializes 20k background scans in 2000-row batches.
 */
class PresetSwapWidget : AppWidgetProvider() {

    private data class PreparedPresetSwap(
        val targetName: String,
        val presetName: String,
        val folderEntities: List<FolderEntity>,
        val existingFocalMap: Map<String, Pair<Float, Float>>
    )

    companion object {
        const val ACTION_SWAP_HOME_PRESET = "gustian.multiwallpaper.ACTION_SWAP_HOME_PRESET"
        const val ACTION_SWAP_LOCK_PRESET = "gustian.multiwallpaper.ACTION_SWAP_LOCK_PRESET"

        @OptIn(ExperimentalCoroutinesApi::class)
        private val scanDispatcher = Dispatchers.IO.limitedParallelism(1)
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val jobLock = Any()
        private val activeJobs = ConcurrentHashMap<String, Job>()
        private val loadingTargets = ConcurrentHashMap.newKeySet<String>()
        private val loadingLabels = ConcurrentHashMap<String, String>()
        private val dbWriteMutex = Mutex()
        private val scanSerializerMutex = Mutex()
        private val moshi by lazy {
            Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
        }

        fun updateAllWidgets(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(ComponentName(appContext, PresetSwapWidget::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                updateAppWidget(appContext, manager, id)
            }
        }

        fun updateAppWidget(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int) {
            val homePrefs = context.getSharedPreferences("multi_wallpaper_prefs", Context.MODE_PRIVATE)
            val lockPrefs = context.getSharedPreferences("multi_wallpaper_prefs_lock", Context.MODE_PRIVATE)

            val homeLoading = loadingTargets.contains("HOME")
            val lockLoading = loadingTargets.contains("LOCK")

            val homePresetName = if (homeLoading) {
                loadingLabels["HOME"] ?: "Switching..."
            } else {
                homePrefs.getString("active_preset_name", null)?.takeIf { it.isNotBlank() } ?: "Default"
            }
            val lockPresetName = if (lockLoading) {
                loadingLabels["LOCK"] ?: "Switching..."
            } else {
                lockPrefs.getString("active_preset_name", null)?.takeIf { it.isNotBlank() } ?: "Default"
            }

            val views = RemoteViews(context.packageName, R.layout.preset_swap_widget)
            views.setTextViewText(R.id.tv_home_preset, homePresetName)
            views.setTextViewText(R.id.tv_lock_preset, lockPresetName)

            views.setViewVisibility(R.id.iv_home_icon, if (homeLoading) View.GONE else View.VISIBLE)
            views.setViewVisibility(R.id.pb_home_loading, if (homeLoading) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.iv_lock_icon, if (lockLoading) View.GONE else View.VISIBLE)
            views.setViewVisibility(R.id.pb_lock_loading, if (lockLoading) View.VISIBLE else View.GONE)

            val homeIntent = Intent(context, PresetSwapWidget::class.java).apply {
                action = ACTION_SWAP_HOME_PRESET
            }
            val homePending = PendingIntent.getBroadcast(
                context,
                10,
                homeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_preset_home_btn, homePending)

            val lockIntent = Intent(context, PresetSwapWidget::class.java).apply {
                action = ACTION_SWAP_LOCK_PRESET
            }
            val lockPending = PendingIntent.getBroadcast(
                context,
                11,
                lockIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_preset_lock_btn, lockPending)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action != ACTION_SWAP_HOME_PRESET && action != ACTION_SWAP_LOCK_PRESET) return

        val appContext = context.applicationContext
        val isLock = action == ACTION_SWAP_LOCK_PRESET
        val targetName = if (isLock) "LOCK" else "HOME"
        val pendingResult = goAsync()

        // Show spinner immediately on the widget pill before IO/SAF work begins
        loadingTargets.add(targetName)
        loadingLabels.putIfAbsent(targetName, "Switching...")
        updateAllWidgets(appContext)

        lateinit var newJob: Job
        synchronized(jobLock) {
            val previousJob = activeJobs[targetName]
            newJob = widgetScope.launch {
                // Phase 1 runs fast (<100ms) and releases BroadcastReceiver goAsync() immediately
                // so Android never triggers a 10s Broadcast ANR when indexing 20k+ media presets.
                val prepared = try {
                    swapPresetMetadata(appContext, targetName)
                } catch (e: Exception) {
                    Log.e("PresetSwapWidget", "Failed to swap preset metadata for $targetName", e)
                    showToast(appContext, "Failed to switch preset")
                    null
                } finally {
                    pendingResult.finish()
                }

                try {
                    previousJob?.cancelAndJoin()
                    if (prepared != null) {
                        scanSerializerMutex.withLock {
                            ensureActive()
                            kotlinx.coroutines.withContext(scanDispatcher) {
                                indexPresetFoldersAndReload(appContext, prepared)
                            }
                        }
                    }
                } catch (_: CancellationException) {
                    // Superseded cleanly by a newer tap on the same target
                } catch (e: Exception) {
                    Log.e("PresetSwapWidget", "Failed to index preset folders for $targetName", e)
                    showToast(appContext, "Failed to load preset media")
                } finally {
                    synchronized(jobLock) {
                        if (activeJobs[targetName] === newJob) {
                            activeJobs.remove(targetName)
                            loadingTargets.remove(targetName)
                            loadingLabels.remove(targetName)
                            updateAllWidgets(appContext)
                        }
                    }
                }
            }
            activeJobs[targetName] = newJob
        }
    }

    private fun showToast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun swapPresetMetadata(context: Context, targetName: String): PreparedPresetSwap? {
        val prefsName = if (targetName == "LOCK") "multi_wallpaper_prefs_lock" else "multi_wallpaper_prefs"
        val targetLabel = if (targetName == "LOCK") "Lock" else "Home"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val db = AppDatabase.getDatabase(context)

        val presets = db.presetDao().getAllPresets(targetName)
            .first()
            .filter { it.name != "System_AutoBackup" }
            .sortedBy { it.id }

        if (presets.isEmpty()) {
            showToast(context, "No saved presets for $targetLabel")
            return null
        }

        val currentActiveName = prefs.getString("active_preset_name", null)
        val currentIdx = presets.indexOfFirst { it.name == currentActiveName }
        val nextPreset = if (currentIdx == -1) presets[0] else presets[(currentIdx + 1) % presets.size]

        loadingLabels[targetName] = nextPreset.name
        updateAllWidgets(context)

        val existingFocalMap = mutableMapOf<String, Pair<Float, Float>>()
        var turnedOffFavOnly = false
        val folderEntities = nextPreset.folderUris.map { uri ->
            val name = try {
                val u = Uri.parse(uri)
                if (u.scheme == "file") File(u.path ?: "").name
                else Uri.decode(uri).split("/").lastOrNull() ?: "Folder"
            } catch (_: Exception) {
                "Folder"
            }
            FolderEntity(uriString = uri, displayName = name, target = targetName)
        }

        dbWriteMutex.withLock {
            // Preserve unsaved edits on outgoing active preset without changing its id/createdTime
            if (!currentActiveName.isNullOrBlank() && currentActiveName != "System_AutoBackup" && nextPreset.name != currentActiveName) {
                val outgoing = presets.find { it.name == currentActiveName }
                if (outgoing != null) {
                    val curFolders = db.folderDao().getAllFoldersSync(targetName).map { it.uriString }
                    val curFavs = db.favoriteDao().getAllFavoritesSync(targetName)
                    val curBlacklist = db.blacklistedDao().getAllBlacklistedSync()
                    val favType = Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java)
                    val blType = Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
                    db.presetDao().updatePreset(
                        outgoing.copy(
                            folderUris = curFolders,
                            favoriteData = moshi.adapter<List<FavoriteImageEntity>>(favType).toJson(curFavs),
                            blacklistData = moshi.adapter<List<BlacklistedImageEntity>>(blType).toJson(curBlacklist)
                        )
                    )
                }
            }

            // Read persistent focal_points + non-null focal coordinates across both targets so AI crop pins survive preset swaps
            db.focalPointDao().getAllFocalPointsSync().forEach { focal ->
                existingFocalMap[focal.uriString] = focal.focalX to focal.focalY
            }
            db.favoriteDao().getNonNullFocalPointsAllTargets(targetName).forEach { focal ->
                existingFocalMap.putIfAbsent(focal.uriString, focal.focalX to focal.focalY)
            }
            db.scannedImageDao().getNonNullFocalPointsAllTargets(targetName).forEach { focal ->
                existingFocalMap.putIfAbsent(focal.uriString, focal.focalX to focal.focalY)
            }

            db.folderDao().deleteAllFolders(targetName)
            db.favoriteDao().deleteAllFavorites(targetName)
            db.folderDao().insertFolders(folderEntities)

            var favoriteCount = 0
            try {
                val favType = Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java)
                val favs = moshi.adapter<List<FavoriteImageEntity>>(favType).fromJson(nextPreset.favoriteData)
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
                    favoriteCount = updatedFavs.size
                    updatedFavs.forEach { fav ->
                        if (fav.focalX != null && fav.focalY != null && !existingFocalMap.containsKey(fav.uriString)) {
                            existingFocalMap[fav.uriString] = fav.focalX to fav.focalY
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("PresetSwapWidget", "Error restoring preset favorites", e)
            }

            try {
                nextPreset.blacklistData?.let { blJson ->
                    val blType = Types.newParameterizedType(List::class.java, BlacklistedImageEntity::class.java)
                    val bls = moshi.adapter<List<BlacklistedImageEntity>>(blType).fromJson(blJson)
                    if (!bls.isNullOrEmpty()) {
                        db.blacklistedDao().insertBlacklistAll(bls)
                    }
                }
            } catch (e: Exception) {
                Log.e("PresetSwapWidget", "Error merging preset blacklist", e)
            }

            turnedOffFavOnly = favoriteCount == 0 && prefs.getBoolean("use_favorites_only", false)
            val editor = prefs.edit()
                .putString("active_preset_name", nextPreset.name)
            if (turnedOffFavOnly) {
                editor.putBoolean("use_favorites_only", false)
            }
            editor.apply()
        }

        showToast(
            context,
            if (turnedOffFavOnly) "$targetLabel Preset: ${nextPreset.name} (Favorites Only OFF)"
            else "$targetLabel Preset: ${nextPreset.name}"
        )

        return PreparedPresetSwap(
            targetName = targetName,
            presetName = nextPreset.name,
            folderEntities = folderEntities,
            existingFocalMap = existingFocalMap
        )
    }

    private suspend fun indexPresetFoldersAndReload(
        context: Context,
        prepared: PreparedPresetSwap
    ) = coroutineScope {
        val targetName = prepared.targetName
        val prefsName = if (targetName == "LOCK") "multi_wallpaper_prefs_lock" else "multi_wallpaper_prefs"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val db = AppDatabase.getDatabase(context)

        val blacklistedUris = db.blacklistedDao().getAllBlacklistedSync().map { it.uriString }.toSet()
        val batchBuffer = ArrayList<ScannedImageEntity>(2000)
        var flushedInitialBatch = false
        var seenCount = 0

        suspend fun flushBatch(triggerImmediateSwap: Boolean) {
            dbWriteMutex.withLock {
                ensureActive()
                if (!flushedInitialBatch) {
                    db.scannedImageDao().deleteAllImages(targetName)
                    flushedInitialBatch = true
                }
                if (batchBuffer.isNotEmpty()) {
                    db.scannedImageDao().insertImages(batchBuffer.toList())
                    batchBuffer.clear()
                }
            }
            if (triggerImmediateSwap) {
                prefs.edit().putBoolean("force_reload_trigger", true).apply()
                context.sendBroadcast(
                    Intent("gustian.multiwallpaper.PRESET_SWAPPED").apply {
                        setPackage(context.packageName)
                        putExtra("target", targetName)
                    }
                )
            } else {
                // Brief breather between 2000-row WAL commits so launcher & wallpaper stay responsive
                delay(15L)
            }
        }

        suspend fun appendItem(item: ScannedImageEntity) {
            ensureActive()
            batchBuffer.add(item)
            seenCount++
            if ((seenCount and 255) == 0) {
                yield()
            }
            val threshold = if (!flushedInitialBatch) 120 else 2000
            if (batchBuffer.size >= threshold) {
                flushBatch(triggerImmediateSwap = !flushedInitialBatch)
            }
        }

        for (folder in prepared.folderEntities) {
            ensureActive()
            val uri = Uri.parse(folder.uriString)
            if (uri.scheme == "file") {
                val dir = uri.path?.let { File(it) }
                if (dir != null && dir.exists() && dir.isDirectory) {
                    for (f in dir.walkTopDown().onEnter { !it.name.startsWith(".") }) {
                        ensureActive()
                        if (f.isFile) {
                            val lower = f.name.lowercase()
                            val isVid = lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov")
                            val isImg = lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".heic")
                            if (isImg || isVid) {
                                val uStr = Uri.fromFile(f).toString()
                                if (!blacklistedUris.contains(uStr)) {
                                    val focal = prepared.existingFocalMap[uStr]
                                    val parentFolderUri = f.parentFile?.let { Uri.fromFile(it).toString() } ?: folder.uriString
                                    appendItem(
                                        ScannedImageEntity(
                                            uriString = uStr,
                                            folderUriString = parentFolderUri,
                                            displayName = f.name,
                                            target = targetName,
                                            dateModified = f.lastModified(),
                                            focalX = focal?.first,
                                            focalY = focal?.second,
                                            isVideo = isVid
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                scanSafFolder(context, uri, targetName, blacklistedUris, prepared.existingFocalMap) { item ->
                    appendItem(item)
                }
            }
        }

        val neverTriggeredSwap = !flushedInitialBatch
        if (batchBuffer.isNotEmpty() || neverTriggeredSwap) {
            flushBatch(triggerImmediateSwap = neverTriggeredSwap)
        } else {
            prefs.edit().putBoolean("force_reload_trigger", true).apply()
        }
    }

    private suspend fun scanSafFolder(
        context: Context,
        treeUri: Uri,
        targetName: String,
        blacklistedUris: Set<String>,
        existingFocalMap: Map<String, Pair<Float, Float>>,
        onItem: suspend (ScannedImageEntity) -> Unit
    ) = coroutineScope {
        val queue = ArrayDeque<Uri>()
        queue.add(treeUri)
        while (queue.isNotEmpty()) {
            ensureActive()
            val currentUri = queue.poll() ?: continue
            try {
                val docId = if (currentUri == treeUri) DocumentsContract.getTreeDocumentId(currentUri)
                else DocumentsContract.getDocumentId(currentUri)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
                context.contentResolver.query(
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
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        ensureActive()
                        val childId = cursor.getString(0)
                        val name = cursor.getString(1) ?: "Media"
                        val mime = cursor.getString(2) ?: continue
                        val lastMod = if (!cursor.isNull(3)) cursor.getLong(3) else 0L
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            queue.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, childId))
                        } else {
                            val isImg = mime.startsWith("image/")
                            val isVid = mime.startsWith("video/")
                            if (isImg || isVid) {
                                val childUriStr = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId).toString()
                                if (!blacklistedUris.contains(childUriStr)) {
                                    val focal = existingFocalMap[childUriStr]
                                    onItem(
                                        ScannedImageEntity(
                                            uriString = childUriStr,
                                            folderUriString = currentUri.toString(),
                                            displayName = name,
                                            target = targetName,
                                            dateModified = lastMod,
                                            focalX = focal?.first,
                                            focalY = focal?.second,
                                            isVideo = isVid
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
        }
    }
}
