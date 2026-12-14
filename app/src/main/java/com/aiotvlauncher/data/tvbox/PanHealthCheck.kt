package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.spider.SpiderLoader
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 网盘登录态 / 凭据 / 配置 / 连通性 / 目录列举 / 下载链路的**只读**体检。
 *
 * 由 `--es pantest all` 触发。只读取 /sdcard/TVBox 下的 txt 凭据与 配置.json，
 * 不写、不删任何文件；目录列举和取链都是 spider 的只读方法。
 * TVBox 的 Spider ABI 没有上传接口，所以上传只做「能力探测」并如实标注，
 * 不会往用户网盘写任何测试数据。
 *
 * 结果以单行 JSON 打到 logcat 的 PanHealth tag，便于汇总成表。
 *
 * 调用契约与宿主 SpiderProvider 保持一致：
 *   1. homeContent(false) 拿 class[].type_id 作为真实目录 id；
 *   2. categoryContent(typeId, pg, false, extend) 列目录，必要时再进一层找视频文件；
 *   3. detailContent(listOf(vodId)) 拿 vod_play_url 里的多段 id；
 *   4. playerContent(flag, id, vipFlags) 换可播地址。
 * 直接拿 vod_id 当 play id 会触发 Pan.playerContent 的多段拆分越界。
 *
 * 阿里和光鸭的 spider 在 API 失败时会静默返回空 list，所以额外直连官方只读 API，
 * 用 HTTP 状态码和响应里的 code/msg 判定凭据是否真被服务端接受（不打印任何凭据明文）。
 */
object PanHealthCheck {

    private const val TAG = "PanHealth"
    private val DIR = File("/sdcard/TVBox")
    private val CONFIG = File("/data/user/0/com.aiotvlauncher/files/Pizazz/配置.json")

    private data class Spec(
        val name: String, val file: String, val spider: String,
        val flag: String, val configKeys: List<String>,
        /** 凭据里必须存在的关键字段（只查键名，不读明文）。 */
        val required: List<String>,
        /** 可选：凭据里的过期时间字段，用于判断是否已过期。 */
        val expireField: String? = null,
        /** homeContent 没给分类时的兜底 tid 候选。阿里要 JSON 数组字符串。 */
        val fallbackTids: List<String> = listOf("0", "", "/", "-1"),
    )

    private val SPECS = listOf(
        Spec("阿里云盘", "aliyun.txt", "PanAli", "阿里",
            listOf("aliQuality", "aliThread"), listOf("user", "oauth", "drive"),
            fallbackTids = listOf("[]", "[{\"shareId\":\"\",\"folder\":\"root\"}]")),
        Spec("123云盘", "cloud123.txt", "Pan123", "123",
            listOf("123Quality"), listOf("AccessToken", "uid", "expire"), "expire"),
        Spec("天翼云盘", "cloud189.txt", "PanTianyi", "天翼",
            listOf("panOrder"), listOf("Cookie", "sessionKey", "accessToken"), "expiresIn"),
        Spec("光鸭云盘", "guangya.txt", "PanGuangya", "光鸭",
            listOf("panOrder"), listOf("token_resp", "deviceid"),
            fallbackTids = listOf("0", "", "/", "-1", "root", "null")),
        Spec("百度网盘", "baidu.txt", "PanBaidu", "百度",
            listOf("baiduQuality", "baiduThread"), listOf("cookie", "userId")),
    )

    private val VIDEO_EXT = listOf(
        ".mp4", ".mkv", ".avi", ".ts", ".mov", ".rmvb", ".flv", ".m3u8", ".webm", ".iso", ".mpg",
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)          // 绕开设备上失效的本地代理
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun run() {
        val cfg = runCatching { JSONObject(CONFIG.readText()) }.getOrNull() ?: JSONObject()
        Log.i(TAG, "=== 体检开始 共 ${SPECS.size} 个网盘 ===")
        SPECS.forEach { spec ->
            val result = runCatching { checkOne(spec, cfg) }
                .getOrElse { JSONObject().put("error", "${it.javaClass.simpleName}: ${it.message}") }
            Log.i(TAG, "RESULT ${spec.name} $result")
        }
        Log.i(TAG, "=== 体检结束 ===")
    }

    private fun checkOne(spec: Spec, cfg: JSONObject): JSONObject {
        val out = JSONObject().put("name", spec.name)

        // 1) 凭据文件：存在性、JSON 合法性、关键字段、过期时间（都不打印明文）
        val cred = JSONObject()
        val f = File(DIR, spec.file)
        cred.put("file", spec.file).put("exists", f.exists()).put("bytes", if (f.exists()) f.length() else 0)
        val body = runCatching { JSONObject(f.readText()) }.getOrNull()
        cred.put("json", body != null)
        if (body != null) {
            cred.put("keys", body.keys().asSequence().toList().joinToString(","))
            cred.put("missing", spec.required.filter { !body.has(it) || body.isNull(it) }.joinToString(","))
            // 只对字符串字段判空：dict / int 字段用 optString 会得到空串，不能算空
            cred.put("empty", spec.required.filter {
                body.opt(it) is String && (body.opt(it) as String).isBlank()
            }.joinToString(","))
            spec.expireField?.let { k ->
                val raw = body.optString(k)
                cred.put("expireRaw", raw.take(24))
                val ts = body.optLong(k, 0L)
                val millis = when {
                    ts > 100_000_000_000L -> ts
                    ts > 1_000_000_000L -> ts * 1000L
                    else -> 0L
                }
                if (millis > 0) cred.put("expired", millis < System.currentTimeMillis())
                else cred.put("expiredNote", "ISO 日期，按文本判读")
            }
        }
        out.put("cred", cred)

        // 2) 配置项是否生效（画质 / 线程 / 盘序）
        val conf = JSONObject()
        spec.configKeys.forEach { k -> conf.put(k, cfg.optString(k)) }
        conf.put("proxyMode", cfg.optString("proxyMode"))
        conf.put("panOrder", cfg.optString("panOrder"))
        conf.put("inPanOrder", cfg.optString("panOrder").contains(
            spec.name.removeSuffix("网盘").removeSuffix("云盘")))
        out.put("config", conf)

        // 3) spider 类是否加载、能否实例化
        val sp = JSONObject().put("class", spec.spider)
        val handle = SpiderLoader.handles.firstOrNull { it.simpleName == spec.spider }
        sp.put("loaded", handle != null)
        val instance = handle?.ensureInstance("")
        sp.put("instance", instance != null)
        if (instance == null) {
            sp.put("error", handle?.lastError ?: "not loaded")
            out.put("spider", sp)
                .put("api", JSONObject().put("done", false))
                .put("home", JSONObject().put("ok", false))
                .put("list", JSONObject().put("ok", false))
                .put("download", JSONObject().put("ok", false))
                .put("upload", JSONObject().put("supported", false))
            return out
        }
        val hasUpload = instance.javaClass.methods.any {
            it.name.contains("upload", true) || it.name.contains("createFile", true)
        }
        out.put("spider", sp)

        // 4) 官方只读 API 直连探测：只对「失败会静默返回空列表」的阿里/光鸭做
        out.put("api", probeApi(spec.name, body, instance))

        // 5) homeContent：拿真实分类 id，同时验证 spider 能否跑起来
        val home = JSONObject()
        val homeRaw = runCatching {
            SpiderLoader.callString(instance, "homeContent", listOf(
                arrayOf<Any?>(false), arrayOf<Any?>(),
            ))
        }.getOrNull().orEmpty()
        val homeRoot = runCatching { JSONObject(homeRaw) }.getOrNull()
        val cats = homeRoot?.optJSONArray("class")
        val tids = mutableListOf<String>()
        if (cats != null) {
            for (i in 0 until cats.length()) {
                val id = cats.optJSONObject(i)?.optString("type_id").orEmpty()
                if (id.isNotBlank() && id !in tids) tids.add(id)
            }
        }
        home.put("ok", homeRaw.isNotBlank() && homeRoot != null)
            .put("classes", tids.size)
            .put("tids", tids.take(4).joinToString("|"))
        out.put("home", home)

        // 6) 目录列举：优先真实分类 id，再用兜底 tid；任一返回非空 list 即通过
        val list = JSONObject()
        var found: JSONArray? = null
        var usedTid = ""
        var lastErr = ""
        val started = System.currentTimeMillis()
        val candidates = (tids.take(4) + spec.fallbackTids).distinct()
        for (tid in candidates) {
            val raw = callCategory(instance, tid)
            if (raw.isBlank()) {
                if (lastErr.isBlank()) lastErr = "categoryContent 空响应（tid=$tid）"
                continue
            }
            val arr = runCatching { JSONObject(raw).optJSONArray("list") }.getOrNull()
            if (arr != null && arr.length() > 0) {
                found = arr; usedTid = tid
                break
            }
            lastErr = runCatching { JSONObject(raw).optString("msg") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: "list 为空（tid=$tid）"
        }
        list.put("ok", found != null)
            .put("count", found?.length() ?: 0)
            .put("tid", usedTid)
            .put("tried", candidates.size)
            .put("ms", System.currentTimeMillis() - started)
            .put("error", if (found != null) "" else lastErr.take(160))
        if (found != null) {
            val items = JSONArray()
            for (i in 0 until minOf(4, found.length())) {
                val o = found.optJSONObject(i) ?: continue
                items.put(JSONObject()
                    .put("id", o.optString("vod_id").take(50))
                    .put("name", o.optString("vod_name").take(36)))
            }
            list.put("items", items.toString())
        }
        out.put("list", list)

        // 7) 下载链路：根目录没视频就进一层子目录找文件，再走 detail -> player
        val (files, from) = collectFiles(instance, found, spec.fallbackTids)
        val dl = JSONObject().put("source", from).put("videoFiles", files.length())
        if (files.length() == 0) {
            dl.put("ok", false).put("error", "目录内没有可测的视频文件（未执行写入）")
        } else {
            var ok = false
            var kind = "无"
            var head = ""
            var detailHead = ""
            var reason = ""
            var tried = 0
            for (i in 0 until minOf(4, files.length())) {
                if (ok) break
                val o = files.optJSONObject(i) ?: continue
                val vodId = o.optString("vod_id")
                if (vodId.isBlank()) continue
                val detail = runCatching {
                    SpiderLoader.callString(instance, "detailContent", listOf(
                        arrayOf<Any?>(listOf(vodId)), arrayOf<Any?>(vodId),
                    ))
                }.getOrNull().orEmpty()
                detailHead = detail.take(120)
                val playUrl = runCatching {
                    JSONObject(detail).optJSONArray("list")
                        ?.optJSONObject(0)?.optString("vod_play_url").orEmpty()
                }.getOrDefault("")
                val ids = playUrl.split("#")
                    .map { it.substringAfter('$', it) }
                    .filter { it.isNotBlank() }
                    .take(2)
                    .ifEmpty { listOf(vodId) }
                for (pid in ids) {
                    tried++
                    val raw = runCatching {
                        SpiderLoader.callString(instance, "playerContent", listOf(
                            arrayOf<Any?>(spec.flag, pid, emptyList<String>()),
                            arrayOf<Any?>(spec.flag, pid),
                        ))
                    }.getOrElse { reason = it.message.orEmpty(); null }.orEmpty()
                    if (raw.isBlank()) { reason = reason.ifBlank { "playerContent 空响应" }; continue }
                    head = raw.take(120)
                    val url = runCatching { JSONObject(raw).optString("url") }.getOrDefault("")
                    if (url.startsWith("http", true)) {
                        ok = true
                        kind = if (url.contains("127.0.0.1")) "本地代理" else "直链"
                        break
                    }
                    reason = runCatching { JSONObject(raw).optString("msg") }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: "返回无 url"
                }
            }
            dl.put("ok", ok).put("urlKind", kind).put("head", head)
                .put("detailHead", detailHead).put("tried", tried)
                .put("error", if (ok) "" else reason.take(160))
        }
        out.put("download", dl)

        // 8) 上传：只读体检，不写入账号
        out.put("upload", JSONObject()
            .put("supported", hasUpload)
            .put("executed", false)
            .put("note", if (hasUpload) "spider 暴露上传方法，但按只读要求未执行" else "TVBox Spider ABI 无上传接口"))
        return out
    }

    private fun callCategory(instance: Any, tid: String): String = runCatching {
        SpiderLoader.callString(instance, "categoryContent", listOf(
            arrayOf<Any?>(tid, "1", false, HashMap<String, String>()),
            arrayOf<Any?>(tid, "1", false),
            arrayOf<Any?>(tid, "1"),
        ))
    }.getOrNull().orEmpty()

    /** 向下最多 3 层找可测文件；优先视频，没有视频时用任意带扩展名的文件测取链。 */
    private fun collectFiles(
        instance: Any,
        root: JSONArray?,
        fallbackTids: List<String>,
    ): Pair<JSONArray, String> {
        val videoList = ArrayList<JSONObject>()
        val otherList = ArrayList<JSONObject>()
        val dirs = java.util.ArrayDeque<String>()
        val seen = HashSet<String>()
        fun absorb(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("vod_name")
                val id = o.optString("vod_id")
                if (id.isBlank()) continue
                if (VIDEO_EXT.any { name.contains(it, true) }) {
                    videoList.add(o)
                } else {
                    // 带扩展名的真文件排在纯文件夹前面，取链才有意义
                    if (name.contains('.')) otherList.add(0, o) else otherList.add(o)
                    if (seen.add(id)) dirs.add(id)
                }
            }
        }
        absorb(root)
        fallbackTids.take(2).forEach { if (seen.add(it)) dirs.add(it) }
        var depth = 0
        var from = "根目录"
        while (depth < 3 && videoList.isEmpty() && dirs.isNotEmpty()) {
            val fid = dirs.removeFirst()
            if (fid.isBlank()) continue
            val arr = runCatching { JSONObject(callCategory(instance, fid)).optJSONArray("list") }
                .getOrNull() ?: continue
            depth++
            absorb(arr)
            from = "第 $depth 层 $fid"
        }
        val picked = JSONArray()
        (if (videoList.isNotEmpty()) videoList else otherList).forEach { picked.put(it) }
        return picked to if (picked.length() > 0) from else "未找到可测文件"
    }

    /** 只读 POST；非 2xx 抛异常，让 probeApi 把真实状态码/错误码带出去。 */
    private fun post(url: String, body: String, headers: Map<String, String>): String {
        val b = Request.Builder().url(url)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
        client.newCall(b.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val code = runCatching { JSONObject(text).optString("code") }.getOrNull().orEmpty()
                throw IllegalStateException("HTTP ${r.code} $code".trim())
            }
            return text
        }
    }

    /**
     * 直连官方只读 API。只记录 HTTP 码与响应里的 code/msg/条目数，
     * 绝不把 token、Cookie 或账号信息写进日志。
     */
    private fun probeApi(name: String, cred: JSONObject?, instance: Any): JSONObject {
        val out = JSONObject().put("done", false)
        if (cred == null) return out.put("error", "凭据不可读")
        try {
            when (name) {
                "阿里云盘" -> {
                    // 凭据里有两份 token：oauth.access_token 已失效（官方 API 401
                    // AccessTokenInvalid），spider 实际用的是 user.access_token。
                    // 上一轮体检取错字段，把「404 uri not exist」误当成接口问题。
                    val tok = cred.optJSONObject("user")?.optString("access_token").orEmpty()
                        .ifBlank { cred.optJSONObject("oauth")?.optString("access_token").orEmpty() }
                    val drive = cred.optJSONObject("drive")?.optString("default_drive_id").orEmpty()
                    if (tok.isBlank()) return out.put("error", "缺 access_token")
                    val head = mapOf(
                        "Authorization" to "Bearer $tok",
                        "Content-Type" to "application/json",
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0 Safari/537.36",
                        "Referer" to "https://www.alipan.com/",
                    )
                    val userRaw = post("https://api.aliyundrive.com/v2/user/get", "{}", head)
                    val user = runCatching { JSONObject(userRaw) }.getOrNull()
                    val listRaw = post(
                        "https://api.aliyundrive.com/adrive/v3/file/list",
                        JSONObject().put("drive_id", drive).put("parent_file_id", "root")
                            .put("limit", 20).put("all", false).toString(), head,
                    )
                    val items = runCatching { JSONObject(listRaw).optJSONArray("items")?.length() ?: -1 }
                        .getOrDefault(-1)
                    out.put("done", true).put("http", 200)
                        .put("code", user?.optString("code").orEmpty())
                        .put("msg", user?.optString("status").orEmpty().take(40))
                        .put("items", items)
                        .put("note", "user.access_token 有效；根目录 $items 项")
                }
                "光鸭云盘" -> {
                    val headers = authHeaders(instance)
                    val body = JSONObject()
                        .put("parentId", "0").put("page", 1)
                        .put("pageSize", 20).put("orderBy", 1).put("sortType", 1).toString()
                    val b = Request.Builder()
                        .url("https://api.guangyapan.com/userres/v1/file/get_file_list")
                        .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    headers.forEach { (k, v) -> runCatching { b.header(k, v) } }
                    client.newCall(b.build()).execute().use { r ->
                        val text = r.body?.string().orEmpty()
                        val j = runCatching { JSONObject(text) }.getOrNull()
                        val dataObj = j?.optJSONObject("data")
                        // 光鸭成功时 data 可能是 {}（根目录空）或 {list:[...]}；
                        // 旧体检只认 data.list，把「空目录」显示成 items=-1 的异常。
                        val n = when {
                            dataObj == null -> -1
                            dataObj.length() == 0 -> 0
                            else -> dataObj.keys().asSequence()
                                .map { dataObj.optJSONArray(it)?.length() ?: 0 }.sum()
                        }
                        out.put("done", true).put("http", r.code)
                            .put("msg", j?.optString("msg").orEmpty().take(90))
                            .put("code", j?.optString("code").orEmpty())
                            .put("items", n)
                            .put("authKeys", headers.keys.joinToString(",").take(80))
                            .put("note", if (n == 0) "鉴权有效，根目录为空" else "根目录 $n 项")
                    }
                }
                else -> out.put("note", "目录列举已直接证明凭据被接受，无需额外直连")
            }
        } catch (e: Exception) {
            out.put("done", true).put("error", "${e.javaClass.simpleName}: ${e.message}".take(150))
        }
        return out
    }

    /** 反射取 spider 自己的鉴权头（含签名 / 设备号），避免自己拼错。 */
    private fun authHeaders(spider: Any): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        runCatching {
            val m = spider.javaClass.declaredMethods.firstOrNull {
                it.name == "auth" && it.parameterTypes.isEmpty()
            } ?: return@runCatching
            m.isAccessible = true
            val r = m.invoke(spider) as? Map<*, *> ?: return@runCatching
            r.forEach { (k, v) -> if (k != null && v != null) out[k.toString()] = v.toString() }
        }
        return out
    }
}
