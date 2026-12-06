package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.model.AppSettingsEntity
import com.example.data.model.PlaybackStateEntity
import com.example.data.model.Playlist
import com.example.data.model.PlaylistSongCrossRef
import com.example.data.model.Song

@Database(
    entities = [
        Song::class,
        Playlist::class,
        PlaylistSongCrossRef::class,
        PlaybackStateEntity::class,
        AppSettingsEntity::class
    ],
    version = 7,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun songDao(): SongDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun playbackStateDao(): PlaybackStateDao
    abstract fun appSettingsDao(): AppSettingsDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playback_state ADD COLUMN originalQueueSongIds TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE playback_state ADD COLUMN smartVolumeEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE playback_state ADD COLUMN smartVolumeCeilingDb REAL NOT NULL DEFAULT -6.0")
                db.execSQL("ALTER TABLE app_settings ADD COLUMN headsetClick1Action TEXT NOT NULL DEFAULT 'PLAY_PAUSE'")
                db.execSQL("ALTER TABLE app_settings ADD COLUMN headsetClick2Action TEXT NOT NULL DEFAULT 'NEXT'")
                db.execSQL("ALTER TABLE app_settings ADD COLUMN headsetClick3Action TEXT NOT NULL DEFAULT 'PREV'")
                db.execSQL("ALTER TABLE app_settings ADD COLUMN headsetClick4Action TEXT NOT NULL DEFAULT 'NONE'")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "local_music_player.db"
                )
                    .addMigrations(MIGRATION_6_7)
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
