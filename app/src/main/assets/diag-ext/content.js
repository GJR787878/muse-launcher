// Muse Launcher 内置扩展 content script（document_start, all_frames）
// 职责：1) 页面世界 hook 注入（WS/fetch/XHR/RTC/Worker/WebCodecs/canvas）
//       2) native <-> page JS eval 桥（JsBridge）
//       3) AutoApprove 脚本执行通道（native 下发脚本，页面世界执行）
// 脱敏：URL 去 query，文本截断，敏感键打码（native 侧再兜底）。
(function () {
  "use strict";
  var NONCE = "muse-bridge-" + Math.random().toString(36).slice(2);
  var port = null;
  try {
    port = browser.runtime.connectNative("muse_diag");
  } catch (e) { /* native 未就绪时 diag 事件走 sendNativeMessage 兜底 */ }

  function send(obj) {
    try {
      if (port) { port.postMessage(obj); return; }
    } catch (e) {}
    try { browser.runtime.sendNativeMessage("muse_diag", obj); } catch (e) {}
  }
  function safeUrl(u) {
    try { var x = new URL(String(u), location.href); return x.protocol + "//" + x.host + x.pathname; }
    catch (e) { return "invalid-url"; }
  }
  function diag(kind, text) {
    send({ type: "diag", kind: kind, text: String(text).slice(0, 600), url: safeUrl(location.href), top: window === window.top });
  }

  // ---- 页面世界脚本：hook + eval 执行器 ----
  // 以函数 toString 注入，避免字符串转义；CSP 拦截时降级为 wrappedJSObject 基础 hook。
  function pageMain(nonce) {
    if (window.__museBridgeInstalled) return;
    window.__museBridgeInstalled = true;
    function safe(u) {
      try { var x = new URL(String(u), location.href); return x.protocol + "//" + x.host + x.pathname; }
      catch (e) { return "invalid-url"; }
    }
    function emit(kind, msg) {
      try { window.postMessage({ __muse: nonce, type: "diag", kind: kind, text: String(msg).slice(0, 600) }, "*"); } catch (e) {}
    }
    // 页面脚本（AutoApprove/TaskProbe 等）统一 diag 出口 -> DiagLog
    window.__museDiagLog = function (kind, msg) { emit(kind, msg); };
    var budget = { ok: 300 };
    function netOk() { if (budget.ok > 0) { budget.ok--; return true; } return false; }

    // WebSocket + 每秒流量汇总（接管画面命脉）
    try {
      var OrigWS = window.WebSocket;
      window.WebSocket = function (url, protocols) {
        var ws = protocols ? new OrigWS(url, protocols) : new OrigWS(url);
        var st = { rx: 0, rxBytes: 0, tx: 0, txBytes: 0, max: 0, bin: 0, txt: 0 };
        emit("ws", "connect " + safe(url));
        ws.addEventListener("open", function () { emit("ws", "open " + safe(url)); });
        ws.addEventListener("error", function () { emit("ws", "error " + safe(url)); });
        ws.addEventListener("close", function (ev) { emit("ws", "close code=" + ev.code + " " + safe(url)); });
        ws.addEventListener("message", function (ev) {
          var n = 0;
          if (typeof ev.data === "string") { n = ev.data.length; st.txt++; }
          else if (ev.data && ev.data.byteLength) { n = ev.data.byteLength; st.bin++; }
          else if (ev.data && ev.data.size) { n = ev.data.size; st.bin++; }
          st.rx++; st.rxBytes += n; if (n > st.max) st.max = n;
        });
        var origSend = ws.send.bind(ws);
        ws.send = function (data) {
          var n = typeof data === "string" ? data.length : (data && (data.byteLength || data.size)) || 0;
          st.tx++; st.txBytes += n;
          return origSend(data);
        };
        var timer = setInterval(function () {
          if (ws.readyState === 3) { clearInterval(timer); return; }
          if (st.rx || st.tx) {
            emit("ws-stat", safe(url) + " rx=" + st.rx + "/" + st.rxBytes + "B tx=" + st.tx + "/" + st.txBytes + "B max=" + st.max + " bin=" + st.bin + " txt=" + st.txt);
            st = { rx: 0, rxBytes: 0, tx: 0, txBytes: 0, max: 0, bin: 0, txt: 0 };
          }
        }, 1000);
        return ws;
      };
      window.WebSocket.prototype = OrigWS.prototype;
      ["CONNECTING", "OPEN", "CLOSING", "CLOSED"].forEach(function (k) { window.WebSocket[k] = OrigWS[k]; });
    } catch (e) { emit("hook", "ws-wrap-failed " + e.message); }

    // fetch / XHR
    try {
      var origFetch = window.fetch;
      window.fetch = function (input, init) {
        var url = typeof input === "string" ? input : (input && input.url) || "";
        var method = (init && init.method) || (input && input.method) || "GET";
        return origFetch.apply(this, arguments).then(function (resp) {
          if (resp.status >= 400 || netOk()) emit("fetch", method + " " + resp.status + " " + safe(url));
          return resp;
        }, function (err) { emit("fetch", method + " FAILED " + safe(url) + " " + err.message); throw err; });
      };
    } catch (e) { emit("hook", "fetch-wrap-failed " + e.message); }
    try {
      var origOpen = XMLHttpRequest.prototype.open;
      var origSendX = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function (method, url) {
        this.__museMethod = method; this.__museUrl = url;
        return origOpen.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function () {
        var xhr = this;
        xhr.addEventListener("loadend", function () {
          if (xhr.status >= 400 || xhr.status === 0 || netOk()) {
            emit("xhr", (xhr.__museMethod || "?") + " " + xhr.status + " " + safe(xhr.__museUrl || ""));
          }
        });
        return origSendX.apply(this, arguments);
      };
    } catch (e) { emit("hook", "xhr-wrap-failed " + e.message); }

    // RTCPeerConnection
    try {
      if (window.RTCPeerConnection) {
        var OrigRTC = window.RTCPeerConnection;
        window.RTCPeerConnection = function (cfg) {
          var pc = new OrigRTC(cfg);
          emit("rtc", "created iceServers=" + ((cfg && cfg.iceServers) ? cfg.iceServers.length : 0));
          ["iceconnectionstatechange", "connectionstatechange", "signalingstatechange"].forEach(function (ev) {
            pc.addEventListener(ev, function () {
              emit("rtc", ev + " ice=" + pc.iceConnectionState + " conn=" + pc.connectionState + " sig=" + pc.signalingState);
            });
          });
          pc.addEventListener("icecandidate", function (ev) {
            if (ev.candidate && ev.candidate.candidate) {
              var m = /typ (\w+)/.exec(ev.candidate.candidate);
              var p = / (udp|tcp) /i.exec(ev.candidate.candidate);
              emit("rtc", "candidate typ=" + (m ? m[1] : "?") + " proto=" + (p ? p[1] : "?"));
            }
          });
          pc.addEventListener("track", function (ev) {
            emit("rtc", "track kind=" + (ev.track && ev.track.kind));
          });
          return pc;
        };
        window.RTCPeerConnection.prototype = OrigRTC.prototype;
      }
    } catch (e) { emit("hook", "rtc-wrap-failed " + e.message); }

    // Worker / SharedWorker
    try {
      if (window.Worker) {
        var OrigWorker = window.Worker;
        window.Worker = function (url, opts) {
          var w = new OrigWorker(url, opts);
          emit("worker", "created " + safe(url) + " type=" + ((opts && opts.type) || "classic"));
          w.addEventListener("error", function (ev) { emit("worker", "error " + (ev.message || "") + " " + safe(ev.filename || url) + ":" + (ev.lineno || 0)); });
          w.addEventListener("messageerror", function () { emit("worker", "messageerror " + safe(url)); });
          return w;
        };
        window.Worker.prototype = OrigWorker.prototype;
      }
      if (window.SharedWorker) {
        var OrigSW = window.SharedWorker;
        window.SharedWorker = function (url, opts) {
          var w = new OrigSW(url, opts);
          emit("worker", "shared-created " + safe(url));
          w.addEventListener("error", function (ev) { emit("worker", "shared-error " + (ev.message || "")); });
          return w;
        };
        window.SharedWorker.prototype = OrigSW.prototype;
      }
    } catch (e) { emit("hook", "worker-wrap-failed " + e.message); }

    // WebCodecs VideoDecoder/AudioDecoder/Encoder
    ["VideoDecoder", "AudioDecoder", "VideoEncoder", "AudioEncoder"].forEach(function (name) {
      try {
        var Orig = window[name];
        if (!Orig) { emit("webcodecs", name + " MISSING"); return; }
        window[name] = function (init) {
          var counts = { decode: 0, output: 0 };
          var wrapped = {
            output: function (frame) {
              counts.output++;
              if (counts.output === 1 || counts.output % 300 === 0) {
                emit("webcodecs", name + " output#" + counts.output +
                  (frame && frame.codedWidth ? " " + frame.codedWidth + "x" + frame.codedHeight : ""));
              }
              if (init && init.output) init.output(frame);
            },
            error: function (err) {
              emit("webcodecs", name + " ERROR " + (err && err.message));
              if (init && init.error) init.error(err);
            }
          };
          var inst = new Orig(wrapped);
          emit("webcodecs", name + " created");
          var origConfigure = inst.configure.bind(inst);
          inst.configure = function (cfg) {
            emit("webcodecs", name + " configure codec=" + (cfg && cfg.codec) +
              (cfg && cfg.codedWidth ? " " + cfg.codedWidth + "x" + cfg.codedHeight : "") +
              " hw=" + (cfg && cfg.hardwareAcceleration));
            return origConfigure(cfg);
          };
          var verb = name.indexOf("Encoder") >= 0 ? "encode" : "decode";
          if (inst[verb]) {
            var origVerb = inst[verb].bind(inst);
            inst[verb] = function (chunk) {
              counts.decode++;
              if (counts.decode === 1 || counts.decode % 300 === 0) {
                emit("webcodecs", name + " " + verb + "#" + counts.decode + " queue=" + inst.decodeQueueSize + " state=" + inst.state);
              }
              return origVerb(chunk);
            };
          }
          return inst;
        };
        window[name].prototype = Orig.prototype;
        if (Orig.isConfigSupported) window[name].isConfigSupported = Orig.isConfigSupported.bind(Orig);
      } catch (e) { emit("hook", name + "-wrap-failed " + e.message); }
    });

    // OffscreenCanvas / createImageBitmap / canvas+video 出现
    try {
      if (window.OffscreenCanvas) {
        var OrigOC = window.OffscreenCanvas;
        window.OffscreenCanvas = function (w, h) {
          emit("canvas", "offscreen-created " + w + "x" + h);
          return new OrigOC(w, h);
        };
        window.OffscreenCanvas.prototype = OrigOC.prototype;
      }
      if (HTMLCanvasElement.prototype.transferControlToOffscreen) {
        var origTransfer = HTMLCanvasElement.prototype.transferControlToOffscreen;
        HTMLCanvasElement.prototype.transferControlToOffscreen = function () {
          try { var r = origTransfer.call(this); emit("canvas", "transferControlToOffscreen ok"); return r; }
          catch (e) { emit("canvas", "transferControlToOffscreen FAILED " + e.message); throw e; }
        };
      }
      if (window.createImageBitmap) {
        var origCIB = window.createImageBitmap;
        var cibCount = 0;
        window.createImageBitmap = function () {
          cibCount++;
          var n = cibCount;
          return origCIB.apply(this, arguments).then(function (bmp) {
            if (n === 1 || n % 100 === 0) emit("canvas", "createImageBitmap#" + n + " ok " + bmp.width + "x" + bmp.height);
            return bmp;
          }, function (err) { emit("canvas", "createImageBitmap#" + n + " FAILED " + err.message); throw err; });
        };
      }
      var seenMedia = new WeakSet();
      function scanMedia(root) {
        try {
          var els = (root.querySelectorAll ? root.querySelectorAll("canvas,video") : []);
          els.forEach(function (el) {
            if (seenMedia.has(el)) return;
            seenMedia.add(el);
            emit("media-el", el.tagName.toLowerCase() + " added " +
              (el.width || el.videoWidth || 0) + "x" + (el.height || el.videoHeight || 0) +
              " class=" + String(el.className || "").slice(0, 60));
          });
        } catch (e) {}
      }
      new MutationObserver(function (muts) {
        muts.forEach(function (m) {
          m.addedNodes.forEach(function (n) { if (n.nodeType === 1) scanMedia(n.parentNode || document); });
        });
      }).observe(document.documentElement || document, { childList: true, subtree: true });
    } catch (e) { emit("hook", "canvas-wrap-failed " + e.message); }

    // window error / unhandledrejection / click（只记目标祖先标签，不记文本）
    window.addEventListener("error", function (ev) {
      emit("window-error", (ev.message || "") + " " + safe(ev.filename || "") + ":" + (ev.lineno || 0));
    });
    window.addEventListener("unhandledrejection", function (ev) {
      var r = ev.reason;
      emit("unhandledrejection", (r && (r.stack || r.message)) ? String(r.stack || r.message).slice(0, 400) : String(r));
    });
    document.addEventListener("click", function (ev) {
      try {
        var chain = [];
        var el = ev.target;
        for (var i = 0; i < 5 && el && el.tagName; i++) {
          chain.push(el.tagName.toLowerCase() + (el.id ? "#" + el.id : "") +
            (el.className && typeof el.className === "string" ? "." + el.className.split(/\s+/).slice(0, 2).join(".") : ""));
          el = el.parentElement;
        }
        emit("click", chain.join(" < "));
      } catch (e) {}
    }, true);

    // iframe 出现
    try {
      new MutationObserver(function (muts) {
        muts.forEach(function (m) {
          m.addedNodes.forEach(function (n) {
            if (n.tagName === "IFRAME") emit("iframe", "added " + safe(n.src || ""));
            else if (n.querySelectorAll) n.querySelectorAll("iframe").forEach(function (f) { emit("iframe", "added " + safe(f.src || "")); });
          });
        });
      }).observe(document.documentElement || document, { childList: true, subtree: true });
    } catch (e) {}

    // 原 JavascriptInterface 桥 shim：页面脚本原样调用，事件经 postMessage 回 native
    function bridge(name, methods) {
      var obj = {};
      methods.forEach(function (m) {
        obj[m] = function () {
          var args = Array.prototype.slice.call(arguments);
          if (m !== "onChunk" && m !== "onMediaChunk") emit("bridge", name + "." + m);
          window.postMessage({ __muse: nonce, type: "bridge", name: name, method: m, args: args }, "*");
        };
      });
      return obj;
    }
    window.MuseTask = bridge("MuseTask", ["onTaskEvent"]);
    window.MuseNotify = bridge("MuseNotify", ["onNotifyEvent"]);
    window.MuseFuelNative = bridge("MuseFuelNative", ["onFuelEvent"]);
    window.MusePool = bridge("MusePool", ["onPoolEvent", "onMediaBegin", "onMediaChunk",
      "onMediaEnd", "onHandoffStreamConsumed", "onHandoffRevealReady", "onProfileSync",
      "onStandaloneQuota"]);
    var cancelledDownloads = {};
    window.__museCancelDownload = function (token) { cancelledDownloads[token] = true; };
    window.MuseDownload = bridge("MuseDownload", ["onBegin", "onChunk", "onEnd", "onFetchFailed"]);
    window.MuseDownload.isCancelled = function (token) { return !!cancelledDownloads[token]; };

    // eval 执行器（JsBridge / AutoApprove / 探针统一入口）
    window.addEventListener("message", function (ev) {
      var d = ev.data;
      if (!d || d.__muse !== nonce || d.type !== "eval") return;
      var result = null, error = null;
      try {
        result = (0, eval)(d.script);
        if (result && typeof result.then === "function") {
          result.then(function (v) { reply(v, null); }, function (e) { reply(null, String(e && e.message || e)); });
          return;
        }
      } catch (e) { error = String(e && e.message || e); }
      reply(result, error);
      function reply(v, err) {
        var out, kind = typeof v;
        try { out = v === undefined ? null : (kind === "string" || kind === "number" || kind === "boolean" ? v : JSON.stringify(v)); }
        catch (e) { out = String(v); kind = "string"; }
        window.postMessage({ __muse: nonce, type: "eval-result", id: d.id, result: out, kind: kind, error: err }, "*");
      }
    });

    emit("hook", "installed url=" + safe(location.href) + " top=" + (window === window.top));
  }

  try {
    var script = document.createElement("script");
    script.textContent = "(" + pageMain.toString() + ")(" + JSON.stringify(NONCE) + ");";
    (document.documentElement || document.head || document).appendChild(script);
    script.remove();
  } catch (e) {
    diag("hook", "page-inject-failed " + e.message);
  }

  // 页面 -> native（diag / eval-result）
  window.addEventListener("message", function (ev) {
    if (ev.source !== window) return;
    var d = ev.data;
    if (!d || d.__muse !== NONCE) return;
    if (d.type === "diag") diag(d.kind || "js", d.text || "");
    else if (d.type === "bridge") {
      send({ type: "bridge", name: d.name, method: d.method, args: d.args, url: safeUrl(location.href) });
    }
    else if (d.type === "eval-result") {
      send({ type: "eval-result", id: d.id, result: d.result, kind: d.kind, error: d.error, url: safeUrl(location.href) });
    }
  });

  // native -> 页面（eval / autoapprove 脚本 / probe）
  if (port) {
    port.onMessage.addListener(function (msg) {
      if (!msg) return;
      if (msg.type === "eval" || msg.type === "autoapprove" || msg.type === "probe") {
        window.postMessage({ __muse: NONCE, type: "eval", id: msg.id, script: msg.script }, "*");
      } else if (msg.type === "download-cancel") {
        window.postMessage({ __muse: NONCE, type: "eval", id: -1,
          script: "window.__museCancelDownload&&window.__museCancelDownload(" +
            JSON.stringify(String(msg.token || "")) + ")" }, "*");
      } else if (msg.type === "ping") {
        send({ type: "pong", url: safeUrl(location.href), top: window === window.top });
      }
    });
    port.onDisconnect.addListener(function () { port = null; });
  }

  // 能力探针（导出日志时 native 下发 probe 脚本；此处先报基础能力）
  try {
    var caps = {
      VideoDecoder: !!window.VideoDecoder, AudioDecoder: !!window.AudioDecoder,
      OffscreenCanvas: !!window.OffscreenCanvas, Worker: !!window.Worker,
      SharedWorker: !!window.SharedWorker, SharedArrayBuffer: !!window.SharedArrayBuffer,
      Atomics: !!window.Atomics, crossOriginIsolated: !!window.crossOriginIsolated,
      RTCPeerConnection: !!window.RTCPeerConnection
    };
    diag("caps", JSON.stringify(caps));
    if (window.VideoDecoder && VideoDecoder.isConfigSupported) {
      ["avc1.640028", "avc1.42E01E", "vp8", "vp9", "av01.0.04M.08"].forEach(function (codec) {
        VideoDecoder.isConfigSupported({ codec: codec, codedWidth: 1280, codedHeight: 720 })
          .then(function (r) { diag("caps", "VideoDecoder " + codec + " supported=" + r.supported); })
          .catch(function (e) { diag("caps", "VideoDecoder " + codec + " error=" + e.message); });
      });
    }
  } catch (e) { diag("caps", "probe-failed " + e.message); }

  // hello：native 据此只把顶层 frame 的 port 注册为 eval 通道，
  // 避免 iframe（cvm 等）后连接覆盖顶层 port 导致探针/自动同意脚本落进 iframe。
  send({ type: "content-hello", top: window === window.top, url: safeUrl(location.href) });
  diag("content", "loaded url=" + safeUrl(location.href) + " top=" + (window === window.top));
})();
