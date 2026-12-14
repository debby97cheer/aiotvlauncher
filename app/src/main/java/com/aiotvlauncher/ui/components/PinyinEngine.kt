package com.aiotvlauncher.ui.components

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log

/**
 * 轻量拼音候选引擎，两张表：
 * - assets/pinyin.tsv   「音节 → 常用汉字」（396 音节 / 3521 字），管单字候选
 * - assets/phrases.tsv  「全拼 → 首字母 → 词/成语/影视名」（tools/gen_phrases.py 生成），管词语候选
 *
 * 键盘输入匹配优先级：
 * 1. 输入是合法音节 → 单字候选（li → 力里李…）
 * 2. 全拼整串命中词语（liulang → 流浪）
 * 3. 全拼是词语前缀（liulangd → 流浪地球）
 * 4. 首字母整串/前缀命中（lldq → 流浪地球；lld → 流浪地球…）
 * 5. 音节前缀（bia → bian）与音节拆分（lian → li + an）兜底
 *
 * 不联网、不依赖系统 IME。
 */
object PinyinEngine {

    private const val TAG = "Pinyin"
    private const val PHRASES_LIMIT = 400 // 每个拼音/首字母键下最多保留的词数

    private var syllables: Map<String, String>? = null
    private var phrasesByPinyin: Map<String, List<String>>? = null
    private var phrasesByInitials: Map<String, List<String>>? = null

    @Volatile
    private var loading = false

    fun load(context: Context) {
        if (syllables != null || loading) return
        loading = true
        val t0 = android.os.SystemClock.elapsedRealtime()

        val syl = runCatching {
            context.assets.open("pinyin.tsv").bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val parts = line.split('\t')
                    if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                        parts[0] to parts[1]
                    } else null
                }.toMap()
            }
        }.getOrElse {
            Log.w(TAG, "拼音表加载失败：${it.message}")
            emptyMap()
        }

        // phrases.tsv 三列：全拼 \t 首字母 \t 词
        val byPinyin = HashMap<String, MutableList<String>>()
        val byInitials = HashMap<String, MutableList<String>>()
        runCatching {
            context.assets.open("phrases.tsv").bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size < 3) return@forEach
                    val (full, initials, word) = listOf(parts[0], parts[1], parts[2])
                    if (full.isBlank() || initials.isBlank() || word.isBlank()) return@forEach
                    byPinyin.getOrPut(full) { ArrayList() }.let {
                        if (it.size < PHRASES_LIMIT) it.add(word)
                    }
                    if (initials.length >= 2) {
                        byInitials.getOrPut(initials) { ArrayList() }.let {
                            if (it.size < PHRASES_LIMIT) it.add(word)
                        }
                    }
                }
            }
        }.onFailure { Log.w(TAG, "词库加载失败：${it.message}") }

        syllables = syl
        phrasesByPinyin = byPinyin
        phrasesByInitials = byInitials
        loading = false
        Log.i(
            TAG,
            "拼音表就绪：${syl.size} 音节 · ${byPinyin.size} 全拼键 · ${byInitials.size} 首字母键，" +
                "耗时 ${android.os.SystemClock.elapsedRealtime() - t0} ms",
        )
    }

    fun ready(): Boolean = !syllables.isNullOrEmpty()

    /**
     * 根据已输入的拼音串给出候选（单字或词语，最多 [limit] 个）。
     * 空串返回空；完全匹配不到返回空列表（键盘显示原拼音）。
     */
    fun candidates(input: String, limit: Int = 24): List<String> {
        val syl = syllables ?: return emptyList()
        val key = input.lowercase().trim()
        if (key.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>(limit * 2)

        // 1) 合法音节：单字优先（保持老手感），后面再跟词语/首字母补充
        if (syl.containsKey(key)) {
            syl.getValue(key).forEach { if (out.size < limit) out.add(it.toString()) }
        }

        // 2) 全拼整串命中词语
        phrasesByPinyin?.get(key)?.let { words ->
            words.forEach { if (out.size < limit) out.add(it) }
        }

        if (out.size >= limit) return out.toList()

        // 3) 全拼前缀命中（还没打全：liulangd → 流浪地球）。短的拼音排前面
        if (key.length >= 3) {
            phrasesByPinyin?.entries
                ?.filter { it.key.length > key.length && it.key.startsWith(key) }
                ?.sortedWith(compareBy({ it.key.length }, { it.key }))
                ?.take(12)
                ?.forEach { (_, words) -> words.forEach { if (out.size < limit) out.add(it) } }
        }

        // 4) 首字母整串 / 前缀命中（lldq → 流浪地球）
        if (out.size < limit && key.length >= 2) {
            phrasesByInitials?.get(key)?.let { words ->
                words.forEach { if (out.size < limit) out.add(it) }
            }
        }
        if (out.size < limit && key.length >= 2) {
            phrasesByInitials?.entries
                ?.filter { it.key.length > key.length && it.key.startsWith(key) }
                ?.sortedBy { it.key.length }
                ?.take(10)
                ?.forEach { (_, words) -> words.take(4).forEach { if (out.size < limit) out.add(it) } }
        }

        if (out.isNotEmpty()) return out.toList()

        // 5) 单字兜底：音节前缀（bia → bian）与音节拆分（lian → li + an）
        val prefixHits = syl.entries
            .filter { it.key.startsWith(key) && it.key.length - key.length <= 2 }
            .sortedBy { it.key.length }
            .flatMap { it.value.toList() }
            .distinct()
        if (prefixHits.isNotEmpty()) return prefixHits.take(limit).map { it.toString() }

        for (cut in key.length - 1 downTo 1) {
            val head = key.substring(0, cut)
            if (syl.containsKey(head) && syl.containsKey(key.substring(cut))) {
                return syl.getValue(head).take(limit).map { it.toString() }
            }
        }
        return emptyList()
    }

    /**
     * 首字母联想（搜索页用）：输入 lldq，返回 流浪地球 等词。
     * 整串命中排最前，其次前缀命中；影视名在生成时已排到同键首位。
     */
    fun suggestByInitials(query: String, limit: Int = 8): List<String> {
        val byInitials = phrasesByInitials ?: return emptyList()
        val key = query.lowercase().trim()
        if (key.length < 2) return emptyList()
        val out = LinkedHashSet<String>(limit)
        byInitials[key]?.forEach { if (out.size < limit) out.add(it) }
        if (out.size < limit) {
            byInitials.entries
                .filter { it.key.length > key.length && it.key.startsWith(key) }
                .sortedBy { it.key.length }
                .take(8)
                .forEach { (_, words) -> words.take(2).forEach { if (out.size < limit) out.add(it) } }
        }
        return out.toList()
    }

    /** 有没有可能拼出这个前缀（用来判断该不该切到候选态）。 */
    fun hasPrefix(input: String): Boolean {
        val syl = syllables ?: return false
        val key = input.lowercase().trim()
        if (key.isEmpty()) return false
        if (syl.containsKey(key)) return true
        if (syl.keys.any { it.startsWith(key) }) return true
        phrasesByPinyin?.keys?.let { keys -> if (keys.any { it.startsWith(key) }) return true }
        phrasesByInitials?.keys?.let { keys -> if (keys.any { it.startsWith(key) }) return true }
        return false
    }
}
