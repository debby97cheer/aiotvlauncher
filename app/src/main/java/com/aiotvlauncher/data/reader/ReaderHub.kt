package com.aiotvlauncher.data.reader

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.ReaderSource
import com.aiotvlauncher.data.reader.builtin.BuiltinReaderSource
import com.aiotvlauncher.data.reader.builtin.BuiltinSites
import com.aiotvlauncher.data.reader.comic.ComicReaderSource
import com.aiotvlauncher.data.reader.comic.ComicSites
import com.aiotvlauncher.data.reader.legado.BookSource
import com.aiotvlauncher.data.reader.ln.LnReaderSource
import com.aiotvlauncher.data.reader.ln.LnRepo
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 书源注册表 + 本地书架。
 *
 * ## 与 [com.aiotvlauncher.data.drama.DramaHub] 同构
 * 视频那边已经验证过「可增删的源条目 + 当前选中」这套结构，
 * 这里直接沿用：条目列表持久化、点一下切换、增删即时生效。
 *
 * ## 三种书源
 * - **本地 TXT**：用户填了一个文件/地址，`location` 就是它的唯一标识
 * - **苹果CMS 站点**：填域名，章节正文走通用抽取
 * - **Legado 书源**：从 yckceo 那类站点导入的 JSON，规则完全由源自带
 *
 * 三者在书架里统一成 [ShelfBook]，打开时按 `sourceKey` 反查该用哪个源。
 *
 * ## Legado 源为什么单独存
 * 一条 Legado 书源的规则 JSON 有几 KB 到几十 KB（jsLib 尤其大），
 * 塞进 [Entry] 会让书源列表的持久化 JSON 变得巨大且难调试。
 * 所以 [Entry] 只存 `key`，原始规则由 [LegadoImport] 单独一个 SharedPreferences 管理。
 */
object ReaderHub {

    private const val TAG = "ReaderHub"
    private const val PREF = "nexttv_reader"
    private const val K_SOURCES = "sources_json"
    private const val K_ACTIVE = "active_key"
    private const val K_SHELF = "shelf_json"
    private const val K_HIDDEN_BUILTIN = "hidden_builtin"

    /** 一个书源条目。 */
    data class Entry(
        val key: String,
        val name: String,
        val kind: MediaKind,
        /** TXT 源：文件或 URL；站点源：站点根地址；Legado 源：书源 URL。 */
        val location: String,
        /** 站点源的分类预设（`id|名称,id|名称`）。 */
        val channels: String = "",
        /** 内置条目不可删。 */
        val builtin: Boolean = false,
        /** 源种类，决定用哪个实现。 */
        val origin: Origin = Origin.SITE,
        /** Legado 源的显示分组（原书的 bookSourceGroup）。 */
        val group: String = "",
    ) {
        /** 配好了才能用。 */
        val ready: Boolean get() = when (origin) {
            Origin.TXT -> location.isNotBlank()
            Origin.LOCAL_COMIC -> location.isNotBlank()
            Origin.LEGADO -> location.isNotBlank()
            Origin.BUILTIN -> location.isNotBlank()
            Origin.LNREADER -> location.isNotBlank()
            Origin.SITE -> location.startsWith("http", true)
        }

        /**
         * 是否出现在「书源」切换条里。
         *
         * 本地 TXT / 本地漫画是**一本书**，不是**一个源**：它由书架的 [ShelfBook] 承载，
         * 每导入一个文件就多一条 Entry 的话，切换条会被书名塞满。
         * 所以保留条目用于按 key 反查，但不参与源切换。
         */
        val inSourceBar: Boolean get() = origin != Origin.TXT && origin != Origin.LOCAL_COMIC
    }

    /** 源种类。 */
    enum class Origin {
        /** 本地/远程 TXT。 */
        TXT,
        /** 本地导入漫画（CBZ/ZIP/PDF 目录）。 */
        LOCAL_COMIC,
        /** 苹果CMS 站点。 */
        SITE,
        /** 导入的 Legado 书源。 */
        LEGADO,
        /** 随包发布的内置书源（结构对齐过，可直接用）。 */
        BUILTIN,
        /** LNReader 扩展（JS 插件，装在 files/lnreader 下）。 */
        LNREADER,
    }

    /** 书架里的一本书。 */
    data class ShelfBook(
        /** 稳定唯一 id：`txt:<location>` / `<sourceKey>#<bookId>`。 */
        val id: String,
        val title: String,
        val author: String? = null,
        val poster: String? = null,
        val kind: MediaKind = MediaKind.NOVEL,
        /** 来自哪个源（Entry.key）。 */
        val sourceKey: String,
        /** 源内部的书籍 id。 */
        val bookId: String,
        val chapterCount: Int = 0,
        val addedAt: Long = System.currentTimeMillis(),
    )

    var sources by mutableStateOf<List<Entry>>(emptyList())
        private set

    var activeKey by mutableStateOf("")
        private set

    var shelf by mutableStateOf<List<ShelfBook>>(emptyList())
        private set

    /** 配置版本号：源改动后阅读页据此重载。 */
    var revision by mutableStateOf(0)
        private set

    /** 已导入的 Legado 书源（key → 规则）。 */
    var legadoSources by mutableStateOf<Map<String, BookSource>>(emptyMap())
        private set

    @Volatile private var app: Context? = null

    /**
     * 后台任务作用域。
     *
     * 封面刮削、自动补齐这类动作不该卡住 UI，也不该让调用方持有生命周期。
     * 用进程级作用域 + SupervisorJob：单个源/单本书失败不影响其它任务。
     */
    private val io = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    /** 本次进程内已经尝试过刮削的书，避免一遍遍重试同一个查不到的书。 */
    private val coverTried = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * 用户明确"移除"过的内置源 key。
     *
     * 内置源可禁用/隐藏，但**不能真的删**：删了之后 decodeSources 会把新源补回来，
     * 用户就会看到"删了又回来"的诡异行为。所以要单独记一份"用户不要它"的清单。
     */
    private var hiddenBuiltin: Set<String> = emptySet()

    /** 随包内置（assets/sources 下的 JSON）导入的 Legado 源 key。 */
    private var factoryLegadoKeys: Set<String> = emptySet()

    /**
     * 是否「内置书源」：站点型内置源，或随包导入的 Legado 源。
     * 未解锁高级模式时这些源不出现在任何书源展示里；用户自己导入的源不受影响。
     */
    fun isFactorySource(e: Entry): Boolean =
        e.origin == Origin.BUILTIN ||
            (e.origin == Origin.LEGADO && e.key in factoryLegadoKeys)

    // 实例缓存：同一 key 复用，避免每次进页面重建 OkHttp
    private val cache = HashMap<String, ReaderSource>()

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        factoryLegadoKeys = BuiltinSources.bundledKeys(context)
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

        hiddenBuiltin = p.getString(K_HIDDEN_BUILTIN, null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            ?: emptySet()

        // Legado 源先加载：sources 里可能有引用它们的条目
        legadoSources = LegadoImport.load(context).associateBy { legadoKey(it.url) }

        val raw = p.getString(K_SOURCES, null)
        sources = if (raw.isNullOrBlank()) {
            defaultSources()
        } else {
            runCatching { decodeSources(raw) }.getOrElse {
                Log.w(TAG, "书源解析失败：${it.message}")
                defaultSources()
            }
        }
        // 老版本没有 origin 字段，靠 key 前缀推断（见 decodeSources）
        activeKey = p.getString(K_ACTIVE, null)
            ?.takeIf { k -> sources.any { it.key == k } }
            ?: sources.firstOrNull()?.key.orEmpty()

        // 老数据里 activeKey 可能停在某个本地 txt 条目上（导入时会切过去）。
        // TXT 不再是"源"，这里把它拉回到真正的书源，否则切换条会没有任何选中项。
        if (sources.firstOrNull { it.key == activeKey }?.inSourceBar != true) {
            activeKey = sourceBar().firstOrNull()?.key ?: activeKey
        }

        shelf = p.getString(K_SHELF, null)?.let { s ->
            runCatching { decodeShelf(s) }.getOrElse { emptyList() }
        } ?: emptyList()

        // LNReader 扩展是"文件即源"：目录里有什么就有什么，和 sources 配置对一次账
        syncLnSources(context)

        // 未解锁（空壳）时，持久化列表里遗留的内置书源也要摘掉，
        // 否则「重新隐藏」之后阅读页还在用内置源。
        if (!com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
            sources = sources.filterNot { it.origin == Origin.BUILTIN }
            if (sources.none { it.key == activeKey }) {
                activeKey = sources.firstOrNull()?.key.orEmpty()
            }
        }

        // 升级迁移：速读谷整站停用（见 BuiltinSites.ALL 的注释）。
        // 只从 ALL 摘掉不够——老用户配置里已经持久化了这条源，胶囊会继续出现，
        // 点进去就是一屏 TLS 错误。记进 hiddenBuiltin 保证以后也不会被补回来。
        if (sources.any { it.key == "builtin:sudugu" }) {
            sources = sources.filterNot { it.key == "builtin:sudugu" }
            hiddenBuiltin = hiddenBuiltin + "builtin:sudugu"
            cache.remove("builtin:sudugu")
            if (activeKey == "builtin:sudugu") {
                activeKey = sourceBar().firstOrNull()?.key ?: sources.firstOrNull()?.key.orEmpty()
            }
        }

        persist()

        // 启动后补齐缺失的本地书封面（异步，不阻塞首屏）
        scrapeMissingCovers()
    }

    private fun defaultSources(): List<Entry> = buildList {
        add(
            Entry(
                key = BUILTIN_TXT,
                name = "本地 TXT",
                kind = MediaKind.NOVEL,
                location = "",
                builtin = true,
                origin = Origin.TXT,
            )
        )
        // 内置书源随包发布：开箱就有能读的源，不依赖用户导入。
        // 未解锁（空壳）时不装载——只留本地 TXT，符合"默认什么都不内置"。
        if (com.aiotvlauncher.data.gate.HiddenGate.unlocked) {
            BuiltinSites.ALL.forEach { site ->
                add(
                    Entry(
                        key = site.key,
                        name = site.name,
                        kind = site.kind,
                        location = site.root,
                        builtin = true,
                        origin = Origin.BUILTIN,
                        group = site.group,
                    )
                )
            }
            // 内置漫画源同理。它们与小说源同构（都是 BUILTIN），
            // 只是 kind=COMIC，阅读页据此走图片阅读器而不是正文排版。
            ComicSites.ALL.forEach { site ->
                add(
                    Entry(
                        key = site.key,
                        name = site.name,
                        kind = MediaKind.COMIC,
                        location = site.root,
                        builtin = true,
                        origin = Origin.BUILTIN,
                        group = site.group,
                    )
                )
            }
        }
    }

    /**
     * 切换条上要显示的书源：可用、且不是本地 txt。
     *
     * 与 [sources] 分开是刻意的：`sources` 是"所有能被打开的条目"（含本地书），
     * 切换条只该列"能用来找书/换源的站点"。
     */
    fun sourceBar(): List<Entry> = sources.filter { it.ready && it.inSourceBar }

    /** 当前源。永远非 null（即使懒初始化尚未完成也安全兜底，绝不抛 NoSuchElementException）。 */
    val active: Entry
        get() = sources.firstOrNull { it.key == activeKey }
            ?: sourceBar().firstOrNull()
            ?: sources.firstOrNull()
            ?: Entry(
                key = "txt:empty",
                name = "未配置书源",
                kind = MediaKind.NOVEL,
                location = "",
                origin = Origin.TXT,
            )

    /** 按 key 造实例；配不完整返回 null。 */
    fun source(key: String = activeKey): ReaderSource? {
        val ctx = app ?: return null
        val e = sources.firstOrNull { it.key == key }
        if (e == null) {
            // 兜底：本地书只剩书架条目（用户清过书源配置、或从旧版本迁移过来）。
            if (key.startsWith("txt:")) {
                val location = key.removePrefix("txt:")
                if (location.isBlank()) return null
                return cache.getOrPut(key) {
                    TxtReaderSource(
                        context = ctx,
                        location = location,
                        bookTitle = shelf.firstOrNull { it.sourceKey == key }?.title.orEmpty(),
                        charsetOverride = ReaderSettings.txtCharset(location),
                    )
                }
            }
            if (key.startsWith("comic:")) {
                val dirPath = key.removePrefix("comic:")
                if (dirPath.isBlank()) return null
                return cache.getOrPut(key) {
                    LocalComicReaderSource(
                        context = ctx,
                        dirPath = dirPath,
                        bookTitle = shelf.firstOrNull { it.sourceKey == key }?.title.orEmpty().ifBlank { "本地漫画" },
                    )
                }
            }
            return null
        }
        if (!e.ready) return null
        cache[e.key]?.let { return it }

        // Legado 源的规则可能在（换机迁移、手动清过 prefs 之后），
        // 这种情况要返回 null 让 UI 提示"规则丢了"，不能塞个空实现进去。
        val created: ReaderSource? = when (e.origin) {
            Origin.TXT -> TxtReaderSource(
                context = ctx,
                location = e.location,
                bookTitle = e.name,
                charsetOverride = ReaderSettings.txtCharset(e.location),
            )
            Origin.LOCAL_COMIC -> LocalComicReaderSource(
                context = ctx,
                dirPath = e.location,
                bookTitle = e.name,
            )
            Origin.SITE -> MacCmsReaderSource(
                baseUrl = e.location,
                bookKind = e.kind,
                name = e.name,
                channelRaw = e.channels,
            )
            Origin.LEGADO -> legadoSources[e.key]?.let { LegadoImport.instance(it) }
            Origin.LNREADER -> LnReaderSource(
                context = ctx,
                pluginId = LnRepo.idOf(e.key),
                title = e.name,
            )
            Origin.BUILTIN -> BuiltinSites.byKey(e.key)?.let { BuiltinReaderSource(it) }
                ?: ComicSites.byKey(e.key)?.let { ComicReaderSource(it) }
        }
        if (created != null) cache[e.key] = created
        return created
    }

    fun unavailableReason(key: String = activeKey): String? {
        val e = sources.firstOrNull { it.key == key } ?: return "书源不存在"
        if (app == null) return "尚未初始化"
        return when (e.origin) {
            Origin.TXT -> if (e.location.isBlank()) "还没填 TXT 文件地址" else null
            Origin.LOCAL_COMIC -> if (e.location.isBlank()) "本地漫画目录丢失" else null
            Origin.LEGADO -> if (legadoSources[e.key] == null) "这个书源的规则丢了，请重新导入" else null
            Origin.BUILTIN ->
                if (BuiltinSites.byKey(e.key) == null && ComicSites.byKey(e.key) == null) {
                    "内置源与当前版本不匹配"
                } else null
            Origin.SITE ->
                if (!e.location.startsWith("http", true)) "「${e.name}」还没填站点地址" else null
            Origin.LNREADER ->
                if (!LnRepo.isInstalled(app!!, LnRepo.idOf(e.key))) {
                    "扩展文件不见了，请到「书源」里重新安装"
                } else null
        }
    }

    // ───────────────────── 源管理 ─────────────────────

    fun setActive(context: Context, key: String) {
        if (sources.none { it.key == key }) return
        activeKey = key
        persist()
    }

    /**
     * 让 LNReader 扩展与书源列表对账。
     *
     * LNReader 是「文件即源」：`files/lnreader` 下的 js 有什么就有什么，
     * 所以装/删之后不用逐条 add/remove，统一来这里同步一次即可，
     * 顺带处理"用户在文件管理里手动删了 js"这种黑天鹅。
     */
    fun syncLnSources(context: Context) {
        val installed = LnRepo.loadInstalled(context)
        val keepKeys = installed.map { LnRepo.keyOf(it.id) }.toSet()
        val cleaned = sources.filterNot { it.origin == Origin.LNREADER && it.key !in keepKeys }
        val existing = cleaned.map { it.key }.toSet()
        val added = installed.filter { LnRepo.keyOf(it.id) !in existing }.map {
            Entry(
                key = LnRepo.keyOf(it.id),
                name = it.name,
                kind = MediaKind.NOVEL,
                location = it.id,
                origin = Origin.LNREADER,
                group = if (it.chinese) "中文" else "其它",
            )
        }
        val next = cleaned + added
        if (cleaned.size != sources.size || added.isNotEmpty()) {
            sources = next
            if (activeKey.isBlank() || next.none { it.key == activeKey }) {
                activeKey = sourceBar().firstOrNull()?.key ?: activeKey
            }
            persist()
        }
        cache.keys.retainAll(next.map { it.key }.toSet())
        revision += 1
    }

    /**
     * 添加一本本地/直链 TXT。
     *
     * 语义与 [importTxtBook] 一致：**进书架**，而不是"多一个书源"。
     * 之所以保留这个名字，是设置页与自检都在调它（改动面越小越安全）。
     */
    fun upsertTxt(context: Context, name: String, location: String): String =
        importTxtBook(context, name, location)

    /**
     * 导入本地 txt 并直接挂进书架。
     *
     * 与 [upsertTxt] 的区别是"一步到位"：
     * 用户选了一个文件，期望的是**书架上出现这本书**，
     * 不是"多了一个书源然后自己再去找"。所以这里顺带建一条 [ShelfBook]。
     *
     * @return 书架的 bookId（`txt:<location>`）
     */
    fun importTxtBook(context: Context, displayName: String, location: String): String {
        init(context)
        val key = "txt:$location"
        val e = Entry(
            key = key,
            name = displayName.ifBlank { location.substringAfterLast('/') },
            kind = MediaKind.NOVEL,
            location = location,
            origin = Origin.TXT,
            builtin = false,
        )
        sources = sources.filterNot { it.key == key } + e
        // **不要**把 activeKey 切到这本书上：
        // 它是"一本本地书"，不是"用户要用来找书的源"。
        // 切过去会让「发现」页变成"只有这一本书"的空页面（实测）。
        cache.remove(key)

        val bookId = "txt:$location#book"
        val title = displayName.ifBlank { "本地书籍" }
        addToShelf(
            ShelfBook(
                id = bookId,
                title = title,
                kind = MediaKind.NOVEL,
                sourceKey = key,
                bookId = "book",
            )
        )
        persist()
        // 本地书没有封面：入库后立刻异步刮一张，用户切回书架就能看到
        scheduleCover(bookId, title)
        return bookId
    }

    /**
     * 导入本地漫画（CBZ / ZIP / PDF 解压目录）并直接挂入阅读 Tab 书架。
     */
    fun importLocalComic(
        context: Context,
        displayName: String,
        dirPath: String,
        coverPath: String?,
        chapterCount: Int,
    ): String {
        init(context)
        val key = "comic:$dirPath"
        val title = displayName.ifBlank { "本地漫画" }
        val e = Entry(
            key = key,
            name = title,
            kind = MediaKind.COMIC,
            location = dirPath,
            origin = Origin.LOCAL_COMIC,
            builtin = false,
        )
        sources = sources.filterNot { it.key == key } + e
        cache.remove(key)

        val bookId = "comic:$dirPath#book"
        addToShelf(
            ShelfBook(
                id = bookId,
                title = title,
                poster = coverPath?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("file://")) it else "file://$it" },
                kind = MediaKind.COMIC,
                sourceKey = key,
                bookId = "book",
                chapterCount = chapterCount,
            )
        )
        persist()
        return bookId
    }

    // ───────────────────── 封面刮削 ─────────────────────

    /** 异步刮封面。同一本书在一次进程里只试一次，避免反复请求。 */
    fun scheduleCover(bookId: String, title: String, author: String? = null) {
        val ctx = app ?: return
        if (!coverTried.add(bookId)) return
        io.launch { scrapeCoverNow(ctx, bookId, title, author) }
    }

    /**
     * 同步刮一张封面（详情页的「换封面」按钮用）。
     *
     * @return 本地封面路径；没匹配到返回 null
     */
    suspend fun scrapeCover(bookId: String, title: String, author: String? = null): String? {
        val ctx = app ?: return null
        // 手动触发要把"试过了"的标记放开，否则用户点第二次没反应
        coverTried.remove(bookId)
        return scrapeCoverNow(ctx, bookId, title, author)
    }

    private suspend fun scrapeCoverNow(
        ctx: Context,
        bookId: String,
        title: String,
        author: String?,
    ): String? {
        val scraped = BookCoverScraper.scrape(ctx, title, author).getOrElse {
            Log.i(TAG, "封面刮削未命中：$title · ${it.message}")
            return null
        }
        shelf = shelf.map { b ->
            if (b.id == bookId) {
                b.copy(poster = scraped.poster, author = b.author ?: scraped.author)
            } else {
                b
            }
        }
        // 只更新书架，不 bump revision：
        // revision 会让阅读页重建源实例，正在读的 9MB TXT 会被重新解析一遍
        persist(bumpRevision = false)
        return scraped.poster
    }

    /** 启动时补齐：书架上还缺封面的本地书逐个试一次。 */
    private fun scrapeMissingCovers() {
        val ctx = app ?: return
        val targets = shelf.filter {
            it.poster.isNullOrBlank() &&
                it.kind == MediaKind.NOVEL &&
                it.sourceKey.startsWith("txt:")
        }
        targets.forEach { b ->
            if (!coverTried.add(b.id)) return@forEach
            io.launch { scrapeCoverNow(ctx, b.id, b.title, b.author) }
        }
    }

    fun addSiteSource(
        context: Context,
        name: String,
        baseUrl: String,
        kind: MediaKind,
        channels: String = "",
    ) {
        val key = "mac:$baseUrl#$kind"
        val e = Entry(
            key = key,
            name = name.ifBlank { if (kind == MediaKind.COMIC) "漫画站" else "小说站" },
            kind = kind,
            location = baseUrl,
            channels = channels,
            origin = Origin.SITE,
        )
        sources = sources.filterNot { it.key == key } + e
        activeKey = key
        cache.remove(key)
        persist()
    }

    /**
     * 导入 Legado 书源。
     *
     * 返回导入摘要（成功条数 + 跳过原因），由 UI 展示。
     * 同名/同 url 的源会覆盖：用户重复导入同一书源时不该出现两条。
     */
    fun importLegado(context: Context, text: String): LegadoImport.Result {
        val result = LegadoImport.parse(text)
        if (!result.ok) return result

        val current = legadoSources.toMutableMap()
        val newEntries = ArrayList<Entry>()

        result.sources.forEach { book ->
            val key = legadoKey(book.url)
            current[key] = book
            val kind = if (book.isComic) MediaKind.COMIC else MediaKind.NOVEL
            newEntries.add(
                Entry(
                    key = key,
                    name = book.name,
                    kind = kind,
                    location = book.url,
                    origin = Origin.LEGADO,
                    group = book.group,
                )
            )
        }

        legadoSources = current
        // 覆盖已有条目：按 key 去重，新导入的放前面
        val kept = sources.filterNot { e -> newEntries.any { it.key == e.key } }
        sources = newEntries + kept
        newEntries.forEach { cache.remove(it.key) }

        LegadoImport.save(context, current.values.toList())
        // 有源了就把当前选中切到刚导入的第一个，否则用户还得手动点
        if (newEntries.isNotEmpty()) activeKey = newEntries.first().key
        persist()
        return result
    }

    fun remove(context: Context, key: String) {
        val e = sources.firstOrNull { it.key == key } ?: return
        // 内置源不真删：记进 hiddenBuiltin，下次加载时不再补回来
        if (e.origin == Origin.BUILTIN) {
            hiddenBuiltin = hiddenBuiltin + key
            sources = sources.filterNot { it.key == key }
            cache.remove(key)
            shelf = shelf.filterNot { it.sourceKey == key }
            if (activeKey == key) activeKey = sources.firstOrNull()?.key.orEmpty()
            persist()
            return
        }
        if (e.builtin) return
        sources = sources.filterNot { it.key == key }
        cache.remove(key)

        if (e.origin == Origin.LEGADO) {
            val left = legadoSources - key
            legadoSources = left
            app?.let { LegadoImport.save(it, left.values.toList()) }
        }
        // LNReader 扩展：删条目的同时把插件文件删掉，否则重新加载又会被同步回来
        if (e.origin == Origin.LNREADER) {
            LnRepo.remove(context, LnRepo.idOf(key))
        }

        // 该源下的书一起下架，避免书架里留一堆打不开的条目
        shelf = shelf.filterNot { it.sourceKey == key }
        if (activeKey == key) activeKey = sources.firstOrNull()?.key.orEmpty()
        persist()
    }

    /** 启用/禁用某个源（禁用后仍留在列表，只是不参与使用）。 */
    fun setEnabled(context: Context, key: String, enabled: Boolean) {
        val book = legadoSources[key] ?: return
        val updated = book.copy(enabled = enabled)
        // 保留原始 JSON，只改 enabled 字段
        val rawObj = runCatching { JSONObject(book.raw) }.getOrNull() ?: return
        rawObj.put("enabled", enabled)
        updated.raw = rawObj.toString()
        legadoSources = legadoSources + (key to updated)
        app?.let { LegadoImport.save(it, legadoSources.values.toList()) }
        cache.remove(key)
        persist()
    }

    fun bumpRevision() {
        revision += 1
    }

    /**
     * 丢掉某个源的实例缓存并让 UI 重载。
     *
     * 编码切换必须走这里：`TxtReaderSource` 的分章结果缓存在实例里，
     * 只改偏好不重建实例的话，用户会看到"切了编码但还是乱码"
     * （实际上是旧的解析结果还在）。
     */
    fun reloadSource(key: String = activeKey) {
        cache.remove(key)
        revision += 1
    }

    // ───────────────────── 书架 ─────────────────────

    fun onShelf(id: String): Boolean = shelf.any { it.id == id }

    fun addToShelf(book: ShelfBook) {
        if (shelf.any { it.id == book.id }) {
            // 已存在：更新元数据（章节数可能变了）
            shelf = shelf.map { if (it.id == book.id) it.copy(chapterCount = book.chapterCount) else it }
        } else {
            shelf = listOf(book) + shelf
        }
        persist()
    }

    fun removeFromShelf(id: String) {
        shelf = shelf.filterNot { it.id == id }
        persist()
    }

    // ───────────────────── 持久化 ─────────────────────

    private fun persist(bumpRevision: Boolean = true) {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_SOURCES, encodeSources().toString())
                .putString(K_ACTIVE, activeKey)
                .putString(K_SHELF, encodeShelf().toString())
                .putString(K_HIDDEN_BUILTIN, hiddenBuiltin.joinToString(","))
                .apply()
        }.onFailure { Log.w(TAG, "保存书源/书架失败：${it.message}") }
        if (bumpRevision) revision += 1
    }

    /**
     * 收起所有内置书源（高级功能重新隐藏时调用）。
     *
     * 与 [restoreBuiltinSources] 互为逆操作：这里只从列表里摘掉，不写 hiddenBuiltin，
     * 所以再次解锁时能原样补回来，也不会污染用户自己的「删掉内置源」选择。
     */
    fun dropBuiltinSources() {
        val builtinKeys = sources.filter { it.origin == Origin.BUILTIN }.map { it.key }.toSet()
        if (builtinKeys.isEmpty()) return
        sources = sources.filterNot { it.origin == Origin.BUILTIN }
        builtinKeys.forEach { cache.remove(it) }
        persist()
    }

    /**
     * 恢复被隐藏的内置源。
     *
     * 用于用户手滑删掉内置源之后的挽回，以及"内置源全没了"的排查出口。
     */
    fun restoreBuiltinSources(context: Context): Int {
        val missingNovel = BuiltinSites.ALL.filter { site ->
            site.key in hiddenBuiltin || sources.none { it.key == site.key }
        }
        val missingComic = ComicSites.ALL.filter { site ->
            site.key in hiddenBuiltin || sources.none { it.key == site.key }
        }
        val missing = missingNovel.map {
            Entry(it.key, it.name, it.kind, it.root, builtin = true, origin = Origin.BUILTIN, group = it.group)
        } + missingComic.map {
            Entry(it.key, it.name, MediaKind.COMIC, it.root, builtin = true, origin = Origin.BUILTIN, group = it.group)
        }
        if (missing.isEmpty()) return 0
        hiddenBuiltin = hiddenBuiltin - missing.map { it.key }.toSet()
        val add = missing
        val kept = sources.filterNot { e -> add.any { it.key == e.key } }
        sources = add + kept
        add.forEach { cache.remove(it.key) }
        persist()
        return add.size
    }

    private fun encodeSources(): JSONArray = JSONArray().apply {
        sources.forEach { e ->
            put(JSONObject().apply {
                put("key", e.key)
                put("name", e.name)
                put("kind", e.kind.name)
                put("location", e.location)
                put("channels", e.channels)
                put("builtin", e.builtin)
                put("origin", e.origin.name)
                put("group", e.group)
            })
        }
    }

    private fun decodeSources(raw: String): List<Entry> {
        val arr = JSONArray(raw)
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optString("key")
            if (key.isBlank()) continue
            // origin 字段是后加的：老数据靠 key 前缀推断
            val origin = runCatching { Origin.valueOf(o.optString("origin")) }.getOrElse {
                when {
                    key.startsWith("txt:") -> Origin.TXT
                    key.startsWith("comic:") -> Origin.LOCAL_COMIC
                    key.startsWith(LEGADO_PREFIX) -> Origin.LEGADO
                    key.startsWith(BUILTIN_PREFIX) -> Origin.BUILTIN
                    else -> Origin.SITE
                }
            }
            out.add(
                Entry(
                    key = key,
                    name = o.optString("name").ifBlank { key },
                    kind = runCatching { MediaKind.valueOf(o.optString("kind")) }
                        .getOrDefault(MediaKind.NOVEL),
                    location = o.optString("location"),
                    channels = o.optString("channels"),
                    builtin = o.optBoolean("builtin", false),
                    origin = origin,
                    group = o.optString("group"),
                )
            )
        }

        // 内置源随版本演进会新增：升级后要把新源补进配置里，
        // 否则老用户升级完看不到新加的内置源（只会看到自己原来那份）。
        val builtinKeys = out.filter { it.origin == Origin.BUILTIN }.map { it.key }.toSet()
        BuiltinSites.ALL.forEach { site ->
            if (site.key !in builtinKeys) {
                // 已经禁用/隐藏过的（在 hiddenBuiltin 里）不要复活
                if (site.key in hiddenBuiltin) return@forEach
                out.add(
                    Entry(
                        key = site.key,
                        name = site.name,
                        kind = site.kind,
                        location = site.root,
                        builtin = true,
                        origin = Origin.BUILTIN,
                        group = site.group,
                    )
                )
            }
        }
        // 内置漫画源同样是"随版本新增"：老用户的配置里没有它，升级后要补上
        ComicSites.ALL.forEach { site ->
            if (out.none { it.key == site.key }) {
                if (site.key in hiddenBuiltin) return@forEach
                out.add(
                    Entry(
                        key = site.key,
                        name = site.name,
                        kind = MediaKind.COMIC,
                        location = site.root,
                        builtin = true,
                        origin = Origin.BUILTIN,
                        group = site.group,
                    )
                )
            }
        }
        // 内置 TXT 源始终在
        if (out.none { it.key == BUILTIN_TXT }) {
            out.add(
                Entry(
                    key = BUILTIN_TXT,
                    name = "本地 TXT",
                    kind = MediaKind.NOVEL,
                    location = "",
                    builtin = true,
                    origin = Origin.TXT,
                )
            )
        }
        return out
    }

    private fun encodeShelf(): JSONArray = JSONArray().apply {
        shelf.forEach { b ->
            put(JSONObject().apply {
                put("id", b.id)
                put("title", b.title)
                put("author", b.author ?: "")
                put("poster", b.poster ?: "")
                put("kind", b.kind.name)
                put("sourceKey", b.sourceKey)
                put("bookId", b.bookId)
                put("chapterCount", b.chapterCount)
                put("addedAt", b.addedAt)
            })
        }
    }

    private fun decodeShelf(raw: String): List<ShelfBook> {
        val arr = JSONArray(raw)
        val out = ArrayList<ShelfBook>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            out.add(
                ShelfBook(
                    id = id,
                    title = o.optString("title"),
                    author = o.optString("author").takeIf { it.isNotBlank() },
                    poster = o.optString("poster").takeIf { it.isNotBlank() },
                    kind = runCatching { MediaKind.valueOf(o.optString("kind")) }
                        .getOrDefault(MediaKind.NOVEL),
                    sourceKey = o.optString("sourceKey"),
                    bookId = o.optString("bookId"),
                    chapterCount = o.optInt("chapterCount"),
                    addedAt = o.optLong("addedAt"),
                )
            )
        }
        return out
    }

    /** Legado 书源的 key：`legado:<书源url>`。 */
    fun legadoKey(sourceUrl: String): String = "$LEGADO_PREFIX$sourceUrl"

    /** 内置源的 key 前缀（`builtin:sudugu`）。 */
    const val BUILTIN_PREFIX = "builtin:"

    /** 内置 TXT 源 key（location 为空时也算占位）。 */
    const val BUILTIN_TXT = "txt:local"

    private const val LEGADO_PREFIX = "legado:"
}

