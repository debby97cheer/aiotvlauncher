/*
 * LX-Music v2 音源脚本沙箱运行时垫片。
 *
 * 为内置及自定义洛雪 v2 脚本（pdone/lx-music-source、xzh767/lxmusic-source-all）
 * 提供完整且隔离的宿主 API：
 *   globalThis.lx.{ EVENT_NAMES, env, version, currentScriptInfo, on, send, request, utils }
 *   Buffer polyfill（基于 Uint8Array，支持 utf8 / base64 / hex / latin1）
 *
 * 网络出口统一经 __nexttv.lxHttpAsync(...) 由宿主 Kotlin OkHttp（含 DohDns / NetProxy）异步执行，
 * 不走 WebView 页面直连（不受 CORS 限制，且过滤内网回环地址）。
 */
(function () {
  'use strict';
  if (window.__lxReady) return;
  window.__lxReady = true;
  window.__lxEnv = {};
  window.__lxHttpPending = {};

  var __lxHttpSeq = 0;

  /* ───────────────────────── Buffer Polyfill ───────────────────────── */
  function bytesToBase64(bytes) {
    var bin = '';
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }

  function base64ToBytes(b64) {
    var bin = atob(String(b64 || '').replace(/\s+/g, ''));
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function bytesToHex(bytes) {
    var hex = '';
    for (var i = 0; i < bytes.length; i++) {
      var h = bytes[i].toString(16);
      hex += h.length === 1 ? '0' + h : h;
    }
    return hex;
  }

  function hexToBytes(hex) {
    var clean = String(hex || '').replace(/[^0-9a-fA-F]/g, '');
    var out = new Uint8Array(Math.floor(clean.length / 2));
    for (var i = 0; i < out.length; i++) out[i] = parseInt(clean.substr(i * 2, 2), 16);
    return out;
  }

  function utf8ToBytes(str) {
    if (typeof TextEncoder !== 'undefined') return new TextEncoder().encode(String(str));
    var esc = unescape(encodeURIComponent(String(str)));
    var out = new Uint8Array(esc.length);
    for (var i = 0; i < esc.length; i++) out[i] = esc.charCodeAt(i);
    return out;
  }

  function bytesToUtf8(bytes) {
    if (typeof TextDecoder !== 'undefined') {
      try { return new TextDecoder('utf-8').decode(bytes); } catch (_) {}
    }
    var bin = '';
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    try { return decodeURIComponent(escape(bin)); } catch (_) { return bin; }
  }

  function wrapBuffer(u8) {
    var b = u8 instanceof Uint8Array ? u8 : new Uint8Array(u8 || 0);
    b.toString = function (enc) {
      var e = String(enc || 'utf8').toLowerCase();
      if (e === 'base64') return bytesToBase64(this);
      if (e === 'hex') return bytesToHex(this);
      if (e === 'latin1' || e === 'binary') {
        var s = '';
        for (var i = 0; i < this.length; i++) s += String.fromCharCode(this[i]);
        return s;
      }
      return bytesToUtf8(this);
    };
    b._isBuffer = true;
    return b;
  }

  var LxBuffer = {
    from: function (data, enc) {
      if (data instanceof Uint8Array || Array.isArray(data)) return wrapBuffer(new Uint8Array(data));
      if (data && data.buffer instanceof ArrayBuffer) return wrapBuffer(new Uint8Array(data.buffer));
      var e = String(enc || 'utf8').toLowerCase();
      var s = String(data == null ? '' : data);
      if (e === 'base64') return wrapBuffer(base64ToBytes(s));
      if (e === 'hex') return wrapBuffer(hexToBytes(s));
      if (e === 'latin1' || e === 'binary') {
        var arr = new Uint8Array(s.length);
        for (var i = 0; i < s.length; i++) arr[i] = s.charCodeAt(i) & 0xff;
        return wrapBuffer(arr);
      }
      return wrapBuffer(utf8ToBytes(s));
    },
    alloc: function (len, fill) {
      var arr = new Uint8Array(len || 0);
      if (fill !== undefined) arr.fill(Number(fill) & 0xff);
      return wrapBuffer(arr);
    },
    isBuffer: function (obj) {
      return !!(obj && (obj._isBuffer || obj instanceof Uint8Array));
    },
    concat: function (list) {
      var total = 0;
      for (var i = 0; i < list.length; i++) total += list[i].length;
      var out = new Uint8Array(total);
      var offset = 0;
      for (var j = 0; j < list.length; j++) {
        out.set(list[j], offset);
        offset += list[j].length;
      }
      return wrapBuffer(out);
    }
  };

  function encodeForm(obj) {
    var parts = [];
    for (var k in obj) {
      if (Object.prototype.hasOwnProperty.call(obj, k)) {
        parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(obj[k] == null ? '' : String(obj[k])));
      }
    }
    return parts.join('&');
  }

  /* ───────────────────────── HTTP 异步回调桥 ───────────────────────── */
  window.__lxHttpDone = function (reqId, resJson) {
    var cb = window.__lxHttpPending[reqId];
    if (!cb) return;
    delete window.__lxHttpPending[reqId];
    try {
      var res = JSON.parse(resJson);
      if (res.error && (!res.statusCode || res.statusCode <= 0)) {
        cb(new Error(res.error), null, null);
        return;
      }
      var rawBody = res.body == null ? '' : String(res.body);
      var parsed = rawBody;
      var t = rawBody.trim();
      if (t.charAt(0) === '{' || t.charAt(0) === '[') {
        try { parsed = JSON.parse(t); } catch (_) {}
      }
      var resp = {
        statusCode: res.statusCode || 200,
        statusMessage: res.statusMessage || '',
        headers: res.headers || {},
        body: parsed,
        raw: rawBody
      };
      cb(null, resp, parsed);
    } catch (e) {
      cb(e, null, null);
    }
  };

  /* ───────────────────────── 构造隔离 lx 环境 ───────────────────────── */
  function createLxApi(key, code, meta, onInited) {
    var EVENT_NAMES = {
      request: 'request',
      inited: 'inited',
      updateAlert: 'updateAlert'
    };
    var env = {
      handlers: {},
      initData: null,
      inited: false,
      onInited: onInited
    };

    var utils = {
      buffer: {
        from: function (data, enc) { return LxBuffer.from(data, enc); },
        bufToString: function (buf, format) {
          if (buf == null) return '';
          if (typeof buf === 'string') return buf;
          return wrapBuffer(buf instanceof Uint8Array ? buf : new Uint8Array(buf)).toString(format || 'utf8');
        }
      },
      crypto: {
        md5: function (str) {
          return String(__nexttv.lxMd5(String(str == null ? '' : str)));
        },
        randomBytes: function (size) {
          var len = Math.max(0, Number(size) || 0);
          var arr = new Uint8Array(len);
          if (typeof crypto !== 'undefined' && crypto.getRandomValues) {
            crypto.getRandomValues(arr);
          } else {
            for (var i = 0; i < len; i++) arr[i] = Math.floor(Math.random() * 256);
          }
          return wrapBuffer(arr);
        },
        aesEncrypt: function (buffer, mode, keyData, ivData) {
          var b64In = utils.buffer.bufToString(
            typeof buffer === 'string' ? LxBuffer.from(buffer, 'utf8') : buffer,
            'base64'
          );
          var b64Key = typeof keyData === 'string'
            ? LxBuffer.from(keyData, 'utf8').toString('base64')
            : utils.buffer.bufToString(keyData, 'base64');
          var b64Iv = ivData
            ? (typeof ivData === 'string'
                ? LxBuffer.from(ivData, 'utf8').toString('base64')
                : utils.buffer.bufToString(ivData, 'base64'))
            : '';
          var outB64 = __nexttv.lxCrypto('aesEncrypt', JSON.stringify({
            data: b64In,
            mode: String(mode || 'aes-128-ecb'),
            key: b64Key,
            iv: b64Iv
          }));
          return LxBuffer.from(outB64 || '', 'base64');
        },
        rsaEncrypt: function (buffer, pubKey) {
          var b64In = typeof buffer === 'string'
            ? LxBuffer.from(buffer, 'utf8').toString('base64')
            : utils.buffer.bufToString(buffer, 'base64');
          var outB64 = __nexttv.lxCrypto('rsaEncrypt', JSON.stringify({
            data: b64In,
            key: String(pubKey || '')
          }));
          return LxBuffer.from(outB64 || '', 'base64');
        }
      },
      zlib: {
        inflate: function (buf) {
          var b64In = utils.buffer.bufToString(buf, 'base64');
          var outB64 = __nexttv.lxCrypto('inflate', JSON.stringify({ data: b64In }));
          return Promise.resolve(LxBuffer.from(outB64 || '', 'base64'));
        },
        deflate: function (buf) {
          var b64In = utils.buffer.bufToString(buf, 'base64');
          var outB64 = __nexttv.lxCrypto('deflate', JSON.stringify({ data: b64In }));
          return Promise.resolve(LxBuffer.from(outB64 || '', 'base64'));
        }
      }
    };

    var lx = {
      EVENT_NAMES: EVENT_NAMES,
      env: 'mobile',
      version: '2.0.0',
      currentScriptInfo: {
        name: (meta && meta.name) || key,
        description: (meta && meta.description) || '',
        version: (meta && meta.version) || '1.0.0',
        author: (meta && meta.author) || '',
        homepage: '',
        rawScript: code
      },
      on: function (event, listener) {
        if (typeof listener === 'function') env.handlers[event] = listener;
      },
      send: function (event, data) {
        if (event === EVENT_NAMES.inited) {
          env.inited = true;
          env.initData = data || { status: true };
          if (env.onInited) {
            var fn = env.onInited;
            env.onInited = null;
            fn(null, env.initData);
          }
        }
        return Promise.resolve();
      },
      request: function (url, options, callback) {
        if (typeof options === 'function') {
          callback = options;
          options = {};
        }
        options = options || {};
        var reqId = 'r' + (++__lxHttpSeq);
        var headers = Object.assign({}, options.headers || {});
        var method = String(options.method || 'GET').toUpperCase();
        var body = null;
        var contentType = headers['Content-Type'] || headers['content-type'] || null;

        if (options.form && typeof options.form === 'object') {
          body = encodeForm(options.form);
          contentType = contentType || 'application/x-www-form-urlencoded';
        } else if (options.formData && typeof options.formData === 'object') {
          body = encodeForm(options.formData);
          contentType = contentType || 'application/x-www-form-urlencoded';
        } else if (options.body !== undefined && options.body !== null) {
          if (typeof options.body === 'string') {
            body = options.body;
          } else {
            body = JSON.stringify(options.body);
            contentType = contentType || 'application/json';
          }
        }

        window.__lxHttpPending[reqId] = typeof callback === 'function' ? callback : function () {};
        var followRedirects = options.follow_max === 0 ? false : true;
        try {
          __nexttv.lxHttpAsync(
            reqId,
            String(url),
            JSON.stringify({
              method: method,
              headers: headers,
              body: body,
              contentType: contentType,
              followRedirects: followRedirects,
              timeout: Number(options.timeout || 12000)
            })
          );
        } catch (e) {
          var cb = window.__lxHttpPending[reqId];
          delete window.__lxHttpPending[reqId];
          if (cb) cb(e, null, null);
        }
        return function cancel() {};
      },
      utils: utils
    };

    return { lx: lx, env: env };
  }

  /* ───────────────────────── 安装 & 请求入口 ───────────────────────── */
  window.__lxInstall = function (key, code, metaJson, callId) {
    try {
      var meta = {};
      try { meta = JSON.parse(metaJson || '{}'); } catch (_) {}

      var settled = false;
      var fastTimer = null;
      var timer = null;
      function finish(ok, payloadOrErr) {
        if (settled) return;
        settled = true;
        clearTimeout(fastTimer);
        clearTimeout(timer);
        if (ok) {
          __nexttv.onResult(callId, JSON.stringify({ ok: true, value: payloadOrErr }));
        } else {
          __nexttv.onResult(callId, JSON.stringify({ ok: false, error: String(payloadOrErr) }));
        }
      }

      var bundle = createLxApi(key, code, meta, function (_err, initData) {
        finish(true, initData || { status: true });
      });
      window.__lxEnv[key] = bundle;

      fastTimer = setTimeout(function () {
        // 多数脚本（如长青 SVIP）会同步注册 lx.on('request')，但把 send(inited) 挂在耗时的
        // 更新检测网络请求后面；1.2s 内若已拿到 request 处理器直接就绪，避免白等 6.5s 超时。
        if (!settled && typeof bundle.env.handlers.request === 'function') {
          finish(true, bundle.env.initData || { status: true });
        }
      }, 1200);

      timer = setTimeout(function () {
        if (bundle.env.handlers.request) {
          finish(true, bundle.env.initData || { status: true });
        } else {
          finish(false, '脚本初始化超时（未调用 send(inited)）');
        }
      }, 6500);

      var sandboxGlobal = {
        lx: bundle.lx,
        Buffer: LxBuffer,
        console: console,
        Promise: Promise,
        JSON: JSON,
        Math: Math,
        Date: Date,
        Array: Array,
        Object: Object,
        String: String,
        Number: Number,
        Boolean: Boolean,
        Map: Map,
        Set: Set,
        RegExp: RegExp,
        Error: Error,
        Uint8Array: Uint8Array,
        ArrayBuffer: ArrayBuffer,
        URL: typeof URL !== 'undefined' ? URL : undefined,
        URLSearchParams: typeof URLSearchParams !== 'undefined' ? URLSearchParams : undefined,
        TextEncoder: typeof TextEncoder !== 'undefined' ? TextEncoder : undefined,
        TextDecoder: typeof TextDecoder !== 'undefined' ? TextDecoder : undefined,
        setTimeout: setTimeout,
        clearTimeout: clearTimeout,
        atob: atob,
        btoa: btoa,
        encodeURIComponent: encodeURIComponent,
        decodeURIComponent: decodeURIComponent,
        encodeURI: encodeURI,
        decodeURI: decodeURI,
        parseInt: parseInt,
        parseFloat: parseFloat,
        isNaN: isNaN
      };
      sandboxGlobal.globalThis = sandboxGlobal;
      sandboxGlobal.window = sandboxGlobal;
      sandboxGlobal.self = sandboxGlobal;

      var fn = new Function(
        'globalThis', 'lx', 'window', 'self', 'Buffer', 'require', 'process',
        code
      );
      fn(sandboxGlobal, bundle.lx, sandboxGlobal, sandboxGlobal, LxBuffer, undefined, undefined);

      // 某些同步极简脚本只注册 lx.on('request') 而把 send(inited) 放微任务里
      setTimeout(function () {
        if (!settled && bundle.env.inited) {
          finish(true, bundle.env.initData || { status: true });
        }
      }, 50);
    } catch (e) {
      __nexttv.onResult(callId, JSON.stringify({ ok: false, error: String((e && e.message) || e) }));
    }
  };

  window.__lxRequest = function (key, source, action, infoJson, callId) {
    try {
      var bundle = window.__lxEnv[key];
      if (!bundle) throw new Error('脚本未安装: ' + key);
      var handler = bundle.env.handlers.request;
      if (typeof handler !== 'function') throw new Error('脚本未注册 request 处理器');
      var info = JSON.parse(infoJson || '{}');
      Promise.resolve()
        .then(function () {
          return handler({ source: source, action: action, info: info });
        })
        .then(function (val) {
          if (typeof val === 'string') return val;
          if (val && typeof val.url === 'string') return val.url;
          if (val && val.data && typeof val.data.url === 'string') return val.data.url;
          return JSON.stringify(val);
        })
        .then(function (url) {
          __nexttv.onResult(callId, JSON.stringify({ ok: true, value: String(url || '') }));
        })
        .catch(function (err) {
          __nexttv.onResult(callId, JSON.stringify({ ok: false, error: String((err && err.message) || err) }));
        });
    } catch (e) {
      __nexttv.onResult(callId, JSON.stringify({ ok: false, error: String((e && e.message) || e) }));
    }
  };
})();
