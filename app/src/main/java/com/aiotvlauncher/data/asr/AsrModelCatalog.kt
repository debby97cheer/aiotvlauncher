package com.aiotvlauncher.data.asr

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.security.MessageDigest

/**
 * 离线语音识别（ASR）模型目录与下载管理。
 *
 * 模型文件托管在公开静态站，不在 APK 里内置（普通话模型就 ~128MB）。
 * 用户在设置页按需下载到 /sdcard/NextTV/asr/<模型目录>/，下载后校验 SHA256。
 * 这里只保存公开的下载地址与校验值，不含任何第三方代码。
 */
object AsrModelCatalog {

    private const val TAG = "AsrModel"
    private const val HOST = "https://static.iptvorg.cc/asr-models-hosting/asr-models"
    private const val DIR = "asr"

    /** 单个模型文件。kind 决定在 sherpa 配置里放哪个槽位。 */
    data class ModelFile(
        val name: String,
        val url: String,
        val sha256: String,
        val size: Long,
        val kind: Kind,
    ) {
        enum class Kind { ZIPFORMER_CTC, TRANSDUCER_ENCODER, TRANSDUCER_DECODER, TRANSDUCER_JOINER, TOKENS, MOONSHINE_ENCODER, MOONSHINE_DECODER }
    }

    data class ModelSpec(
        val dir: String,
        val label: String,
        val files: List<ModelFile>,
        val sampleRate: Int = 16_000,
        val featureDim: Int = 80,
    )

    private fun zipformer(dir: String, label: String, modelSize: Long, modelHash: String, tokenSize: Long, tokenHash: String) = ModelSpec(
        dir, label, listOf(
            ModelFile("model.int8.onnx", "$HOST/$dir/model.int8.onnx", modelHash, modelSize, ModelFile.Kind.ZIPFORMER_CTC),
            ModelFile("tokens.txt", "$HOST/$dir/tokens.txt", tokenHash, tokenSize, ModelFile.Kind.TOKENS),
        ),
    )

    private fun transducer(dir: String, label: String) = ModelSpec(
        dir, label, listOf(
            ModelFile("encoder.onnx", "$HOST/$dir/encoder.onnx", "d4881c57449d581e0770fd53fa66c2fdc6cd167d92ece7c715e603defc96d9d4", 70_092_599, ModelFile.Kind.TRANSDUCER_ENCODER),
            ModelFile("decoder.onnx", "$HOST/$dir/decoder.onnx", "455ba38466fce8d5a57e7db68a323b684079ca4d9e1dd93a740d9b2429aae3b1", 617_488, ModelFile.Kind.TRANSDUCER_DECODER),
            ModelFile("joiner.onnx", "$HOST/$dir/joiner.onnx", "d406f616736350e2a7df3e39398b78eb2fc1a2ca6973a19d3853fa3227e25b52", 336_817, ModelFile.Kind.TRANSDUCER_JOINER),
            ModelFile("tokens.txt", "$HOST/$dir/tokens.txt", "396dbeb5f4858875690716084f54e90d339679d0ba3e6b5b584f3d7589254d2d", 6_310, ModelFile.Kind.TOKENS),
        ),
        featureDim = 80,
    )

    val SPECS: Map<String, ModelSpec> = mapOf(
        "zh" to zipformer(
            "mandarin-zipformer-ctc", "普通话",
            162_290_887, "24ffdc19ba9aaed5a6a9beaede1e087745217d82425cf4041bca0c696661801e",
            20_628, "6193c7ea1c96d0d9a1e9652789b40d13a8a913b434a5451e93158f5a09fd6652",
        ),
        "yue" to zipformer(
            "cantonese-wenetspeech-ctc", "粤语",
            134_698_500, "201bfd9e12ec4ac9ee3b23c5e071d9fa2381a8b21df317e2e08a170d6f1f55d3",
            85_361, "c7750677a1183606d2fd6f16d792e06e70d9843dba8a0c6e23a9dec78e06977a",
        ),
        "en" to transducer("english-kroko-streaming", "英语"),
        "ja" to ModelSpec(
            "japanese-moonshine-tiny", "日语", listOf(
                ModelFile("encoder_model.ort", "$HOST/japanese-moonshine-tiny/encoder_model.ort", "86ece73812604b9b5f1274b4d1e6eec0d783b96088ff46d49e30a53f881cad73", 13_238_184, ModelFile.Kind.MOONSHINE_ENCODER),
                ModelFile("decoder_model_merged.ort", "$HOST/japanese-moonshine-tiny/decoder_model_merged.ort", "9fcd9b71323a496b307e20dd305c4e9a1b533c7bedd6e4f660e974967dd60bb6", 58_327_272, ModelFile.Kind.MOONSHINE_DECODER),
                ModelFile("tokens.txt", "$HOST/japanese-moonshine-tiny/tokens.txt", "2870d843e14c1e187bf1913a521562a63b53933814bd7f2145120468f494a049", 549_350, ModelFile.Kind.TOKENS),
            ),
            sampleRate = 16_000, featureDim = 80,
        ),
    )

    /**
     * 语言包根目录：优先应用专属外部目录
     * `Android/data/<包名>/files/asr`（无需任何存储权限，卸载时自动清理）。
     *
     * 为什么不放 `/sdcard/NextTV/asr`：真机实测该设备 `MANAGE_EXTERNAL_STORAGE`
     * 为 default（未授予「所有文件访问权限」），写 `/sdcard` 会 mkdirs 失败并报 ENOENT。
     * 语言包属于应用私有数据，放专属目录既稳又不占用户可见空间。
     */
    fun modelDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: File(context.filesDir, "external")
        return File(base, DIR).also {
            if (!it.exists() && !it.mkdirs()) {
                Log.w(TAG, "无法创建语言包目录：${it.absolutePath}")
            }
        }
    }

    fun specDir(context: Context, langCode: String): File? {
        val spec = SPECS[langCode] ?: return null
        return File(modelDir(context), spec.dir)
    }

    /**
     * 语言包是否已就绪（快速检查存在与字节长度匹配，不阻塞主线程）。
     * 完整 SHA-256 校验已在 download() 落盘前强校验，避免在 UI 线程重复对 70–162MB 模型算哈希卡帧。
     */
    fun isReady(context: Context, langCode: String): Boolean {
        val spec = SPECS[langCode] ?: return false
        val dir = specDir(context, langCode) ?: return false
        return spec.files.all { f ->
            val file = File(dir, f.name)
            file.exists() && file.length() == f.size
        }
    }

    /** 完整 SHA-256 校验（仅供后台线程调用）。 */
    fun verifyIntegrity(context: Context, langCode: String): Boolean {
        val spec = SPECS[langCode] ?: return false
        val dir = specDir(context, langCode) ?: return false
        return spec.files.all { f ->
            val file = File(dir, f.name)
            file.exists() && file.length() == f.size && sha256(file).equals(f.sha256, ignoreCase = true)
        }
    }

    fun totalBytes(langCode: String): Long = SPECS[langCode]?.files?.sumOf { it.size } ?: 0L

    /** 下载语言包，进度回调 0..100。任何文件校验失败都会重下并报错。 */
    suspend fun download(
        context: Context,
        langCode: String,
        onProgress: (Int, String) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val spec = SPECS[langCode] ?: error("不支持的语种：$langCode")
            val dir = specDir(context, langCode) ?: error("无法创建模型目录")
            dir.mkdirs()
            var done = 0L
            val total = totalBytes(langCode).coerceAtLeast(1)
            for (f in spec.files) {
                val target = File(dir, f.name)
                if (target.exists() && sha256(target).equals(f.sha256, ignoreCase = true)) {
                    done += f.size
                    onProgress((done * 100 / total).toInt().coerceIn(0, 100), f.name)
                    continue
                }
                onProgress((done * 100 / total).toInt().coerceIn(0, 100), f.name)
                downloadFile(f.url, target) { got, _ ->
                    // 按整体模型大小折算百分比，多个文件时进度连续递进
                    val pct = ((done + got) * 100 / total).toInt().coerceIn(0, 100)
                    onProgress(pct, f.name)
                }
                val actual = sha256(target)
                if (!actual.equals(f.sha256, ignoreCase = true)) {
                    target.delete()
                    error("${f.name} 校验失败（期望 ${f.sha256.take(8)}，实际 ${actual.take(8)}）")
                }
                done += target.length()
                onProgress((done * 100 / total).toInt().coerceIn(0, 100), f.name)
            }
            onProgress(100, "完成")
            Log.w(TAG, "语言包下载完成：$langCode")
            Unit
        }.onFailure { Log.w(TAG, "语言包下载失败 $langCode: ${it.message}") }
    }

    /**
     * 流式下载单个模型文件：边读边写，按 Content-Length 报真实进度。
     *
     * 不用 Http.getBytes 的原因：模型最大 128MB，一次性读入 byte[] 在低内存盒子上
     * 有 OOM 风险，且中途没有任何进度（用户只看到「0%」以为卡死，真机实测确认）。
     */
    private suspend fun downloadFile(url: String, target: File, onBytes: (Long, Long) -> Unit) {
        withContext(Dispatchers.IO) {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
            val req = okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Android) NextTV ASR downloader")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("下载失败 HTTP ${resp.code}：${url.substringAfterLast('/')}")
                val body = resp.body ?: error("下载响应为空")
                val total = body.contentLength()
                var done = 0L
                body.byteStream().use { input ->
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            onBytes(done, total)
                        }
                    }
                }
                if (done <= 0L) error("下载为空：${url.substringAfterLast('/')}")
            }
        }
    }

    fun delete(context: Context, langCode: String): Result<Unit> = runCatching {
        val dir = specDir(context, langCode) ?: error("语种不存在")
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
