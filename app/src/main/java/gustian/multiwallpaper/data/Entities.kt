package gustian.multiwallpaper.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.*

@Entity(
    tableName = "folders",
    indices = [Index(name = "index_folders_target", value = ["target"])]
)
data class FolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val uriString: String,
    val displayName: String,
    val target: String = "HOME", // "HOME" or "LOCK"
    val addedTime: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "favorites",
    primaryKeys = ["uriString", "target"],
    indices = [
        Index(value = ["folderUriString", "target"]),
        Index(name = "index_favorites_target_folderUriString", value = ["target", "folderUriString"]),
        Index(name = "index_favorites_target_uriString", value = ["target", "uriString"])
    ]
)
data class FavoriteImageEntity(
    val uriString: String,
    val folderUriString: String,
    val displayName: String,
    val target: String = "HOME", // "HOME" or "LOCK"
    val addedTime: Long = System.currentTimeMillis(),
    val focalX: Float? = null,
    val focalY: Float? = null,
    val isVideo: Boolean = false
)

@Entity(
    tableName = "scanned_images",
    primaryKeys = ["uriString", "target"],
    indices = [
        Index(value = ["folderUriString", "target"]),
        Index(name = "index_scanned_images_target_folderUriString", value = ["target", "folderUriString"]),
        Index(name = "index_scanned_images_target_uriString", value = ["target", "uriString"])
    ]
)
data class ScannedImageEntity(
    val uriString: String,
    val folderUriString: String,
    val displayName: String,
    val target: String = "HOME", // "HOME" or "LOCK"
    val lastScanned: Long = System.currentTimeMillis(),
    val dateModified: Long = 0,
    val focalX: Float? = null,
    val focalY: Float? = null,
    val isVideo: Boolean = false
)

@Entity(tableName = "presets")
data class PresetEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val thumbnailUri: String?,
    val folderUris: List<String>,
    val favoriteData: String, // Store full FavoriteImageEntity list as JSON string
    val blacklistData: String? = null, // Store full BlacklistedImageEntity list as JSON string
    val target: String = "HOME", // "HOME" or "LOCK"
    val createdTime: Long = System.currentTimeMillis(),
    val imageCount: Int = 0,
    val videoCount: Int = 0
)

@Entity(tableName = "blacklisted_images")
data class BlacklistedImageEntity(
    @PrimaryKey val uriString: String,
    val folderUriString: String,
    val displayName: String,
    val addedTime: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "rotation_history",
    indices = [
        Index(value = ["timestamp"]),
        Index(value = ["id"]),
        Index(value = ["target"]),
        Index(value = ["uriString", "target"]),
        Index(name = "index_rotation_history_target_id", value = ["target", "id"]),
        Index(name = "index_rotation_history_target_uriString_id", value = ["target", "uriString", "id"])
    ]
)
data class RotationHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uriString: String,
    val target: String = "HOME", // "HOME" or "LOCK"
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "schedules")
data class ScheduleEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val startTime: String, // HH:mm format
    val endTime: String,   // HH:mm format
    val target: String = "HOME", // "HOME" or "LOCK"
    val isEnabled: Boolean = true,
    val presetId: Int? = null,
    val blurEnabled: Boolean? = null,
    val blurRadius: Float? = null,
    val dimEnabled: Boolean? = null,
    val dimIntensity: Float? = null,
    val lightModeEnabled: Boolean? = null,
    val filterType: String? = null,
    val filterColor1: Int? = null,
    val filterColor2: Int? = null,
    val filterColor3: Int? = null,
    val selectedDays: String = "1,2,3,4,5,6,7", // Comma-separated days 1-7 (Sun-Sat)
    val createdTime: Long = System.currentTimeMillis()
)

@Entity(tableName = "custom_palettes")
data class CustomPaletteEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val color1: Int,
    val color2: Int,
    val color3: Int? = null,
    val type: String, // "DUOTONE" or "TRITONE"
    val createdTime: Long = System.currentTimeMillis()
)

@Entity(tableName = "focal_points")
data class FocalPointEntity(
    @PrimaryKey val uriString: String,
    val focalX: Float,
    val focalY: Float,
    val updatedTime: Long = System.currentTimeMillis(),
    val isManual: Boolean = false
)
