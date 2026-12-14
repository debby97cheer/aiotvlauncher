package com.aiotvlauncher.data.reader.comic

/**
 * 内置漫画源 = 一份「站点结构描述」。
 *
 * ## 为什么照抄 Tachiyomi/Mihon 扩展的分层
 * GitHub 上成熟的漫画阅读项目（Tachiyomi/Mihon、Legado 的 `bookSourceType=2`、
 * baozimh-api 之类）都不是"一个站一份爬虫代码"，而是把站点差异压成**数据**：
 * 地址模板 + 选择器 + 少量特例，运行时由同一个引擎解释。
 * 这样新增站点只加一条描述，站点改版只改一个字段。
 *
 * 本项目只取这个思路里最小可用的那部分（不做 JS 规则、不做请求签名）：
 * 列表 / 搜索 / 详情 / 目录 / 图片，五个环节各给几个选择器。
 *
 * ## 与小说 `BuiltinSite` 分开的理由
 * 小说要处理正文分页、编码、段落抽取、章节号重排；漫画只关心「图片列表 + 顺序」。
 * 硬塞进一个 data class 会让两边都出现一堆"另一边用不到"的字段，
 * 排查时反而更难看出哪个字段属于哪条链路。
 */
data class ComicSite(
    /** 稳定 id，形如 `comic:dongman`。不要改：书架/进度都按它存。 */
    val key: String,
    val name: String,
    /** 站点根地址（不带结尾斜杠）。 */
    val root: String,
    val group: String = "内置 · 漫画",

    // ── 发现 ──
    /** 分类。prefix 仅用于 UI 选择态，多个分类可以指向同一路径。 */
    val channels: List<Channel> = listOf(Channel("all", "全部")),
    /** 第 1 页路径（相对 root）。 */
    val listPath: String = "",
    /** 列表项选择器。 */
    val listItemSelector: String = "",
    /** 列表项里的书名选择器。 */
    val listNameSelector: String = "",
    /** 列表项里的链接选择器；空则取书名元素的 href。 */
    val listLinkSelector: String = "",
    /** 列表项里的封面选择器。 */
    val listCoverSelector: String = "img",
    /** 列表项里的作者/更新信息选择器。 */
    val listSubSelector: String = "",

    // ── 搜索 ──
    /** 搜索地址模板：`{k}` = 已 URL 编码的关键词。空 = 不支持搜索。 */
    val searchUrl: String = "",
    /** 搜索结果项选择器；空则复用列表选择器。 */
    val searchItemSelector: String = "",
    /** 搜索结果的书名选择器；空则复用列表选择器。 */
    val searchNameSelector: String = "",

    // ── 详情 ──
    val detailTitleSelector: String = "h1",
    val detailAuthorSelector: String = "",
    val detailCoverSelector: String = "",
    /**
     * 封面写在 meta 里时用它（如 `og:image`），优先于 [detailCoverSelector]。
     *
     * 咚漫实测：详情页 `.thmb img` 是 1200×240 的**横幅**，塞进 360dp 宽的海报位
     * 只剩一条细缝（看起来像没封面）。`og:image` 才是真正的竖版封面。
     */
    val detailCoverMeta: String = "",
    val detailDescSelector: String = "",
    /** 简介写在 meta 里时用它（如 `og:description`），优先于 [detailDescSelector]。 */
    val detailDescMeta: String = "",
    val detailStatusSelector: String = "",
    /**
     * 详情页地址 → 目录页地址的转换（正则 + 替换串）。
     *
     * 多数站详情页和目录页是同一个页面；少数站（搜索结果只给一个 id 入口）
     * 需要先跳到规范的列表页再抽目录。
     */
    val tocUrlFrom: String = "",
    val tocUrlTo: String = "",

    // ── 目录 ──
    val tocItemSelector: String = "",
    /** 章节名选择器；空则用链接文字。 */
    val tocNameSelector: String = "",
    /** 目录里要排除的项（"开始阅读""最新话"之类）。 */
    val tocSkipText: List<String> = listOf("开始阅读", "最新章节", "最新话"),
    /** 目录是否倒序（最新话在前）。 */
    val tocReversed: Boolean = false,
    /** 目录分页容器选择器：从里面的 `href` 里抓 `page=N` 逐页补齐。 */
    val tocPaginateSelector: String = ".paginate a",
    /** 目录最多抓多少页，防某个站的"下一页"自指死循环。 */
    val tocMaxPages: Int = 40,

    // ── 图片 ──
    /** 阅读页里的图片选择器。 */
    val pageImageSelector: String = "",
    /** 依次尝试的图片地址属性。懒加载站常把真地址放 `data-url`/`data-src`。 */
    val pageImageAttrs: List<String> = listOf("data-url", "data-original", "data-src", "src"),
    /** 命中这些片段的图片地址是占位图，直接丢掉。 */
    val pageImageSkip: List<String> = listOf(
        "bg_transparency", "loading", "blank.gif", "spacer.gif", "placeholder",
    ),
) {
    data class Channel(val prefix: String, val label: String)

    val canSearch: Boolean get() = searchUrl.isNotBlank()
}
