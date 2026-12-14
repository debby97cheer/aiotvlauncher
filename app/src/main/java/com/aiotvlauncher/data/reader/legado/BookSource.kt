package com.aiotvlauncher.data.reader.legado

import org.json.JSONObject

/**
 * Legado（阅读 3.0）书源的一对一映射。
 *
 * ## 为什么不直接拿 JSONObject 到处传
 * 规则引擎每处理一条规则都要找字段（`ruleSearch.name`、`ruleToc.chapterUrl`…），
 * 用 JSONObject 会把 `optString("ruleSearch").optString("name")` 这种取值散到引擎各处，
 * 拼错一个 key 就静默返回空串——最难查的那类 bug。
 * 映射成 data class 后字段拼写由编译器保证，规则缺省也有默认值。
 *
 * ## 字段命名
 * 尽量和 Legado 原始 JSON 的 key 一致（`bookSourceUrl` → [url]），
 * 这样对照官方规则文档不会有理解负担。唯一刻意改掉的是 `bookSourceXxx` 前缀，
 * 因为在本项目里"书源"只有这一种，前缀纯属噪声。
 *
 * ## 关于 bookSourceType
 * Legado：0=文本 1=音频 2=漫画 3=文件；部分短剧书源用 4=视频。
 * 本项目阅读 Tab 处理 0/2，1/3 导入时明确拒收（见 [fromJson]）。
 * 4 单独保留成 [isVideo]：它的「章节」其实是分集、「正文」其实是播放地址，
 * 点开必须走播放器而不是文本排版，否则会出现「目录规则没取到章节」
 * 这种完全错位的理解。
 */
data class BookSource(
    val url: String,
    val name: String,
    /** 0=文本 2=漫画 4=视频（短剧书源）。 */
    val type: Int = TYPE_TEXT,
    val group: String = "",
    val comment: String = "",
    /** 访问站点时统一带的请求头，JSON 字符串。 */
    val header: String = "",
    /** 搜索页/详情页要求登录时的登录地址，本项目只做展示与提示。 */
    val loginUrl: String = "",
    /** 用于识别"这个网址属于哪个书源"。 */
    val bookUrlPattern: String = "",
    /** 源级变量注释（Legado 的 variableComment），仅展示。 */
    val variableComment: String = "",
    /** 源变量 JSON（选线路用的 hosts 等），规则里通过 source.getVariable() 读。 */
    val variable: String = "",
    val enabled: Boolean = true,
    val enabledExplore: Boolean = true,
    /** 并发限速（毫秒），0 表示不限。 */
    val concurrentRate: Int = 0,

    val search: RuleSearch = RuleSearch(),
    val explore: RuleExplore = RuleExplore(),
    val bookInfo: RuleBookInfo = RuleBookInfo(),
    val toc: RuleToc = RuleToc(),
    val content: RuleContent = RuleContent(),

    /** 源级 JS 库，规则里可调用其中定义的函数。 */
    val jsLib: String = "",

    /** 导入时间，UI 排序用。 */
    val importedAt: Long = System.currentTimeMillis(),
    /** 来自哪个合集（导入合集时记录），UI 分组展示用。 */
    val bundle: String = "",
) {
    val isComic: Boolean get() = type == TYPE_COMIC

    /** 视频书源：章节=分集、正文=播放地址，点击要进播放器。 */
    val isVideo: Boolean get() = type == TYPE_VIDEO

    /** 能用来搜索：有 searchUrl 就够，列表规则缺失会在运行时明确报错。 */
    val canSearch: Boolean get() = search.url.isNotBlank()

    /** 能用来"发现"：要有 exploreUrl 且解析得出至少一个分类。 */
    val canExplore: Boolean get() = enabledExplore && explore.url.isNotBlank()

    /** 持久化用：只写原始 JSON，规则结构变化时不用改存储格式。 */
    var raw: String = ""

    companion object {
        const val TYPE_TEXT = 0
        const val TYPE_AUDIO = 1
        const val TYPE_COMIC = 2
        const val TYPE_FILE = 3
        const val TYPE_VIDEO = 4

        /** 从一条 Legado 书源 JSON 构造；不合规返回 null。 */
        fun fromJson(o: JSONObject, bundle: String = ""): BookSource? {
            val url = o.optString("bookSourceUrl").trim()
            if (url.isBlank()) return null
            val type = o.optInt("bookSourceType", TYPE_TEXT)
            // 音频/文件源不在阅读 Tab 的能力范围，导入时直接挡掉，
            // 免得用户导进来发现"能搜不能读"再回来问。
            if (type == TYPE_AUDIO || type == TYPE_FILE) return null
            return BookSource(
                url = url,
                name = o.optString("bookSourceName").trim().ifBlank { url },
                type = when (type) {
                    TYPE_COMIC -> TYPE_COMIC
                    TYPE_VIDEO -> TYPE_VIDEO
                    else -> TYPE_TEXT
                },
                group = o.optString("bookSourceGroup").trim(),
                comment = o.optString("bookSourceComment").trim(),
                header = o.optString("header"),
                loginUrl = o.optString("loginUrl"),
                bookUrlPattern = o.optString("bookUrlPattern"),
                variableComment = o.optString("variableComment"),
                variable = o.optString("variable"),
                enabled = o.optBoolean("enabled", true),
                enabledExplore = o.optBoolean("enabledExplore", true),
                concurrentRate = o.optString("concurrentRate").toIntOrNull() ?: 0,
                search = RuleSearch.from(o.optJSONObject("ruleSearch"), o.optString("searchUrl")),
                explore = RuleExplore.from(o.optJSONObject("ruleExplore"), o.optString("exploreUrl")),
                bookInfo = RuleBookInfo.from(o.optJSONObject("ruleBookInfo")),
                toc = RuleToc.from(o.optJSONObject("ruleToc")),
                content = RuleContent.from(o.optJSONObject("ruleContent")),
                jsLib = o.optString("jsLib"),
                importedAt = o.optLong("lastUpdateTime").takeIf { it > 0 } ?: System.currentTimeMillis(),
                bundle = bundle,
            ).also { it.raw = o.toString() }
        }
    }
}

/**
 * 搜索规则。
 *
 * [url] 里的 `{{key}}` 是关键词、`{{page}}` 是页码（从 1 起），
 * 后面可以跟 `,{...}` 形式的请求选项（charset/method/body/headers/webView/js/retry）。
 */
data class RuleSearch(
    val url: String = "",
    val bookList: String = "",
    val name: String = "",
    val author: String = "",
    val kind: String = "",
    val wordCount: String = "",
    val lastChapter: String = "",
    val intro: String = "",
    val coverUrl: String = "",
    val bookUrl: String = "",
    /** 用于校验搜索结果里确实有目标字段，Legado 调试页用，这里只存不用。 */
    val checkKeyWord: String = "",
) {
    companion object {
        /**
         * @param url `searchUrl` 字段。它不在 `ruleSearch` 对象里，
         *            是书源的顶层字段——早期版本漏了它，导致所有源都"不支持搜索"。
         */
        fun from(o: JSONObject?, url: String = ""): RuleSearch {
            if (o == null) return RuleSearch(url = url)
            return RuleSearch(
                url = url,
                bookList = o.optString("bookList"),
                name = o.optString("name"),
                author = o.optString("author"),
                kind = o.optString("kind"),
                wordCount = o.optString("wordCount"),
                lastChapter = o.optString("lastChapter"),
                intro = o.optString("intro"),
                coverUrl = o.optString("coverUrl"),
                bookUrl = o.optString("bookUrl"),
                checkKeyWord = o.optString("checkKeyWord"),
            )
        }
    }
}

/**
 * 发现规则。
 *
 * `exploreUrl` 有两种格式：
 * 1. `名称::地址`，多条用换行或 `&&` 分隔
 * 2. JSON 数组：`[{"title":"..","url":"..","style":{...}}]`
 *
 * 解析成 [Explorable] 列表，UI 直接渲染成分类胶囊。
 */
data class RuleExplore(
    /** 原始 exploreUrl 文本（保留给"重新解析"用）。 */
    val url: String = "",
    val bookList: String = "",
    val name: String = "",
    val author: String = "",
    val kind: String = "",
    val wordCount: String = "",
    val lastChapter: String = "",
    val intro: String = "",
    val coverUrl: String = "",
    val bookUrl: String = "",
) {
    /** 解析出的分类入口。 */
    data class Explorable(val title: String, val url: String)

    /**
     * 解析 exploreUrl。失败返回空列表（不是异常——很多源压根没有发现页）。
     *
     * 名称开头是 `*` 或 `-` 的是分组标题（Legado 用它做视觉分隔），
     * 这类条目没有 url 或 url 就是占位，直接跳过。
     */
    fun catalog(): List<Explorable> = catalogOf(url)

    companion object {
        fun from(o: JSONObject?, exploreUrl: String): RuleExplore {
            if (o == null) return RuleExplore(url = exploreUrl)
            return RuleExplore(
                url = exploreUrl,
                bookList = o.optString("bookList"),
                name = o.optString("name"),
                author = o.optString("author"),
                kind = o.optString("kind"),
                wordCount = o.optString("wordCount"),
                lastChapter = o.optString("lastChapter"),
                intro = o.optString("intro"),
                coverUrl = o.optString("coverUrl"),
                bookUrl = o.optString("bookUrl"),
            )
        }

        fun catalogOf(raw: String): List<Explorable> {
            val text = raw.trim()
            if (text.isBlank()) return emptyList()
            return when {
                text.startsWith("[") -> fromJsonArray(text)
                else -> fromPlainText(text)
            }
        }

        private fun fromJsonArray(text: String): List<Explorable> = runCatching {
            val arr = org.json.JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val title = o.optString("title").trim()
                val url = o.optString("url").trim()
                // 分组标题：url 为空，只做视觉分隔
                if (title.isBlank() || url.isBlank()) null else Explorable(title, url)
            }
        }.getOrDefault(emptyList())

        private fun fromPlainText(text: String): List<Explorable> {
            // `&&` 和换行都是分隔符；名称与地址用 `::` 隔开
            val parts = text.split("\n", "&&")
            return parts.mapNotNull { line ->
                val t = line.trim()
                if (t.isBlank()) return@mapNotNull null
                val idx = t.indexOf("::")
                if (idx <= 0) return@mapNotNull null
                val title = t.substring(0, idx).trim().trimStart('*', '-', '#')
                val url = t.substring(idx + 2).trim()
                if (title.isBlank() || url.isBlank()) null else Explorable(title, url)
            }
        }
    }
}

/**
 * 详情页规则。
 *
 * [init] 是预处理规则（AllInOne 正则或 js 返回 JSON），只在它能跑通时生效：
 * 跑通后其余字段被当作该 JSON 的 key 取值（见 `@get:` 的用法）。
 */
data class RuleBookInfo(
    val init: String = "",
    val name: String = "",
    val author: String = "",
    val kind: String = "",
    val wordCount: String = "",
    val lastChapter: String = "",
    val intro: String = "",
    val coverUrl: String = "",
    val tocUrl: String = "",
    /** 允许用户改书名/作者（详情页优先于搜索页）。 */
    val canReName: Boolean = true,
) {
    companion object {
        fun from(o: JSONObject?): RuleBookInfo {
            if (o == null) return RuleBookInfo()
            return RuleBookInfo(
                init = o.optString("init"),
                name = o.optString("name"),
                author = o.optString("author"),
                kind = o.optString("kind"),
                wordCount = o.optString("wordCount"),
                lastChapter = o.optString("lastChapter"),
                intro = o.optString("intro"),
                coverUrl = o.optString("coverUrl"),
                tocUrl = o.optString("tocUrl"),
                canReName = o.optString("canReName").toBooleanStrictOrNull() ?: true,
            )
        }
    }
}

/** 目录规则。 */
data class RuleToc(
    val chapterList: String = "",
    val chapterName: String = "",
    val chapterUrl: String = "",
    val updateTime: String = "",
    /** 用 [isVip] 判断章节是否受限；结果非空即视为 VIP/付费。 */
    val isVip: String = "",
    val isPay: String = "",
    /** 卷标题（`isVolume` 为真的条目不是正文章节）。 */
    val isVolume: String = "",
    /** 目录下一页规则，可返回单个 url 或 url 数组。 */
    val nextTocUrl: String = "",
) {
    companion object {
        fun from(o: JSONObject?): RuleToc {
            if (o == null) return RuleToc()
            return RuleToc(
                chapterList = o.optString("chapterList"),
                chapterName = o.optString("chapterName"),
                chapterUrl = o.optString("chapterUrl"),
                updateTime = o.optString("updateTime"),
                isVip = o.optString("isVip"),
                isPay = o.optString("isPay"),
                isVolume = o.optString("isVolume"),
                nextTocUrl = o.optString("nextTocUrl"),
            )
        }
    }
}

/** 正文规则。 */
data class RuleContent(
    val content: String = "",
    /** 正文分页的下一页地址；也可返回数组一次取多页。 */
    val nextContentUrl: String = "",
    /** 去广告/去水印的循环替换正则。 */
    val replaceRegex: String = "",
    /** `DEFAULT` / `FULL`：图片是否拉满宽度。仅展示用。 */
    val imageStyle: String = "DEFAULT",
    /** 嗅探资源正则（音频源用），文本源不涉及。 */
    val sourceRegex: String = "",
    /** 需要 WebView 模拟点击才能拿到正文时的脚本，本项目不支持，仅记录提示。 */
    val webJs: String = "",
) {
    companion object {
        fun from(o: JSONObject?): RuleContent {
            if (o == null) return RuleContent()
            return RuleContent(
                content = o.optString("content"),
                nextContentUrl = o.optString("nextContentUrl"),
                replaceRegex = o.optString("replaceRegex"),
                imageStyle = o.optString("imageStyle").ifBlank { "DEFAULT" },
                sourceRegex = o.optString("sourceRegex"),
                webJs = o.optString("webJs"),
            )
        }
    }
}
