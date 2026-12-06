package gustian.multiwallpaper.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

class Converters {
    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val type = Types.newParameterizedType(List::class.java, String::class.java)
    private val adapter = moshi.adapter<List<String>>(type)

    @TypeConverter
    fun fromString(value: String): List<String>? {
        return adapter.fromJson(value)
    }

    @TypeConverter
    fun fromList(list: List<String>): String {
        return adapter.toJson(list)
    }
}

val MIGRATION_20_21 = object : Migration(20, 21) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE presets ADD COLUMN imageCount INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE presets ADD COLUMN videoCount INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_21_22 = object : Migration(21, 22) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS index_folders_target ON folders (target)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_favorites_target_folderUriString ON favorites (target, folderUriString)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_favorites_target_uriString ON favorites (target, uriString)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_scanned_images_target_folderUriString ON scanned_images (target, folderUriString)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_scanned_images_target_uriString ON scanned_images (target, uriString)")
    }
}

val MIGRATION_22_23 = object : Migration(22, 23) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS focal_points (uriString TEXT NOT NULL, focalX REAL NOT NULL, focalY REAL NOT NULL, updatedTime INTEGER NOT NULL, PRIMARY KEY(uriString))"
        )
        db.execSQL(
            "INSERT OR IGNORE INTO focal_points (uriString, focalX, focalY, updatedTime) SELECT uriString, focalX, focalY, 0 FROM favorites WHERE focalX IS NOT NULL AND focalY IS NOT NULL"
        )
        db.execSQL(
            "INSERT OR IGNORE INTO focal_points (uriString, focalX, focalY, updatedTime) SELECT uriString, focalX, focalY, 0 FROM scanned_images WHERE focalX IS NOT NULL AND focalY IS NOT NULL"
        )
    }
}

val MIGRATION_23_24 = object : Migration(23, 24) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE focal_points ADD COLUMN isManual INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_24_25 = object : Migration(24, 25) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_rotation_history_target_id` ON `rotation_history` (`target`, `id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_rotation_history_target_uriString_id` ON `rotation_history` (`target`, `uriString`, `id`)")
    }
}

@Database(entities = [FolderEntity::class, FavoriteImageEntity::class, PresetEntity::class, ScannedImageEntity::class, BlacklistedImageEntity::class, RotationHistoryEntity::class, ScheduleEntity::class, CustomPaletteEntity::class, FocalPointEntity::class], version = 25, exportSchema = false)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun folderDao(): FolderDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun presetDao(): PresetDao
    abstract fun scannedImageDao(): ScannedImageDao
    abstract fun blacklistedDao(): BlacklistedDao
    abstract fun rotationHistoryDao(): RotationHistoryDao
    abstract fun scheduleDao(): ScheduleDao
    abstract fun customPaletteDao(): CustomPaletteDao
    abstract fun focalPointDao(): FocalPointDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "multi_wallpaper_database"
                )
                .addMigrations(MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25)
                .fallbackToDestructiveMigration()
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

