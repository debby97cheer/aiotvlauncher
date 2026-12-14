package com.aiotvlauncher.data.reader.legado

import com.aiotvlauncher.data.diag.LogFacade as Log
import app.cash.quickjs.QuickJs
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * 书源规则里的 JS 运行时。
 *
 * ## 为什么是 QuickJS 而不是 WebView / Rhino
 * | 方案 | 结论 |
 * |---|---|
 * | Rhino 1.7.15 | 实测**不支持** `?.`、`??`、展开运算符、`async` —— 真实书源大量使用，放弃 |
 * | WebView | 语法完整，但必须切主线程、每源一个页面、超时与崩溃都难控 |
 * | **QuickJS** | ES2020 完整、纯 JNI 同步调用、可跑在 IO 线程，体积 0.5–0.9 MB/ABI |
 *
 * ## 桥接方式
 * `QuickJs.set(name, Interface::class.java, impl)` 把 Java 接口的方法暴露成 JS 函数。
 * 所以桥接层是一个**单方法不重载的接口** [Host]，然后注入一段 JS 把
 * `java.*`（Legado 的约定）映射到它。这样：
 * - 不用为每个 `java.xxx` 写一个接口方法（QuickJs 一个接口就能绑很多方法，
 *   但每个方法签名都得是基本类型、且不能重载）
 * - JS 侧可以自由做参数拼装、异常兜底
 *
 * ## 变量
 * `result` / `baseUrl` / `title` / `src` / `key` / `page` / `book` / `chapter` / `source` / `cookie`。
 * `source.getVariable()` 读源变量，`source.setVariable()` 写回（选线路那类源用）。
 */
class LegadoJs(
    /** 该源的默认请求头，`java.ajax` 默认带上。 */
    private val defaultHeaders: () -> Map<String, String> = { emptyMap() },
    private val defaultReferer: () -> String = { "" },
    /** `java.getString(rule)` 递归求值用。参数：规则、结果文本、baseUrl。 */
    private val ruleEval: ((String, String, String) -> String)? = null,
    /** `java.getElements(rule)` 用。参数：规则、结果文本。返回命中数量。 */
    private val ruleCount: ((String, String) -> Int)? = null,
    /** 请求实现。参数：url、headers、是否 POST、body。 */
    private val fetcher: ((String, Map<String, String>, Boolean, String) -> String)? = null,
) {

    private val TAG = "LegadoJs"

    /** 单次规则执行所需的一切。 */
    data class Scope(
        val code: String,
        val result: String = "",
        val baseUrl: String = "",
        val title: String = "",
        val book: RuleEngine.BookVars? = null,
        val chapter: RuleEngine.ChapterVars? = null,
        val vars: MutableMap<String, String> = HashMap(),
        val jsLib: String = "",
        val sourceVariable: String = "",
        val sourceComment: String = "",
        val key: String? = null,
        val page: Int = 1,
        /**
         * `result` 是否按**数组字面量**注入。
         *
         * 列表规则里的 `@js:` 在 Legado 里拿到的是节点数组，`Array.from(result).reverse()`
         * 才是"倒序"。如果我们把节点摊平成字符串再注入，`Array.from("文本")`
         * 会把字符串拆成**单个汉字**——后面按节点取子规则全部落空，表现为整页空白。
         * 这类规则在这里注入下标数组 `[0,1,2,…]`，js 返回下标序列，再由上层还原成节点。
         */
        val resultAsArray: Boolean = false,
    )

    @Volatile private var engine: QuickJs? = null
    private val lock = Any()
    private val seq = AtomicInteger(0)

    /** 供桥方法读取的"当前上下文"。 */
    @Volatile private var ctxResult: String = ""
    @Volatile private var ctxBaseUrl: String = ""
    @Volatile private var ctxVars: MutableMap<String, String> = HashMap()
    @Volatile private var ctxSourceVariable: String = ""
    /** setVariable 的写回目标。 */
    @Volatile private var onSourceVariable: ((String) -> Unit)? = null

    // ═════════════════════ 执行 ═════════════════════

    /**
     * 执行一段 js，返回最后一个表达式的字符串值。
     *
     * 失败返回 null（调用方按"这条规则没取到"处理）。**不抛异常**：
     * 一个源里某条规则坏了，不该让整个阅读页崩。
     */
    fun execute(scope: Scope): String? {
        val script = buildScript(scope)
        return try {
            val v = synchronized(lock) {
                val q = engineOrCreate() ?: return null
                ctxResult = scope.result
                ctxBaseUrl = scope.baseUrl
                ctxVars = scope.vars
                ctxSourceVariable = scope.sourceVariable
                q.evaluate(script, "rule_${seq.incrementAndGet()}.js")
            }
            stringify(v)
        } catch (e: Throwable) {
            Log.d(TAG, "js 失败：${e.message}｜${scope.code.take(60)}")
            // 失败时把生成的脚本落盘（分段打，adb 单行有长度上限）。
            // 书源的 js 规则一旦拼装出错，现象总是"返回空"——没有这段日志根本分不清
            // 是规则本身过期、还是引擎把脚本拼坏了。
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                val built = buildScript(scope)
                Log.d(TAG, "script len=${built.length}")
                built.chunked(600).forEachIndexed { i, part ->
                    Log.d(TAG, "script[$i]=" + part.replace("\n", "\\n"))
                }
            }
            if (e is StackOverflowError) invalidate()
            null
        }
    }

    /** 写回源变量（选线路的源会把测速结果存进来）。 */
    fun setSourceVariableListener(l: ((String) -> Unit)?) { onSourceVariable = l }

    private fun engineOrCreate(): QuickJs? {
        engine?.let { return it }
        synchronized(lock) {
            engine?.let { return it }
            return runCatching {
                val q = QuickJs.create()
                // QuickJS 的 set() 把对象挂成全局名。绑定后立刻 verify 一下，
                // 免得后面所有 js 规则都静默退化（早期版本就是这么"看起来能跑但全是空"）。
                q.set("bridge", Bridge::class.java, BridgeImpl())
                val probe = q.evaluate("typeof bridge", "probe.js")
                if (probe?.toString() != "object") {
                    throw IllegalStateException("桥接对象未挂载（typeof bridge = $probe）")
                }
                q.evaluate(BRIDGE_JS, "bridge.js")
                engine = q
                Log.i(TAG, "QuickJS 就绪")
                q
            }.getOrElse {
                Log.w(TAG, "QuickJS 初始化失败：${it.message}", it)
                null
            }
        }
    }

    fun invalidate() {
        synchronized(lock) {
            runCatching { engine?.close() }
            engine = null
        }
    }

    fun close() = invalidate()

    // ═════════════════════ 脚本拼装 ═════════════════════

    /**
     * 包成 IIFE。
     *
     * 书源的规则代码几乎都用 `var` 写，直接 evaluate 会把上一条规则的
     * `result` 泄漏到下一次执行——现象是"第二条规则莫名其妙拿到了第一条的数据"。
     * 函数作用域隔离是最省事又最稳的解法。
     */
    private fun buildScript(scope: Scope): String {
        val sb = StringBuilder(scope.code.length + 1024)
        sb.append("(function(){\n")
        // 节点列表的 js 规则：result 必须是数组（下标数组），否则 Array.from(result) 拆的是字符串
        if (scope.resultAsArray) {
            sb.append("var result=").append(scope.result.ifBlank { "[]" }).append(";\n")
        } else {
            sb.append("var result=").append(quote(scope.result)).append(";\n")
        }
        sb.append("var baseUrl=").append(quote(scope.baseUrl)).append(";\n")
        sb.append("var title=").append(quote(scope.title)).append(";\n")
        sb.append("var src=result;\n")
        sb.append("var key=").append(quote(scope.key.orEmpty())).append(";\n")
        sb.append("var page=").append(scope.page).append(";\n")
        sb.append("var book=").append(bookJson(scope.book)).append(";\n")
        sb.append("var chapter=").append(chapterJson(scope.chapter)).append(";\n")
        // source 对象的括号结构（务必数清）：
        //   var source = {          <- 一个 {
        //     bookSourceUrl: "...",
        //     key: "...",
        //     getVariable: function(){ return "..."; },     <- 函数体 {} 成对
        //     setVariable: function(v){ ... }               <- 函数体 {} 成对
        //   };                      <- 闭合对象
        // 早期版本在 setVariable 后面多写了一个 `}`，把对象提前闭合，
        // 于是紧接着的 `var cookie=…` 落到了表达式位置，JS 报
        // "unexpected end of input" —— 所有 js 规则静默失效。
        sb.append("var source={")
        sb.append("bookSourceUrl:").append(quote(scope.baseUrl)).append(",")
        sb.append("key:").append(quote(scope.baseUrl)).append(",")
        // 规则里常见的 `eval(String(source.bookSourceComment))`：以前这个字段不存在，
        // eval 拿到的是 "undefined"，公共函数根本没被定义。
        sb.append("bookSourceComment:")
            .append(quote(rewriteComment(scope.sourceComment))).append(",")
        sb.append("getVariable:function(){return ").append(quote(scope.sourceVariable)).append(";},")
        sb.append("setVariable:function(v){__b(\"setSourceVariable\", [String(v)]);}")
        sb.append("};\n")
        // 书源里偶尔用 cookie.xxx，全部空实现，避免 ReferenceError
        sb.append("var cookie={getCookie:function(){return '';},removeCookie:function(){},")
            .append("setCookie:function(){},replaceCookie:function(){}};\n")
        if (scope.jsLib.isNotBlank()) sb.append(scope.jsLib).append('\n')
        sb.append(wrapCode(scope.code))
        sb.append("\n})()")
        return sb.toString()
    }

    /**
     * 把书源注释里的繁简转换函数换成原生实现。
     *
     * 这类书源（鸟鸟韩漫就是）在注释里放一张 2000+ 字的繁简对照表和一个
     * `traditionalToSimplified`：每次调用都跑 2000 多次 `new RegExp(…).replace(…)`。
     * 一个目录有几百条标题，等于几十万次正则编译——QuickJS 直接抛
     * `js 失败：stack overflow`，章节名全是空，界面就是"没有拿到章节列表"。
     *
     * 这里只重写**函数体**（`i` / `z` 两张表原样保留，有些规则会直接读它们），
     * 函数改为调用原生桥 `__b("t2s", [str, i, z])`，复杂度从 O(2000×长度) 降到 O(长度)。
     */
    private fun rewriteComment(comment: String): String {
        if (comment.isBlank() || !comment.contains("traditionalToSimplified")) return comment
        val fn = Regex("""function\s+traditionalToSimplified\s*\([^)]*\)\s*\{[\s\S]*?\n\}""")
        if (!fn.containsMatchIn(comment)) return comment
        Log.d(TAG, "繁简函数改为原生实现（注释 ${comment.length} 字）")
        return fn.replace(comment) {
            "function traditionalToSimplified(str){" +
                "return __b(\"t2s\",[String(str),String(i),String(z)]);}"
        }
    }

    // ── 繁简转换：原生表 ──
    private var t2sTrad: String = ""
    private var t2sSimp: String = ""
    private var t2sMap: Map<Char, Char> = emptyMap()

    /** 按字符位对齐的繁→简映射；映射表按 (trad, simp) 缓存，只构建一次。 */
    private fun t2s(text: String, trad: String, simp: String): String {
        if (text.isEmpty() || trad.isEmpty() || simp.isEmpty()) return text
        if (trad != t2sTrad || simp != t2sSimp) {
            val n = minOf(trad.length, simp.length)
            val m = HashMap<Char, Char>(n * 2)
            for (i in 0 until n) m[trad[i]] = simp[i]
            t2sMap = m
            t2sTrad = trad
            t2sSimp = simp
        }
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(t2sMap[ch] ?: ch)
        return sb.toString()
    }

    /**
     * 把规则代码塞进 IIFE 的末尾。
     *
     * ## 为什么要分两种写法
     * Legado 的 `@js:` 规则有两类：
     * 1. **表达式**：`result.replace(/x/g,'')` / `40+2` / `({a:1})?.a`
     *    → 适合 `return (表达式);`
     * 2. **多语句**：`var d=JSON.parse(result); ...; return imgTags;`
     *    → 里有 `return` 语句，再包一层 `return (…)` 就是语法错误
     *
     * ## 最坑的一类：IIFE
     * `(function(){ … return x; })()` 里**有 return**，但整段是一个表达式，
     * 必须包 `return (…)` 才能把值带出来。
     * 早期版本只看"含不含义 return"，把 IIFE 误判成多语句 → 结果永远是 undefined，
     * 现象是"番茄这类源的列表/正文全是空"。所以先判 IIFE，再判多语句。
     */
    private fun wrapCode(code: String): String {
        val t = code.trim()
        if (t.isEmpty()) return "return \"\";"
        if (looksLikeIife(t)) return "return (\n$t\n);"
        return if (looksLikeStatements(t)) t else "return (\n$t\n);"
    }

    /** 立即执行函数表达式：`(function(){…})()` 或 `(()=>{…})()`。 */
    private fun looksLikeIife(code: String): Boolean {
        val c = code.trim()
        if (!c.startsWith("(")) return false
        // 结尾必须是 `)(…)` 或 `)()` —— 立即执行
        return Regex("\\)\\s*\\([^)]*\\)\\s*;?$").containsMatchIn(c)
    }

    /** 判断一段 js 是"多语句"还是"单表达式"。 */
    private fun looksLikeStatements(code: String): Boolean {
        // 顶层有 return 语句：一定是多语句写法
        if (Regex("(^|[;{}\\n])\\s*return\\s").containsMatchIn(code)) return true
        // var/let/const/if/for/while//try/switch 开头
        val head = code.substringBefore('\n').trim()
        val keywords = listOf("var ", "let ", "const ", "if ", "if(", "for ", "for(",
            "while ", "while(", "try ", "try{", "switch ", "function ", "async ")
        if (keywords.any { head.startsWith(it) }) return true
        // 顶层以分号结尾（多语句的最后一句）
        if (code.endsWith(";") && !code.endsWith(");")) {
            // `x.replace(/;/g,'');` 这种单表达式也可能以 `);` 结尾，已被排除
            return true
        }
        // 中间出现了语句分隔（换行 + 关键字）
        if (code.contains('\n') && Regex("\\n\\s*(var|let|const|if|for|while|return|java\\.)").containsMatchIn(code)) {
            return true
        }
        return false
    }

    private fun bookJson(b: RuleEngine.BookVars?): String = JSONObject().apply {
        put("name", b?.name.orEmpty())
        put("author", b?.author.orEmpty())
        put("bookUrl", b?.bookUrl.orEmpty())
        put("tocUrl", b?.tocUrl.orEmpty())
        put("origin", b?.origin.orEmpty())
        put("originName", b?.originName.orEmpty())
        put("kind", b?.kind.orEmpty())
        put("intro", b?.intro.orEmpty())
        put("coverUrl", b?.coverUrl.orEmpty())
        put("durChapterIndex", 0)
    }.toString()

    private fun chapterJson(c: RuleEngine.ChapterVars?): String = JSONObject().apply {
        put("title", c?.title.orEmpty())
        put("url", c?.url.orEmpty())
        put("index", c?.index ?: 0)
        put("baseUrl", c?.baseUrl.orEmpty())
    }.toString()

    private fun quote(s: String): String = JSONObject.quote(s)

    /**
     * QuickJS 返回值 → 字符串。
     *
     * ## 数组必须转 JSON
     * QuickJS 把 JS 数组返回成 **Java 数组对象**。直接 `toString()` 会得到
     * `[Ljava.lang.Object;@53fbae1` —— 这个字符串一旦被当作下一轮的 `result`，
     * 后续 `JSON.parse` 全崩，而错误信息里完全看不到数组的痕迹，
     * 排查时极难联想到是桥接层的问题（本项目实际踩过）。
     */
    private fun stringify(v: Any?): String? = when (v) {
        null -> null
        is String -> v
        is Number -> {
            val d = v.toDouble()
            if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else d.toString()
        }
        is Boolean -> v.toString()
        is Array<*> -> JSONArray().apply { v.forEach { put(it ?: JSONObject.NULL) } }.toString()
        is IntArray, is LongArray, is DoubleArray, is BooleanArray ->
            JSONArray().apply {
                for (i in 0 until java.lang.reflect.Array.getLength(v)) {
                    put(java.lang.reflect.Array.get(v, i) ?: JSONObject.NULL)
                }
            }.toString()
        is Map<*, *> -> JSONObject(v as Map<*, *>).toString()
        is Collection<*> -> JSONArray(v).toString()
        else -> v.toString()
    }

    // ═════════════════════ 桥接口 ═════════════════════

    /**
     * 暴露给 js 的 Kotlin 侧方法。
     *
     * 约束（来自 QuickJs）：必须是接口、不能继承别的接口、方法不能重载、
     * 参数/返回值只支持基本类型与 String。所以参数一律用 String 传 JSON。
     */
    /**
     * 暴露给 js 的 Kotlin 侧桥接：**只有一个方法**。
     *
     * ## 为什么收成一个方法
     * QuickJS 的 `set(name, Interface::class.java, impl)` 在 native 层会为接口的每个方法
     * 生成一段 JS 包装。方法一多（原本 20 个），在部分 ABI 上会初始化失败，
     * 报 `'bridge' is not defined` —— 然后所有 js 规则静默返回空值，
     * 从 UI 完全看不出是桥接挂了（第一次装机就是这么被坑的）。
     *
     * 收敛成 `call(cmd, argsJson)` 后：
     * - native 侧只生成一个包装，任何 ABI 都稳
     * - 加能力只要在 [BridgeImpl.call] 里加分支，不动接口
     * - 参数/返回值统一 String，天然满足 QuickJS 的类型限制
     */
    interface Bridge {
        fun call(cmd: String, argsJson: String): String
    }

    private inner class BridgeImpl : Bridge {

        override fun call(cmd: String, argsJson: String): String = runCatching {
            val args = runCatching { JSONArray(argsJson) }.getOrDefault(JSONArray())
            when (cmd) {
                "ajax" -> ajax(args.str(0), args.str(1))
                "ajaxPost" -> ajaxPost(args.str(0), args.str(1), args.str(2))
                "put" -> { ctxVars[args.str(0)] = args.str(1); "" }
                "get" -> ctxVars[args.str(0)].orEmpty()
                "log" -> { Log.d("LegadoJsRule", args.str(0).take(800)); "" }
                "currentResult" -> ctxResult
                "getString" -> ruleEval?.invoke(args.str(0), ctxResult, ctxBaseUrl).orEmpty()
                "getElements" -> (ruleCount?.invoke(args.str(0), ctxResult) ?: 0).toString()
                "setSourceVariable" -> {
                    ctxSourceVariable = args.str(0)
                    onSourceVariable?.invoke(args.str(0))
                    ""
                }
                "base64Encode" -> b64Encode(args.str(0))
                "base64Decode" -> b64Decode(args.str(0))
                "md5" -> md5(args.str(0))
                "md5_16" -> md5_16(args.str(0))
                "encodeUri" -> encodeUri(args.str(0), args.str(1))
                "htmlFormat" -> htmlFormat(args.str(0))
                "timeFormat" -> timeFormat(args.str(0))
                "aesDecode" -> aesDecodeBase64(args.str(0), args.str(1), args.str(2), args.str(3))
                "aesEncode" -> aesEncodeBase64(args.str(0), args.str(1), args.str(2), args.str(3))
                "utf8ToGbk" -> utf8ToGbk(args.str(0))
                "t2s" -> t2s(args.str(0), args.str(1), args.str(2))
                else -> ""
            }
        }.getOrElse {
            Log.d(TAG, "bridge.$cmd 失败（${argsJson.take(80)}）：${it.message}")
            ""
        }

        private fun JSONArray.str(i: Int): String = optString(i)

        private fun ajax(url: String, headersJson: String): String = runCatching {
            val h = mergeHeaders(headersJson)
            (fetcher?.invoke(url, h, false, "") ?: "")
        }.getOrElse { e ->
            Log.d(TAG, "ajax 失败 $url：${e.message}")
            ""
        }

        private fun ajaxPost(url: String, body: String, headersJson: String): String = runCatching {
            val h = mergeHeaders(headersJson)
            (fetcher?.invoke(url, h, true, body) ?: "")
        }.getOrElse { e ->
            Log.d(TAG, "ajax POST 失败 $url：${e.message}")
            ""
        }

        private fun b64Encode(s: String): String =
            android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)

        private fun b64Decode(s: String): String = runCatching {
            String(android.util.Base64.decode(s.trim(), android.util.Base64.DEFAULT), Charsets.UTF_8)
        }.getOrDefault("")

        private fun md5(s: String): String = runCatching {
            val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            d.joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        private fun md5_16(s: String): String = md5(s).let {
            if (it.length == 32) it.substring(8, 24) else it
        }

        private fun encodeUri(s: String, enc: String): String = runCatching {
            java.net.URLEncoder.encode(s, enc.ifBlank { "UTF-8" }).replace("+", "%20")
        }.getOrDefault("")

        private fun htmlFormat(s: String): String = runCatching {
            val prepared = s
                .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("</p\\s*>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), "")
                .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), "")
            org.jsoup.Jsoup.parse(prepared).wholeText().trim()
        }.getOrDefault("")

        private fun timeFormat(s: String): String = runCatching {
            val ts = s.trim().toLongOrNull() ?: return@runCatching s
            val ms = if (ts < 10_000_000_000L) ts * 1000 else ts
            java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.CHINA)
                .format(java.util.Date(ms))
        }.getOrDefault(s)

        private fun aesDecodeBase64(data: String, key: String, transformation: String, iv: String): String =
            runCatching {
                val bytes = android.util.Base64.decode(data.trim(), android.util.Base64.DEFAULT)
                String(cipher(true, transformation, iv, key).doFinal(bytes), Charsets.UTF_8)
            }.getOrDefault("")

        private fun aesEncodeBase64(data: String, key: String, transformation: String, iv: String): String =
            runCatching {
                val out = cipher(false, transformation, iv, key)
                    .doFinal(data.toByteArray(Charsets.UTF_8))
                android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
            }.getOrDefault("")

        private fun utf8ToGbk(s: String): String = runCatching {
            String(s.toByteArray(Charsets.UTF_8), charset("GBK"))
        }.getOrDefault(s)

        private fun cipher(
            decrypt: Boolean,
            transformation: String,
            iv: String,
            key: String,
        ): javax.crypto.Cipher {
            val t = transformation.ifBlank { "AES/ECB/PKCS5Padding" }
            val spec = javax.crypto.spec.SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES")
            val c = javax.crypto.Cipher.getInstance(t)
            if (iv.isBlank() || t.contains("ECB", true)) {
                c.init(if (decrypt) javax.crypto.Cipher.DECRYPT_MODE else javax.crypto.Cipher.ENCRYPT_MODE, spec)
            } else {
                c.init(
                    if (decrypt) javax.crypto.Cipher.DECRYPT_MODE else javax.crypto.Cipher.ENCRYPT_MODE,
                    spec,
                    javax.crypto.spec.IvParameterSpec(iv.toByteArray(Charsets.UTF_8)),
                )
            }
            return c
        }

        /** 源的默认请求头 + js 传进来的 headers 合并（js 优先）。 */
        private fun mergeHeaders(json: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            out.putAll(defaultHeaders())
            val ref = defaultReferer()
            if (ref.isNotBlank() && out.keys.none { it.equals("Referer", true) }) {
                out["Referer"] = ref
            }
            if (json.isNotBlank()) {
                runCatching {
                    val o = JSONObject(json)
                    o.keys().forEach { k -> out[k] = o.optString(k) }
                }
            }
            return out
        }
    }
    private companion object {
        /**
         * `java` 对象的定义。
         *
         * 每个函数都 try/catch 返回安全值：书源里 `java.ajax(...)` 后面直接 `.match()`，
         * 抛异常会让整条规则废掉。Legado 本身也是"取不到就当空"。
         */
        val BRIDGE_JS = """
// 所有桥接调用都走 bridge.call(cmd, argsJson)。
// 单入口是刻意的：QuickJS 给接口每个方法都生成一段 native 包装，
// 方法一多会在部分 ABI 上炸（表现为"'bridge' is not defined"），
// 而且那种失败是静默的 —— 所有 js 规则返回空，从 UI 完全看不出原因。
function __b(cmd, args) {
  try { return bridge.call(cmd, JSON.stringify(args || [])); } catch (e) { return ""; }
}

var java = {
  ajax: function(url, headers){ return __b("ajax", [String(url), headers ? JSON.stringify(headers) : ""]); },
  ajaxAll: function(urls, headers){
    var hs = headers ? JSON.stringify(headers) : "";
    var out = [];
    for (var i = 0; i < urls.length; i++) { out.push(__b("ajax", [String(urls[i]), hs])); }
    return out;
  },
  connect: function(url){ return java.ajax(url); },
  post: function(url, body, headers){ return __b("ajaxPost", [String(url), String(body), headers ? JSON.stringify(headers) : ""]); },
  put: function(k,v){ __b("put", [String(k), String(v)]); },
  get: function(k){ return __b("get", [String(k)]); },
  log: function(m){ __b("log", [String(m)]); },
  toast: function(m){ __b("log", [String(m)]); },
  longToast: function(m){ __b("log", [String(m)]); },
  base64Encode: function(s){ return __b("base64Encode", [String(s)]); },
  base64Decode: function(s){ return __b("base64Decode", [String(s)]); },
  base64DecodeToByteArray: function(s){ return __b("base64Decode", [String(s)]); },
  md5Encode: function(s){ return __b("md5", [String(s)]); },
  md5Encode16: function(s){ return __b("md5_16", [String(s)]); },
  digestHex: function(s, alg){ return __b("md5", [String(s)]); },
  encodeURI: function(s, enc){ return __b("encodeUri", [String(s), enc ? String(enc) : ""]); },
  htmlFormat: function(s){ return __b("htmlFormat", [String(s)]); },
  timeFormat: function(v){ return __b("timeFormat", [String(v)]); },
  getString: function(rule, isUrl){ return __b("getString", [String(rule)]); },
  getStringList: function(rule, isUrl){ var s = __b("getString", [String(rule)]); return s ? String(s).split("\n") : []; },
  getElements: function(rule){ return parseInt(__b("getElements", [String(rule)]) || "0", 10); },
  setContent: function(c, u){ __b("put", ["__content", String(c)]); },
  aesDecodeToString: function(s,k,t,iv){ return __b("aesDecode", [String(s),String(k),String(t||"AES/ECB/PKCS5Padding"),String(iv||"")]); },
  aesBase64DecodeToString: function(s,k,t,iv){ return __b("aesDecode", [String(s),String(k),String(t||"AES/ECB/PKCS5Padding"),String(iv||"")]); },
  aesEncodeToBase64String: function(d,k,t,iv){ return __b("aesEncode", [String(d),String(k),String(t||"AES/ECB/PKCS5Padding"),String(iv||"")]); },
  utf8ToGbk: function(s){ return __b("utf8ToGbk", [String(s)]); },
  getCookie: function(tag, key){ return ""; },
  getFile: function(){ return null; },
  readFile: function(){ return null; },
  readTxtFile: function(){ return ""; },
  downloadFile: function(){ return ""; },
  unzipFile: function(){ return ""; },
  getTxtInFolder: function(){ return ""; },
  getZipStringContent: function(){ return ""; },
  getZipByteArrayContent: function(){ return null; },
  queryBase64TTF: function(){ return null; },
  queryTTF: function(){ return null; },
  replaceFont: function(t){ return String(t); },
  startBrowser: function(){ },
  showBrowser: function(){ },
  createSymmetricCrypto: function(){ return { decryptStr: function(x){ return String(x); } }; },
  hexDecodeToByteArray: function(h){ return h; }
};
""".trimIndent()
    }
}
