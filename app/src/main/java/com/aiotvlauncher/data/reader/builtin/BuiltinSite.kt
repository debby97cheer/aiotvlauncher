package com.aiotvlauncher.data.reader.builtin

import com.aiotvlauncher.data.db.MediaKind

/**
 * 内置书源 = 一份「站点结构描述」。
 *
 * ## 为什么不是硬编码成几个 if
 * 内置源的差别只在**地址模板 + 选择器**，取正文、翻页、编码、错误分级这些逻辑完全一样。
 * 抽成数据描述后：
 * - 新增一个站 = 加一个 [BuiltinSite] 常量，不碰任何逻辑代码
 * - 站点改版时只改一个字段，能一眼看出哪里变了
 * - 可以在设置页里把每个字段摊开给用户看（"这个站为什么读不出来"有据可查）
 *
 * ## 与 Legado 书源的区别
 * Legado 源是"用户导入的、规则以 JSON 描述、可被站点随时改版搞坏"的外来规则；
 * 内置源是"我们跟站点结构对齐过、随包发布、会被我们维护"的自有实现。
 * 内置源**不依赖 Legado 引擎**，只依赖 jsoup —— 少一层，坏得也少一层。
 *
 * 内置源可禁用（站点挂了、用户不想看），但不可删除：删了会让"书源设置"页
 * 出现一个永远修不回来的空档，而内置源本来就是随包的。
 */
data class BuiltinSite(
    /** 稳定 id，形如 `builtin:sudugu`。不要改：书架/进度都按它存。 */
    val key: String,
    /** 显示名。 */
    val name: String,
    /** 站点根地址（不带结尾斜杠）。 */
    val root: String,
    val kind: MediaKind = MediaKind.NOVEL,
    /** 分组，用于在设置页归类。 */
    val group: String = "内置",
    /** 站点编码；null 表示自适应（先 UTF-8，出现替换字符再 GBK）。 */
    val charset: String? = null,

    // ── 发现（分类浏览） ──
    /**
     * 分类表：`路径前缀|显示名`。
     * 列表页地址 = [root] + 前缀 + 第 1 页文件名；第 2 页起按 [listPagePattern] 拼。
     */
    val channels: List<Channel> = emptyList(),
    /** 列表页第 n 页的地址模板，`{c}`=分类前缀，`{p}`=页码。页码 1 也会套用。 */
    val listPagePattern: String = "{c}/{p}.html",
    /** 第 1 页的地址模板（多数站点第 1 页是目录本身，不是 `1.html`）。 */
    val listFirstPagePattern: String = "{c}/",
    /** 列表项选择器（每本书一个元素）。 */
    val listItemSelector: String = "ul.list li",
    /** 列表项里的书名选择器。 */
    val listNameSelector: String = "p a, h3 a, a",
    /** 列表项里的书籍地址选择器。不填则取 [listNameSelector] 的 href。 */
    val listUrlSelector: String = "",
    /** 列表项里的封面选择器。 */
    val listCoverSelector: String = "img",
    /**
     * 列表项里没有 `<img>` 时，按书籍地址推导封面用的正则。
     *
     * 新笔趣阁的 `ul.txt-list li` 只有文字，但详情页地址 `/513_513990/` 里的
     * 书号正好对应 `/img/513990.jpg`（实测 5/5 返回 JPEG）。留空表示不推导，
     * 卡片继续显示书名首字占位。
     */
    val listCoverUrlFrom: String = "",
    /** 推导模板：`{ROOT}` = root，`$1`… = [listCoverUrlFrom] 的捕获组。 */
    val listCoverUrlTo: String = "",
    /** 列表项里的作者/更新信息选择器。 */
    val listSubSelector: String = "",

    // ── 搜索 ──
    /**
     * 搜索地址模板，`{k}`=已编码关键词，`{p}`=页码。
     * 空串表示这个站没有可用的服务端搜索（UI 上会照实标"不支持搜索"）。
     */
    val searchUrl: String = "",
    /** 搜索页的列表项选择器；空则复用 [listItemSelector]。 */
    val searchItemSelector: String = "",
    /** 搜索页的书名选择器；空则复用 [listNameSelector]。 */
    val searchNameSelector: String = "",
    /** 搜索页的书籍地址选择器；空则复用 [listUrlSelector]。 */
    val searchUrlSelector: String = "",
    /** 搜索页的封面选择器；空则复用 [listCoverSelector]。 */
    val searchCoverSelector: String = "",
    /** 搜索页的作者选择器。 */
    val searchAuthorSelector: String = "",

    // ── 详情 ──
    /** 详情页书名选择器。 */
    val bookNameSelector: String = "h1",
    /** 详情页作者选择器。 */
    val bookAuthorSelector: String = "",
    /** 详情页封面选择器。 */
    val bookCoverSelector: String = "",
    /** 详情页简介选择器。 */
    val bookDescSelector: String = "",
    /** 详情页状态（连载/完结）选择器。 */
    val bookStatusSelector: String = "",
    /** 详情页字数选择器。 */
    val bookWordCountSelector: String = "",
    /**
     * 详情页是否优先读 `og:novel:*` 元标签。
     *
     * 很多站（新笔趣阁这类）在 `<head>` 里埋了标准 openGraph 小说元信息：
     * `og:novel:book_name` / `og:novel:author` / `og:novel:status` / `og:description`。
     * 这比 CSS 选择器稳得多 —— 站点改版常动布局，但很少动这几个 meta（动了 SEO 会坏）。
     * 打开后：先读 meta，读不到再退回 [bookNameSelector] 等选择器。
     */
    val bookUseMeta: Boolean = false,
    /** 详情页里的目录容器选择器；目录通常就在详情页底部。 */
    val tocContainerSelector: String = "#list, #dir, .dir, .chapterlist, #chapterlist",
    /** 目录项选择器。 */
    val tocItemSelector: String = "li a",
    /**
     * 详情页地址 → **完整目录页**地址的转换：正则 + 替换串（`$1`/`$2`）。
     *
     * 多数站的目录就在详情页里，留空即可。但有的站详情页只挂"最新 40 章"，
     * 完整目录在另一个页面（典型：新笔趣阁 `/{类}_{书号}/` → `/{类}/{书号}/mulu_1.html`）。
     * 那种站必须走这一跳，否则用户只能看到最后几十章，前面的章节根本点不到。
     */
    val tocUrlFrom: String = "",
    val tocUrlTo: String = "",
    /** 目录页有多页时，第 n 页的地址模板（`{t}`=第 1 页地址去掉 `_1` 后的前缀，`{p}`=页码）。 */
    val tocPagePattern: String = "",
    /**
     * 目录里需要排除的链接文字：`开始阅读`、`最新章节` 这类不是章节的项。
     * 目录页常见"开始阅读"挂在第一个位置，不排除会让第一章重复。
     */
    val tocSkipText: List<String> = listOf("开始阅读", "最新章节", "全文目录", "TXT下载", "加入书架"),
    /** 目录是否倒序（最新章节在前）。这些站列表通常正序，置 true 时反转。 */
    val tocReversed: Boolean = false,
    /**
     * 目录是否按「章节号」重新排序。
     *
     * 有的站目录页是**倒序 + 中间续接 + 重复条目**的混合形态
     * （新笔趣阁 `mulu_1.html` 实测：先 28→16 倒序排，再从 1 正序接到 28，中间一大段重复）。
     * 只靠 [tocReversed] 反转救不回来，必须抽出章节号重排。
     *
     * 代价是"番外/序章"这类没有数字的标题会排到后面 —— 比顺序全乱可接受。
     */
    val tocSortByNumber: Boolean = false,

    // ── 正文 ──
    /** 正文容器选择器。 */
    val contentSelector: String = ".con, #content, #chaptercontent, .content, .read-content, #booktxt",
    /** 正文里的段落选择器；空表示按容器 innerText 的行切分。 */
    val contentParagraphSelector: String = "p",
    /** 正文分页：下一页链接的文字。空表示这个站正文不分页。 */
    val nextPageText: String = "下一页",
    /** 正文分页时，用来找"下一页"的容器选择器。 */
    val nextPageSelector: String = ".prenext, .page_chapter, .bottem, .readpage",
    /** 正文需要剔除的行（站点水印/广告）。 */
    val contentDropText: List<String> = listOf(
        "请记住本站", "最新网址", "手机用户请", "加入书签", "章节报错",
        "本站域名", "一秒记住", "更新不易，记得分享",
    ),
    /** 正文是否需要 base64 解码（部分站点把 `<p>` 装进 `qsbs.bb('...')`）。 */
    val contentBase64: Boolean = false,
) {
    /** 这个源是否支持搜索（供 UI 照实标注）。 */
    val canSearch: Boolean get() = searchUrl.isNotBlank()

    /** 一个分类。 */
    data class Channel(val prefix: String, val label: String)
}
