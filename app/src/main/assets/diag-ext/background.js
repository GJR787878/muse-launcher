// Muse Launcher 内置扩展 background script
// 职责：proxy.onRequest（指向本地 LocalProxyRelay 中继）、webRequest 记录、
//       downloads 事件、cookies 读写命令（native 下发）。
// 脱敏：URL 去 query；cookie 值只回 native（备份用途），不进 diag 日志。
(function () {
  "use strict";
  var port = null;
  var proxyState = { enabled: false, host: "127.0.0.1", port: 0, accountId: -1 };

  function safeUrl(u) {
    try { var x = new URL(String(u)); return x.protocol + "//" + x.host + x.pathname; }
    catch (e) { return "invalid-url"; }
  }
  function send(obj) {
    try { if (port) port.postMessage(obj); } catch (e) {}
  }
  function diag(kind, text) {
    send({ type: "diag", kind: kind, text: String(text).slice(0, 600), url: "", top: false });
  }

  // contextId -> cookie storeId：GeckoView 隔离账号的 store 形如
  // firefox-container-<contextId>；不带 storeId 的 getAll 只查默认
  // store，隔离账号的 hatch_sess 永远查不到（全显示未登录根因）。
  function storeCandidates(msg) {
    var list = [];
    if (msg.storeId) list.push(msg.storeId);
    if (msg.contextId) {
      list.push("firefox-container-" + msg.contextId);
      list.push(msg.contextId);
    }
    return list;
  }
  function resolveStore(msg, cb) {
    var cands = storeCandidates(msg);
    if (!cands.length || !browser.cookies.getAllCookieStores) { cb(null, []); return; }
    browser.cookies.getAllCookieStores().then(function (stores) {
      var ids = (stores || []).map(function (st) { return st.id; });
      var hit = null;
      for (var i = 0; i < cands.length && !hit; i++) {
        if (ids.indexOf(cands[i]) >= 0) hit = cands[i];
      }
      // 枚举不到（账号 session 未激活）时仍按首选候选直查，Gecko 可能
      // 接受未枚举的 container storeId。
      cb(hit || cands[0], ids);
    }, function () { cb(cands[0], []); });
  }
  function handleCookies(msg) {
    resolveStore(msg, function (storeId, storeIds) {
      var storesStr = storeIds.join("|").slice(0, 200);
      diag("cookies", msg.type + " acct=" + msg.accountId + " ctx=" + (msg.contextId || "-") +
        " store=" + (storeId || "default") + " stores=[" + storesStr + "]");
      if (msg.type === "cookies-get") {
        var queries = [{ url: msg.url }];
        try {
          var host = new URL(msg.url).hostname;
          if (host) queries.push({ domain: host });
        } catch (e) {}
        var merged = {}, order = [], pending = queries.length, lastErr = null;
        queries.forEach(function (q) {
          if (storeId) q.storeId = storeId;
          browser.cookies.getAll(q).then(function (cookies) {
            (cookies || []).forEach(function (c) {
              var key = c.name + "|" + (c.domain || "") + "|" + (c.path || "");
              if (!merged[key]) { merged[key] = c; order.push(key); }
            });
            if (--pending === 0) {
              send({ type: "cookies-result", id: msg.id, ok: true,
                cookies: order.map(function (k) { return merged[k]; }),
                storeIdUsed: storeId || "default", stores: storesStr });
            }
          }, function (e) {
            lastErr = e;
            if (--pending === 0) {
              var list = order.map(function (k) { return merged[k]; });
              send({ type: "cookies-result", id: msg.id, ok: list.length > 0,
                cookies: list, storeIdUsed: storeId || "default", stores: storesStr,
                error: list.length ? "" : String(lastErr && lastErr.message || lastErr) });
            }
          });
        });
      } else if (msg.type === "cookies-set") {
        var list = msg.cookies || [];
        var done = 0, failed = 0;
        if (!list.length) { send({ type: "cookies-set-result", id: msg.id, ok: true, count: 0 }); return; }
        list.forEach(function (c) {
          var d = { url: msg.url, name: c.name, value: c.value, path: c.path || "/" };
          if (c.domain) d.domain = c.domain;
          if (c.secure) d.secure = true;
          if (c.httpOnly) d.httpOnly = true;
          if (c.expirationDate) d.expirationDate = c.expirationDate;
          if (storeId) d.storeId = storeId;
          browser.cookies.set(d).then(function () {
            if (++done + failed === list.length) send({ type: "cookies-set-result", id: msg.id, ok: failed === 0, count: done });
          }, function () {
            failed++;
            if (done + failed === list.length) send({ type: "cookies-set-result", id: msg.id, ok: false, count: done });
          });
        });
      } else if (msg.type === "cookies-clear") {
        var cd = { url: msg.url };
        if (storeId) cd.storeId = storeId;
        browser.cookies.getAll(cd).then(function (cookies) {
          cookies.forEach(function (c) {
            var rd = { url: msg.url, name: c.name };
            if (storeId) rd.storeId = storeId;
            browser.cookies.remove(rd);
          });
          send({ type: "cookies-clear-result", id: msg.id, ok: true, count: cookies.length });
        }, function (e) {
          send({ type: "cookies-clear-result", id: msg.id, ok: false, error: String(e && e.message || e) });
        });
      }
    });
  }

  try {
    port = browser.runtime.connectNative("muse_diag");
    port.onMessage.addListener(function (msg) {
      if (!msg) return;
      if (msg.type === "proxy-set") {
        proxyState = {
          enabled: !!msg.enabled,
          host: msg.host || "127.0.0.1",
          port: msg.port | 0,
          accountId: msg.accountId
        };
        diag("proxy", "set enabled=" + proxyState.enabled + " relay=" +
          proxyState.host + ":" + proxyState.port + " acct=" + proxyState.accountId);
        send({ type: "proxy-ack", enabled: proxyState.enabled, port: proxyState.port });
      } else if (msg.type === "cookies-get" || msg.type === "cookies-set" ||
                 msg.type === "cookies-clear") {
        handleCookies(msg);
      } else if (msg.type === "ping") {
        send({ type: "pong-bg", proxy: proxyState });
      }
    });
    port.onDisconnect.addListener(function () { port = null; });
  } catch (e) { /* native 未就绪 */ }

  // 代理：所有请求指向本地中继（中继按当前账号切上游，含直连/HTTP/SOCKS）。
  // 本地地址直连，避免中继回环。
  try {
    if (browser.proxy && browser.proxy.onRequest) {
      browser.proxy.onRequest.addListener(function (details) {
        if (!proxyState.enabled || !proxyState.port) return { type: "direct" };
        try {
          var host = new URL(details.url).hostname;
          if (host === "localhost" || host === "127.0.0.1" || host === "::1") return { type: "direct" };
        } catch (e) {}
        return { type: "http", host: proxyState.host, port: proxyState.port };
      }, { urls: ["<all_urls>"] });
      diag("proxy", "onRequest listener installed");
    } else {
      diag("proxy", "browser.proxy.onRequest MISSING");
    }
  } catch (e) { diag("proxy", "onRequest install FAILED " + e.message); }

  // webRequest 记录（替代 shouldInterceptRequest）：只记 method+host+path。
  var reqCounts = {};
  var reqTotal = 0;
  try {
    browser.webRequest.onBeforeRequest.addListener(function (details) {
      reqTotal++;
      var safe = safeUrl(details.url);
      var key = details.method + " " + safe;
      reqCounts[key] = (reqCounts[key] || 0) + 1;
      var interesting = /metaaivm|usercontent|cvm/.test(safe);
      if (interesting || reqCounts[key] === 1 || reqCounts[key] % 50 === 0) {
        diag("request", key + " type=" + details.type + " seen=" + reqCounts[key] + (interesting ? " *" : ""));
      }
      if (reqTotal % 5000 === 0) reqCounts = {};
    }, { urls: ["<all_urls>"] });
  } catch (e) { diag("request", "webRequest install FAILED " + e.message); }

  // downloads 事件：回 native 走 MediaDownloadHelper 产物检测/落盘。
  // 注：扩展 downloads 默认落系统下载目录；native 收到事件后按 URL 原生重下
  // 到应用下载目录并校验，扩展侧取消默认下载避免双份（见 GeckoEngine）。
  try {
    if (browser.downloads && browser.downloads.onCreated) {
      browser.downloads.onCreated.addListener(function (item) {
        send({
          type: "download-created", downloadId: item.id, url: item.url,
          filename: item.filename || "", mime: item.mime || "",
          fileSize: item.fileSize || -1, referrer: item.referrer || ""
        });
        diag("download", "created " + safeUrl(item.url) + " mime=" + (item.mime || ""));
        // native 已接管落盘+校验，取消扩展默认下载避免系统目录多一份
        try { browser.downloads.cancel(item.id); } catch (e) {}
      });
      browser.downloads.onChanged.addListener(function (delta) {
        if (delta.state && delta.state.current) {
          diag("download", "state id=" + delta.id + " " + delta.state.current);
        }
        if (delta.error && delta.error.current) {
          diag("download", "error id=" + delta.id + " " + delta.error.current);
        }
      });
    }
  } catch (e) { diag("download", "downloads listener FAILED " + e.message); }

  diag("background", "loaded");
})();
