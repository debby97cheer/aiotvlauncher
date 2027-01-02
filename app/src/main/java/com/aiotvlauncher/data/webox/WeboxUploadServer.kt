package com.aiotvlauncher.data.webox

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.remote.RemoteInputHub
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 手机扫码上传脚本。
 *
 * ## 为什么是「局域网网页」而不是在电视上做文件选择器
 * Android TV 上根本没有可用的文件选择器：`ACTION_OPEN_DOCUMENT` 需要 DocumentsUI，
 * 很多电视固件把它裁掉了；即便有，用遥控器在目录树里找一个 `.js` 也是折磨。
 * 手机人人都有，浏览器也一定有 —— 扫码 → 选文件 → 上传，三步就完。
 *
 * ## 一次请求同时覆盖「单选」和「多选」
 * 页面用的是同一个 `<input type="file" multiple>`：选一个文件时浏览器发的还是
 * multipart，只是只有一个 part。所以服务端只有一条 multipart 解析路径，
 * 不需要为「单个上传」单独做一套接口（单独接口最容易两边行为不一致）。
 *
 * ## 端点
 * - `GET  /`        上传页（手机）
 * - `GET  /api/list` 当前已有脚本（JSON）
 * - `POST /upload`   multipart/form-data，一个或多个文件
 *
 * 与 `RemoteInputHub` 同一套手写 HTTP/1.1 解析：端点只有三个，不值得引框架。
 */
object WeboxUploadServer {

    private const val TAG = "WeboxUpload"
    private const val PORT = 8791
    private const val MAX_BODY = 32 * 1024 * 1024

    var running by mutableStateOf(false)
        private set

    /** 手机上要打开的地址；未启动时为 null。 */
    var url by mutableStateOf<String?>(null)
        private set

    /** 最近一次上传结果，界面上直接显示。 */
    var lastResult by mutableStateOf<String?>(null)
        private set

    private var server: ServerSocket? = null
    private var thread: Thread? = null

    @Synchronized
    fun start(context: Context): String? {
        if (running && url != null) return url
        val ip = RemoteInputHub.localIp(context)
        if (ip == null) {
            lastResult = "没有取到局域网 IP：先把电视/盒子连上 Wi-Fi 或有线"
            return null
        }
        val sock = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) } }
            .getOrElse {
                lastResult = "端口 $PORT 被占用：${it.message}"
                return null
            }
        server = sock
        running = true
        url = "http://$ip:$PORT/"
        thread = Thread({ acceptLoop(sock) }, "webox-upload").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "上传服务已启动 $url")
        return url
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        thread = null
        running = false
        url = null
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (running) {
            val client = runCatching { sock.accept() }.getOrNull() ?: break
            Thread({ runCatching { handle(client) }.onFailure { Log.w(TAG, "处理失败：${it.message}") } }, "webox-upload-req")
                .apply { isDaemon = true }
                .start()
        }
    }

    // ───────────────────── HTTP ─────────────────────

    private fun handle(client: Socket) {
        client.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(" ")
            val method = requestLine.getOrNull(0).orEmpty()
            val rawTarget = requestLine.getOrNull(1).orEmpty()
            val path = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")
            val headers = lines.drop(1).mapNotNull { line ->
                val i = line.indexOf(':')
                if (i <= 0) null else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
            }.toMap()

            val out = s.getOutputStream()
            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    respond(out, 200, "text/html; charset=utf-8", page().toByteArray())

                method == "GET" && path == "/api/list" ->
                    respond(out, 200, "application/json; charset=utf-8", listJson().toByteArray())

                // 脚本的设置项（settings.fields）与当前值，给手机端配置表单用
                method == "GET" && path == "/api/fields" ->
                    respond(out, 200, "application/json; charset=utf-8", fieldsJson(query).toByteArray())

                // 保存设置：手机上打字比用遥控器在电视上填要靠谱得多
                method == "POST" && path == "/api/settings" -> {
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    if (len <= 0 || len > 1024 * 1024) {
                        respond(out, 400, "application/json", """{"ok":false,"msg":"请求体为空或过大"}""".toByteArray())
                        return
                    }
                    respond(out, 200, "application/json; charset=utf-8", saveSettings(readBody(input, len)).toByteArray())
                }

                method == "POST" && path == "/upload" -> {
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    if (len <= 0 || len > MAX_BODY) {
                        respond(out, 400, "application/json", """{"ok":false,"msg":"请求体为空或过大"}""".toByteArray())
                        return
                    }
                    val body = readBody(input, len)
                    val ctype = headers["content-type"].orEmpty()
                    val boundary = ctype.substringAfter("boundary=", "").substringBefore(';').trim().trim('"')
                    val saved = if (boundary.isBlank()) emptyList() else saveParts(body, boundary)
                    val msg = if (saved.isEmpty()) {
                        "没有识别到文件，请选择 .js / .webox.enc 或 ${WeboxEncCodec.KEYS_FILE_NAME}"
                    } else {
                        "已上传 ${saved.size} 个"
                    }
                    lastResult = msg + if (saved.isEmpty()) "" else "：" + saved.joinToString("、")
                    WeboxEncCodec.invalidateKeyCache()
                    WeboxStore.scan()
                    respond(
                        out, 200, "application/json; charset=utf-8",
                        JSONObject().put("ok", saved.isNotEmpty()).put("msg", msg)
                            .put("files", JSONArray(saved)).toString().toByteArray(),
                    )
                }

                else -> respond(out, 404, "text/plain; charset=utf-8", "404".toByteArray())
            }
        }
    }

    /** 读到空行为止（不含 body）。 */
    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break // \r\n\r\n
            if (buf.size() > 64 * 1024) return null
        }
        return buf.toString("UTF-8").removeSuffix("\r\n\r\n")
    }

    private fun readBody(input: InputStream, len: Int): ByteArray {
        val data = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(data, off, len - off)
            if (n < 0) break
            off += n
        }
        return if (off == len) data else data.copyOf(off)
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(" OK\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    // ───────────────────── multipart ─────────────────────

    /**
     * 解析 multipart 并落盘。返回实际写入的文件名。
     *
     * 字节级切分而不是先转字符串：脚本里有中文、有 `\r\n`、可能有二进制垃圾，
     * 转字符串再按分隔符找会破坏内容。
     */
    private fun saveParts(body: ByteArray, boundary: String): List<String> {
        val dir = WeboxStore.dir()
        val delimiter = "--$boundary".toByteArray()
        val saved = mutableListOf<String>()
        var pos = 0
        while (true) {
            val start = indexOf(body, delimiter, pos)
            if (start < 0) break
            val next = indexOf(body, delimiter, start + delimiter.size)
            if (next < 0) break
            val part = body.copyOfRange(start + delimiter.size, next)
            pos = next
            // part = "\r\n<headers>\r\n\r\n<data>\r\n"
            val sep = indexOf(part, "\r\n\r\n".toByteArray(), 0)
            if (sep < 0) continue
            val headText = String(part, 0, sep, Charsets.UTF_8)
            val name = Regex("""filename="([^"]*)"""").find(headText)?.groupValues?.get(1).orEmpty()
            if (name.isBlank()) continue
            var data = part.copyOfRange(sep + 4, part.size)
            // 去掉尾部的 \r\n
            if (data.size >= 2 && data[data.size - 2] == '\r'.code.toByte() && data[data.size - 1] == '\n'.code.toByte()) {
                data = data.copyOfRange(0, data.size - 2)
            }
            val safe = safeName(name)
            if (safe == null) {
                Log.w(TAG, "跳过非法文件名：$name")
                continue
            }
            runCatching { File(dir, safe).writeBytes(data) }
                .onSuccess { saved += safe }
                .onFailure { Log.w(TAG, "写入 $safe 失败：${it.message}") }
        }
        return saved
    }

    /**
     * 文件名净化：只留基本名，挡掉 `..` 与路径分隔符，强制 `.js` 结尾。
     * 中文文件名保留（用户就是这么命名的），但控制字符要去掉。
     */
    private fun safeName(raw: String): String? {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isBlank()) return null
        val cleaned = base.filter { it.code in 0x20..0x7E || it.code > 0x7F }.take(80)
        val lower = cleaned.lowercase()
        if (lower == WeboxEncCodec.KEYS_FILE_NAME) return WeboxEncCodec.KEYS_FILE_NAME
        if (!lower.endsWith(".js") && !lower.endsWith(".enc")) return null
        if (cleaned == "." || cleaned == "..") return null
        return cleaned
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return -1
        var i = from
        while (i <= hay.size - needle.size) {
            var j = 0
            while (j < needle.size && hay[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }

    private fun listJson(): String {
        val arr = JSONArray()
        WeboxStore.scan().forEach { s ->
            arr.put(
                JSONObject().put("name", s.name).put("file", s.file.name)
                    .put("id", s.id).put("version", s.version)
                    .put("ok", s.ok).put("error", s.error)
                    .put("settings", runCatching {
                        JSONObject(WeboxStore.settingsJson(s.id)).length() > 0
                    }.getOrDefault(false)),
            )
        }
        return JSONObject()
            .put("dir", WeboxStore.dirLabel())
            .put("keyStatus", WeboxStore.keyStatusSummary())
            .put("scripts", arr)
            .toString()
    }

    /**
     * 脚本声明的设置项 + 当前值。
     *
     * 字段来自脚本本身（`settings.fields`），由 [WeboxHost.fields] 跑一次脚本取出来；
     * 当前值来自 [WeboxStore.settingsJson]。手机端据此渲染表单。
     */
    private fun fieldsJson(query: String): String {
        val id = query.split("&").firstNotNullOfOrNull { kv ->
            val k = kv.substringBefore('=')
            if (k == "id") runCatching {
                java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
            }.getOrDefault(kv.substringAfter('=', "")) else null
        }.orEmpty()
        val script = WeboxStore.scripts.firstOrNull { it.id == id }
            ?: WeboxStore.scan().firstOrNull { it.id == id }
            ?: return JSONObject().put("ok", false).put("msg", "找不到脚本：$id").toString()
        val fields = runCatching { JSONArray(WeboxHost.fields(script)) }.getOrElse { JSONArray() }
        val values = runCatching { JSONObject(WeboxStore.settingsJson(script.id)) }
            .getOrElse { JSONObject() }
        return JSONObject()
            .put("ok", true).put("id", script.id).put("name", script.name)
            .put("fields", fields).put("values", values)
            .toString()
    }

    /** 保存设置。只存用户填的键（空串视为「用默认值」）。 */
    private fun saveSettings(body: ByteArray): String {
        val o = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return """{"ok":false,"msg":"JSON 无效"}"""
        val id = o.optString("id")
        val values = o.optJSONObject("values") ?: JSONObject()
        val script = WeboxStore.scripts.firstOrNull { it.id == id }
            ?: return JSONObject().put("ok", false).put("msg", "找不到脚本：$id").toString()
        WeboxStore.saveSettings(script.id, values.toString())
        lastResult = "已保存「${script.name}」的设置"
        Log.i(TAG, "保存设置 ${script.id}：$values")
        return JSONObject().put("ok", true).put("msg", "已保存").toString()
    }

    // ───────────────────── 页面 ─────────────────────

    private fun page(): String = """
<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>上传脚本 · NextTV</title>
<style>
:root{color-scheme:dark}
*{box-sizing:border-box}
body{margin:0;padding:20px 18px 40px;background:#0f1115;color:#eceff4;
     font:15px/1.6 -apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif}
h1{font-size:19px;margin:0 0 6px}
.sub{color:#8b93a1;font-size:13px;margin:0 0 18px;word-break:break-all}
.card{background:#171a21;border:1px solid #262b36;border-radius:14px;padding:16px;margin-bottom:14px}
input[type=file]{width:100%;padding:12px;border:1px dashed #3a4150;border-radius:10px;
                 background:#12151b;color:#eceff4;font-size:14px}
button{margin-top:12px;width:100%;padding:13px;border:0;border-radius:10px;font-size:16px;
       background:#3b82f6;color:#fff;font-weight:600}
button:disabled{background:#2b3446;color:#7d879a}
pre{white-space:pre-wrap;word-break:break-all;margin:10px 0 0;color:#9fd6a8;font-size:13px}
ul{margin:8px 0 0;padding-left:0;list-style:none;color:#b7bfcd;font-size:13px}
li{margin:3px 0}
.script{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:8px 0;
        border-top:1px solid #21262f}
.script:first-child{border-top:0}
.mini{width:auto;margin:0;padding:6px 12px;font-size:13px;background:#2b3446;font-weight:500}
.field{display:block;margin:0 0 12px}
.field span{display:block;color:#a9b2c1;font-size:13px;margin-bottom:5px}
.field small{display:block;color:#7d879a;font-size:12px;margin-top:4px}
.field input[type=text],.field input[type=password],.field input[type=number],.field select{
  width:100%;padding:11px;border:1px solid #2f3644;border-radius:10px;background:#12151b;color:#eceff4;font-size:15px}
.field input.chk{width:20px;height:20px}
.bad{color:#f08a8a}
</style></head>
<body>
<h1>上传 WeBox 脚本</h1>
<p class="sub" id="dir">目标目录：加载中…</p>
<p class="sub" id="keys" style="margin-top:-10px">解密密钥：检测中…</p>

<div class="card">
  <input type="file" id="f" multiple accept=".js,.enc,.json,.webox.js,.webox.enc,application/javascript,text/javascript,application/json">
  <button id="go" onclick="up()">上传到电视</button>
  <pre id="log"></pre>
</div>

<div class="card">
  <strong>已有脚本</strong>
  <ul id="list"><li>加载中…</li></ul>
</div>

<div class="card" id="cfgCard" style="display:none">
  <strong id="cfgTitle">设置</strong>
  <div id="cfgBody" style="margin-top:12px"></div>
  <button onclick="saveCfg()">保存设置</button>
  <button class="mini" style="margin-top:8px;width:100%" onclick="closeCfg()">取消</button>
</div>

<script>
function el(id){return document.getElementById(id)}
function log(t){el('log').textContent=t}
async function refresh(){
  try{
    const r = await fetch('/api/list',{cache:'no-store'});
    const j = await r.json();
    el('dir').textContent = '目标目录：' + j.dir;
    if(j.keyStatus) el('keys').textContent = '加密脚本密钥：' + j.keyStatus;
    const ul = el('list'); ul.innerHTML='';
    if(!j.scripts.length){ ul.innerHTML='<li>还没有脚本</li>'; return }
    j.scripts.forEach(function(s){
      const li = document.createElement('li');
      li.className = 'script';
      const span = document.createElement('span');
      span.textContent = s.name + '  v' + (s.version||'?') + (s.ok ? '' : '（' + (s.error||'不可用') + '）');
      if(!s.ok) span.className='bad';
      li.appendChild(span);
      if(s.ok){
        const b = document.createElement('button');
        b.className='mini';
        b.textContent = s.settings ? '配置 *' : '配置';
        b.onclick = function(){ openCfg(s.id, s.name) };
        li.appendChild(b);
      }
      ul.appendChild(li);
    });
  }catch(e){ el('dir').textContent='读取目录失败：'+e }
}

// ── 脚本设置（对应 WeBox 添加源时的 settings.fields）──
let CFG = null;
function closeCfg(){ CFG=null; el('cfgCard').style.display='none' }
async function openCfg(id, name){
  el('cfgTitle').textContent = '读取设置项…';
  el('cfgBody').innerHTML = '';
  el('cfgCard').style.display = 'block';
  try{
    const r = await fetch('/api/fields?id=' + encodeURIComponent(id), {cache:'no-store'});
    const j = await r.json();
    if(!j.ok){ el('cfgTitle').textContent = j.msg || '读取失败'; return }
    if(!j.fields || !j.fields.length){ el('cfgTitle').textContent = '「' + j.name + '」没有可配置项'; return }
    CFG = {id:j.id, fields:j.fields, values:j.values||{}};
    el('cfgTitle').textContent = '设置 · ' + j.name;
    renderCfg();
    el('cfgCard').scrollIntoView({behavior:'smooth', block:'start'});
  }catch(e){
    el('cfgTitle').textContent = '读取失败：' + e;
  }
}
function valueOf(f){
  const v = CFG.values[f.key];
  if(v !== undefined && v !== null) return String(v);
  if(f['default'] !== undefined && f['default'] !== null) return String(f['default']);
  return '';
}
function renderCfg(){
  const box = el('cfgBody');
  box.innerHTML = '';
  CFG.fields.forEach(function(f){
    const wrap = document.createElement('label');
    wrap.className = 'field';
    wrap.id = 'w_' + f.key;
    const cap = document.createElement('span');
    cap.textContent = f.label + (f.required ? ' *' : '');
    wrap.appendChild(cap);
    let inp;
    if(f.type === 'select'){
      inp = document.createElement('select');
      (f.options||[]).forEach(function(o){
        const op = document.createElement('option');
        op.value = o.value; op.textContent = o.label;
        inp.appendChild(op);
      });
      inp.value = valueOf(f);
    } else if(f.type === 'boolean'){
      inp = document.createElement('input');
      inp.type = 'checkbox'; inp.className = 'chk';
      inp.checked = (valueOf(f) === 'true');
    } else {
      inp = document.createElement('input');
      inp.type = f.type === 'secret' ? 'password' : (f.type === 'number' ? 'number' : 'text');
      inp.value = valueOf(f);
      if(f.placeholder) inp.placeholder = f.placeholder;
      inp.autocomplete = 'off';
    }
    inp.id = 'f_' + f.key;
    wrap.appendChild(inp);
    if(f.help){ const h = document.createElement('small'); h.textContent = f.help; wrap.appendChild(h); }
    box.appendChild(wrap);
  });
  applyShowWhen();
  box.oninput = applyShowWhen;
  box.onchange = applyShowWhen;
}
function applyShowWhen(){
  if(!CFG) return;
  CFG.fields.forEach(function(f){
    if(!f.showWhen) return;
    const dep = el('f_' + f.showWhen.key), wrap = el('w_' + f.key);
    if(!dep || !wrap) return;
    const v = dep.type === 'checkbox' ? String(dep.checked) : dep.value;
    const allowed = (f.showWhen.oneOf || [f.showWhen.equals]).map(String);
    wrap.style.display = allowed.indexOf(v) >= 0 ? '' : 'none';
  });
}
async function saveCfg(){
  if(!CFG) return;
  const values = {};
  CFG.fields.forEach(function(f){
    const inp = el('f_' + f.key), wrap = el('w_' + f.key);
    if(!inp || !wrap || wrap.style.display === 'none') return;
    let v = inp.type === 'checkbox' ? String(inp.checked) : inp.value.trim();
    // 空串 = 不填，让脚本用自己声明的默认值（WeBox 的 typed() 就是这个语义）
    if(v === '') return;
    values[f.key] = (f.type === 'number') ? Number(v) : v;
  });
  try{
    const r = await fetch('/api/settings', {
      method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({id:CFG.id, values:values}),
    });
    const j = await r.json();
    if(j.ok){ closeCfg(); log('设置已保存'); await refresh() }
    else alert(j.msg || '保存失败');
  }catch(e){ alert('保存失败：' + e) }
}
refresh();
async function up(){
  const files = el('f').files;
  if(!files.length){ log('先选文件（可以一次选多个）'); return }
  const fd = new FormData();
  for(const f of files) fd.append('file', f, f.name);
  el('go').disabled = true;
  log('上传中… ' + files.length + ' 个');
  try{
    const r = await fetch('/upload',{method:'POST',body:fd});
    const j = await r.json();
    log(j.msg + (j.files && j.files.length ? '\n' + j.files.join('\n') : ''));
    el('f').value='';
    await refresh();
  }catch(e){
    log('上传失败：' + e);
  }finally{
    el('go').disabled = false;
  }
}
refresh();
</script>
</body></html>
""".trimIndent()
}
