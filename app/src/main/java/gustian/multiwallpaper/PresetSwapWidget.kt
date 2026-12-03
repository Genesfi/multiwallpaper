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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.ArrayDeque

/**
 * Home-screen widget providing 1-tap cycling through saved presets independently for Home & Lock.
 */
class PresetSwapWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_SWAP_HOME_PRESET = "gustian.multiwallpaper.ACTION_SWAP_HOME_PRESET"
        const val ACTION_SWAP_LOCK_PRESET = "gustian.multiwallpaper.ACTION_SWAP_LOCK_PRESET"
        private val swapMutex = Mutex()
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

            val homePresetName = homePrefs.getString("active_preset_name", null)?.takeIf { it.isNotBlank() } ?: "Default"
            val lockPresetName = lockPrefs.getString("active_preset_name", null)?.takeIf { it.isNotBlank() } ?: "Default"

            val views = RemoteViews(context.packageName, R.layout.preset_swap_widget)
            views.setTextViewText(R.id.tv_home_preset, homePresetName)
            views.setTextViewText(R.id.tv_lock_preset, lockPresetName)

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

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val toastMessage = swapMutex.withLock {
                    swapToNextPreset(appContext, targetName)
                }
                updateAllWidgets(appContext)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(appContext, toastMessage, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e("PresetSwapWidget", "Failed to swap preset for $targetName", e)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(appContext, "Failed to switch preset", Toast.LENGTH_SHORT).show()
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun swapToNextPreset(context: Context, targetName: String): String {
        val prefsName = if (targetName == "LOCK") "multi_wallpaper_prefs_lock" else "multi_wallpaper_prefs"
        val targetLabel = if (targetName == "LOCK") "Lock" else "Home"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val db = AppDatabase.getDatabase(context)

        val presets = db.presetDao().getAllPresets(targetName)
            .first()
            .filter { it.name != "System_AutoBackup" }
            .sortedBy { it.id }

        if (presets.isEmpty()) {
            return "No saved presets for $targetLabel"
        }

        val currentActiveName = prefs.getString("active_preset_name", null)
        val currentIdx = presets.indexOfFirst { it.name == currentActiveName }
        val nextPreset = if (currentIdx == -1) presets[0] else presets[(currentIdx + 1) % presets.size]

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

        // Preserve existing focal points before wiping scanned_images
        val existingFocalMap = mutableMapOf<String, Pair<Float, Float>>()
        db.scannedImageDao().getAllImagesSync(targetName).forEach { entity ->
            if (entity.focalX != null && entity.focalY != null) {
                existingFocalMap[entity.uriString] = entity.focalX to entity.focalY
            }
        }

        // Swap folders & favorites to nextPreset
        db.folderDao().deleteAllFolders(targetName)
        db.favoriteDao().deleteAllFavorites(targetName)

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
        db.folderDao().insertFolders(folderEntities)

        var favoriteCount = 0
        try {
            val favType = Types.newParameterizedType(List::class.java, FavoriteImageEntity::class.java)
            val favs = moshi.adapter<List<FavoriteImageEntity>>(favType).fromJson(nextPreset.favoriteData)
            if (favs != null) {
                val updatedFavs = favs.map { it.copy(target = targetName) }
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

        // Rescan media into scanned_images preserving focal points and excluding blacklist
        val blacklistedUris = db.blacklistedDao().getAllBlacklistedSync().map { it.uriString }.toSet()
        val scanned = mutableListOf<ScannedImageEntity>()
        folderEntities.forEach { folder ->
            val uri = Uri.parse(folder.uriString)
            if (uri.scheme == "file") {
                val dir = uri.path?.let { File(it) }
                if (dir != null && dir.exists() && dir.isDirectory) {
                    dir.walkTopDown().forEach { f ->
                        if (f.isFile) {
                            val lower = f.name.lowercase()
                            val isVid = lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov")
                            val isImg = lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".heic")
                            if (isImg || isVid) {
                                val uStr = Uri.fromFile(f).toString()
                                if (!blacklistedUris.contains(uStr)) {
                                    val focal = existingFocalMap[uStr]
                                    scanned.add(
                                        ScannedImageEntity(
                                            uriString = uStr,
                                            folderUriString = folder.uriString,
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
                scanSafFolder(context, uri, targetName, blacklistedUris, existingFocalMap, scanned)
            }
        }

        // Keep favorite counts untouched if already included; ensure scanned table reflects preset folders
        db.scannedImageDao().deleteAllImages(targetName)
        if (scanned.isNotEmpty()) {
            db.scannedImageDao().insertImages(scanned)
        }

        val turnedOffFavOnly = favoriteCount == 0 && prefs.getBoolean("use_favorites_only", false)
        val editor = prefs.edit()
            .putString("active_preset_name", nextPreset.name)
            .putBoolean("force_reload_trigger", true)
        if (turnedOffFavOnly) {
            editor.putBoolean("use_favorites_only", false)
        }
        editor.apply()

        context.sendBroadcast(
            Intent("gustian.multiwallpaper.PRESET_SWAPPED").apply {
                setPackage(context.packageName)
                putExtra("target", targetName)
            }
        )

        return if (turnedOffFavOnly) {
            "$targetLabel Preset: ${nextPreset.name} (Favorites Only OFF)"
        } else {
            "$targetLabel Preset: ${nextPreset.name}"
        }
    }

    private fun scanSafFolder(
        context: Context,
        treeUri: Uri,
        targetName: String,
        blacklistedUris: Set<String>,
        existingFocalMap: Map<String, Pair<Float, Float>>,
        outList: MutableList<ScannedImageEntity>
    ) {
        val queue = ArrayDeque<Uri>()
        queue.add(treeUri)
        while (queue.isNotEmpty()) {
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
                                    outList.add(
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
            } catch (_: Exception) {
            }
        }
    }
}
