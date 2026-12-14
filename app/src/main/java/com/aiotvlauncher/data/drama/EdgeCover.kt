package com.aiotvlauncher.data.drama

import android.content.Context
import android.net.Uri
import com.aiotvlauncher.data.diag.LogFacade as Log
import android.util.LruCache
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import com.aiotvlauncher.data.tvbox.Http
import okio.Buffer
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 「黄果（HGhub 线路）」的封面解密。
 *
 * ## 为什么需要单独一层
 * 这条线路的站点把封面图当**二进制资源**下发：URL 长得像 `.../xxx.jpg`，
 * Content-Type 也是 `binary/octet-stream`，但真正的字节是 AES-128-CBC 密文
 * （HGhub 的 `src-tauri/src/media.rs` 里写死了 key / iv 并在本地协议里解）。
 * 直接把它丢给 Coil，得到的是「下载成功但解码失败」——海报墙全是空白。
 *
 * 实测（2026-11-11，thu.adihsppe.cc）：174816 字节密文 → 解密后 174813 字节，
 * 头 `FF D8 FF E0`、尾 `FF D9`，是标准 JPEG。
 *
 * ## 为什么不走「本地 HTTP 服务」那条路
 * HGhub 是 Tauri 应用，没有别的办法把字节交给 WebView，只能起自定义协议。
 * 我们的图片加载器是 Coil，可以注册一个 Fetcher：把 `hgimg:<原始地址>` 这种
 * 稳定的伪协议交给这里，取字节 → 解密 → 交给解码器。
 * 好处是**模型字符串跨进程/跨重启都有效**（不会像 `127.0.0.1:随机端口` 那样失效），
 * 书架、下载记录里存的封面地址不用改写。
 */
object EdgeCover {

    private const val TAG = "EdgeCover"

    /** 伪协议前缀：`hgimg:https://...`。 */
    const val PREFIX = "hgimg:"

    /** 站点封面的 AES-128-CBC 参数（与上游实现一致，公开在 HGhub 源码里）。 */
    private val KEY = "f5d965df75336270".toByteArray(Charsets.US_ASCII)
    private val IV = "97b60394abc2fbe1".toByteArray(Charsets.US_ASCII)

    /**
     * 内存缓存：一张 1080p 封面 170KB 左右，48 张约 8MB。
     *
     * N1 只有 2GB 内存、Java 堆上限 256MB，不能无限缓存；而海报墙一屏十来张，
     * 48 张足够覆盖滚动时的来回。
     */
    private val memory = object : LruCache<String, ByteArray>(48) {
        override fun sizeOf(key: String, value: ByteArray): Int = 1
    }

    /** 把原始封面地址包成 Coil 能识别的模型；非 http 地址原样返回。 */
    fun model(url: String?): String? {
        if (url.isNullOrBlank()) return null
        // 不是 http 的（相对路径 / 空串 / 已经是别的伪协议）不该被当成密文封面处理，
        // 原样交给 Coil，免得把一个本来能显示的图弄丢。
        if (!url.startsWith("http", ignoreCase = true)) return url
        return PREFIX + url
    }

    /** 从模型里还原原始地址。 */
    fun unwrap(model: String): String =
        if (model.startsWith(PREFIX)) model.removePrefix(PREFIX) else model

    /**
     * 取解密后的图片字节；失败返回 null（调用方决定是显示占位还是报错）。
     *
     * [urlOrModel] 既接受裸的 http 地址，也接受 `hgimg:` 包过的模型（内部会拆）。
     *
     * 磁盘缓存按「原始 URL 的 md5」存，URL 里带 auth_key 会轮换，
     * 所以同一张图在密钥换掉后会重新下一份——可以接受（图片本身是静态的）。
     */
    suspend fun load(context: Context, urlOrModel: String): ByteArray? {
        val url = unwrap(urlOrModel)
        memory.get(url)?.let { return it }
        val file = cacheFile(context, url)
        if (file.exists() && file.length() > 0) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes != null) {
                memory.put(url, bytes)
                return bytes
            }
        }
        val raw = runCatching { Http.getBytes(url) }
            .onFailure { Log.w(TAG, "封面下载失败 ${url.take(80)}：${it.message}") }
            .getOrNull() ?: return null
        val bytes = decrypt(raw) ?: raw
        runCatching {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
        memory.put(url, bytes)
        return bytes
    }

    /** AES-128-CBC 解密；不是密文（长度不对 / padding 错）时返回 null。 */
    private fun decrypt(raw: ByteArray): ByteArray? {
        if (raw.isEmpty() || raw.size % 16 != 0) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(KEY, "AES"),
                IvParameterSpec(IV),
            )
            cipher.doFinal(raw)
        }.onFailure { Log.d(TAG, "不是密文或解密失败（按原样使用）：${it.message}") }
            .getOrNull()
    }

    /** 识别明文图片头（JPEG / PNG / WebP / GIF / BMP / AVIF / SVG），不是明文图片时返回 null。 */
    fun detectPlainImageMime(head: ByteArray): String? {
        if (head.size < 4) return null
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        val b2 = head[2].toInt() and 0xFF
        val b3 = head[3].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return "image/jpeg"
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return "image/png"
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return "image/gif"
        if (b0 == 0x42 && b1 == 0x4D) return "image/bmp"
        if (head.size >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            head[8].toInt().and(0xFF) == 0x57 && head[9].toInt().and(0xFF) == 0x45 &&
            head[10].toInt().and(0xFF) == 0x42 && head[11].toInt().and(0xFF) == 0x50
        ) return "image/webp"
        if (head.size >= 12 &&
            head[4].toInt().and(0xFF) == 0x66 && head[5].toInt().and(0xFF) == 0x74 &&
            head[6].toInt().and(0xFF) == 0x79 && head[7].toInt().and(0xFF) == 0x70
        ) return "image/avif"
        return null
    }

    /**
     * 通用短剧加密封面自动解码（供 [com.aiotvlauncher.data.tmdb.Images] 拦截器统一调用）：
     * 1. 若已是明文图片直接返回 null（零额外开销）；
     * 2. AES-128-CBC 密文（黄果 AI `pic.qnlycc.cn`、野果 `pic.vojggi.cn`、黄果视频等）→ 解密并识别真实 MIME；
     * 3. 单字节 XOR 掩码的 `data:image/...;base64,...`（如笔盒 `beabox` `*.txt` 使用 `XOR 0x12`，支持任意单字节密钥自动嗅探）；
     * 4. 明文 `data:image/...;base64,...` 直接 Base64 解码。
     */
    fun tryAutoDecodeImage(raw: ByteArray): Pair<ByteArray, String>? {
        if (raw.size < 16) return null
        if (detectPlainImageMime(raw) != null) return null

        // 1) AES-128-CBC（EdgeCover / 黄果 AI / 野果通用密文）
        if (raw.size % 16 == 0) {
            val dec = decrypt(raw)
            if (dec != null) {
                val mime = detectPlainImageMime(dec)
                if (mime != null) return dec to mime
            }
        }

        // 2) 单字节 XOR 掩码或明文的 `data:image/...;base64,...`（笔盒 *.txt = XOR 0x12）
        val prefix = "data:image/"
        val xorKey = (raw[0].toInt() and 0xFF) xor 'd'.code
        var matchesDataUri = true
        for (i in prefix.indices) {
            if (((raw[i].toInt() and 0xFF) xor xorKey) != prefix[i].code) {
                matchesDataUri = false
                break
            }
        }
        if (matchesDataUri) {
            val sb = StringBuilder(raw.size)
            for (b in raw) {
                sb.append(((b.toInt() and 0xFF) xor xorKey).toChar())
            }
            val text = sb.toString()
            val comma = text.indexOf(',')
            if (comma in 12..120 && text.substring(0, comma).contains("base64", ignoreCase = true)) {
                val decoded = decodeBase64Compat(text.substring(comma + 1))
                val mime = detectPlainImageMime(decoded)
                if (decoded.isNotEmpty() && mime != null) {
                    return decoded to mime
                }
            }
        }
        return null
    }

    private fun decodeBase64Compat(raw: String): ByteArray = runCatching {
        android.util.Base64.decode(raw.trim(), android.util.Base64.DEFAULT)
    }.getOrElse {
        runCatching { java.util.Base64.getMimeDecoder().decode(raw.trim()) }.getOrDefault(ByteArray(0))
    }

    private fun cacheFile(context: Context, url: String): File {
        val dir = File(context.filesDir, "edge_covers").apply { mkdirs() }
        val md5 = MessageDigest.getInstance("MD5").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$md5.jpg")
    }
}

/**
 * Coil 的取图入口：只接管 `hgimg:` 前缀。
 *
 * [url] 传的是**去掉前缀的原始地址**，解密在 [EdgeCover.load] 里做。
 */
class EdgeCoverFetcher(
    private val url: String,
    private val options: Options,
) : Fetcher {

    override suspend fun fetch(): SourceResult {
        val bytes = EdgeCover.load(options.context, url)
            ?: throw java.io.IOException("封面解密失败：$url")
        Log.d("EdgeCover", "取图成功 ${url.take(64)} → ${bytes.size}B")
        return SourceResult(
            source = ImageSource(Buffer().write(bytes), options.context),
            mimeType = "image/jpeg",
            dataSource = DataSource.NETWORK,
        )
    }

    /**
     * 注意：**不能**写成 `Fetcher.Factory<String>`。
     *
     * Coil 2.x 自带 `StringMapper : Mapper<String, Uri>`，`AsyncImage(model = "hgimg:…")`
     * 传进来的 String 在查 Fetcher 之前就被映射成 `Uri` 了，按 String 注册的工厂
     * 永远不会被调用（表现为「模型看着对、图就是不出来、连日志都没有」）。
     * 所以这里按 `Uri` 注册；`hgimg:` 是不透明 URI，`toString()` 仍是原串，
     * 去掉前缀即得原始 http 地址。
     */
    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val model = data.toString()
            if (!model.startsWith(EdgeCover.PREFIX)) return null
            return EdgeCoverFetcher(EdgeCover.unwrap(model), options)
        }
    }
}
