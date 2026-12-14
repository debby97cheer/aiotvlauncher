/*
 * LNReader 插件运行时垫片。
 *
 * LNReader 的插件是 **CommonJS** 模块（编译自 TS），运行时只依赖四个东西：
 *   require("cheerio")            —— 解析 HTML 的 jQuery 风格选择器
 *   require("@libs/fetch")        —— fetchApi / fetchText / fetchHtml
 *   require("@libs/filterInputs")  —— FilterTypes 枚举
 *   require("@libs/novelStatus")   —— NovelStatus 枚举
 *
 * 这里不引第三方库：WebView 自带 DOMParser + querySelectorAll，
 * 用它实现一个 **cheerio 兼容层** 就够了（插件真正用到的 API 只有几十个）。
 *
 * 网络请求全部走 Kotlin 侧的 __nexttv.http(...)，是同步调用（JS 线程会阻塞到返回），
 * 对外再用 Promise 包一层，插件里 `await fetchText(...)` 的写法原样可用。
 */
(function () {
  'use strict';
  if (window.__lnEnv) return;
  window.__lnEnv = {};

  /* ───────────────────────── 小工具 ───────────────────────── */

  function isEl(n) { return !!n && n.nodeType === 1; }

  function arr(x) { return x ? Array.prototype.slice.call(x) : []; }

  function uniq(list) {
    var seen = [], out = [];
    for (var i = 0; i < list.length; i++) {
      if (seen.indexOf(list[i]) < 0) { seen.push(list[i]); out.push(list[i]); }
    }
    return out;
  }

  function sortDoc(a, b) {
    if (a === b) return 0;
    var p = a.compareDocumentPosition(b);
    return (p & 4) ? -1 : 1;
  }

  /** 顶层逗号切分：`a, b:has(c,d)` 里的逗号不该切。 */
  function splitTop(sel, sep) {
    var out = [], depth = 0, quote = null, buf = '';
    for (var i = 0; i < sel.length; i++) {
      var ch = sel.charAt(i);
      if (quote) { buf += ch; if (ch === quote) quote = null; continue; }
      if (ch === '"' || ch === "'") { quote = ch; buf += ch; continue; }
      if (ch === '(' || ch === '[') depth++;
      if (ch === ')' || ch === ']') depth--;
      if (ch === sep && depth === 0) { out.push(buf); buf = ''; continue; }
      buf += ch;
    }
    if (buf) out.push(buf);
    return out;
  }

  /**
   * 把 jQuery 私有伪类从选择器里摘出来，剩下的交给原生 querySelectorAll。
   * 原生不支持 :contains / :eq / :first / :last / :gt / :lt / :even / :odd。
   */
  function parseSelector(sel) {
    var preds = [];

    sel = sel.replace(/:contains\(\s*(?:"([^"]*)"|'([^']*)'|([^)]*))\s*\)/g, function (_m, a, b, c) {
      preds.push({ n: 'contains', a: a !== undefined ? a : (b !== undefined ? b : (c || '')) });
      return '';
    });
    sel = sel.replace(/:(eq|gt|lt)\(\s*(-?\d+)\s*\)/g, function (_m, n, v) {
      preds.push({ n: n, a: parseInt(v, 10) });
      return '';
    });
    sel = sel.replace(/:(first|last|even|odd)\b(?!-)/g, function (_m, n) {
      preds.push({ n: n, a: 0 });
      return '';
    });
    return { clean: sel.trim(), preds: preds };
  }

  function applyPreds(nodes, preds) {
    for (var i = 0; i < preds.length; i++) {
      var p = preds[i];
      switch (p.n) {
        case 'contains':
          nodes = nodes.filter(function (n) { return (n.textContent || '').indexOf(p.a) >= 0; });
          break;
        case 'eq':
          nodes = [p.a < 0 ? nodes[nodes.length + p.a] : nodes[p.a]].filter(Boolean);
          break;
        case 'first': nodes = nodes.slice(0, 1); break;
        case 'last': nodes = nodes.slice(-1); break;
        case 'gt': nodes = nodes.slice(p.a + 1); break;
        case 'lt': nodes = nodes.slice(0, p.a); break;
        case 'even': nodes = nodes.filter(function (_n, k) { return k % 2 === 0; }); break;
        case 'odd': nodes = nodes.filter(function (_n, k) { return k % 2 === 1; }); break;
      }
    }
    return nodes;
  }

  function simpleMatch(node, sel) {
    var m = sel.match(/^([a-zA-Z0-9*]+)?(.*)$/);
    var tag = m[1] || '*';
    if (tag !== '*' && node.tagName.toLowerCase() !== tag.toLowerCase()) return false;
    var rest = m[2] || '';
    var cls = rest.match(/\.([\w-]+)/g) || [];
    for (var i = 0; i < cls.length; i++) if (!node.classList.contains(cls[i].slice(1))) return false;
    var ids = rest.match(/#([\w-]+)/g) || [];
    for (var j = 0; j < ids.length; j++) if (node.id !== ids[j].slice(1)) return false;
    return true;
  }

  /** 在若干根节点下按选择器找后代（不含根本身，与 cheerio 的 find 一致）。 */
  function selectAll(selector, roots) {
    if (!selector) return [];
    var groups = splitTop(selector, ',');
    var out = [];
    for (var g = 0; g < groups.length; g++) {
      var parsed = parseSelector(groups[g]);
      var clean = parsed.clean || '*';
      var found = [];
      for (var r = 0; r < roots.length; r++) {
        var root = roots[r];
        if (!root || !root.querySelectorAll) continue;
        try {
          found = found.concat(arr(root.querySelectorAll(clean)));
        } catch (e) {
          found = found.concat(arr(root.getElementsByTagName('*')).filter(function (n) {
            return simpleMatch(n, clean);
          }));
        }
      }
      out = out.concat(applyPreds(uniq(found), parsed.preds));
    }
    return uniq(out).sort(sortDoc);
  }

  /* ───────────────────────── Set：jQuery 集合 ───────────────────────── */

  function Set(nodes) {
    this.nodes = nodes || [];
    this.length = this.nodes.length;
    for (var i = 0; i < this.nodes.length; i++) this[i] = this.nodes[i];
  }

  var P = Set.prototype;

  P.each = function (fn) {
    for (var i = 0; i < this.nodes.length; i++) {
      if (fn.call(this.nodes[i], i, this.nodes[i]) === false) break;
    }
    return this;
  };
  P.map = function (fn) {
    var out = [];
    this.each(function (i, n) {
      var v = fn.call(n, i, n);
      if (v !== null && v !== undefined) out.push(v);
    });
    return new Set(out);
  };
  P.get = function (i) { return i === undefined ? this.nodes.slice() : this.nodes[i < 0 ? this.nodes.length + i : i]; };
  P.toArray = function () { return this.nodes.slice(); };
  P.eq = function (i) { return new Set([this.nodes[i < 0 ? this.nodes.length + i : i]].filter(Boolean)); };
  P.first = function () { return new Set(this.nodes.slice(0, 1)); };
  P.last = function () { return new Set(this.nodes.slice(-1)); };
  P.slice = function (a, b) { return new Set(this.nodes.slice(a, b)); };
  P.index = function (el) {
    if (el === undefined) {
      var p = this.nodes[0] && this.nodes[0].parentNode;
      return p ? arr(p.children).indexOf(this.nodes[0]) : -1;
    }
    var target = el instanceof Set ? el.nodes[0] : el;
    return this.nodes.indexOf(target);
  };

  P.find = function (sel) { return new Set(selectAll(sel, this.nodes)); };
  P.children = function (sel) {
    var out = [];
    this.each(function (_i, n) { out = out.concat(arr(n.children)); });
    if (sel) out = out.filter(function (n) {
      try { return matches(n, sel); } catch (e) { return simpleMatch(n, sel); }
    });
    return new Set(uniq(out));
  };
  P.contents = function () {
    var out = [];
    this.each(function (_i, n) { out = out.concat(arr(n.childNodes)); });
    return new Set(out);
  };
  P.parent = function (sel) {
    var out = [];
    this.each(function (_i, n) { if (n.parentNode && n.parentNode.nodeType === 1) out.push(n.parentNode); });
    out = uniq(out);
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.parents = function (sel) {
    var out = [];
    this.each(function (_i, n) {
      var p = n.parentNode;
      while (p && p.nodeType === 1) { out.push(p); p = p.parentNode; }
    });
    out = uniq(out);
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.closest = function (sel) {
    var out = [];
    this.each(function (_i, n) {
      var p = n;
      while (p && p.nodeType === 1) {
        if (matches(p, sel)) { out.push(p); break; }
        p = p.parentNode;
      }
    });
    return new Set(uniq(out));
  };
  P.next = function (sel) {
    var out = [];
    this.each(function (_i, n) { if (n.nextElementSibling) out.push(n.nextElementSibling); });
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.prev = function (sel) {
    var out = [];
    this.each(function (_i, n) { if (n.previousElementSibling) out.push(n.previousElementSibling); });
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.nextAll = function (sel) {
    var out = [];
    this.each(function (_i, n) {
      var s = n.nextElementSibling;
      while (s) { out.push(s); s = s.nextElementSibling; }
    });
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.prevAll = function (sel) {
    var out = [];
    this.each(function (_i, n) {
      var s = n.previousElementSibling;
      while (s) { out.push(s); s = s.previousElementSibling; }
    });
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.siblings = function (sel) {
    var out = [];
    this.each(function (_i, n) {
      if (n.parentNode) out = out.concat(arr(n.parentNode.children).filter(function (c) { return c !== n; }));
    });
    out = uniq(out);
    return new Set(sel ? out.filter(function (n) { return matches(n, sel); }) : out);
  };
  P.filter = function (sel) {
    if (typeof sel === 'function') {
      return new Set(this.nodes.filter(function (n, i) { return sel.call(n, i, n); }));
    }
    return new Set(this.nodes.filter(function (n) { return matches(n, sel); }));
  };
  P.not = function (sel) {
    if (typeof sel === 'function') {
      return new Set(this.nodes.filter(function (n, i) { return !sel.call(n, i, n); }));
    }
    return new Set(this.nodes.filter(function (n) { return !matches(n, sel); }));
  };
  P.is = function (sel) {
    if (typeof sel === 'function') return this.nodes.some(function (n, i) { return !!sel.call(n, i, n); });
    return this.nodes.some(function (n) { return matches(n, sel); });
  };
  P.has = function (sel) {
    return new Set(this.nodes.filter(function (n) { return selectAll(sel, [n]).length > 0; }));
  };
  P.add = function (other) {
    var add = other instanceof Set ? other.nodes : (typeof other === 'string' ? selectAll(other, [document]) : [other]);
    return new Set(uniq(this.nodes.concat(add)));
  };

  P.text = function (v) {
    if (v === undefined) {
      return this.nodes.map(function (n) { return n.textContent || ''; }).join('');
    }
    this.nodes.forEach(function (n) { n.textContent = String(v); });
    return this;
  };
  P.html = function (v) {
    if (v === undefined) {
      var n0 = this.nodes[0];
      if (!n0) return null;
      return n0.nodeType === 1 ? n0.innerHTML : (n0.textContent || '');
    }
    this.nodes.forEach(function (n) { n.innerHTML = String(v); });
    return this;
  };
  P.outerHtml = function () {
    var n = this.nodes[0];
    return n ? (n.outerHTML || '') : '';
  };
  P.attr = function (k, v) {
    if (typeof k === 'object' && k !== null) {
      var self = this;
      Object.keys(k).forEach(function (key) { self.attr(key, k[key]); });
      return this;
    }
    if (v === undefined) {
      var n = this.nodes[0];
      if (!n) return undefined;
      var got = n.getAttribute && n.getAttribute(k);
      return got === null ? undefined : got;
    }
    this.nodes.forEach(function (n) {
      if (v === null || v === false) n.removeAttribute(k);
      else n.setAttribute(k, String(v));
    });
    return this;
  };
  P.removeAttr = function (k) {
    this.nodes.forEach(function (n) { n.removeAttribute(k); });
    return this;
  };
  P.prop = function (k, v) {
    if (v === undefined) return this.nodes[0] ? this.nodes[0][k] : undefined;
    this.nodes.forEach(function (n) { n[k] = v; });
    return this;
  };
  P.val = function (v) {
    if (v === undefined) {
      var n = this.nodes[0];
      return n ? (n.value !== undefined ? n.value : (n.getAttribute('value') || '')) : '';
    }
    this.nodes.forEach(function (n) { n.value = v; });
    return this;
  };
  P.data = function (k, v) {
    if (v === undefined) {
      var n = this.nodes[0];
      if (!n) return undefined;
      var camel = k.replace(/-([a-z])/g, function (_m, c) { return c.toUpperCase(); });
      if (n.dataset && n.dataset[camel] !== undefined) return n.dataset[camel];
      return n.getAttribute('data-' + k) || undefined;
    }
    this.nodes.forEach(function (n) { if (n.dataset) n.dataset[k.replace(/-([a-z])/g, function (_m, c) { return c.toUpperCase(); })] = String(v); });
    return this;
  };
  P.css = function (k, v) {
    if (v === undefined) {
      var n = this.nodes[0];
      return n ? (n.style ? n.style[k] || '' : '') : '';
    }
    this.nodes.forEach(function (n) { if (n.style) n.style[k] = v; });
    return this;
  };
  P.addClass = function (c) {
    var self = this;
    String(c).split(/\s+/).filter(Boolean).forEach(function (k) {
      self.nodes.forEach(function (n) { if (n.classList) n.classList.add(k); });
    });
    return this;
  };
  P.removeClass = function (c) {
    var self = this;
    if (c === undefined) {
      this.nodes.forEach(function (n) { if (n.classList) n.className = ''; });
      return this;
    }
    String(c).split(/\s+/).filter(Boolean).forEach(function (k) {
      self.nodes.forEach(function (n) { if (n.classList) n.classList.remove(k); });
    });
    return this;
  };
  P.hasClass = function (c) {
    return this.nodes.some(function (n) { return n.classList && n.classList.contains(c); });
  };
  P.toggleClass = function (c) {
    var self = this;
    String(c).split(/\s+/).filter(Boolean).forEach(function (k) {
      self.nodes.forEach(function (n) {
        if (!n.classList) return;
        if (n.classList.contains(k)) n.classList.remove(k); else n.classList.add(k);
      });
    });
    return this;
  };

  function toNodes(x) {
    if (x === undefined || x === null) return [];
    if (x instanceof Set) return x.nodes;
    if (typeof x === 'string') {
      var doc = new DOMParser().parseFromString('<div id="__lnwrap">' + x + '</div>', 'text/html');
      var wrap = doc.getElementById('__lnwrap');
      return wrap ? arr(wrap.childNodes).filter(isEl) : [];
    }
    if (isEl(x) || x.nodeType) return [x];
    if (typeof x === 'object' && x.length !== undefined) return arr(x);
    return [];
  }

  P.append = function (x) {
    var add = toNodes(x);
    this.nodes.forEach(function (n) { add.forEach(function (c) { n.appendChild(c.cloneNode(true)); }); });
    return this;
  };
  P.prepend = function (x) {
    var add = toNodes(x);
    this.nodes.forEach(function (n) {
      for (var i = add.length - 1; i >= 0; i--) n.insertBefore(add[i].cloneNode(true), n.firstChild);
    });
    return this;
  };
  P.after = function (x) {
    var add = toNodes(x);
    this.nodes.forEach(function (n) {
      var ref = n.nextSibling;
      add.forEach(function (c) { n.parentNode.insertBefore(c.cloneNode(true), ref); });
    });
    return this;
  };
  P.before = function (x) {
    var add = toNodes(x);
    this.nodes.forEach(function (n) {
      add.forEach(function (c) { n.parentNode.insertBefore(c.cloneNode(true), n); });
    });
    return this;
  };
  P.replaceWith = function (x) {
    var add = toNodes(x);
    this.nodes.forEach(function (n) {
      add.forEach(function (c) { n.parentNode.insertBefore(c.cloneNode(true), n); });
      n.parentNode.removeChild(n);
    });
    return this;
  };
  P.remove = function (sel) {
    var target = sel ? this.filter(sel).nodes : this.nodes;
    target.forEach(function (n) { if (n.parentNode) n.parentNode.removeChild(n); });
    return this;
  };
  P.empty = function () {
    this.nodes.forEach(function (n) { n.innerHTML = ''; });
    return this;
  };
  P.clone = function () { return new Set(this.nodes.map(function (n) { return n.cloneNode(true); })); };
  P.serialize = P.outerHtml;
  P.end = function () { return this; };

  function matches(node, sel) {
    if (!node || node.nodeType !== 1) return false;
    var parsed = parseSelector(String(sel));
    var clean = parsed.clean || '*';
    try {
      if (node.webkitMatchesSelector ? node.webkitMatchesSelector(clean) : node.matches(clean)) {
        return applyPreds([node], parsed.preds).length > 0;
      }
      return false;
    } catch (e) {
      return simpleMatch(node, clean);
    }
  }

  /* ───────────────────────── $ / load ───────────────────────── */

  function build(doc) {
    function q(sel, ctx) {
      if (sel === undefined || sel === null) return new Set([]);
      if (sel instanceof Set) return sel;
      if (typeof sel === 'function') { setTimeout(sel, 0); return new Set([]); }
      if (typeof sel === 'string') {
        var s = sel.trim();
        if (!s) return new Set([]);
        if (s.charAt(0) === '<') return new Set(toNodes(s));
        var roots = ctx ? toNodes(ctx instanceof Set ? ctx.nodes : ctx) : [doc];
        return new Set(selectAll(s, roots));
      }
      if (isEl(sel) || sel.nodeType) return new Set([sel]);
      if (typeof sel === 'object' && sel.length !== undefined) return new Set(arr(sel).filter(function (n) { return n && n.nodeType; }));
      return new Set([]);
    }

    q.fn = P;
    q.load = load;
    q.root = function () { return new Set([doc.documentElement]); };
    /* cheerio 的静态方法：不少插件写 `load(html).text()`，把整页文本当下沉结果 */
    q.text = function (v) {
      var root = doc.body || doc.documentElement;
      if (v === undefined) return root ? (root.textContent || '') : '';
      if (root) root.textContent = String(v);
      return q;
    };
    q.xml = function (v) {
      if (v === undefined) return doc.documentElement.outerHTML;
      return q;
    };
    q.html = function (x) {
      if (x === undefined) return doc.documentElement.outerHTML;
      doc.documentElement.innerHTML = String(x);
      return q;
    };
    q.parseHTML = function (str) { return toNodes(str); };
    q.contains = function (a, b) { return a !== b && a.contains(b); };
    q.extend = function () {
      var args = arguments, deep = false, i = 0;
      if (typeof args[0] === 'boolean') { deep = args[0]; i = 1; }
      var target = args[i++] || {};
      for (; i < args.length; i++) {
        var src = args[i];
        if (!src) continue;
        for (var k in src) {
          if (!Object.prototype.hasOwnProperty.call(src, k)) continue;
          if (deep && src[k] && typeof src[k] === 'object' && !Array.isArray(src[k])) {
            target[k] = q.extend(true, target[k] || {}, src[k]);
          } else {
            target[k] = src[k];
          }
        }
      }
      return target;
    };
    q.each = function (obj, fn) {
      if (obj instanceof Set) return obj.each(fn);
      if (Array.isArray(obj)) { obj.forEach(function (v, i) { fn.call(v, i, v); }); return obj; }
      Object.keys(obj || {}).forEach(function (k) { fn.call(obj[k], k, obj[k]); });
      return obj;
    };
    q.inArray = function (v, a) { return (a || []).indexOf(v); };
    q.isArray = Array.isArray;
    q.trim = function (s) { return String(s == null ? '' : s).trim(); };
    return q;
  }

  function load(html) {
    var doc = new DOMParser().parseFromString(String(html == null ? '' : html), 'text/html');
    return build(doc);
  }

  window.__cheerio = build(document);
  /* 让 `var r=require("cheerio"); r.load(x)` 与 `r.default.load(x)` 都能用 */
  window.__cheerio.default = window.__cheerio;
  window.__cheerio.load = load;

  /* ───────────────────────── 网络 ───────────────────────── */

  /**
   * 把 fetch(url, init) 的参数压成 Kotlin 能吃的扁平结构。
   * 重点在 body：插件常用 FormData / URLSearchParams，直接 JSON.stringify 会变成 "{}"。
   */
  function normalize(url, init) {
    var i = init || {};
    var headers = {};
    if (i.headers) {
      if (typeof i.headers.forEach === 'function' && !Array.isArray(i.headers)) {
        i.headers.forEach(function (v, k) { headers[k] = v; });
      } else {
        Object.keys(i.headers).forEach(function (k) { headers[k] = i.headers[k]; });
      }
    }
    var out = { url: url, init: { method: (i.method || 'GET').toUpperCase(), headers: headers } };
    var contentType = headers['Content-Type'] || headers['content-type'] || '';
    var b = i.body;
    if (b !== undefined && b !== null) {
      if (typeof b === 'string') {
        out.init.body = b;
      } else if (typeof FormData !== 'undefined' && b instanceof FormData) {
        var parts = [];
        b.forEach(function (v, k) { parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(v)); });
        out.init.body = parts.join('&');
        contentType = contentType || 'application/x-www-form-urlencoded; charset=utf-8';
      } else if (typeof URLSearchParams !== 'undefined' && b instanceof URLSearchParams) {
        out.init.body = b.toString();
        contentType = contentType || 'application/x-www-form-urlencoded; charset=utf-8';
      } else {
        out.init.body = JSON.stringify(b);
        contentType = contentType || 'application/json; charset=utf-8';
      }
    }
    if (contentType) out.init.contentType = contentType;
    return out;
  }

  function response(url, init) {
    return new Promise(function (resolve, reject) {
      var payload;
      try {
        payload = normalize(url, init);
      } catch (e) {
        reject(new Error('请求参数异常：' + e));
        return;
      }
      var r;
      try {
        r = JSON.parse(window.__nexttv.http(payload.url, JSON.stringify(payload.init)));
      } catch (e) {
        reject(new Error('请求异常：' + e));
        return;
      }
      if (!r || r.code < 0) {
        reject(new Error((r && r.error) || ('网络错误：' + url)));
        return;
      }
      var body = r.body == null ? '' : String(r.body);
      resolve({
        ok: r.code >= 200 && r.code < 400,
        status: r.code,
        statusText: '',
        url: url,
        redirected: false,
        headers: {
          get: function (k) { return ((r.headers || {})[String(k).toLowerCase()]) || ''; },
          has: function (k) { return !!((r.headers || {})[String(k).toLowerCase()]); },
        },
        text: function () { return Promise.resolve(body); },
        json: function () { return Promise.resolve().then(function () { return JSON.parse(body); }); },
        arrayBuffer: function () { return Promise.resolve(new TextEncoder().encode(body)); },
      });
    });
  }

  var lnFetch = {
    fetchApi: response,
    fetchText: function (url, init) { return response(url, init).then(function (r) { return r.text(); }); },
    fetchHtml: function (url, init) { return response(url, init).then(function (r) { return r.text(); }).then(function (t) { return load(t); }); },
    fetchProto: function (url, init) { return response(url, init); },
  };

  window.fetch = function (url, init) { return response(url, init); };
  window.Headers = window.Headers || function () {};
  window.Request = window.Request || function () {};
  window.Response = window.Response || function () {};

  /* ───────────────────────── 其它依赖垫片 ───────────────────────── */

  var novelStatus = {
    NovelStatus: {
      Unknown: 'Unknown',
      Ongoing: 'Ongoing',
      Completed: 'Completed',
      Licensed: 'Licensed',
      PublishingFinished: 'PublishingFinished',
      Cancelled: 'Cancelled',
      OnHiatus: 'OnHiatus',
    },
  };

  var filterInputs = {
    FilterTypes: {
      Picker: 'Picker',
      TextInput: 'TextInput',
      Exclude: 'Exclude',
      Switch: 'Switch',
      CheckboxGroup: 'CheckboxGroup',
      XCheckBoxGroup: 'XCheckBoxGroup',
    },
    FilterInput: function () {},
  };

  var defaultCover = {
    defaultCover: 'https://github.com/LNReader/lnreader-plugins/raw/plugins/v3.0.0/public/static/default_cover.png',
    defaultCoverBig: 'https://github.com/LNReader/lnreader-plugins/raw/plugins/v3.0.0/public/static/default_cover_big.png',
  };

  var storage = {
    storage: {
      get: function (k) { try { return JSON.parse(window.__nexttv.get(k) || 'null'); } catch (e) { return null; } },
      set: function (k, v) { window.__nexttv.set(k, JSON.stringify(v)); },
      delete: function (k) { window.__nexttv.set(k, ''); },
    },
  };

  /* dayjs：只实现插件里实际用到的几个方法（格式化、加减、比较） */
  function pad(n) { return (n < 10 ? '0' : '') + n; }
  function DayJs(input) {
    var d = input === undefined ? new Date() : (input instanceof Date ? input : new Date(input));
    if (isNaN(d.getTime())) d = new Date();
    this.d = d;
  }
  DayJs.prototype.format = function (fmt) {
    var d = this.d;
    var map = {
      YYYY: d.getFullYear(), MM: pad(d.getMonth() + 1), DD: pad(d.getDate()),
      HH: pad(d.getHours()), mm: pad(d.getMinutes()), ss: pad(d.getSeconds()),
      M: d.getMonth() + 1, D: d.getDate(),
    };
    return String(fmt || 'YYYY-MM-DD').replace(/YYYY|MM|DD|HH|mm|ss|M|D/g, function (k) { return map[k]; });
  };
  DayJs.prototype.valueOf = function () { return this.d.getTime(); };
  DayJs.prototype.toDate = function () { return this.d; };
  DayJs.prototype.unix = function () { return Math.floor(this.d.getTime() / 1000); };
  DayJs.prototype.add = function (n, unit) {
    var d = new Date(this.d.getTime());
    var u = String(unit || 'day');
    if (u.indexOf('day') === 0) d.setDate(d.getDate() + n);
    else if (u.indexOf('month') === 0) d.setMonth(d.getMonth() + n);
    else if (u.indexOf('year') === 0) d.setFullYear(d.getFullYear() + n);
    else if (u.indexOf('hour') === 0) d.setHours(d.getHours() + n);
    else if (u.indexOf('minute') === 0) d.setMinutes(d.getMinutes() + n);
    else if (u.indexOf('second') === 0) d.setSeconds(d.getSeconds() + n);
    return new DayJs(d);
  };
  DayJs.prototype.subtract = function (n, unit) { return this.add(-n, unit); };
  DayJs.prototype.isBefore = function (o) { return this.d.getTime() < new DayJs(o).d.getTime(); };
  DayJs.prototype.isAfter = function (o) { return this.d.getTime() > new DayJs(o).d.getTime(); };
  DayJs.prototype.diff = function (o) { return this.d.getTime() - new DayJs(o).d.getTime(); };
  var dayjs = function (v) { return new DayJs(v); };
  dayjs.extend = function () { return dayjs; };

  /* htmlparser2：用 DOMParser 走一遍 DOM，按事件回调形态吐出来 */
  function walkNode(node, h) {
    if (node.nodeType === 1) {
      var attribs = {};
      for (var i = 0; i < node.attributes.length; i++) attribs[node.attributes[i].name] = node.attributes[i].value;
      if (h.onopentag) h.onopentag(node.tagName.toLowerCase(), attribs);
      arr(node.childNodes).forEach(function (c) { walkNode(c, h); });
      if (h.onclosetag) h.onclosetag(node.tagName.toLowerCase());
    } else if (node.nodeType === 3) {
      if (h.ontext) h.ontext(node.nodeValue || '');
    }
  }
  var htmlparser2 = {
    Parser: function (handlers) {
      var self = this;
      this.h = handlers || {};
      this.write = function (html) {
        var doc = new DOMParser().parseFromString(String(html || ''), 'text/html');
        arr(doc.body.childNodes).forEach(function (c) { walkNode(c, self.h); });
        return self;
      };
      this.end = function () { return self; };
    },
    parseDocument: function (html) {
      return new DOMParser().parseFromString(String(html || ''), 'text/html');
    },
  };

  /* ───────────────────────── require ───────────────────────── */

  function req(name) {
    switch (name) {
      case 'cheerio': return window.__cheerio;
      case '@libs/fetch': return lnFetch;
      case '@libs/novelStatus': return novelStatus;
      case '@libs/filterInputs': return filterInputs;
      case '@libs/defaultCover': return defaultCover;
      case '@libs/storage': return storage;
      case '@libs/aes': return { aesDecrypt: function (v) { return v; }, aesEncrypt: function (v) { return v; } };
      case '@libs/isAbsoluteUrl': return { isAbsoluteUrl: function (u) { return /^https?:\/\//i.test(u || ''); } };
      case 'dayjs': return dayjs;
      case 'htmlparser2': return htmlparser2;
      default:
        if (name && name.indexOf('@libs/') === 0) return {};
        throw new Error('运行时缺少模块：' + name);
    }
  }

  /* ───────────────────────── 安装 / 调用 ───────────────────────── */

  window.__lnInstall = function (key, code) {
    var module = { exports: {} };
    var factory = new Function('require', 'module', 'exports', 'console', '__filename', code + '\n;return module.exports;');
    factory(req, module, module.exports, window.console, key + '.js');
    var exported = module.exports;
    var plugin = (exported && exported.default) || exported;
    if (!plugin || typeof plugin !== 'object') throw new Error('插件没有导出对象');
    window.__lnEnv[key] = { plugin: plugin };
    var methods = [];
    var walk = plugin;
    while (walk && Object.getPrototypeOf(walk)) {
      Object.getOwnPropertyNames(Object.getPrototypeOf(walk)).forEach(function (m) {
        if (m !== 'constructor' && methods.indexOf(m) < 0) methods.push(m);
      });
      walk = Object.getPrototypeOf(walk);
    }
    return JSON.stringify({
      name: plugin.name || '',
      site: plugin.site || '',
      version: String(plugin.version || ''),
      methods: methods,
    });
  };

  /**
   * 插件声明的筛选器 → 一组默认值。
   *
   * 大多数插件的 popularNovels / searchNovels 会直接读 `filters.xxx.value`，
   * 传 undefined 进去就会 `Cannot read properties of undefined`。
   * LNReader 本体是从"用户当前的筛选状态"里取，这里给一份默认值（第一项/默认开关）。
   */
  window.__lnFilters = function (key) {
    var env = window.__lnEnv[key];
    if (!env) return '{}';
    var declared = env.plugin.filters;
    var list = (typeof declared === 'function') ? declared.call(env.plugin) : declared;
    /* 两种写法都有：数组 [{key, type, ...}] 与对象 { sort: {...}, rank: {...} } */
    var pairs = [];
    if (Array.isArray(list)) {
      pairs = list.map(function (f) { return [f && f.key, f]; });
    } else if (list && typeof list === 'object') {
      pairs = Object.keys(list).map(function (k) { return [k, list[k]]; });
    }
    var out = {};
    pairs.forEach(function (pair) {
      var k = pair[0];
      var f = pair[1];
      if (!k || !f || typeof f !== 'object') return;
      var t = f.type;
      var hasValue = f.value !== undefined && f.value !== null && f.value !== '';
      if (t === 'Switch') {
        out[k] = !!f.value;
      } else if (t === 'CheckboxGroup' || t === 'XCheckBoxGroup' || t === 'Exclude') {
        out[k] = hasValue
          ? f.value
          : (f.options || []).filter(function (o) { return o.selected; }).map(function (o) { return o.value; });
      } else if (t === 'TextInput') {
        out[k] = hasValue ? f.value : '';
      } else {
        /* Picker，以及没写 type 但带 options 的老写法 */
        out[k] = hasValue ? f.value : ((f.options && f.options.length) ? f.options[0].value : '');
      }
    });
    return JSON.stringify(out);
  };

  window.__lnCall = function (key, method, argsJson, callId) {
    function fail(e) {
      window.__nexttv.onResult(callId, JSON.stringify({ ok: false, error: String((e && e.message) || e) }));
    }
    try {
      // 伪方法：取默认筛选值（不落到插件方法上）
      if (method === '@filters') {
        window.__nexttv.onResult(callId, JSON.stringify({ ok: true, value: window.__lnFilters(key) }));
        return;
      }
      var env = window.__lnEnv[key];
      if (!env) throw new Error('插件未加载：' + key);
      var target = env.plugin;
      var fn = target[method];
      if (typeof fn !== 'function') throw new Error('插件没有方法 ' + method);
      var args = JSON.parse(argsJson);
      Promise.resolve()
        .then(function () { return fn.apply(target, args); })
        .then(function (v) {
          window.__nexttv.onResult(callId, JSON.stringify({ ok: true, value: v === undefined ? null : v }));
        })
        .catch(fail);
    } catch (e) {
      fail(e);
    }
  };

  window.__lnReady = 'ok';
})();
