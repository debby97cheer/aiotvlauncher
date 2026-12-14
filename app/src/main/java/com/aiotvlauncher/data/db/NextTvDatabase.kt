package com.aiotvlauncher.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * 本地数据库：只存「集合类数据」，配置类仍留在 SharedPreferences。
 *
 * 为什么现在才引入：影视侧的数据全是「配置 + 一次几十条」，prefs 完全够用。
 * 但音乐歌单、小说书架、漫画收藏需要「分页 / 检索 / 增量更新 / 多字段排序」，
 * 用 prefs 存 JSON 会退化成「每次读全量、每次写全量」，几百条就开始卡。
 *
 * 表的设计只围绕「跨模块共用」这件事：
 * - media_item   任何模块的内容条目（影视/短剧/音乐/小说/漫画/B站）统一落这一张
 * - shelf_entry  书架/收藏/追剧（用 kind 区分，避免每个模块各建一张）
 * - play_history 视频类播放进度（影视/短剧/B站）
 * - reader_progress 阅读类进度（小说/漫画）
 * - source_config 片源/书源/漫画源/音乐插件的启用与排序（原 prefs 里的列表迁过来）
 */
@Database(
    entities = [
        MediaItemEntity::class,
        ShelfEntryEntity::class,
        PlayHistoryEntity::class,
        ReaderProgressEntity::class,
        SourceConfigEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class NextTvDatabase : RoomDatabase() {
    abstract fun mediaDao(): MediaDao
    abstract fun shelfDao(): ShelfDao
    abstract fun historyDao(): HistoryDao
    abstract fun readerDao(): ReaderDao
    abstract fun sourceDao(): SourceDao

    companion object {
        private const val NAME = "nexttv.db"

        @Volatile
        private var instance: NextTvDatabase? = null

        fun get(context: Context): NextTvDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    NextTvDatabase::class.java,
                    NAME,
                )
                    // 这是 v1，后续加字段直接给 migration；开发期允许破坏性重建
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}

/** 内容种类。新增模块时只在这里加一项，UI 按它选卡片样式与列数。 */
enum class MediaKind {
    VIDEO,  // 影视（电影/剧集）
    DRAMA,  // 短剧
    MUSIC,  // 音乐
    NOVEL,  // 小说
    COMIC,  // 漫画
    BILI,   // B站
    ACFUN,  // A站（AcFun）
    LIVE,   // 直播频道
    ;

    companion object {
        fun of(raw: String?): MediaKind =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: VIDEO
    }
}

/**
 * 统一内容条目。
 *
 * 字段刻意保持「宽而稀」：影视用 poster/backdrop/rating，音乐用 artist/album/duration，
 * 小说用 author/wordCount/chapterCount。用可空字段换「一张表容纳六个模块」，
 * 避免每个模块一条独立表之后跨模块搜索、统一书架都要写六份查询。
 */
@Entity(
    tableName = "media_item",
    indices = [Index("kind"), Index("title"), Index("sourceKey")],
)
data class MediaItemEntity(
    /** 全局唯一：`<sourceKey>:<原生 id>`，避免不同源的同名条目互相覆盖。 */
    @PrimaryKey val id: String,
    val kind: String,
    val title: String,
    val subtitle: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val description: String? = null,
    val rating: Double? = null,
    val year: String? = null,
    /** 音乐：歌手 / 小说：作者 / 漫画：作者。 */
    val author: String? = null,
    /** 音乐：专辑名。 */
    val album: String? = null,
    /** 音乐：时长毫秒。 */
    val durationMs: Long? = null,
    /** 小说：字数；漫画：页数。 */
    val sizeHint: Long? = null,
    /** 小说/漫画：章节数。 */
    val chapterCount: Int? = null,
    /** 来源标识：`cms:量子` / `tmdb` / `stremio:xxx` / `legado:xxx` / `mihon:xxx`。 */
    val sourceKey: String? = null,
    /** 源内的原始条目数据（JSON），取流/取章节时要用。 */
    val payload: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** 书架 / 收藏 / 追剧。kind 区分模块，position 供手动排序。 */
@Entity(
    tableName = "shelf_entry",
    indices = [Index(value = ["itemId"], unique = true), Index("kind"), Index("position")],
)
data class ShelfEntryEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val itemId: String,
    val kind: String,
    /** WANT（想看）/ DOING（在看）/ DONE（看完）/ FAV（收藏）。 */
    val state: String = "FAV",
    val position: Int = 0,
    val addedAt: Long = System.currentTimeMillis(),
)

/** 视频类播放进度：影视 / 短剧 / B站共用。 */
@Entity(
    tableName = "play_history",
    indices = [Index(value = ["itemId"], unique = true), Index("kind"), Index("updatedAt")],
)
data class PlayHistoryEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val itemId: String,
    val kind: String,
    val title: String,
    val poster: String? = null,
    /** 线路索引 + 线路名，续播时用来优先选同一条线。 */
    val lineIndex: Int = 0,
    val lineName: String? = null,
    val episodeIndex: Int = 0,
    val episodeName: String? = null,
    /** 播放位置毫秒。 */
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /** 看到 95% 以上算看完，续播时不必从尾巴开始。 */
    val finished: Boolean
        get() = durationMs > 0 && positionMs >= durationMs * 95 / 100
}

/** 阅读进度：小说 / 漫画共用。 */
@Entity(
    tableName = "reader_progress",
    indices = [Index(value = ["bookId"], unique = true), Index("kind"), Index("updatedAt")],
)
data class ReaderProgressEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val bookId: String,
    val kind: String,
    val title: String,
    val chapterId: String? = null,
    val chapterIndex: Int = 0,
    val chapterTitle: String? = null,
    /** 小说：段落偏移 / 字符偏移；漫画：页码。 */
    val offset: Int = 0,
    /** 小说总章节数，用于「读到 12/340」这类展示。 */
    val totalChapters: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 片源配置：把原来散在 prefs 里的「插件列表 / 书源列表 / 站点启用状态」收敛到一张表。
 * 现在只用于新模块，影视侧仍走原 prefs（避免一次性大改引入回归）。
 */
@Entity(
    tableName = "source_config",
    indices = [Index(value = ["key"], unique = true), Index("kind")],
)
data class SourceConfigEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    /** `stremio:xxx` / `legado:xxx` / `music:cookie:netease` 之类。 */
    val key: String,
    val kind: String,
    val name: String,
    val url: String? = null,
    val enabled: Boolean = true,
    val position: Int = 0,
    /** 附加配置（cookie、header、规则原文），JSON。 */
    val extra: String? = null,
    val addedAt: Long = System.currentTimeMillis(),
)

// ───────────────────────────── DAO ─────────────────────────────

@Dao
interface MediaDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: MediaItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<MediaItemEntity>)

    @Query("SELECT * FROM media_item WHERE id = :id")
    suspend fun find(id: String): MediaItemEntity?

    @Query("SELECT * FROM media_item WHERE kind = :kind ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun recent(kind: String, limit: Int = 60): List<MediaItemEntity>

    /**
     * 跨模块搜索：标题 / 副标题 / 作者 三字段 LIKE。
     * prefs 时代做不到这件事——这就是引入 DB 最直接的理由。
     */
    @Query(
        """
        SELECT * FROM media_item
        WHERE (:kind IS NULL OR kind = :kind)
          AND (title LIKE '%' || :q || '%' OR subtitle LIKE '%' || :q || '%' OR author LIKE '%' || :q || '%')
        ORDER BY updatedAt DESC LIMIT :limit
        """
    )
    suspend fun search(kind: String?, q: String, limit: Int = 60): List<MediaItemEntity>

    @Query("DELETE FROM media_item WHERE updatedAt < :before AND id NOT IN (SELECT itemId FROM shelf_entry)")
    suspend fun pruneStale(before: Long)
}

@Dao
interface ShelfDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun add(entry: ShelfEntryEntity): Long

    @Query("DELETE FROM shelf_entry WHERE itemId = :itemId")
    suspend fun remove(itemId: String)

    @Query("SELECT * FROM shelf_entry WHERE itemId = :itemId")
    suspend fun find(itemId: String): ShelfEntryEntity?

    /** 书架列表：连表取条目详情，UI 一次就能画完。 */
    @Query(
        """
        SELECT m.* FROM shelf_entry s INNER JOIN media_item m ON m.id = s.itemId
        WHERE (:kind IS NULL OR s.kind = :kind)
        ORDER BY s.position ASC, s.addedAt DESC
        """
    )
    fun observe(kind: String? = null): Flow<List<MediaItemEntity>>

    @Query("SELECT COUNT(*) FROM shelf_entry WHERE itemId = :itemId")
    suspend fun contains(itemId: String): Int
}

@Dao
interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: PlayHistoryEntity)

    @Query("SELECT * FROM play_history WHERE itemId = :itemId")
    suspend fun find(itemId: String): PlayHistoryEntity?

    @Query("SELECT * FROM play_history ORDER BY updatedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 40): Flow<List<PlayHistoryEntity>>

    @Query("SELECT * FROM play_history WHERE kind = :kind ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun recentOf(kind: String, limit: Int = 20): List<PlayHistoryEntity>

    @Query("DELETE FROM play_history WHERE itemId = :itemId")
    suspend fun remove(itemId: String)

    @Query("DELETE FROM play_history")
    suspend fun clear()
}

@Dao
interface ReaderDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ReaderProgressEntity)

    @Query("SELECT * FROM reader_progress WHERE bookId = :bookId")
    suspend fun find(bookId: String): ReaderProgressEntity?

    @Query("SELECT * FROM reader_progress WHERE kind = :kind ORDER BY updatedAt DESC LIMIT :limit")
    fun observeRecent(kind: String, limit: Int = 40): Flow<List<ReaderProgressEntity>>
}

@Dao
interface SourceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: SourceConfigEntity)

    @Update
    suspend fun update(entry: SourceConfigEntity)

    @Query("SELECT * FROM source_config WHERE kind = :kind ORDER BY position ASC, addedAt ASC")
    suspend fun list(kind: String): List<SourceConfigEntity>

    @Query("SELECT * FROM source_config WHERE key = :key")
    suspend fun find(key: String): SourceConfigEntity?

    @Query("DELETE FROM source_config WHERE key = :key")
    suspend fun remove(key: String)
}
