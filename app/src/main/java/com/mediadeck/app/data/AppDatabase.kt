package com.mediadeck.app.data
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.mediadeck.app.data.comic.Comic
import com.mediadeck.app.data.comic.ComicDao
import com.mediadeck.app.data.comic.ComicPage
import com.mediadeck.app.data.gallery.GalleryDao
import com.mediadeck.app.data.gallery.GalleryItem
import com.mediadeck.app.data.movie.Movie
import com.mediadeck.app.data.movie.MovieDao
import com.mediadeck.app.data.settings.AppSettings
import com.mediadeck.app.data.settings.ScannedFolder
import com.mediadeck.app.data.settings.SettingsDao
@Database(
    entities = [
        Comic::class,
        ComicPage::class,
        GalleryItem::class,
        AppSettings::class,
        Movie::class,
        ScannedFolder::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun comicDao(): ComicDao
    abstract fun galleryDao(): GalleryDao
    abstract fun settingsDao(): SettingsDao
    abstract fun movieDao(): MovieDao
    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_comics_dateAdded ON comics(dateAdded)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_comics_lastReadTime ON comics(lastReadTime)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_comics_isFavorite ON comics(isFavorite)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_gallery_items_folderUri ON gallery_items(folderUri)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_gallery_items_dateAdded ON gallery_items(dateAdded)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_gallery_items_isFavorite ON gallery_items(isFavorite)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_movies_folderUri ON movies(folderUri)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_movies_dateAdded ON movies(dateAdded)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_movies_isFavorite ON movies(isFavorite)")
            }
        }
        @Volatile
        private var INSTANCE: AppDatabase? = null
        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "comic_reader_database"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2)
                    .build().also { INSTANCE = it }
            }
        }
    }
}
