package com.seekstars.muselauncher;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ProxyInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.webkit.WebView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 诊断日志（诊断版新增）：持续收集 WebView console / 错误 / 加载耗时 / 渲染崩溃等事件
 * 到应用私有目录 diag/diag.log（2MB 轮转），导出时附带设备/WebView/网络/内存快照与
 * 当前页面 JS 探针（WebGL、IndexedDB、Cache Storage、WebRTC ICE、跨站 iframe）。
 * 脱敏：不记录 Cookie、token、账号邮箱、页面正文；URL 只保留 scheme+host+path，
 * console 消息中的邮箱与 token/cookie/password 等键值会被打码。
 */
public final class DiagLog {

    private static final long MAX_BYTES = 2L * 1024 * 1024;
    private static final Pattern EMAIL =
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(token|cookie|authorization|password|passwd|secret|api[_-]?key|session)"
                    + "(\\s*[:=]\\s*|\\s+)(\\S+)");
    private static final Pattern BEARER =
            Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern URL_QUERY =
            Pattern.compile("(https?://[^\\s\"'<>]+?)[?#][^\\s\"'<>]*");

    private static File logFile;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    private DiagLog() {
    }

    public static synchronized void init(Context ctx) {
        if (logFile != null) return;
        try {
            File dir = new File(ctx.getFilesDir(), "diag");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            logFile = new File(dir, "diag.log");
        } catch (Exception ignored) {
            logFile = null;
        }
    }

    /** 脱敏：打码邮箱、密钥键值、Bearer，并去掉 URL 的 query/fragment。 */
    public static String sanitize(String s) {
        if (s == null) return "";
        String out = URL_QUERY.matcher(s).replaceAll("$1");
        out = EMAIL.matcher(out).replaceAll("<email>");
        out = BEARER.matcher(out).replaceAll("Bearer <redacted>");
        out = SECRET_KV.matcher(out).replaceAll("$1$2<redacted>");
        if (out.length() > 2000) out = out.substring(0, 2000) + "…<truncated>";
        return out.replace('\n', ' ').replace('\r', ' ');
    }

    /** URL 只保留 scheme+host+path（去 query/fragment 与用户信息）。 */
    public static String safeUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            Uri u = Uri.parse(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return scheme + ":";
            }
            return scheme + "://" + u.getHost()
                    + (u.getPort() > 0 ? ":" + u.getPort() : "")
                    + (u.getPath() == null ? "" : u.getPath());
        } catch (Exception e) {
            return sanitize(url);
        }
    }

    public static void log(String tag, String msg) {
        File f = logFile;
        if (f == null) return;
        String line = TS.format(new Date()) + " [" + tag + "] " + sanitize(msg) + "\n";
        synchronized (DiagLog.class) {
            try {
                if (f.exists() && f.length() > MAX_BYTES) {
                    File old = new File(f.getParentFile(), "diag.log.1");
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    //noinspection ResultOfMethodCallIgnored
                    f.renameTo(old);
                }
                try (FileOutputStream os = new FileOutputStream(f, true)) {
                    os.write(line.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 设备 / WebView / 网络 / 内存快照（不含账号与凭据信息）。 */
    public static String snapshot(Context ctx, String extra) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Muse Launcher 诊断日志 ===\n");
        sb.append("exported_at=").append(TS.format(new Date())).append('\n');
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            sb.append("app=").append(ctx.getPackageName())
                    .append(" version=").append(pi.versionName)
                    .append(" (").append(pi.getLongVersionCode()).append(")\n");
        } catch (Exception ignored) {
        }
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" brand=").append(Build.BRAND)
                .append(" device_codename=").append(Build.DEVICE).append('\n');
        sb.append("android=").append(Build.VERSION.RELEASE)
                .append(" sdk=").append(Build.VERSION.SDK_INT)
                .append(" build=").append(Build.DISPLAY).append('\n');
        try {
            PackageInfo wv = WebView.getCurrentWebViewPackage();
            if (wv != null) {
                sb.append("webview_package=").append(wv.packageName)
                        .append(" webview_version=").append(wv.versionName).append('\n');
            } else {
                sb.append("webview_package=unknown\n");
            }
        } catch (Exception e) {
            sb.append("webview_package=error:").append(e.getClass().getSimpleName()).append('\n');
        }
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            Runtime rt = Runtime.getRuntime();
            sb.append("memory_total_mb=").append(mi.totalMem / 1048576)
                    .append(" avail_mb=").append(mi.availMem / 1048576)
                    .append(" low=").append(mi.lowMemory)
                    .append(" heap_max_mb=").append(rt.maxMemory() / 1048576)
                    .append(" heap_used_mb=")
                    .append((rt.totalMemory() - rt.freeMemory()) / 1048576).append('\n');
            sb.append("memory_class_mb=").append(am.getMemoryClass())
                    .append(" large_memory_class_mb=").append(am.getLargeMemoryClass())
                    .append(" low_ram_device=").append(am.isLowRamDevice()).append('\n');
        } catch (Exception ignored) {
        }
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            sb.append("storage_data_avail_mb=").append(fs.getAvailableBytes() / 1048576)
                    .append(" total_mb=").append(fs.getTotalBytes() / 1048576).append('\n');
        } catch (Exception ignored) {
        }
        sb.append(networkSummary(ctx));
        if (extra != null && !extra.isEmpty()) sb.append(extra).append('\n');
        return sb.toString();
    }

    private static String networkSummary(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm.getActiveNetwork();
            NetworkCapabilities caps = net != null ? cm.getNetworkCapabilities(net) : null;
            if (caps == null) {
                sb.append("network=none\n");
            } else {
                sb.append("network transports=");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sb.append("wifi ");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sb.append("cellular ");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) sb.append("vpn ");
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) sb.append("ethernet ");
                sb.append("internet=").append(caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_INTERNET))
                        .append(" validated=").append(caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                        .append(" metered=").append(!caps.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                        .append(" down_kbps=").append(caps.getLinkDownstreamBandwidthKbps())
                        .append(" up_kbps=").append(caps.getLinkUpstreamBandwidthKbps())
                        .append('\n');
            }
            ProxyInfo proxy = cm.getDefaultProxy();
            sb.append("system_proxy=").append(proxy == null ? "none"
                    : "present(port=" + proxy.getPort() + ")").append('\n');
        } catch (Exception e) {
            sb.append("network=error:").append(e.getClass().getSimpleName()).append('\n');
        }
        sb.append("all_files_access=").append(Environment.isExternalStorageManager()).append('\n');
        return sb.toString();
    }

    /**
     * JS 探针：WebGL / IndexedDB / Cache Storage / WebRTC ICE / iframe 构成。
     * 结果写到 window.__diagProbe，native 侧轮询读取（evaluateJavascript 不等待 Promise）。
     * 只回传能力与状态，不回传页面正文、Cookie 或存储内容。
     */
    static final String PROBE_SCRIPT =
            "(function(){try{"
            + "var R={startedAt:Date.now()};window.__diagProbe=null;"
            + "R.ua=navigator.userAgent;R.platform=navigator.platform||'';"
            + "R.online=navigator.onLine;R.lang=navigator.language||'';"
            + "R.cores=navigator.hardwareConcurrency||0;"
            + "R.deviceMemory=navigator.deviceMemory||0;"
            + "R.origin=location.origin;R.visibility=document.visibilityState;"
            + "try{var c=navigator.connection;if(c)R.net={type:c.type||'',effective:c.effectiveType||'',downlink:c.downlink||0,rtt:c.rtt||0,saveData:!!c.saveData};}catch(e){}"
            + "try{R.swController=!!(navigator.serviceWorker&&navigator.serviceWorker.controller);}catch(e){R.swController='err';}"
            + "try{var fr=[].slice.call(document.querySelectorAll('iframe'));R.iframes=fr.length;"
            + "R.iframeHosts=fr.slice(0,20).map(function(f){try{var u=new URL(f.src||'about:blank',location.href);return u.protocol+'//'+u.host;}catch(e){return 'invalid';}});"
            + "R.crossOriginIframes=fr.filter(function(f){try{return new URL(f.src,location.href).origin!==location.origin;}catch(e){return false;}}).length;"
            + "}catch(e){R.iframes='err:'+e.message;}"
            + "function glInfo(kind){try{var cv=document.createElement('canvas');"
            + "var gl=cv.getContext(kind);if(!gl)return{ok:false};"
            + "var ext=gl.getExtension('WEBGL_debug_renderer_info');"
            + "var out={ok:true,version:gl.getParameter(gl.VERSION),"
            + "renderer:ext?gl.getParameter(ext.UNMASKED_RENDERER_WEBGL):gl.getParameter(gl.RENDERER),"
            + "vendor:ext?gl.getParameter(ext.UNMASKED_VENDOR_WEBGL):gl.getParameter(gl.VENDOR),"
            + "maxTexture:gl.getParameter(gl.MAX_TEXTURE_SIZE)};"
            + "var le=gl.getExtension('WEBGL_lose_context');if(le)le.loseContext();return out;"
            + "}catch(e){return{ok:false,err:String(e&&e.message||e)};}}"
            + "R.webgl1=glInfo('webgl');R.webgl2=glInfo('webgl2');"
            + "var jobs=[];"
            + "jobs.push(new Promise(function(res){try{"
            + "if(!window.indexedDB){R.indexedDB={ok:false,err:'missing'};return res();}"
            + "var rq=indexedDB.open('__diag_probe__',1);"
            + "rq.onupgradeneeded=function(){rq.result.createObjectStore('s');};"
            + "rq.onerror=function(){R.indexedDB={ok:false,err:String(rq.error&&rq.error.name||'error')};res();};"
            + "rq.onsuccess=function(){try{var db=rq.result;"
            + "var tx=db.transaction('s','readwrite');tx.objectStore('s').put('1','k');"
            + "tx.oncomplete=function(){R.indexedDB={ok:true,write:true};db.close();"
            + "indexedDB.deleteDatabase('__diag_probe__');res();};"
            + "tx.onerror=function(){R.indexedDB={ok:false,err:String(tx.error&&tx.error.name||'tx')};db.close();res();};"
            + "}catch(e){R.indexedDB={ok:false,err:String(e&&e.message||e)};res();}};"
            + "}catch(e){R.indexedDB={ok:false,err:String(e&&e.message||e)};res();}}));"
            + "jobs.push(new Promise(function(res){try{"
            + "if(!window.caches){R.cacheStorage={ok:false,err:'missing'};return res();}"
            + "caches.open('__diag_probe__').then(function(cache){"
            + "return cache.put('/__diag_probe__',new Response('1')).then(function(){"
            + "return caches.delete('__diag_probe__');}).then(function(){"
            + "R.cacheStorage={ok:true,write:true};res();});"
            + "}).catch(function(e){R.cacheStorage={ok:false,err:String(e&&e.name||e)};res();});"
            + "}catch(e){R.cacheStorage={ok:false,err:String(e&&e.message||e)};res();}}));"
            + "jobs.push(new Promise(function(res){try{"
            + "if(!(navigator.storage&&navigator.storage.estimate)){R.storageEstimate='missing';return res();}"
            + "navigator.storage.estimate().then(function(e){"
            + "R.storageEstimate={quota:e.quota||0,usage:e.usage||0};res();"
            + "}).catch(function(e){R.storageEstimate='err:'+String(e&&e.name||e);res();});"
            + "}catch(e){R.storageEstimate='err';res();}}));"
            + "jobs.push(new Promise(function(res){try{"
            + "var PC=window.RTCPeerConnection||window.webkitRTCPeerConnection;"
            + "if(!PC){R.webrtc={ok:false,err:'missing'};return res();}"
            + "var pc=new PC({iceServers:[{urls:'stun:stun.l.google.com:19302'}]});"
            + "var types={},protos={},count=0,done=false;"
            + "function finish(state){if(done)return;done=true;"
            + "R.webrtc={ok:true,iceState:pc.iceConnectionState,gathering:state,"
            + "candidateCount:count,candidateTypes:types,protocols:protos};"
            + "try{pc.close();}catch(e){}res();}"
            + "pc.onicecandidate=function(ev){if(!ev.candidate){finish('complete');return;}"
            + "count++;var m=/ typ (\\w+)/.exec(ev.candidate.candidate||'');"
            + "var t=m?m[1]:'unknown';types[t]=(types[t]||0)+1;"
            + "var p=(ev.candidate.protocol||'unknown').toLowerCase();protos[p]=(protos[p]||0)+1;};"
            + "pc.onicegatheringstatechange=function(){"
            + "if(pc.iceGatheringState==='complete')finish('complete');};"
            + "pc.createDataChannel('diag');"
            + "pc.createOffer().then(function(o){return pc.setLocalDescription(o);})"
            + ".catch(function(e){R.webrtc={ok:false,err:String(e&&e.name||e)};res();});"
            + "setTimeout(function(){finish(pc.iceGatheringState||'timeout');},4000);"
            + "}catch(e){R.webrtc={ok:false,err:String(e&&e.message||e)};res();}}));"
            + "Promise.all(jobs).then(function(){R.finishedAt=Date.now();"
            + "window.__diagProbe=JSON.stringify(R);});"
            + "return 'started';}catch(e){window.__diagProbe=JSON.stringify({fatal:String(e&&e.message||e)});return 'fatal';}})()";

    /**
     * 组装完整报告：快照 + JS 探针（当前 WebView，超时 6 秒）+ 事件日志全文。
     * 回调在主线程执行。
     */
    public static void buildReport(Activity activity, WebView current, String extra,
                                   Consumer<String> done) {
        Handler main = new Handler(Looper.getMainLooper());
        StringBuilder head = new StringBuilder(snapshot(activity, extra));
        if (current == null) {
            head.append("probe=skipped(no current webview)\n");
            done.accept(head + readLogs());
            return;
        }
        head.append("probe_url=").append(safeUrl(current.getUrl())).append('\n');
        try {
            current.evaluateJavascript(PROBE_SCRIPT, null);
        } catch (Exception e) {
            head.append("probe=error:").append(e.getClass().getSimpleName()).append('\n');
            done.accept(head + readLogs());
            return;
        }
        long deadline = System.currentTimeMillis() + 6000;
        Runnable[] poll = new Runnable[1];
        poll[0] = () -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            try {
                current.evaluateJavascript(
                        "window.__diagProbe?String(window.__diagProbe):''", value -> {
                            String probe = unquoteJs(value);
                            if (probe != null && !probe.isEmpty()) {
                                head.append("probe=").append(sanitize(probe)).append('\n');
                                done.accept(head + readLogs());
                            } else if (System.currentTimeMillis() > deadline) {
                                head.append("probe=timeout(6s)\n");
                                done.accept(head + readLogs());
                            } else {
                                main.postDelayed(poll[0], 400);
                            }
                        });
            } catch (Exception e) {
                head.append("probe=error:").append(e.getClass().getSimpleName()).append('\n');
                done.accept(head + readLogs());
            }
        };
        main.postDelayed(poll[0], 500);
    }

    private static String unquoteJs(String value) {
        if (value == null || "null".equals(value)) return null;
        String v = value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            try {
                return new org.json.JSONTokener(v).nextValue().toString();
            } catch (Exception e) {
                return v.substring(1, v.length() - 1);
            }
        }
        return v;
    }

    private static String readLogs() {
        StringBuilder sb = new StringBuilder("\n=== 事件日志（旧→新）===\n");
        File f = logFile;
        if (f == null) return sb.append("(日志未初始化)\n").toString();
        appendFile(sb, new File(f.getParentFile(), "diag.log.1"));
        appendFile(sb, f);
        return sb.toString();
    }

    private static void appendFile(StringBuilder sb, File f) {
        if (f == null || !f.exists()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            sb.append("(读取失败 ").append(f.getName()).append(")\n");
        }
    }

    public static String exportFileName() {
        return "muse-diag-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                .format(new Date()) + ".log";
    }

    /** 直接写 /storage/emulated/0/11/（需所有文件访问权限）；成功返回绝对路径，失败返回 null。 */
    public static String writeToShared11(String content) {
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), "11");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File out = new File(dir, exportFileName());
            try (FileOutputStream os = new FileOutputStream(out)) {
                os.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return out.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /** SAF 兜底：写到用户在系统文件选择器里选定的 Uri。 */
    public static boolean writeToUri(Context ctx, Uri uri, String content) {
        try (OutputStream os = ctx.getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) return false;
            os.write(content.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
