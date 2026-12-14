package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.diag.LogFacade as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit

private const val TAG = "CloudShareApi"

/**
 * 网盘**分享链接 → 可播直链**（宿主侧）。
 *
 * ## 为什么要补这一层
 *
 * 对照 FongMi/TV 的 `Spider.java`：`playerContent(flag, id, vipFlags)` 的 id 来自
 * `vod_play_url`，是站点 `detailContent()` 产出的、带 **file_id** 的多段字符串。
 * 而「夸克|推送 / 优惜|推送 …」这类搜索源只给 `pan.xxx/s/<share_id>?pwd=<code>`，
 * 既没网盘 flag 也没 file_id。直接塞给 spider，三类实测都只回鉴权信息、不给 url：
 *
 *  - 夸克：`{"url":[],"header":"{Cookie,Referer,UA}","danmaku":"…9978/proxy?do=danmu…"}`
 *  - UC：  `{"url":[],"format":"…","danmaku":"…"}`
 *  - 迅雷：`{"url":"","msg":"获取播放地址失败"}`（PanXunlei 把链接当 fileId 拼 API）
 *
 * 即**认证链路是通的，缺的只是「分享里到底播哪个文件」**。这里用 spider 已登录的
 * 凭据调官方分享接口列文件、拿 file_id、换下载直链。
 *
 * ## 接口依据
 *
 * - 夸克 / UC 同构，但 4 项配置不同（AList `quark_pan.go` / `uc_pan.go`）：
 *   | | 夸克 | UC |
 *   |---|---|---|
 *   | host | `drive-pc.quark.cn/1/clouddrive` | `pc-api.uc.cn/1/clouddrive` |
 *   | pr | `ucpro` | `UCBrowser` |
 *   | Referer | `pan.quark.cn` | `drive.uc.cn` |
 *   | UA | quark-cloud-drive | uc-cloud-drive |
 *   `POST /share/sharepage/token` → `data.stoken`；
 *   `GET /share/sharepage/detail` → `data.list[].fid` / `share_fid_token`；
 *   `POST /share/sharepage/download` → `data[].download_url`。
 * - 迅雷（AList `xunlei_pan.go`）：`GET /drive/v1/share?share_id=&pass_code=…`
 *   → `files[].id` / `pass_code_token`；分享带 `medias[].link.url` 时直接用，
 *   否则 `/drive/v1/files/{id}?usage=PLAY` → `web_content_link`。
 *
 * 用**独立的 NO_PROXY 客户端**：订阅里配的 `127.0.0.1:7890` 在盒子上常没启动，
 * 走它会让国内网盘 API 直接 ConnectException；独立客户端也不改 Http 的全局状态，
 * 不影响其它来源。只在 [CloudShareResolver] 判定为网盘分享链接时调用。
 */
object CloudShareApi {

    data class Direct(val url: String, val headers: Map<String, String>, val note: String)

    /** 单个 API host 的一组调用参数。 */
    private data class PanConf(
        val hosts: List<String>, val pr: String, val referer: String,
        val ua: String, val cookieFile: String,
    )

    private val QUARK = PanConf(
        hosts = listOf("https://drive-pc.quark.cn", "https://drive.quark.cn"),
        pr = "ucpro", referer = "https://pan.quark.cn",
        ua = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) quark-cloud-drive/3.0.1 Chrome/100.0.4896.160 " +
            "Electron/18.3.5.12 Safari/537.36 Channel/pckk_other_ch",
        cookieFile = "quark_cookie.txt",
    )
    private val UC = PanConf(
        hosts = listOf("https://pc-api.uc.cn", "https://drive.uc.cn"),
        pr = "UCBrowser", referer = "https://drive.uc.cn",
        ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) uc-cloud-drive/2.5.20 Chrome/100.0.4896.160 " +
            "Electron/18.3.5.4 Safari/537.36 Channel/pckk_other_ch",
        cookieFile = "uc_cookie.txt",
    )

    private val VIDEO_EXT = listOf(
        ".mp4", ".mkv", ".avi", ".ts", ".mov", ".m4v", ".rmvb", ".wmv", ".flv", ".m3u8", ".iso",
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    suspend fun resolve(
        flag: String,
        shareUrl: String,
        authHeaders: Map<String, String>,
        spiderInstance: Any? = null,
    ): Direct? = withContext(Dispatchers.IO) {
        val shareId = Regex("""/s/([A-Za-z0-9_-]+)""").find(shareUrl)?.groupValues?.get(1)
            ?: return@withContext null
        val passcode = Regex("""[?&]pwd=([^&#]+)""").find(shareUrl)?.groupValues?.get(1).orEmpty()
        runCatching {
            when (flag) {
                "夸克" -> quarkLike(flag, shareId, passcode, authHeaders, QUARK)
                "UC" -> quarkLike(flag, shareId, passcode, authHeaders, UC)
                "迅雷" -> thunder(flag, shareId, passcode, authHeaders, spiderInstance)
                else -> null
            }
        }.onFailure {
            Log.w(TAG, "$flag 分享解析异常：${it.javaClass.simpleName} ${it.message}")
        }.getOrNull()
    }

    // ---------------- 夸克 / UC ----------------

    private fun quarkLike(
        flag: String, shareId: String, passcode: String,
        auth: Map<String, String>, conf: PanConf,
    ): Direct? {
        val headers = panHeaders(auth, conf)
        if (headers["Cookie"].isNullOrBlank()) {
            Log.w(TAG, "$flag 没有 Cookie（spider 未返回且 ${conf.cookieFile} 不存在），跳过")
            return null
        }
        // 每个 host 独立试：DNS 不通 / 403 都不该中断后面的备选 host。
        for (host in conf.hosts) {
            val r = runCatching { quarkHost(flag, host, shareId, passcode, headers, conf) }
                .onFailure { Log.w(TAG, "$flag $host 失败：${it.javaClass.simpleName} ${it.message}") }
                .getOrNull()
            if (r != null) return r
        }
        return null
    }

    private fun quarkHost(
        flag: String, host: String, shareId: String, passcode: String,
        headers: Map<String, String>, conf: PanConf,
    ): Direct? {
        val base = "$host/1/clouddrive/share/sharepage"
        val common = "pr=${conf.pr}&fr=pc&uc_param_str="
        val tokenBody = JSONObject().put("pwd_id", shareId).put("passcode", passcode).toString()
        val stoken = runCatching { JSONObject(post("$base/token?$common", tokenBody, headers)) }
            .getOrNull()?.optJSONObject("data")?.optString("stoken").orEmpty().replace(" ", "+")
        if (stoken.isBlank()) {
            Log.w(TAG, "$flag $host token 未返回 stoken")
            return null
        }
        // 分享根目录常是单个文件夹，最多再进两层找视频
        var dir = "0"
        var picked: JSONObject? = null
        for (level in 0..2) {
            val list = detailList(base, common, shareId, stoken, dir, headers) ?: break
            if (level == 0) {
                Log.i(TAG, "$flag detail ${list.length()} 项，首项字段=" +
                    list.optJSONObject(0)?.keys()?.asSequence()?.toList())
            }
            picked = pickVideo(list)
            if (picked != null) break
            dir = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                .firstOrNull { it.optBoolean("dir") || it.optString("kind").contains("folder", true) }
                ?.optString("fid").orEmpty()
            if (dir.isBlank()) break
        }
        if (picked == null) {
            Log.w(TAG, "$flag $host 分享里没有可播视频")
            return null
        }
        val dlBody = JSONObject()
            .put("fids", JSONArray().put(picked.optString("fid")))
            .put("pwd_id", shareId)
            .put("stoken", stoken)
            .put("share_fid_tokens", JSONArray().put(picked.optString("share_fid_token")))
            .toString()
        // 该端点在新版 API 上会 404；异常必须吞掉，否则下面的 file/download 兜底走不到。
        val dlRaw = runCatching { post("$base/download?$common", dlBody, headers) }.getOrDefault("")
        var url = extractDownloadUrl(dlRaw)
        if (url.isNullOrBlank()) {
            // `sharepage/download` 在新版 API 上已下线（实测 404）。AList 的 quark_uc
            // 驱动走的是 `/1/clouddrive/file/download`：把 fid 换成自己的下载直链。
            Log.i(TAG, "$flag $host sharepage/download 不可用，改试 file/download")
            // 反编译 w.h()：file/download 的 body 除了 fids 还要 `token`，
            // 那个 token 由 spider 内部的 w.n() 持有（登录态的一部分）。
            val body = JSONObject()
                .put("fids", JSONArray().put(picked.optString("fid")))
            spiderQuarkToken()?.takeIf { it.isNotBlank() }?.let { body.put("token", it) }
            val alt = runCatching {
                post("$host/1/clouddrive/file/download?$common", body.toString(), headers)
            }.getOrDefault("")
            Log.i(TAG, "$flag file/download -> ${alt.take(160)}")
            url = extractDownloadUrl(alt)
        }
        if (url.isNullOrBlank()) {
            // 官方直链端点都不可用：把 fid 组装成 Pan.playerContent 的多段 id，
            // 让 spider 用它自己的下载/代理链路出直链（与迅雷 5 段 id 同一思路）。
            val via = quarkViaSpider(flag, shareId, picked, stoken, passcode)
            if (via != null) return Direct(via, headers, "$flag spider 直链")
            Log.w(TAG, "$flag $host 未拿到下载直链")
            return null
        }
        Log.i(TAG, "$flag 解析成功（${picked.optString("file_name").take(40)}）")
        return Direct(url, headers, "$flag 分享直链")
    }

    /** spider 内部 `merge.b.w.e().n()` 返回的夸克播放 token（登录后才非空）。 */
    private fun spiderQuarkToken(): String? = runCatching {
        val loader = com.aiotvlauncher.data.spider.SpiderLoader.handles
            .firstOrNull { it.simpleName == "Pan" }?.ensureInstance("")?.javaClass?.classLoader
            ?: return null
        val cls = Class.forName("com.github.catvod.spider.merge.b.w", true, loader)
        val singleton = cls.getDeclaredMethod("e").apply { isAccessible = true }.invoke(null)
        cls.getDeclaredMethod("n").apply { isAccessible = true }.invoke(singleton) as? String
    }.onFailure { Log.w(TAG, "取夸克 token 失败：${it.message}") }.getOrNull()

    /** 夸克/UC 的 `w.s(ids[], flag)` 用多段 id；不同版本字段顺序不同，逐个试。 */
    private fun quarkViaSpider(
        flag: String, shareId: String, file: JSONObject, stoken: String, passcode: String,
    ): String? = runCatching {
        val handle = com.aiotvlauncher.data.spider.SpiderLoader.handles
            .firstOrNull { it.simpleName == "Pan" } ?: return null
        val instance = handle.ensureInstance("") ?: return null
        val fid = file.optString("fid")
        val tok = file.optString("share_fid_token")
            .ifBlank { file.optString("fid_token") }
            .ifBlank { stoken }
        // 反编译 w.s（夸克）/ B.q（UC）与 F/a.a：
        //   ids[0]=fileId、ids[1]=shareId、ids[2]=fileToken，
        //   内部以 F/a.a(site, ids[1], ids[0], ids[2]) 生成
        //   `?do=pan&site=..&shareId=..&fileId=..&fileToken=..`（Java 模式）。
        // 之前按 shareId+fid+token 传，三个字段全部错位，spider 只能回 url:[]。
        val candidates = listOf(
            listOf(fid, shareId, tok),
            listOf(fid, shareId, stoken),
            listOf(fid, shareId, passcode),
            listOf(fid, shareId, tok, "", stoken),
            listOf(shareId, fid, tok), // 旧顺序兜底，兼容其它 jar 版本
        )
        for (parts in candidates) {
            val id = parts.joinToString("+")
            val raw = com.aiotvlauncher.data.spider.SpiderLoader.callString(
                instance, "playerContent",
                listOf(
                    arrayOf<Any?>(flag, id, emptyList<String>()),
                    arrayOf<Any?>(flag, id),
                ),
            ) ?: continue
            // 返回里带完整 Cookie/Authorization，别整段进日志
            Log.i(TAG, "$flag 多段 id 返回 url=${
                runCatching { JSONObject(raw).opt("url").toString().take(120) }.getOrDefault("?")
            } keys=${
                runCatching { JSONObject(raw).keys().asSequence().toList() }.getOrDefault(emptyList())
            }")
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            // 成功时 url 可能是字符串，也可能是多画质数组（空数组 = 没解出来）
            val u = when (val v = root.opt("url")) {
                is org.json.JSONArray -> (0 until v.length()).map { v.optString(it) }
                    .firstOrNull { it.startsWith("http", true) }.orEmpty()
                else -> root.optString("url")
            }
            if (u.startsWith("http")) {
                Log.i(TAG, "$flag 多段 id 取到直链（${parts.joinToString("+") { if (it.length > 8) it.take(6) + "…" else it }}）")
                return u
            }
        }
        // 夸克 w.s 的 w.h() 是异步取链（内部 new Thread 后立即 return），首次调用
        // 只回 url:[]；UC 的 B.q 是同步的，所以同一份 id 只有 UC 能拿到 url 数组。
        // 但 F/a.a 在 Java 模式下的产物是固定的 do=pan 本地代理地址，而 Pan.proxy(Map)
        // 的 F/a.c 明确支持 quark / uc / ali / baidu / xunlei，直接构造等价地址即可，
        // 不必等 spider 的后台线程。与迅雷 5 段 id 的产出是同一条链路。
        val site = if (flag.contains("UC", true)) "uc" else "quark"
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        val built = "http://127.0.0.1:9978/proxy?do=pan&site=$site" +
            "&shareId=${enc(shareId)}&fileId=${enc(fid)}&fileToken=${enc(tok)}"
        Log.i(TAG, "$flag playerContent 未同步给 url，构造 do=pan 地址（site=$site）")
        return built
    }.onFailure { Log.w(TAG, "$flag 多段 id 取链失败：${it.message}") }.getOrNull()

    private fun detailList(
        base: String, common: String, shareId: String, stoken: String,
        pdirFid: String, headers: Map<String, String>,
    ): JSONArray? {
        val url = "$base/detail?$common" +
            "&pwd_id=$shareId&stoken=${java.net.URLEncoder.encode(stoken, "UTF-8")}" +
            "&pdir_fid=$pdirFid&force=0&_page=1&_size=100&_fetch_banner=1&_fetch_share=1&_fetch_total=1" +
            "&_sort=file_type%3Aasc%2Cupdated_at%3Adesc"
        return runCatching { JSONObject(get(url, headers)) }
            .getOrNull()?.optJSONObject("data")?.optJSONArray("list")
    }

    private fun pickVideo(list: JSONArray): JSONObject? {
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val name = o.optString("file_name").ifBlank { o.optString("name") }
            if (VIDEO_EXT.any { name.contains(it, true) }) return o
        }
        return null
    }

    private fun extractDownloadUrl(raw: String): String? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val data = root.opt("data") ?: return null
        if (data is JSONArray) {
            for (i in 0 until data.length()) {
                val u = data.optJSONObject(i)?.optString("download_url").orEmpty()
                if (u.startsWith("http")) return u
            }
        }
        if (data is JSONObject) {
            val u = data.optString("download_url").ifBlank { data.optString("url") }
            if (u.startsWith("http")) return u
        }
        return root.optString("download_url").takeIf { it.startsWith("http") }
    }

    private fun panHeaders(auth: Map<String, String>, conf: PanConf): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        auth.forEach { (k, v) -> if (v.isNotBlank()) out[k] = cleanHeader(v) }
        fun find(name: String): String? = out.entries.firstOrNull { it.key.equals(name, true) }?.value
        if (find("Cookie").isNullOrBlank()) {
            val cookie = runCatching { File("/sdcard/TVBox", conf.cookieFile).readText().trim() }
                .getOrDefault("").let(::cleanHeader)
            if (cookie.isNotBlank()) out["Cookie"] = cookie
        }
        out["Referer"] = conf.referer
        out["Origin"] = conf.referer
        out["User-Agent"] = conf.ua
        out["Content-Type"] = "application/json;charset=UTF-8"
        out["Accept"] = "application/json, text/plain, */*"
        return out
    }

    /** OkHttp 的 header 值只允许 ASCII 可打印字符；UC cookie 文件里可能带中文注释。 */
    private fun cleanHeader(raw: String): String = buildString {
        raw.forEach { c -> if (c.code in 0x20..0x7e) append(c) }
    }.trim()

    // ---------------- 迅雷 ----------------

    private fun thunder(
        flag: String, shareId: String, passcode: String,
        auth: Map<String, String>, spiderInstance: Any?,
    ): Direct? {
        var headers = thunderHeaders(auth, spiderInstance)
        if (headers.values.all { it.isBlank() }) {
            Log.w(TAG, "$flag 拿不到鉴权头（登录态未就绪）")
            return null
        }
        Log.i(TAG, "$flag 鉴权头字段=${headers.keys.toList()}")
        val base = "https://api-pan.xunlei.com/drive/v1"
        val q = "share_id=$shareId&pass_code=$passcode&limit=100&pass_code_token=" +
            "&page_token=&thumbnail_size=SIZE_SMALL"
        val h = headers + ("Referer" to "https://pan.xunlei.com")
        var raw = runCatching { get("$base/share?$q", h) }.getOrElse {
            Log.w(TAG, "$flag /share 请求失败：${it.message}")
            return null
        }
        // captcha_invalid：spider 内部的验证码令牌过期，调它自己的刷新入口后重试一次。
        if (raw.contains("captcha_invalid")) {
            Log.i(TAG, "$flag captcha 失效，尝试刷新 spider 令牌")
            refreshThunderToken(spiderInstance)
            headers = thunderHeaders(emptyMap(), spiderInstance)
            raw = runCatching { get("$base/share?$q", headers + ("Referer" to "https://pan.xunlei.com")) }
                .getOrElse { return null }
        }
        val root = runCatching { JSONObject(raw) }.getOrNull()
        if (root == null) {
            Log.w(TAG, "$flag /share 不是 JSON：${raw.take(200)}")
            return null
        }
        if (root.has("error")) {
            Log.w(TAG, "$flag /share 返回错误：${raw.take(240)}")
            return null
        }
        val status = root.optString("share_status")
        if (status.isNotBlank() && !status.equals("OK", true)) {
            Log.w(TAG, "$flag share_status=$status ${root.optString("message")}")
            return null
        }
        val files = root.optJSONArray("files") ?: root.optJSONObject("data")?.optJSONArray("files")
        val first = files?.optJSONObject(0)
        val direct = first?.optJSONArray("medias")?.let { m ->
            (0 until m.length()).mapNotNull { i ->
                m.optJSONObject(i)?.optJSONObject("link")?.optString("url")
            }.firstOrNull { it.startsWith("http") }
        }
        if (!direct.isNullOrBlank()) {
            Log.i(TAG, "$flag 分享接口直接返回直链")
            return Direct(direct, headers, "$flag 分享直链")
        }
        val fileId = first?.optString("id").orEmpty()
        if (fileId.isNotBlank()) {
            // TVBox 原生链路：Pan.playerContent 的迅雷分支 X.J 读 ids[0..4]，
            // 用 share_id + file_id + 提取码做 share/restore 转存并出直链。
            // 直接拼 5 段 id 交回 spider，比宿主重写它的签名/代理/轮询可靠得多。
            val viaSpider = thunderViaSpider(shareId, fileId, passcode)
            if (viaSpider != null) {
                Log.i(TAG, "$flag 经 spider.playerContent(5 段 id) 取到直链")
                return Direct(viaSpider, headers, "$flag 转存直链")
            }
            // 兜底：分享文件 id 有时可直接当自己网盘文件读
            val fileRaw = runCatching {
                get("$base/files/$fileId?space=&usage=PLAY&thumbnail_size=SIZE_LARGE&_magic=2021&with=url",
                    headers + ("Referer" to "https://pan.xunlei.com"))
            }.getOrDefault("")
            val link = runCatching { JSONObject(fileRaw) }.getOrNull()
                ?.optString("web_content_link").orEmpty()
            if (link.startsWith("http")) {
                Log.i(TAG, "$flag 通过 fileId 取到 web_content_link")
                return Direct(link, headers, "$flag 文件直链")
            }
            Log.w(TAG, "$flag fileId=$fileId 未取到 web_content_link：${fileRaw.take(200)}")
        }
        return null
    }

    /** 把「share_id + file_id + 空 + 空 + 提取码」交回 Pan spider，复用它的 restore 链路。 */
    private fun thunderViaSpider(shareId: String, fileId: String, passcode: String): String? = runCatching {
        val handle = com.aiotvlauncher.data.spider.SpiderLoader.handles
            .firstOrNull { it.simpleName == "Pan" } ?: return null
        val instance = handle.ensureInstance("") ?: return null
        val five = listOf(shareId, fileId, "", "", passcode).joinToString("+")
        val raw = com.aiotvlauncher.data.spider.SpiderLoader.callString(
            instance, "playerContent",
            listOf(
                arrayOf<Any?>("迅雷", five, emptyList<String>()),
                arrayOf<Any?>("迅雷", five),
            ),
        ) ?: return null
        Log.i(TAG, "迅雷 5 段 id playerContent=${raw.take(240)}")
        JSONObject(raw).optString("url").takeIf { it.startsWith("http") }
    }.onFailure { Log.w(TAG, "迅雷 5 段 id 取链失败：${it.message}") }.getOrNull()

    private fun thunderLoader(spiderInstance: Any?): ClassLoader? = spiderInstance?.javaClass?.classLoader

    /** 迅雷鉴权头：优先用 spider 自己的 `auth(String)`（带签名 + captcha token）。 */
    private fun thunderHeaders(auth: Map<String, String>, spiderInstance: Any?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        auth.forEach { (k, v) -> if (v.isNotBlank()) out[k] = cleanHeader(v) }
        // 反编译 PanXunlei：`private static Map auth(String action)`，link()/listDir()
        // 都靠它生成 Authorization / x-captcha-token / x-device-id / 签名。
        // 而 X.m().r() 只有 Origin/X-Client-Id 这类基础头，直接拿去请求会 400 captcha_invalid。
        runCatching {
            val cls = spiderInstance?.javaClass
            val m = cls?.declaredMethods?.firstOrNull {
                it.name == "auth" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            }
            if (m != null) {
                m.isAccessible = true
                val signed = m.invoke(null, "GET:/drive/v1/share") as? Map<*, *>
                signed?.forEach { (k, v) ->
                    if (k is String && v is String && v.isNotBlank()) out[k] = cleanHeader(v)
                }
                Log.i(TAG, "迅雷 spider.auth() 返回 ${out.size} 个头：${out.keys.toList()}")
            }
        }.onFailure { Log.w(TAG, "反射迅雷 auth() 失败：${it.message}") }
        if (out.any { it.key.equals("Authorization", true) }) return out
        // 退回 spider 的公共头（可能只够匿名接口用，但总比没有强）
        runCatching {
            val loader = thunderLoader(spiderInstance) ?: return out
            val cls = Class.forName("com.github.catvod.spider.merge.b.X", true, loader)
            val singleton = cls.getDeclaredMethod("m").apply { isAccessible = true }.invoke(null)
            val map = cls.getDeclaredMethod("r").apply { isAccessible = true }.invoke(singleton) as? Map<*, *>
            map?.forEach { (k, v) ->
                if (k is String && v is String && v.isNotBlank()) out[k] = cleanHeader(v)
            }
        }.onFailure { Log.w(TAG, "反射取迅雷鉴权头失败：${it.javaClass.simpleName} ${it.message}") }
        return out
    }

    /** `X.P()` 是 spider 自带的「迅雷 token 已过期，准备刷新」入口。 */
    private fun refreshThunderToken(spiderInstance: Any?) {
        runCatching {
            val loader = thunderLoader(spiderInstance) ?: return
            val cls = Class.forName("com.github.catvod.spider.merge.b.X", true, loader)
            val singleton = cls.getDeclaredMethod("m").apply { isAccessible = true }.invoke(null)
            cls.declaredMethods.firstOrNull { it.name == "P" && it.parameterTypes.isEmpty() }
                ?.apply { isAccessible = true }?.invoke(singleton)
            Log.i(TAG, "迅雷令牌刷新已触发")
        }.onFailure { Log.w(TAG, "迅雷令牌刷新失败：${it.message}") }
    }

    // ---------------- 极简 HTTP（强制直连） ----------------

    private fun get(url: String, headers: Map<String, String>): String = request(url, null, headers)

    private fun post(url: String, body: String, headers: Map<String, String>): String =
        request(url, body, headers)

    private fun request(url: String, body: String?, headers: Map<String, String>): String {
        val builder = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> runCatching { header(k, v) } }
        }
        if (body != null) {
            builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${text.take(240)}")
            return text
        }
    }
}
