package com.aiotvlauncher.data.reader.legado

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.providers.ProviderCatalog

/**
 * 书源自检：不开 UI，直接用真实网络跑一遍「搜索 → 详情 → 目录 → 正文」。
 *
 * ## 为什么需要它
 * TV 界面上做端到端验证要遥控器一路点过去，既慢又容易因为一次误点把结果判断错。
 * 自检把整条链路跑在后台，一行 logcat 就能看出每一步是成功还是失败在哪一环。
 *
 * ## 只在调试构建里执行
 * 用 `BuildConfig.DEBUG` 控制调用点，正式包不会因为自检打网络请求。
 */
internal object LegadoSelfCheck {

    private const val TAG = "LegadoSelfCheck"

    /**
     * 跑一次完整链路。
     *
     * @param query 搜索关键词
     * @return 分段报告（每行一步）
     */
    suspend fun run(source: LegadoReaderSource, query: String = "系统"): String = buildString {
        val book = source.source
        appendLine("源：${book.name}（${book.url}）")
        appendLine("类型：${if (book.isComic) "漫画" else "文本"}")

        // 0. 限制项
        val limits = source.limitations()
        if (limits.isNotEmpty()) appendLine("限制：${limits.joinToString("；")}")

        // 1. 分类
        val cats = runCatching { source.catalogs() }.getOrElse {
            appendLine("分类 ✗ ${it.message}")
            emptyList()
        }
        appendLine("分类 ✓ ${cats.size} 个" + if (cats.isEmpty()) "" else "：${cats.take(5).joinToString(",") { it.name }}")

        // 2. 搜索
        val entries = runCatching {
            source.entries(ProviderCatalog(id = "search", name = "搜索", kind = source.kind), 1, query)
        }.getOrElse {
            appendLine("搜索 ✗ ${it.message}")
            emptyList()
        }
        appendLine("搜索 ✓ 「$query」→ ${entries.size} 条")
        entries.take(3).forEach {
            appendLine("   · ${it.title} | ${it.author ?: "-"} | ${it.id}")
        }

        // 搜索没结果时退到「发现页第一本」：很多源的搜索接口需要签名/登录，
        // 但发现页是公开的。这条兜底能验证目录/正文是否可用。
        var first = entries.firstOrNull()
        if (first == null) {
            appendLine("搜索无结果，改从发现页取第一本")
            val cat = cats.firstOrNull()
            if (cat == null) {
                appendLine("发现 ✗ 没有可用分类")
                return@buildString
            }
            val found = runCatching { source.entries(cat, 1, null) }.getOrElse {
                appendLine("发现 ✗ ${it.message}")
                emptyList()
            }
            appendLine("发现 ✓ 「${cat.name}」→ ${found.size} 条")
            found.take(3).forEach {
                appendLine("   · ${it.title} | ${it.author ?: "-"} | ${it.id}")
            }
            first = found.firstOrNull()
        }
        val picked = first ?: return@buildString

        // 3. 详情
        val detail = runCatching { source.detail(picked) }.getOrElse {
            appendLine("详情 ✗ ${it.message}")
            null
        }
        if (detail == null) {
            appendLine("详情 ✗ 返回 null")
            return@buildString
        }
        appendLine(
            "详情 ✓ ${detail.title} | 作者=${detail.author ?: "-"} | 章数=${detail.chapterCount ?: 0} | " +
                "封面=${if (detail.poster.isNullOrBlank()) "无" else "有"} | 简介=${detail.desc?.length ?: 0} 字"
        )

        // 4. 目录
        val chapters = runCatching { source.chapters(detail) }.getOrElse {
            appendLine("目录 ✗ ${it.message}")
            emptyList()
        }
        appendLine("目录 ✓ ${chapters.size} 章")
        chapters.take(3).forEach { appendLine("   · [${it.index}] ${it.title}") }
        val ch = chapters.firstOrNull() ?: return@buildString

        // 5. 正文 / 图片
        if (book.isComic) {
            val pages = runCatching { source.images(ch, detail) }.getOrElse {
                appendLine("图片 ✗ ${it.message}")
                null
            }
            appendLine("图片 " + if (pages == null) "✗ 空" else "✓ ${pages.images.size} 页")
            pages?.images?.take(2)?.forEach { appendLine("   · $it") }
        } else {
            val content = runCatching { source.content(ch, detail) }.getOrElse {
                appendLine("正文 ✗ ${it.message}")
                null
            }
            if (content == null) {
                appendLine("正文 ✗ 空")
            } else {
                appendLine("正文 ✓ ${content.paragraphs.size} 段，${content.paragraphs.sumOf { it.length }} 字")
                content.paragraphs.take(2).forEach { appendLine("   · ${it.take(60)}") }
            }
        }
    }

    /**
     * 逐步探测：返回每一步能否跑通，给 UI 做「这一步不可用」的标记。
     *
     * 和 [run] 的区别：[run] 产出一份给人看的报告，[probe] 产出结构化结果给界面用。
     * 界面不需要知道"为什么"（那是 logcat 的事），只需要知道"能不能点"。
     */
    suspend fun probe(source: LegadoReaderSource, query: String = "系统"): Probe = buildProbe(source, query)

    /** 各环节可用性。 */
    data class Probe(
        val searchOk: Boolean = false,
        val searchCount: Int = 0,
        val detailOk: Boolean = false,
        val tocOk: Boolean = false,
        val tocCount: Int = 0,
        val contentOk: Boolean = false,
        /** 第一个失败的环节及原因。 */
        val firstFailure: String? = null,
    ) {
        /** 能不能用来读书（正文/图片这一环最重要）。 */
        val readable: Boolean get() = searchOk && detailOk && tocOk && contentOk
    }

    private suspend fun buildProbe(source: LegadoReaderSource, query: String): Probe {
        var p = Probe()
        var entries = runCatching {
            source.entries(ProviderCatalog(id = "search", name = "搜索", kind = source.kind), 1, query)
        }.getOrElse {
            emptyList()
        }
        // 搜索接口挂了/要签名时，退到发现页取第一本 —— 用户关心的是"能不能读"，
        // 不是"搜索服务器是否活着"。
        if (entries.isEmpty()) {
            val cat = runCatching { source.catalogs() }.getOrNull()?.firstOrNull()
            if (cat != null) {
                entries = runCatching { source.entries(cat, 1, null) }.getOrDefault(emptyList())
            }
        }
        if (entries.isEmpty()) {
            return p.copy(firstFailure = "搜索/发现都没结果（规则可能过期或接口要签名）")
        }
        p = p.copy(searchOk = true, searchCount = entries.size)

        val detail = runCatching { source.detail(entries.first()) }.getOrElse {
            return p.copy(firstFailure = "详情：${it.message}")
        }
        if (detail == null) return p.copy(firstFailure = "详情：返回空")
        p = p.copy(detailOk = true)

        val chapters = runCatching { source.chapters(detail) }.getOrElse {
            return p.copy(firstFailure = "目录：${it.message}")
        }
        if (chapters.isEmpty()) return p.copy(firstFailure = "目录：没取到章节")
        p = p.copy(tocOk = true, tocCount = chapters.size)

        val ch = chapters.first()
        val ok = if (source.source.isComic) {
            runCatching { source.images(ch, detail) }.getOrNull()?.images?.isNotEmpty() == true
        } else {
            runCatching { source.content(ch, detail) }.getOrNull()?.paragraphs?.isNotEmpty() == true
        }
        return if (ok) p.copy(contentOk = true) else p.copy(firstFailure = "正文：这一章取不到内容")
    }
}
