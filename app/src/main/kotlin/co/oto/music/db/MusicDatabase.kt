package co.oto.music.db

import android.annotation.SuppressLint
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.core.content.contentValuesOf
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteColumn
import androidx.room.DeleteTable
import androidx.room.RenameColumn
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import co.oto.music.db.daos.SpeedDialDao
import co.oto.music.db.entities.AlbumArtistMap
import co.oto.music.db.entities.AlbumEntity
import co.oto.music.db.entities.ArtistEntity
import co.oto.music.db.entities.Event
import co.oto.music.db.entities.FormatEntity
import co.oto.music.db.entities.LyricsEntity
import co.oto.music.db.entities.PlayCountEntity
import co.oto.music.db.entities.PlaylistEntity
import co.oto.music.db.entities.ImportSession
import co.oto.music.db.entities.ImportSessionSong
import co.oto.music.db.entities.ImportedPlaylist
import co.oto.music.db.entities.ImportedPlaylistTrack
import co.oto.music.db.entities.ImportedSong
import co.oto.music.db.entities.PlaylistEvent
import co.oto.music.db.entities.PlaylistSongMap
import co.oto.music.db.entities.PlaylistSongMapPreview
import co.oto.music.db.entities.PlaylistTransition
import co.oto.music.db.entities.RecognitionHistory
import co.oto.music.db.entities.RelatedSongMap
import co.oto.music.db.entities.SearchHistory
import co.oto.music.db.entities.SetVideoIdEntity
import co.oto.music.db.entities.SongAlbumMap
import co.oto.music.db.entities.SongArtistMap
import co.oto.music.db.entities.SongEdit
import co.oto.music.db.entities.SongEntity
import co.oto.music.db.entities.SpeedDialItem
import co.oto.music.db.entities.SortedSongAlbumMap
import co.oto.music.db.entities.SortedSongArtistMap
import co.oto.music.extensions.toSQLiteQuery
import com.music.innertube.models.YTItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import timber.log.Timber
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Date

class MusicDatabase(
    private val delegate: InternalDatabase,
) : DatabaseDao by delegate.dao {
    val speedDialDao: SpeedDialDao
        get() = delegate.speedDialDao

    /**
     * Pins [item], evicting the oldest pin first if that would push the count past
     * [co.oto.music.db.daos.SpeedDialDao.Companion.MaxPinned].
     *
     * The one place pins are created. Every menu that offers "Pin to Speed dial" should call this
     * instead of `speedDialDao.insert` directly — the cap only holds if there's a single entry
     * point enforcing it, and scattering the limit check across each menu's onClick would drift
     * the moment one of them was written (or edited) without it.
     */
    suspend fun pinToSpeedDial(item: co.oto.music.db.entities.SpeedDialItem) {
        if (speedDialDao.count() >= SpeedDialDao.MaxPinned) {
            speedDialDao.oldest()?.let { speedDialDao.delete(it.id) }
        }
        speedDialDao.insert(item)
    }

    // pins with each library playlist's cover as it is now: a redrawn cover deletes the file the pin saved, and the pin went blank on Home
    fun pinnedItems(): Flow<List<YTItem>> =
        combine(speedDialDao.getAll(), playlistsByCreateDateAsc()) { pinned, playlists ->
            val covers = playlists.associate { it.id to it.thumbnailUrl }
            pinned.map { item ->
                val cover = if (item.type == "PLAYLIST") covers[item.id] ?: item.thumbnailUrl else item.thumbnailUrl
                item.copy(thumbnailUrl = cover).toYTItem()
            }
        }

    val openHelper: SupportSQLiteOpenHelper
        get() = delegate.openHelper

    fun query(block: MusicDatabase.() -> Unit) =
        with(delegate) {
            queryExecutor.execute {
                block(this@MusicDatabase)
            }
        }

    fun transaction(block: MusicDatabase.() -> Unit) =
        with(delegate) {
            transactionExecutor.execute {
                runInTransaction {
                    block(this@MusicDatabase)
                }
            }
        }

    suspend fun withTransaction(block: suspend MusicDatabase.() -> Unit) =
        with(delegate) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runInTransaction {
                    kotlinx.coroutines.runBlocking {
                        block(this@MusicDatabase)
                    }
                }
            }
        }

    fun close() = delegate.close()
}

// bump this with every schema change and add its migration to AllMigrations, the import checks old exports against it too
const val MusicDatabaseVersion = 48

@Database(
    entities = [
        SongEntity::class,
        ArtistEntity::class,
        AlbumEntity::class,
        PlaylistEntity::class,
        SongArtistMap::class,
        SongAlbumMap::class,
        AlbumArtistMap::class,
        PlaylistSongMap::class,
        SearchHistory::class,
        FormatEntity::class,
        LyricsEntity::class,
        Event::class,
        RelatedSongMap::class,
        SetVideoIdEntity::class,
        PlayCountEntity::class,
        RecognitionHistory::class,
        SpeedDialItem::class,
        PlaylistEvent::class,
        ImportedSong::class,
        ImportSession::class,
        ImportSessionSong::class,
        ImportedPlaylist::class,
        ImportedPlaylistTrack::class,
        SongEdit::class,
        PlaylistTransition::class,
    ],
    views = [
        SortedSongArtistMap::class,
        SortedSongAlbumMap::class,
        PlaylistSongMapPreview::class,
    ],
    version = MusicDatabaseVersion,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class InternalDatabase : RoomDatabase() {
    abstract val dao: DatabaseDao
    abstract val speedDialDao: SpeedDialDao

    companion object {
        const val DB_NAME = "oto.db"

        fun migrateLegacyDatabase(context: Context, targetDbName: String = DB_NAME) {
            try {
                val prefs = context.getSharedPreferences("oto_migration", Context.MODE_PRIVATE)
                if (prefs.getBoolean("legacy_db_merged_v2", false)) return

                val oldDb = context.getDatabasePath("mochy.db")
                val newDb = context.getDatabasePath(targetDbName)
                if (!oldDb.exists()) {
                    prefs.edit().putBoolean("legacy_db_merged_v2", true).apply()
                    return
                }

                val oldWal = java.io.File(oldDb.parentFile, "${oldDb.name}-wal")
                val oldShm = java.io.File(oldDb.parentFile, "${oldDb.name}-shm")
                val newWal = java.io.File(newDb.parentFile, "${newDb.name}-wal")
                val newShm = java.io.File(newDb.parentFile, "${newDb.name}-shm")

                if (!newDb.exists() || newDb.length() == 0L) {
                    oldDb.copyTo(newDb, overwrite = true)
                    if (oldWal.exists()) oldWal.copyTo(newWal, overwrite = true)
                    if (oldShm.exists()) oldShm.copyTo(newShm, overwrite = true)
                    Timber.tag("MusicDatabase").i("Copied initial mochy.db to $targetDbName")
                    prefs.edit().putBoolean("legacy_db_merged_v2", true).apply()
                    return
                }

                try {
                    SQLiteDatabase.openDatabase(newDb.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                        val hasEventTable = db.rawQuery(
                            "SELECT name FROM sqlite_master WHERE type='table' AND name='event'", null
                        ).use { it.moveToFirst() }

                        if (!hasEventTable) {
                            oldDb.copyTo(newDb, overwrite = true)
                            if (oldWal.exists()) oldWal.copyTo(newWal, overwrite = true)
                            if (oldShm.exists()) oldShm.copyTo(newShm, overwrite = true)
                            Timber.tag("MusicDatabase").i("$targetDbName had no schema, copied mochy.db cleanly")
                        } else {
                            val oldPathEscaped = oldDb.path.replace("'", "''")
                            db.execSQL("ATTACH DATABASE '$oldPathEscaped' AS old_db")
                            try {
                                db.execSQL("PRAGMA foreign_keys = OFF")
                                db.beginTransaction()
                                try {
                                    val hasOldSong = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='song'", null
                                    ).use { it.moveToFirst() }
                                    if (hasOldSong) {
                                        db.execSQL("INSERT OR IGNORE INTO song SELECT * FROM old_db.song")
                                        db.execSQL("""
                                            UPDATE song
                                            SET totalPlayTime = MAX(song.totalPlayTime, (SELECT o.totalPlayTime FROM old_db.song o WHERE o.id = song.id)),
                                                liked = CASE WHEN (SELECT o.liked FROM old_db.song o WHERE o.id = song.id) = 1 THEN 1 ELSE song.liked END
                                            WHERE EXISTS (SELECT 1 FROM old_db.song o WHERE o.id = song.id)
                                        """.trimIndent())
                                    }

                                    val hasOldArtist = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='artist'", null
                                    ).use { it.moveToFirst() }
                                    if (hasOldArtist) {
                                        db.execSQL("INSERT OR IGNORE INTO artist SELECT * FROM old_db.artist")
                                    }

                                    val hasOldAlbum = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='album'", null
                                    ).use { it.moveToFirst() }
                                    if (hasOldAlbum) {
                                        db.execSQL("INSERT OR IGNORE INTO album SELECT * FROM old_db.album")
                                    }

                                    val hasSongArtist = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='song_artist_map'", null
                                    ).use { it.moveToFirst() }
                                    if (hasSongArtist) {
                                        db.execSQL("INSERT OR IGNORE INTO song_artist_map SELECT * FROM old_db.song_artist_map")
                                    }

                                    val hasSongAlbum = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='song_album_map'", null
                                    ).use { it.moveToFirst() }
                                    if (hasSongAlbum) {
                                        db.execSQL("INSERT OR IGNORE INTO song_album_map SELECT * FROM old_db.song_album_map")
                                    }

                                    val hasAlbumArtist = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='album_artist_map'", null
                                    ).use { it.moveToFirst() }
                                    if (hasAlbumArtist) {
                                        db.execSQL("INSERT OR IGNORE INTO album_artist_map SELECT * FROM old_db.album_artist_map")
                                    }

                                    val hasPlaylist = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='playlist'", null
                                    ).use { it.moveToFirst() }
                                    if (hasPlaylist) {
                                        db.execSQL("INSERT OR IGNORE INTO playlist SELECT * FROM old_db.playlist")
                                    }

                                    val hasPlaylistSongMap = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='playlist_song_map'", null
                                    ).use { it.moveToFirst() }
                                    if (hasPlaylistSongMap) {
                                        db.execSQL("INSERT OR IGNORE INTO playlist_song_map SELECT * FROM old_db.playlist_song_map")
                                    }

                                    val hasOldEvent = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='event'", null
                                    ).use { it.moveToFirst() }
                                    if (hasOldEvent) {
                                        db.execSQL("""
                                            INSERT INTO event (songId, timestamp, playTime)
                                            SELECT o.songId, o.timestamp, o.playTime
                                            FROM old_db.event o
                                            WHERE NOT EXISTS (
                                                SELECT 1 FROM event e
                                                WHERE e.songId = o.songId AND e.timestamp = o.timestamp
                                            )
                                        """.trimIndent())
                                    }

                                    val hasSearch = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='search_history'", null
                                    ).use { it.moveToFirst() }
                                    if (hasSearch) {
                                        db.execSQL("""
                                            INSERT INTO search_history (query)
                                            SELECT o.query FROM old_db.search_history o
                                            WHERE NOT EXISTS (
                                                SELECT 1 FROM search_history s WHERE s.query = o.query
                                            )
                                        """.trimIndent())
                                    }

                                    val hasLyrics = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='lyrics'", null
                                    ).use { it.moveToFirst() }
                                    if (hasLyrics) {
                                        db.execSQL("INSERT OR IGNORE INTO lyrics SELECT * FROM old_db.lyrics")
                                    }

                                    val hasFormat = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='format'", null
                                    ).use { it.moveToFirst() }
                                    if (hasFormat) {
                                        db.execSQL("INSERT OR IGNORE INTO format SELECT * FROM old_db.format")
                                    }

                                    val hasSpeedDial = db.rawQuery(
                                        "SELECT name FROM old_db.sqlite_master WHERE type='table' AND name='speed_dial_item'", null
                                    ).use { it.moveToFirst() }
                                    if (hasSpeedDial) {
                                        db.execSQL("INSERT OR IGNORE INTO speed_dial_item SELECT * FROM old_db.speed_dial_item")
                                    }

                                    db.setTransactionSuccessful()
                                    Timber.tag("MusicDatabase").i("Non-destructively merged legacy mochy.db into $targetDbName")
                                } finally {
                                    db.endTransaction()
                                    db.execSQL("PRAGMA foreign_keys = ON")
                                }
                            } finally {
                                runCatching { db.execSQL("DETACH DATABASE old_db") }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Timber.tag("MusicDatabase").e(e, "Error during SQL attach merge, falling back to manual merge")
                    runManualFallbackMerge(oldDb, newDb)
                }

                prefs.edit().putBoolean("legacy_db_merged_v2", true).apply()
            } catch (e: Exception) {
                Timber.tag("MusicDatabase").e(e, "Failed to migrate legacy database")
            }
        }

        private fun runManualFallbackMerge(oldDb: java.io.File, newDb: java.io.File) {
            runCatching {
                SQLiteDatabase.openDatabase(oldDb.path, null, SQLiteDatabase.OPEN_READONLY).use { old ->
                    SQLiteDatabase.openDatabase(newDb.path, null, SQLiteDatabase.OPEN_READWRITE).use { new ->
                        new.beginTransaction()
                        try {
                            old.rawQuery("SELECT * FROM song", null).use { c ->
                                val cols = c.columnNames
                                val placeholders = cols.joinToString(",") { "?" }
                                val sql = "INSERT OR IGNORE INTO song (${cols.joinToString(",")}) VALUES ($placeholders)"
                                val stmt = new.compileStatement(sql)
                                while (c.moveToNext()) {
                                    for (i in cols.indices) {
                                        when (c.getType(i)) {
                                            Cursor.FIELD_TYPE_NULL -> stmt.bindNull(i + 1)
                                            Cursor.FIELD_TYPE_INTEGER -> stmt.bindLong(i + 1, c.getLong(i))
                                            Cursor.FIELD_TYPE_FLOAT -> stmt.bindDouble(i + 1, c.getDouble(i))
                                            Cursor.FIELD_TYPE_STRING -> stmt.bindString(i + 1, c.getString(i))
                                            Cursor.FIELD_TYPE_BLOB -> stmt.bindBlob(i + 1, c.getBlob(i))
                                        }
                                    }
                                    stmt.executeInsert()
                                }
                            }

                            old.rawQuery("SELECT songId, timestamp, playTime FROM event", null).use { c ->
                                val stmt = new.compileStatement(
                                    "INSERT INTO event (songId, timestamp, playTime) SELECT ?, ?, ? " +
                                    "WHERE NOT EXISTS (SELECT 1 FROM event WHERE songId = ? AND timestamp = ?)"
                                )
                                while (c.moveToNext()) {
                                    val songId = c.getString(0)
                                    val timestamp = c.getLong(1)
                                    val playTime = c.getLong(2)
                                    stmt.bindString(1, songId)
                                    stmt.bindLong(2, timestamp)
                                    stmt.bindLong(3, playTime)
                                    stmt.bindString(4, songId)
                                    stmt.bindLong(5, timestamp)
                                    stmt.executeInsert()
                                }
                            }
                            new.setTransactionSuccessful()
                            Timber.tag("MusicDatabase").i("Fallback manual merge completed successfully")
                        } finally {
                            new.endTransaction()
                        }
                    }
                }
            }.onFailure {
                Timber.tag("MusicDatabase").e(it, "Manual fallback merge also failed")
            }
        }

        fun newInstance(context: Context): MusicDatabase {
            migrateLegacyDatabase(context)
            return MusicDatabase(
                delegate =
                Room
                    .databaseBuilder(context, InternalDatabase::class.java, DB_NAME)
                    .addMigrations(*AllMigrations)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                    .setTransactionExecutor(java.util.concurrent.Executors.newFixedThreadPool(4))
                    .setQueryExecutor(java.util.concurrent.Executors.newFixedThreadPool(4))
                    .addCallback(object : RoomDatabase.Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            try {
                                db.execSQL("PRAGMA busy_timeout = 60000")
                                db.execSQL("PRAGMA cache_size = -16000")
                                db.execSQL("PRAGMA wal_autocheckpoint = 1000")
                                db.execSQL("PRAGMA synchronous = NORMAL")
                            } catch (e: Exception) {
                                Timber.tag("MusicDatabase").e(e, "Failed to set PRAGMA settings")
                            }
                        }
                    })
                    .build(),
            )
        }
    }
}

/**
 * Every hand-written migration, for every place the database is built (here and the Hilt module).
 * The app opens it through the Hilt module; when that copy of the list fell behind this one, an
 * upgrade found no path to the new version and `fallbackToDestructiveMigration` emptied the whole
 * library. Add new migrations here and nowhere else.
 */
val AllMigrations: Array<Migration>
    get() = arrayOf(
        MIGRATION_1_2,
        MIGRATION_21_24,
        MIGRATION_22_24,
        MIGRATION_24_25,
        MIGRATION_35_36,
        MIGRATION_36_37,
        MIGRATION_37_38,
        MIGRATION_38_39,
        MIGRATION_39_40,
        MIGRATION_40_41,
        MIGRATION_41_42,
        MIGRATION_42_43,
        MIGRATION_43_44,
        MIGRATION_44_45,
        MIGRATION_45_46,
        MIGRATION_46_47,
        MIGRATION_47_48,
    )

val MIGRATION_1_2 =
    object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            data class OldSongEntity(
                val id: String,
                val title: String,
                val duration: Int = -1,
                val thumbnailUrl: String? = null,
                val albumId: String? = null,
                val albumName: String? = null,
                val liked: Boolean = false,
                val totalPlayTime: Long = 0,
                val downloadState: Int = 0,
                val createDate: LocalDateTime = LocalDateTime.now(),
                val modifyDate: LocalDateTime = LocalDateTime.now(),
            )

            val converters = Converters()
            val artistMap = mutableMapOf<Int, String>()
            val artists = mutableListOf<ArtistEntity>()
            db.query("SELECT * FROM artist".toSQLiteQuery()).use { cursor ->
                while (cursor.moveToNext()) {
                    val oldId = cursor.getInt(0)
                    val newId = ArtistEntity.generateArtistId()
                    artistMap[oldId] = newId
                    artists.add(
                        ArtistEntity(
                            id = newId,
                            name = cursor.getString(1),
                        ),
                    )
                }
            }

            val playlistMap = mutableMapOf<Int, String>()
            val playlists = mutableListOf<PlaylistEntity>()
            db.query("SELECT * FROM playlist".toSQLiteQuery()).use { cursor ->
                while (cursor.moveToNext()) {
                    val oldId = cursor.getInt(0)
                    val newId = PlaylistEntity.generatePlaylistId()
                    playlistMap[oldId] = newId
                    playlists.add(
                        PlaylistEntity(
                            id = newId,
                            name = cursor.getString(1),
                        ),
                    )
                }
            }
            val playlistSongMaps = mutableListOf<PlaylistSongMap>()
            db.query("SELECT * FROM playlist_song".toSQLiteQuery()).use { cursor ->
                while (cursor.moveToNext()) {
                    playlistSongMaps.add(
                        PlaylistSongMap(
                            playlistId = playlistMap[cursor.getInt(1)]!!,
                            songId = cursor.getString(2),
                            position = cursor.getInt(3),
                        ),
                    )
                }
            }
            playlistSongMaps.sortBy { it.position }
            val playlistSongCount = mutableMapOf<String, Int>()
            playlistSongMaps.map { map ->
                if (map.playlistId !in playlistSongCount) playlistSongCount[map.playlistId] = 0
                map.copy(position = playlistSongCount[map.playlistId]!!).also {
                    playlistSongCount[map.playlistId] = playlistSongCount[map.playlistId]!! + 1
                }
            }
            val songs = mutableListOf<OldSongEntity>()
            val songArtistMaps = mutableListOf<SongArtistMap>()
            db.query("SELECT * FROM song".toSQLiteQuery()).use { cursor ->
                while (cursor.moveToNext()) {
                    val songId = cursor.getString(0)
                    songs.add(
                        OldSongEntity(
                            id = songId,
                            title = cursor.getString(1),
                            duration = cursor.getInt(3),
                            liked = cursor.getInt(4) == 1,
                            createDate = Instant.ofEpochMilli(Date(cursor.getLong(8)).time)
                                .atZone(ZoneOffset.UTC).toLocalDateTime(),
                            modifyDate = Instant.ofEpochMilli(Date(cursor.getLong(9)).time)
                                .atZone(ZoneOffset.UTC).toLocalDateTime(),
                        ),
                    )
                    songArtistMaps.add(
                        SongArtistMap(
                            songId = songId,
                            artistId = artistMap[cursor.getInt(2)]!!,
                            position = 0,
                        ),
                    )
                }
            }
            db.execSQL("DROP TABLE IF EXISTS song")
            db.execSQL("DROP TABLE IF EXISTS artist")
            db.execSQL("DROP TABLE IF EXISTS playlist")
            db.execSQL("DROP TABLE IF EXISTS playlist_song")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `song` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `duration` INTEGER NOT NULL, `thumbnailUrl` TEXT, `albumId` TEXT, `albumName` TEXT, `liked` INTEGER NOT NULL, `totalPlayTime` INTEGER NOT NULL, `isTrash` INTEGER NOT NULL, `download_state` INTEGER NOT NULL, `create_date` INTEGER NOT NULL, `modify_date` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `artist` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `thumbnailUrl` TEXT, `bannerUrl` TEXT, `description` TEXT, `createDate` INTEGER NOT NULL, `lastUpdateTime` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `album` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `year` INTEGER, `thumbnailUrl` TEXT, `songCount` INTEGER NOT NULL, `duration` INTEGER NOT NULL, `createDate` INTEGER NOT NULL, `lastUpdateTime` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `playlist` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `author` TEXT, `authorId` TEXT, `year` INTEGER, `thumbnailUrl` TEXT, `createDate` INTEGER NOT NULL, `lastUpdateTime` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `song_artist_map` (`songId` TEXT NOT NULL, `artistId` TEXT NOT NULL, `position` INTEGER NOT NULL, PRIMARY KEY(`songId`, `artistId`), FOREIGN KEY(`songId`) REFERENCES `song`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`artistId`) REFERENCES `artist`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_artist_map_songId` ON `song_artist_map` (`songId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_artist_map_artistId` ON `song_artist_map` (`artistId`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `song_album_map` (`songId` TEXT NOT NULL, `albumId` TEXT NOT NULL, `index` INTEGER, PRIMARY KEY(`songId`, `albumId`), FOREIGN KEY(`songId`) REFERENCES `song`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`albumId`) REFERENCES `album`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_album_map_songId` ON `song_album_map` (`songId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_album_map_albumId` ON `song_album_map` (`albumId`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `album_artist_map` (`albumId` TEXT NOT NULL, `artistId` TEXT NOT NULL, `order` INTEGER NOT NULL, PRIMARY KEY(`albumId`, `artistId`), FOREIGN KEY(`albumId`) REFERENCES `album`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`artistId`) REFERENCES `artist`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_album_artist_map_albumId` ON `album_artist_map` (`albumId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_album_artist_map_artistId` ON `album_artist_map` (`artistId`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `playlist_song_map` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlistId` TEXT NOT NULL, `songId` TEXT NOT NULL, `position` INTEGER NOT NULL, FOREIGN KEY(`playlistId`) REFERENCES `playlist`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`songId`) REFERENCES `song`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_song_map_playlistId` ON `playlist_song_map` (`playlistId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_song_map_songId` ON `playlist_song_map` (`songId`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `download` (`id` INTEGER NOT NULL, `songId` TEXT NOT NULL, PRIMARY KEY(`id`))")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `search_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `query` TEXT NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_search_history_query` ON `search_history` (`query`)")
            db.execSQL("CREATE VIEW `sorted_song_artist_map` AS SELECT * FROM song_artist_map ORDER BY position")
            db.execSQL(
                "CREATE VIEW `playlist_song_map_preview` AS SELECT * FROM playlist_song_map WHERE position <= 3 ORDER BY position",
            )
            artists.forEach { artist ->
                db.insert(
                    "artist",
                    SQLiteDatabase.CONFLICT_ABORT,
                    contentValuesOf(
                        "id" to artist.id,
                        "name" to artist.name,
                        "createDate" to converters.dateToTimestamp(artist.lastUpdateTime),
                        "lastUpdateTime" to converters.dateToTimestamp(artist.lastUpdateTime),
                    ),
                )
            }
            songs.forEach { song ->
                db.insert(
                    "song",
                    SQLiteDatabase.CONFLICT_ABORT,
                    contentValuesOf(
                        "id" to song.id,
                        "title" to song.title,
                        "duration" to song.duration,
                        "liked" to song.liked,
                        "totalPlayTime" to song.totalPlayTime,
                        "isTrash" to false,
                        "download_state" to song.downloadState,
                        "create_date" to converters.dateToTimestamp(song.createDate),
                        "modify_date" to converters.dateToTimestamp(song.modifyDate),
                    ),
                )
            }
            songArtistMaps.forEach { songArtistMap ->
                db.insert(
                    "song_artist_map",
                    SQLiteDatabase.CONFLICT_ABORT,
                    contentValuesOf(
                        "songId" to songArtistMap.songId,
                        "artistId" to songArtistMap.artistId,
                        "position" to songArtistMap.position,
                    ),
                )
            }
            playlists.forEach { playlist ->
                db.insert(
                    "playlist",
                    SQLiteDatabase.CONFLICT_ABORT,
                    contentValuesOf(
                        "id" to playlist.id,
                        "name" to playlist.name,
                        "createDate" to converters.dateToTimestamp(LocalDateTime.now()),
                        "lastUpdateTime" to converters.dateToTimestamp(LocalDateTime.now()),
                    ),
                )
            }
            playlistSongMaps.forEach { playlistSongMap ->
                db.insert(
                    "playlist_song_map",
                    SQLiteDatabase.CONFLICT_ABORT,
                    contentValuesOf(
                        "playlistId" to playlistSongMap.playlistId,
                        "songId" to playlistSongMap.songId,
                        "position" to playlistSongMap.position,
                    ),
                )
            }
        }
    }

val MIGRATION_21_24 =
    object : Migration(21, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {

            try {
                db.execSQL("ALTER TABLE song ADD COLUMN libraryAddToken TEXT DEFAULT ''")
            } catch (e: Exception) {
                Timber.tag("Migration").w("Column libraryAddToken may already exist")
            }
            try {
                db.execSQL("ALTER TABLE song ADD COLUMN libraryRemoveToken TEXT DEFAULT ''")
            } catch (e: Exception) {
                Timber.tag("Migration").w("Column libraryRemoveToken may already exist")
            }
            try {
                db.execSQL("ALTER TABLE song ADD COLUMN romanizeLyrics INTEGER NOT NULL DEFAULT 1")
            } catch (e: Exception) {
                Timber.tag("Migration").w("Column romanizeLyrics may already exist")
            }
            try {
                db.execSQL("ALTER TABLE song ADD COLUMN isDownloaded INTEGER NOT NULL DEFAULT 0")
            } catch (e: Exception) {
                Timber.tag("Migration").w("Column isDownloaded may already exist")
            }

            var hasIsUploaded = false
            db.query("PRAGMA table_info('song')").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    val colName = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                    if (colName == "isUploaded") {
                        hasIsUploaded = true
                        break
                    }
                }
            }

            if (!hasIsUploaded) {
                db.execSQL("ALTER TABLE `song` ADD COLUMN `isUploaded` INTEGER NOT NULL DEFAULT 0")
            }
        }
    }

val MIGRATION_22_24 =
    object : Migration(22, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {

            var hasIsUploaded = false
            db.query("PRAGMA table_info('song')").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    val colName = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                    if (colName == "isUploaded") {
                        hasIsUploaded = true
                        break
                    }
                }
            }

            if (!hasIsUploaded) {
                db.execSQL("ALTER TABLE `song` ADD COLUMN `isUploaded` INTEGER NOT NULL DEFAULT 0")
            }
        }
    }

@DeleteColumn.Entries(
    DeleteColumn(tableName = "song", columnName = "isTrash"),
    DeleteColumn(tableName = "playlist", columnName = "author"),
    DeleteColumn(tableName = "playlist", columnName = "authorId"),
    DeleteColumn(tableName = "playlist", columnName = "year"),
    DeleteColumn(tableName = "playlist", columnName = "thumbnailUrl"),
    DeleteColumn(tableName = "playlist", columnName = "createDate"),
    DeleteColumn(tableName = "playlist", columnName = "lastUpdateTime"),
)
@RenameColumn.Entries(
    RenameColumn(
        tableName = "song",
        fromColumnName = "download_state",
        toColumnName = "downloadState"
    ),
    RenameColumn(tableName = "song", fromColumnName = "create_date", toColumnName = "createDate"),
    RenameColumn(tableName = "song", fromColumnName = "modify_date", toColumnName = "modifyDate"),
)
class Migration5To6 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.query("SELECT id FROM playlist WHERE id NOT LIKE 'LP%'").use { cursor ->
            while (cursor.moveToNext()) {
                db.execSQL(
                    "UPDATE playlist SET browseId = '${cursor.getString(0)}' WHERE id = '${cursor.getString(0)}'"
                )
            }
        }
    }
}

class Migration6To7 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.query("SELECT id, createDate FROM song").use { cursor ->
            while (cursor.moveToNext()) {
                db.execSQL(
                    "UPDATE song SET inLibrary = ${cursor.getLong(1)} WHERE id = '${cursor.getString(0)}'"
                )
            }
        }
    }
}

@DeleteColumn.Entries(
    DeleteColumn(tableName = "song", columnName = "createDate"),
    DeleteColumn(tableName = "song", columnName = "modifyDate"),
)
class Migration7To8 : AutoMigrationSpec

@DeleteTable.Entries(
    DeleteTable(tableName = "download"),
)
class Migration9To10 : AutoMigrationSpec

@DeleteColumn.Entries(
    DeleteColumn(tableName = "song", columnName = "downloadState"),
    DeleteColumn(tableName = "artist", columnName = "bannerUrl"),
    DeleteColumn(tableName = "artist", columnName = "description"),
    DeleteColumn(tableName = "artist", columnName = "createDate"),
)
class Migration10To11 : AutoMigrationSpec

@DeleteColumn.Entries(
    DeleteColumn(tableName = "album", columnName = "createDate"),
)
class Migration11To12 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE album SET bookmarkedAt = lastUpdateTime")
        db.query("SELECT DISTINCT albumId, albumName FROM song").use { cursor ->
            while (cursor.moveToNext()) {
                val albumId = cursor.getString(0)
                val albumName = cursor.getString(1)
                db.insert(
                    table = "album",
                    conflictAlgorithm = SQLiteDatabase.CONFLICT_IGNORE,
                    values =
                    contentValuesOf(
                        "id" to albumId,
                        "title" to albumName,
                        "songCount" to 0,
                        "duration" to 0,
                        "lastUpdateTime" to 0,
                    ),
                )
            }
        }
        db.query("CREATE INDEX IF NOT EXISTS `index_song_albumId` ON `song` (`albumId`)")
    }
}

class Migration12To13 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
    }
}

class Migration13To14 : AutoMigrationSpec {
    @SuppressLint("Range")
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE playlist SET createdAt = '${Converters().dateToTimestamp(LocalDateTime.now())}'")
        db.execSQL(
            "UPDATE playlist SET lastUpdateTime = '${Converters().dateToTimestamp(LocalDateTime.now())}'"
        )
    }
}

@DeleteColumn.Entries(
    DeleteColumn(tableName = "song", columnName = "isLocal"),
    DeleteColumn(tableName = "song", columnName = "localPath"),
    DeleteColumn(tableName = "artist", columnName = "isLocal"),
    DeleteColumn(tableName = "playlist", columnName = "isLocal"),
)
class Migration16To17 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE playlist SET bookmarkedAt = lastUpdateTime")
        db.execSQL("UPDATE playlist SET isEditable = 1 WHERE browseId IS NOT NULL")
    }
}

class Migration18To19 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE song SET explicit = 0 WHERE explicit IS NULL")
    }
}

class Migration19To20 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE song SET explicit = 0 WHERE explicit IS NULL")
    }
}

@DeleteColumn.Entries(
    DeleteColumn(
        tableName = "song",
        columnName = "artistName"
    )
)
class Migration20To21 : AutoMigrationSpec

class Migration21To22 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        try {
            db.execSQL("ALTER TABLE song ADD COLUMN libraryAddToken TEXT DEFAULT ''")
        } catch (e: Exception) {
            Timber.tag("Migration21To22").w(e, "Column may already exist")
        }
        try {
            db.execSQL("ALTER TABLE song ADD COLUMN libraryRemoveToken TEXT DEFAULT ''")
        } catch (e: Exception) {
            Timber.tag("Migration21To22").w(e, "Column may already exist")
        }
        try {
            db.execSQL("ALTER TABLE song ADD COLUMN romanizeLyrics INTEGER NOT NULL DEFAULT 1")
        } catch (e: Exception) {
            Timber.tag("Migration21To22").w(e, "Column may already exist")
        }
        try {
            db.execSQL("ALTER TABLE song ADD COLUMN isDownloaded INTEGER NOT NULL DEFAULT 0")
        } catch (e: Exception) {
            Timber.tag("Migration21To22").w(e, "Column may already exist")
        }
    }
}

class Migration22To23 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {

    }
}

class Migration23To24: AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        var hasIsUploaded = false
        db.query("PRAGMA table_info('song')").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                val colName = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                if (colName == "isUploaded") {
                    hasIsUploaded = true
                    break
                }
            }
        }

        if (!hasIsUploaded) {
            db.execSQL("ALTER TABLE `song` ADD COLUMN `isUploaded` INTEGER NOT NULL DEFAULT 0")
        }
    }
}

val MIGRATION_24_25 =
    object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {

            var columnExists = false
            db.query("PRAGMA table_info(format)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIndex) == "perceptualLoudnessDb") {
                        columnExists = true
                        break
                    }
                }
            }

            if (!columnExists) {

                db.execSQL("ALTER TABLE format ADD COLUMN perceptualLoudnessDb REAL DEFAULT NULL")
            }
        }
    }

class Migration29To30 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {

        var hasIsVideo = false
        db.query("PRAGMA table_info('song')").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                val colName = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                if (colName == "isVideo") {
                    hasIsVideo = true
                    break
                }
            }
        }
        if (!hasIsVideo) {
            db.execSQL("ALTER TABLE song ADD COLUMN isVideo INTEGER NOT NULL DEFAULT 0")
        }

        var hasProvider = false
        db.query("PRAGMA table_info('lyrics')").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                val colName = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                if (colName == "provider") {
                    hasProvider = true
                    break
                }
            }
        }
        if (!hasProvider) {
            db.execSQL("ALTER TABLE lyrics ADD COLUMN provider TEXT NOT NULL DEFAULT 'Unknown'")
        }
    }
}

val MIGRATION_35_36 =
    object : Migration(35, 36) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `playlist_event` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlistId` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, FOREIGN KEY(`playlistId`) REFERENCES `playlist`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_event_playlistId` ON `playlist_event` (`playlistId`)")
        }
    }

val MIGRATION_36_37 =
    object : Migration(36, 37) {
        override fun migrate(db: SupportSQLiteDatabase) {

            var columnExists = false
            db.query("PRAGMA table_info(song)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIndex) == "localUri") {
                        columnExists = true
                        break
                    }
                }
            }
            if (!columnExists) {
                db.execSQL("ALTER TABLE song ADD COLUMN localUri TEXT DEFAULT NULL")
            }
        }
    }

val MIGRATION_37_38 =
    object : Migration(37, 38) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Guarded like the migrations before it: a device that already has the column (a build
            // from another branch) must not fail the upgrade and fall into the destructive reset.
            var columnExists = false
            db.query("PRAGMA table_info(playlist)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIndex) == "description") {
                        columnExists = true
                        break
                    }
                }
            }
            if (!columnExists) {
                db.execSQL("ALTER TABLE playlist ADD COLUMN description TEXT DEFAULT NULL")
            }
        }
    }

val MIGRATION_38_39 =
    object : Migration(38, 39) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // IF NOT EXISTS, like the playlist_event migration: a device that already has the
            // table must not fail the upgrade into the destructive reset.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `imported_song` (`songId` TEXT NOT NULL, `source` TEXT NOT NULL, `importedAt` INTEGER NOT NULL, PRIMARY KEY(`songId`, `source`))",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_imported_song_source` ON `imported_song` (`source`)")
        }
    }

val MIGRATION_39_40 =
    object : Migration(39, 40) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // IF NOT EXISTS for the same reason as 38 -> 39: a device that already has the tables
            // must not fail the upgrade and fall into the destructive reset.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `import_session` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `source` TEXT NOT NULL, `startedAt` INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `import_session_song` (`sessionId` INTEGER NOT NULL, `songId` TEXT NOT NULL, `addedToLibrary` INTEGER NOT NULL, `liked` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, `songId`))",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_session_song_songId` ON `import_session_song` (`songId`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `imported_playlist` (`playlistId` TEXT NOT NULL, `source` TEXT NOT NULL, `sessionId` INTEGER, `importedAt` INTEGER NOT NULL, PRIMARY KEY(`playlistId`))",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_imported_playlist_source` ON `imported_playlist` (`source`)")

            // Imports made before sessions existed become one session per service, so "Delete
            // Spotify imports" still reaches them. What each one changed wasn't recorded, so the
            // best guess is used: the import put its songs in the library, and a liked one was
            // liked by it. That is also how Liked songs already groups them.
            db.execSQL(
                "INSERT INTO `import_session` (`source`, `startedAt`) " +
                    "SELECT `source`, MIN(`importedAt`) FROM `imported_song` " +
                    "WHERE `source` NOT IN (SELECT `source` FROM `import_session`) GROUP BY `source`",
            )
            db.execSQL(
                "INSERT OR IGNORE INTO `import_session_song` (`sessionId`, `songId`, `addedToLibrary`, `liked`) " +
                    "SELECT `import_session`.`id`, `imported_song`.`songId`, " +
                    "CASE WHEN `song`.`inLibrary` IS NOT NULL THEN 1 ELSE 0 END, " +
                    "CASE WHEN `song`.`liked` THEN 1 ELSE 0 END " +
                    "FROM `imported_song` " +
                    "JOIN `import_session` ON `import_session`.`source` = `imported_song`.`source` " +
                    "JOIN `song` ON `song`.`id` = `imported_song`.`songId`",
            )
            // A playlist counts as imported when every song in it came from that one service and
            // its cover is the service's own picture (or none). Playlists made in the app get a
            // generated cover saved on the phone, so they never match.
            db.execSQL(
                "INSERT OR IGNORE INTO `imported_playlist` (`playlistId`, `source`, `sessionId`, `importedAt`) " +
                    "SELECT `m`.`playlistId`, `i`.`source`, `s`.`id`, `s`.`startedAt` " +
                    "FROM `playlist_song_map` AS `m` " +
                    "JOIN `imported_song` AS `i` ON `i`.`songId` = `m`.`songId` " +
                    "JOIN `playlist` AS `p` ON `p`.`id` = `m`.`playlistId` " +
                    "JOIN `import_session` AS `s` ON `s`.`source` = `i`.`source` " +
                    "WHERE `p`.`isEditable` AND (`p`.`thumbnailUrl` IS NULL OR `p`.`thumbnailUrl` LIKE 'http%') " +
                    "GROUP BY `m`.`playlistId`, `i`.`source` " +
                    "HAVING COUNT(DISTINCT `m`.`songId`) = " +
                    "(SELECT COUNT(DISTINCT `songId`) FROM `playlist_song_map` WHERE `playlistId` = `m`.`playlistId`)",
            )
        }
    }

val MIGRATION_40_41 =
    object : Migration(40, 41) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Where each imported playlist lives on its service, for Re-sync. Columns are checked
            // first, the way the tables above use IF NOT EXISTS: adding one that's already there
            // fails the upgrade, and a failed upgrade falls into the destructive reset.
            val columns = db.query("PRAGMA table_info(`imported_playlist`)").use { cursor ->
                val name = cursor.getColumnIndex("name")
                buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
            }
            if ("remoteId" !in columns) db.execSQL("ALTER TABLE `imported_playlist` ADD COLUMN `remoteId` TEXT")
            if ("remoteUrl" !in columns) db.execSQL("ALTER TABLE `imported_playlist` ADD COLUMN `remoteUrl` TEXT")
            if ("lastSyncedAt" !in columns) db.execSQL("ALTER TABLE `imported_playlist` ADD COLUMN `lastSyncedAt` INTEGER")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `imported_playlist_track` (`playlistId` TEXT NOT NULL, `trackKey` TEXT NOT NULL, PRIMARY KEY(`playlistId`, `trackKey`))",
            )
        }
    }

val MIGRATION_41_42 =
    object : Migration(41, 42) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // checked first like 40 -> 41, adding a column that's already there fails into the destructive reset
            val columns = db.query("PRAGMA table_info(`song`)").use { cursor ->
                val name = cursor.getColumnIndex("name")
                buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
            }
            if ("addedByLike" !in columns) db.execSQL("ALTER TABLE `song` ADD COLUMN `addedByLike` INTEGER NOT NULL DEFAULT 0")
            // best guess for songs already in: a like put it in when both dates match, or youtube sync brought the like, and imports or files never count
            db.execSQL(
                "UPDATE `song` SET `addedByLike` = 1 " +
                    "WHERE `inLibrary` IS NOT NULL AND `liked` AND NOT `isLocal` " +
                    "AND `id` NOT IN (SELECT `songId` FROM `imported_song` WHERE `source` != 'youtube_music') " +
                    "AND (`likedDate` IS NULL OR ABS(`likedDate` - `inLibrary`) < 5000 " +
                    "OR `id` IN (SELECT `songId` FROM `imported_song` WHERE `source` = 'youtube_music'))",
            )
        }
    }

val MIGRATION_42_43 =
    object : Migration(42, 43) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // the song edit sheet's hand edits, kept apart from the song so a refetch can't wash them out
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `song_edit` (`songId` TEXT NOT NULL, `title` TEXT, `artists` TEXT, `album` TEXT, " +
                    "`year` INTEGER, `cover` TEXT, `videoId` TEXT, `noVideo` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`songId`))",
            )
        }
    }

val MIGRATION_43_44 =
    object : Migration(43, 44) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // local songs' genre tags for the library's Genres tab, read again for files that came in before
            db.execSQL("ALTER TABLE `song` ADD COLUMN `genre` TEXT")
        }
    }

val MIGRATION_44_45 =
    object : Migration(44, 45) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // who made an imported playlist on its service, so its page can still credit them
            db.execSQL("ALTER TABLE `imported_playlist` ADD COLUMN `authorName` TEXT")
            db.execSQL("ALTER TABLE `imported_playlist` ADD COLUMN `authorAvatarUrl` TEXT")
            db.execSQL("ALTER TABLE `imported_playlist` ADD COLUMN `authorUrl` TEXT")
        }
    }

val MIGRATION_45_46 =
    object : Migration(45, 46) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Mix It: per-playlist toggle, fallback mode for unconfigured pairs, and user-crafted transitions
            val columns = db.query("PRAGMA table_info(`playlist`)").use { cursor ->
                val name = cursor.getColumnIndex("name")
                buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
            }
            if ("mixItEnabled" !in columns) {
                db.execSQL("ALTER TABLE `playlist` ADD COLUMN `mixItEnabled` INTEGER NOT NULL DEFAULT 0")
            }
            if ("mixItFallback" !in columns) {
                db.execSQL("ALTER TABLE `playlist` ADD COLUMN `mixItFallback` TEXT")
            }
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `playlist_transition` (" +
                    "`playlistId` TEXT NOT NULL, " +
                    "`fromSongId` TEXT NOT NULL, " +
                    "`toSongId` TEXT NOT NULL, " +
                    "`outStartMs` INTEGER NOT NULL, " +
                    "`inStartMs` INTEGER NOT NULL, " +
                    "`durationMs` INTEGER NOT NULL, " +
                    "`outEffect` TEXT NOT NULL, " +
                    "`inEffect` TEXT NOT NULL, " +
                    "`outFadeStart` REAL NOT NULL, " +
                    "`outFadeEnd` REAL NOT NULL, " +
                    "`inFadeStart` REAL NOT NULL, " +
                    "`inFadeEnd` REAL NOT NULL, " +
                    "`beatMatchMode` TEXT NOT NULL, " +
                    "`snapToBeat` INTEGER NOT NULL, " +
                    "`bassSwap` INTEGER NOT NULL, " +
                    "`swapFrac` REAL NOT NULL, " +
                    "`beatNudgeMs` INTEGER NOT NULL, " +
                    "`customSpeedRatio` REAL NOT NULL, " +
                    "`presetName` TEXT, " +
                    "`updatedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`playlistId`, `fromSongId`, `toSongId`), " +
                    "FOREIGN KEY(`playlistId`) REFERENCES `playlist`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE" +
                    ")",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_transition_playlistId` ON `playlist_transition` (`playlistId`)")
        }
    }

val MIGRATION_46_47 =
    object : Migration(46, 47) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Mix It per-track voice / bass / instrument mix sliders
            val columns = db.query("PRAGMA table_info(`playlist_transition`)").use { cursor ->
                val name = cursor.getColumnIndex("name")
                buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
            }
            for (col in listOf(
                "outVoiceLevel", "outBassLevel", "outInstrumentLevel",
                "inVoiceLevel", "inBassLevel", "inInstrumentLevel",
            )) {
                if (col !in columns) {
                    db.execSQL("ALTER TABLE `playlist_transition` ADD COLUMN `$col` REAL NOT NULL DEFAULT 1.0")
                }
            }
        }
    }

val MIGRATION_47_48 =
    object : Migration(47, 48) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // when a song's lyrics lookup found nothing, so it's asked again after a week instead of never or on every play
            val columns = db.query("PRAGMA table_info(`lyrics`)").use { cursor ->
                val name = cursor.getColumnIndex("name")
                buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
            }
            if ("missedAt" !in columns) {
                db.execSQL("ALTER TABLE `lyrics` ADD COLUMN `missedAt` INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
