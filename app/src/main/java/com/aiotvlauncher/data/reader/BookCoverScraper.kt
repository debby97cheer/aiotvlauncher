package com.aiotvlauncher.data.reader

import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 本地书籍封面刮削。
 *
 * ## 为什么要刮
 * 本地导入的 TXT 没有封面，书架上是清一色的灰底书名占位。
 * 用户自己攒的书（比如《诡秘之主》）在网上明明有正式封面，
 * 让书架一直空着不像个阅读 App。
 *
 * ## 数据源选择
 * 用豆瓣的 `subject_suggest` 联想接口：
 * - 返回 JSON，含书名 / 作者 / 封面地址，不用解析 HTML
 * - 中文书覆盖率最高（网络小说、出版物都有条目）
 * - 不需要 key，也不需要登录
 *
 * 封面图片（`img*.doubanio.com`）**必须带 Referer** 才让下（否则 418），
 * 所以这里下载到应用私有目录，而不是把 URL 直接丢给图片库 ——
 * 图片库的请求头我们控制不了，且电视盒子可能没有稳定的外网。
 *
 * ## 匹配策略
 * 只认「书名对得上」的候选，宁可不显示封面，也不给一本小说配一张不相干的图。
 * 作者只在书名分数接近时作为加权项，避免同名不同书。
 */
object BookCoverScraper {

    private const val TAG = "BookCover"

    private const val SUGGEST = "https://book.douban.com/j/subject_suggest?q="
    private const val REFERER = "https://book.douban.com/"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    /** 低于这个分就不采用。 */
    private const val MIN_SCORE = 65

    /** 一个候选。 */
    data class Candidate(
        val title: String,
        val author: String?,
        val coverUrl: String?,
        val score: Int,
    )

    /** 刮削成功的结果。 */
    data class Scraped(
        /** 本地封面路径，`file://...`。 */
        val poster: String,
        /** 匹配到的作者（用户书籍没有作者时正好补上）。 */
        val author: String?,
        /** 匹配到的条目名，用于日志/提示。 */
        val matchedTitle: String,
        val score: Int,
    )

    private val client by lazy {
        TlsCompat.builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 刮一张封面并落到私有目录。
     *
     * @return 本地封面路径与匹配信息；找不到可信条目时返回失败
     */
    suspend fun scrape(
        context: Context,
        title: String,
        author: String? = null,
    ): Result<Scraped> = runCatching {
        val name = title.trim()
        if (name.isBlank()) throw ReaderException("书名为空，跳过封面刮削", configError = true)

        val json = suggest(name) ?: throw ReaderException("封面服务无响应", retryable = true)
        val best = bestCandidate(name, author, json)
            ?: throw ReaderException("没找到匹配「$name」的书籍条目")
        val cover = best.coverUrl?.takeIf { it.isNotBlank() }
            ?: throw ReaderException("条目「${best.title}」没有封面图")

        val file = download(context, cover, name)
        Log.i(TAG, "刮到封面：$name → ${best.title}（${best.score} 分）${file.length()} 字节")
        Scraped(
            poster = "file://${file.absolutePath}",
            author = best.author,
            matchedTitle = best.title,
            score = best.score,
        )
    }

    // ───────────────────── 匹配 ─────────────────────

    /**
     * 从联想结果里挑最可信的一条。
     *
     * 只接受 `type == "b"`（书籍）的条目，避免把同名电影/音乐的海报当封面。
     */
    fun bestCandidate(title: String, author: String?, json: String): Candidate? {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return null
        var best: Candidate? = null
        for (i in 0 until arr.length()) {
            val o: JSONObject = arr.optJSONObject(i) ?: continue
            // b=书籍；没有 type 字段的老响应也允许
            val type = o.optString("type")
            if (type.isNotBlank() && type != "b") continue
            val ct = o.optString("title")
            if (ct.isBlank()) continue
            val ca = o.optString("author_name").takeIf { it.isNotBlank() }
            val score = matchScore(title, author, ct, ca)
            if (score < MIN_SCORE) continue
            if (best == null || score > best!!.score) {
                best = Candidate(
                    title = ct,
                    author = ca,
                    coverUrl = o.optString("pic").takeIf { it.isNotBlank() },
                    score = score,
                )
            }
        }
        return best
    }

    /**
     * 书名 + 作者的匹配分（0-100）。
     *
     * 用"归一化后包含/相等"而不是模糊距离：
     * 联想的候选通常是「诡秘之主 1」「诡秘之主：绯红之月」这类分卷名，
     * 与用户手上的「诡秘之主」是包含关系，直接判等会全部落空。
     */
    fun matchScore(title: String, author: String?, candTitle: String, candAuthor: String?): Int {
        val a = normalize(title)
        val b = normalize(candTitle)
        if (a.isEmpty() || b.isEmpty()) return 0

        val base = when {
            a == b -> 100
            b.startsWith(a) || a.startsWith(b) -> 88
            b.contains(a) || a.contains(b) -> 74
            else -> dice(a, b).let { (it * 80).toInt() }
        }
        if (base <= 0) return 0

        val na = author?.let { normalize(it) }?.takeIf { it.isNotEmpty() }
        val nb = candAuthor?.let { normalize(it) }?.takeIf { it.isNotEmpty() }
        val bonus = when {
            na == null || nb == null -> 0
            na == nb -> 10
            na.contains(nb) || nb.contains(na) -> 6
            // 作者不同：同名的概率远高于同名同作者，必须压下去
            else -> -25
        }
        return (base + bonus).coerceIn(0, 100)
    }

    /** 去掉空白、标点、卷次数字，只留文字。 */
    fun normalize(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch.isWhitespace() -> {}
                ch in '\uFF01'..'\uFF5E' -> {}   // 全角标点
                ch in '\u3000'..'\u303F' -> {}   // 中文标点
                ch in "()[]{}<>《》「」『』【】〈〉·・,.;:!?\"'“”‘’-—_/\\|~`@#\$%^&*+=…".toCharArray() -> {}
                ch.isDigit() -> {}               // 分卷编号，如「诡秘之主 1」
                else -> sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
    }

    /** Sørensen–Dice 二元组相似度，用于兜住"漏字/加字"的书名。 */
    private fun dice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val ga = HashMap<String, Int>()
        for (i in 0 until a.length - 1) {
            val g = a.substring(i, i + 2)
            ga[g] = (ga[g] ?: 0) + 1
        }
        var hit = 0
        var total = 0
        for (i in 0 until b.length - 1) {
            val g = b.substring(i, i + 2)
            total++
            val n = ga[g] ?: 0
            if (n > 0) {
                ga[g] = n - 1
                hit++
            }
        }
        return if (total == 0) 0.0 else 2.0 * hit / (a.length - 1 + b.length - 1)
    }

    // ───────────────────── 网络 ─────────────────────

    private fun suggest(title: String): String? = runCatching {
        val q = URLEncoder.encode(title, "UTF-8")
        val req = Request.Builder()
            .url(SUGGEST + q)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                Log.w(TAG, "联想接口 HTTP ${r.code}")
                return@use null
            }
            r.body?.string()
        }
    }.getOrElse {
        Log.w(TAG, "联想接口失败：${it.message}")
        null
    }

    /**
     * 下载封面到 `filesDir/covers/<md5>.jpg`。
     *
     * 先试大图（`/l/`），失败退回小图（`/s/`）——
     * 电视上的封面显示尺寸约 150×200 dp，大图清晰度明显更好。
     */
    private fun download(context: Context, url: String, bookTitle: String): File {
        val dir = File(context.filesDir, "covers").apply { if (!exists()) mkdirs() }
        val key = md5("$bookTitle|$url")
        val target = File(dir, "$key.jpg")
        if (target.exists() && target.length() > 2048) return target

        val large = url.replace("/view/subject/s/public/", "/view/subject/l/public/")
        val candidates = if (large != url) listOf(large, url) else listOf(url)

        var lastError: Throwable? = null
        for (u in candidates) {
            val bytes = runCatching { fetchBytes(u) }.getOrElse {
                lastError = it
                null
            }
            if (bytes != null && bytes.size > 2048) {
                val tmp = File(dir, "$key.part")
                tmp.writeBytes(bytes)
                if (tmp.renameTo(target)) return target
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
                return target
            }
        }
        throw ReaderException("封面下载失败：${lastError?.message ?: "内容为空"}", retryable = true)
    }

    private fun fetchBytes(url: String): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            // 豆瓣图床不带 Referer 会返回 418
            .header("Referer", REFERER)
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw ReaderException("封面 HTTP ${r.code}", retryable = r.code >= 500)
            val type = r.header("Content-Type").orEmpty()
            if (!type.startsWith("image/", true)) throw ReaderException("封面不是图片：$type")
            return r.body?.bytes()
        }
    }

    private fun md5(s: String): String = runCatching {
        val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        d.joinToString("") { "%02x".format(it) }
    }.getOrDefault(s.hashCode().toString())
}
