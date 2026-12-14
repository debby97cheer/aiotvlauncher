package com.aiotvlauncher.data.drama

import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 本地解密器：把 CENC 加密的 MP4 转成普通 MP4。
 *
 * ## 为什么需要它
 * 红果的短剧是 **ISO/IEC 23001-7 `cenc`（AES-128-CTR）** 加密的：
 * - 样本条目是 `encv` / `enca`，带 `sinf`→`schm`(cenc) / `tenc`(isProtected=1, ivSize=8)
 * - 每帧的 IV 在 `senc` 里
 * - **但没有 `pssh` 盒子**
 *
 * 最后一点是致命的：ExoPlayer 的 ClearKey DRM 会话需要 `pssh` 来构造 key request，
 * 没有它连会话都建不起来，于是样本被当成明文解析 → `Invalid NAL length`。
 * 这也是我一开始用 `DefaultDrmSessionManager` 失败的真实原因，不是配置写错。
 *
 * ## 做法（和 guoapp 的思路一致，只是不依赖 ffmpeg）
 * 1. 整集下载到缓存
 * 2. 解析 moov 里的 stbl：`stsz`(样本大小) + `stco`(块偏移) + `stsc`(样本→块) + `senc`(每帧 IV)
 * 3. 按 AES-128-CTR 逐帧解密，原地写回 `mdat`
 * 4. 把每个 `tenc.default_isProtected` 从 1 改成 0
 *    —— 只改这一个字节，播放器就会把这些样本当明文，容器结构完全不用重建
 * 5. 返回本地文件路径，交给 ExoPlayer 播
 *
 * ## 边界
 * - 只支持 `cenc`（AES-CTR）+ `senc` 每帧 IV；不支持 `cbcs`（AES-CBC）
 * - 只支持非分片 MP4（moov 在前，stbl 完整）。红果目前都是这种
 * - 任何一步不符合预期都返回明确错误，不猜、不硬解
 */
object DramaLocalDecoder {

    private const val TAG = "DramaDecode"

    /** 解密结果。 */
    data class Result(val file: File, val bytes: Long)

    /**
     * 下载并解密。
     *
     * @param keyHex 32 位 hex 内容密钥
     * @param onProgress 0f–1f，下载阶段回报
     */
    suspend fun decode(
        context: Context,
        url: String,
        keyHex: String,
        headers: Map<String, String> = emptyMap(),
        onProgress: (Float, String) -> Unit = { _, _ -> },
    ): Result = withContext(Dispatchers.IO) {
        val key = parseKey(keyHex)
            ?: throw DramaException("内容密钥格式不对（需要 32 位 hex）", configError = true)

        val dir = File(context.cacheDir, "drama_dec").apply { mkdirs() }
        // 用 URL 的路径段做 key，同一集重复播放可直接复用
        val stamp = url.hashCode().toUInt().toString(16) + keyHex.take(8)
        val out = File(dir, "ep_$stamp.mp4")
        if (out.exists() && out.length() > 1024) {
            return@withContext Result(out, out.length())
        }

        val raw = File(dir, "ep_$stamp.enc")
        onProgress(0.02f, "正在下载本集…")
        download(url, headers, raw) { p ->
            onProgress(0.02f + p * 0.68f, "正在下载本集 ${(p * 100).toInt()}%")
        }

        onProgress(0.72f, "正在解析加密信息…")
        val plan = runCatching { buildPlan(raw) }.getOrElse { e ->
            raw.delete()
            throw if (e is DramaException) e else DramaException(
                "解析加密信息失败：${e.message ?: e.javaClass.simpleName}",
                cause = e,
            )
        }

        onProgress(0.76f, "正在解密 ${plan.sampleCount} 帧…")
        runCatching { decryptInPlace(raw, plan, key) }.getOrElse { e ->
            raw.delete()
            throw DramaException("解密失败：${e.message ?: e.javaClass.simpleName}", cause = e)
        }

        // 把 tenc.isProtected 置 0：让播放器把样本当明文
        runCatching { neutralizeProtection(raw, plan.tencProtectBytes) }

        onProgress(0.98f, "准备播放…")
        if (out.exists()) out.delete()
        if (!raw.renameTo(out)) {
            raw.copyTo(out, overwrite = true)
            raw.delete()
        }
        onProgress(1f, "就绪")
        Result(out, out.length())
    }

    /** 清掉某部剧的解密缓存。 */
    fun clearCache(context: Context): Int {
        val dir = File(context.cacheDir, "drama_dec")
        val files = dir.listFiles() ?: return 0
        var n = 0
        files.forEach { if (it.delete()) n++ }
        return n
    }

    // ───────────────────── 下载 ─────────────────────

    private fun download(
        url: String,
        headers: Map<String, String>,
        target: File,
        onProgress: (Float) -> Unit,
    ) {
        val client = TlsCompat.builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val req = okhttp3.Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
            // 部分 CDN 要求 Range 才回 200 全量；不写 Range 更稳
        }.build()
        val resp = client.newCall(req).execute()
        resp.use { r ->
            if (!r.isSuccessful) {
                throw DramaException("下载失败（HTTP ${r.code}）", retryable = r.code >= 500)
            }
            val body = r.body ?: throw DramaException("下载失败：响应为空", retryable = true)
            val total = body.contentLength()
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        if (!target.exists() || target.length() < 1024) {
            throw DramaException("下载到的文件异常（${target.length()} 字节）", retryable = true)
        }
    }

    // ───────────────────── MP4 解析 ─────────────────────

    /**
     * 一帧的索引：它在文件里的位置、长度、解密 IV。
     *
     * 对外暴露（而不是 private）是为了让 [DramaStreamProxy] 能复用同一份解析结果，
     * 在线代理只解密"播放器要的那一段"，不必重复实现 MP4 解析。
     */
    class TrackPlan(
        val sampleOffsets: LongArray,
        val sampleSizes: IntArray,
        val sampleIvs: Array<ByteArray>,
    )

    class Index(
        val tracks: List<TrackPlan>,
        /** 每个 tenc 的「isProtected 那一个字节」的文件偏移。 */
        val tencProtectBytes: List<Long>,
    ) {
        val sampleCount: Int get() = tracks.sumOf { it.sampleOffsets.size }
    }

    /** 解析出「每帧在哪、多大、用什么 IV」。 */
    private fun buildPlan(file: File): Index {
        RandomAccessFile(file, "r").use { raf ->
            val tencProtectBytes = ArrayList<Long>()
            val tracks = ArrayList<TrackPlan>()

            // 只扫 moov：它可能不在文件头，先找 top-level box
            var p = 0L
            val len = raf.length()
            var moovStart = -1L
            var moovEnd = -1L
            while (p + 8 <= len) {
                raf.seek(p)
                val size = readU32(raf)
                val type = readType(raf)
                var body = p + 8
                var boxSize = size.toLong()
                if (size == 1) { // 64 位长度
                    boxSize = raf.readLong()
                    body = p + 16
                } else if (size == 0) {
                    boxSize = len - p
                }
                if (boxSize < 8) break
                if (type == "moov") { moovStart = body; moovEnd = p + boxSize }
                p += boxSize
            }
            if (moovStart < 0) throw DramaException("这不是有效的 MP4（找不到 moov）")

            // 遍历 trak
            eachBox(raf, moovStart, moovEnd) { type, body, end ->
                if (type == "trak") decodeTrak(raf, body, end, tracks, tencProtectBytes)
            }
            if (tracks.isEmpty()) throw DramaException("没有找到可解密的音视频轨道")
            return Index(tracks, tencProtectBytes)
        }
    }

    /**
     * 从一段字节缓冲里解析索引（供在线代理用）。
     *
     * 代理只会抓文件头/尾，拿不到整文件，所以这里先把缓冲写成临时文件再复用 [buildPlan]。
     * 为什么不重写一份纯内存解析：`buildPlan` 里的 stsc/stco 循环、tenc 扫描都很绕，
     * 复制一份必然会两边不一致。写个临时文件（最多 2 MB）换正确性，这笔账划算。
     */
    fun buildIndex(buf: ByteArray): Index? = runCatching {
        val tmp = File.createTempFile("drama_idx_", ".bin")
        try {
            tmp.writeBytes(buf)
            buildPlan(tmp)
        } finally {
            tmp.delete()
        }
    }.getOrNull()

    private fun decodeTrak(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        tracks: MutableList<TrackPlan>,
        tencProtectBytes: MutableList<Long>,
    ) {
        // 先定位 stbl
        var stblStart = -1L
        var stblEnd = -1L
        eachBox(raf, start, end) { type, body, e ->
            if (type == "mdia") eachBox(raf, body, e) { t2, b2, e2 ->
                if (t2 == "minf") eachBox(raf, b2, e2) { t3, b3, e3 ->
                    if (t3 == "stbl") { stblStart = b3; stblEnd = e3 }
                }
            }
        }
        if (stblStart < 0) return

        var sampleSizes: IntArray? = null
        var chunkOffsets: LongArray? = null
        var stsc: List<IntArray> = emptyList()
        var sencBody = -1L
        var sencFlags = 0
        var sencCount = 0
        var stsdStart = -1L
        var stsdEnd = -1L

        eachBox(raf, stblStart, stblEnd) { type, body, e ->
            when (type) {
                "stsz" -> {
                    raf.seek(body + 4)
                    val uniform = readU32(raf)
                    val count = readU32(raf)
                    sampleSizes = if (uniform != 0) IntArray(count) { uniform }
                    else IntArray(count) { readU32(raf) }
                }
                "stco" -> {
                    raf.seek(body + 4)
                    val n = readU32(raf)
                    chunkOffsets = LongArray(n) { readU32(raf).toLong() and 0xFFFFFFFFL }
                }
                "co64" -> {
                    raf.seek(body + 4)
                    val n = readU32(raf)
                    chunkOffsets = LongArray(n) { raf.readLong() }
                }
                "stsc" -> {
                    raf.seek(body + 4)
                    val n = readU32(raf)
                    stsc = (0 until n).map { IntArray(3) { _ -> readU32(raf) } }
                }
                "senc" -> {
                    sencBody = body
                    raf.seek(body)
                    raf.readUnsignedByte() // version
                    sencFlags = ((raf.readUnsignedByte().toInt() shl 16) or
                        (raf.readUnsignedByte().toInt() shl 8) or
                        raf.readUnsignedByte().toInt())
                    sencCount = readU32(raf)
                }
                "stsd" -> { stsdStart = body; stsdEnd = e }
            }
        }

        if (sencBody < 0 || sencCount <= 0) return
        if (sencFlags and 0x1 != 0) {
            throw DramaException("这一集用了子样本加密（subsample），当前解密器不支持", configError = false)
        }

        // tenc 在 stsd → encv/enca → sinf → tenc，用字节扫描定位（比逐层解析样本条目稳）
        val ivSize = scanTenc(raf, stsdStart, stsdEnd, tencProtectBytes)
        if (ivSize != 8 && ivSize != 16) {
            throw DramaException("不支持的 IV 长度（$ivSize 字节）")
        }

        // 用已知 ivSize 读 senc 的每帧 IV
        val ivs = ArrayList<ByteArray>(sencCount)
        raf.seek(sencBody)
        raf.readUnsignedByte()
        raf.skipBytes(3)
        readU32(raf)
        for (i in 0 until sencCount) {
            // CENC：8 字节 IV 要放在计数器的高 8 字节（前 8 字节），低 8 字节留 0。
            // 放反了也能"解密"出数据，但全是乱码——实测解出来的样本没有 NAL 头，
            // 播放器报 CONTAINER_MALFORMED。这里的位置是拿真实文件比对出来的。
            val iv = ByteArray(16)
            raf.readFully(iv, 0, ivSize)
            ivs.add(iv)
        }

        val sizes = sampleSizes ?: return
        val chunks = chunkOffsets ?: return
        if (stsc.isEmpty() || ivs.isEmpty()) return

        val offsets = LongArray(sizes.size)
        var sample = 0
        for (i in stsc.indices) {
            val firstChunk = stsc[i][0]
            val perChunk = stsc[i][1]
            val lastChunk = if (i + 1 < stsc.size) stsc[i + 1][0] - 1 else chunks.size
            for (c in firstChunk..lastChunk) {
                if (c - 1 >= chunks.size) break
                var off = chunks[c - 1]
                for (k in 0 until perChunk) {
                    if (sample >= sizes.size || sample >= ivs.size) break
                    offsets[sample] = off
                    off += sizes[sample]
                    sample++
                }
            }
        }
        if (sample == 0) return
        tracks.add(TrackPlan(offsets, sizes, ivs.toTypedArray()))
    }

    /**
     * 在 stsd 范围内扫出所有 `tenc` 并记录其 body 偏移，返回 ivSize。
     *
     * 为什么用扫而不是逐层解析：`encv`/`enca` 的样本条目头长度随视觉/音频类型不同
     * （视频 78 字节、音频 28 字节），硬编码偏移很容易错位。`tenc` 在文件里出现次数极少，
     * 扫一遍再校验字段合理性，比精确解析更不容易出错。
     */
    private fun scanTenc(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        out: MutableList<Long>,
    ): Int {
        if (start < 0 || end <= start) return 0
        val size = (end - start).toInt()
        if (size <= 0 || size > 4 * 1024 * 1024) return 0
        val buf = ByteArray(size)
        raf.seek(start)
        raf.readFully(buf)
        var ivSize = 0
        var i = 0
        val tag = byteArrayOf('t'.code.toByte(), 'e'.code.toByte(), 'n'.code.toByte(), 'c'.code.toByte())
        while (i + 16 < buf.size) {
            if (buf[i] == tag[0] && buf[i + 1] == tag[1] && buf[i + 2] == tag[2] && buf[i + 3] == tag[3]) {
                val body = i + 4
                if (i - 4 >= 0) {
                    val ver = buf[body].toInt()
                    if (ver == 0 || ver == 1) {
                        // tenc 各版本字段排布有细微差异，两个候选都试，
                        // 取「isProtected ∈ {0,1} 且 ivSize ∈ {8,16}」的那个。
                        // v0（红果用的）正确位置是 body+6 / body+7。
                        for (delta in intArrayOf(0, 1)) {
                            val pProtected = body + 6 + delta
                            val pIv = body + 7 + delta
                            if (pIv >= buf.size) continue
                            val isProtected = buf[pProtected].toInt() and 0xFF
                            val iv = buf[pIv].toInt() and 0xFF
                            if (isProtected in 0..1 && (iv == 8 || iv == 16)) {
                                out.add(start + pProtected)
                                ivSize = iv
                                break
                            }
                        }
                    }
                }
            }
            i++
        }
        return ivSize
    }

    /** 遍历 [start,end) 内的同级 box。 */
    private inline fun eachBox(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        action: (type: String, body: Long, end: Long) -> Unit,
    ) {
        var p = start
        while (p + 8 <= end) {
            raf.seek(p)
            val size = readU32(raf)
            val type = readType(raf)
            var body = p + 8
            var boxSize = size.toLong()
            if (size == 1) {
                boxSize = raf.readLong(); body = p + 16
            } else if (size == 0) {
                boxSize = end - p
            }
            if (boxSize < 8 || p + boxSize > end) return
            action(type, body, p + boxSize)
            p += boxSize
        }
    }

    // ───────────────────── 解密 ─────────────────────

    private fun decryptInPlace(file: File, plan: Index, key: ByteArray) {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        val keySpec = SecretKeySpec(key, "AES")
        RandomAccessFile(file, "rw").use { raf ->
            for (track in plan.tracks) {
                val n = track.sampleOffsets.size
                for (i in 0 until n) {
                    val size = track.sampleSizes[i]
                    if (size <= 0) continue
                    val off = track.sampleOffsets[i]
                    if (off + size > raf.length()) continue
                    val data = ByteArray(size)
                    raf.seek(off)
                    raf.readFully(data)
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(track.sampleIvs[i]))
                    val plain = cipher.doFinal(data)
                    raf.seek(off)
                    raf.write(plain)
                }
            }
        }
        Log.i(TAG, "解密完成：${plan.sampleCount} 帧")
    }

    /** 把每个 tenc 的 isProtected 字节置 0 —— 播放器就会把样本当明文。 */
    private fun neutralizeProtection(file: File, protectBytes: List<Long>) {
        if (protectBytes.isEmpty()) return
        RandomAccessFile(file, "rw").use { raf ->
            protectBytes.forEach { pos ->
                raf.seek(pos)
                raf.write(0)
            }
        }
        Log.i(TAG, "已清除 ${protectBytes.size} 处加密标记")
    }

    // ───────────────────── 小工具 ─────────────────────

    private fun readU32(raf: RandomAccessFile): Int {
        val b = ByteArray(4)
        raf.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).int
    }

    private fun readType(raf: RandomAccessFile): String {
        val b = ByteArray(4)
        raf.readFully(b)
        return String(b, Charsets.US_ASCII)
    }

    internal fun parseKey(hex: String): ByteArray? {
        val clean = hex.trim().removePrefix("0x").removePrefix("0X")
        if (clean.length != 32) return null
        return runCatching {
            ByteArray(16) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }
}
