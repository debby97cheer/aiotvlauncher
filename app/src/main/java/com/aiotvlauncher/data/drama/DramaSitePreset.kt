package com.aiotvlauncher.data.drama

/**
 * 站源模板：一键建一个预配置好的站源，用户只需要填域名。
 *
 * ## 为什么是「模板」而不是「内置站点」
 * guoapp 那种做法是每个站点写一份原生 provider，域名写死在代码里。
 * 我们做不到——也**不该**假装做到：
 * - 这类站点的域名换得很勤，写死一个的话下个月就失效；
 * - 各家接口形态不同（官网索引 / MacCMS / RSS / 签名 Cookie / 网页解析），
 *   没有一份能覆盖全部的"通用解析"。
 *
 * 所以我们的取舍是：
 * 1. 把**最通用的那套规范**（苹果CMS v10）做扎实，见 [MacCmsSource]；
 * 2. 给出常见站点的**名字与接口风格**，用户填域名即可；
 * 3. 接口不合规范时，明确引导去「自定义接口」逐字段配。
 *
 * [note] 写的是"这个模板假设什么"，而不是"保证能用"——
 * 模板只帮你少填几个框，不替你担保第三方站点的可用性。
 */
data class DramaSitePreset(
    val id: String,
    val name: String,
    val kind: DramaSourceKind,
    /** UI 上的一句话说明：这个模板假设站点用哪种接口。 */
    val note: String,
    /** 预配置。`baseUrl` 一律留空，由用户填。 */
    val config: DramaConfig = DramaConfig(),
)

object DramaSitePresets {

    /** 苹果CMS 的默认接口路径，多数站点是这个；少数改过路径的可在设置里调。 */
    private const val MACCMS_API = "/api.php/provide/vod/"

    private fun maccms(id: String, name: String, note: String) = DramaSitePreset(
        id = "preset:$id",
        name = name,
        kind = DramaSourceKind.MACCMS,
        note = note,
        config = DramaConfig(name = name, browsePath = MACCMS_API),
    )

    /**
     * 黄果短剧（红果黄剧）。
     *
     * 域名变动很勤（huangju.net / huangguo.video / huangguoai.ai 都指向同一套内容），
     * 但真正提供数据的是 `api.huangju.net`，页面域名只是入口。所以这里配的是 API 域。
     *
     * 接口形态（实测）：
     * ```
     * GET  /dramas?q=<关键词>&page=1&pageSize=30   → { total, items:[{ id, slug, title, coverUrl, totalEpisodes }] }
     * GET  /dramas/<slug>                          → { ..., episodes:[{ id, epNo, title }] }
     * GET  /play/<episodeId>                       → { url: ".../index.m3u8" } + Set-Cookie(CloudFront 签名)
     * ```
     *
     * 关键点：`/play` 下发的 CloudFront 签名 Cookie 必须一路带到播放器，
     * 否则 m3u8 返回 403 `MissingKey`。这条由 `CustomDramaSource` 的 Cookie 罐负责。
     *
     * 声明在 [all] 之前：`all` 在对象构造期就会求值，晚于此处的 lazy 属性还拿不到委托。
     */
    val huangguo: DramaSitePreset by lazy {
        DramaSitePreset(
            id = "preset:huangguo",
            name = "黄果短剧",
            kind = DramaSourceKind.CUSTOM,
            note = "官方 JSON 接口（api.huangju.net），播放需签名 Cookie，已自动携带",
            config = DramaConfig(
                name = "黄果短剧",
                baseUrl = "https://api.huangju.net",
                // 列表要 pageSize，否则默认 20 条且 hasMore 判定会偏保守
                browsePath = "/dramas?page={page}&pageSize=30",
                searchPath = "/dramas?q={q}&page={page}&pageSize=30",
                // 详情与分集是同一个接口。服务端按 slug 尾部数字当 id 查，
                // 而列表的 slug 与记录 id 是两套编号（如 id=3578 / slug=yanyu-3577），
                // 直接用列表 slug 会拿到另一部剧。实测所有条目前缀都是 yanyu，
                // 用「列表数字 id」拼 /dramas/yanyu-{id} 才是正确详情（8/8 命中）。
                // 数字 id 本身 /dramas/3578 是 404，所以只能走这个拼法。
                detailPath = "/dramas/yanyu-{id}",
                episodePath = "/dramas/yanyu-{id}",
                playPath = "/play/{episode_id}",
                fields = DramaFieldMap(
                    listPath = "items",
                    id = "id",
                    title = "title",
                    cover = "coverUrl",
                    description = "description",
                    episodeCount = "totalEpisodes",
                    episodeListPath = "episodes",
                    episodeId = "id",
                    episodeTitle = "title",
                    episodeNumber = "epNo",
                    streamUrl = "url",
                ),
            ),
        )
    }

    /**
     * 常用模板。
     *
     * 前四个是社区里最常被一起提到的短剧/影视站；后面几个是备选。
     * 全部按「苹果CMS」预设——这是这类站点最常见的形态。
     * 如果填了域名测试不通，说明它不是苹果CMS，请改用「自定义接口」。
     */
    val all: List<DramaSitePreset> by lazy {
        listOf(
            DramaSitePreset(
                id = "preset:generic",
                name = "苹果CMS（通用）",
                kind = DramaSourceKind.MACCMS,
                note = "任何提供苹果CMS v10 JSON 接口的站点，填域名即可",
                config = DramaConfig(name = "苹果CMS", browsePath = MACCMS_API),
            ),
            maccms("hanxiaoquan", "韩小圈", "常见形态为苹果CMS；不通请改用自定义接口"),
            maccms("qingkong", "青空", "常见形态为苹果CMS；不通请改用自定义接口"),
            maccms("guipian", "鬼片网", "常见形态为苹果CMS；不通请改用自定义接口"),
            maccms("huangdou", "黄豆", "常见形态为苹果CMS；不通请改用自定义接口"),
            maccms("juguo", "剧果", "常见形态为苹果CMS；不通请改用自定义接口"),
            maccms("yeguo", "野果", "常见形态为苹果CMS；不通请改用自定义接口"),
            maccms("diguo", "帝果", "常见形态为苹果CMS；不通请改用自定义接口"),
            // ── 5.7.61：按参考项目（guoapp）的站源清单补齐 ──
            // 这些站点在参考项目里是**闭源原生 provider**（只开源了 sources_example 假数据示例），
            // 拿不到它的接口路径，所以这里只能给「站源条目 + 苹果CMS 模板」：
            // 解锁后它们会出现在短剧页 tab，填上域名即可尝试；接口形态不同就用「自定义接口」。
            maccms("jinguo-short", "禁果短剧", "推荐/热度/分类短剧；常见形态为苹果CMS"),
            maccms("jinguo", "禁果", "精选/最新/分类短剧；常见形态为苹果CMS"),
            maccms("heitao", "黑桃", "分类/详情/分集；常见形态为苹果CMS"),
            maccms("bihe", "笔盒", "最新视频/标签分类；常见形态为苹果CMS"),
            maccms("hongguo-audio", "红果听书", "听书/有声书；接口形态与红果正文不同，填域名后按需改路径"),
            DramaSitePreset(
                id = "preset:custom",
                name = "自定义接口",
                kind = DramaSourceKind.CUSTOM,
                note = "接口不是苹果CMS 时用这个，路径 / 字段 / 鉴权全部自己填",
                config = DramaConfig(name = "自定义接口"),
            ),
            huangguo,
        )
    }

    /**
     * 「解锁后自动进入短剧页 tab」的站源模板。
     *
     * 排除三类：
     * - `preset:generic` / `preset:custom`：它们是"工具模板"，不是具体站点，进 tab 只会多一个空壳；
     * - `preset:huangguo`：黄果有独立预配置（签名 Cookie / 播放头），由 `DramaHub` 单独加。
     *
     * 这些条目的 `baseUrl` 一律为空 —— 它们只负责"在 tab 里出现并在设置页可编辑"，
     * 真实地址由用户填（参考项目未开源源实现，无法预置域名）。
     */
    val extras: List<DramaSitePreset> by lazy {
        all.filterNot { it.id in setOf("preset:generic", "preset:custom", "preset:huangguo") }
    }

    fun byId(id: String): DramaSitePreset? = all.firstOrNull { it.id == id }
}
