package com.yueying.player.data.source.park

/**
 * 自写 Park 兼容垫片（不含上游 AGPL 运行时代码）：在隐形 WebView 空白页中
 * 先注入本垫片、再执行用户安装的插件脚本。桥对象 `__ParkBridge` 由 Kotlin
 * 经 addJavascriptInterface 注入（http 异步回调、store/cookies/crypto 同步）。
 *
 * 子集范围（MVP）：register/error、html.parse/text/attr/unescape/strip/
 * paragraphs、url.parse/site/response、crypto（md5/sha256/hmac/aes-ecb/
 * aes-gcm/digestBytes/randomBytes/uuid）、utils（rateLimiter/mapLimit/
 * lruMap/parseCount/formatDate/toInt/toFloat）、createDomainResolver、
 * this.http（request/get/post/text/json/ensureOk）、this.store、
 * this.cookies、this.config、this.log（丢弃）。
 * 未实现：comments.*（返回空结构降级）、createVoiceArchive、
 * enableUpdateSubscriptions（no-op，能力在 manifest 阶段标记降级）。
 */
internal object ParkShim {
    // 垫片本体。注意：不得包含 Kotlin 字符串模板序列 $ 后跟 { 或字母，
    // JS 模板字符串一律用拼接代替。
    val JS: String = """
(function () {
  'use strict';
  var bridge = window.__ParkBridge;
  var plugin = null;
  var httpSeq = 0;
  var httpPending = {};

  function parkError(code, message, extra) {
    var e = new Error(message || code || '插件错误');
    e.code = code || 'UNKNOWN';
    if (extra && typeof extra === 'object') {
      if (extra.status != null) e.status = extra.status;
      if (extra.url != null) e.url = extra.url;
      if (extra.params != null) e.params = extra.params;
    }
    return e;
  }

  // ---- html ----
  var html = {
    parse: function (text) {
      return new DOMParser().parseFromString(String(text == null ? '' : text), 'text/html');
    },
    text: function (node) {
      if (!node) return '';
      var t = node.textContent == null ? '' : String(node.textContent);
      return t.replace(/\s+/g, ' ').trim();
    },
    attr: function (node, name) {
      if (!node || !node.getAttribute) return '';
      return node.getAttribute(name) || '';
    },
    unescape: function (s) {
      var ta = document.createElement('textarea');
      ta.innerHTML = String(s == null ? '' : s);
      return ta.value;
    },
    strip: function (s) {
      var d = html.parse(String(s == null ? '' : s));
      return html.text(d.body);
    },
    paragraphs: function (node) {
      if (!node) return [];
      var out = [];
      var blocks = node.querySelectorAll
        ? node.querySelectorAll('p, div, li, blockquote, h1, h2, h3, h4')
        : [];
      if (blocks.length) {
        for (var i = 0; i < blocks.length; i++) {
          var t = html.text(blocks[i]);
          if (t && out.indexOf(t) < 0) out.push(t);
        }
      }
      if (!out.length) {
        var raw = node.textContent == null ? '' : String(node.textContent);
        raw.split(/\n\s*\n/).forEach(function (p) {
          var t = p.replace(/\s+/g, ' ').trim();
          if (t) out.push(t);
        });
      }
      return out;
    }
  };

  // ---- url ----
  function hostAllowed(host, domains) {
    host = String(host || '').toLowerCase();
    if (!host || host === 'localhost' || host.slice(-6) === '.local') return false;
    if (/^[0-9.]+$/.test(host) || host.indexOf(':') >= 0) return false;
    for (var i = 0; i < domains.length; i++) {
      var d = String(domains[i] || '').toLowerCase().replace(/^\*\./, '');
      if (host === d || host.slice(-(d.length + 1)) === '.' + d) return true;
    }
    return false;
  }
  function parseUrl(value, base, domains) {
    try {
      var u = base ? new URL(String(value), String(base)) : new URL(String(value));
      if (u.protocol !== 'https:' && u.protocol !== 'http:') return null;
      if (u.username || u.password) return null;
      if (u.port && u.port !== '443' && u.port !== '80') return null;
      if (domains && domains.length && !hostAllowed(u.hostname, domains)) return null;
      u.hash = '';
      return u;
    } catch (e) { return null; }
  }
  var urlApi = {
    parse: parseUrl,
    site: function (source, value, base) {
      var domains = (source && source.domains) || (plugin && plugin.domains) || [];
      return parseUrl(value, base || (plugin && plugin.homepage), domains);
    },
    response: function (source, response, requested) {
      var finalUrl = response && response.url ? response.url : requested;
      var domains = (source && source.domains) || (plugin && plugin.domains) || [];
      var u = parseUrl(finalUrl, null, domains);
      if (!u) throw parkError('BLOCKED', '响应地址超出声明域名');
      return u;
    }
  };

  // ---- crypto（同步桥，await 与直用皆可）----
  function bridgeJson(fn, args) {
    var raw = bridge[fn].apply(bridge, args);
    return raw == null ? null : JSON.parse(raw);
  }
  var cryptoApi = {
    md5Hex: function (text) {
      if (Array.isArray(text)) return bridgeJson('cryptoMd5List', [JSON.stringify(text)]);
      return bridge.cryptoMd5(String(text));
    },
    sha256Hex: function (text) {
      if (Array.isArray(text)) return bridgeJson('cryptoSha256List', [JSON.stringify(text)]);
      return bridge.cryptoSha256(String(text));
    },
    hmacSha256Hex: function (key, text) { return bridge.cryptoHmacSha256(String(key), String(text)); },
    aesEcbDecrypt: function (base64, key) { return bridge.cryptoAesEcbDecrypt(String(base64), String(key)); },
    aesGcmEncrypt: function (pt, key, iv, aad) {
      return bridgeJson('cryptoAesGcm', ['encrypt', String(pt), String(key), String(iv), String(aad || '')]);
    },
    aesGcmDecrypt: function (ct, key, iv, aad) {
      return bridgeJson('cryptoAesGcm', ['decrypt', String(ct), String(key), String(iv), String(aad || '')]);
    },
    digestBytes: function (algo, bytes) {
      return bridgeJson('cryptoDigestBytes', [String(algo), JSON.stringify(bytes || [])]);
    },
    randomBytes: function (n) { return bridgeJson('cryptoRandomBytes', [Number(n) || 0]); },
    uuid: function () { return bridge.cryptoUuid(); }
  };

  // ---- utils ----
  var utils = {
    rateLimiter: function (ms) {
      var last = 0, chain = Promise.resolve();
      return function () {
        chain = chain.then(function () {
          var wait = Math.max(0, last + (Number(ms) || 0) - Date.now());
          last = Date.now() + wait;
          return wait ? new Promise(function (r) { setTimeout(r, wait); }) : null;
        });
        return chain;
      };
    },
    mapLimit: function (items, n, fn) {
      var limit = Math.max(1, Math.floor(Number(n) || 1));
      var out = new Array(items.length), idx = 0;
      function worker() {
        if (idx >= items.length) return Promise.resolve();
        var i = idx++;
        return Promise.resolve().then(function () { return fn(items[i], i); })
          .then(function (v) { out[i] = v; return worker(); });
      }
      var workers = [];
      for (var w = 0; w < Math.min(limit, items.length); w++) workers.push(worker());
      return Promise.all(workers).then(function () { return out; });
    },
    lruMap: function (cap) {
      var m = new Map(), capacity = Math.max(0, Math.floor(Number(cap) || 0));
      return {
        get: function (k) {
          if (!m.has(k)) return undefined;
          var v = m.get(k); m.delete(k); m.set(k, v); return v;
        },
        set: function (k, v) {
          if (capacity === 0) return;
          if (m.has(k)) m.delete(k);
          m.set(k, v);
          while (m.size > capacity) m.delete(m.keys().next().value);
        },
        has: function (k) { return m.has(k); },
        delete: function (k) { return m.delete(k); },
        clear: function () { m.clear(); }
      };
    },
    parseCount: function (s) {
      if (typeof s === 'number') return s;
      var t = String(s == null ? '' : s).replace(/,/g, '').trim();
      var m = /^([0-9]*\.?[0-9]+)\s*([万亿kKmM]?)/.exec(t);
      if (!m) return 0;
      var v = parseFloat(m[1]);
      if (m[2] === '万') v *= 10000;
      else if (m[2] === '亿') v *= 100000000;
      else if (m[2] === 'k' || m[2] === 'K') v *= 1000;
      else if (m[2] === 'm' || m[2] === 'M') v *= 1000000;
      return Math.round(v);
    },
    formatDate: function (ts) {
      var d = new Date(Number(ts) || 0);
      function p(n) { return (n < 10 ? '0' : '') + n; }
      return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
    },
    toInt: function (v, fallback) {
      var n = parseInt(v, 10);
      return isNaN(n) ? (fallback || 0) : n;
    },
    toFloat: function (v, fallback) {
      var n = parseFloat(v);
      return isNaN(n) ? (fallback || 0) : n;
    }
  };

  // ---- http（异步桥到 Kotlin OkHttp，白名单在 Kotlin 侧强制）----
  window.__parkHttpDone = function (id, json) {
    var p = httpPending[id];
    if (!p) return;
    delete httpPending[id];
    try {
      var r = JSON.parse(json);
      r.ok = r.status >= 200 && r.status < 300;
      r.json = function () { return JSON.parse(r.body); };
      p.resolve(r);
    } catch (e) { p.reject(parkError('PARSE', '宿主响应解析失败')); }
  };
  window.__parkHttpError = function (id, json) {
    var p = httpPending[id];
    if (!p) return;
    delete httpPending[id];
    var info = {};
    try { info = JSON.parse(json); } catch (e) {}
    p.reject(parkError(info.code || 'NETWORK', info.message || '网络请求失败',
      { status: info.status }));
  };
  function httpRequest(opts) {
    return new Promise(function (resolve, reject) {
      var id = ++httpSeq;
      httpPending[id] = { resolve: resolve, reject: reject };
      try {
        bridge.http(id, JSON.stringify(opts || {}));
      } catch (e) {
        delete httpPending[id];
        reject(parkError('CONFIG', '宿主 HTTP 桥不可用'));
      }
    });
  }
  function ensureOk(res) {
    if (!res || typeof res.status !== 'number') throw parkError('PARSE', '响应无效');
    if (res.status === 404 || res.status === 410) throw parkError('NOT_FOUND', '内容不存在', { status: res.status });
    if (res.status === 401) throw parkError('LOGIN_REQUIRED', '需要登录', { status: res.status });
    if (res.status === 403) throw parkError('BLOCKED', '访问受限（HTTP 403）', { status: res.status });
    if (res.status < 200 || res.status >= 300) {
      throw parkError('HTTP', '站点返回 HTTP ' + res.status, { status: res.status });
    }
    return res;
  }
  var http = {
    request: httpRequest,
    get: function (url, opts) {
      var o = Object.assign({}, opts || {}, { url: url, method: 'GET' });
      return httpRequest(o);
    },
    post: function (url, opts) {
      var o = Object.assign({}, opts || {}, { url: url, method: 'POST' });
      return httpRequest(o);
    },
    text: function (url, opts) {
      return http.get(url, opts).then(function (r) { ensureOk(r); return r.body; });
    },
    json: function (url, opts) {
      return http.get(url, opts).then(function (r) {
        ensureOk(r);
        try { return JSON.parse(r.body); }
        catch (e) { throw parkError('PARSE', '站点返回无效 JSON'); }
      });
    },
    ensureOk: ensureOk
  };

  // ---- store / cookies（同步桥持久化）----
  var store = {
    get: function (key, fallback) {
      try {
        var raw = bridge.storeGet(String(key));
        if (raw == null) return fallback;
        return JSON.parse(raw);
      } catch (e) { return fallback; }
    },
    set: function (key, value) {
      bridge.storeSet(String(key), value === undefined ? 'null' : JSON.stringify(value));
    },
    flush: function () { return Promise.resolve(); }
  };
  var cookies = {
    get: function (url) {
      try { return JSON.parse(bridge.cookiesGet(String(url)) || '{}'); }
      catch (e) { return {}; }
    },
    set: function (url, values) {
      bridge.cookiesSet(String(url), JSON.stringify(values || {}));
      return Promise.resolve();
    },
    clear: function (url) {
      bridge.cookiesClear(String(url));
      return Promise.resolve();
    }
  };

  // ---- 域名解析器（发布页找线路；候选仍过 Kotlin 白名单）----
  function createDomainResolver(cfg) {
    cfg = cfg || {};
    var current = null;
    try { current = store.get('parkResolverOrigin', null); } catch (e) {}
    if (current && cfg.accept && !cfg.accept(current)) current = null;
    if (!current) current = cfg.initialOrigin || null;
    function retryable(res) {
      return res && (res.status === 403 || res.status === 502 ||
        res.status === 503 || res.status === 504);
    }
    return {
      get origin() { return current; },
      request: function (ctx, path, options) {
        var opts = options || {};
        var method = String(opts.method || 'GET').toUpperCase();
        var replayable = method === 'GET' || method === 'HEAD' ||
          (opts.readOnly === true && opts.allowDomainRetry === true);
        function attempt(origin) {
          var o = Object.assign({}, opts, { url: new URL(path, origin).href, method: method });
          return httpRequest(o).then(function (response) {
            return { response: response, origin: origin };
          });
        }
        return attempt(current).then(function (r) {
          if (!replayable || !retryable(r.response) || !cfg.discover) return r;
          return discoverAndRetry(r);
        }, function (err) {
          var code = err && err.code;
          if (!replayable || !cfg.discover ||
              (code !== 'NETWORK' && code !== 'TIMEOUT' && code !== 'BLOCKED')) throw err;
          return discoverAndRetry(null);
        });
        function discoverAndRetry(first) {
          return Promise.resolve()
            .then(function () { return cfg.discover(http); })
            .then(function (candidates) {
              var list = (candidates || []).filter(function (o) {
                return o && o !== current && (!cfg.accept || cfg.accept(o));
              });
              var chain = Promise.reject(parkError('NETWORK', '无可用线路'));
              list.slice(0, 6).forEach(function (origin) {
                chain = chain.catch(function () {
                  return attempt(origin).then(function (r) {
                    if (retryable(r.response)) throw parkError('BLOCKED', '线路不可用');
                    if (cfg.verify && !cfg.verify(r.response.body)) {
                      throw parkError('PARSE', '线路校验失败');
                    }
                    current = origin;
                    try { store.set('parkResolverOrigin', origin); } catch (e) {}
                    return r;
                  });
                });
              });
              return chain.catch(function () {
                if (first) return first;
                throw parkError('NETWORK', '域名解析失败：无可用线路');
              });
            });
        }
      }
    };
  }

  // ---- register / manifest 抽取 / 调用分发 ----
  var METHOD_NAMES = ['feed', 'search', 'detail', 'videos', 'chapter',
    'textChapter', 'filterOptions', 'searchSuggestions', 'comments',
    'interaction', 'related', 'resolveLink', 'searchLink', 'random',
    'resolveImage', 'thumbnails', 'webVideo', 'onlineGame', 'gameResources',
    'resolveGameResource', 'reverseSearch', 'ranking', 'voiceDirectory',
    'voiceResource', 'init', 'onSettingsChanged'];
  function attachContext(p) {
    p.http = http;
    p.store = store;
    p.cookies = cookies;
    p.log = function () {};
    var cfg = {};
    (p.settings || []).forEach(function (s) {
      if (s && s.key && 'default' in s) cfg[s.key] = s.default;
    });
    p.config = cfg;
  }
  var Park = {
    register: function (obj) {
      plugin = obj;
      Park.__pending = obj;
      attachContext(obj);
      return obj;
    },
    error: parkError,
    html: html,
    url: urlApi,
    crypto: cryptoApi,
    utils: utils,
    comments: {
      html: function (s) { return html.strip(s); },
      text: function (s) { return String(s == null ? '' : s); },
      url: function (v, base) {
        var u = parseUrl(v, base, null);
        return u ? u.href : null;
      }
    },
    createDomainResolver: createDomainResolver,
    createVoiceArchive: function () {
      throw parkError('UNSUPPORTED', '音声目录插件宿主 MVP 暂不支持');
    },
    enableUpdateSubscriptions: function (obj) { return obj; }
  };
  window.Park = Park;

  window.__parkManifestJson = function () {
    if (!plugin) return null;
    var methods = METHOD_NAMES.filter(function (m) {
      return typeof plugin[m] === 'function';
    });
    var out = {
      key: plugin.key, name: plugin.name, version: plugin.version,
      type: plugin.type, category: plugin.category,
      homepage: plugin.homepage, domains: plugin.domains,
      defaultFeed: plugin.defaultFeed,
      feeds: (plugin.feeds || []).map(function (f) {
        return {
          key: f.key, label: f.label,
          options: (f.options || []).map(function (o) {
            return { key: o.key, dynamic: o.dynamic === true };
          })
        };
      }),
      settings: (plugin.settings || []).map(function (s) {
        return { key: s.key, default: s.default };
      }),
      searchFilters: plugin.searchFilters ? true : null,
      imageDecrypt: plugin.imageDecrypt || null,
      imageHeaders: plugin.imageHeaders || null,
      methods: methods
    };
    if (plugin.account) out.account = true;
    if (plugin.subscription) out.subscription = true;
    if (plugin.updateSubscriptions) out.updateSubscriptions = true;
    if (plugin.rankings) out.rankings = true;
    return JSON.stringify(out);
  };

  // Kotlin 调用入口：method + JSON 参数数组；结果经桥回调（大结果不走 evaluate 返回值）
  window.__parkCall = function (callId, method, argsJson) {
    function done(payload) { bridge.onResult(callId, JSON.stringify(payload)); }
    try {
      if (!plugin) throw parkError('CONFIG', '插件未注册');
      var fn = plugin[method];
      if (typeof fn !== 'function') throw parkError('UNSUPPORTED', '插件未实现 ' + method);
      var args = JSON.parse(argsJson || '[]');
      Promise.resolve()
        .then(function () { return fn.apply(plugin, args); })
        .then(function (result) {
          done({ ok: true, result: result === undefined ? null : result });
        }, function (err) {
          done({
            ok: false,
            code: (err && err.code) || 'UNKNOWN',
            message: (err && err.message) || String(err),
            status: (err && err.status) || null
          });
        });
    } catch (err) {
      done({
        ok: false,
        code: (err && err.code) || 'UNKNOWN',
        message: (err && err.message) || String(err),
        status: (err && err.status) || null
      });
    }
  };
})();
""".trimIndent()
}
