package com.aiotvlauncher.data.providers

import com.aiotvlauncher.data.tvbox.Http
import com.aiotvlauncher.data.tvbox.TvBoxStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.text.SimpleDateFormat
import java.util.Locale

data class EpgProgram(
    val channelId: String,
    val title: String,
    val desc: String?,
    val start: Long,
    val stop: Long,
) {
    val isPast: Boolean get() = stop <= System.currentTimeMillis()
    val isLive: Boolean
        get() {
            val now = System.currentTimeMillis()
            return now in start until stop
        }
}

/** 一份解析好的节目单。 */
data class EpgGuide(
    val byId: Map<String, List<EpgProgram>>,
    val names: Map<String, String>,
) {
    val size: Int get() = byId.values.sumOf { it.size }

    /** 先按 tvg-id 精确匹配，再按频道名 / display-name 模糊匹配。 */
    fun forChannel(channel: LiveChannel): List<EpgProgram> {
        channel.tvgId?.lowercase()?.let { byId[it]?.let { return it } }
        byId[channel.name.lowercase()]?.let { return it }
        val norm = normalize(channel.name)
        if (norm.isBlank()) return emptyList()
        val hit = names.entries.firstOrNull { (id, display) ->
            val n = normalize(display)
            n == norm || n.contains(norm) || norm.contains(n) ||
                normalize(id) == norm || normalize(id).contains(norm)
        }
        return hit?.let { byId[it.key.lowercase()] }.orEmpty()
    }

    private fun normalize(raw: String): String = raw.lowercase()
        .replace(Regex("[\\s\\-—_:：.·()（）【】\\[\\]]"), "")
        .replace("综合", "").replace("高清", "").replace("频道", "")
        .replace("卫视", "").replace("电视台", "")
}

/**
 * XMLTV 节目单（EPG）。
 *
 * 地址来自设置页，或者订阅配置里的 epg 字段；相对路径按订阅地址解析。
 * 只解析 channel/display-name 和 programme/title/desc，够 TV 上做「正在播 / 接下来 / 回看」。
 */
object EpgRepository {

    fun url(): String {
        val raw = ProviderHub.epgUrl.trim().ifBlank { TvBoxStore.config?.epg.orEmpty() }.trim()
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://", ignoreCase = true)) return raw
        val base = TvBoxStore.baseUrl.takeIf { it.startsWith("http") }
        return runCatching { LiveRepository.resolve(base, raw) }.getOrDefault(raw)
    }

    suspend fun load(): EpgGuide = withContext(Dispatchers.IO) {
        val address = url()
        if (address.isBlank()) return@withContext EpgGuide(emptyMap(), emptyMap())
        val text = Http.getText(address, timeoutMs = 20000)
        parse(text)
    }

    fun parse(xml: String): EpgGuide {
        if (xml.isBlank() || !xml.contains("<")) return EpgGuide(emptyMap(), emptyMap())
        val byId = LinkedHashMap<String, MutableList<EpgProgram>>()
        val names = LinkedHashMap<String, String>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(xml.reader())

        var channelId: String? = null
        var display: String? = null
        var progChannel = ""
        var progStart = 0L
        var progStop = 0L
        var progTitle = ""
        var progDesc: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name.lowercase(Locale.US)) {
                    "tv" -> Unit
                    "channel" -> {
                        channelId = parser.getAttributeValue(null, "id")
                        display = null
                    }
                    "display-name" -> {
                        if (channelId != null) {
                            display = parser.nextText()
                            event = parser.eventType
                            continue
                        }
                    }
                    "programme" -> {
                        progChannel = parser.getAttributeValue(null, "channel").orEmpty()
                        progStart = parseTime(parser.getAttributeValue(null, "start"))
                        progStop = parseTime(parser.getAttributeValue(null, "stop"))
                        progTitle = ""
                        progDesc = null
                    }
                    "title" -> {
                        progTitle = parser.nextText().trim()
                        event = parser.eventType
                        continue
                    }
                    "desc" -> {
                        progDesc = parser.nextText().trim()
                        event = parser.eventType
                        continue
                    }
                }
            } else if (event == XmlPullParser.END_TAG) {
                when (parser.name.lowercase(Locale.US)) {
                    "channel" -> {
                        if (!channelId.isNullOrBlank()) {
                            names[channelId.lowercase()] = display ?: channelId
                        }
                        channelId = null
                        display = null
                    }
                    "programme" -> {
                        if (progTitle.isNotBlank() && progStart > 0 && progStop > progStart) {
                            val key = progChannel.lowercase()
                            byId.getOrPut(key) { ArrayList() } += EpgProgram(
                                channelId = progChannel,
                                title = progTitle,
                                desc = progDesc,
                                start = progStart,
                                stop = progStop,
                            )
                        }
                    }
                }
            }
            event = parser.next()
        }
        return EpgGuide(byId.mapValues { (_, v) -> v.sortedBy { it.start } }, names)
    }

    /** XMLTV 时间：20261103190000 +0800 / 无时区 / ISO 都尽量认。 */
    private fun parseTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val s = raw.trim()
        val patterns = listOf(
            "yyyyMMddHHmmss Z",
            "yyyyMMddHHmmss",
            "yyyy-MM-dd'T'HH:mm:ssZ",
        )
        for (p in patterns) {
            runCatching {
                SimpleDateFormat(p, Locale.US).parse(s)?.time?.let { return it }
            }
        }
        return s.toLongOrNull()?.let { if (it > 1_000_000_000_000L) it else it * 1000 } ?: 0L
    }

    /**
     * 时移回看：M3U 的 catchup-source 模板拼到直播地址后面。
     * 常见占位符都认：{utc}/{lutc}、${start}/${end}（unix 秒）、${startTime}。
     */
    fun catchupUrl(channel: LiveChannel, program: EpgProgram): String? {
        val tpl = channel.catchup?.takeIf { it.isNotBlank() } ?: return null
        val base = channel.urls.firstOrNull() ?: return null
        val startSec = (program.start / 1000).toString()
        val endSec = (program.stop / 1000).toString()
        val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault())
        val rendered = tpl
            .replace("{utc}", startSec)
            .replace("{lutc}", endSec)
            .replace("\${start}", startSec)
            .replace("\${end}", endSec)
            .replace("\${startUnix}", startSec)
            .replace("\${endUnix}", endSec)
            .replace("\${startTime}", hhmm.format(program.start))
            .replace("\${endTime}", hhmm.format(program.stop))
        return if (rendered.startsWith("?") || rendered.startsWith("&")) base + rendered
        else "$base?$rendered"
    }
}
