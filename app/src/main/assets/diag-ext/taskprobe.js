// TaskProbe 隔离世界版（Gecko content script 直接执行，不经页面内联注入/eval，
// 不受 muse.ai CSP 拦截）。逻辑同源 TaskProbeHelper.getCoreScript()，
// 改逻辑先改 Java 版再重新提取同步本文件（VERSION 后缀 -isolated）。
// 隔离世界差异：wrapNetworkOnce wrap 的是 content script 自己的 fetch/
// EventSource，拦不到页面流（降级）；任务开始/完成靠 DOM 事件
// （发送点击/回车/停止按钮/idle 兜底探测）+ DOM 静默判完成。
// 回传经 content.js 隔离桥垫片 MuseTask.onTaskEvent；
// start/stop 由 native 经 port 下发 taskprobe-control（见 content.js）。
// [taskboard] 五段：probe-start / emit / bridge / store / render。
(function () {
  'use strict';

  var VERSION = '1.6-isolated';
  if (window.__museTaskProbe && window.__museTaskProbe.version === VERSION) {
    return;
  }
  if (window.__museTaskProbe && typeof window.__museTaskProbe.stop === 'function') {
    try { window.__museTaskProbe.stop(); } catch (e) {}
  }

  var POLL_MS = 1500;
  var MIN_ACTIVE_MS = 2500;
  var QUIET_COMPLETE_MS = 4500;
  var QUIET_FALLBACK_MS = 12000;
  var STREAM_STALE_MS = 30000;
  var IDLE_APPROVAL_DEBOUNCE_MS = 600;
  var STOP_MISSING_COMPLETE_MS = 6000;
  var HEARTBEAT_MS = 30000;
  var IDLE_CONFIRM_POLLS = 2;
  var RE_STOP_BTN = /^(stop|stop generating|stop generating response|stop response|停止|停止生成|停止生成回复|取消生成|abort)$/i;
  var RE_REJECT_WORD = /^(拒绝|不允许|取消|deny|reject|decline|disallow)$/i;
  var RE_SEND_BTN = /(send|submit|发送|提交|重试|重新生成|regenerate|retry|arrow-up|paper-plane)/i;
  var RE_REVIEW_WORD = /^(允许|允许一次|仅允许一次|始终允许|总是允许|永远允许|始终允许此站点|总是允许此站点|审核|批准|allow|allow once|always allow|always allow this site|approve|review)$/i;
  var RE_IGNORE_URL = /\.(js|css|png|jpg|jpeg|webp|svg|woff2?|ico|map)(\?|$)|telemetry|analytics|beacon|metrics|heartbeat|favicon/i;

  var running = false;
  var pollTimer = null;
  var domObserver = null;
  var idleApprovalObserver = null;
  var idleCheckTimer = null;
  var idlePollTimer = null;
  var taskActive = false;
  var taskStartedAt = 0;
  var currentTaskUrl = '';
  var currentTitle = '';
  var reviewReportedForTask = false;
  var inFlightStreams = 0;
  var lastStreamActivityAt = 0;
  var lastDomChangedAt = 0;
  var lastObservedUrl = '';
  var stopMissingSince = 0;
  var lastHeartbeatAt = 0;
  var idleCandidateKind = '';
  var idleCandidateCount = 0;

  function norm(s) {
    return (s || '').replace(/\s+/g, ' ').trim();
  }

  function diagLog(msg) {
    try { if (window.__museDiagLog) window.__museDiagLog('taskboard', '[taskboard] ' + msg); } catch (e) {}
  }

  function emit(payload) {
    if (!running || !payload || !payload.type) return;
    var msg = {
      __museTask: true,
      type: payload.type,
      url: payload.url || (window.location ? window.location.href : ''),
      title: payload.title || '',
      summary: payload.summary || '',
      source: payload.source || ''
    };
    var raw = JSON.stringify(msg);
    diagLog('stage=emit type=' + msg.type + ' source=' + (msg.source || '-') + ' title=' + String(msg.title || '').slice(0, 48));
    try {
      if (window.chrome && window.chrome.webview && typeof window.chrome.webview.postMessage === 'function') {
        window.chrome.webview.postMessage(raw);
        return;
      }
    } catch (e) {}
    try {
      if (window.MuseTask && typeof window.MuseTask.onTaskEvent === 'function') {
        window.MuseTask.onTaskEvent(raw);
      }
    } catch (e) {}
  }

  function isMuseApiUrl(url) {
    if (!url || typeof url !== 'string') return false;
    if (RE_IGNORE_URL.test(url)) return false;
    if (url.charAt(0) === '/') return true;
    try {
      var u = new URL(url, window.location.href);
      var h = (u.hostname || '').toLowerCase();
      return h === 'muse.ai' || h.endsWith('.muse.ai') || h === 'meta.ai' || h.endsWith('.meta.ai');
    } catch (e) {
      return false;
    }
  }

  function proxyStreamReader(body) {
    if (!body || body.__museReaderWrapped || typeof body.getReader !== 'function') return;
    try {
      body.__museReaderWrapped = true;
      var origGetReader = body.getReader;
      body.getReader = function () {
        var reader = origGetReader.apply(this, arguments);
        if (!reader || reader.__museStreamProxied || typeof reader.read !== 'function') return reader;
        try {
          reader.__museStreamProxied = true;
          var active = true;
          inFlightStreams += 1;
          lastStreamActivityAt = Date.now();
          var finishReader = function () {
            if (!active) return;
            active = false;
            inFlightStreams = Math.max(0, inFlightStreams - 1);
            lastStreamActivityAt = Date.now();
          };
          var origRead = reader.read;
          reader.read = function () {
            lastStreamActivityAt = Date.now();
            return origRead.apply(this, arguments).then(function (res) {
              lastStreamActivityAt = Date.now();
              if (!res || res.done) finishReader();
              return res;
            }, function (err) {
              finishReader();
              throw err;
            });
          };
          if (typeof reader.cancel === 'function') {
            var origCancel = reader.cancel;
            reader.cancel = function () {
              finishReader();
              return origCancel.apply(this, arguments);
            };
          }
          if (typeof reader.releaseLock === 'function') {
            var origRelease = reader.releaseLock;
            reader.releaseLock = function () {
              finishReader();
              return origRelease.apply(this, arguments);
            };
          }
        } catch (e) {}
        return reader;
      };
    } catch (e) {}
  }

  function wrapNetworkOnce() {
    if (window.__museTaskNetWrapped) return;
    window.__museTaskNetWrapped = true;
    // gecko8 真机：隔离世界 window.fetch 只读，赋值抛
    // '"fetch" is read-only'，旧版 start() 在此整体死（四账号
    // control-FAILED）。网络 wrap 本就拦不到页面流，直接去掉，
    // 只做 DOM 探针 + idle 探测；任何 hook 失败都不许拖死 start。
    diagLog('stage=probe-netwrap skipped=isolated-fetch-readonly dom-only=true');
    return;

    if (typeof window.fetch === 'function') {
      var origFetch = window.fetch;
      window.fetch = function (input, init) {
        var url = typeof input === 'string' ? input : (input && input.url) || '';
        var method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();
        var track = running && method === 'POST' && isMuseApiUrl(url);
        var headerDone = false;
        var finishHeader = function () {
          if (headerDone) return;
          headerDone = true;
          inFlightStreams = Math.max(0, inFlightStreams - 1);
          lastStreamActivityAt = Date.now();
        };
        if (track) {
          inFlightStreams += 1;
          lastStreamActivityAt = Date.now();
        }
        var p = origFetch.apply(this, arguments);
        if (!track) return p;
        return p.then(function (resp) {
          finishHeader();
          if (running && resp && resp.body) {
            proxyStreamReader(resp.body);
          }
          return resp;
        }, function (err) {
          finishHeader();
          throw err;
        });
      };
    }

    if (typeof window.EventSource === 'function') {
      var OrigES = window.EventSource;
      window.EventSource = function (url, cfg) {
        var es = new OrigES(url, cfg);
        if (running && isMuseApiUrl(String(url || ''))) {
          inFlightStreams += 1;
          lastStreamActivityAt = Date.now();
          var done = false;
          var finish = function () {
            if (done) return;
            done = true;
            inFlightStreams = Math.max(0, inFlightStreams - 1);
            lastStreamActivityAt = Date.now();
          };
          es.addEventListener('message', function () { lastStreamActivityAt = Date.now(); });
          es.addEventListener('error', finish);
          if (typeof es.close === 'function') {
            var origClose = es.close;
            es.close = function () {
              finish();
              return origClose.apply(this, arguments);
            };
          }
        }
        return es;
      };
      window.EventSource.prototype = OrigES.prototype;
    }
  }

  function composerValue(el) {
    if (!el) return '';
    if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') return norm(el.value);
    return norm(el.textContent);
  }

  function findComposerNear(el) {
    var node = el;
    for (var d = 0; d < 6 && node && node.nodeType === 1; d++) {
      if (node.querySelector) {
        var box = node.querySelector('textarea, [contenteditable="true"], [role="textbox"]');
        if (box) return composerValue(box);
      }
      node = node.parentElement;
    }
    var fallback = document.querySelector('textarea, [contenteditable="true"][role="textbox"], [contenteditable="true"]');
    return composerValue(fallback);
  }

  function isVisibleControl(el) {
    if (!el || !el.isConnected || !el.getClientRects) return false;
    var r = el.getBoundingClientRect();
    if (!r || r.width <= 0 || r.height <= 0) return false;
    // gecko11: 历史卡/离屏/透明残留控件不算可见，防空闲账号误报 started/review。
    var vw = window.innerWidth || 0, vh = window.innerHeight || 0;
    if (vw > 0 && (r.right <= 0 || r.left >= vw)) return false;
    if (vh > 0 && (r.bottom <= 0 || r.top >= vh)) return false;
    if (el.disabled || el.getAttribute('aria-disabled') === 'true') return false;
    if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
    try {
      var cs = window.getComputedStyle(el);
      if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false;
      if (parseFloat(cs.opacity || '1') <= 0.05) return false;
    } catch (e) {}
    return true;
  }

  function hasVisibleStopButton() {
    var btns = document.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < btns.length; i++) {
      var b = btns[i];
      if (!isVisibleControl(b)) continue;
      var t = norm(b.textContent);
      var lbl = norm(b.getAttribute('aria-label') || b.getAttribute('title') || '');
      var tid = norm(b.getAttribute('data-testid') || '');
      if ((t && RE_STOP_BTN.test(t)) || (lbl && RE_STOP_BTN.test(lbl))) return true;
      if (/(^|[-_])(stop|cancel-generation)([-_]|$)/i.test(tid) && !/stopped/i.test(tid)) return true;
    }
    return false;
  }

  function hasVisibleApprovalPrompt() {
    var arrows = document.querySelectorAll('button[aria-label*="更多允许选项"], button[aria-label*="more allow" i]');
    for (var a = 0; a < arrows.length; a++) {
      if (isVisibleControl(arrows[a])) return true;
    }
    var cards = document.querySelectorAll('[role="group"][aria-label*="批准请求"], [role="group"][aria-label*="审批请求"], [role="group"][aria-label*="approval request" i], section[aria-label="需要审核"], section[aria-label*="Needs review" i]');
    for (var c = 0; c < cards.length; c++) {
      var cardBtns = cards[c].querySelectorAll('button, [role="button"]');
      for (var j = 0; j < cardBtns.length; j++) {
        if (isVisibleControl(cardBtns[j])) return true;
      }
    }
    var scopes = document.querySelectorAll('[role="dialog"], [role="alertdialog"], [class*="modal"], [class*="dialog"], [class*="approval"], [class*="permission"]');
    for (var s = 0; s < scopes.length; s++) {
      var btns = scopes[s].querySelectorAll('button, [role="button"]');
      var hasReview = false, hasReject = false;
      for (var i = 0; i < btns.length; i++) {
        var b = btns[i];
        if (!isVisibleControl(b)) continue;
        var t = norm(b.textContent).replace(/[▾⌄▼∨⌵▽]/g, '').trim();
        if (t && RE_REVIEW_WORD.test(t)) hasReview = true;
        if (t && RE_REJECT_WORD.test(t)) hasReject = true;
      }
      // gecko11: 通用容器须同时有允许+拒绝才算审批卡，孤立「审核」按钮不误报。
      if (hasReview && hasReject) return true;
    }
    return false;
  }

  function extractLastSnippet() {
    var main = document.querySelector('main') || document.body;
    if (!main || !main.querySelectorAll) return '';
    var blocks = main.querySelectorAll('article, [data-message-author-role="assistant"], [class*="assistant"], [class*="message"], p');
    for (var i = blocks.length - 1; i >= 0; i--) {
      var t = norm(blocks[i].textContent);
      if (t && t.length >= 6 && t !== currentTitle) {
        return t.length > 80 ? t.slice(0, 80) : t;
      }
    }
    return '';
  }

  function stopActiveTracking() {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    if (domObserver) { try { domObserver.disconnect(); } catch (e) {} domObserver = null; }
  }

  function startActiveTracking() {
    if (!running) return;
    if (!pollTimer) {
      pollTimer = setInterval(poll, POLL_MS);
    }
    if (!domObserver && typeof MutationObserver === 'function') {
      try {
        var root = document.body || document.querySelector('main') || document.documentElement;
        if (root) {
          domObserver = new MutationObserver(function () {
            lastDomChangedAt = Date.now();
          });
          domObserver.observe(root, { childList: true, characterData: true, subtree: true });
        }
      } catch (e) {}
    }
  }

  function beginTask(promptTitle, source) {
    var now = Date.now();
    var href = window.location ? window.location.href : '';
    taskActive = true;
    taskStartedAt = now;
    currentTaskUrl = href;
    currentTitle = norm(promptTitle).slice(0, 48) || '新对话任务';
    reviewReportedForTask = false;
    lastObservedUrl = href;
    lastDomChangedAt = now;
    lastStreamActivityAt = now;
    stopMissingSince = 0;
    lastHeartbeatAt = now;
    idleCandidateKind = ''; idleCandidateCount = 0;
    startActiveTracking();
    emit({ type: 'started', source: source || 'send', url: href, title: currentTitle, summary: '正在生成回复…' });
  }

  function onKeyDown(e) {
    if (!running || !e) return;
    if (e.key !== 'Enter' || e.shiftKey || e.isComposing) return;
    var target = e.target;
    if (!target || target.nodeType !== 1) return;
    var isComposer = target.tagName === 'TEXTAREA' || target.isContentEditable || target.getAttribute('role') === 'textbox';
    if (!isComposer) return;
    var txt = composerValue(target);
    if (!txt) return;
    beginTask(txt, 'send-enter');
  }

  function onClick(e) {
    if (!running || !e || !e.target) return;
    var btn = e.target.closest ? e.target.closest('button, [role="button"], input[type="submit"]') : null;
    if (!btn || !isVisibleControl(btn)) return;
    var sig = [
      btn.type, btn.getAttribute('aria-label'), btn.getAttribute('title'),
      btn.getAttribute('data-testid'), norm(btn.textContent), String(btn.className || '')
    ].join(' ');
    if (btn.type === 'submit' || RE_SEND_BTN.test(sig)) {
      var txt = findComposerNear(btn);
      if (txt || /(重试|重新生成|regenerate|retry)/i.test(sig)) {
        beginTask(txt || currentTitle || '重新生成任务', 'send-click');
      }
    }
  }

  function onIdleDomMutations(records) {
    if (!running || taskActive || idleCheckTimer || !records) return;
    var hasEl = false;
    for (var i = 0; i < records.length && !hasEl; i++) {
      var added = records[i].addedNodes;
      if (!added) continue;
      for (var j = 0; j < added.length; j++) {
        if (added[j] && added[j].nodeType === 1) {
          hasEl = true;
          break;
        }
      }
    }
    if (!hasEl) return;
    idleCheckTimer = setTimeout(function () {
      idleCheckTimer = null;
      if (!running || taskActive) return;
      if (hasVisibleApprovalPrompt()) {
        var now = Date.now();
        var href = window.location ? window.location.href : '';
        taskActive = true;
        taskStartedAt = now;
        currentTaskUrl = href;
        currentTitle = currentTitle || '等待审批';
        reviewReportedForTask = true;
        lastObservedUrl = href;
        lastDomChangedAt = now;
        lastStreamActivityAt = now;
        startActiveTracking();
        diagLog('stage=probe-idle-detect approval confirmed begin review source=idle-review');
        emit({ type: 'review', source: 'idle-review', url: href, title: currentTitle, summary: '等待审核确认' });
      } else {
        diagLog('stage=probe-filter idle-review dropped reason=not-visible-on-recheck');
      }
    }, IDLE_APPROVAL_DEBOUNCE_MS + 1500);
  }

  function poll() {
    if (!running || !taskActive) return;
    var now = Date.now();
    var href = window.location ? window.location.href : '';

    if (inFlightStreams > 0 && (now - lastStreamActivityAt) >= STREAM_STALE_MS) {
      inFlightStreams = 0;
    }

    if (href && href !== lastObservedUrl) {
      lastObservedUrl = href;
      currentTaskUrl = href;
      emit({ type: 'progress', url: href, title: currentTitle, summary: '正在生成回复…' });
    }

    if (now - lastHeartbeatAt >= HEARTBEAT_MS) {
      lastHeartbeatAt = now;
      emit({ type: 'progress', source: 'heartbeat', url: href || currentTaskUrl, title: currentTitle, summary: '正在生成回复…' });
    }
    var approvalVisible = hasVisibleApprovalPrompt();
    if (approvalVisible) {
      stopMissingSince = 0;
      if (!reviewReportedForTask) {
        reviewReportedForTask = true;
        emit({ type: 'review', source: 'poll-review', url: href || currentTaskUrl, title: currentTitle, summary: '等待审核确认' });
      }
      return;
    }

    var stopVisible = hasVisibleStopButton();
    if (stopVisible || inFlightStreams > 0) {
      stopMissingSince = 0;
      if (reviewReportedForTask) {
        reviewReportedForTask = false;
        emit({ type: 'progress', url: href || currentTaskUrl, title: currentTitle, summary: '正在生成回复…' });
      }
      return;
    }

    if (!stopMissingSince) stopMissingSince = now;
    var elapsed = now - taskStartedAt;
    var domQuiet = now - lastDomChangedAt;
    var netQuiet = now - lastStreamActivityAt;
    var stopMissingMs = now - stopMissingSince;
    // gecko11: 停止按钮持续消失即完成，不再被无关 DOM 变动（时钟/预览）无限拖住。
    var completeReason = stopMissingMs >= STOP_MISSING_COMPLETE_MS ? 'stop-missing'
      : ((domQuiet >= QUIET_COMPLETE_MS && netQuiet >= 2500) || domQuiet >= QUIET_FALLBACK_MS) ? 'dom-quiet' : '';
    if (elapsed >= MIN_ACTIVE_MS && completeReason) {
      diagLog('stage=probe-complete reason=' + completeReason + ' elapsed=' + elapsed
        + ' stopMissingMs=' + stopMissingMs + ' domQuiet=' + domQuiet);
      var doneUrl = href || currentTaskUrl;
      var doneTitle = currentTitle;
      taskActive = false;
      currentTitle = '';
      reviewReportedForTask = false;
      stopActiveTracking();
      stopMissingSince = 0;
      emit({ type: 'completed', source: completeReason, url: doneUrl, title: doneTitle, summary: extractLastSnippet() || '回复已完成' });
    }
  }

  var lastIdleSampleAt = 0;
  function idlePoll() {
    if (!running || taskActive) return;
    // 选择器判读：30s 采一次可见按钮标签样本（截断），idle 一直
    // 探不到时日志能看出停止按钮实际文案/aria-label 是什么。
    if (Date.now() - lastIdleSampleAt >= 30000) {
      lastIdleSampleAt = Date.now();
      var samples = [];
      try {
        var bs = document.querySelectorAll('button, [role="button"]');
        for (var i = 0; i < bs.length && samples.length < 8; i++) {
          if (!isVisibleControl(bs[i])) continue;
          var lab = norm(bs[i].getAttribute('aria-label') || bs[i].textContent || '');
          if (lab) samples.push(lab.slice(0, 20));
        }
      } catch (e) {}
      diagLog('stage=probe-idle samples=[' + samples.join('|') + ']'
        + ' composer=' + !!document.querySelector('textarea,[contenteditable="true"]'));
    }
    // 兜底有数据：任务在探针启动前已开始/发送点击没被捕获时，
    // 停止按钮可见即视为生成中，补一条 started，后续 poll 判完成。
    var kind = hasVisibleStopButton() ? 'stop' : (hasVisibleApprovalPrompt() ? 'review' : '');
    if (!kind) {
      if (idleCandidateKind) diagLog('stage=probe-filter idle-' + idleCandidateKind + ' dropped reason=not-confirmed count=' + idleCandidateCount);
      idleCandidateKind = ''; idleCandidateCount = 0;
      return;
    }
    if (idleCandidateKind === kind) idleCandidateCount++;
    else { idleCandidateKind = kind; idleCandidateCount = 1; }
    diagLog('stage=probe-idle-candidate kind=' + kind + ' count=' + idleCandidateCount + '/' + IDLE_CONFIRM_POLLS);
    if (idleCandidateCount < IDLE_CONFIRM_POLLS) return;
    idleCandidateKind = ''; idleCandidateCount = 0;
    if (kind === 'stop') {
      diagLog('stage=probe-idle-detect stop-button confirmed, begin task source=idle-stop');
      beginTask(currentTitle || '生成中任务', 'idle-stop');
    } else {
      diagLog('stage=probe-idle-detect approval confirmed, begin review source=idle-review');
      var href = window.location ? window.location.href : '';
      taskActive = true; taskStartedAt = Date.now(); currentTaskUrl = href;
      currentTitle = currentTitle || '等待审批'; reviewReportedForTask = true;
      lastObservedUrl = href; lastDomChangedAt = Date.now(); lastStreamActivityAt = Date.now();
      stopMissingSince = 0; lastHeartbeatAt = Date.now();
      startActiveTracking();
      emit({ type: 'review', source: 'idle-review', url: href, title: currentTitle, summary: '等待审核确认' });
    }
  }

  function start() {
    if (running) { diagLog('stage=probe-start already-running'); return; }
    running = true;
    diagLog('stage=probe-start version=' + VERSION + ' world=isolated url=' + location.pathname);
    try { wrapNetworkOnce(); } catch (e) {
      diagLog('stage=probe-netwrap FAILED ' + (e && e.message) + ' continue=dom-only');
    }
    document.addEventListener('keydown', onKeyDown, true);
    document.addEventListener('click', onClick, true);
    lastObservedUrl = window.location ? window.location.href : '';
    lastDomChangedAt = Date.now();
    if (!idlePollTimer) idlePollTimer = setInterval(idlePoll, 3000);
    setTimeout(idlePoll, 800);
    if (!idleApprovalObserver && typeof MutationObserver === 'function') {
      try {
        var root = document.documentElement || document.body;
        if (root) {
          idleApprovalObserver = new MutationObserver(onIdleDomMutations);
          idleApprovalObserver.observe(root, { childList: true, subtree: true });
        }
      } catch (e) {}
    }
  }

  function stop() {
    if (!running) return;
    diagLog('stage=probe-stop');
    running = false;
    taskActive = false;
    currentTitle = '';
    reviewReportedForTask = false;
    inFlightStreams = 0;
    stopMissingSince = 0; idleCandidateKind = ''; idleCandidateCount = 0;
    document.removeEventListener('keydown', onKeyDown, true);
    document.removeEventListener('click', onClick, true);
    stopActiveTracking();
    if (idleApprovalObserver) { try { idleApprovalObserver.disconnect(); } catch (e) {} idleApprovalObserver = null; }
    if (idleCheckTimer) { clearTimeout(idleCheckTimer); idleCheckTimer = null; }
    if (idlePollTimer) { clearInterval(idlePollTimer); idlePollTimer = null; }
  }

  window.__museTaskProbe = {
    version: VERSION,
    start: start,
    stop: stop,
    isRunning: function () { return running; },
    stats: function () { return { running: running, taskActive: taskActive, inFlightStreams: inFlightStreams, version: VERSION }; }
  };
})();

