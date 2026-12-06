package gustian.multiwallpaper.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface FolderDao {
    @Query("SELECT * FROM folders WHERE target = :target ORDER BY addedTime DESC")
    fun getAllFolders(target: String): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders WHERE target = :target")
    fun getAllFoldersSync(target: String): List<FolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFolder(folder: FolderEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFolders(folders: List<FolderEntity>)

    @Query("DELETE FROM folders WHERE target = :target")
    suspend fun deleteAllFolders(target: String)

    @Delete
    suspend fun deleteFolder(folder: FolderEntity)

    @Query("DELETE FROM folders WHERE id = :id")
    suspend fun deleteFolderById(id: Int)
}

@Dao
interface FavoriteDao {
    @Query("SELECT * FROM favorites WHERE target = :target ORDER BY addedTime DESC")
    fun getAllFavorites(target: String): Flow<List<FavoriteImageEntity>>

    @Query("SELECT * FROM favorites WHERE target = :target")
    fun getAllFavoritesSync(target: String): List<FavoriteImageEntity>

    @Query("SELECT COUNT(*) FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov'))")
    suspend fun getFavoriteCount(target: String, mediaMode: String = "BOTH"): Int

    @Query("SELECT COUNT(*) FROM (SELECT 1 FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) LIMIT :maxLimit)")
    suspend fun getBoundedFavoriteCount(target: String, mediaMode: String = "BOTH", maxLimit: Int = 50): Int

    @Query("SELECT EXISTS(SELECT 1 FROM favorites WHERE uriString = :uriString AND target = :target)")
    suspend fun isFavoriteSync(uriString: String, target: String): Boolean

    @Query("SELECT isVideo FROM favorites WHERE uriString = :uriString AND target = :target LIMIT 1")
    suspend fun isVideo(uriString: String, target: String): Boolean?

    @Query("SELECT uriString FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND uriString NOT IN (SELECT uriString FROM rotation_history WHERE target = :target) ORDER BY RANDOM() LIMIT 1")
    suspend fun getRandomFavoriteUriExcludingHistorySubquery(target: String, mediaMode: String = "BOTH"): String?

    @Query("SELECT uriString FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND uriString NOT IN (SELECT uriString FROM rotation_history WHERE target = :target) ORDER BY folderUriString ASC, displayName ASC LIMIT 1")
    suspend fun getOrderedFavoriteUriExcludingHistorySubquery(target: String, mediaMode: String = "BOTH"): String?

    @Query("SELECT uriString FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = favorites.uriString) LIMIT 1")
    suspend fun hasAvailableFavorite(target: String, mediaMode: String = "BOTH"): String?

    @Query("SELECT uriString FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = favorites.uriString) ORDER BY RANDOM() LIMIT :limit")
    suspend fun getRandomFavoriteUrisExcludingHistory(target: String, limit: Int, mediaMode: String = "BOTH"): List<String>

    @Query("SELECT DISTINCT folderUriString FROM favorites WHERE target = :target")
    suspend fun getDistinctFavoriteFolders(target: String): List<String>

    @Query("SELECT uriString FROM favorites WHERE target = :target AND folderUriString = :folderUri AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = favorites.uriString) ORDER BY RANDOM() LIMIT :limit")
    suspend fun getRandomFavoriteUrisFromFolderExcludingHistory(target: String, folderUri: String, limit: Int, mediaMode: String = "BOTH"): List<String>

    @Query("SELECT uriString FROM favorites WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = favorites.uriString) ORDER BY folderUriString ASC, displayName ASC LIMIT :limit")
    suspend fun getOrderedFavoriteUrisExcludingHistory(target: String, limit: Int, mediaMode: String = "BOTH"): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFavorite(favorite: FavoriteImageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFavorites(favorites: List<FavoriteImageEntity>)

    @Delete
    suspend fun deleteFavorite(favorite: FavoriteImageEntity)

    @Query("DELETE FROM favorites WHERE uriString = :uriString AND target = :target")
    suspend fun deleteFavoriteByUri(uriString: String, target: String)

    @Query("DELETE FROM favorites WHERE folderUriString = :folderUri AND target = :target")
    suspend fun deleteFavoritesByFolderUri(folderUri: String, target: String)

    @Query("DELETE FROM favorites WHERE target = :target")
    suspend fun deleteAllFavorites(target: String)

    @Query("DELETE FROM favorites WHERE uriString = :uriString AND target = :target")
    suspend fun deleteFavoriteByUriSync(uriString: String, target: String)

    @Query("SELECT focalX, focalY FROM favorites WHERE uriString = :uriString AND target = :target LIMIT 1")
    suspend fun getFocalPoint(uriString: String, target: String): FocalPointProjection?

    @Query("SELECT focalX, focalY FROM favorites WHERE uriString = :uriString AND focalX IS NOT NULL AND focalY IS NOT NULL ORDER BY CASE WHEN target = :preferredTarget THEN 0 ELSE 1 END LIMIT 1")
    suspend fun getFocalPointAnyTarget(uriString: String, preferredTarget: String): FocalPointProjection?

    @Query("SELECT uriString, focalX, focalY FROM favorites WHERE focalX IS NOT NULL AND focalY IS NOT NULL ORDER BY CASE WHEN target = :preferredTarget THEN 1 ELSE 0 END ASC")
    suspend fun getNonNullFocalPointsAllTargets(preferredTarget: String): List<ScannedFocalProjection>

    @Query("""
        WITH RankedFavorites AS (
            SELECT *, 
            ROW_NUMBER() OVER (PARTITION BY folderUriString ORDER BY RANDOM()) as rn
            FROM favorites 
            WHERE target = :targetName 
            AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov'))
            AND uriString NOT IN (SELECT uriString FROM rotation_history WHERE target = :targetName)
        )
        SELECT * FROM RankedFavorites 
        ORDER BY rn, RANDOM() 
        LIMIT :count
    """)
    suspend fun getBalancedRandomFavorites(targetName: String, count: Int, mediaMode: String = "BOTH"): List<FavoriteImageEntity>

    @Query("UPDATE favorites SET focalX = :x, focalY = :y WHERE uriString = :uriString AND target = :target")
    suspend fun updateFocalPoint(uriString: String, target: String, x: Float, y: Float)

    @Query("UPDATE favorites SET focalX = :x, focalY = :y WHERE uriString = :uriString")
    suspend fun updateFocalPointAllTargets(uriString: String, x: Float, y: Float)
}

data class FocalPointProjection(val focalX: Float?, val focalY: Float?)

data class ScannedFocalProjection(val uriString: String, val focalX: Float, val focalY: Float)

@Dao
interface ScannedImageDao {
    @Query("SELECT * FROM scanned_images WHERE target = :target")
    fun getAllImages(target: String): Flow<List<ScannedImageEntity>>

    @Query("SELECT * FROM scanned_images WHERE target = :target")
    fun getAllImagesSync(target: String): List<ScannedImageEntity>

    @Query("SELECT COUNT(*) FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov'))")
    suspend fun getImageCount(target: String, mediaMode: String = "BOTH"): Int

    @Query("SELECT COUNT(*) FROM (SELECT 1 FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) LIMIT :maxLimit)")
    suspend fun getBoundedImageCount(target: String, mediaMode: String = "BOTH", maxLimit: Int = 50): Int

    @Query("SELECT isVideo FROM scanned_images WHERE uriString = :uriString AND target = :target LIMIT 1")
    suspend fun isVideo(uriString: String, target: String): Boolean?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImages(images: List<ScannedImageEntity>)

    @Query("DELETE FROM scanned_images WHERE target = :target")
    suspend fun deleteAllImages(target: String)

    @Query("DELETE FROM scanned_images WHERE uriString = :uriString AND target = :target")
    suspend fun deleteImageByUriSync(uriString: String, target: String)

    @Query("SELECT uriString FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND uriString NOT IN (SELECT uriString FROM rotation_history WHERE target = :target) ORDER BY RANDOM() LIMIT 1")
    suspend fun getRandomUriExcludingHistorySubquery(target: String, mediaMode: String = "BOTH"): String?

    @Query("SELECT uriString FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND uriString NOT IN (SELECT uriString FROM rotation_history WHERE target = :target) ORDER BY folderUriString ASC, displayName ASC LIMIT 1")
    suspend fun getOrderedUriExcludingHistorySubquery(target: String, mediaMode: String = "BOTH"): String?

    @Query("SELECT uriString FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = scanned_images.uriString) LIMIT 1")
    suspend fun hasAvailableImage(target: String, mediaMode: String = "BOTH"): String?

    @Query("SELECT uriString FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = scanned_images.uriString) ORDER BY RANDOM() LIMIT :limit")
    suspend fun getRandomUrisExcludingHistory(target: String, limit: Int, mediaMode: String = "BOTH"): List<String>

    @Query("SELECT DISTINCT folderUriString FROM scanned_images WHERE target = :target")
    suspend fun getDistinctFolders(target: String): List<String>

    @Query("SELECT uriString FROM scanned_images WHERE target = :target AND folderUriString = :folderUri AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = scanned_images.uriString) ORDER BY RANDOM() LIMIT :limit")
    suspend fun getRandomUrisFromFolderExcludingHistory(target: String, folderUri: String, limit: Int, mediaMode: String = "BOTH"): List<String>

    @Query("SELECT uriString FROM scanned_images WHERE target = :target AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov')) AND NOT EXISTS (SELECT 1 FROM rotation_history rh WHERE rh.target = :target AND rh.uriString = scanned_images.uriString) ORDER BY folderUriString ASC, displayName ASC LIMIT :limit")
    suspend fun getOrderedUrisExcludingHistory(target: String, limit: Int, mediaMode: String = "BOTH"): List<String>

    @Query("SELECT focalX, focalY FROM scanned_images WHERE uriString = :uriString AND target = :target LIMIT 1")
    suspend fun getFocalPoint(uriString: String, target: String): FocalPointProjection?

    @Query("SELECT focalX, focalY FROM scanned_images WHERE uriString = :uriString AND focalX IS NOT NULL AND focalY IS NOT NULL ORDER BY CASE WHEN target = :preferredTarget THEN 0 ELSE 1 END LIMIT 1")
    suspend fun getFocalPointAnyTarget(uriString: String, preferredTarget: String): FocalPointProjection?

    @Query("""
        WITH RankedImages AS (
            SELECT *, 
            ROW_NUMBER() OVER (PARTITION BY folderUriString ORDER BY RANDOM()) as rn
            FROM scanned_images 
            WHERE target = :targetName 
            AND (:mediaMode = 'BOTH' OR (:mediaMode = 'VIDEO_ONLY' AND (isVideo = 1 OR uriString LIKE '%.mp4' OR uriString LIKE '%.webm' OR uriString LIKE '%.mkv' OR uriString LIKE '%.mov')) OR (:mediaMode = 'PHOTO_ONLY' AND (isVideo = 0 OR isVideo IS NULL) AND uriString NOT LIKE '%.mp4' AND uriString NOT LIKE '%.webm' AND uriString NOT LIKE '%.mkv' AND uriString NOT LIKE '%.mov'))
            AND uriString NOT IN (SELECT uriString FROM rotation_history WHERE target = :targetName)
        )
        SELECT * FROM RankedImages 
        ORDER BY rn, RANDOM() 
        LIMIT :count
    """)
    suspend fun getBalancedRandomUris(targetName: String, count: Int, mediaMode: String = "BOTH"): List<ScannedImageEntity>

    @Query("UPDATE scanned_images SET focalX = :x, focalY = :y WHERE uriString = :uriString AND target = :target")
    suspend fun updateFocalPoint(uriString: String, target: String, x: Float, y: Float)

    @Query("UPDATE scanned_images SET focalX = :x, focalY = :y WHERE uriString = :uriString")
    suspend fun updateFocalPointAllTargets(uriString: String, x: Float, y: Float)

    @Query("SELECT uriString, focalX, focalY FROM scanned_images WHERE target = :target AND focalX IS NOT NULL AND focalY IS NOT NULL")
    suspend fun getNonNullFocalPoints(target: String): List<ScannedFocalProjection>

    @Query("SELECT uriString, focalX, focalY FROM scanned_images WHERE focalX IS NOT NULL AND focalY IS NOT NULL ORDER BY CASE WHEN target = :preferredTarget THEN 1 ELSE 0 END ASC")
    suspend fun getNonNullFocalPointsAllTargets(preferredTarget: String): List<ScannedFocalProjection>
}

@Dao
interface PresetDao {
    @Query("SELECT * FROM presets WHERE target = :target ORDER BY createdTime DESC")
    fun getAllPresets(target: String): Flow<List<PresetEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPreset(preset: PresetEntity)

    @Delete
    suspend fun deletePreset(preset: PresetEntity)

    @Update
    suspend fun updatePreset(preset: PresetEntity)

    @Query("DELETE FROM presets WHERE target = :target")
    suspend fun deleteAllPresets(target: String)
}

@Dao
interface BlacklistedDao {
    @Query("SELECT * FROM blacklisted_images ORDER BY addedTime DESC")
    fun getAllBlacklisted(): Flow<List<BlacklistedImageEntity>>

    @Query("SELECT * FROM blacklisted_images")
    suspend fun getAllBlacklistedSync(): List<BlacklistedImageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBlacklist(image: BlacklistedImageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBlacklistAll(images: List<BlacklistedImageEntity>)

    @Delete
    suspend fun deleteBlacklist(image: BlacklistedImageEntity)

    @Query("DELETE FROM blacklisted_images WHERE uriString = :uriString")
    suspend fun deleteBlacklistByUri(uriString: String)

    @Query("SELECT EXISTS(SELECT 1 FROM blacklisted_images WHERE uriString = :uriString)")
    suspend fun isBlacklistedSync(uriString: String): Boolean

    @Query("DELETE FROM blacklisted_images")
    suspend fun deleteAllBlacklisted()
}

@Dao
interface RotationHistoryDao {
    @Query("SELECT uriString FROM rotation_history WHERE target = :target ORDER BY id DESC")
    fun getAllHistory(target: String): Flow<List<String>>

    @Query("""
        SELECT rh.uriString FROM rotation_history rh
        WHERE rh.target = :target
          AND (EXISTS (SELECT 1 FROM scanned_images si WHERE si.target = :target AND si.uriString = rh.uriString)
               OR EXISTS (SELECT 1 FROM favorites f WHERE f.target = :target AND f.uriString = rh.uriString))
        GROUP BY rh.uriString
        ORDER BY MAX(rh.id) DESC
        LIMIT :limit OFFSET :offset
    """)
    suspend fun getHistoryPaged(target: String, limit: Int, offset: Int): List<String>

    @Query("""
        SELECT COUNT(DISTINCT rh.uriString) FROM rotation_history rh
        WHERE rh.target = :target
          AND (EXISTS (SELECT 1 FROM scanned_images si WHERE si.target = :target AND si.uriString = rh.uriString)
               OR EXISTS (SELECT 1 FROM favorites f WHERE f.target = :target AND f.uriString = rh.uriString))
    """)
    fun getHistoryCount(target: String): Flow<Int>

    @Query("""
        SELECT COUNT(DISTINCT rh.uriString) FROM rotation_history rh
        WHERE rh.target = :target
          AND (EXISTS (SELECT 1 FROM scanned_images si WHERE si.target = :target AND si.uriString = rh.uriString)
               OR EXISTS (SELECT 1 FROM favorites f WHERE f.target = :target AND f.uriString = rh.uriString))
    """)
    suspend fun getHistoryCountSync(target: String): Int

    @Query("SELECT uriString FROM rotation_history WHERE target = :target ORDER BY id DESC")
    suspend fun getAllHistorySync(target: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistory(item: RotationHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistoryAll(items: List<RotationHistoryEntity>)

    @Query("DELETE FROM rotation_history WHERE uriString = :uriString AND target = :target")
    suspend fun deleteHistoryByUri(uriString: String, target: String)

    @Query("DELETE FROM rotation_history WHERE uriString IN (:uris) AND target = :target")
    suspend fun deleteMultipleHistoryByUri(uris: List<String>, target: String)

    @Query("DELETE FROM rotation_history WHERE target = :target AND id NOT IN (SELECT id FROM rotation_history WHERE target = :target ORDER BY id DESC LIMIT :limit)")
    suspend fun trimHistory(target: String, limit: Int)

    @Query("DELETE FROM rotation_history WHERE target = :target")
    suspend fun clearHistory(target: String)
}

@Dao
interface CustomPaletteDao {
    @Query("SELECT * FROM custom_palettes WHERE type = :type ORDER BY createdTime DESC")
    fun getPalettesByType(type: String): Flow<List<CustomPaletteEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPalette(palette: CustomPaletteEntity)

    @Delete
    suspend fun deletePalette(palette: CustomPaletteEntity)

    @Query("DELETE FROM custom_palettes")
    suspend fun deleteAllPalettes()
}

@Dao
interface FocalPointDao {
    @Query("SELECT focalX, focalY FROM focal_points WHERE uriString = :uriString LIMIT 1")
    suspend fun getFocalPoint(uriString: String): FocalPointProjection?

    @Query("SELECT * FROM focal_points WHERE uriString = :uriString LIMIT 1")
    suspend fun getFocalPointEntity(uriString: String): FocalPointEntity?

    @Query("SELECT uriString, focalX, focalY FROM focal_points")
    suspend fun getAllFocalPointsSync(): List<ScannedFocalProjection>

    @Query("SELECT * FROM focal_points")
    suspend fun getAllEntitiesSync(): List<FocalPointEntity>

    @Query("SELECT * FROM focal_points")
    fun getAllEntitiesFlow(): Flow<List<FocalPointEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFocalPoint(focal: FocalPointEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(focal: FocalPointEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(focals: List<FocalPointEntity>)
}

@Dao
interface ScheduleDao {
    @Query("SELECT * FROM schedules WHERE target = :target ORDER BY startTime ASC")
    fun getAllSchedules(target: String): Flow<List<ScheduleEntity>>

    @Query("SELECT * FROM schedules WHERE target = :target AND isEnabled = 1")
    fun getEnabledSchedulesSync(target: String): List<ScheduleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSchedule(schedule: ScheduleEntity)

    @Update
    suspend fun updateSchedule(schedule: ScheduleEntity)

    @Delete
    suspend fun deleteSchedule(schedule: ScheduleEntity)

    @Query("SELECT * FROM schedules WHERE id = :id")
    suspend fun getScheduleById(id: Int): ScheduleEntity?

    @Query("DELETE FROM schedules WHERE target = :target")
    suspend fun deleteAllSchedules(target: String)

    @Query("DELETE FROM schedules")
    suspend fun deleteAllSchedulesAll()
}
