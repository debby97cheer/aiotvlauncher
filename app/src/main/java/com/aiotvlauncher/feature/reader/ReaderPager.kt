package com.aiotvlauncher.feature.reader

/**
 * 双栏排版的分页计算。
 *
 * ## 为什么需要"分页"
 * 双栏阅读的正确读法是**先读完左栏，再读右栏，然后翻到下一屏**。
 * 如果两栏各自独立滚动，用户会同时看到两段不同的内容，读起来是断的。
 * 所以双栏必须是"一屏 = 左右两栏 = 一页"，翻页推进。
 *
 * ## 为什么允许段落跨栏
 * 早期版本以"整段"为最小单位装箱：一段放不下就整段挪到下一栏。
 * 结果是中文小说里常见的长段落（30~80 字，占 3~6 行）经常导致
 * **每栏只放一两段、页面下半截大片空白**（实测截图非常明显）。
 * 真实电子书是允许段落续排的：一栏排满后在下一栏继续，读者看到的
 * 是连贯的文字流。所以这里改为在段落内部按字符切分。
 *
 * ## 为什么用估算而不是精确测量
 * 精确测量要为每段做一次文本布局（`TextMeasurer`），一章上百段在电视盒子上
 * 有明显掉帧。中文正文 99% 是等宽方块字，用
 * `栏宽 / 字号` 估每行字数已经足够准，再留 8% 余量吸收误差。
 */
object ReaderPager {

    /** 段落之间的间距折算成多少行（对应 UI 里每段上下各 6dp 的 padding）。 */
    private const val PARAGRAPH_SPACING_LINES = 0.4f

    /** 一栏里的一段（可以是某个段落的中间部分）。 */
    data class Segment(
        /** 段落下标。 */
        val para: Int,
        /** 起始字符（含）。 */
        val from: Int,
        /** 结束字符（不含）。 */
        val to: Int,
    ) {
        val isContinuation: Boolean get() = from > 0
    }

    /** 一栏。 */
    data class Column(val segments: List<Segment>)

    /** 一页（左右两栏）。 */
    data class Page(val columns: List<Column>)

    /** 兼容旧调用：按整段装箱（不切段）。 */
    fun paginate(
        count: Int,
        textAt: (Int) -> String,
        charsPerLine: Int,
        linesPerColumn: Int,
        columns: Int = 2,
    ): List<Page> = paginate(
        texts = List(count) { textAt(it) },
        charsPerLine = charsPerLine,
        linesPerColumn = linesPerColumn,
        columns = columns,
    )

    /**
     * 把段落按容量切成一页页，允许段落跨栏续排。
     *
     * @param texts 正文段落
     * @param charsPerLine 每行大概能放几个字（>= 1）
     * @param linesPerColumn 每栏能放几行（>= 1）
     * @param columns 每页几栏（默认 2）
     */
    fun paginate(
        texts: List<String>,
        charsPerLine: Int,
        linesPerColumn: Int,
        columns: Int = 2,
    ): List<Page> {
        val perLine = charsPerLine.coerceAtLeast(1)
        val perPage = columns.coerceAtLeast(1)
        // 半行安全余量：估多只会留白，估少会切掉最后一行
        val budget = (linesPerColumn.coerceAtLeast(1) - 0.5f).coerceAtLeast(1f)

        val pages = ArrayList<Page>()
        var pageCols = ArrayList<Column>()
        var segs = ArrayList<Segment>()
        var used = 0f

        fun flushColumn() {
            if (segs.isNotEmpty()) {
                pageCols.add(Column(segs))
                segs = ArrayList()
            }
            used = 0f
            if (pageCols.size >= perPage) {
                pages.add(Page(pageCols))
                pageCols = ArrayList()
            }
        }

        texts.forEachIndexed { idx, raw ->
            val text = raw.trim()
            if (text.isEmpty()) return@forEachIndexed
            var from = 0
            while (from < text.length) {
                // 剩余不足一行：换栏（换栏后 used 归零，不会死循环）
                if (budget - used < 1f) flushColumn()

                val remainingLines = budget - used
                val rest = text.substring(from)
                val restLines = linesOf(rest, perLine)

                if (restLines <= remainingLines + 0.001f) {
                    segs.add(Segment(idx, from, text.length))
                    used += restLines
                    from = text.length
                } else {
                    // 排不下：按剩余容量切一段放进来，剩下的续到下一栏
                    val capLines = (remainingLines - PARAGRAPH_SPACING_LINES).toInt()
                    val capChars = (capLines * perLine).coerceAtLeast(1)
                    val end = (from + capChars).coerceAtMost(text.length)
                    if (end > from) {
                        segs.add(Segment(idx, from, end))
                        used = budget
                        from = end
                    }
                    flushColumn()
                }
            }
            // 段间距已经算在 linesOf 里，这里不再重复累计
        }

        if (segs.isNotEmpty()) pageCols.add(Column(segs))
        if (pageCols.isNotEmpty()) pages.add(Page(pageCols))
        return pages.ifEmpty { listOf(Page(listOf(Column(emptyList())))) }
    }

    /**
     * 一段占几行。
     *
     * 中文字符按 1 个字宽算；ASCII（英文/数字/标点）按 0.55 个字宽算，
     * 混合排版时不会因为一段英文单词撑爆行数估算。
     */
    fun linesOf(text: String, charsPerLine: Int): Float {
        val perLine = charsPerLine.coerceAtLeast(1)
        var width = 0.0
        for (ch in text) {
            width += if (ch.code < 128) 0.55 else 1.0
        }
        val lines = (width / perLine).toFloat()
        val ceil = if (lines <= 0f) 1f else Math.ceil(lines.toDouble()).toFloat()
        return ceil + PARAGRAPH_SPACING_LINES
    }
}
