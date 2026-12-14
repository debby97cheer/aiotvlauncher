package com.aiotvlauncher.data.reader.comic

/**
 * 内置漫画源清单。
 *
 * ## 收录标准（比小说源更严）
 * 漫画源的"能不能读"完全取决于三件事同时成立：
 * 列表可枚举、目录可枚举、**图片地址在 HTML 里**。
 * 第三点最容易翻车：包子漫画、拷贝漫画这类站把图片地址 AES 加密后由 JS 解密，
 * 纯 HTTP 客户端拿到的 `div.comic-contain` 是空的。那种站点只靠"逆向一个私有加密"
 * 才能用，站点一改就废，不适合随包发布。
 *
 * 所以这里只放**人工验证过四步全通**的站点；加新站 = 加一条常量，不改逻辑。
 */
object ComicSites {

    /**
     * 咚漫（LINE Webtoon 中国站）。
     *
     * 验证链路（2026-11）：
     * - 列表：`/dailySchedule` 的 `ul.daily_card li`，1300+ 部
     * - 搜索：`/search?keyword=` 的 `div.card_wrap.search ul.card_lst li`
     * - 详情：`h1.subj` / `span.author` / `.detail_header .thmb img` / `og:description`
     * - 目录：`#_listUl li a`，链接形如 `.../viewer?title_no=&episode_no=`
     * - 图片：`#_imageList img[data-url]`，CDN 直出、不需要 Referer
     *
     * 特点：**竖屏条漫**（图片本身就是长条），所以阅读器默认纵向连续滚动最合适。
     */
    val DONGMAN = ComicSite(
        key = "comic:dongman",
        name = "咚漫",
        root = "https://www.dongmanmanhua.cn",
        group = "内置 · 漫画",

        channels = listOf(ComicSite.Channel("all", "每日更新")),
        listPath = "/dailySchedule",
        listItemSelector = "ul.daily_card li",
        listNameSelector = "p.subj",
        listLinkSelector = "a.daily_card_item, a",
        listCoverSelector = "img",
        listSubSelector = "p.author",

        searchUrl = "/search?keyword={k}",
        searchItemSelector = "div.card_wrap.search ul.card_lst li",
        searchNameSelector = "p.subj",

        detailTitleSelector = "h1.subj",
        detailAuthorSelector = "span.author",
        // `.thmb img` 是横幅（1200×240），海报位要用 og:image
        detailCoverMeta = "og:image",
        detailCoverSelector = ".detail_header .thmb img, .detail_header img",
        detailDescMeta = "og:description",

        tocItemSelector = "#_listUl li a",
        tocNameSelector = "span.subj",
        // 目录是"最新话在最前"，反转后才符合"第1话→最新"的阅读顺序
        tocReversed = true,
        tocSkipText = listOf("开始阅读", "最新话"),

        pageImageSelector = "#_imageList img",
        pageImageAttrs = listOf("data-url", "data-src", "src"),
    )

    val ALL: List<ComicSite> = listOf(DONGMAN)

    fun byKey(key: String): ComicSite? = ALL.firstOrNull { it.key == key }
}
