package com.seekstars.muselauncher;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebRequestError;
import org.mozilla.geckoview.WebResponse;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * GeckoView 引擎层（全功能适配）。
 *
 * 结构：单 GeckoRuntime + 每账号一个 GeckoSession（contextId=acct-<id> 分区
 * cookie/storage，LRU 池化沿用 {@link LruAccountRegistry} 语义）+ 每账号弹窗栈
 * 插件沙箱保留 WebView 混合方案（见下）。
 *
 * JS 通道（JsBridge）：内置扩展 diag-ext content script（document_start,
 * all_frames）注入页面世界 hook 与桥 shim（MuseTask/MuseNotify/MuseDownload/
 * MusePool/MuseFuelNative），native 经 per-session Port 下发 eval 脚本
 * （AutoApprove/探针/燃料/池/互联等原 evaluateJavascript 脚本原样执行），
 * 页面事件经 Port 回 native 分发到原有桥类。background script 负责
 * proxy.onRequest（指向 LocalProxyRelay 中继）、webRequest 记录、
 * downloads 事件、cookies API 命令。
 *
 * 降级标注：
 * - 代理为 runtime 全局（扩展 proxy.onRequest 无 per-context 路由），沿用
 *   现 ProxyController 语义：切账号切中继上游+断连接，后台账号请求可能
 *   短暂走当前上游（与 WebView 版同病）。
 * - 插件虚拟 origin 文件供给无 shouldInterceptRequest 等价物：插件沙箱
 *   保留 WebView 混合方案（MainActivity 原路径不变，插件燃料仍借账号
 *   session 的 eval 桥）。后续 loopback 方案需改 origin，未启用。
 * - cookie storeId 与 contextId 映射需真机验证；cookies 命令默认不带
 *   storeId（默认 store），多账号 cookie 备份可能串号，见 cookiesGet 注释。
 */
public final class GeckoEngine {

    public static final int REQ_GECKO_FILE = 10021;
    private static final int REQ_GECKO_ANDROID_PERM = 10022;
    private static final String EXT_ID = "diag@muse-launcher.local";
    private static final String EXT_URI = "resource://android/assets/diag-ext/";
    private static final String NATIVE_APP = "muse_diag";
    private static final long EVAL_TIMEOUT_MS = 15000L;

    public interface Host {
        void onGeckoProgress(long accountId, int progress);

        void onGeckoTitle(long accountId, @Nullable String title);

        void onGeckoUrl(long accountId, @Nullable String url);

        void onGeckoFullScreen(boolean fullScreen);

        void onGeckoPageStop(long accountId, boolean success);

        /** 页面桥事件（MuseTask/MuseNotify/MuseDownload/MusePool/MuseFuelNative）。 */
        void onBridgeEvent(long accountId, String name, String method, JSONArray args);

        /** 扩展 downloads.onCreated / onExternalResponse 触发的下载。 */
        void onDownload(long accountId, String url, @Nullable String filename,
                        @Nullable String mime, @Nullable String referrer);

        /** session 内容进程崩溃/被杀，宿主决定是否重建。 */
        void onSessionCrash(long accountId);
    }

    private static GeckoRuntime runtime;
    private static WebExtension extension;

    private final Activity activity;
    private final Host host;
    private final GeckoView view;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newCachedThreadPool();

    private final LruAccountRegistry<GeckoSession> sessions;
    private final Map<GeckoSession, Long> sessionAccount = new ConcurrentHashMap<>();
    private final Map<Long, List<GeckoSession>> popups = new HashMap<>();
    private final Map<Long, String> urls = new ConcurrentHashMap<>();
    private final Map<Long, String> titles = new ConcurrentHashMap<>();
    private final Map<GeckoSession, WebExtension.Port> contentPorts = new ConcurrentHashMap<>();
    private WebExtension.Port backgroundPort;
    private long currentAccountId = -1L;
    private boolean canGoBack;
    private boolean canGoForward;

    private final AtomicLong evalSeq = new AtomicLong(1L);
    private final Map<Long, ValueCallback<String>> pendingEvals = new ConcurrentHashMap<>();
    private final Map<Long, Consumer<JSONObject>> pendingCommands = new ConcurrentHashMap<>();

    private GeckoResult<GeckoSession.PromptDelegate.PromptResponse> pendingFileResult;
    private GeckoSession.PromptDelegate.FilePrompt pendingFilePrompt;
    private GeckoSession.PermissionDelegate.Callback pendingAndroidPermCallback;

    // 最近一次代理设置（background port 重连后重发）
    private JSONObject lastProxyMessage;

    public GeckoEngine(@NonNull Activity activity, @NonNull FrameLayout container,
                       @NonNull Host host, int maxAliveSessions) {
        this.activity = activity;
        this.host = host;
        this.sessions = new LruAccountRegistry<>(Math.max(1, maxAliveSessions));
        this.view = new GeckoView(activity);
        view.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        container.addView(view);
    }

    public static String contextIdForAccount(long accountId) {
        return accountId > 0 ? "acct-" + accountId : "acct-default";
    }

    private static synchronized GeckoRuntime runtime(@NonNull Activity activity) {
        if (runtime == null) {
            GeckoRuntimeSettings settings = new GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    .build();
            runtime = GeckoRuntime.create(activity.getApplicationContext(), settings);
            DiagLog.log("[gecko]", "runtime created");
        }
        return runtime;
    }

    /** 确保 runtime + 扩展就绪（幂等）。 */
    public void ensureStarted() {
        GeckoRuntime rt = runtime(activity);
        if (extension == null) installExtension(rt);
    }

    private void installExtension(@NonNull GeckoRuntime rt) {
        try {
            rt.getWebExtensionController().ensureBuiltIn(EXT_URI, EXT_ID).accept(
                    ext -> {
                        if (ext == null) {
                            DiagLog.log("[gecko]", "diag-ext ensureBuiltIn null");
                            return;
                        }
                        extension = ext;
                        ext.setMessageDelegate(messageDelegate, NATIVE_APP);
                        for (GeckoSession s : sessionAccount.keySet()) {
                            s.getWebExtensionController()
                                    .setMessageDelegate(ext, messageDelegate, NATIVE_APP);
                        }
                        DiagLog.log("[gecko]", "diag-ext installed id=" + ext.id);
                        if (lastProxyMessage != null) sendBackground(lastProxyMessage);
                    },
                    error -> DiagLog.log("[gecko]", "diag-ext install FAILED "
                            + (error != null ? error.getClass().getSimpleName() + ":"
                            + DiagLog.sanitize(String.valueOf(error.getMessage())) : "null")));
        } catch (Exception e) {
            DiagLog.log("[gecko]", "diag-ext install exception " + e.getClass().getSimpleName());
        }
    }

    private GeckoSession newSession(@NonNull String contextId, long accountId) {
        GeckoSessionSettings settings = new GeckoSessionSettings.Builder()
                .contextId(contextId)
                .usePrivateMode(false)
                .allowJavascript(true)
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
                .build();
        GeckoSession s = new GeckoSession(settings);
        s.setNavigationDelegate(navigationDelegate);
        s.setContentDelegate(contentDelegate);
        s.setProgressDelegate(progressDelegate);
        s.setPromptDelegate(promptDelegate);
        s.setPermissionDelegate(permissionDelegate);
        sessionAccount.put(s, accountId);
        if (extension != null) {
            s.getWebExtensionController().setMessageDelegate(extension, messageDelegate, NATIVE_APP);
        }
        return s;
    }

    /**
     * 激活账号 session：不存在则创建并加载 startUrl，存在则切显示（不重载）。
     * 返回是否新建。protectedIds 为 LRU 驱逐保护集。
     */
    public boolean activateAccount(long accountId, @NonNull String startUrl,
                                   @Nullable Set<Long> protectedIds) {
        ensureStarted();
        GeckoSession existing = sessions.get(accountId);
        currentAccountId = accountId;
        if (existing != null) {
            existing.setActive(true);
            showSession(existing);
            DiagLog.log("[gecko]", "activate existing acct=" + accountId
                    + " url=" + DiagLog.safeUrl(urls.get(accountId)));
            return false;
        }
        GeckoSession s = newSession(contextIdForAccount(accountId), accountId);
        s.open(runtime(activity));
        sessions.put(accountId, s);
        showSession(s);
        for (long evictedId : sessions.touchAndEvict(accountId, s, protectedIds)) {
            GeckoSession old = sessions.remove(evictedId);
            if (old != null) {
                DiagLog.log("[gecko]", "lru evict acct=" + evictedId);
                closeSessionTree(evictedId, old);
            }
        }
        DiagLog.log("[gecko]", "activate new acct=" + accountId
                + " load=" + DiagLog.safeUrl(startUrl));
        s.loadUri(startUrl);
        return true;
    }

    private void showSession(@NonNull GeckoSession s) {
        view.setSession(s);
        canGoBack = false;
        canGoForward = false;
        view.bringToFront();
        view.requestFocus();
    }

    public boolean hasSession(long accountId) {
        return sessions.get(accountId) != null;
    }

    @Nullable
    public GeckoSession sessionFor(long accountId) {
        return sessions.get(accountId);
    }

    public long currentAccountId() {
        return currentAccountId;
    }

    @Nullable
    public String urlFor(long accountId) {
        return urls.get(accountId);
    }

    @Nullable
    public String titleFor(long accountId) {
        return titles.get(accountId);
    }

    /** 关闭账号 session（保留 contextId 数据，登录态可恢复）。 */
    public void closeAccount(long accountId) {
        GeckoSession s = sessions.remove(accountId);
        if (s != null) closeSessionTree(accountId, s);
        if (currentAccountId == accountId) currentAccountId = -1L;
    }

    /** 删除账号：关 session + 清 contextId 全部数据（cookie/storage）。 */
    public void deleteAccountData(long accountId) {
        closeAccount(accountId);
        try {
            runtime(activity).getStorageController().clearDataForSessionContext(contextIdForAccount(accountId));
            DiagLog.log("[gecko]", "clearDataForSessionContext acct=" + accountId);
        } catch (Exception e) {
            DiagLog.log("[gecko]", "clearData FAILED acct=" + accountId + " " + e.getClass().getSimpleName());
        }
        urls.remove(accountId);
        titles.remove(accountId);
    }

    private void closeSessionTree(long accountId, @NonNull GeckoSession main) {
        List<GeckoSession> stack = popups.remove(accountId);
        if (stack != null) {
            for (GeckoSession popup : stack) closeQuietly(popup);
        }
        contentPorts.remove(main);
        sessionAccount.remove(main);
        closeQuietly(main);
    }

    private void closeQuietly(@NonNull GeckoSession s) {
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    private GeckoSession activeSession() {
        List<GeckoSession> stack = popups.get(currentAccountId);
        if (stack != null && !stack.isEmpty()) return stack.get(stack.size() - 1);
        return sessions.get(currentAccountId);
    }

    private long accountOf(@Nullable GeckoSession s) {
        if (s == null) return -1L;
        Long id = sessionAccount.get(s);
        return id != null ? id : -1L;
    }

    // ---------- JsBridge ----------

    /**
     * 在账号页面世界执行脚本（原 evaluateJavascript 等价物）。
     * callback 收到 JSON 编码结果字符串（与 WebView ValueCallback 语义一致，
     * 字符串结果带引号），失败/超时收到 "null"。
     */
    public void eval(long accountId, @NonNull String script,
                     @Nullable ValueCallback<String> callback) {
        GeckoSession s = sessions.get(accountId);
        WebExtension.Port port = s != null ? contentPorts.get(s) : null;
        if (port == null) {
            // 页面尚未加载/content script 未连接：稍后重试一次
            mainHandler.postDelayed(() -> {
                GeckoSession s2 = sessions.get(accountId);
                WebExtension.Port p2 = s2 != null ? contentPorts.get(s2) : null;
                if (p2 == null) {
                    DiagLog.log("[gecko]", "eval dropped (no port) acct=" + accountId
                            + " script=" + DiagLog.sanitize(script.substring(0, Math.min(80, script.length()))));
                    if (callback != null) callback.onReceiveValue("null");
                } else {
                    evalViaPort(p2, script, callback);
                }
            }, 1200L);
            return;
        }
        evalViaPort(port, script, callback);
    }

    private void evalViaPort(@NonNull WebExtension.Port port, @NonNull String script,
                             @Nullable ValueCallback<String> callback) {
        long id = evalSeq.getAndIncrement();
        if (callback != null) {
            pendingEvals.put(id, callback);
            mainHandler.postDelayed(() -> {
                ValueCallback<String> cb = pendingEvals.remove(id);
                if (cb != null) cb.onReceiveValue("null");
            }, EVAL_TIMEOUT_MS);
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "eval");
            msg.put("id", id);
            msg.put("script", script);
            port.postMessage(msg);
        } catch (Exception e) {
            pendingEvals.remove(id);
            if (callback != null) callback.onReceiveValue("null");
        }
    }

    /** 向 background 下发命令并等响应（cookies 等）。 */
    private void backgroundCommand(@NonNull JSONObject msg,
                                   @Nullable Consumer<JSONObject> callback) {
        long id = evalSeq.getAndIncrement();
        try {
            msg.put("id", id);
        } catch (Exception ignored) {
        }
        if (callback != null) {
            pendingCommands.put(id, callback);
            mainHandler.postDelayed(() -> {
                Consumer<JSONObject> cb = pendingCommands.remove(id);
                if (cb != null) cb.accept(null);
            }, EVAL_TIMEOUT_MS);
        }
        sendBackground(msg);
    }

    private void sendBackground(@NonNull JSONObject msg) {
        WebExtension.Port port = backgroundPort;
        if (port == null) {
            DiagLog.log("[gecko]", "background port not ready, drop type="
                    + msg.optString("type"));
            return;
        }
        try {
            port.postMessage(msg);
        } catch (Exception e) {
            DiagLog.log("[gecko]", "background post FAILED " + e.getClass().getSimpleName());
        }
    }

    // ---------- 代理 ----------

    /** 账号切换代理：切中继上游 + 通知扩展 proxy.onRequest 指向中继。 */
    public void applyProxy(long accountId, @Nullable String proxy, boolean force) {
        int port = ProxyHelper.applyForGecko(accountId, proxy, force);
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "proxy-set");
            msg.put("enabled", port > 0);
            msg.put("host", "127.0.0.1");
            msg.put("port", port);
            msg.put("accountId", accountId);
            lastProxyMessage = msg;
            sendBackground(msg);
        } catch (Exception ignored) {
        }
        DiagLog.log("[gecko]", "proxy acct=" + accountId + " relayPort=" + port);
    }

    // ---------- Cookie（扩展 cookies API） ----------

    /** Cookie 备份导出：扩展 cookies API 返回 JSON 数组（异步，失败回 null）。 */
    public void exportCookies(String url, Consumer<org.json.JSONArray> callback) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "cookies-get");
            msg.put("url", url);
            backgroundCommand(msg, resp -> {
                org.json.JSONArray arr = resp != null && resp.optBoolean("ok")
                        ? resp.optJSONArray("cookies") : null;
                if (callback != null) callback.accept(arr);
            });
        } catch (Exception e) {
            if (callback != null) callback.accept(null);
        }
    }

    /** Cookie 备份导入：把导出的数组写回扩展 cookies API。 */
    public void importCookies(String url, org.json.JSONArray cookies,
                              Consumer<Boolean> callback) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "cookies-set");
            msg.put("url", url);
            msg.put("cookies", cookies != null ? cookies : new org.json.JSONArray());
            backgroundCommand(msg, resp -> {
                if (callback != null) {
                    callback.accept(resp != null && resp.optBoolean("ok"));
                }
            });
        } catch (Exception e) {
            if (callback != null) callback.accept(false);
        }
    }

    /** 通知页面下载已取消（同步 isCancelled 垫片读本地集合）。 */
    public void notifyDownloadCancelled(long accountId, String token) {
        if (token == null) return;
        eval(accountId, "window.__museCancelDownload&&window.__museCancelDownload("
                + JSONObject.quote(token) + ")", null);
    }

    /**
     * 读取账号 cookie 头（name=value; ...）。storeId 与 contextId 映射未真机
     * 验证，当前不带 storeId（默认 store）；多账号下可能取到当前账号的，
     * 调用方仅用于下载/探测等容错场景。
     */
    public void cookiesHeader(@NonNull String url, @NonNull Consumer<String> callback) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "cookies-get");
            msg.put("url", url);
            backgroundCommand(msg, resp -> {
                StringBuilder sb = new StringBuilder();
                if (resp != null && resp.optBoolean("ok")) {
                    JSONArray cookies = resp.optJSONArray("cookies");
                    if (cookies != null) {
                        for (int i = 0; i < cookies.length(); i++) {
                            JSONObject c = cookies.optJSONObject(i);
                            if (c == null) continue;
                            if (sb.length() > 0) sb.append("; ");
                            sb.append(c.optString("name")).append("=").append(c.optString("value"));
                        }
                    }
                }
                callback.accept(sb.toString());
            });
        } catch (Exception e) {
            callback.accept("");
        }
    }

    /** 登录探测：cookie 中是否含 hatch_sess。 */
    public void probeLoggedIn(@NonNull Consumer<Boolean> callback) {
        cookiesHeader("https://muse.ai/",
                header -> callback.accept(header.contains("hatch_sess=")));
    }

    /** 设置 theme cookie（替代 CookieManager.setCookie）。 */
    public void setThemeCookie(boolean dark) {
        // 复用 ThemeCookieHelper 的 DOM 同步脚本经 eval 设置 document.cookie，
        // 与扩展 cookies API 双写中取页面世界一路（SameSite/Secure 由页面 origin 决定）。
        eval(currentAccountId, ThemeCookieHelper.buildDomThemeSyncScript(dark), null);
    }

    // ---------- 消息分发 ----------

    private final WebExtension.MessageDelegate messageDelegate =
            new WebExtension.MessageDelegate() {
                @Nullable
                @Override
                public GeckoResult<Object> onMessage(@NonNull String nativeApp,
                                                     @NonNull Object message,
                                                     @NonNull WebExtension.MessageSender sender) {
                    if (message instanceof JSONObject) {
                        handleExtensionMessage((JSONObject) message, sender.session);
                    }
                    return GeckoResult.fromValue(null);
                }

                @Nullable
                @Override
                public void onConnect(@NonNull WebExtension.Port port) {
                    GeckoSession senderSession = port.sender.session;
                    if (senderSession == null) {
                        backgroundPort = port;
                        DiagLog.log("[gecko]", "background port connected");
                        if (lastProxyMessage != null) sendBackground(lastProxyMessage);
                    } else {
                        contentPorts.put(senderSession, port);
                        DiagLog.log("[gecko]", "content port connected acct="
                                + accountOf(senderSession) + " url="
                                + DiagLog.safeUrl(port.sender.url));
                    }
                    port.setDelegate(new WebExtension.PortDelegate() {
                        @Override
                        public void onPortMessage(@NonNull Object message,
                                                  @NonNull WebExtension.Port p) {
                            if (message instanceof JSONObject) {
                                handleExtensionMessage((JSONObject) message, p.sender.session);
                            }
                        }

                        @Override
                        public void onDisconnect(@NonNull WebExtension.Port p) {
                            if (p == backgroundPort) backgroundPort = null;
                            contentPorts.values().remove(p);
                        }
                    });
                }
            };

    private void handleExtensionMessage(@NonNull JSONObject msg, @Nullable GeckoSession sender) {
        String type = msg.optString("type");
        long accountId = accountOf(sender);
        switch (type) {
            case "diag": {
                String text = msg.optString("kind") + " " + DiagLog.sanitize(msg.optString("text"));
                if (text.length() > 700) text = text.substring(0, 700);
                DiagLog.log("[gecko-js]", "acct=" + accountId + " " + text);
                break;
            }
            case "bridge": {
                JSONArray args = msg.optJSONArray("args");
                host.onBridgeEvent(accountId, msg.optString("name"),
                        msg.optString("method"), args != null ? args : new JSONArray());
                break;
            }
            case "eval-result": {
                long id = msg.optLong("id", -1L);
                ValueCallback<String> cb = pendingEvals.remove(id);
                if (cb != null) {
                    String error = msg.isNull("error") ? null : msg.optString("error");
                    Object result = msg.opt("result");
                    String encoded;
                    if (error != null && !error.isEmpty()) {
                        DiagLog.log("[gecko]", "eval error acct=" + accountId + " "
                                + DiagLog.sanitize(error));
                        encoded = "null";
                    } else if (result == null || result == JSONObject.NULL) {
                        encoded = "null";
                    } else {
                        // content 侧已把结果转成字符串（原样或 JSON），
                        // 这里再 JSON 编码以匹配 WebView ValueCallback 语义
                        encoded = JSONObject.quote(String.valueOf(result));
                    }
                    mainHandler.post(() -> cb.onReceiveValue(encoded));
                }
                break;
            }
            case "download-created": {
                host.onDownload(accountId >= 0 ? accountId : currentAccountId,
                        msg.optString("url"), msg.optString("filename"),
                        msg.optString("mime"), msg.optString("referrer"));
                break;
            }
            case "cookies-result":
            case "cookies-set-result":
            case "cookies-clear-result": {
                Consumer<JSONObject> cb = pendingCommands.remove(msg.optLong("id", -1L));
                if (cb != null) mainHandler.post(() -> cb.accept(msg));
                break;
            }
            case "proxy-ack":
                DiagLog.log("[gecko]", "proxy ack enabled=" + msg.optBoolean("enabled")
                        + " port=" + msg.optInt("port"));
                break;
            case "pong":
            case "pong-bg":
                break;
            default:
                DiagLog.log("[gecko]", "ext msg type=" + DiagLog.sanitize(type));
                break;
        }
    }

    // ---------- Delegates ----------

    private final GeckoSession.NavigationDelegate navigationDelegate =
            new GeckoSession.NavigationDelegate() {
                @Override
                public void onCanGoBack(@NonNull GeckoSession s, boolean value) {
                    if (s == activeSession()) canGoBack = value;
                }

                @Override
                public void onCanGoForward(@NonNull GeckoSession s, boolean value) {
                    if (s == activeSession()) canGoForward = value;
                }

                @Override
                public void onLocationChange(@NonNull GeckoSession s, @Nullable String url,
                                             @NonNull List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                                             @NonNull Boolean hasUserGesture) {
                    long accountId = accountOf(s);
                    if (accountId >= 0 && isMainSession(s)) urls.put(accountId, url != null ? url : "");
                    if (s == activeSession()) host.onGeckoUrl(accountId, url);
                    DiagLog.log("[gecko]", "location acct=" + accountId + " " + DiagLog.safeUrl(url));
                }

                @Nullable
                @Override
                public GeckoResult<AllowOrDeny> onLoadRequest(
                        @NonNull GeckoSession s,
                        @NonNull GeckoSession.NavigationDelegate.LoadRequest request) {
                    String uri = request.uri;
                    if (uri != null && !uri.startsWith("https://") && !uri.startsWith("http://")
                            && !uri.startsWith("about:") && !uri.startsWith("data:")
                            && !uri.startsWith("blob:") && !uri.startsWith("moz-extension:")) {
                        try {
                            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(intent);
                            DiagLog.log("[gecko]", "external scheme handed off " + DiagLog.safeUrl(uri));
                        } catch (Exception e) {
                            DiagLog.log("[gecko]", "external scheme FAILED " + DiagLog.safeUrl(uri));
                        }
                        return GeckoResult.fromValue(AllowOrDeny.DENY);
                    }
                    return null;
                }

                @Nullable
                @Override
                public GeckoResult<GeckoSession> onNewSession(@NonNull GeckoSession s,
                                                              @NonNull String uri) {
                    long accountId = accountOf(s);
                    GeckoSession popup = newSession(contextIdForAccount(accountId), accountId);
                    popups.computeIfAbsent(accountId, k -> new ArrayList<>()).add(popup);
                    if (accountId == currentAccountId) showSession(popup);
                    DiagLog.log("[gecko]", "popup new-session acct=" + accountId
                            + " " + DiagLog.safeUrl(uri));
                    return GeckoResult.fromValue(popup);
                }

                @Nullable
                @Override
                public GeckoResult<String> onLoadError(@NonNull GeckoSession s,
                                                       @Nullable String uri,
                                                       @NonNull WebRequestError error) {
                    DiagLog.log("[gecko]", "load-error acct=" + accountOf(s) + " "
                            + DiagLog.safeUrl(uri) + " category=" + error.category
                            + " code=" + error.code);
                    return null;
                }
            };

    private boolean isMainSession(@NonNull GeckoSession s) {
        long accountId = accountOf(s);
        return accountId >= 0 && sessions.get(accountId) == s;
    }

    private final GeckoSession.ContentDelegate contentDelegate =
            new GeckoSession.ContentDelegate() {
                @Override
                public void onTitleChange(@NonNull GeckoSession s, @Nullable String title) {
                    long accountId = accountOf(s);
                    if (accountId >= 0 && isMainSession(s)) {
                        titles.put(accountId, title != null ? title : "");
                    }
                    if (s == activeSession()) host.onGeckoTitle(accountId, title);
                }

                @Override
                public void onFullScreen(@NonNull GeckoSession s, boolean fullScreen) {
                    DiagLog.log("[gecko]", "fullscreen=" + fullScreen);
                    host.onGeckoFullScreen(fullScreen);
                }

                @Override
                public void onCloseRequest(@NonNull GeckoSession s) {
                    closePopup(s);
                }

                @Override
                public void onCrash(@NonNull GeckoSession s) {
                    long accountId = accountOf(s);
                    DiagLog.log("[gecko]", "session CRASH acct=" + accountId);
                    host.onSessionCrash(accountId);
                }

                @Override
                public void onKill(@NonNull GeckoSession s) {
                    long accountId = accountOf(s);
                    DiagLog.log("[gecko]", "session KILLED acct=" + accountId);
                    host.onSessionCrash(accountId);
                }

                @Override
                public void onFirstComposite(@NonNull GeckoSession s) {
                    DiagLog.log("[gecko]", "first-composite acct=" + accountOf(s)
                            + " url=" + DiagLog.safeUrl(urls.get(accountOf(s))));
                }

                @Override
                public void onExternalResponse(@NonNull GeckoSession s,
                                               @NonNull WebResponse response) {
                    // 下载等外部响应：uri/headers 交宿主走 MediaDownloadHelper 落盘校验。
                    // body 流不直接消费（宿主按 URL 原生重下，保产物检测与代理/cookie 一致），
                    // 避免流式写与重下双路不一致；blob/data 仍走页面 fetch 桥。
                    String uri = response.uri;
                    Map<String, String> headers = response.headers;
                    String cd = headers != null ? headers.get("content-disposition") : null;
                    String mime = headers != null ? headers.get("content-type") : null;
                    DiagLog.log("[gecko]", "external-response acct=" + accountOf(s)
                            + " " + DiagLog.safeUrl(uri) + " mime=" + mime);
                    try {
                        InputStream body = response.body;
                        if (body != null) body.close();
                    } catch (Exception ignored) {
                    }
                    if (uri != null) {
                        host.onDownload(accountOf(s), uri, cd, mime, urls.get(accountOf(s)));
                    }
                }
            };

    private final GeckoSession.ProgressDelegate progressDelegate =
            new GeckoSession.ProgressDelegate() {
                @Override
                public void onPageStart(@NonNull GeckoSession s, @NonNull String url) {
                    if (s == activeSession()) host.onGeckoProgress(accountOf(s), 10);
                    DiagLog.log("[gecko]", "page-start acct=" + accountOf(s)
                            + " " + DiagLog.safeUrl(url));
                }

                @Override
                public void onPageStop(@NonNull GeckoSession s, boolean success) {
                    long accountId = accountOf(s);
                    if (s == activeSession()) host.onGeckoProgress(accountId, 100);
                    host.onGeckoPageStop(accountId, success);
                    DiagLog.log("[gecko]", "page-stop acct=" + accountId
                            + " success=" + success + " url=" + DiagLog.safeUrl(urls.get(accountId)));
                }

                @Override
                public void onProgressChange(@NonNull GeckoSession s, int progress) {
                    if (s == activeSession()) host.onGeckoProgress(accountOf(s), progress);
                }

                @Override
                public void onSecurityChange(@NonNull GeckoSession s,
                                             @NonNull GeckoSession.ProgressDelegate.SecurityInformation info) {
                    DiagLog.log("[gecko]", "security host=" + DiagLog.sanitize(info.host)
                            + " secure=" + info.isSecure + " mode=" + info.securityMode);
                }
            };

    private final GeckoSession.PromptDelegate promptDelegate =
            new GeckoSession.PromptDelegate() {
                @Nullable
                @Override
                public GeckoResult<GeckoSession.PromptDelegate.PromptResponse> onFilePrompt(
                        @NonNull GeckoSession s,
                        @NonNull GeckoSession.PromptDelegate.FilePrompt prompt) {
                    if (pendingFileResult != null) {
                        return GeckoResult.fromValue(prompt.dismiss());
                    }
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(FileChooserHelper.resolveChooserMimeType(prompt.mimeTypes));
                    if (prompt.mimeTypes != null && prompt.mimeTypes.length > 0) {
                        intent.putExtra(Intent.EXTRA_MIME_TYPES, prompt.mimeTypes);
                    }
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                            prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE);
                    GeckoResult<GeckoSession.PromptDelegate.PromptResponse> result = new GeckoResult<>();
                    pendingFileResult = result;
                    pendingFilePrompt = prompt;
                    try {
                        activity.startActivityForResult(intent, REQ_GECKO_FILE);
                        DiagLog.log("[gecko]", "file-prompt type=" + prompt.type);
                    } catch (Exception e) {
                        pendingFileResult = null;
                        pendingFilePrompt = null;
                        return GeckoResult.fromValue(prompt.dismiss());
                    }
                    return result;
                }

                @Nullable
                @Override
                public GeckoResult<GeckoSession.PromptDelegate.PromptResponse> onPopupPrompt(
                        @NonNull GeckoSession s,
                        @NonNull GeckoSession.PromptDelegate.PopupPrompt prompt) {
                    return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW));
                }
            };

    private final GeckoSession.PermissionDelegate permissionDelegate =
            new GeckoSession.PermissionDelegate() {
                @Override
                public void onAndroidPermissionsRequest(@NonNull GeckoSession s,
                                                        @Nullable String[] permissions,
                                                        @NonNull Callback callback) {
                    List<String> missing = new ArrayList<>();
                    if (permissions != null) {
                        for (String p : permissions) {
                            if (p != null && ContextCompat.checkSelfPermission(activity, p)
                                    != PackageManager.PERMISSION_GRANTED) {
                                missing.add(p);
                            }
                        }
                    }
                    if (missing.isEmpty()) {
                        callback.grant();
                        return;
                    }
                    pendingAndroidPermCallback = callback;
                    ActivityCompat.requestPermissions(activity,
                            missing.toArray(new String[0]), REQ_GECKO_ANDROID_PERM);
                    DiagLog.log("[gecko]", "android-perm request " + String.join(",", missing));
                }

                @Nullable
                @Override
                public GeckoResult<Integer> onContentPermissionRequest(
                        @NonNull GeckoSession s, @NonNull ContentPermission perm) {
                    boolean allow = perm.permission == PERMISSION_PERSISTENT_STORAGE
                            || perm.permission == PERMISSION_AUTOPLAY_INAUDIBLE
                            || perm.permission == PERMISSION_AUTOPLAY_AUDIBLE
                            || perm.permission == PERMISSION_STORAGE_ACCESS;
                    DiagLog.log("[gecko]", "content-perm type=" + perm.permission
                            + " allow=" + allow + " uri=" + DiagLog.safeUrl(perm.uri));
                    return GeckoResult.fromValue(allow
                            ? ContentPermission.VALUE_ALLOW : ContentPermission.VALUE_DENY);
                }

                @Override
                public void onMediaPermissionRequest(@NonNull GeckoSession s,
                                                     @NonNull String uri,
                                                     @Nullable MediaSource[] video,
                                                     @Nullable MediaSource[] audio,
                                                     @NonNull MediaCallback callback) {
                    boolean needVideo = video != null && video.length > 0;
                    boolean needAudio = audio != null && audio.length > 0;
                    boolean videoOk = !needVideo || ContextCompat.checkSelfPermission(
                            activity, android.Manifest.permission.CAMERA)
                            == PackageManager.PERMISSION_GRANTED;
                    boolean audioOk = !needAudio || ContextCompat.checkSelfPermission(
                            activity, android.Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED;
                    DiagLog.log("[gecko]", "media-perm video=" + needVideo + "/" + videoOk
                            + " audio=" + needAudio + "/" + audioOk
                            + " uri=" + DiagLog.safeUrl(uri));
                    if (videoOk && audioOk && (needVideo || needAudio)) {
                        callback.grant(needVideo ? video[0] : null, needAudio ? audio[0] : null);
                    } else {
                        callback.reject();
                    }
                }
            };

    private void closePopup(@NonNull GeckoSession s) {
        long accountId = accountOf(s);
        List<GeckoSession> stack = popups.get(accountId);
        if (stack == null || !stack.remove(s)) return;
        contentPorts.remove(s);
        sessionAccount.remove(s);
        closeQuietly(s);
        if (accountId == currentAccountId) {
            GeckoSession next = activeSession();
            if (next != null) showSession(next);
        }
        DiagLog.log("[gecko]", "popup closed acct=" + accountId + " depth=" + stack.size());
    }

    // ---------- 导航 ----------

    public boolean handleBack() {
        GeckoSession active = activeSession();
        if (active == null) return false;
        if (canGoBack) {
            active.goBack();
            return true;
        }
        List<GeckoSession> stack = popups.get(currentAccountId);
        if (stack != null && !stack.isEmpty()) {
            closePopup(active);
            return true;
        }
        return false;
    }

    public boolean canGoBack() {
        List<GeckoSession> stack = popups.get(currentAccountId);
        return canGoBack || (stack != null && !stack.isEmpty());
    }

    public boolean canGoForward() {
        return canGoForward;
    }

    public void goForward() {
        GeckoSession active = activeSession();
        if (active != null && canGoForward) active.goForward();
    }

    public void reload() {
        GeckoSession active = activeSession();
        if (active != null) active.reload();
    }

    public void loadUri(long accountId, @NonNull String url) {
        GeckoSession s = sessions.get(accountId);
        if (s != null) s.loadUri(url);
    }

    public void setActive(long accountId, boolean active) {
        GeckoSession s = sessions.get(accountId);
        if (s != null) s.setActive(active);
    }

    public GeckoView view() {
        return view;
    }

    // ---------- Activity 转发 ----------

    public boolean onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != REQ_GECKO_FILE) return false;
        GeckoResult<GeckoSession.PromptDelegate.PromptResponse> result = pendingFileResult;
        GeckoSession.PromptDelegate.FilePrompt prompt = pendingFilePrompt;
        pendingFileResult = null;
        pendingFilePrompt = null;
        if (result == null || prompt == null) return true;
        List<Uri> uris = new ArrayList<>();
        if (resultCode == Activity.RESULT_OK && data != null) {
            if (data.getData() != null) uris.add(data.getData());
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null && !uris.contains(u)) uris.add(u);
                }
            }
        }
        DiagLog.log("[gecko]", "file-prompt result count=" + uris.size());
        if (uris.isEmpty()) {
            if (!prompt.isComplete()) result.complete(prompt.dismiss());
        } else if (uris.size() == 1) {
            result.complete(prompt.confirm(activity.getApplicationContext(), uris.get(0)));
        } else {
            result.complete(prompt.confirm(activity.getApplicationContext(), uris.toArray(new Uri[0])));
        }
        return true;
    }

    public boolean onRequestPermissionsResult(int requestCode,
                                              @NonNull String[] permissions,
                                              @NonNull int[] grantResults) {
        if (requestCode != REQ_GECKO_ANDROID_PERM) return false;
        GeckoSession.PermissionDelegate.Callback callback = pendingAndroidPermCallback;
        pendingAndroidPermCallback = null;
        if (callback == null) return true;
        boolean allGranted = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) allGranted = false;
        }
        DiagLog.log("[gecko]", "android-perm result granted=" + allGranted);
        if (allGranted) callback.grant();
        else callback.reject();
        return true;
    }

    public void destroy() {
        for (Map.Entry<Long, GeckoSession> e : new LinkedHashMap<>(sessions.snapshot()).entrySet()) {
            closeSessionTree(e.getKey(), e.getValue());
            sessions.remove(e.getKey());
        }
        try {
            view.releaseSession();
        } catch (Exception ignored) {
        }
        if (pendingFileResult != null && pendingFilePrompt != null
                && !pendingFilePrompt.isComplete()) {
            pendingFileResult.complete(pendingFilePrompt.dismiss());
        }
        pendingFileResult = null;
        pendingFilePrompt = null;
        pendingAndroidPermCallback = null;
        ioExecutor.shutdownNow();
        DiagLog.log("[gecko]", "engine destroyed (runtime kept)");
    }
}
