package com.photo_editor.my_photo_editor.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [FavoriteMedia::class, HiddenMedia::class, MediaIndex::class, FaceEntry::class, FaceScan::class],
    version = 5,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun favoriteDao(): FavoriteDao
    abstract fun hiddenDao(): HiddenDao
    abstract fun mediaIndexDao(): MediaIndexDao
    abstract fun faceDao(): FaceDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /** v2 adds the Locked Folder table. Favorites are preserved. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hidden_media` (" +
                            "`uri` TEXT NOT NULL, " +
                            "`hiddenDate` INTEGER NOT NULL, " +
                            "PRIMARY KEY(`uri`))"
                )
            }
        }

        /** v3 adds the on-device photo analysis used by Smart Search and the cleaner. */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `media_index` (" +
                            "`uri` TEXT NOT NULL, " +
                            "`dateAdded` INTEGER NOT NULL, " +
                            "`size` INTEGER NOT NULL, " +
                            "`width` INTEGER NOT NULL, " +
                            "`height` INTEGER NOT NULL, " +
                            "`dHash` INTEGER NOT NULL, " +
                            "`sharpness` REAL NOT NULL, " +
                            "`labels` TEXT, " +
                            "`indexedAt` INTEGER NOT NULL, " +
                            "PRIMARY KEY(`uri`))"
                )
            }
        }

        /** v4 adds the on-device face index used by the People albums. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `face_entry` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`uri` TEXT NOT NULL, " +
                            "`left` REAL NOT NULL, " +
                            "`top` REAL NOT NULL, " +
                            "`right` REAL NOT NULL, " +
                            "`bottom` REAL NOT NULL, " +
                            "`quality` REAL NOT NULL, " +
                            "`signature` BLOB NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_face_entry_uri` ON `face_entry` (`uri`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `face_scan` (" +
                            "`uri` TEXT NOT NULL, " +
                            "`dateAdded` INTEGER NOT NULL, " +
                            "`size` INTEGER NOT NULL, " +
                            "PRIMARY KEY(`uri`))"
                )
            }
        }

        /** v5 stores each face's head turn, so side views can be treated with care. */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `face_entry` ADD COLUMN `yaw` REAL NOT NULL DEFAULT 0")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "photo_editor_db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
