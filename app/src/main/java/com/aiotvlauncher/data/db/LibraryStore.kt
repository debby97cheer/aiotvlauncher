package com.aiotvlauncher.data.db

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ProviderEntry
import com.aiotvlauncher.data.tvbox.CmsApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * 数据库门面。UI 只跟这一层打交道，不直接碰 DAO 与 Entity。
 *
 * 设计上保持「写不阻塞、读可订阅」：
 * - 写：`suspend`，内部切 IO，调用方不需要关心线程
 * - 读：列表走 `Flow` 订阅（书架/历史会自动刷新），单条走 `suspend`
 *
 * 所有方法都对异常做了兜底：数据库坏了不能让播放挂掉，
 * 失败时退化成「无历史 / 无收藏」，而不是抛到 UI。
 */
object LibraryStore {

    private const val TAG = "LibraryStore"
    private const val HISTORY_LIMIT = 200

    @Volatile
    private var db: NextTvDatabase? = null

    fun init(context: Context) {
        if (db != null) return
        db = runCatching { NextTvDatabase.get(context) }
            .onFailure { Log.e(TAG, "数据库初始化失败：${it.message}") }
            .getOrNull()
    }

    fun ready(): Boolean = db != null
    private fun dao(): NextTvDatabase? = db

    // ───────────────────── 账号作用域 ─────────────────────
    // 游客与各本地账号共用一套表，用 itemId 前缀区分。
    // 为什么用前缀而不是多库：切换账号只需改一个字符串，不用关库重开；
    // 读取时过滤前缀即可，收藏/进度/阅读进度都走同一条规则。

    /** 当前作用域：`guest` 或账号 id。由 AccountStore 维护。 */
    @Volatile
    var userScope: String = "guest"

    private fun scoped(id: String): String = "$userScope|$id"

    private fun unscoped(id: String): String =
        if (id.contains('|')) id.substringAfter('|') else id

    /** 把游客数据整体搬到某个账号下（只搬一次，由上层保证）。 */
    suspend fun migrateScope(from: String, to: String) = withContext(Dispatchers.IO) {
        runCatching {
            val helper = dao()?.openHelper?.writableDatabase ?: return@runCatching
            val fromPrefix = "$from|"
            val toPrefix = "$to|"
            // 逐条改前缀：itemId / bookId 是主键，改名即迁移，字段不丢
            helper.execSQL(
                "UPDATE OR REPLACE shelf_entry SET itemId = ? || substr(itemId, ?) WHERE itemId LIKE ?",
                arrayOf(toPrefix, fromPrefix.length + 1, "$fromPrefix%"),
            )
            helper.execSQL(
                "UPDATE OR REPLACE play_history SET itemId = ? || substr(itemId, ?) WHERE itemId LIKE ?",
                arrayOf(toPrefix, fromPrefix.length + 1, "$fromPrefix%"),
            )
            helper.execSQL(
                "UPDATE OR REPLACE reader_progress SET bookId = ? || substr(bookId, ?) WHERE bookId LIKE ?",
                arrayOf(toPrefix, fromPrefix.length + 1, "$fromPrefix%"),
            )
            Log.i(TAG, "已把 $from 的数据并入 $to")
        }.onFailure { Log.w(TAG, "迁移账号数据失败：${it.message}") }
    }

    // ───────────────────── 内容条目 ─────────────────────

    /** 把采集站条目落库（进详情页时调用一次即可）。 */
    suspend fun saveCms(item: CmsApi.Item, kind: MediaKind = MediaKind.VIDEO) {
        val key = "cms:${item.id}"
        upsert(
            MediaItemEntity(
                id = key,
                kind = kind.name,
                title = item.name,
                subtitle = item.typeName,
                poster = item.pic,
                backdrop = item.backdrop,
                description = item.desc,
                rating = item.rating,
                year = item.year,
                author = item.director,
                sourceKey = "cms",
                payload = item.id,
            )
        )
    }

    private val providerGson = com.google.gson.Gson()

    /** 扩展源 / 脚本源收藏统一主键，区分不同扩展下相同条目 id。 */
    fun providerKey(providerKey: String, entryId: String): String = "prov:$providerKey::$entryId"

    /** 把 ProviderEntry 全字段序列化进 MediaItemEntity.payload，打开收藏时无损还原。 */
    fun encodeProviderEntry(entry: ProviderEntry): String = providerGson.toJson(entry)

    /** 反序列化 payload 为 ProviderEntry；兼容老版本纯文本 payload。 */
    fun decodeProviderEntry(payload: String?): ProviderEntry? {
        val raw = payload?.trim().orEmpty()
        if (raw.isEmpty() || !raw.startsWith("{")) return null
        return runCatching { providerGson.fromJson(raw, ProviderEntry::class.java) }.getOrNull()
    }

    /** 保存扩展源 / 脚本源条目（Aniyomi / CloudStream / Zangetsu / WeBox / Spider / Stremio / 飞牛）。 */
    suspend fun saveProviderEntry(
        providerKey: String,
        entry: ProviderEntry,
        providerLabel: String? = null,
    ): String {
        val key = providerKey(providerKey, entry.id)
        upsert(
            MediaItemEntity(
                id = key,
                kind = entry.kind.name,
                title = entry.title,
                subtitle = entry.subtitle ?: providerLabel,
                poster = entry.poster,
                backdrop = entry.backdrop,
                description = entry.desc,
                rating = entry.rating,
                year = entry.year,
                author = entry.author,
                sourceKey = "prov:$providerKey",
                payload = encodeProviderEntry(entry),
            )
        )
        return key
    }

    /** 把收藏表里的扩展源条目还原为 (providerKey, ProviderEntry)；非扩展源条目返回 null。 */
    fun toProviderRef(item: MediaItemEntity): Pair<String, ProviderEntry>? {
        val srcKey = item.sourceKey.orEmpty()
        if (!item.id.startsWith("prov:") && !srcKey.startsWith("prov:")) return null
        val provKey = when {
            srcKey.startsWith("prov:") -> srcKey.removePrefix("prov:")
            item.id.startsWith("prov:") -> item.id.removePrefix("prov:").substringBefore("::")
            else -> ""
        }
        if (provKey.isBlank()) return null
        val decoded = decodeProviderEntry(item.payload)
        if (decoded != null) return provKey to decoded
        val fallbackId = item.id.substringAfter("::", item.id.removePrefix("prov:"))
        val kind = runCatching { MediaKind.valueOf(item.kind) }.getOrDefault(MediaKind.VIDEO)
        return provKey to ProviderEntry(
            id = fallbackId,
            title = item.title,
            subtitle = item.subtitle,
            poster = item.poster,
            backdrop = item.backdrop,
            desc = item.description,
            rating = item.rating,
            year = item.year,
            author = item.author,
            kind = kind,
            extra = item.payload,
        )
    }

    suspend fun saveEntry(entry: ProviderEntry, kind: MediaKind, sourceKey: String) {
        upsert(
            MediaItemEntity(
                id = "$sourceKey:${entry.id}",
                kind = kind.name,
                title = entry.title,
                subtitle = entry.subtitle,
                poster = entry.poster,
                backdrop = entry.backdrop,
                description = entry.desc,
                rating = entry.rating,
                year = entry.year,
                sourceKey = sourceKey,
                payload = entry.extra ?: entry.id,
            )
        )
    }

    private suspend fun upsert(item: MediaItemEntity) = withContext(Dispatchers.IO) {
        // 这里是所有条目写入的唯一入口：统一加账号前缀
        runCatching { dao()?.mediaDao()?.upsert(item.copy(id = scoped(item.id))) }
            .onFailure { Log.w(TAG, "条目落库失败：${it.message}") }
    }

    suspend fun findItem(id: String): MediaItemEntity? = withContext(Dispatchers.IO) {
        runCatching {
            dao()?.mediaDao()?.find(scoped(id))?.let { it.copy(id = unscoped(it.id)) }
        }.getOrNull()
    }

    suspend fun recent(kind: MediaKind, limit: Int = 60): List<MediaItemEntity> =
        withContext(Dispatchers.IO) {
            runCatching {
                dao()?.mediaDao()?.recent(kind.name, limit)
                    .orEmpty()
                    .filter { it.id.startsWith("$userScope|") }
                    .map { it.copy(id = unscoped(it.id)) }
            }.getOrNull().orEmpty()
        }

    /** 跨模块搜索（标题/副标题/作者）。kind 传 null 表示全模块。 */
    suspend fun search(q: String, kind: MediaKind? = null, limit: Int = 60): List<MediaItemEntity> =
        withContext(Dispatchers.IO) {
            if (q.isBlank()) emptyList()
            else runCatching {
                dao()?.mediaDao()?.search(kind?.name, q.trim(), limit)
                    .orEmpty()
                    .filter { it.id.startsWith("$userScope|") }
                    .map { it.copy(id = unscoped(it.id)) }
            }.getOrNull().orEmpty()
        }

    // ───────────────────── 收藏 / 书架 ─────────────────────

    suspend fun addToShelf(itemId: String, kind: MediaKind, state: String = "FAV") =
        withContext(Dispatchers.IO) {
            runCatching {
                val d = dao() ?: return@runCatching
                // 已存在就只更新状态，不重复插（itemId 有唯一索引）
                val existing = d.shelfDao().find(scoped(itemId))
                if (existing != null) {
                    d.shelfDao().add(existing.copy(state = state))
                } else {
                    d.shelfDao().add(
                        ShelfEntryEntity(itemId = scoped(itemId), kind = kind.name, state = state)
                    )
                }
            }.onFailure { Log.w(TAG, "加入书架失败：${it.message}") }
        }

    suspend fun removeFromShelf(itemId: String) = withContext(Dispatchers.IO) {
        runCatching { dao()?.shelfDao()?.remove(scoped(itemId)) }
            .onFailure { Log.w(TAG, "移出书架失败：${it.message}") }
    }

    suspend fun inShelf(itemId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { (dao()?.shelfDao()?.contains(scoped(itemId)) ?: 0) > 0 }.getOrDefault(false)
    }

    /** 书架列表：`kind` 为 null 表示全部模块混排（后续「我的」页面用）。 */
    fun observeShelf(kind: MediaKind? = null): Flow<List<MediaItemEntity>>? =
        dao()?.shelfDao()?.observe(kind?.name)?.map { list ->
            list.filter { it.id.startsWith("$userScope|") }
                .map { it.copy(id = unscoped(it.id)) }
        }

    // ───────────────────── 播放进度 ─────────────────────

    suspend fun saveProgress(
        itemId: String,
        kind: MediaKind,
        title: String,
        poster: String?,
        lineIndex: Int,
        lineName: String?,
        episodeIndex: Int,
        episodeName: String?,
        positionMs: Long,
        durationMs: Long,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val d = dao() ?: return@runCatching
            d.historyDao().upsert(
                PlayHistoryEntity(
                    itemId = scoped(itemId),
                    kind = kind.name,
                    title = title,
                    poster = poster,
                    lineIndex = lineIndex,
                    lineName = lineName,
                    episodeIndex = episodeIndex,
                    episodeName = episodeName,
                    positionMs = positionMs.coerceAtLeast(0),
                    durationMs = durationMs.coerceAtLeast(0),
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }.onFailure { Log.w(TAG, "播放进度落库失败：${it.message}") }
    }

    suspend fun progress(itemId: String): PlayHistoryEntity? = withContext(Dispatchers.IO) {
        runCatching { dao()?.historyDao()?.find(scoped(itemId))?.let { it.copy(itemId = unscoped(it.itemId)) } }.getOrNull()
    }

    fun observeHistory(limit: Int = 40): Flow<List<PlayHistoryEntity>>? =
        dao()?.historyDao()?.observeRecent(limit)?.map { list ->
            list.filter { it.itemId.startsWith("$userScope|") }
                .map { it.copy(itemId = unscoped(it.itemId)) }
        }

    suspend fun recentHistory(kind: MediaKind, limit: Int = 20): List<PlayHistoryEntity> =
        withContext(Dispatchers.IO) {
            runCatching {
                dao()?.historyDao()?.recentOf(kind.name, limit)
                    .orEmpty()
                    .filter { it.itemId.startsWith("$userScope|") }
                    .map { it.copy(itemId = unscoped(it.itemId)) }
            }.getOrNull().orEmpty()
        }

    suspend fun removeHistory(itemId: String) = withContext(Dispatchers.IO) {
        runCatching { dao()?.historyDao()?.remove(scoped(itemId)) }
    }

    suspend fun clearHistory() = withContext(Dispatchers.IO) {
        runCatching { dao()?.historyDao()?.clear() }
    }

    // ───────────────────── 阅读进度 ─────────────────────

    suspend fun saveReading(
        bookId: String,
        kind: MediaKind,
        title: String,
        chapterId: String?,
        chapterIndex: Int,
        chapterTitle: String?,
        offset: Int,
        totalChapters: Int,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            dao()?.readerDao()?.upsert(
                ReaderProgressEntity(
                    bookId = bookId,
                    kind = kind.name,
                    title = title,
                    chapterId = chapterId,
                    chapterIndex = chapterIndex,
                    chapterTitle = chapterTitle,
                    offset = offset,
                    totalChapters = totalChapters,
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }.onFailure { Log.w(TAG, "阅读进度落库失败：${it.message}") }
    }

    suspend fun reading(bookId: String): ReaderProgressEntity? = withContext(Dispatchers.IO) {
        runCatching { dao()?.readerDao()?.find(bookId) }.getOrNull()
    }

    fun observeReading(kind: MediaKind, limit: Int = 40): Flow<List<ReaderProgressEntity>>? =
        dao()?.readerDao()?.observeRecent(kind.name, limit)

    // ───────────────────── 片源配置（新模块用） ─────────────────────

    suspend fun saveSource(cfg: SourceConfigEntity) = withContext(Dispatchers.IO) {
        runCatching { dao()?.sourceDao()?.upsert(cfg) }
            .onFailure { Log.w(TAG, "片源配置落库失败：${it.message}") }
    }

    suspend fun sources(kind: MediaKind): List<SourceConfigEntity> = withContext(Dispatchers.IO) {
        runCatching { dao()?.sourceDao()?.list(kind.name) }.getOrNull().orEmpty()
    }

    suspend fun removeSource(key: String) = withContext(Dispatchers.IO) {
        runCatching { dao()?.sourceDao()?.remove(key) }
    }

    /** 清理 30 天前、且不在书架里的条目，避免 DB 无限膨胀。 */
    suspend fun prune(days: Int = 30) = withContext(Dispatchers.IO) {
        runCatching {
            val before = System.currentTimeMillis() - days * 24L * 3600 * 1000
            dao()?.mediaDao()?.pruneStale(before)
        }.onFailure { Log.w(TAG, "清理失败：${it.message}") }
    }
}
