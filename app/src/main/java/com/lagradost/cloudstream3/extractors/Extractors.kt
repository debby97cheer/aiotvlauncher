package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * 内置解析器基类集合。
 *
 * 这些类在扩展里是**父类**（`class MyVoe : Voe()`），所以它们必须存在且可实例化，
 * 否则扩展的插件类一加载就 `NoClassDefFoundError`。
 *
 * 解析逻辑只实现"能确定"的部分：
 * 从 embed 页里找 m3u8 / mp4 字面量，或者匹配各站固定的 JSON 字段。
 * 找不到就**不回调**，让上层显示"没有可用线路"，而不是伪造一个播不了的地址。
 */
open class SimpleExtractor(
    open override val name: String,
    open override val mainUrl: String,
) : ExtractorApi() {

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val html = runCatching {
            app.get(url, referer = referer, headers = mapOf("User-Agent" to UA)).text
        }.getOrNull().orEmpty()
        if (html.isBlank()) return

        // 1) 明文 m3u8 / mp4
        val direct = Regex("""["'](https?://[^"']+?\.(?:m3u8|mp4)[^"']*)["']""")
            .findAll(html)
            .map { it.groupValues[1].replace("\\/", "/") }
            .distinct()
            .take(4)
            .toList()

        if (direct.isNotEmpty()) {
            direct.forEach { media ->
                callback(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = media,
                        type = if (media.contains(".m3u8", true)) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) { this.quality = Qualities.Unknown.value }
                )
            }
            return
        }

        // 2) 打包脚本：eval(function(p,a,c,k,e,d)…) 里常藏着地址
        Regex("""eval\(function\(p,a,c,k,e,[dr]\)[\s\S]*?\)\)""").find(html)?.value?.let { packed ->
            val unpacked = com.lagradost.cloudstream3.utils.getAndUnpack(packed).orEmpty()
            Regex("""https?://[^"'\s\\]+?\.(?:m3u8|mp4)[^"'\s\\]*""").findAll(unpacked)
                .map { it.value }
                .distinct()
                .take(4)
                .forEach { media ->
                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = media,
                            type = if (media.contains(".m3u8", true)) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            },
                        )
                    )
                }
        }
    }

    private companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}

open class DoodLaExtractor : SimpleExtractor("DoodLa", "https://dood.la")
open class DoodYtExtractor : SimpleExtractor("DoodYt", "https://dood.yt")
open class FileMoon : SimpleExtractor("FileMoon", "https://filemoon.sx")
open class FilemoonV2 : SimpleExtractor("Filemoon", "https://filemoon.to")
open class Filesim : SimpleExtractor("Filesim", "https://filesim.com")
open class Jeniusplay : SimpleExtractor("Jeniusplay", "https://jeniusplay.com")
open class MixDrop : SimpleExtractor("MixDrop", "https://mixdrop.co")
open class Mp4Upload : SimpleExtractor("Mp4Upload", "https://mp4upload.com")
open class OkRuHTTP : SimpleExtractor("OkRu", "https://ok.ru")
open class OkRuSSL : SimpleExtractor("OkRu", "https://ok.ru")
open class PixelDrain : SimpleExtractor("PixelDrain", "https://pixeldrain.com")
open class StreamSB : SimpleExtractor("StreamSB", "https://sbplay2.com")
open class StreamSB8 : SimpleExtractor("StreamSB", "https://sbfull.com")
open class StreamTape : SimpleExtractor("StreamTape", "https://streamtape.com")
open class StreamWishExtractor : SimpleExtractor("StreamWish", "https://streamwish.to")
open class Streamlare : SimpleExtractor("Streamlare", "https://streamlare.com")
open class VidHidePro : SimpleExtractor("VidHide", "https://vidhidepro.com")
open class VidHidePro6 : SimpleExtractor("VidHide", "https://vidhidepro.com")
open class VidStack : SimpleExtractor("VidStack", "https://vidstack.io")
open class VidhideExtractor : SimpleExtractor("VidHide", "https://vidhide.com")
open class Vidmolyme : SimpleExtractor("Vidmoly", "https://vidmoly.to")
open class Voe : SimpleExtractor("Voe", "https://voe.sx")

open class Hxfile : SimpleExtractor("Hxfile", "https://hxfile.co")
