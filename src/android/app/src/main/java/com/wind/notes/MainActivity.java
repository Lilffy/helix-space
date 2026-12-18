package com.wind.notes;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Standalone note app shell: a fullscreen immersive WebView that serves the
 * bundled web app from assets over a fake https origin (notes.local) so that
 * IndexedDB / localStorage behave like a real web origin.
 */
public class MainActivity extends Activity {
    private static final String HOST = "notes.local";
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int SCAN_TREE_REQUEST = 1011;

    private WebView webView;
    // 整本导出 PDF（v0.34.0）：图片页组装（PdfDocument）与 MD/HTML 打印管线各一份状态
    private android.graphics.pdf.PdfDocument pdfExportDoc;
    private String pdfExportName;
    private int pdfExportPages;
    private WebView printView;
    private android.print.PrintDocumentAdapter printAdapter;
    private ValueCallback<Uri[]> filePathCallback;

    // 外部「打开/分享」进来的文件：先抄进 files/inbox，页面就绪后经桥交给 JS 导入
    private final java.util.List<String> pendingShared = new java.util.ArrayList<>();
    private volatile android.net.Uri scanTreeUri;
    private boolean pageReady = false;

    // ===== 内置浏览器（v0.10.0）：原生多标签 WebView，页面经 BrowserBridge 控制其位置/显隐/导航。
    // 浏览器视图盖在主 WebView 之上（矩形由页面用 CSS px 给出，这里按 density 换算为物理 px）。
    private android.widget.FrameLayout browserBox;      // 按页面矩形定位，装当前标签 WebView + 悬浮按钮
    private android.widget.FrameLayout browserFullBox;  // HTML5 视频全屏层
    private final java.util.LinkedHashMap<Integer, WebView> browserTabs = new java.util.LinkedHashMap<>();
    private final java.util.HashMap<Integer, String> browserTabTitles = new java.util.HashMap<>();
    private int browserSeq = 0;
    private int browserActive = -1;
    private boolean browserVisible = false;
    private android.view.View browserCustomView;
    private WebChromeClient.CustomViewCallback browserCustomCb;
    // 视频分屏全屏（v0.37.0）：切换钮、模式与主 WebView 视频的分屏矩形（CSS px）
    private android.view.View fsToggleBtn;
    private boolean fsTrueFull = false;
    private boolean fsFromMain = false;
    private float[] videoPaneRect = null;
    private int fsSavedSysUi = -1;
    private android.widget.ImageView browserFab;
    private float density = 1f;
    private static final String DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    // ===== B 站外壳（v0.11.0）：NetBridge 带 Referer 抓接口 + /proxy/ 媒体代理（CDN 无 Referer 会 403） =====
    private final java.util.concurrent.ConcurrentHashMap<String, String> proxyMap = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger proxySeq = new java.util.concurrent.atomic.AtomicInteger();
    private long lastBlockToast = 0;
    // 转外壳豁免名单："标签id|网址"——用户明确选择看网页原页时，该标签的该网址不再被转进外壳
    private final java.util.HashSet<String> browserExempt = new java.util.HashSet<>();
    // B 站外壳总开关（页面电视图标控制）：关时 B 站链接走原生网页通道，不转外壳
    private volatile boolean biliShellEnabled = true;
    private static final String EXTRACT_JS = "(function(){try{var t=(document.body&&document.body.innerText)||'';return JSON.stringify({title:document.title||'',url:location.href,text:t.slice(0,15000)})}catch(e){return JSON.stringify({title:'',url:location.href,text:''})}})()";

    // 原生 PDF 渲染（PdfRenderer）：JS 把 PDF 字节经桥分块传来存私有目录，
    // 页面图经 shouldInterceptRequest 以 /pdfimg/<docId>/<idx>?w= 提供，磁盘缓存。
    private final Object pdfLock = new Object();
    private android.graphics.pdf.PdfRenderer pdfRenderer;
    private android.os.ParcelFileDescriptor pdfFd;
    private String pdfRendererDocId;
    private final Map<String, java.io.FileOutputStream> pdfUploads = new HashMap<>();
    // PPTX 转换（v0.36.0）：JS 分块暂存 + 转换任务的取消标记
    private final Map<String, java.io.FileOutputStream> stageUploads = new HashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> pptxJobs = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> docJobs = new java.util.concurrent.ConcurrentHashMap<>();
    private int pdfRenderCount = 0;
    private NativeInkView nativeInkView;
    private volatile android.graphics.Bitmap pickerBmp;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 系统返回（边缘手势/预测性返回）：先问页面要不要处理（关弹窗/回文件库），
        // 页面说不处理才退出。API 33+ 注册回调；以下走 onBackPressed。
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    () -> handleBack());
        }
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.File f = new java.io.File(getFilesDir(), "crash.txt");
                java.io.FileWriter w = new java.io.FileWriter(f);
                w.write(android.util.Log.getStackTraceString(e));
                w.close();
            } catch (Exception ignored) {}
            System.exit(2);
        });
        try {
            // 上次崩溃记录先展示出来
            java.io.File crashFile = new java.io.File(getFilesDir(), "crash.txt");
            if (crashFile.exists()) {
                String trace = new String(java.nio.file.Files.readAllBytes(crashFile.toPath()));
                crashFile.delete();
                android.widget.TextView tv = new android.widget.TextView(this);
                tv.setText("上次启动崩溃记录（请截图发给 Muse）：\n\n" + trace);
                tv.setTextSize(11);
                setContentView(new android.widget.ScrollView(this) {{ addView(tv); }});
                return;
            }
            startApp();
            try { tpStartServer(); } catch (Throwable ignored) {}
            handleIncomingIntent(getIntent());
        } catch (Throwable e) {
            android.widget.TextView tv = new android.widget.TextView(this);
            tv.setText("启动出错（请截图发给 Muse）：\n\n" + android.util.Log.getStackTraceString(e));
            tv.setTextSize(11);
            try { setContentView(new android.widget.ScrollView(this) {{ addView(tv); }}); } catch (Throwable ignored) {}
        }
    }

    private void startApp() {
        webView = new WebView(this);
        density = getResources().getDisplayMetrics().density;
        android.widget.FrameLayout rootLayout = new android.widget.FrameLayout(this);
        rootLayout.addView(webView, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        nativeInkView = new NativeInkView(this);
        rootLayout.addView(nativeInkView, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        browserBox = new android.widget.FrameLayout(this);
        browserBox.setVisibility(android.view.View.GONE);
        rootLayout.addView(browserBox, new android.widget.FrameLayout.LayoutParams(10, 10));
        browserFullBox = new android.widget.FrameLayout(this);
        browserFullBox.setVisibility(android.view.View.GONE);
        browserFullBox.setBackgroundColor(android.graphics.Color.BLACK);
        rootLayout.addView(browserFullBox, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(rootLayout);
        enterImmersive();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && HOST.equals(uri.getHost())) {
                    String path = uri.getPath();
                    if (path == null || path.equals("/")) path = "/index.html";
                    if (path.startsWith("/pdfimg/")) {
                        String[] seg = path.split("/");
                        java.io.File jpg = null;
                        if (seg.length >= 4) {
                            int w = 1600; int band = -1;
                            String q = uri.getQuery();
                            if (q != null) {
                                for (String kv : q.split("&")) {
                                    String[] p = kv.split("=", 2);
                                    if (p.length == 2 && p[0].equals("w")) {
                                        try { w = Integer.parseInt(p[1]); } catch (Exception ignored) {}
                                    }
                                    if (p.length == 2 && p[0].equals("b")) {
                                        try { band = Integer.parseInt(p[1]); } catch (Exception ignored) {}
                                    }
                                }
                            }
                            try { jpg = renderPdfPageCached(seg[2], Integer.parseInt(seg[3]), w, band); }
                            catch (Exception ignored) {}
                        }
                        if (jpg != null) {
                            try {
                                return new WebResourceResponse("image/jpeg", null,
                                        new java.io.FileInputStream(jpg));
                            } catch (IOException ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/workimg/")) {
                        if (hasWorkPermission()) {
                            try {
                                String rawRel = java.net.URLDecoder.decode(path.substring("/workimg/".length()), "UTF-8");
                                java.io.File f = workResolve(rawRel);
                                if (f != null && !f.isFile()) {
                                    String[] exts = new String[]{ ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg" };
                                    for (String ex : exts) {
                                        java.io.File cand = workResolve(rawRel + ex);
                                        if (cand != null && cand.isFile()) { f = cand; break; }
                                    }
                                }
                                if (f != null && f.isFile()) {
                                    String ln = f.getName().toLowerCase();
                                    String mime = ln.endsWith(".png") ? "image/png"
                                            : ln.endsWith(".webp") ? "image/webp"
                                            : ln.endsWith(".gif") ? "image/gif"
                                            : ln.endsWith(".svg") ? "image/svg+xml" : "image/jpeg";
                                    return new WebResourceResponse(mime, null, new java.io.FileInputStream(f));
                                }
                            } catch (Throwable ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/proxy/")) {
                        // B 站外壳的媒体代理：token 换真实地址，带 Referer 转发（含 Range 分段）
                        String token = path.substring("/proxy/".length());
                        WebResourceResponse r = streamProxy(token, request);
                        if (r != null) return r;
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/pluginfile/")) {
                        // 插件文件区（files/plugins/<id>/…），规范化后校验仍在区内防穿越
                        String rest = path.substring("/pluginfile/".length());
                        java.io.File base = new java.io.File(getFilesDir(), "plugins");
                        java.io.File f = new java.io.File(base, rest);
                        try {
                            String baseCanon = base.getCanonicalPath();
                            String prefix = baseCanon.endsWith(java.io.File.separator) ? baseCanon : baseCanon + java.io.File.separator;
                            if (f.exists() && f.isFile() && f.getCanonicalPath().startsWith(prefix)) {
                                return new WebResourceResponse(mimeFor(f.getName()), null, new java.io.FileInputStream(f));
                            }
                        } catch (IOException ignored) {}
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/convpdf/")) {
                        // 转换产物取回：JS 把原生生成的 PDF 抄一份进 IndexedDB 存档
                        String did = path.substring("/convpdf/".length());
                        java.io.File f = pdfFile(did);
                        if (f.exists() && f.isFile()) {
                            try {
                                return new WebResourceResponse("application/pdf", null,
                                        new java.io.FileInputStream(f));
                            } catch (IOException ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/docmd/")) {
                        // Word 转换产物取回：JS 把原生生成的 Markdown 取回建档
                        String did = path.substring("/docmd/".length());
                        java.io.File f = docMdFile(did);
                        if (f.exists() && f.isFile()) {
                            try {
                                return new WebResourceResponse("text/markdown", "UTF-8",
                                        new java.io.FileInputStream(f));
                            } catch (IOException ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/dochtml/")) {
                        // Word 保版式产物取回：JS 取回 HTML 长页片段铺进页面内容层
                        String did = path.substring("/dochtml/".length());
                        java.io.File f = docHtmlFile(did);
                        if (f.exists() && f.isFile()) {
                            try {
                                return new WebResourceResponse("text/html", "UTF-8",
                                        new java.io.FileInputStream(f));
                            } catch (IOException ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/docimg/")) {
                        // Word 内嵌图片：只认 docimg/<docId>/<直接子文件>，防路径穿越
                        String rest = path.substring("/docimg/".length());
                        int slash = rest.indexOf('/');
                        if (slash > 0) {
                            java.io.File dir = docImgDir(rest.substring(0, slash));
                            java.io.File f = new java.io.File(dir, rest.substring(slash + 1));
                            if (f.exists() && f.isFile() && dir.equals(f.getParentFile())) {
                                try {
                                    return new WebResourceResponse(mimeFor(f.getName()), null,
                                            new java.io.FileInputStream(f));
                                } catch (IOException ignored) {}
                            }
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/inbox/")) {
                        // 分享导入的字节：disk 名由壳生成（时间戳+扩展名），只认直接子文件防穿越
                        String fn = path.substring("/inbox/".length());
                        java.io.File dir = new java.io.File(getFilesDir(), "inbox");
                        java.io.File f = new java.io.File(dir, fn);
                        if (f.exists() && dir.equals(f.getParentFile())) {
                            try {
                                return new WebResourceResponse(mimeFor(fn), null,
                                        new java.io.FileInputStream(f));
                            } catch (IOException ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    if (path.startsWith("/scan/")) {
                        // 文件夹扫描导入的暂存字节：JS 逐个取回导入，只认直接子文件防穿越
                        String fn = path.substring("/scan/".length());
                        java.io.File dir = new java.io.File(getFilesDir(), "scanstage");
                        java.io.File f = new java.io.File(dir, fn);
                        if (f.exists() && dir.equals(f.getParentFile())) {
                            try {
                                return new WebResourceResponse("application/octet-stream", null,
                                        new java.io.FileInputStream(f));
                            } catch (IOException ignored) {}
                        }
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    String assetPath = "www" + path;
                    try {
                        InputStream in = getAssets().open(assetPath);
                        return new WebResourceResponse(mimeFor(assetPath), "UTF-8", in);
                    } catch (IOException e) {
                        // 404：返回空响应，避免 null 数据流让 WebView 内部抛异常
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                return showFileChooser(callback, params);
            }

            @Override
            public void onShowCustomView(android.view.View view, CustomViewCallback callback) {
                showBrowserCustomView(view, callback, true);
            }

            @Override
            public void onHideCustomView() {
                hideBrowserCustomView();
            }
        });

        // 网络桥（NetBridge，v0.11.0）：替页面带浏览器头抓接口（绕 CORS/Referer），并登记媒体代理 token
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public void fetch(final int id, final String url, final String cookie) {
                new Thread(() -> {
                    org.json.JSONObject env = new org.json.JSONObject();
                    java.net.HttpURLConnection c = null;
                    try {
                        c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                        c.setConnectTimeout(12000);
                        c.setReadTimeout(15000);
                        c.setRequestProperty("User-Agent", DESKTOP_UA);
                        c.setRequestProperty("Referer", "https://www.bilibili.com/");
                        if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
                        int code = c.getResponseCode();
                        String body = "";
                        try (java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream()) {
                            if (in != null) {
                                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[16384];
                                int n; int total = 0;
                                while ((n = in.read(buf)) > 0) {
                                    total += n;
                                    if (total > 3 * 1024 * 1024) break;
                                    baos.write(buf, 0, n);
                                }
                                body = new String(baos.toByteArray(), "UTF-8");
                            }
                        }
                        env.put("ok", true);
                        env.put("status", code);
                        env.put("finalUrl", c.getURL().toString());
                        env.put("body", body);
                    } catch (Throwable e) {
                        try { env.put("ok", false); env.put("error", String.valueOf(e)); } catch (Throwable ignored) {}
                    } finally {
                        if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
                    }
                    final String js = "window.__netResult&&window.__netResult(" + id + "," + env.toString() + ")";
                    if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                }).start();
            }

            @android.webkit.JavascriptInterface
            public String proxyRegister(final String url) {
                String token = String.valueOf(proxySeq.incrementAndGet());
                if (url != null) proxyMap.put(token, url);
                return token;
            }
        }, "NetBridge");

        // Telepic 双机传图桥（v0.31.0）
        registerTelepicBridge();

        // 内置浏览器控制桥（BrowserBridge）：页面开/关标签、定位浏览器视图、导航、抽正文、截图
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public void show(final String rectJson) {
                runOnUiThread(() -> {
                    try {
                        org.json.JSONObject r = new org.json.JSONObject(rectJson);
                        browserShow((float) r.getDouble("x"), (float) r.getDouble("y"),
                                (float) r.getDouble("w"), (float) r.getDouble("h"));
                    } catch (Throwable ignored) {}
                });
            }

            @android.webkit.JavascriptInterface
            public void hide() {
                runOnUiThread(() -> {
                    browserVisible = false;
                    if (browserCustomView != null && !fsFromMain) hideBrowserCustomView();
                    if (browserCustomView == null) browserBox.setVisibility(android.view.View.GONE);
                });
            }

            /** 主 WebView 内视频（B 站外壳）的分屏矩形（CSS px）：JS 同步 bili-view 的位置，视频全屏时只占这块 */
            @android.webkit.JavascriptInterface
            public void setVideoPane(final String rectJson) {
                runOnUiThread(() -> {
                    try {
                        if (rectJson == null || rectJson.isEmpty()) { videoPaneRect = null; return; }
                        org.json.JSONObject r = new org.json.JSONObject(rectJson);
                        videoPaneRect = new float[]{ (float) r.getDouble("x"), (float) r.getDouble("y"),
                                (float) r.getDouble("w"), (float) r.getDouble("h") };
                        if (browserCustomView != null && fsFromMain && !fsTrueFull) fsAttach();
                    } catch (Throwable ignored) {}
                });
            }

            @android.webkit.JavascriptInterface
            public int newTab(final String url) {
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                final int[] out = new int[]{-1};
                runOnUiThread(() -> { out[0] = createBrowserTab(url); latch.countDown(); });
                try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignored) {}
                return out[0];
            }

            @android.webkit.JavascriptInterface
            public void closeTab(final int id) {
                runOnUiThread(() -> {
                    if (browserActive == id && browserCustomView != null && !fsFromMain) {
                        hideBrowserCustomView();
                    }
                    WebView w = browserTabs.remove(id);
                    browserTabTitles.remove(id);
                    browserExempt.removeIf(k -> k.startsWith(id + "|"));
                    if (w != null) {
                        if (w.getParent() != null) ((android.view.ViewGroup) w.getParent()).removeView(w);
                        try { w.destroy(); } catch (Throwable ignored) {}
                    }
                    if (browserActive == id) {
                        browserActive = -1;
                        for (Integer k : browserTabs.keySet()) browserActive = k;
                        if (browserVisible) browserMount();
                    }
                    pushBrowserState();
                });
            }

            @android.webkit.JavascriptInterface
            public void setActive(final int id) {
                runOnUiThread(() -> {
                    if (!browserTabs.containsKey(id)) return;
                    browserActive = id;
                    if (browserVisible) browserMount();
                    pushBrowserState();
                });
            }

            @android.webkit.JavascriptInterface
            public void navigate(final String url) {
                runOnUiThread(() -> { WebView w = browserTabs.get(browserActive); if (w != null && url != null) w.loadUrl(url); });
            }

            @android.webkit.JavascriptInterface
            public void back() { runOnUiThread(() -> { WebView w = browserTabs.get(browserActive); if (w != null && w.canGoBack()) w.goBack(); }); }

            @android.webkit.JavascriptInterface
            public void forward() { runOnUiThread(() -> { WebView w = browserTabs.get(browserActive); if (w != null && w.canGoForward()) w.goForward(); }); }

            @android.webkit.JavascriptInterface
            public void reload() { runOnUiThread(() -> { WebView w = browserTabs.get(browserActive); if (w != null) w.reload(); }); }

            @android.webkit.JavascriptInterface
            public void setUA(final boolean desktop) {
                runOnUiThread(() -> {
                    WebView w = browserTabs.get(browserActive);
                    if (w != null) { w.getSettings().setUserAgentString(desktop ? DESKTOP_UA : null); w.reload(); }
                });
            }

            @android.webkit.JavascriptInterface
            public void extract() {
                runOnUiThread(() -> {
                    WebView w = browserTabs.get(browserActive);
                    if (w == null) return;
                    w.evaluateJavascript(EXTRACT_JS, value -> {
                        final String js = "window.__browserText&&window.__browserText(" + (value == null ? "null" : value) + ")";
                        if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                    });
                });
            }

            @android.webkit.JavascriptInterface
            public void capture() {
                runOnUiThread(() -> {
                    WebView w = browserTabs.get(browserActive);
                    if (w == null || w.getWidth() == 0 || w.getHeight() == 0) return;
                    android.graphics.Bitmap bmp = null;
                    android.graphics.Bitmap out = null;
                    try {
                        bmp = android.graphics.Bitmap.createBitmap(
                                w.getWidth(), w.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
                        w.draw(c);
                        float scale = Math.min(1f, 900f / bmp.getWidth());
                        out = scale < 1f ? android.graphics.Bitmap.createScaledBitmap(
                                bmp, Math.round(bmp.getWidth() * scale), Math.round(bmp.getHeight() * scale), true) : bmp;
                        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                        out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, baos);
                        String dataUrl = "data:image/jpeg;base64," + android.util.Base64.encodeToString(
                                baos.toByteArray(), android.util.Base64.NO_WRAP);
                        final String js = "window.__browserShot&&window.__browserShot(" + org.json.JSONObject.quote(dataUrl) + ")";
                        webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                    } catch (Throwable ignored) {
                    } finally {
                        if (out != null && out != bmp) out.recycle();
                        if (bmp != null) bmp.recycle();
                    }
                });
            }

            @android.webkit.JavascriptInterface
            public void openExternal() {
                runOnUiThread(() -> {
                    WebView w = browserTabs.get(browserActive);
                    if (w == null || w.getUrl() == null) return;
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(w.getUrl()))); } catch (Throwable ignored) {}
                });
            }

            @android.webkit.JavascriptInterface
            public void setBiliShell(final boolean on) { biliShellEnabled = on; }

            @android.webkit.JavascriptInterface
            public void setExempt(final int id, final String url, final boolean on) {
                runOnUiThread(() -> {
                    if (on) browserExempt.add(id + "|" + url);
                    else browserExempt.remove(id + "|" + url);
                });
            }

            @android.webkit.JavascriptInterface
            public void state() { runOnUiThread(() -> pushBrowserState()); }
        }, "BrowserBridge");

        // 页面导出图片的落盘桥：把 data URL 写进系统下载目录并提示
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public boolean saveImage(String dataUrl, String filename) {
                try {
                    int comma = dataUrl.indexOf(',');
                    byte[] bytes = android.util.Base64.decode(
                            dataUrl.substring(comma + 1), android.util.Base64.DEFAULT);
                    android.content.ContentValues values = new android.content.ContentValues();
                    values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, filename);
                    values.put(android.provider.MediaStore.Downloads.MIME_TYPE, "image/png");
                    if (Build.VERSION.SDK_INT >= 29) {
                        values.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                                android.os.Environment.DIRECTORY_DOWNLOADS);
                    }
                    android.net.Uri uri = getContentResolver().insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) return false;
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) return false;
                        out.write(bytes);
                    }
                    helixToast("图片已存到下载目录");
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }

            /** 整本导出（图片页组装）：JS 逐页合成 JPEG → 这里组装成 PDF 存下载目录。 */
            @android.webkit.JavascriptInterface
            public boolean exportPdfStart(String filename) {
                try {
                    if (pdfExportDoc != null) { try { pdfExportDoc.close(); } catch (Exception ignored) {} }
                    pdfExportDoc = new android.graphics.pdf.PdfDocument();
                    pdfExportName = filename; pdfExportPages = 0;
                    return true;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean exportPdfAddPage(String dataUrl, int w, int h) {
                if (pdfExportDoc == null || w <= 0 || h <= 0) return false;
                android.graphics.Bitmap bm = null;
                try {
                    int comma = dataUrl.indexOf(',');
                    byte[] bytes = android.util.Base64.decode(
                            dataUrl.substring(comma + 1), android.util.Base64.DEFAULT);
                    bm = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (bm == null) return false;
                    android.graphics.pdf.PdfDocument.PageInfo info =
                            new android.graphics.pdf.PdfDocument.PageInfo.Builder(w, h, pdfExportPages).create();
                    android.graphics.pdf.PdfDocument.Page page = pdfExportDoc.startPage(info);
                    android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
                    page.getCanvas().drawBitmap(bm, null, new android.graphics.RectF(0, 0, w, h), p);
                    pdfExportDoc.finishPage(page);
                    pdfExportPages++;
                    return true;
                } catch (Exception e) { return false; }
                finally { if (bm != null) bm.recycle(); }
            }

            @android.webkit.JavascriptInterface
            public boolean exportPdfFinish() {
                if (pdfExportDoc == null) return false;
                try {
                    /* 先写内部临时文件，再分发两处：Downloads（原有行为）与
                       files/exports 留存一份供 Library 的 File export 页签分享（v0.38.1）。
                       PdfDocument 多次 writeTo 不可靠，故只写一次再拷字节。 */
                    java.io.File dir = new java.io.File(getFilesDir(), "exports");
                    if (!dir.exists()) dir.mkdirs();
                    String safeName = (pdfExportName == null ? "export.pdf" : pdfExportName)
                            .replaceAll("[\\\\/:*?\"<>|]", "_");
                    java.io.File tmp = new java.io.File(dir, ".tmp-" + safeName);
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                        pdfExportDoc.writeTo(fos);
                    }
                    java.io.File kept = new java.io.File(dir, safeName);
                    if (!tmp.renameTo(kept)) {
                        try (java.io.InputStream cin = new java.io.FileInputStream(tmp);
                             java.io.FileOutputStream cout = new java.io.FileOutputStream(kept)) {
                            byte[] buf = new byte[65536]; int rn;
                            while ((rn = cin.read(buf)) > 0) cout.write(buf, 0, rn);
                        } finally {
                            tmp.delete();
                        }
                    }
                    android.content.ContentValues values = new android.content.ContentValues();
                    values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, pdfExportName);
                    values.put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/pdf");
                    if (Build.VERSION.SDK_INT >= 29) {
                        values.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                                android.os.Environment.DIRECTORY_DOWNLOADS);
                    }
                    android.net.Uri uri = getContentResolver().insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) return false;
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(uri);
                         java.io.InputStream in = new java.io.FileInputStream(kept)) {
                        if (out == null) return false;
                        byte[] buf = new byte[65536]; int rn;
                        while ((rn = in.read(buf)) > 0) out.write(buf, 0, rn);
                    }
                    helixToast("PDF 已存到下载目录");
                    return true;
                } catch (Exception e) { return false; }
                finally {
                    try { pdfExportDoc.close(); } catch (Exception ignored) {}
                    pdfExportDoc = null;
                }
            }

            /** Library 的 File export 页签：列出留存的导出文件（新→旧） */
            @android.webkit.JavascriptInterface
            public String listExports() {
                try {
                    java.io.File dir = new java.io.File(getFilesDir(), "exports");
                    java.io.File[] fs = dir.listFiles();
                    org.json.JSONArray arr = new org.json.JSONArray();
                    if (fs != null) {
                        java.util.Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                        for (java.io.File f : fs) {
                            if (!f.isFile() || f.getName().startsWith(".tmp-")) continue;
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("name", f.getName());
                            o.put("size", f.length());
                            o.put("ts", f.lastModified());
                            arr.put(o);
                        }
                    }
                    return arr.toString();
                } catch (Exception e) { return "[]"; }
            }

            /* 把留存的导出文件经系统分享面板发送（v0.38.2 改通道）：优先分享 Downloads
               里的 MediaStore 副本——公共媒体库 URI 不依赖自研 Provider，微信等应用
               读取最稳（v0.38.1 走 Provider URI 时对方应用报「文件不存在」）。
               Downloads 副本被删则从留存件重新写入 MediaStore 再分享；都失败才回退
               Provider URI。返回本次通道（mediastore/inserted/provider/missing）供诊断。 */
            @android.webkit.JavascriptInterface
            public String shareExport(final String name) {
                try {
                    String base = new java.io.File(name == null ? "" : name).getName();
                    final java.io.File f = new java.io.File(new java.io.File(getFilesDir(), "exports"), base);
                    if (!f.exists() || !f.isFile()) return "missing";
                    final String mime = base.endsWith(".pdf") ? "application/pdf"
                            : base.endsWith(".png") ? "image/png"
                            : base.endsWith(".docx") ? "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                            : base.endsWith(".doc") ? "application/msword"
                            : (base.endsWith(".jpg") || base.endsWith(".jpeg")) ? "image/jpeg" : "application/octet-stream";
                    android.net.Uri uri = findDownloadsUri(base);
                    String via = "mediastore";
                    if (uri == null) { uri = insertDownloadsCopy(f, base, mime); via = "inserted"; }
                    if (uri == null) { uri = TpFileProvider.uriForExport(f.getName()); via = "provider"; }
                    final android.net.Uri shareUri = uri;
                    runOnUiThread(() -> {
                        try {
                            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
                            it.setType(mime);
                            it.putExtra(android.content.Intent.EXTRA_STREAM, shareUri);
                            it.setClipData(android.content.ClipData.newRawUri("export", shareUri));
                            it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(android.content.Intent.createChooser(it, "Share file"));
                        } catch (Exception ignored) {}
                    });
                    return via;
                } catch (Exception e) { return "error"; }
            }

            /* 生成 .txt 诊断文件并直接拉起系统分享面板，不占用用户剪贴板（v1.8.167） */
            @android.webkit.JavascriptInterface
            public String shareTextFile(final String name, final String content) {
                try {
                    String base = new java.io.File(name == null || name.isEmpty() ? "helix-diag.txt" : name).getName();
                    if (!base.endsWith(".txt")) base = base + ".txt";
                    java.io.File dir = new java.io.File(getFilesDir(), "exports");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File f = new java.io.File(dir, base);
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
                        fos.write((content == null ? "" : content).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    android.net.Uri uri = insertDownloadsCopy(f, base, "text/plain");
                    String via = "inserted";
                    if (uri == null) { uri = TpFileProvider.uriForExport(f.getName()); via = "provider"; }
                    final android.net.Uri shareUri = uri;
                    runOnUiThread(() -> {
                        try {
                            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
                            it.setType("text/plain");
                            it.putExtra(android.content.Intent.EXTRA_STREAM, shareUri);
                            it.setClipData(android.content.ClipData.newRawUri("diag", shareUri));
                            it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(android.content.Intent.createChooser(it, "Share diagnostics"));
                        } catch (Exception ignored) {}
                    });
                    return via;
                } catch (Exception e) { return "error"; }
            }

            private android.net.Uri findDownloadsUri(String displayName) {
                if (android.os.Build.VERSION.SDK_INT < 29) return null;
                try {
                    android.database.Cursor c = getContentResolver().query(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            new String[]{ android.provider.BaseColumns._ID },
                            android.provider.MediaStore.Downloads.DISPLAY_NAME + "=?",
                            new String[]{ displayName }, android.provider.BaseColumns._ID + " DESC");
                    if (c == null) return null;
                    android.net.Uri out = null;
                    if (c.moveToFirst()) out = android.content.ContentUris.withAppendedId(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
                    c.close();
                    return out;
                } catch (Exception e) { return null; }
            }

            private android.net.Uri insertDownloadsCopy(java.io.File f, String displayName, String mime) {
                if (android.os.Build.VERSION.SDK_INT < 29) return null;
                try {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, displayName);
                    v.put(android.provider.MediaStore.Downloads.MIME_TYPE, mime);
                    v.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS);
                    v.put(android.provider.MediaStore.Downloads.IS_PENDING, 1);
                    android.net.Uri uri = getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return null;
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) { getContentResolver().delete(uri, null, null); return null; }
                        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                            byte[] buf = new byte[65536]; int rn;
                            while ((rn = in.read(buf)) > 0) out.write(buf, 0, rn);
                        }
                    }
                    v.clear();
                    v.put(android.provider.MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(uri, v, null, null);
                    return uri;
                } catch (Exception e) { return null; }
            }

            @android.webkit.JavascriptInterface
            public void exportPdfAbort() {
                if (pdfExportDoc != null) {
                    try { pdfExportDoc.close(); } catch (Exception ignored) {}
                    pdfExportDoc = null;
                }
            }

            /** 文件夹扫描导入：拉起系统选夹（SAF 整树授权）。结果经 onActivityResult 遍历后回调 __onScanTree。 */
            @android.webkit.JavascriptInterface
            public void pickScanFolder() {
                runOnUiThread(() -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        startActivityForResult(i, SCAN_TREE_REQUEST);
                    } catch (Throwable ignored) {}
                });
            }

            /** 把扫描树里的一个文件抄进 files/scanstage，返回 disk 名（JS 经 /scan/<disk> 取回）；失败返回空串。 */
            @android.webkit.JavascriptInterface
            public String stageScanFile(final String docId) {
                try {
                    android.net.Uri tree = scanTreeUri;
                    if (tree == null || docId == null) return "";
                    android.net.Uri docUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, docId);
                    java.io.InputStream in = getContentResolver().openInputStream(docUri);
                    if (in == null) return "";
                    java.io.File dir = new java.io.File(getFilesDir(), "scanstage");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File out = new java.io.File(dir, "s" + System.nanoTime() + ".bin");
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    in.close(); fos.close();
                    return out.getName();
                } catch (Throwable e) { return ""; }
            }

            /** 扫描导入收尾：清掉暂存目录。 */
            @android.webkit.JavascriptInterface
            public void clearScanStage() {
                try {
                    java.io.File dir = new java.io.File(getFilesDir(), "scanstage");
                    java.io.File[] fs = dir.listFiles();
                    if (fs != null) for (java.io.File f : fs) f.delete();
                } catch (Throwable ignored) {}
            }

            /** 冷启动时把攒下的分享导入清单（JSON 数组字符串）交给页面并清空。 */
            @android.webkit.JavascriptInterface
            public String takeSharedImports() {
                synchronized (pendingShared) {
                    if (pendingShared.isEmpty()) return "[]";
                    String s = "[" + String.join(",", pendingShared) + "]";
                    pendingShared.clear();
                    return s;
                }
            }

            @android.webkit.JavascriptInterface
            public boolean pdfHas(String docId) {
                java.io.File f = pdfFile(docId);
                return f.exists() && f.length() > 100;
            }

            @android.webkit.JavascriptInterface
            public boolean pdfBegin(String docId) {
                try {
                    java.io.File tmp = pdfTmpFile(docId);
                    tmp.getParentFile().mkdirs();
                    pdfUploads.put(docId, new java.io.FileOutputStream(tmp));
                    return true;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean pdfChunk(String docId, String b64) {
                try {
                    java.io.FileOutputStream out = pdfUploads.get(docId);
                    if (out == null) return false;
                    out.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
                    return true;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean pdfEnd(String docId) {
                try {
                    java.io.FileOutputStream out = pdfUploads.remove(docId);
                    if (out == null) return false;
                    out.close();
                    synchronized (pdfLock) {
                        if (docId.equals(pdfRendererDocId)) closePdfRendererLocked();
                    }
                    java.io.File tmp = pdfTmpFile(docId);
                    java.io.File dst = pdfFile(docId);
                    if (dst.exists()) dst.delete();
                    if (!tmp.renameTo(dst)) return false;
                    deleteDir(pdfCacheDir(docId));
                    return dst.length() > 100;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public void pdfAbort(String docId) {
                try {
                    java.io.FileOutputStream out = pdfUploads.remove(docId);
                    if (out != null) out.close();
                    pdfTmpFile(docId).delete();
                } catch (Exception ignored) {}
            }

            @android.webkit.JavascriptInterface
            public void pdfRemove(String docId) {
                synchronized (pdfLock) {
                    if (docId.equals(pdfRendererDocId)) closePdfRendererLocked();
                }
                pdfFile(docId).delete();
                pdfTmpFile(docId).delete();
                deleteDir(pdfCacheDir(docId));
            }

            /* ---- 文件转换暂存（v0.36.0）：任意待转换文件经桥分块落 files/stage/<key>.bin ---- */
            @android.webkit.JavascriptInterface
            public boolean stageBegin(String key) {
                try {
                    java.io.File f = stageFile(key);
                    f.getParentFile().mkdirs();
                    stageUploads.put(key, new java.io.FileOutputStream(f));
                    return true;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean stageChunk(String key, String b64) {
                try {
                    java.io.FileOutputStream out = stageUploads.get(key);
                    if (out == null) return false;
                    out.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
                    return true;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean stageEnd(String key) {
                try {
                    java.io.FileOutputStream out = stageUploads.remove(key);
                    if (out == null) return false;
                    out.close();
                    return stageFile(key).length() > 0;
                } catch (Exception e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public void stageAbort(String key) {
                try {
                    java.io.FileOutputStream out = stageUploads.remove(key);
                    if (out != null) out.close();
                    stageFile(key).delete();
                } catch (Exception ignored) {}
            }

            /* ---- PPTX → PDF 转换（v0.36.0）：原生引擎在后台线程跑，进度经 __pptxEvt 回 JS ---- */
            @android.webkit.JavascriptInterface
            public boolean pptxConvert(final String docId) {
                if (pptxJobs.containsKey(docId)) return false;
                final java.util.concurrent.atomic.AtomicBoolean cancel =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                pptxJobs.put(docId, cancel);
                new Thread(() -> {
                    org.json.JSONObject rep = null;
                    try {
                        final java.io.File staged = stageFile(docId);
                        if (!staged.exists()) throw new Exception("staged file missing");
                        rep = PptxRender.convert(staged, pdfFile(docId),
                                (done, total) -> pptxEvt(docId, "progress", done, total, null),
                                cancel);
                        staged.delete();
                    } catch (Exception e) {
                        rep = new org.json.JSONObject();
                        try { rep.put("ok", false); rep.put("error", String.valueOf(e.getMessage())); }
                        catch (Exception ignored) {}
                    } finally {
                        pptxJobs.remove(docId);
                    }
                    pptxEvt(docId, "done", 0, 0, rep != null ? rep.toString() : null);
                }, "pptx-convert").start();
                return true;
            }

            @android.webkit.JavascriptInterface
            public void pptxAbort(String docId) {
                java.util.concurrent.atomic.AtomicBoolean c = pptxJobs.get(docId);
                if (c != null) c.set(true);
            }

            /* ---- Word → Markdown 转换（v0.42.0）：DocEngine 在后台线程跑，完成经 __docEvt 回 JS ---- */
            @android.webkit.JavascriptInterface
            public boolean docConvert(final String docId) {
                if (docJobs.containsKey(docId)) return false;
                final java.util.concurrent.atomic.AtomicBoolean cancel =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                docJobs.put(docId, cancel);
                new Thread(() -> {
                    org.json.JSONObject rep;
                    try {
                        final java.io.File staged = stageFile(docId);
                        if (!staged.exists()) throw new Exception("staged file missing");
                        rep = DocEngine.convert(staged, docMdFile(docId), cancel);
                        staged.delete();
                    } catch (Exception e) {
                        rep = new org.json.JSONObject();
                        try { rep.put("ok", false); rep.put("error", String.valueOf(e.getMessage())); }
                        catch (Exception ignored) {}
                    } finally {
                        docJobs.remove(docId);
                    }
                    docEvt(docId, rep.toString());
                }, "doc-convert").start();
                return true;
            }

            @android.webkit.JavascriptInterface
            public void docAbort(String docId) {
                java.util.concurrent.atomic.AtomicBoolean c = docJobs.get(docId);
                if (c != null) c.set(true);
            }

            /* ---- Word 保版式转换（v0.43.0）：DocEngine.convertFaithful —— 原文件留底到
               docorig、HTML 长页写 dochtml、图片抽到 docimg、文字版 MD 写 docmd，
               完成同样经 __docEvt 回 JS（report.mode = "layout"） ---- */
            @android.webkit.JavascriptInterface
            public boolean docHtmlConvert(final String docId) {
                if (docJobs.containsKey(docId)) return false;
                final java.util.concurrent.atomic.AtomicBoolean cancel =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                docJobs.put(docId, cancel);
                new Thread(() -> {
                    org.json.JSONObject rep;
                    try {
                        final java.io.File staged = stageFile(docId);
                        if (!staged.exists()) throw new Exception("staged file missing");
                        // 按文件头嗅探分流（不看后缀）：PK = 真 .docx；OLE = 真 .doc（二进制引擎）
                        int h0 = -1, h1 = -1;
                        try (java.io.FileInputStream hin = new java.io.FileInputStream(staged)) {
                            h0 = hin.read(); h1 = hin.read();
                        }
                        if (h0 == 0xD0 && h1 == 0xCF) {
                            rep = DocEngine.convertDocFaithful(staged, docHtmlFile(docId), docMdFile(docId),
                                    docImgDir(docId), docOrigFileDoc(docId),
                                    "https://notes.local/docimg/" + docId + "/", cancel);
                        } else {
                            rep = DocEngine.convertFaithful(staged, docHtmlFile(docId), docMdFile(docId),
                                    docImgDir(docId), docOrigFile(docId),
                                    "https://notes.local/docimg/" + docId + "/", cancel);
                        }
                        staged.delete();
                    } catch (Exception e) {
                        rep = new org.json.JSONObject();
                        try { rep.put("ok", false); rep.put("error", String.valueOf(e.getMessage())); }
                        catch (Exception ignored) {}
                    } finally {
                        docJobs.remove(docId);
                    }
                    docEvt(docId, rep.toString());
                }, "doc-html-convert").start();
                return true;
            }

            /* ---- 导出无笔记原 Word（v0.43.0）：留底件 → files/exports 留存 + Downloads 副本 ---- */
            @android.webkit.JavascriptInterface
            public boolean docExportOriginal(String docId, String filename) {
                try {
                    java.io.File orig = docOrigFile(docId);
                    boolean isDoc = false;
                    if (!orig.exists() || !orig.isFile()) {
                        orig = docOrigFileDoc(docId);
                        isDoc = true;
                    }
                    if (!orig.exists() || !orig.isFile()) return false;
                    String safeName = (filename == null || filename.trim().isEmpty()
                            ? (isDoc ? "document.doc" : "document.docx") : filename)
                            .replaceAll("[\\\\/:*?\"<>|]", "_");
                    String lowName = safeName.toLowerCase();
                    if (!lowName.endsWith(".docx") && !lowName.endsWith(".doc")) safeName += isDoc ? ".doc" : ".docx";
                    java.io.File dir = new java.io.File(getFilesDir(), "exports");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File kept = new java.io.File(dir, safeName);
                    try (java.io.InputStream in = new java.io.FileInputStream(orig);
                         java.io.FileOutputStream out = new java.io.FileOutputStream(kept)) {
                        byte[] buf = new byte[65536]; int rn;
                        while ((rn = in.read(buf)) > 0) out.write(buf, 0, rn);
                    }
                    android.net.Uri uri = insertDownloadsCopy(kept, safeName,
                            safeName.toLowerCase().endsWith(".doc") ? "application/msword"
                                    : "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
                    final boolean toDl = uri != null;
                    helixToast(toDl ? "Word 已存到下载目录" : "Word 已留存到 Library → File export");
                    return true;
                } catch (Exception e) { return false; }
            }

            /* ---- 删除 docx 文档时清掉原生侧留底/HTML/图片/MD（v0.43.0） ---- */
            @android.webkit.JavascriptInterface
            public void docRemove(String docId) {
                try {
                    docOrigFile(docId).delete();
                    docOrigFileDoc(docId).delete();
                    docHtmlFile(docId).delete();
                    docMdFile(docId).delete();
                    deleteDir(docImgDir(docId));
                } catch (Exception ignored) {}
            }

            /* ---- 控件标记器（v1.8.45，v1.8.48 改 PixelCopy）：按 CSS 矩形裁图存 Pictures/HelixMarks。
               原 WebView.draw 截不到开了合成图层的轮盘/扇（只剩底层页面），PixelCopy 截窗口合成画面，所见即所得 ---- */
            @android.webkit.JavascriptInterface
            public void markCapture(final String json) {
                runOnUiThread(() -> {
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(json);
                        final String mid = o.optString("id", "mark");
                        pixelCrop(o, crop -> {
                            if (crop == null) { markSavedJs(mid, false, ""); return; }
                            String fname = mid + ".png";
                            android.content.ContentValues values = new android.content.ContentValues();
                            values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, fname);
                            values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
                            if (Build.VERSION.SDK_INT >= 29) {
                                values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                                        android.os.Environment.DIRECTORY_PICTURES + "/HelixMarks");
                            }
                            android.net.Uri uri = getContentResolver().insert(
                                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                            boolean ok = false; String path = "";
                            try {
                                if (uri != null) {
                                    try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                                        if (out != null) { crop.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out); ok = true; path = "Pictures/HelixMarks/" + fname; }
                                    }
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                crop.recycle();
                            }
                            markSavedJs(mid, ok, path);
                        });
                    } catch (Throwable ignored) {}
                });
            }

            private void markSavedJs(String mid, boolean ok, String path) {
                final String js = "window.__markSaved&&window.__markSaved(" + org.json.JSONObject.quote(mid) + "," + ok + "," + org.json.JSONObject.quote(path) + ")";
                webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
            }

            private void setCapSrc(String s) {
                webView.post(() -> { try { webView.evaluateJavascript("window.__capSrc=" + org.json.JSONObject.quote(s), null); } catch (Throwable ignored) {} });
            }

            /* 窗口合成画面按 CSS 矩形裁图：PixelCopy（API 28+）优先，失败回退 WebView.draw */
            private void pixelCrop(org.json.JSONObject o, java.util.function.Consumer<android.graphics.Bitmap> done) {
                try {
                    android.view.Window win = getWindow();
                    if (Build.VERSION.SDK_INT < 28 || win == null) { setCapSrc("draw"); done.accept(drawCrop(o)); return; }
                    double dpr = o.optDouble("dpr", 1);
                    int[] loc = new int[2];
                    webView.getLocationInWindow(loc);
                    int sx = loc[0] + (int) Math.round(o.optDouble("x") * dpr);
                    int sy = loc[1] + (int) Math.round(o.optDouble("y") * dpr);
                    int sw = (int) Math.round(o.optDouble("w") * dpr);
                    int sh = (int) Math.round(o.optDouble("h") * dpr);
                    int ww = win.getDecorView() != null ? win.getDecorView().getWidth() : webView.getWidth() + loc[0];
                    int wh = win.getDecorView() != null ? win.getDecorView().getHeight() : webView.getHeight() + loc[1];
                    sx = Math.max(0, Math.min(sx, ww - 1));
                    sy = Math.max(0, Math.min(sy, wh - 1));
                    sw = Math.min(sw, ww - sx);
                    sh = Math.min(sh, wh - sy);
                    if (sw <= 0 || sh <= 0) { setCapSrc("draw"); done.accept(drawCrop(o)); return; }
                    final android.graphics.Bitmap dest = android.graphics.Bitmap.createBitmap(sw, sh, android.graphics.Bitmap.Config.ARGB_8888);
                    android.graphics.Rect src = new android.graphics.Rect(sx, sy, sx + sw, sy + sh);
                    android.view.PixelCopy.request(win, src, dest, res -> {
                        if (res == android.view.PixelCopy.SUCCESS) { setCapSrc("pixel"); done.accept(dest); }
                        else { dest.recycle(); setCapSrc("draw"); done.accept(drawCrop(o)); }
                    }, new android.os.Handler(android.os.Looper.getMainLooper()));
                } catch (Throwable t) { setCapSrc("draw"); done.accept(drawCrop(o)); }
            }

            private android.graphics.Bitmap drawCrop(org.json.JSONObject o) {
                try {
                    double dpr = o.optDouble("dpr", 1);
                    int x = (int) Math.round(o.optDouble("x") * dpr);
                    int y = (int) Math.round(o.optDouble("y") * dpr);
                    int w = (int) Math.round(o.optDouble("w") * dpr);
                    int h = (int) Math.round(o.optDouble("h") * dpr);
                    if (webView.getWidth() == 0 || w <= 0 || h <= 0) return null;
                    android.graphics.Bitmap full = android.graphics.Bitmap.createBitmap(webView.getWidth(), webView.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                    android.graphics.Canvas cv = new android.graphics.Canvas(full);
                    webView.draw(cv);
                    x = Math.max(0, Math.min(x, full.getWidth() - 1));
                    y = Math.max(0, Math.min(y, full.getHeight() - 1));
                    w = Math.min(w, full.getWidth() - x);
                    h = Math.min(h, full.getHeight() - y);
                    android.graphics.Bitmap crop = android.graphics.Bitmap.createBitmap(full, x, y, w, h);
                    full.recycle();
                    return crop;
                } catch (Throwable t) { return null; }
            }

            /* ---- 标记器预选临时裁图（v1.8.46，v1.8.48 改 PixelCopy）：裁图 → JPEG data URL 回 JS ---- */
            @android.webkit.JavascriptInterface
            public void markCaptureTemp(final String json) {
                runOnUiThread(() -> {
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(json);
                        final String mid = o.optString("id", "mark");
                        pixelCrop(o, crop -> {
                            if (crop == null) return;
                            android.graphics.Bitmap out = null;
                            try {
                                float sc = Math.min(1f, 720f / Math.max(crop.getWidth(), crop.getHeight()));
                                out = sc < 1f ? android.graphics.Bitmap.createScaledBitmap(
                                        crop, Math.max(1, Math.round(crop.getWidth() * sc)), Math.max(1, Math.round(crop.getHeight() * sc)), true) : crop;
                                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                                out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, baos);
                                String dataUrl = "data:image/jpeg;base64," + android.util.Base64.encodeToString(
                                        baos.toByteArray(), android.util.Base64.NO_WRAP);
                                final String js = "window.__markShot&&window.__markShot(" + org.json.JSONObject.quote(mid) + "," + org.json.JSONObject.quote(dataUrl) + ")";
                                if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                            } catch (Throwable ignored) {
                            } finally {
                                if (out != null && out != crop) out.recycle();
                                crop.recycle();
                            }
                        });
                    } catch (Throwable ignored) {}
                });
            }

            /* ---- 标记报告导出（v1.8.46）：HTML 文本存进 Library 的 File export 留存区 ---- */
            @android.webkit.JavascriptInterface
            public boolean saveTextExport(String filename, String content) {
                try {
                    String safe = filename.replaceAll("[\\\\/:*?\"<>|]", "_");
                    java.io.File dir = new java.io.File(getFilesDir(), "exports");
                    dir.mkdirs();
                    java.io.File f = new java.io.File(dir, safe);
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                        out.write(content.getBytes("UTF-8"));
                    }
                    helixToast("报告已存到 Library → File export");
                    return true;
                } catch (Exception e) { return false; }
            }

            /* ---- 原生低延迟书写覆盖层桥（v1.8.129，Jetpack Ink 硬件前缓冲） ---- */
            @android.webkit.JavascriptInterface
            public String inkReport() {
                android.content.pm.PackageInfo w = WebView.getCurrentWebViewPackage();
                Runtime rt = Runtime.getRuntime();
                NativeInkView v = nativeInkView;
                return "model=" + Build.MANUFACTURER + " " + Build.MODEL + " Android=" + Build.VERSION.RELEASE
                    + " WebView=" + (w == null ? "?" : w.versionName)
                    + " Hz=" + getWindowManager().getDefaultDisplay().getRefreshRate()
                    + " JavaHeapUsedMiB=" + ((rt.totalMemory() - rt.freeMemory()) >> 20)
                    + " nativeHeapAllocatedMiB=" + (android.os.Debug.getNativeHeapAllocatedSize() >> 20)
                    + "\nNative session: " + (v == null ? "unavailable" : v.diagSummary());
            }

            @android.webkit.JavascriptInterface
            public void inkCfg(final String json) {
                runOnUiThread(() -> {
                    if (nativeInkView != null) nativeInkView.applyConfig(json);
                });
            }

            @android.webkit.JavascriptInterface
            public void inkClear() {
                runOnUiThread(() -> {
                    if (nativeInkView != null) nativeInkView.clearInk();
                });
            }

            @android.webkit.JavascriptInterface
            public void inkFrameReady(final int seq) {
                runOnUiThread(() -> {
                    NativeInkView v = nativeInkView;
                    if (v == null || webView == null || !v.seqToId.containsKey(seq)) return;
                    android.webkit.WebView web = webView;
                    v.ackTimes.put(seq,android.os.SystemClock.uptimeMillis());
                    try {
                        // Ready for the next draw, not a guarantee of physical display.
                        web.postVisualStateCallback(seq, new android.webkit.WebView.VisualStateCallback() {
                            @Override public void onComplete(long requestId) {
                                if (nativeInkView != v || webView != web || !v.seqToId.containsKey(seq)) return;
                                v.ready++;
                                v.readyTimes.put(seq,android.os.SystemClock.uptimeMillis());
                                web.invalidate();
                                web.postOnAnimation(() -> web.postOnAnimation(() -> {
                                    if (nativeInkView != v || webView != web) return;
                                    if (v.compareSeq.contains(seq)) {
                                        web.postDelayed(() -> {
                                            if(nativeInkView==v && webView==web && v.seqToId.containsKey(seq)) v.clearSeq(seq);
                                        },650L);
                                    } else v.clearSeq(seq);
                                }));
                            }
                        });
                    } catch (RuntimeException ex) {
                        v.failed++;
                        web.postOnAnimation(() -> web.postOnAnimation(() -> v.clearSeq(seq)));
                    }
                });
            }

            @android.webkit.JavascriptInterface
            public void inkClearSeq(final int seq) {
                runOnUiThread(() -> {
                    if (nativeInkView != null) nativeInkView.clearSeq(seq);
                });
            }

            @android.webkit.JavascriptInterface
            public String readClipboard() {
                final String[] res = { "" };
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                runOnUiThread(() -> {
                    try {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null && cm.hasPrimaryClip()) {
                            android.content.ClipData clip = cm.getPrimaryClip();
                            if (clip != null && clip.getItemCount() > 0) {
                                CharSequence cs = clip.getItemAt(0).coerceToText(MainActivity.this);
                                if (cs != null) res[0] = cs.toString();
                            }
                        }
                    } catch (Throwable ignored) {}
                    latch.countDown();
                });
                try { latch.await(400, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                return res[0];
            }

            @android.webkit.JavascriptInterface
            public boolean writeClipboard(final String text) {
                final boolean[] ok = { false };
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                runOnUiThread(() -> {
                    try {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("color", text == null ? "" : text));
                            ok[0] = true;
                        }
                    } catch (Throwable ignored) {}
                    latch.countDown();
                });
                try { latch.await(400, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                return ok[0];
            }

            @android.webkit.JavascriptInterface
            public boolean capturePickerFrame() {
                try {
                    if (webView == null) return false;
                    final int[] dims = new int[4];
                    final java.util.concurrent.CountDownLatch locLatch = new java.util.concurrent.CountDownLatch(1);
                    runOnUiThread(() -> {
                        try {
                            int[] loc = new int[2];
                            webView.getLocationInWindow(loc);
                            dims[0] = loc[0]; dims[1] = loc[1];
                            dims[2] = webView.getWidth(); dims[3] = webView.getHeight();
                        } catch (Throwable ignored) {}
                        locLatch.countDown();
                    });
                    locLatch.await(400, java.util.concurrent.TimeUnit.MILLISECONDS);
                    int w = dims[2], h = dims[3];
                    if (w <= 0 || h <= 0) return false;
                    final android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
                    final boolean[] ok = { false };
                    if (Build.VERSION.SDK_INT >= 26) {
                        final java.util.concurrent.CountDownLatch pxLatch = new java.util.concurrent.CountDownLatch(1);
                        android.graphics.Rect src = new android.graphics.Rect(dims[0], dims[1], dims[0] + w, dims[1] + h);
                        android.os.Handler mainH = new android.os.Handler(android.os.Looper.getMainLooper());
                        runOnUiThread(() -> {
                            try {
                                android.view.PixelCopy.request(getWindow(), src, bmp, result -> {
                                    ok[0] = (result == android.view.PixelCopy.SUCCESS);
                                    pxLatch.countDown();
                                }, mainH);
                            } catch (Throwable e) {
                                pxLatch.countDown();
                            }
                        });
                        pxLatch.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                    if (!ok[0]) {
                        final java.util.concurrent.CountDownLatch drLatch = new java.util.concurrent.CountDownLatch(1);
                        runOnUiThread(() -> {
                            try {
                                android.graphics.Canvas c = new android.graphics.Canvas(bmp);
                                webView.draw(c);
                                ok[0] = true;
                            } catch (Throwable ignored) {}
                            drLatch.countDown();
                        });
                        drLatch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                    if (!ok[0]) {
                        bmp.recycle();
                        return false;
                    }
                    android.graphics.Bitmap old = pickerBmp;
                    pickerBmp = bmp;
                    if (old != null && !old.isRecycled()) {
                        try { old.recycle(); } catch (Throwable ignored) {}
                    }
                    return true;
                } catch (Throwable e) {
                    return false;
                }
            }

            @android.webkit.JavascriptInterface
            public String samplePickerPixel(final float cssX, final float cssY, final float cssW, final float cssH) {
                try {
                    android.graphics.Bitmap bmp = pickerBmp;
                    if (bmp == null || bmp.isRecycled() || cssW <= 0 || cssH <= 0) return "";
                    int bw = bmp.getWidth(), bh = bmp.getHeight();
                    int px = Math.max(0, Math.min(bw - 1, Math.round(cssX * bw / cssW)));
                    int py = Math.max(0, Math.min(bh - 1, Math.round(cssY * bh / cssH)));
                    int col = bmp.getPixel(px, py);
                    return String.format("#%02X%02X%02X", (col >> 16) & 0xFF, (col >> 8) & 0xFF, col & 0xFF);
                } catch (Throwable e) {
                    return "";
                }
            }

            @android.webkit.JavascriptInterface
            public void releasePickerFrame() {
                android.graphics.Bitmap old = pickerBmp;
                pickerBmp = null;
                if (old != null && !old.isRecycled()) {
                    try { old.recycle(); } catch (Throwable ignored) {}
                }
            }
        }, "NotesBridge");

        // MD/HTML 文档导出 PDF（v0.34.0）：离屏 WebView 渲染静态 HTML → 打印适配器写 PDF
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public void printPdf(final String html, final String filename) {
                runOnUiThread(() -> startPrintPdf(html, filename));
            }
        }, "PrintBridge");

        // Helix_Work 系统目录原生文件桥（v1.8.228）：/sdcard/Helix_Work 读写与无损迁移
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public boolean hasPermission() { return hasWorkPermission(); }

            @android.webkit.JavascriptInterface
            public void requestPermission() { runOnUiThread(() -> requestWorkPermission()); }

            @android.webkit.JavascriptInterface
            public String rootPath() { return workRoot().getAbsolutePath(); }

            @android.webkit.JavascriptInterface
            public boolean ensureRoot() {
                if (!hasWorkPermission()) return false;
                try {
                    java.io.File r = workRoot();
                    return r.isDirectory() || r.mkdirs();
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean mkdir(String relPath) {
                if (!hasWorkPermission()) return false;
                try {
                    java.io.File f = workResolve(relPath);
                    if (f == null) return false;
                    return f.isDirectory() || f.mkdirs();
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean writeText(String relPath, String text) {
                if (!hasWorkPermission()) return false;
                try {
                    java.io.File target = workResolve(relPath);
                    if (target == null) return false;
                    java.io.File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    java.io.File tmp = new java.io.File(parent, target.getName() + ".hxtmp");
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                        fos.write((text == null ? "" : text).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        fos.getFD().sync();
                    }
                    return workAtomicReplace(tmp, target);
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public String readText(String relPath) {
                if (!hasWorkPermission()) return null;
                try {
                    java.io.File f = workResolve(relPath);
                    if (f == null || !f.isFile() || f.length() > 32L * 1024 * 1024) return null;
                    byte[] buf = new byte[(int) f.length()];
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                        int off = 0;
                        while (off < buf.length) {
                            int n = fis.read(buf, off, buf.length - off);
                            if (n < 0) break;
                            off += n;
                        }
                    }
                    return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
                } catch (Throwable e) { return null; }
            }

            @android.webkit.JavascriptInterface
            public boolean writeBegin(String token, String relPath) {
                if (!hasWorkPermission() || token == null || token.isEmpty()) return false;
                try {
                    java.io.File target = workResolve(relPath);
                    if (target == null) return false;
                    java.io.File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    java.io.File tmp = new java.io.File(parent, target.getName() + ".hxtmp");
                    workStreams.put(token, new java.io.FileOutputStream(tmp));
                    workTargets.put(token, new java.io.File[]{ tmp, target });
                    return true;
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean writeChunk(String token, String b64) {
                try {
                    java.io.FileOutputStream fos = workStreams.get(token);
                    if (fos == null) return false;
                    byte[] data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                    fos.write(data);
                    return true;
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean writeEnd(String token) {
                java.io.FileOutputStream fos = workStreams.remove(token);
                java.io.File[] pair = workTargets.remove(token);
                try {
                    if (fos != null) { try { fos.getFD().sync(); } catch (Throwable ignored) {} fos.close(); }
                    if (pair == null) return false;
                    return workAtomicReplace(pair[0], pair[1]);
                } catch (Throwable e) {
                    if (pair != null && pair[0] != null) try { pair[0].delete(); } catch (Throwable ignored) {}
                    return false;
                }
            }

            @android.webkit.JavascriptInterface
            public void writeAbort(String token) {
                java.io.FileOutputStream fos = workStreams.remove(token);
                java.io.File[] pair = workTargets.remove(token);
                if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
                if (pair != null && pair[0] != null) try { pair[0].delete(); } catch (Throwable ignored) {}
            }

            @android.webkit.JavascriptInterface
            public boolean copyInternalPdf(String docId, String relPath) {
                if (!hasWorkPermission()) return false;
                try {
                    java.io.File src = pdfFile(docId);
                    if (!src.isFile() || src.length() <= 0) return false;
                    java.io.File target = workResolve(relPath);
                    if (target == null) return false;
                    java.io.File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    java.io.File tmp = new java.io.File(parent, target.getName() + ".hxtmp");
                    byte[] buf = new byte[65536];
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(src);
                         java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                        int n;
                        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                        fos.getFD().sync();
                    }
                    return workAtomicReplace(tmp, target);
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public boolean exists(String relPath) {
                if (!hasWorkPermission()) return false;
                try {
                    java.io.File f = workResolve(relPath);
                    return f != null && f.exists();
                } catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public String stat(String relPath) {
                org.json.JSONObject o = new org.json.JSONObject();
                try {
                    if (!hasWorkPermission()) { o.put("exists", false); return o.toString(); }
                    java.io.File f = workResolve(relPath);
                    if (f == null || !f.exists()) { o.put("exists", false); return o.toString(); }
                    o.put("exists", true);
                    o.put("isDir", f.isDirectory());
                    o.put("size", f.isFile() ? f.length() : 0);
                    o.put("mtime", f.lastModified());
                } catch (Throwable ignored) {}
                return o.toString();
            }

            @android.webkit.JavascriptInterface
            public String listTree() {
                org.json.JSONArray arr = new org.json.JSONArray();
                if (!hasWorkPermission()) return arr.toString();
                try {
                    java.io.File root = workRoot();
                    if (!root.isDirectory()) return arr.toString();
                    java.util.ArrayDeque<java.io.File> stack = new java.util.ArrayDeque<>();
                    stack.push(root);
                    String rootPath = root.getCanonicalPath();
                    while (!stack.isEmpty()) {
                        java.io.File dir = stack.pop();
                        java.io.File[] children = dir.listFiles();
                        if (children == null) continue;
                        for (java.io.File c : children) {
                            String name = c.getName();
                            if (name.endsWith(".hxtmp") || name.endsWith(".hxbak")) continue;
                            String cp = c.getCanonicalPath();
                            if (!cp.startsWith(rootPath)) continue;
                            String rel = cp.substring(rootPath.length()).replace('\\', '/');
                            if (rel.startsWith("/")) rel = rel.substring(1);
                            if (rel.isEmpty()) continue;
                            org.json.JSONObject item = new org.json.JSONObject();
                            item.put("path", rel);
                            item.put("isDir", c.isDirectory());
                            item.put("size", c.isFile() ? c.length() : 0);
                            item.put("mtime", c.lastModified());
                            arr.put(item);
                            if (c.isDirectory() && !name.startsWith(".")) stack.push(c);
                        }
                    }
                } catch (Throwable ignored) {}
                return arr.toString();
            }
        }, "WorkBridge");

        // GitHub Releases 在线下载与安装更新桥（v1.8.233）
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public boolean canInstall() {
                if (Build.VERSION.SDK_INT < 26) return true;
                try { return getPackageManager().canRequestPackageInstalls(); }
                catch (Throwable e) { return false; }
            }

            @android.webkit.JavascriptInterface
            public void openInstallSettings() {
                runOnUiThread(() -> {
                    if (Build.VERSION.SDK_INT >= 26) {
                        try {
                            Intent it = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                            it.setData(android.net.Uri.parse("package:" + getPackageName()));
                            startActivity(it);
                        } catch (Throwable ignored) {}
                    }
                });
            }

            @android.webkit.JavascriptInterface
            public boolean installPending() {
                String name = pendingUpdateApk;
                if (name == null || name.isEmpty()) return false;
                java.io.File f = new java.io.File(new java.io.File(getFilesDir(), "updates"), name);
                if (!f.isFile() || f.length() <= 0) return false;
                runOnUiThread(() -> launchApkInstall(name));
                return true;
            }

            @android.webkit.JavascriptInterface
            public boolean downloadAndInstall(final String urlStr, final String filename) {
                if (urlStr == null || !urlStr.startsWith("https://")) return false;
                if (!updateBusy.compareAndSet(false, true)) return false;
                final String safeName = ((filename == null || filename.isEmpty()) ? "Helix-update.apk" : filename)
                        .replaceAll("[^A-Za-z0-9._-]", "_");
                new Thread(() -> {
                    java.io.File dir = new java.io.File(getFilesDir(), "updates");
                    if (!dir.isDirectory()) dir.mkdirs();
                    java.io.File tmp = new java.io.File(dir, safeName + ".tmp");
                    java.io.File dst = new java.io.File(dir, safeName);
                    java.util.List<String[]> routes = new java.util.ArrayList<>();
                    routes.add(new String[]{ "直连", urlStr });
                    if (urlStr.startsWith("https://github.com/")) {
                        routes.add(new String[]{ "加速线路 1", "https://ghfast.top/" + urlStr });
                        routes.add(new String[]{ "加速线路 2", "https://gh-proxy.com/" + urlStr });
                        routes.add(new String[]{ "加速线路 3", "https://ghproxy.net/" + urlStr });
                    }
                    String lastErr = "download failed";
                    boolean ok = false;
                    try {
                        for (int ri = 0; ri < routes.size(); ri++) {
                            String routeName = routes.get(ri)[0];
                            String startUrl = routes.get(ri)[1];
                            try {
                                try { tmp.delete(); } catch (Throwable ignored) {}
                                updateEvt("downloading", 0, 0, 0, routeName);
                                java.net.HttpURLConnection conn = null;
                                String curUrl = startUrl;
                                for (int hop = 0; hop < 10; hop++) {
                                    conn = (java.net.HttpURLConnection) new java.net.URL(curUrl).openConnection();
                                    conn.setInstanceFollowRedirects(false);
                                    conn.setConnectTimeout(15000);
                                    conn.setReadTimeout(45000);
                                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) HelixSpace/1.8");
                                    conn.setRequestProperty("Accept", "application/octet-stream,*/*");
                                    conn.setRequestProperty("Connection", "close");
                                    int code = conn.getResponseCode();
                                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                                        String loc = conn.getHeaderField("Location");
                                        conn.disconnect();
                                        if (loc == null || loc.isEmpty()) throw new Exception("Empty redirect");
                                        curUrl = new java.net.URL(new java.net.URL(curUrl), loc).toString();
                                        continue;
                                    }
                                    if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
                                    break;
                                }
                                if (conn == null) throw new Exception("No connection");
                                long total = conn.getContentLengthLong();
                                long done = 0;
                                long lastPush = 0;
                                byte[] buf = new byte[65536];
                                boolean headOk = false;
                                try (java.io.InputStream is = conn.getInputStream();
                                     java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                                    int n;
                                    while ((n = is.read(buf)) > 0) {
                                        if (done == 0 && n >= 2) {
                                            headOk = (buf[0] == 0x50 && buf[1] == 0x4B); // ZIP/APK magic 'PK'
                                            if (!headOk) throw new Exception("Not an APK response");
                                        }
                                        fos.write(buf, 0, n);
                                        done += n;
                                        long now = android.os.SystemClock.uptimeMillis();
                                        if (now - lastPush >= 120) {
                                            lastPush = now;
                                            int pct = total > 0 ? (int) Math.min(99, (done * 100L) / total) : -1;
                                            updateEvt("downloading", pct, done, total, routeName);
                                        }
                                    }
                                    fos.getFD().sync();
                                } finally {
                                    conn.disconnect();
                                }
                                if (!headOk || done < 1024 * 1024) throw new Exception("Incomplete APK (" + done + "B)");
                                if (!workAtomicReplace(tmp, dst)) throw new Exception("Save failed");
                                pendingUpdateApk = safeName;
                                ok = true;
                                updateEvt("downloaded", 100, done, total > 0 ? total : done, routeName);
                                runOnUiThread(() -> launchApkInstall(safeName));
                                break;
                            } catch (Throwable e) {
                                lastErr = routeName + ": " + String.valueOf(e.getMessage());
                                try { tmp.delete(); } catch (Throwable ignored) {}
                            }
                        }
                        if (!ok) updateEvt("error", 0, 0, 0, lastErr);
                    } finally {
                        updateBusy.set(false);
                    }
                }).start();
                return true;
            }

            @android.webkit.JavascriptInterface
            public void openExternalUrl(final String urlStr) {
                if (urlStr == null || !urlStr.startsWith("https://")) return;
                runOnUiThread(() -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(urlStr))); }
                    catch (Throwable ignored) {}
                });
            }

            @android.webkit.JavascriptInterface
            public void checkLatest(final String repo) {
                if (repo == null || !repo.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) return;
                new Thread(() -> {
                    org.json.JSONObject out = new org.json.JSONObject();
                    org.json.JSONArray attempts = new org.json.JSONArray();
                    long tAll = android.os.SystemClock.uptimeMillis();
                    try {
                        String pHost = System.getProperty("https.proxyHost");
                        if (pHost == null || pHost.isEmpty()) pHost = System.getProperty("http.proxyHost");
                        String pPort = System.getProperty("https.proxyPort");
                        if (pPort == null || pPort.isEmpty()) pPort = System.getProperty("http.proxyPort");
                        out.put("proxy", (pHost != null && !pHost.isEmpty()) ? (pHost + ":" + (pPort == null ? "" : pPort)) : "none");
                    } catch (Throwable ignored) {}

                    String[][] apiRoutes = new String[][]{
                        { "api-direct", "https://api.github.com/repos/" + repo + "/releases/latest" },
                        { "api-ghfast", "https://ghfast.top/https://api.github.com/repos/" + repo + "/releases/latest" },
                        { "api-ghproxy", "https://gh-proxy.com/https://api.github.com/repos/" + repo + "/releases/latest" }
                    };
                    boolean found = false;
                    for (String[] rt : apiRoutes) {
                        long t0 = android.os.SystemClock.uptimeMillis();
                        org.json.JSONObject att = new org.json.JSONObject();
                        try {
                            att.put("route", rt[0]);
                            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(rt[1]).openConnection();
                            conn.setConnectTimeout(10000);
                            conn.setReadTimeout(12000);
                            conn.setRequestProperty("User-Agent", "HelixSpace-Android");
                            conn.setRequestProperty("Accept", "application/vnd.github+json");
                            conn.setRequestProperty("Connection", "close");
                            int code = conn.getResponseCode();
                            att.put("code", code);
                            att.put("ms", android.os.SystemClock.uptimeMillis() - t0);
                            if (code >= 200 && code < 300) {
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] b = new byte[8192];
                                try (java.io.InputStream is = conn.getInputStream()) {
                                    int n;
                                    while ((n = is.read(b)) > 0 && bos.size() < 262144) bos.write(b, 0, n);
                                } finally { conn.disconnect(); }
                                org.json.JSONObject j = new org.json.JSONObject(bos.toString("UTF-8"));
                                String tag = j.optString("tag_name", "").trim();
                                if (!tag.isEmpty()) {
                                    String apkUrl = "", apkName = "";
                                    long apkSize = 0;
                                    org.json.JSONArray assets = j.optJSONArray("assets");
                                    if (assets != null) {
                                        for (int i = 0; i < assets.length(); i++) {
                                            org.json.JSONObject a = assets.optJSONObject(i);
                                            if (a != null && a.optString("name", "").toLowerCase().endsWith(".apk")) {
                                                apkUrl = a.optString("browser_download_url", "");
                                                apkName = a.optString("name", "");
                                                apkSize = a.optLong("size", 0);
                                                break;
                                            }
                                        }
                                    }
                                    out.put("ok", true);
                                    out.put("route", rt[0]);
                                    out.put("tag", tag);
                                    out.put("title", j.optString("name", tag));
                                    out.put("body", j.optString("body", "").trim());
                                    out.put("apkUrl", apkUrl);
                                    out.put("apkName", apkName.isEmpty() ? ("Helix-" + tag + ".apk") : apkName);
                                    out.put("apkSize", apkSize);
                                    out.put("htmlUrl", j.optString("html_url", "https://github.com/" + repo + "/releases/tag/" + tag));
                                    found = true;
                                } else {
                                    att.put("err", "empty-tag");
                                }
                            } else {
                                conn.disconnect();
                                att.put("err", "HTTP " + code);
                            }
                        } catch (Throwable e) {
                            try {
                                att.put("ms", android.os.SystemClock.uptimeMillis() - t0);
                                att.put("err", e.getClass().getSimpleName() + ":" + String.valueOf(e.getMessage()));
                            } catch (Throwable ignored) {}
                        }
                        attempts.put(att);
                        if (found) break;
                    }
                    // 兜底线路：GitHub Releases 网页 302 重定向（零 API 限流，不吃 60次/小时配额）
                    if (!found) {
                        long t0 = android.os.SystemClock.uptimeMillis();
                        org.json.JSONObject att = new org.json.JSONObject();
                        try {
                            att.put("route", "web-redirect");
                            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL("https://github.com/" + repo + "/releases/latest").openConnection();
                            conn.setInstanceFollowRedirects(false);
                            conn.setConnectTimeout(10000);
                            conn.setReadTimeout(10000);
                            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) HelixSpace");
                            conn.setRequestProperty("Connection", "close");
                            int code = conn.getResponseCode();
                            String loc = conn.getHeaderField("Location");
                            conn.disconnect();
                            att.put("code", code);
                            att.put("ms", android.os.SystemClock.uptimeMillis() - t0);
                            if (loc != null && loc.contains("/releases/tag/")) {
                                String tag = loc.substring(loc.lastIndexOf("/releases/tag/") + 14).split("[?#]")[0].trim();
                                if (!tag.isEmpty()) {
                                    out.put("ok", true);
                                    out.put("route", "web-redirect");
                                    out.put("tag", tag);
                                    out.put("title", "Helix Space " + tag);
                                    out.put("body", "");
                                    out.put("apkName", "Helix-" + tag + ".apk");
                                    out.put("apkUrl", "https://github.com/" + repo + "/releases/download/" + tag + "/Helix-" + tag + ".apk");
                                    out.put("apkSize", 0);
                                    out.put("htmlUrl", "https://github.com/" + repo + "/releases/tag/" + tag);
                                    found = true;
                                }
                            } else {
                                att.put("err", "no-tag-loc:" + String.valueOf(loc));
                            }
                        } catch (Throwable e) {
                            try {
                                att.put("ms", android.os.SystemClock.uptimeMillis() - t0);
                                att.put("err", e.getClass().getSimpleName() + ":" + String.valueOf(e.getMessage()));
                            } catch (Throwable ignored) {}
                        }
                        attempts.put(att);
                    }
                    try {
                        if (!found) {
                            out.put("ok", false);
                            out.put("err", "all-routes-failed");
                        }
                        out.put("ms", android.os.SystemClock.uptimeMillis() - tAll);
                        out.put("attempts", attempts);
                    } catch (Throwable ignored) {}
                    final String js = "window.__onUpdateCheckResult&&window.__onUpdateCheckResult(" + out.toString() + ")";
                    runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                }).start();
            }
        }, "UpdateBridge");

        webView.loadUrl("https://" + HOST + "/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    /** 接 VIEW / SEND / SEND_MULTIPLE：抄字节进 inbox，再通知页面导入。 */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        if (Intent.ACTION_VIEW.equals(action)) {
            if (intent.getData() != null) uris.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri u = null;
            try { u = intent.getParcelableExtra(Intent.EXTRA_STREAM); } catch (Exception ignored) {}
            if (u == null) u = intent.getData();
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            try {
                java.util.ArrayList<Uri> us = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (us != null) uris.addAll(us);
            } catch (Exception ignored) {}
        } else {
            return;
        }
        for (Uri u : uris) {
            String info = copySharedToInbox(u);
            if (info == null) continue;
            if (pageReady && webView != null) {
                final String js = "window.__onSharedImport&&window.__onSharedImport(" + info + ")";
                runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Exception ignored) {} });
            } else {
                synchronized (pendingShared) { pendingShared.add(info); }
            }
        }
    }

    /** 把 content/file Uri 抄进 files/inbox/<时间戳><扩展名>，返回给 JS 的 JSON 描述。 */
    private String copySharedToInbox(Uri uri) {
        try {
            String name = null, mime = null;
            try { mime = getContentResolver().getType(uri); } catch (Exception ignored) {}
            try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int ix = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (ix >= 0) name = c.getString(ix);
                }
            } catch (Exception ignored) {}
            if (name == null || name.isEmpty()) {
                String seg = uri.getLastPathSegment();
                name = seg != null ? Uri.decode(seg) : "shared";
            }
            name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0) ext = name.substring(dot).toLowerCase();
            if (ext.isEmpty() && mime != null) {
                String e = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                if (e != null) ext = "." + e;
            }
            if (ext.isEmpty() || ext.length() > 10) ext = ".bin";
            java.io.File dir = new java.io.File(getFilesDir(), "inbox");
            dir.mkdirs();
            java.io.File[] old = dir.listFiles();
            if (old != null) for (java.io.File f : old) {
                if (System.currentTimeMillis() - f.lastModified() > 24L * 3600 * 1000) f.delete();
            }
            String disk = System.currentTimeMillis() + ext;
            java.io.File out = new java.io.File(dir, disk);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                if (in == null) return null;
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("file", disk);
            o.put("name", name);
            o.put("mime", mime == null ? "" : mime);
            return o.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private java.io.File pdfFile(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "pdf"), safe + ".pdf");
    }

    /* ---- Helix_Work 系统目录助手（v1.8.228） ---- */
    private final java.util.concurrent.atomic.AtomicBoolean updateBusy = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile String pendingUpdateApk = null;

    private void updateEvt(final String state, final int pct, final long done, final long total, final String msg) {
        runOnUiThread(() -> {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("state", state);
                o.put("pct", pct);
                o.put("done", done);
                o.put("total", total);
                o.put("msg", msg == null ? "" : msg);
                webView.evaluateJavascript("window.__onUpdateProg&&window.__onUpdateProg(" + o.toString() + ")", null);
            } catch (Throwable ignored) {}
        });
    }

    private void launchApkInstall(String safeName) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                updateEvt("need_perm", 100, 0, 0, "");
                return;
            }
            android.net.Uri apkUri = TpFileProvider.uriForUpdate(safeName);
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(apkUri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
            updateEvt("installing", 100, 0, 0, "");
        } catch (Throwable e) {
            updateEvt("error", 0, 0, 0, String.valueOf(e.getMessage()));
        }
    }
    private final java.util.Map<String, java.io.FileOutputStream> workStreams = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, java.io.File[]> workTargets = new java.util.concurrent.ConcurrentHashMap<>();

    private java.io.File workRoot() {
        return new java.io.File(android.os.Environment.getExternalStorageDirectory(), "Helix_Work");
    }

    private boolean hasWorkPermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            return android.os.Environment.isExternalStorageManager();
        }
        return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void requestWorkPermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent it = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                it.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(it);
                return;
            } catch (Throwable ignored) {}
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Throwable ignored) {}
        } else {
            try {
                requestPermissions(new String[]{
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE
                }, 9201);
            } catch (Throwable ignored) {}
        }
    }

    private java.io.File workResolve(String relPath) throws java.io.IOException {
        java.io.File root = workRoot();
        if (!root.isDirectory()) root.mkdirs();
        if (relPath == null) return null;
        String clean = relPath.replace('\\', '/').trim();
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty()) return root;
        for (String seg : clean.split("/")) {
            if (seg.equals("..") || seg.equals(".")) return null;
        }
        java.io.File target = new java.io.File(root, clean);
        String rc = root.getCanonicalPath();
        String tc = target.getCanonicalPath();
        if (!tc.equals(rc) && !tc.startsWith(rc + java.io.File.separator)) return null;
        return target;
    }

    private boolean workAtomicReplace(java.io.File tmp, java.io.File target) {
        if (tmp == null || target == null || !tmp.isFile()) return false;
        if (tmp.renameTo(target)) return true;
        java.io.File bak = null;
        try {
            if (target.exists()) {
                bak = new java.io.File(target.getParentFile(), target.getName() + ".hxbak");
                if (bak.exists()) bak.delete();
                if (!target.renameTo(bak)) target.delete();
            }
            if (tmp.renameTo(target)) {
                if (bak != null && bak.exists()) bak.delete();
                return true;
            }
            if (bak != null && bak.exists()) bak.renameTo(target);
        } catch (Throwable ignored) {
            if (bak != null && bak.exists() && !target.exists()) try { bak.renameTo(target); } catch (Throwable ignored2) {}
        }
        try { tmp.delete(); } catch (Throwable ignored) {}
        return false;
    }

    /** 转换暂存文件：key 只允许字母数字与连字符（docId 由 JS 生成） */
    private java.io.File stageFile(String key) {
        String safe = key == null ? "x" : key.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "stage"), safe + ".bin");
    }

    /** PPTX 转换事件回 JS：window.__pptxEvt({docId, type, done, total, report}) */
    private void pptxEvt(final String docId, final String type, final int done, final int total, final String reportJson) {
        runOnUiThread(() -> {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("docId", docId);
                o.put("type", type);
                if (type.equals("progress")) { o.put("done", done); o.put("total", total); }
                if (reportJson != null) o.put("report", new org.json.JSONObject(reportJson));
                String js = "window.__pptxEvt && window.__pptxEvt(" + o.toString() + ")";
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    private java.io.File docMdFile(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "docmd"), safe + ".md");
    }

    private java.io.File docHtmlFile(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "dochtml"), safe + ".html");
    }

    private java.io.File docOrigFile(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "docorig"), safe + ".docx");
    }

    private java.io.File docOrigFileDoc(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "docorig"), safe + ".doc");
    }

    private java.io.File docImgDir(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "docimg"), safe);
    }

    /** Word 转换完成事件回 JS：window.__docEvt({docId, type:"done", report}) */
    private void docEvt(final String docId, final String reportJson) {
        runOnUiThread(() -> {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("docId", docId);
                o.put("type", "done");
                if (reportJson != null) o.put("report", new org.json.JSONObject(reportJson));
                String js = "window.__docEvt && window.__docEvt(" + o.toString() + ")";
                webView.evaluateJavascript(js, null);
            } catch (Exception ignored) {}
        });
    }

    private java.io.File pdfTmpFile(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getFilesDir(), "pdf"), safe + ".tmp");
    }

    private java.io.File pdfCacheDir(String docId) {
        String safe = docId == null ? "x" : docId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new java.io.File(new java.io.File(getCacheDir(), "pdfimg"), safe);
    }

    private void deleteDir(java.io.File dir) {
        if (dir == null || !dir.exists()) return;
        java.io.File[] files = dir.listFiles();
        if (files != null) for (java.io.File f : files) { if (f.isDirectory()) deleteDir(f); else f.delete(); }
        dir.delete();
    }

    private void closePdfRendererLocked() {
        try { if (pdfRenderer != null) pdfRenderer.close(); } catch (Exception ignored) {}
        try { if (pdfFd != null) pdfFd.close(); } catch (Exception ignored) {}
        pdfRenderer = null; pdfFd = null; pdfRendererDocId = null;
    }

    /** 原生渲染一页到磁盘缓存（JPEG），返回文件；失败返回 null 让页面回退 pdf.js。 */
    private java.io.File renderPdfPageCached(String docId, int idx, int targetW, int band) {
        synchronized (pdfLock) {
            try {
                java.io.File dir = pdfCacheDir(docId);
                int w = Math.max(200, Math.min(2600, targetW));
                java.io.File out = new java.io.File(dir,
                        idx + "-" + w + (band >= 0 ? "b" + band : "") + ".jpg");
                if (out.exists() && out.length() > 0) return out;
                java.io.File pdf = pdfFile(docId);
                if (!pdf.exists()) return null;
                if (!docId.equals(pdfRendererDocId) || pdfRenderer == null) {
                    closePdfRendererLocked();
                    pdfFd = android.os.ParcelFileDescriptor.open(pdf,
                            android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                    pdfRenderer = new android.graphics.pdf.PdfRenderer(pdfFd);
                    pdfRendererDocId = docId;
                }
                if (idx < 0 || idx >= pdfRenderer.getPageCount()) return null;
                android.graphics.pdf.PdfRenderer.Page page = pdfRenderer.openPage(idx);
                try {
                    double ratio = (double) page.getHeight() / Math.max(1, page.getWidth());
                    int fullH = (int) Math.round(w * ratio);
                    while ((long) w * fullH > 9500000L && w > 200) { w = (int) (w * 0.9); fullH = (int) Math.round(w * ratio); }
                    // 分带：band 0/1 只渲上/下半页，让上半先显示；-1 整页
                    int top = 0, bh = fullH;
                    if (band == 0) bh = fullH / 2;
                    else if (band == 1) { top = fullH / 2; bh = fullH - top; }
                    android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                            w, bh, android.graphics.Bitmap.Config.ARGB_8888);
                    try {
                        bmp.eraseColor(android.graphics.Color.WHITE);
                        if (band >= 0) {
                            android.graphics.Matrix m = new android.graphics.Matrix();
                            float s = (float) w / Math.max(1, page.getWidth());
                            m.setScale(s, s);
                            m.postTranslate(0, -top);
                            page.render(bmp, null, m,
                                    android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        } else {
                            page.render(bmp, null, null,
                                    android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        }
                        dir.mkdirs();
                        java.io.File tmp = new java.io.File(dir,
                                idx + "-" + w + (band >= 0 ? "b" + band : "") + ".tmp");
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, fos);
                        }
                        if (out.exists()) out.delete();
                        if (!tmp.renameTo(out)) { tmp.delete(); return null; }
                    } finally {
                        bmp.recycle();
                    }
                    if (++pdfRenderCount % 24 == 0) trimPdfCacheLocked();
                    return out;
                } finally {
                    page.close();
                }
            } catch (Exception e) {
                closePdfRendererLocked();
                return null;
            }
        }
    }

    /** 页图磁盘缓存总量上限约 250MB，超了删最旧的。 */
    private void trimPdfCacheLocked() {
        try {
            java.io.File root = new java.io.File(getCacheDir(), "pdfimg");
            java.util.List<java.io.File> all = new java.util.ArrayList<>();
            collectFiles(root, all);
            long total = 0;
            for (java.io.File f : all) total += f.length();
            if (total <= 250L * 1024 * 1024) return;
            all.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (java.io.File f : all) {
                if (total <= 250L * 1024 * 1024) break;
                total -= f.length();
                f.delete();
            }
        } catch (Exception ignored) {}
    }

    private void collectFiles(java.io.File dir, java.util.List<java.io.File> out) {
        java.io.File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return;
        for (java.io.File f : files) {
            if (f.isDirectory()) collectFiles(f, out); else out.add(f);
        }
    }

    @Override
    protected void onDestroy() {
        synchronized (pdfLock) { closePdfRendererLocked(); }
        tpStopServer();
        cleanupPrintView();
        for (WebView w : browserTabs.values()) {
            if (w != null) {
                try {
                    if (w.getParent() != null) ((android.view.ViewGroup) w.getParent()).removeView(w);
                    w.destroy();
                } catch (Throwable ignored) {}
            }
        }
        browserTabs.clear();
        if (nativeInkView != null) {
            try {
                if (nativeInkView.getParent() != null) ((android.view.ViewGroup) nativeInkView.getParent()).removeView(nativeInkView);
                nativeInkView.release();
            } catch (Throwable ignored) {}
            nativeInkView = null;
        }
        if (webView != null) {
            try {
                if (webView.getParent() != null) ((android.view.ViewGroup) webView.getParent()).removeView(webView);
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        super.onDestroy();
    }

    /* ---------- MD/HTML 打印导出管线（v0.34.0） ---------- */
    private void startPrintPdf(String html, String filename) {
        try {
            cleanupPrintView();
            final WebView pv = new WebView(this);
            printView = pv;
            pv.getSettings().setJavaScriptEnabled(false);
            pv.setWebViewClient(new WebViewClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                    Uri uri = request.getUrl();
                    if (uri != null && HOST.equals(uri.getHost())) {
                        String path = uri.getPath();
                        try {
                            InputStream in = getAssets().open("www" + path);
                            return new WebResourceResponse(mimeFor(path), "UTF-8", in);
                        } catch (IOException e) {
                            return new WebResourceResponse("text/plain", "UTF-8",
                                    new java.io.ByteArrayInputStream(new byte[0]));
                        }
                    }
                    return super.shouldInterceptRequest(v, request);
                }

                @Override
                public void onPageFinished(WebView v, String url) {
                    // 等字体（KaTeX woff2）落定再分页，避免首版缺字
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(() -> doPrint(pv, filename), 500);
                }
            });
            addContentView(pv, new android.widget.FrameLayout.LayoutParams(794, 1123));
            pv.setVisibility(android.view.View.INVISIBLE);
            pv.loadDataWithBaseURL("https://" + HOST + "/", html, "text/html", "UTF-8", null);
        } catch (Exception e) {
            notifyPrintDone(false);
        }
    }

    private void doPrint(final WebView pv, final String filename) {
        // 走系统 PrintManager：分页/字体由打印框架处理，MD/HTML 得到真文字 PDF。
        // （手动驱动 WebView 打印适配器的回调类构造器在 API 35 是包私有的，此路不通。）
        try {
            android.print.PrintManager pm =
                    (android.print.PrintManager) getSystemService(android.content.Context.PRINT_SERVICE);
            if (pm == null) { notifyPrintDone(false); return; }
            String jobName = filename.replaceAll("\\.pdf$", "");
            android.print.PrintAttributes attrs = new android.print.PrintAttributes.Builder()
                    .setMediaSize(android.print.PrintAttributes.MediaSize.ISO_A4)
                    .setMinMargins(android.print.PrintAttributes.Margins.NO_MARGINS)
                    .setColorMode(android.print.PrintAttributes.COLOR_MODE_COLOR)
                    .build();
            printAdapter = pv.createPrintDocumentAdapter(jobName);
            pm.print(jobName, printAdapter, attrs);
            notifyPrintDone(true);
            // 打印任务还握着这个 WebView：留它活着，2 分钟后再回收（或下次导出时回收）
            final WebView keep = pv;
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                if (printView == keep) cleanupPrintView();
            }, 120000);
        } catch (Exception e) {
            notifyPrintDone(false);
        }
    }

    private void notifyPrintDone(boolean ok) {
        if (webView != null) {
            webView.post(() -> webView.evaluateJavascript(
                    "window.__printPdfDone && window.__printPdfDone(" + ok + ")", null));
        }
        if (ok) {
            helixToast("已打开系统打印，可直接打印或保存为 PDF");
        }
    }

    /* v1.8.43：原生提示统一走 Helix 自己的 toast（代安卓系统 Toast） */
    private void helixToast(final String msg) {
        try {
            runOnUiThread(() -> {
                try {
                    if (webView != null) webView.evaluateJavascript(
                            "window.toast && toast(" + org.json.JSONObject.quote(msg) + ")", null);
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    private void cleanupPrintView() {
        if (printView != null) {
            try {
                android.view.ViewGroup parent = (android.view.ViewGroup) printView.getParent();
                if (parent != null) parent.removeView(printView);
                printView.destroy();
            } catch (Exception ignored) {}
            printView = null;
        }
    }

    private String mimeFor(String path) {
        Map<String, String> m = new HashMap<>();
        m.put("html", "text/html");
        m.put("js", "text/javascript");
        m.put("mjs", "text/javascript");
        m.put("css", "text/css");
        m.put("json", "application/json");
        m.put("png", "image/png");
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("gif", "image/gif");
        m.put("svg", "image/svg+xml");
        m.put("webp", "image/webp");
        m.put("wasm", "application/wasm");
        m.put("woff", "font/woff");
        m.put("woff2", "font/woff2");
        m.put("ttf", "font/ttf");
        m.put("mp3", "audio/mpeg");
        m.put("pdf", "application/pdf");
        int dot = path.lastIndexOf('.');
        String ext = dot >= 0 ? path.substring(dot + 1).toLowerCase() : "";
        String mime = m.get(ext);
        return mime != null ? mime : "application/octet-stream";
    }

    private void enterImmersive() {
        try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersive();
    }

    /** 遍历扫描树（DFS 预序）：返回 {root, hidden, entries:[{p,d,s,m,dir}]} 的 JSON 字符串。
        点开头的名字（隐藏文件/目录）跳过并计数；条目上限 4000、目录层数守卫 500 次查询。 */
    private String scanTreeWalk(android.net.Uri treeUri) throws Exception {
        org.json.JSONObject root = new org.json.JSONObject();
        String rootId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
        String rootName = "Folder";
        try {
            android.net.Uri rootDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId);
            android.database.Cursor c0 = getContentResolver().query(rootDocUri,
                    new String[]{ android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null);
            if (c0 != null) { if (c0.moveToFirst() && c0.getString(0) != null) rootName = c0.getString(0); c0.close(); }
        } catch (Throwable ignored) {}
        root.put("root", rootName);
        org.json.JSONArray entries = new org.json.JSONArray();
        int hidden = 0;
        java.util.ArrayDeque<String[]> stack = new java.util.ArrayDeque<>();
        stack.push(new String[]{ rootId, "" });
        int guard = 0;
        String[] proj = new String[]{
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                android.provider.DocumentsContract.Document.COLUMN_SIZE };
        while (!stack.isEmpty() && guard++ < 500) {
            String[] cur = stack.pop();
            android.net.Uri childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, cur[0]);
            java.util.List<String[]> subdirs = new java.util.ArrayList<>();
            android.database.Cursor c = null;
            try {
                c = getContentResolver().query(childrenUri, proj, null, null, null);
                if (c != null) {
                    while (c.moveToNext() && entries.length() < 4000) {
                        String id = c.getString(0);
                        String name = c.getString(1);
                        String mime = c.isNull(2) ? "" : c.getString(2);
                        long size = c.isNull(3) ? 0 : c.getLong(3);
                        if (id == null || name == null) continue;
                        if (name.startsWith(".")) { hidden++; continue; }
                        String rel = cur[1].isEmpty() ? name : cur[1] + "/" + name;
                        boolean isDir = android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                        org.json.JSONObject e = new org.json.JSONObject();
                        e.put("p", rel); e.put("d", id); e.put("s", size); e.put("m", mime);
                        if (isDir) e.put("dir", 1);
                        entries.put(e);
                        if (isDir) subdirs.add(new String[]{ id, rel });
                    }
                }
            } catch (Throwable ignored) {}
            if (c != null) c.close();
            for (int i = subdirs.size() - 1; i >= 0; i--) stack.push(subdirs.get(i));
        }
        root.put("entries", entries);
        root.put("hidden", hidden);
        return root.toString();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == SCAN_TREE_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri treeUri = data.getData();
                scanTreeUri = treeUri;
                try { getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Throwable ignored) {}
                new Thread(() -> {
                    String payload;
                    try { payload = scanTreeWalk(treeUri); }
                    catch (Throwable e) { payload = "{\"error\":" + org.json.JSONObject.quote(String.valueOf(e)) + "}"; }
                    final String js = "window.__onScanTree&&window.__onScanTree(" + payload + ")";
                    if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                }).start();
            } else {
                final String js = "window.__onScanTree&&window.__onScanTree({\"cancelled\":true})";
                if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
            }
        }
        if (requestCode == TP_PHOTO_REQUEST) {
            final int cbId = tpPrefs().getInt("photoCbId", 0);
            final String photoPath = tpPrefs().getString("photoPath", null);
            final String photoName = tpPrefs().getString("photoName", null);
            final long photoT0 = tpPrefs().getLong("photoT0", 0);
            tpPrefs().edit().remove("photoPath").remove("photoName").remove("photoT0").remove("photoUri").apply();
            final int rc = resultCode;
            new Thread(() -> {
                org.json.JSONObject evt = new org.json.JSONObject();
                long bytes = 0; String source = ""; String stagedName = null; String err = null;
                try {
                    java.io.File f = photoPath != null ? new java.io.File(photoPath) : null;
                    if (f != null && f.isFile() && f.length() > 0) {
                        bytes = f.length(); stagedName = photoName; source = "file";
                        tpPublishToGallery(f);
                    } else {
                        if (f != null && f.exists()) f.delete();
                        java.io.File got = tpGrabRecentPhoto(photoT0 - 5000, rc != RESULT_OK);
                        if (got != null) { bytes = got.length(); stagedName = got.getName(); source = "mediastore"; }
                    }
                } catch (Throwable e) { err = String.valueOf(e.getMessage() == null ? e : e.getMessage()); }
                try {
                    evt.put("type", "scan"); evt.put("id", cbId);
                    evt.put("resultCode", rc); evt.put("bytes", bytes);
                    if (stagedName != null) {
                        evt.put("ok", true); evt.put("name", stagedName); evt.put("source", source);
                        if (rc != RESULT_OK) evt.put("note", "recovered despite resultCode");
                    } else {
                        evt.put("ok", false);
                        evt.put("error", err != null ? ("No photo captured: " + err) : (rc != RESULT_OK ? "Cancelled" : "No photo captured"));
                    }
                } catch (Throwable ignored) {}
                tpEvt(evt);
            }).start();
        }
        if (requestCode == FILE_CHOOSER_REQUEST && filePathCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    // ---------------- B 站外壳 helpers ----------------
    private boolean isBiliVideoUrl(String url) {
        return url != null && (url.contains("bilibili.com/video/")
                || url.startsWith("https://b23.tv/") || url.startsWith("http://b23.tv/"));
    }

    private boolean isBiliSpaceUrl(String url) {
        return url != null && url.contains("space.bilibili.com/");
    }

    private void toastBlockedApp() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastBlockToast < 2500) return;
        lastBlockToast = now;
        helixToast("已拦截跳转外部应用");
    }

    // 媒体代理：以真实地址打开连接（B 站域名带 Referer），转发 Range 并回传状态/长度头，供 <video> 拖动进度
    private WebResourceResponse streamProxy(String token, WebResourceRequest request) {
        String real = proxyMap.get(token);
        if (real == null) return null;
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(real).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", DESKTOP_UA);
            if (real.contains("bilibili") || real.contains("bilivideo") || real.contains("hdslb")) {
                c.setRequestProperty("Referer", "https://www.bilibili.com/");
            }
            try {
                java.util.Map<String, String> h = request.getRequestHeaders();
                String range = h == null ? null : h.get("Range");
                if (range != null && !range.isEmpty()) c.setRequestProperty("Range", range);
            } catch (Throwable ignored) {}
            int code = c.getResponseCode();
            if (code != 200 && code != 206) return null;
            String mime = c.getContentType();
            if (mime != null) { int semi = mime.indexOf(';'); if (semi > 0) mime = mime.substring(0, semi); mime = mime.trim(); }
            if (mime == null || mime.isEmpty() || mime.contains("octet-stream")) {
                String low = real.toLowerCase();
                if (low.contains(".mp4")) mime = "video/mp4";
                else if (low.contains(".jpg") || low.contains(".jpeg")) mime = "image/jpeg";
                else if (low.contains(".png")) mime = "image/png";
                else if (low.contains(".webp")) mime = "image/webp";
                else mime = "application/octet-stream";
            }
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            String cr = c.getHeaderField("Content-Range");
            if (cr != null) headers.put("Content-Range", cr);
            String cl = c.getHeaderField("Content-Length");
            if (cl != null) headers.put("Content-Length", cl);
            return new WebResourceResponse(mime, null, code,
                    code == 206 ? "Partial Content" : "OK", headers, c.getInputStream());
        } catch (Throwable e) {
            return null;
        }
    }

    // ---------------- 文件选择器（主页面与浏览器共用） ----------------
    private boolean showFileChooser(ValueCallback<Uri[]> callback,
                                      WebChromeClient.FileChooserParams params) {
        if (filePathCallback != null) filePathCallback.onReceiveValue(null);
        filePathCallback = callback;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // accept 归一化：明确单一类型（pdf / 图片 / 音频）收窄 MIME，便于优先唤起设备系统文件管理或相册；
        // 其余（如 .md/.xlsx/.docx）放行全部类型由页面按扩展名分流（v1.8.212）。
        String[] types = params.getAcceptTypes();
        String t0 = (types != null && types.length == 1 && types[0] != null) ? types[0].trim() : "";
        if (t0.equals("application/pdf") || t0.startsWith("image/") || t0.startsWith("audio/")) {
            intent.setType(t0);
        } else {
            intent.setType("*/*");
        }
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE);
        try {
            startActivityForResult(Intent.createChooser(intent, "Select file"), FILE_CHOOSER_REQUEST);
        } catch (Exception e) {
            filePathCallback = null;
            return false;
        }
        return true;
    }

    // ---------------- 内置浏览器 ----------------
    private int dp2px(float dp) { return Math.max(1, Math.round(dp * density)); }

    private void pushBrowserState() {
        if (webView == null) return;
        try {
            org.json.JSONObject st = new org.json.JSONObject();
            org.json.JSONArray arr = new org.json.JSONArray();
            for (java.util.Map.Entry<Integer, WebView> e : browserTabs.entrySet()) {
                org.json.JSONObject t = new org.json.JSONObject();
                t.put("id", e.getKey());
                String title = browserTabTitles.get(e.getKey());
                t.put("title", title == null ? "" : title);
                t.put("url", e.getValue().getUrl() == null ? "" : e.getValue().getUrl());
                arr.put(t);
            }
            st.put("tabs", arr);
            st.put("active", browserActive);
            WebView cur = browserTabs.get(browserActive);
            st.put("url", cur == null || cur.getUrl() == null ? "" : cur.getUrl());
            st.put("canBack", cur != null && cur.canGoBack());
            st.put("canFwd", cur != null && cur.canGoForward());
            st.put("loading", cur != null && cur.getProgress() < 100);
            final String js = "window.__browserState&&window.__browserState(" + st.toString() + ")";
            webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
        } catch (Throwable ignored) {}
    }

    private void ensureBrowserFab() {
        if (browserFab != null) return;
        // 图标规范（Wind 定）：只用矢量图，不用字形/emoji——剪刀 VectorDrawable
        browserFab = new android.widget.ImageView(this);
        browserFab.setImageResource(R.drawable.ic_scissors);
        browserFab.setContentDescription("网页操作");
        int pad = dp2px(13);
        browserFab.setPadding(pad, pad, pad, pad);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        bg.setColor(0xF5FFFFFF);
        bg.setStroke(dp2px(1), 0x1A1C1917);
        browserFab.setBackground(bg);
        browserFab.setColorFilter(0xFF1C1917);
        browserFab.setElevation(dp2px(4));
        int sz = dp2px(50);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(sz, sz);
        lp.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.END;
        int m = dp2px(16);
        lp.setMargins(0, 0, m, m);
        browserFab.setLayoutParams(lp);
        browserFab.setOnClickListener(v -> {
            if (webView != null) webView.evaluateJavascript("window.__browserFab&&window.__browserFab()", null);
        });
    }

    private void browserMount() {
        WebView cur = browserTabs.get(browserActive);
        /* 已挂载同一 WebView 时绝不拆装：removeAllViews+addView 会让 WebView
           瞬间失焦，网页输入框刚唤起的系统键盘会立刻被打掉（v0.52.0 修）。
           browserShow 每次矩形同步都走这里，尺寸变化只改 browserBox 的
           LayoutParams 即可，子视图原地缩放。 */
        if (cur != null && cur.getParent() == browserBox) {
            ensureBrowserFab();
            if (browserFab != null) {
                if (browserFab.getParent() != browserBox) browserBox.addView(browserFab);
                else browserFab.bringToFront();
            }
            return;
        }
        browserBox.removeAllViews();
        if (cur != null) {
            if (cur.getParent() != null) ((android.view.ViewGroup) cur.getParent()).removeView(cur);
            browserBox.addView(cur, new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        }
        ensureBrowserFab();
        browserBox.addView(browserFab);
    }

    private void browserShow(float x, float y, float w, float h) {
        browserVisible = true;
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(dp2px(w), dp2px(h));
        lp.leftMargin = dp2px(x);
        lp.topMargin = dp2px(y);
        browserBox.setLayoutParams(lp);
        browserMount();
        if (browserCustomView == null) browserBox.setVisibility(android.view.View.VISIBLE);
    }

    private void showBrowserCustomView(android.view.View view, WebChromeClient.CustomViewCallback cb) {
        showBrowserCustomView(view, cb, false);
    }

    /* 视频全屏（v0.37.0）：默认只占所在区域——浏览器标签的视频进 browserBox（其矩形
       本就由 JS 按分屏摆位）；主 WebView 的视频（B 站外壳）按 JS 同步的 bili-view 矩形
       摆进 browserFullBox。右上角悬浮钮在分屏全屏与真全屏之间切换。 */
    private void showBrowserCustomView(android.view.View view, WebChromeClient.CustomViewCallback cb, boolean fromMain) {
        if (browserCustomView != null) { try { cb.onCustomViewHidden(); } catch (Throwable ignored) {} return; }
        browserCustomView = view;
        browserCustomCb = cb;
        fsFromMain = fromMain;
        fsTrueFull = fromMain && videoPaneRect == null;
        fsToggleBtn = buildFsToggleBtn();
        if (fsTrueFull) fsToggleBtn.setVisibility(android.view.View.GONE);
        fsAttach();
    }

    /** 按当前模式把全屏视图与切换钮挂到正确的父容器 */
    private void fsAttach() {
        if (browserCustomView == null) return;
        android.view.ViewParent p1 = browserCustomView.getParent();
        if (p1 instanceof android.view.ViewGroup) ((android.view.ViewGroup) p1).removeView(browserCustomView);
        if (fsToggleBtn != null) {
            android.view.ViewParent p2 = fsToggleBtn.getParent();
            if (p2 instanceof android.view.ViewGroup) ((android.view.ViewGroup) p2).removeView(fsToggleBtn);
        }
        android.widget.FrameLayout host;
        android.widget.FrameLayout.LayoutParams lp;
        float d = getResources().getDisplayMetrics().density;
        if (fsTrueFull) {
            host = browserFullBox;
            lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT);
            browserFullBox.setVisibility(android.view.View.VISIBLE);
        } else if (!fsFromMain) {
            host = browserBox;
            lp = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT);
        } else {
            host = browserFullBox;
            lp = new android.widget.FrameLayout.LayoutParams(
                    Math.round(videoPaneRect[2] * d), Math.round(videoPaneRect[3] * d));
            lp.leftMargin = Math.round(videoPaneRect[0] * d);
            lp.topMargin = Math.round(videoPaneRect[1] * d);
            browserFullBox.setVisibility(android.view.View.VISIBLE);
        }
        host.addView(browserCustomView, lp);
        if (fsToggleBtn != null && fsToggleBtn.getVisibility() == android.view.View.VISIBLE) {
            int s = Math.round(40 * d);
            android.widget.FrameLayout.LayoutParams blp = new android.widget.FrameLayout.LayoutParams(s, s);
            blp.gravity = android.view.Gravity.TOP | android.view.Gravity.END;
            int m = Math.round(10 * d);
            blp.topMargin = m; blp.rightMargin = m;
            host.addView(fsToggleBtn, blp);
        }
        applyImmersive(fsTrueFull);
    }

    private void toggleFsFull() {
        if (browserCustomView == null) return;
        if (fsFromMain && videoPaneRect == null) return;
        fsTrueFull = !fsTrueFull;
        if (fsToggleBtn != null) fsToggleBtn.invalidate();
        fsAttach();
    }

    private void applyImmersive(boolean full) {
        try {
            android.view.View decor = getWindow().getDecorView();
            if (full) {
                if (fsSavedSysUi < 0) fsSavedSysUi = decor.getSystemUiVisibility();
                decor.setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            } else if (fsSavedSysUi >= 0) {
                decor.setSystemUiVisibility(fsSavedSysUi);
                fsSavedSysUi = -1;
            }
        } catch (Throwable ignored) {}
    }

    /** 真全屏切换钮：深色圆钮 + 线条四角图标（全屏时画小框表示可收回） */
    private android.view.View buildFsToggleBtn() {
        android.widget.ImageButton b = new android.widget.ImageButton(this);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        bg.setColor(0x73000000);
        b.setBackground(bg);
        b.setImageDrawable(new android.graphics.drawable.Drawable() {
            @Override public void draw(android.graphics.Canvas canvas) {
                android.graphics.Rect r = getBounds();
                float w = r.width(), h = r.height();
                android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                paint.setColor(0xF2FFFFFF);
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2f, w * 0.055f));
                float inset = fsTrueFull ? 0.31f : 0.24f;
                float ix = w * inset, iy = h * inset, arm = Math.min(w, h) * 0.17f;
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(ix, iy + arm); path.lineTo(ix, iy); path.lineTo(ix + arm, iy);
                path.moveTo(w - ix - arm, iy); path.lineTo(w - ix, iy); path.lineTo(w - ix, iy + arm);
                path.moveTo(w - ix, h - iy - arm); path.lineTo(w - ix, h - iy); path.lineTo(w - ix - arm, h - iy);
                path.moveTo(ix + arm, h - iy); path.lineTo(ix, h - iy); path.lineTo(ix, h - iy - arm);
                canvas.drawPath(path, paint);
            }
            @Override public void setAlpha(int alpha) {}
            @Override public void setColorFilter(android.graphics.ColorFilter f) {}
            @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        });
        b.setContentDescription("Toggle true fullscreen");
        b.setOnClickListener(v -> toggleFsFull());
        return b;
    }

    private void hideBrowserCustomView() {
        if (browserCustomView == null) return;
        android.view.ViewParent p1 = browserCustomView.getParent();
        if (p1 instanceof android.view.ViewGroup) ((android.view.ViewGroup) p1).removeView(browserCustomView);
        if (fsToggleBtn != null) {
            android.view.ViewParent p2 = fsToggleBtn.getParent();
            if (p2 instanceof android.view.ViewGroup) ((android.view.ViewGroup) p2).removeView(fsToggleBtn);
            fsToggleBtn = null;
        }
        browserFullBox.setVisibility(android.view.View.GONE);
        applyImmersive(false);
        if (browserVisible) browserBox.setVisibility(android.view.View.VISIBLE);
        try { browserCustomCb.onCustomViewHidden(); } catch (Throwable ignored) {}
        browserCustomView = null;
        browserCustomCb = null;
        fsTrueFull = false;
    }

    private int createBrowserTab(String url) {
        final int id = ++browserSeq;
        final WebView w = new WebView(this);
        WebSettings set = w.getSettings();
        set.setJavaScriptEnabled(true);
        set.setDomStorageEnabled(true);
        set.setDatabaseEnabled(true);
        set.setMediaPlaybackRequiresUserGesture(false);
        set.setSupportZoom(true);
        set.setBuiltInZoomControls(true);
        set.setDisplayZoomControls(false);
        set.setLoadWithOverviewMode(true);
        set.setUseWideViewPort(true);
        set.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        try { android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(w, true); } catch (Throwable ignored) {}
        w.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView v, String u, android.graphics.Bitmap f) { pushBrowserState(); }
            @Override public void onPageFinished(WebView v, String u) { pushBrowserState(); }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u == null) return false;
                String urlStr = u.toString();
                // B 站视频/空间链接 → 交给页面用自有外壳打开（网页版会强行唤起 App，体验差）
                if (biliShellEnabled && (isBiliVideoUrl(urlStr) || isBiliSpaceUrl(urlStr)) && !browserExempt.contains(id + "|" + urlStr)) {
                    final String js = "window.__biliOpen&&window.__biliOpen(" + org.json.JSONObject.quote(urlStr) + ")";
                    if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
                    return true;
                }
                String sch = u.getScheme();
                if (sch == null || sch.equals("http") || sch.equals("https") || sch.equals("about") || sch.equals("data")) {
                    String host = u.getHost();
                    if (host != null && (host.equals("app.bilibili.com") || host.equals("d.bilibili.com"))) {
                        toastBlockedApp();
                        return true;
                    }
                    return false;
                }
                // 其余非 http 协议（bilibili:// 等唤起链接）一律拦截，不再往外送
                toastBlockedApp();
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && HOST.equals(uri.getHost())) {
                    String path = uri.getPath();
                    if (path == null || path.equals("/")) path = "/browser-home.html";
                    if (path.startsWith("/pdfimg/") || path.startsWith("/inbox/")) {
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    try {
                        InputStream in = getAssets().open("www" + path);
                        return new WebResourceResponse(mimeFor(path), "UTF-8", in);
                    } catch (IOException e) {
                        return new WebResourceResponse("text/plain", "UTF-8",
                                new java.io.ByteArrayInputStream(new byte[0]));
                    }
                }
                return super.shouldInterceptRequest(v, request);
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView v, String title) { browserTabTitles.put(id, title); pushBrowserState(); }
            @Override public void onProgressChanged(WebView v, int p) { pushBrowserState(); }
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                return showFileChooser(cb, params);
            }
            @Override public void onShowCustomView(android.view.View view, CustomViewCallback cb) { showBrowserCustomView(view, cb, false); }
            @Override public void onHideCustomView() { hideBrowserCustomView(); }
        });
        w.setDownloadListener((u, ua, cd, mime, len) -> {
            try {
                android.app.DownloadManager dm = (android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                android.app.DownloadManager.Request r = new android.app.DownloadManager.Request(Uri.parse(u));
                String fn = android.webkit.URLUtil.guessFileName(u, cd, mime);
                r.setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, fn);
                r.setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                String cookies = android.webkit.CookieManager.getInstance().getCookie(u);
                if (cookies != null) r.addRequestHeader("Cookie", cookies);
                if (ua != null) r.addRequestHeader("User-Agent", ua);
                dm.enqueue(r);
                helixToast("开始下载：" + fn);
            } catch (Throwable e) {
                helixToast("下载失败");
            }
        });
        browserTabs.put(id, w);
        if (url != null && !url.isEmpty()) w.loadUrl(url);
        return id;
    }

    private void handleBack() {
        if (webView == null) { finish(); return; }
        if (browserCustomView != null) { hideBrowserCustomView(); return; }
        if (browserVisible) {
            WebView cur = browserTabs.get(browserActive);
            if (cur != null && cur.canGoBack()) { cur.goBack(); return; }
        }
        webView.evaluateJavascript(
                "(window.__notesBack ? window.__notesBack() : false)",
                v -> { if (!"true".equals(v)) finish(); });
    }

    // ================= Telepic（v0.31.0）：局域网双机传图 =================
    // 接收方在本机开一个小 HTTP 服务（19820）+ UDP 发现应答（19821）；
    // 发送方广播发现 → 输接收方屏幕上的 6 位配对码 → /pair 换长期 token 存
    // SharedPreferences，之后 /photo 直传 JPEG 字节。JS 侧经 TelepicBridge
    // 调用，结果统一走 window.__telepicEvt(带 id 的终局事件 + 无 id 的通知)。
    private static final int TP_PORT = 19820;
    private static final int TP_UDP_PORT = 19821;
    private static final int TP_PHOTO_REQUEST = 1007;
    private volatile boolean tpServerOn = false;
    private java.net.ServerSocket tpServerSocket;
    private java.net.DatagramSocket tpUdpSocket;
    private android.net.wifi.WifiManager.MulticastLock tpLock;
    private volatile String tpPairCode = null;
    private volatile long tpPairCodeExp = 0;
    // v0.34.2: 拍照走 FileProvider 文件 + prefs 持久化路径，不再用内存 URI 字段
    private final java.util.Map<Integer, StringBuilder> tpSaveBufs = new java.util.HashMap<>();

    private java.io.File tpDir() {
        java.io.File d = new java.io.File(new java.io.File(getFilesDir(), "plugins"), "telepic");
        if (!d.exists()) d.mkdirs();
        java.io.File in = new java.io.File(d, "inbox");
        if (!in.exists()) in.mkdirs();
        return d;
    }
    private android.content.SharedPreferences tpPrefs() {
        return getSharedPreferences("telepic", MODE_PRIVATE);
    }
    private void tpEvt(org.json.JSONObject evt) {
        final String js = "window.__telepicEvt&&window.__telepicEvt(" + evt.toString() + ")";
        if (webView != null) webView.post(() -> { try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) {} });
    }
    private void tpEvtSimple(String type, String key, String val) {

        try { org.json.JSONObject o = new org.json.JSONObject(); o.put("type", type); if (key != null) o.put(key, val); tpEvt(o); } catch (Throwable ignored) {}
    }

    // ---- Telepic 会话（v0.41.0）：绑定之上的一次性许可。平板（接收端）发起
    // 请求 → 手机（发送端）确认 → 双方进入同一 sessionId；/photo 必须带
    // X-Telepic-Session 且与本机活动会话一致；任一端关闭即失效，绑定不动。
    private volatile String tpSessId = null, tpSessRole = null, tpSessDocId = "", tpSessDocTitle = "", tpSessPeer = "";
    private volatile String tpPendId = null, tpPendDocId = "", tpPendDocTitle = "", tpPendFrom = "";
    private volatile long tpPendExp = 0;
    private volatile String tpOutId = null, tpOutDocId = "", tpOutDocTitle = "";
    private volatile long tpOutExp = 0;
    private void tpSessPersist() {
        android.content.SharedPreferences.Editor e = tpPrefs().edit();
        if (tpSessId == null) { e.remove("sessId").remove("sessRole").remove("sessDocId").remove("sessDocTitle").remove("sessPeer"); }
        else { e.putString("sessId", tpSessId).putString("sessRole", tpSessRole).putString("sessDocId", tpSessDocId).putString("sessDocTitle", tpSessDocTitle).putString("sessPeer", tpSessPeer); }
        e.apply();
    }
    private void tpSessSet(String id, String role, String docId, String docTitle, String peer) {
        tpSessId = id; tpSessRole = role; tpSessDocId = docId; tpSessDocTitle = docTitle; tpSessPeer = peer; tpSessPersist();
    }
    private void tpSessClear() { tpSessId = null; tpSessRole = null; tpSessDocId = ""; tpSessDocTitle = ""; tpSessPeer = ""; tpSessPersist(); }
    private String tpDiscoverPeer(String wantName) {
        try {
            java.net.DatagramSocket sock = new java.net.DatagramSocket();
            sock.setBroadcast(true); sock.setSoTimeout(500);
            byte[] q = "TELEPIC_DISCOVER_V1".getBytes("UTF-8");
            java.util.LinkedHashSet<String> targets = new java.util.LinkedHashSet<>();
            targets.add("255.255.255.255");
            try {
                java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
                while (en.hasMoreElements()) {
                    java.net.NetworkInterface ni = en.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) if (ia.getBroadcast() != null) targets.add(ia.getBroadcast().getHostAddress());
                }
            } catch (Throwable ignored) {}
            for (String t : targets) { try { sock.send(new java.net.DatagramPacket(q, q.length, java.net.InetAddress.getByName(t), TP_UDP_PORT)); } catch (Throwable ignored) {} }
            java.util.HashSet<String> myIps = tpLocalIps();
            java.util.ArrayList<String[]> found = new java.util.ArrayList<>();
            long end = System.currentTimeMillis() + 1800;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < end) {
                java.net.DatagramPacket rp = new java.net.DatagramPacket(buf, buf.length);
                try { sock.receive(rp); } catch (java.net.SocketTimeoutException te) { continue; }
                String msg = new String(rp.getData(), 0, rp.getLength(), "UTF-8");
                if (msg.startsWith("TELEPIC_HERE_V1\n")) {
                    try {
                        org.json.JSONObject dev = new org.json.JSONObject(msg.substring("TELEPIC_HERE_V1\n".length()));
                        String ip = rp.getAddress().getHostAddress();
                        if (myIps.contains(ip)) continue;
                        found.add(new String[]{ dev.optString("name"), ip });
                    } catch (Throwable ignored) {}
                }
            }
            sock.close();
            for (String[] f : found) if (wantName != null && wantName.equals(f[0])) return f[1];
            if (found.size() == 1) return found.get(0)[1];
        } catch (Throwable ignored) {}
        return null;
    }
    private String tpLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }
    private java.util.HashSet<String> tpLocalIps() {
        java.util.HashSet<String> set = new java.util.HashSet<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) set.add(a.getHostAddress());
                }
            }
        } catch (Throwable ignored) {}
        return set;
    }
    private String tpDeviceName() {
        String m = Build.MODEL;
        return m == null || m.isEmpty() ? "Android device" : m;
    }

    private void registerTelepicBridge() {
        webView.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public String deviceName() { return tpDeviceName(); }

            @android.webkit.JavascriptInterface
            public String state() {
                org.json.JSONObject o = new org.json.JSONObject();
                try {
                    o.put("serverOn", tpServerOn);
                    o.put("ip", tpLocalIp());
                    o.put("port", TP_PORT);
                    android.content.SharedPreferences p = tpPrefs();
                    String addr = p.getString("pairedAddr", null);
                    if (addr != null) {
                        org.json.JSONObject pr = new org.json.JSONObject();
                        pr.put("addr", addr); pr.put("port", p.getInt("pairedPort", TP_PORT)); pr.put("name", p.getString("pairedName", ""));
                        o.put("pairedTo", pr);
                    }
                    java.util.Set<String> toks = p.getStringSet("acceptedTokens", new java.util.HashSet<String>());
                    o.put("acceptedCount", toks.size());
                    o.put("sessionReady", p.getString("lastIssuedToken", null) != null);
                    String snd = p.getString("senderName", null);
                    if (snd != null) o.put("senderName", snd);
                    if (tpSessId != null) { org.json.JSONObject so = new org.json.JSONObject(); so.put("id", tpSessId); so.put("role", tpSessRole); so.put("docId", tpSessDocId); so.put("docTitle", tpSessDocTitle); so.put("peer", tpSessPeer); o.put("session", so); }
                    if (tpPendId != null && System.currentTimeMillis() < tpPendExp) { org.json.JSONObject po = new org.json.JSONObject(); po.put("sessionId", tpPendId); po.put("docTitle", tpPendDocTitle); po.put("fromName", tpPendFrom); o.put("pending", po); }
                } catch (Throwable ignored) {}
                return o.toString();
            }

            @android.webkit.JavascriptInterface
            public void startServer() { tpStartServer(); }

            @android.webkit.JavascriptInterface
            public void stopServer() { tpStopServer(); }

            @android.webkit.JavascriptInterface
            public void setPairCode(final String code) {
                tpPairCode = code;
                tpPairCodeExp = System.currentTimeMillis() + 10 * 60 * 1000;
            }

            @android.webkit.JavascriptInterface
            public void unpair() {
                tpPrefs().edit().remove("pairedAddr").remove("pairedPort").remove("pairedName").remove("pairedToken").apply();
            }

            @android.webkit.JavascriptInterface
            public void discover(final int id) {
                new Thread(() -> {
                    org.json.JSONObject evt = new org.json.JSONObject();
                    try {
                        evt.put("type", "discover"); evt.put("id", id);
                        org.json.JSONArray found = new org.json.JSONArray();
                        java.net.DatagramSocket sock = new java.net.DatagramSocket();
                        sock.setBroadcast(true); sock.setSoTimeout(600);
                        byte[] q = "TELEPIC_DISCOVER_V1".getBytes("UTF-8");
                        // 目标集：全局广播 + 每块网卡的子网定向广播 + DHCP 网关单播
                        // （热点/AP 场景下 255.255.255.255 常到不了对端，网关就是开热点的那台）
                        java.util.LinkedHashSet<String> targets = new java.util.LinkedHashSet<>();
                        targets.add("255.255.255.255");
                        try {
                            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
                            while (en.hasMoreElements()) {
                                java.net.NetworkInterface ni = en.nextElement();
                                if (!ni.isUp() || ni.isLoopback()) continue;
                                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                                    if (ia.getBroadcast() != null) targets.add(ia.getBroadcast().getHostAddress());
                                }
                            }
                        } catch (Throwable ignored) {}
                        try {
                            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                            android.net.DhcpInfo dh = wm == null ? null : wm.getDhcpInfo();
                            if (dh != null && dh.gateway != 0) {
                                int g = dh.gateway;
                                targets.add((g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff));
                            }
                        } catch (Throwable ignored) {}
                        String myIp = tpLocalIp();
                        java.util.HashSet<String> myIps = tpLocalIps();
                        long end = System.currentTimeMillis() + 2600;
                        java.util.HashSet<String> seen = new java.util.HashSet<>();
                        for (String t : targets) {
                            try { sock.send(new java.net.DatagramPacket(q, q.length, java.net.InetAddress.getByName(t), TP_UDP_PORT)); } catch (Throwable ignored) {}
                        }
                        byte[] buf = new byte[2048];
                        while (System.currentTimeMillis() < end) {
                            if (System.currentTimeMillis() > end - 1400 && seen.isEmpty()) {
                                for (String t : targets) { try { sock.send(new java.net.DatagramPacket(q, q.length, java.net.InetAddress.getByName(t), TP_UDP_PORT)); } catch (Throwable ignored) {} }
                            }
                            java.net.DatagramPacket rp = new java.net.DatagramPacket(buf, buf.length);
                            try { sock.receive(rp); } catch (java.net.SocketTimeoutException te) { continue; }
                            String msg = new String(rp.getData(), 0, rp.getLength(), "UTF-8");
                            if (msg.startsWith("TELEPIC_HERE_V1\n")) {
                                String json = msg.substring("TELEPIC_HERE_V1\n".length());
                                try {
                                    org.json.JSONObject dev = new org.json.JSONObject(json);
                                    dev.put("ip", rp.getAddress().getHostAddress());
                                    if (myIps.contains(dev.optString("ip"))) continue;
                                    String key = dev.optString("ip") + ":" + dev.optInt("port");
                                    if (seen.add(key)) found.put(dev);
                                } catch (Throwable ignored) {}
                            }
                        }
                        sock.close();
                        evt.put("ok", true); evt.put("found", found);
                    } catch (Throwable e) {
                        try { evt.put("ok", false); evt.put("error", String.valueOf(e)); } catch (Throwable ignored) {}
                    }
                    tpEvt(evt);
                }).start();
            }

            @android.webkit.JavascriptInterface
            public void pair(final int id, final String addr, final int port, final String code, final String myName) {
                new Thread(() -> {
                    org.json.JSONObject evt = new org.json.JSONObject();
                    try {
                        evt.put("type", "pair"); evt.put("id", id);
                        org.json.JSONObject req = new org.json.JSONObject();
                        req.put("code", code); req.put("name", myName);
                        String resp = tpHttpPost(addr, port, "/pair", null, req.toString().getBytes("UTF-8"), "application/json");
                        org.json.JSONObject r = new org.json.JSONObject(resp);
                        if (r.optBoolean("ok")) {
                            tpPrefs().edit().putString("pairedAddr", addr).putInt("pairedPort", port)
                                    .putString("pairedName", r.optString("name")).putString("pairedToken", r.optString("token")).apply();
                            evt.put("ok", true); evt.put("name", r.optString("name"));
                        } else {
                            evt.put("ok", false); evt.put("error", r.optString("error", "Pairing rejected"));
                        }
                    } catch (Throwable e) {
                        try { evt.put("ok", false); evt.put("error", String.valueOf(e)); } catch (Throwable ignored) {}
                    }
                    tpEvt(evt);
                }).start();
            }

            @android.webkit.JavascriptInterface
            public void send(final int id, final String namesJson) {
                new Thread(() -> {
                    org.json.JSONObject evt = new org.json.JSONObject();
                    try { evt.put("type", "sendResult"); evt.put("id", id); } catch (Throwable ignored) {}
                    try {
                        android.content.SharedPreferences p = tpPrefs();
                        String addr = p.getString("pairedAddr", null), token = p.getString("pairedToken", null);
                        int port = p.getInt("pairedPort", TP_PORT);
                        if (addr == null || token == null) throw new Exception("Not paired");
                        org.json.JSONArray names = new org.json.JSONArray(namesJson);
                        int total = names.length(), done = 0;
                        for (int i = 0; i < total; i++) {
                            String name = names.getString(i);
                            java.io.File f = new java.io.File(tpDir(), name);
                            if (!f.exists()) throw new Exception("Missing file " + name);
                            byte[] bytes = new byte[(int) f.length()];
                            java.io.FileInputStream in = new java.io.FileInputStream(f);
                            int off = 0; while (off < bytes.length) { int n = in.read(bytes, off, bytes.length - off); if (n < 0) break; off += n; }
                            in.close();
                            String resp = tpHttpPost(addr, port, "/photo", token, bytes, "image/jpeg");
                            org.json.JSONObject r = new org.json.JSONObject(resp);
                            if (!r.optBoolean("ok")) throw new Exception(r.optString("error", "Send rejected"));
                            done++;
                            org.json.JSONObject prog = new org.json.JSONObject();
                            prog.put("type", "sendProgress"); prog.put("id", id); prog.put("progress", true);
                            prog.put("done", done); prog.put("total", total);
                            tpEvt(prog);
                        }
                        evt.put("ok", true); evt.put("sent", done);
                    } catch (Throwable e) {
                        try { evt.put("ok", false); evt.put("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())); } catch (Throwable ignored) {}
                    }
                    tpEvt(evt);
                }).start();
            }


            @android.webkit.JavascriptInterface
            public void sessionRequest(final int id, final String docId, final String docTitle) {
                new Thread(() -> {
                    org.json.JSONObject evt = new org.json.JSONObject();
                    try { evt.put("type", "sessionRequestResult"); evt.put("id", id); } catch (Throwable ignored) {}
                    try {
                        android.content.SharedPreferences p = tpPrefs();
                        String tok = p.getString("lastIssuedToken", null);
                        if (tok == null) throw new Exception("This pairing predates sessions - pair the phone once more");
                        String sid = java.util.UUID.randomUUID().toString();
                        tpOutId = sid; tpOutDocId = docId == null ? "" : docId; tpOutDocTitle = docTitle == null ? "" : docTitle;
                        tpOutExp = System.currentTimeMillis() + 60000;
                        org.json.JSONObject req = new org.json.JSONObject();
                        req.put("sessionId", sid); req.put("docId", tpOutDocId); req.put("docTitle", tpOutDocTitle); req.put("fromName", tpDeviceName());
                        String addr = p.getString("senderAddr", null);
                        String resp = null;
                        if (addr != null) { try { resp = tpHttpPost(addr, TP_PORT, "/session-request", tok, req.toString().getBytes("UTF-8"), "application/json"); } catch (Exception e) { resp = null; } }
                        if (resp == null) {
                            String foundIp = tpDiscoverPeer(p.getString("senderName", null));
                            if (foundIp != null) { addr = foundIp; try { resp = tpHttpPost(addr, TP_PORT, "/session-request", tok, req.toString().getBytes("UTF-8"), "application/json"); } catch (Exception e) { resp = null; } }
                        }
                        if (resp == null) { tpOutId = null; throw new Exception("Phone unreachable - open Helix on the phone, same Wi-Fi"); }
                        org.json.JSONObject r = new org.json.JSONObject(resp);
                        if (r.optBoolean("ok")) { tpPrefs().edit().putString("senderAddr", addr).apply(); evt.put("ok", true); evt.put("peer", p.getString("senderName", "")); }
                        else { tpOutId = null; evt.put("ok", false); evt.put("error", r.optString("error", "Request rejected")); }
                    } catch (Throwable e) {
                        try { evt.put("ok", false); evt.put("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())); } catch (Throwable ignored) {}
                    }
                    tpEvt(evt);
                }).start();
            }

            @android.webkit.JavascriptInterface
            public void sessionRespond(final int id, final String sessionId, final boolean accept) {
                new Thread(() -> {
                    org.json.JSONObject evt = new org.json.JSONObject();
                    try { evt.put("type", "sessionRespondResult"); evt.put("id", id); } catch (Throwable ignored) {}
                    try {
                        if (tpPendId == null || !tpPendId.equals(sessionId)) throw new Exception("No such pending request");
                        if (System.currentTimeMillis() >= tpPendExp) { tpPendId = null; throw new Exception("Request expired"); }
                        android.content.SharedPreferences p = tpPrefs();
                        String addr = p.getString("pairedAddr", null), tok = p.getString("pairedToken", null);
                        if (addr == null || tok == null) throw new Exception("Not paired");
                        String docId = tpPendDocId, docTitle = tpPendDocTitle;
                        org.json.JSONObject req = new org.json.JSONObject();
                        req.put("sessionId", sessionId); req.put("accept", accept);
                        String resp = tpHttpPost(addr, p.getInt("pairedPort", TP_PORT), "/session-response", tok, req.toString().getBytes("UTF-8"), "application/json");
                        org.json.JSONObject r = new org.json.JSONObject(resp);
                        if (!r.optBoolean("ok")) throw new Exception(r.optString("error", "Tablet did not confirm"));
                        tpPendId = null;
                        if (accept) tpSessSet(sessionId, "sender", docId, docTitle, p.getString("pairedName", ""));
                        evt.put("ok", true); evt.put("accept", accept);
                    } catch (Throwable e) {
                        try { evt.put("ok", false); evt.put("error", String.valueOf(e.getMessage() == null ? e : e.getMessage())); } catch (Throwable ignored) {}
                    }
                    tpEvt(evt);
                }).start();
            }

            @android.webkit.JavascriptInterface
            public void sessionClose() {
                new Thread(() -> {
                    try {
                        android.content.SharedPreferences p = tpPrefs();
                        String sid = null, addr = null, tok = null;
                        if (tpSessId != null && "receiver".equals(tpSessRole)) { sid = tpSessId; addr = p.getString("senderAddr", null); tok = p.getString("lastIssuedToken", null); }
                        else if (tpSessId != null && "sender".equals(tpSessRole)) { sid = tpSessId; addr = p.getString("pairedAddr", null); tok = p.getString("pairedToken", null); }
                        else if (tpOutId != null) { sid = tpOutId; addr = p.getString("senderAddr", null); tok = p.getString("lastIssuedToken", null); }
                        tpSessClear(); tpOutId = null; tpPendId = null;
                        if (addr != null && tok != null && sid != null) {
                            org.json.JSONObject req = new org.json.JSONObject(); req.put("sessionId", sid);
                            try { tpHttpPost(addr, TP_PORT, "/session-close", tok, req.toString().getBytes("UTF-8"), "application/json"); } catch (Throwable ignored) {}
                        }
                    } catch (Throwable ignored) {}
                    tpEvtSimple("sessionClosed", "by", "me");
                }).start();
            }
            @android.webkit.JavascriptInterface
            public void takePhoto(final int id) {
                runOnUiThread(() -> {
                    try {
                        // 图库兜底需要读图权限（API 33+ 运行时申请一次）；主路线 FileProvider 不依赖它
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            try { requestPermissions(new String[]{android.Manifest.permission.READ_MEDIA_IMAGES}, 2001); } catch (Throwable ignored) {}
                        }
                        java.io.File dir = tpDir();
                        String name = System.currentTimeMillis() + ".jpg";
                        java.io.File f = new java.io.File(dir, name);
                        Uri uri = TpFileProvider.uriFor(name);
                        Intent intent = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
                        intent.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri);
                        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        intent.setClipData(android.content.ClipData.newRawUri("telepic-photo", uri));
                        tpPrefs().edit().putInt("photoCbId", id).putString("photoPath", f.getAbsolutePath())
                                .putString("photoName", name).putLong("photoT0", System.currentTimeMillis()).apply();
                        startActivityForResult(intent, TP_PHOTO_REQUEST);
                    } catch (Throwable e) {
                        org.json.JSONObject evt = new org.json.JSONObject();
                        try { evt.put("type", "scan"); evt.put("id", id); evt.put("ok", false); evt.put("error", String.valueOf(e)); } catch (Throwable ignored) {}
                        tpEvt(evt);
                    }
                });
            }


            @android.webkit.JavascriptInterface
            public String fileList() {
                org.json.JSONArray arr = new org.json.JSONArray();
                try {
                    java.io.File d = tpDir();
                    java.io.File[] root = d.listFiles();
                    if (root != null) for (java.io.File f : root) {
                        if (f.isFile()) { org.json.JSONObject o = new org.json.JSONObject(); o.put("name", f.getName()); o.put("size", f.length()); o.put("mtime", f.lastModified()); o.put("inbox", false); arr.put(o); }
                    }
                    java.io.File[] inbox = new java.io.File(d, "inbox").listFiles();
                    if (inbox != null) for (java.io.File f : inbox) {
                        if (f.isFile()) { org.json.JSONObject o = new org.json.JSONObject(); o.put("name", "inbox/" + f.getName()); o.put("size", f.length()); o.put("mtime", f.lastModified()); o.put("inbox", true); arr.put(o); }
                    }
                } catch (Throwable ignored) {}
                return arr.toString();
            }

            @android.webkit.JavascriptInterface
            public void fileDelete(final String name) {
                try {
                    java.io.File base = tpDir();
                    java.io.File f = new java.io.File(base, name);
                    String baseCanon = base.getCanonicalPath();
                    String prefix = baseCanon.endsWith(java.io.File.separator) ? baseCanon : baseCanon + java.io.File.separator;
                    if (f.getCanonicalPath().startsWith(prefix) && f.isFile()) f.delete();
                } catch (Throwable ignored) {}
            }

            @android.webkit.JavascriptInterface
            public void fileSaveBegin(final int id, final String name) {
                String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
                tpSaveBufs.put(id, new StringBuilder());
                tpPrefs().edit().putString("saveName" + id, System.currentTimeMillis() + "-" + safe).apply();
            }

            @android.webkit.JavascriptInterface
            public void fileSaveChunk(final int id, final String b64) {
                StringBuilder sb = tpSaveBufs.get(id);
                if (sb != null && b64 != null) sb.append(b64);
            }

            @android.webkit.JavascriptInterface
            public void fileSaveEnd(final int id) {
                org.json.JSONObject evt = new org.json.JSONObject();
                try {
                    evt.put("type", "saved"); evt.put("id", id);
                    StringBuilder sb = tpSaveBufs.remove(id);
                    String name = tpPrefs().getString("saveName" + id, null);
                    if (sb == null || name == null) throw new Exception("No data");
                    byte[] bytes = android.util.Base64.decode(sb.toString(), android.util.Base64.DEFAULT);
                    java.io.File f = new java.io.File(tpDir(), name);
                    java.io.FileOutputStream out = new java.io.FileOutputStream(f);
                    out.write(bytes); out.close();
                    evt.put("ok", true); evt.put("name", name);
                } catch (Throwable e) {
                    try { evt.put("ok", false); evt.put("error", String.valueOf(e)); } catch (Throwable ignored) {}
                }
                tpEvt(evt);
            }
        }, "TelepicBridge");
    }

    // 拍照成品顺带发布一份到系统图库（Pictures/Telepic），失败静默
    private void tpPublishToGallery(java.io.File f) {
        try {
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "telepic-" + f.getName());
            v.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29) {
                v.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Telepic");
                v.put(android.provider.MediaStore.Images.Media.IS_PENDING, 1);
            }
            Uri u = getContentResolver().insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (u == null) return;
            java.io.OutputStream os = getContentResolver().openOutputStream(u);
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            byte[] buf = new byte[16384]; int n;
            while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            fis.close(); if (os != null) os.close();
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues v2 = new android.content.ContentValues();
                v2.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(u, v2, null, null);
            }
        } catch (Throwable ignored) {}
    }

    // 兜底：相机无视 EXTRA_OUTPUT 把照片存进自己图库时，取 sinceMs 之后最新一张抄回暂存区。
    // recentOnly（取消回执时）只认 120 秒内新增的，防止误抓无关照片。
    private java.io.File tpGrabRecentPhoto(long sinceMs, boolean recentOnly) {
        android.database.Cursor c = null;
        try {
            Uri coll = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] proj = { android.provider.MediaStore.Images.Media._ID, android.provider.MediaStore.Images.Media.DATE_ADDED };
            c = getContentResolver().query(coll, proj,
                    android.provider.MediaStore.Images.Media.DATE_ADDED + " >= ?",
                    new String[]{ String.valueOf(sinceMs / 1000) },
                    android.provider.MediaStore.Images.Media.DATE_ADDED + " DESC");
            if (c == null || !c.moveToFirst()) return null;
            long addedSec = c.getLong(1);
            if (recentOnly && System.currentTimeMillis() / 1000 - addedSec > 120) return null;
            Uri u = android.content.ContentUris.withAppendedId(coll, c.getLong(0));
            java.io.InputStream in = getContentResolver().openInputStream(u);
            if (in == null) return null;
            java.io.File f = new java.io.File(tpDir(), System.currentTimeMillis() + ".jpg");
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            byte[] buf = new byte[16384]; int n; long total = 0;
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
            out.close(); in.close();
            if (total > 0) return f;
            f.delete();
        } catch (Throwable ignored) {} finally { if (c != null) c.close(); }
        return null;
    }

    private String tpHttpPost(String addr, int port, String path, String token, byte[] body, String ctype) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("http://" + addr + ":" + port + path).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(30000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        if (token != null) c.setRequestProperty("X-Telepic-Token", token);
        if (path.equals("/photo") && tpSessId != null) c.setRequestProperty("X-Telepic-Session", tpSessId);
        c.setRequestProperty("Content-Type", ctype);
        c.setFixedLengthStreamingMode(body.length);
        java.io.OutputStream out = c.getOutputStream();
        out.write(body); out.close();
        int code = c.getResponseCode();
        java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String resp = "";
        if (in != null) {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
            resp = new String(baos.toByteArray(), "UTF-8");
        }
        if (resp.isEmpty()) resp = "{\"ok\":false,\"error\":\"HTTP " + code + "\"}";
        return resp;
    }

    private synchronized void tpStartServer() {
        if (tpServerOn) return;
        try {
            tpServerSocket = new java.net.ServerSocket(TP_PORT);
            tpServerOn = true;
            tpSessClear(); tpPendId = null; tpOutId = null;
            try {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) { tpLock = wm.createMulticastLock("telepic"); tpLock.setReferenceCounted(false); tpLock.acquire(); }
            } catch (Throwable ignored) {}
            new Thread(() -> {
                while (tpServerOn && tpServerSocket != null && !tpServerSocket.isClosed()) {
                    try {
                        final java.net.Socket s = tpServerSocket.accept();
                        new Thread(() -> tpHandleConn(s)).start();
                    } catch (Throwable e) { if (!tpServerOn) break; }
                }
            }).start();
            new Thread(() -> tpUdpLoop()).start();
            tpEvtSimple("server", "on", "1");
        } catch (Throwable e) {
            tpServerOn = false;
            tpEvtSimple("serverError", "error", String.valueOf(e));
        }
    }

    private synchronized void tpStopServer() {
        tpServerOn = false;
        try { if (tpServerSocket != null) tpServerSocket.close(); } catch (Throwable ignored) {}
        try { if (tpUdpSocket != null) tpUdpSocket.close(); } catch (Throwable ignored) {}
        try { if (tpLock != null && tpLock.isHeld()) tpLock.release(); } catch (Throwable ignored) {}
        tpEvtSimple("server", "on", "0");
    }

    private void tpUdpLoop() {
        try {
            tpUdpSocket = new java.net.DatagramSocket(TP_UDP_PORT);
            tpUdpSocket.setBroadcast(true);
            byte[] buf = new byte[1024];
            while (tpServerOn) {
                java.net.DatagramPacket pkt = new java.net.DatagramPacket(buf, buf.length);
                try { tpUdpSocket.receive(pkt); } catch (Throwable e) { break; }
                String msg = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                boolean fromSelf = pkt.getAddress() != null && pkt.getAddress().getHostAddress() != null && tpLocalIps().contains(pkt.getAddress().getHostAddress());
                if (msg.startsWith("TELEPIC_DISCOVER_V1") && !fromSelf) {
                    org.json.JSONObject dev = new org.json.JSONObject();
                    dev.put("ip", tpLocalIp()); dev.put("port", TP_PORT); dev.put("name", tpDeviceName());
                    byte[] resp = ("TELEPIC_HERE_V1\n" + dev.toString()).getBytes("UTF-8");
                    tpUdpSocket.send(new java.net.DatagramPacket(resp, resp.length, pkt.getAddress(), pkt.getPort()));
                }
            }
        } catch (Throwable ignored) {}
    }

    private void tpHandleConn(java.net.Socket s) {
        try {
            s.setSoTimeout(30000);
            java.io.InputStream in = s.getInputStream();
            java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
            int b; int state = 0;
            while ((b = in.read()) >= 0) {
                head.write(b);
                if (state == 0 && b == '\r') state = 1;
                else if (state == 1 && b == '\n') state = 2;
                else if (state == 2 && b == '\r') state = 3;
                else if (state == 3 && b == '\n') break;
                else state = 0;
                if (head.size() > 65536) break;
            }
            String headers = new String(head.toByteArray(), "UTF-8");
            String[] lines = headers.split("\r\n");
            String path = lines.length > 0 && lines[0].split(" ").length > 1 ? lines[0].split(" ")[1] : "/";
            int len = 0; String token = null; String sessHdr = null;
            for (String ln : lines) {
                String low = ln.toLowerCase();
                if (low.startsWith("content-length:")) { try { len = Integer.parseInt(ln.substring(15).trim()); } catch (Throwable ignored) {} }
                if (low.startsWith("x-telepic-token:")) token = ln.substring(16).trim();
                if (low.startsWith("x-telepic-session:")) sessHdr = ln.substring(18).trim();
            }
            org.json.JSONObject resp = new org.json.JSONObject();
            if (path.equals("/pair")) {
                byte[] body = tpReadN(in, len);
                org.json.JSONObject req = new org.json.JSONObject(new String(body, "UTF-8"));
                String code = req.optString("code");
                if (tpPairCode != null && tpPairCode.equals(code) && System.currentTimeMillis() < tpPairCodeExp) {
                    String tok = java.util.UUID.randomUUID().toString();
                    java.util.Set<String> set = new java.util.HashSet<>(tpPrefs().getStringSet("acceptedTokens", new java.util.HashSet<String>()));
                    set.add(tok);
                    tpPrefs().edit().putStringSet("acceptedTokens", set).apply();
                    tpPairCode = null;
                    try { tpPrefs().edit().putString("lastIssuedToken", tok).putString("senderAddr", s.getInetAddress().getHostAddress()).putString("senderName", req.optString("name")).apply(); } catch (Throwable ignored) {}
                    resp.put("ok", true); resp.put("token", tok); resp.put("name", tpDeviceName());
                } else {
                    resp.put("ok", false); resp.put("error", "Wrong or expired code");
                }
            } else if (path.equals("/ping")) {
                resp.put("ok", true); resp.put("name", tpDeviceName());
            } else if (path.equals("/photo")) {
                java.util.Set<String> set = tpPrefs().getStringSet("acceptedTokens", new java.util.HashSet<String>());
                if (token == null || !set.contains(token)) {
                    resp.put("ok", false); resp.put("error", "Unauthorized");
                    tpWriteResp(s, 403, resp.toString());
                    s.close(); return;
                }
                if (tpSessId == null || sessHdr == null || !tpSessId.equals(sessHdr) || !"receiver".equals(tpSessRole)) {
                    resp.put("ok", false); resp.put("error", "No active session - the tablet must request one first");
                    tpWriteResp(s, 403, resp.toString());
                    s.close(); return;
                }
                try { tpPrefs().edit().putString("senderAddr", s.getInetAddress().getHostAddress()).apply(); } catch (Throwable ignored) {}
                java.io.File f = new java.io.File(new java.io.File(tpDir(), "inbox"), System.currentTimeMillis() + ".jpg");
                java.io.FileOutputStream out = new java.io.FileOutputStream(f);
                byte[] buf = new byte[16384]; int remain = len;
                while (remain > 0) { int n = in.read(buf, 0, Math.min(buf.length, remain)); if (n < 0) break; out.write(buf, 0, n); remain -= n; }
                out.close();
                resp.put("ok", true); resp.put("name", "inbox/" + f.getName());
                org.json.JSONObject evt = new org.json.JSONObject();
                evt.put("type", "received"); evt.put("name", "inbox/" + f.getName()); evt.put("size", f.length());
                tpWriteResp(s, 200, resp.toString());
                s.close();
                tpEvt(evt);
                return;
            } else if (path.equals("/session-request")) {
                byte[] body = tpReadN(in, len);
                String pairedTok = tpPrefs().getString("pairedToken", null);
                if (pairedTok == null || token == null || !pairedTok.equals(token)) {
                    resp.put("ok", false); resp.put("error", "Not your paired receiver");
                    tpWriteResp(s, 403, resp.toString()); s.close(); return;
                }
                org.json.JSONObject req = new org.json.JSONObject(new String(body, "UTF-8"));
                if (tpSessId != null) { resp.put("ok", false); resp.put("error", "A session is already active"); }
                else if (tpPendId != null && System.currentTimeMillis() < tpPendExp) { resp.put("ok", false); resp.put("error", "Another request is pending"); }
                else {
                    tpPendId = req.optString("sessionId"); tpPendDocId = req.optString("docId"); tpPendDocTitle = req.optString("docTitle"); tpPendFrom = req.optString("fromName");
                    tpPendExp = System.currentTimeMillis() + 60000;
                    resp.put("ok", true);
                    org.json.JSONObject evt = new org.json.JSONObject();
                    evt.put("type", "sessionRequest"); evt.put("sessionId", tpPendId); evt.put("docId", tpPendDocId); evt.put("docTitle", tpPendDocTitle); evt.put("fromName", tpPendFrom);
                    tpWriteResp(s, 200, resp.toString()); s.close(); tpEvt(evt); return;
                }
            } else if (path.equals("/session-response")) {
                byte[] body = tpReadN(in, len);
                java.util.Set<String> set = tpPrefs().getStringSet("acceptedTokens", new java.util.HashSet<String>());
                if (token == null || !set.contains(token)) {
                    resp.put("ok", false); resp.put("error", "Unauthorized");
                    tpWriteResp(s, 403, resp.toString()); s.close(); return;
                }
                org.json.JSONObject req = new org.json.JSONObject(new String(body, "UTF-8"));
                String sid = req.optString("sessionId");
                if (tpOutId == null || !tpOutId.equals(sid) || System.currentTimeMillis() >= tpOutExp) {
                    resp.put("ok", false); resp.put("error", "No matching request (expired?)");
                } else {
                    boolean acc = req.optBoolean("accept");
                    String docId = tpOutDocId, docTitle = tpOutDocTitle;
                    tpOutId = null;
                    if (acc) tpSessSet(sid, "receiver", docId, docTitle, tpPrefs().getString("senderName", ""));
                    resp.put("ok", true);
                    org.json.JSONObject evt = new org.json.JSONObject();
                    evt.put("type", "sessionDecision"); evt.put("accept", acc); evt.put("sessionId", sid);
                    tpWriteResp(s, 200, resp.toString()); s.close(); tpEvt(evt); return;
                }
            } else if (path.equals("/session-close")) {
                byte[] body = tpReadN(in, len);
                java.util.Set<String> set = tpPrefs().getStringSet("acceptedTokens", new java.util.HashSet<String>());
                String pairedTok = tpPrefs().getString("pairedToken", null);
                boolean auth = token != null && (set.contains(token) || token.equals(pairedTok));
                if (!auth) {
                    resp.put("ok", false); resp.put("error", "Unauthorized");
                    tpWriteResp(s, 403, resp.toString()); s.close(); return;
                }
                org.json.JSONObject req = new org.json.JSONObject(new String(body, "UTF-8"));
                String sid = req.optString("sessionId");
                boolean wasSess = sid != null && sid.equals(tpSessId);
                boolean wasPend = sid != null && sid.equals(tpPendId);
                boolean wasOut = sid != null && sid.equals(tpOutId);
                if (wasSess) tpSessClear();
                if (wasPend) tpPendId = null;
                if (wasOut) tpOutId = null;
                resp.put("ok", true);
                tpWriteResp(s, 200, resp.toString()); s.close();
                if (wasSess) tpEvtSimple("sessionClosed", "by", "peer");
                if (wasPend) tpEvtSimple("sessionRequestCancelled", null, null);
                return;
            } else {
                resp.put("ok", false); resp.put("error", "Unknown path");
            }
            tpWriteResp(s, 200, resp.toString());
            s.close();
        } catch (Throwable e) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private byte[] tpReadN(java.io.InputStream in, int len) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int remain = len;
        while (remain > 0) { int n = in.read(buf, 0, Math.min(buf.length, remain)); if (n < 0) break; baos.write(buf, 0, n); remain -= n; }
        return baos.toByteArray();
    }

    private void tpWriteResp(java.net.Socket s, int code, String body) throws Exception {
        byte[] bytes = body.getBytes("UTF-8");
        String head = "HTTP/1.1 " + code + " OK\r\nContent-Type: application/json\r\nContent-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n";
        java.io.OutputStream out = s.getOutputStream();
        out.write(head.getBytes("UTF-8")); out.write(bytes); out.flush();
    }


    @Override
    public void onBackPressed() {
        handleBack();
    }

    /* ================= Jetpack Ink 硬件低延迟书写层（v1.8.129，方案 2B） =================
       用 Google 官方 androidx.ink InProgressStrokesView（硬件前缓冲渲染）+
       androidx.input MotionEventPredictor（系统触控预测）承接画笔模式下的 STYLUS 笔迹。
       只拦截画笔模式可写区内的手写笔事件；手指、双指缩放、菜单弹窗全部透传给 WebView。
       抬笔后通过 onStrokesFinished 把成品点列交回 JS 落库，待 JS 同帧上屏后按 seq 精确
       移除对应湿墨，零闪烁、不改老数据、默认关闭可随时与 Web 引擎对比。 */
    // 218 experiment: four horizontal lines moved down 1.8 px in the 1920-high
    // recording (~3 physical px). Confine this to the measured configuration.
    static int previewShiftPx(boolean eligible, String model, float vw, float vh, float dpr) {
        return eligible && "25091RP04C".equalsIgnoreCase(model) && vw == 776f && vh == 1163f
            && Math.abs(dpr - 2.75f) < 0.001f ? 3 : 0;
    }

    private final class NativeInkView extends android.widget.FrameLayout {
        private final androidx.ink.authoring.InProgressStrokesView inProgressView;
        private final androidx.input.motionprediction.MotionEventPredictor predictor;
        private androidx.ink.brush.BrushFamily helixPenFamily;
        private androidx.ink.brush.BrushFamily helixHlFamily;
        private float famPr = -1f;
        private float inkStab = 0.5f;
        private boolean isHighlighter = false;
        private boolean initOk = false;
        private boolean eagerInited = false;

        private volatile boolean enabled = false;
        private volatile boolean active = false;
        private float rectL, rectT, rectR, rectB;
        private float webVw = 0f, webVh = 0f, webDpr = 0f;
        private final java.util.List<float[]> excl = new java.util.ArrayList<>();
        private int inkColor = 0xFF1C1917;
        private float widthCss = 3.2f;

        private boolean drawing = false;
        private int activePid = -1;
        private float lastViewX = 0f, lastViewY = 0f;
        private float smoothX = 0f, smoothY = 0f;
        // Causal smoothing in time units, independent of how Android batches samples.
        private long smoothTime;
        private float strokeStability;
        private android.view.MotionEvent filtered(android.view.MotionEvent ev,int idx,boolean up) {
            if (strokeStability<=0.05f) return ev;
            android.view.MotionEvent.PointerProperties prop=new android.view.MotionEvent.PointerProperties();
            ev.getPointerProperties(idx,prop);
            android.view.MotionEvent.PointerCoords c=new android.view.MotionEvent.PointerCoords();
            android.view.MotionEvent.PointerCoords[] cs={c};
            android.view.MotionEvent result=null;
            int n=ev.getHistorySize();
            for(int j=up?n:0;j<=n;j++){
                long t=j<n?ev.getHistoricalEventTime(j):ev.getEventTime();
                if(j<n) ev.getHistoricalPointerCoords(idx,j,c); else ev.getPointerCoords(idx,c);
                float dt=Math.max(1f,Math.min(48f,t-smoothTime));
                smoothTime=t;
                float dx=c.x-smoothX,dy=c.y-smoothY;
                float distance=(float)Math.hypot(dx,dy);
                float heavy=isHighlighter?0f:Math.max(0f,(strokeStability-0.5f)/2.5f);
                float tau=strokeStability*10f+90f*heavy*heavy;
                float alpha=dt/(dt+tau);
                // Bound lag, including on rapid direction changes. Never snap to raw UP.
                float maxLag=cssToViewScale()*(1.5f+3.5f*strokeStability+36f*heavy*heavy);
                if(distance>maxLag) alpha=Math.max(alpha,1f-maxLag/distance);
                smoothX+=dx*alpha; smoothY+=dy*alpha;
                c.x=smoothX;c.y=smoothY;
                if(result==null) result=android.view.MotionEvent.obtain(ev.getDownTime(),t,
                    up?android.view.MotionEvent.ACTION_UP:android.view.MotionEvent.ACTION_MOVE,1,
                    new android.view.MotionEvent.PointerProperties[]{prop},cs,ev.getMetaState(),ev.getButtonState(),
                    ev.getXPrecision(),ev.getYPrecision(),ev.getDeviceId(),ev.getEdgeFlags(),ev.getSource(),ev.getFlags());
                else result.addBatch(t,cs,ev.getMetaState());
            }
            return result;
        }
        private androidx.ink.authoring.InProgressStrokeId currentStrokeId = null;
        private int seqGen = 0;
        // Bridge reads counters only. The stroke maps belong to the Android UI thread.
        private volatile int queued, finished, timedOut, stale, bulk, failed, cleared, ready;
        private int requestedShift;
        private volatile int previewYpx;
        private void syncPreviewShift() {
            // Do not reposition the shared wet layer while any stroke is visible.
            if (drawing || !started.isEmpty() || !pendingIds.isEmpty() || requestedShift == previewYpx) return;
            inProgressView.setTranslationY(requestedShift);
            previewYpx = requestedShift;
        }
        private boolean compareInk;
        private final java.util.Set<Integer> compareSeq=new java.util.HashSet<>();
        private final class StrokeStart {
            final int token = ++seqGen;
            final boolean compare=compareInk && !isHighlighter;
            final long time = android.os.SystemClock.uptimeMillis();
            final float sx = viewToCssX(), sy = viewToCssY(), dx, dy;
            final String geometry;
            StrokeStart() {
                int[] self = new int[2], web = new int[2];
                // MotionEvent coordinates belong to this parent. Never feed the child's
                // display-only translation back into points, outlines or page hit testing.
                NativeInkView.this.getLocationInWindow(self);
                if (webView != null) webView.getLocationInWindow(web);
                dx = (self[0] - web[0]) * sx;
                dy = (self[1] - web[1]) * sy;
                int[] wet=new int[2];
                inProgressView.getLocationInWindow(wet);
                geometry="{downMs:"+time+",parent:["+self[0]+","+self[1]+"],web:["+web[0]+","+web[1]+
                    "],wet:["+wet[0]+","+wet[1]+"],webSize:["+webView.getWidth()+","+webView.getHeight()+
                    "],wetSize:["+inProgressView.getWidth()+","+inProgressView.getHeight()+"],scale:["+sx+","+sy+
                    "],compareMs:"+(compare?650:0)+",translationY:"+inProgressView.getTranslationY()+"}";
            }
        }
        private final java.util.Map<androidx.ink.authoring.InProgressStrokeId,StrokeStart> started = new java.util.HashMap<>();
        private volatile long lastClearMs, maxClearMs;
        private final java.util.Map<Integer,Long> finishTimes = new java.util.HashMap<>();
        private final java.util.Map<Integer,Long> ackTimes=new java.util.HashMap<>(), readyTimes=new java.util.HashMap<>();
        private final java.util.ArrayDeque<String> handoffs=new java.util.ArrayDeque<>();
        private synchronized void recordHandoff(int seq,Long finish) {
            if(handoffs.size()>=50)handoffs.removeFirst();
            handoffs.addLast(seq+"/"+finish+"/"+ackTimes.remove(seq)+"/"+readyTimes.remove(seq)+"/"+android.os.SystemClock.uptimeMillis());
        }
        private synchronized String handoffReport(){
            return "\nHandoff ms (seq/finish/jsAck/visualReady/remove, uptime): "+String.join(" ",handoffs);
        }
        String diagSummary() {
            return "ready=" + initOk + " activeAtShare=" + active + " finished=" + finished
                + " previewYpxAtShare=" + previewYpx
                + " pending=" + queued + " visualReady=" + ready + " cleared=" + cleared + " timeout=" + timedOut
                + " staleAck=" + stale + " bulk=" + bulk + " failures=" + failed
                + " finishToClearMs(last/max)=" + lastClearMs + "/" + maxClearMs + handoffReport();
        }
        private final java.util.Map<Integer, androidx.ink.authoring.InProgressStrokeId> seqToId = new java.util.HashMap<>();
        private final java.util.Set<androidx.ink.authoring.InProgressStrokeId> pendingIds = new java.util.HashSet<>();

        NativeInkView(android.content.Context ctx) {
            super(ctx);
            androidx.ink.authoring.InProgressStrokesView ipv = null;
            androidx.input.motionprediction.MotionEventPredictor pred = null;
            androidx.ink.brush.BrushFamily fam = null;
            try {
                ipv = new androidx.ink.authoring.InProgressStrokesView(ctx);
                ipv.setHandoffDebounceTimeMs(0L);
                ipv.setVisibility(android.view.View.GONE);
                addView(ipv, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
                ipv.addFinishedStrokesListener(new androidx.ink.authoring.InProgressStrokesFinishedListener() {
                    @Override
                    public void onStrokesFinished(java.util.Map<androidx.ink.authoring.InProgressStrokeId, androidx.ink.strokes.Stroke> finishedStrokes) {
                        handleStrokesFinished(finishedStrokes);
                    }
                });
                pred = androidx.input.motionprediction.MotionEventPredictor.newInstance(this);
                fam = buildHelixPenFamily(0.70f);
                helixHlFamily = buildHelixHlFamily();
                initOk = true;
            } catch (Throwable ignored) {
                initOk = false;
            }
            this.inProgressView = ipv;
            this.predictor = pred;
            this.helixPenFamily = fam;
            this.famPr = 0.70f;
        }

        private androidx.ink.brush.BrushFamily buildHelixHlFamily() {
            try {
                androidx.ink.brush.BrushTip tip = new androidx.ink.brush.BrushTip.Builder()
                    .setScaleX(1.0f)
                    .setScaleY(1.0f)
                    .setCornerRounding(1.0f)
                    .build();
                return new androidx.ink.brush.BrushFamily(tip);
            } catch (Throwable ignored) {
                return androidx.ink.brush.StockBrushes.marker();
            }
        }

        private androidx.ink.brush.BrushFamily buildHelixPenFamily(float prRange) {
            try {
                float pr=Math.max(0f,Math.min(1f,prRange));
                float minScale=1f-.9f*pr;
                java.util.List<androidx.ink.brush.BrushBehavior> list = new java.util.ArrayList<>(1);
                if (pr > 0f) {
                    list.add(new androidx.ink.brush.BrushBehavior.Builder()
                        .setSource(androidx.ink.brush.BrushBehavior.Source.NORMALIZED_PRESSURE)
                        .setTarget(androidx.ink.brush.BrushBehavior.Target.SIZE_MULTIPLIER)
                        .setSourceValueRangeStart(0.0f)
                        .setSourceValueRangeEnd(1.0f)
                        .setTargetModifierRangeStart(minScale)
                        .setTargetModifierRangeEnd(1.00f)
                        .setSourceOutOfRangeBehavior(androidx.ink.brush.BrushBehavior.OutOfRange.CLAMP)
                        .setResponseCurve(new androidx.ink.brush.EasingFunction.CubicBezier(.25f,.25f,.75f,.75f))
                        .setResponseTimeMillis(12L)
                        .build());
                }
                androidx.ink.brush.BrushTip tip = new androidx.ink.brush.BrushTip.Builder()
                    .setScaleX(1.0f)
                    .setScaleY(1.0f)
                    .setCornerRounding(1.0f)
                    .setBehaviors(list)
                    .build();
                return new androidx.ink.brush.BrushFamily(tip);
            } catch (Throwable ignored) {
                return androidx.ink.brush.StockBrushes.pressurePen();
            }
        }

        void applyConfig(String json) {
            if (!initOk || inProgressView == null) return;
            try {
                org.json.JSONObject o = new org.json.JSONObject(json);
                active = o.optBoolean("active", false);
                enabled = o.optBoolean("on", active);
                rectL = (float) o.optDouble("l", 0);
                rectT = (float) o.optDouble("t", 0);
                rectR = (float) o.optDouble("r", 0);
                rectB = (float) o.optDouble("b", 0);
                float vw = (float) o.optDouble("vw", 0);
                float vh = (float) o.optDouble("vh", 0);
                float dpr = (float) o.optDouble("dpr", 0);
                if (vw > 10f && vh > 10f) { webVw = vw; webVh = vh; }
                if (dpr > 0.2f && dpr < 10f) { webDpr = dpr; }
                requestedShift = previewShiftPx(o.optBoolean("previewTest", false), Build.MODEL, vw, vh, dpr);
                compareInk=o.optBoolean("compareInk",false);
                syncPreviewShift();
                widthCss = (float)o.optDouble("w",3.2);
                if(!Float.isFinite(widthCss)||widthCss<=0f) widthCss=3.2f;
                isHighlighter = "highlighter".equals(o.optString("tool", "pen"));
                float pr = (float) o.optDouble("pr", 0.70);
                inkStab = Math.max(0f, Math.min(3.0f, (float) o.optDouble("st", 0.5)));
                if (Math.abs(pr-famPr)>.0001f) {
                    famPr=pr;
                    helixPenFamily=buildHelixPenFamily(pr);
                }
                String col = o.optString("c", "#1c1917");
                try {
                    int cInt = android.graphics.Color.parseColor(col);
                    inkColor = isHighlighter ? ((cInt & 0x00FFFFFF) | 0x6B000000) : cInt;
                } catch (Throwable ignored) {}
                excl.clear();
                org.json.JSONArray ex = o.optJSONArray("ex");
                if (ex != null) {
                    for (int i = 0; i < ex.length(); i++) {
                        org.json.JSONArray r = ex.optJSONArray(i);
                        if (r != null && r.length() == 4) {
                            excl.add(new float[]{
                                (float) r.optDouble(0), (float) r.optDouble(1),
                                (float) r.optDouble(2), (float) r.optDouble(3)
                            });
                        }
                    }
                }
                if (enabled) {
                    if (inProgressView.getVisibility() != android.view.View.VISIBLE) {
                        inProgressView.setVisibility(android.view.View.VISIBLE);
                    }
                    if (!eagerInited) {
                        eagerInited = true;
                        try { inProgressView.eagerInit(); } catch (Throwable ignored) {}
                    }
                } else {
                    if (!drawing) {
                        clearInk();
                        try { inProgressView.cancelUnfinishedStrokes(); } catch (Throwable ignored) {}
                        if (inProgressView.getVisibility() != android.view.View.GONE) {
                            inProgressView.setVisibility(android.view.View.GONE);
                        }
                    }
                }
                // A transient overlay stops new input. Pending strokes still own their handoff.
            } catch (Throwable ignored) {}
        }

        void clearSeq(int seq) {
            if (!initOk || inProgressView == null) return;
            compareSeq.remove(seq);
            androidx.ink.authoring.InProgressStrokeId id = seqToId.remove(seq);
            if (id != null) {
                pendingIds.remove(id);
                Long start = finishTimes.remove(seq);
                queued = pendingIds.size();
                if (start != null) {
                    lastClearMs = android.os.SystemClock.uptimeMillis() - start;
                    maxClearMs = Math.max(maxClearMs, lastClearMs);
                }
                try {
                    java.util.Set<androidx.ink.authoring.InProgressStrokeId> one = new java.util.HashSet<>(1);
                    one.add(id);
                    inProgressView.removeFinishedStrokes(one);
                    recordHandoff(seq,start);
                    cleared++;
                } catch (Throwable ignored) { failed++; }
            } else { stale++; }
            syncPreviewShift();
        }

        void clearInk() {
            if (!initOk || inProgressView == null) return;
            if (!pendingIds.isEmpty()) {
                try {
                    inProgressView.removeFinishedStrokes(new java.util.HashSet<>(pendingIds));
                } catch (Throwable ignored) {}
                bulk += pendingIds.size();
                queued = 0;
                finishTimes.clear();
                ackTimes.clear();readyTimes.clear(); compareSeq.clear();
                pendingIds.clear();
                seqToId.clear();
            }
        }

        void release() {
            if (inProgressView != null) {
                try { inProgressView.cancelUnfinishedStrokes(); } catch (Throwable ignored) {}
                try { clearInk(); } catch (Throwable ignored) {}
                try { inProgressView.clearFinishedStrokesListeners(); } catch (Throwable ignored) {}
            }
        }

        private float cssScale() {
            float sc = 0f;
            try { if (webView != null) sc = webView.getScale(); } catch (Throwable ignored) {}
            return sc > 0.1f ? sc : (density > 0.1f ? density : 1f);
        }

        private float viewToCssX() {
            /* v1.8.164：Chromium 内部严格按 1/devicePixelRatio 映射物理像素→CSS 像素；
               window.innerWidth 会向上取整（如 3200/2.75=1163.636→1164），用 webVw/w 会引入 ~1px 位移 */
            if (webDpr > 0.2f) return 1f / webDpr;
            int w = webView != null ? webView.getWidth() : getWidth();
            return (w > 0 && webVw > 10f) ? (webVw / (float) w) : (1f / cssScale());
        }

        private float viewToCssY() {
            if (webDpr > 0.2f) return 1f / webDpr;
            int h = webView != null ? webView.getHeight() : getHeight();
            return (h > 0 && webVh > 10f) ? (webVh / (float) h) : (1f / cssScale());
        }

        private float cssToViewScale() {
            if (webDpr > 0.2f) return webDpr;
            int w = webView != null ? webView.getWidth() : getWidth();
            return (w > 0 && webVw > 10f) ? ((float) w / webVw) : cssScale();
        }

        private boolean inWritable(float cssX, float cssY) {
            if (cssX < rectL || cssX > rectR || cssY < rectT || cssY > rectB) return false;
            for (int i = 0; i < excl.size(); i++) {
                float[] r = excl.get(i);
                if (cssX >= r[0] && cssX <= r[2] && cssY >= r[1] && cssY <= r[3]) return false;
            }
            return true;
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent ev) {
            if (!initOk || inProgressView == null) return false;
            int action = ev.getActionMasked();
            if (!drawing) {
                if (!active || action != android.view.MotionEvent.ACTION_DOWN) return false;
                if (ev.getToolType(0) != android.view.MotionEvent.TOOL_TYPE_STYLUS) return false;
                float cx = ev.getX(0) * viewToCssX(), cy = ev.getY(0) * viewToCssY();
                if (!inWritable(cx, cy)) return false;
                try {
                    syncPreviewShift();
                    if (inProgressView.getVisibility() != android.view.View.VISIBLE) {
                        inProgressView.setVisibility(android.view.View.VISIBLE);
                    }
                    if (predictor != null) predictor.record(ev);
                    int pid = ev.getPointerId(0);
                    float sizePx=widthCss*cssToViewScale();
                    float eps=Math.min(0.08f,sizePx*.025f);
                    androidx.ink.brush.BrushFamily useFam = isHighlighter
                        ? (helixHlFamily != null ? helixHlFamily : androidx.ink.brush.StockBrushes.marker())
                        : (helixPenFamily != null ? helixPenFamily : androidx.ink.brush.StockBrushes.pressurePen());
                    androidx.ink.brush.Brush brush = androidx.ink.brush.Brush.createWithColorIntArgb(
                        useFam, (compareInk && !isHighlighter) ? 0xFF00B8EB : inkColor, sizePx, eps);
                    currentStrokeId = inProgressView.startStroke(ev, pid, brush);
                    StrokeStart start = new StrokeStart();
                    started.put(currentStrokeId, start);
                    activePid = pid;
                    lastViewX = ev.getX(0);
                    lastViewY = ev.getY(0);
                    smoothX = lastViewX;
                    smoothY = lastViewY;
                    smoothTime=ev.getEventTime();
                    strokeStability=isHighlighter?Math.max(inkStab,.9f):inkStab;
                    drawing = true;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    if (webView != null) {
                        try {
                            webView.evaluateJavascript("window.__onNativePenDown&&window.__onNativePenDown(" + start.token
                                + "," + (cx + start.dx) + "," + (cy + start.dy) + "," + previewYpx + "," + start.geometry + ")", null);
                        } catch (RuntimeException ex) { failed++; }
                    }
                    return true;
                } catch (Throwable ignored) {
                    drawing = false;
                    activePid = -1;
                    currentStrokeId = null;
                    return false;
                }
            }

            if (currentStrokeId == null) {
                drawing = false;
                activePid = -1;
                return false;
            }

            int idx = ev.findPointerIndex(activePid);
            if (idx < 0) {
                if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                    started.remove(currentStrokeId);
                    try { inProgressView.cancelStroke(currentStrokeId, ev); } catch (Throwable ignored) {}
                    drawing = false; activePid = -1; currentStrokeId = null;
                }
                return true;
            }

            if (action == android.view.MotionEvent.ACTION_MOVE) {
                try {
                    android.view.MotionEvent sample=filtered(ev,idx,false);
                    try { inProgressView.addToStroke(sample,activePid,currentStrokeId,null); }
                    finally { if(sample!=ev) sample.recycle(); }
                } catch (Throwable ignored) { failed++; }
                return true;
            }

            if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_POINTER_UP) {
                if (action == android.view.MotionEvent.ACTION_POINTER_UP && ev.getPointerId(ev.getActionIndex()) != activePid) {
                    return true;
                }
                try {
                    android.view.MotionEvent sample=filtered(ev,idx,true);
                    try { inProgressView.finishStroke(sample,activePid,currentStrokeId); }
                    finally { if(sample!=ev) sample.recycle(); }
                } catch (Throwable ignored) { failed++; started.remove(currentStrokeId); }
                drawing = false;
                activePid = -1;
                currentStrokeId = null;
                return true;
            }

            if (action == android.view.MotionEvent.ACTION_CANCEL) {
                started.remove(currentStrokeId);
                try {
                    inProgressView.cancelStroke(currentStrokeId, ev);
                } catch (Throwable ignored) {}
                drawing = false;
                activePid = -1;
                currentStrokeId = null;
                return true;
            }
            return true;
        }

        private void handleStrokesFinished(java.util.Map<androidx.ink.authoring.InProgressStrokeId, androidx.ink.strokes.Stroke> finishedStrokes) {
            if (finishedStrokes == null || finishedStrokes.isEmpty()) return;
            androidx.ink.strokes.StrokeInput si = new androidx.ink.strokes.StrokeInput();
            for (java.util.Map.Entry<androidx.ink.authoring.InProgressStrokeId, androidx.ink.strokes.Stroke> entry : finishedStrokes.entrySet()) {
                final androidx.ink.authoring.InProgressStrokeId id = entry.getKey();
                androidx.ink.strokes.Stroke stroke = entry.getValue();
                if (id == null) continue;
                StrokeStart start = started.remove(id);
                if (start == null) { failed++; start = new StrokeStart(); }
                float sx = start.sx, sy = start.sy, offX = start.dx, offY = start.dy;
                long dur = Math.max(1L, android.os.SystemClock.uptimeMillis() - start.time);
                androidx.ink.strokes.StrokeInputBatch batch = stroke != null ? stroke.getInputs() : null;
                int n = batch != null ? batch.getSize() : 0;
                if (n <= 0 || webView == null) {
                    try {
                        java.util.Set<androidx.ink.authoring.InProgressStrokeId> drop = new java.util.HashSet<>(1);
                        drop.add(id);
                        inProgressView.removeFinishedStrokes(drop);
                    } catch (Throwable ignored) {}
                    continue;
                }
                final int seq = start.token;
                pendingIds.add(id);
                seqToId.put(seq, id);
                if(start.compare) compareSeq.add(seq);
                finishTimes.put(seq, android.os.SystemClock.uptimeMillis());
                queued = pendingIds.size();
                finished++;
                StringBuilder sb = new StringBuilder(n * 20 + 4);
                sb.append('[');
                for (int i = 0; i < n; i++) {
                    batch.populate(i, si);
                    if (i > 0) sb.append(',');
                    float cx = si.getX() * sx + offX;
                    float cy = si.getY() * sy + offY;
                    float p = si.hasPressure() ? Math.max(0.05f, Math.min(1f, si.getPressure())) : 0.5f;
                    sb.append('[').append(Math.round(cx * 100f) / 100f)
                      .append(',').append(Math.round(cy * 100f) / 100f)
                      .append(',').append(Math.round(p * 1000f) / 1000f).append(']');
                }
                sb.append(']');
                StringBuilder ob = new StringBuilder(256);
                ob.append('[');
                try {
                    androidx.ink.geometry.PartitionedMesh shape = stroke.getShape();
                    if (shape != null) {
                        androidx.ink.geometry.MutableVec mv = new androidx.ink.geometry.MutableVec();
                        int rgCount = shape.getRenderGroupCount();
                        boolean firstRing = true;
                        for (int rg = 0; rg < rgCount; rg++) {
                            int oc = shape.getOutlineCount(rg);
                            for (int oi = 0; oi < oc; oi++) {
                                int vc = shape.getOutlineVertexCount(rg, oi);
                                if (vc < 3) continue;
                                if (!firstRing) ob.append(',');
                                firstRing = false;
                                ob.append('[');
                                for (int vi = 0; vi < vc; vi++) {
                                    shape.populateOutlinePosition(rg, oi, vi, mv);
                                    if (vi > 0) ob.append(',');
                                    ob.append(Math.round((mv.getX() * sx + offX) * 1000f) / 1000f)
                                      .append(',')
                                      .append(Math.round((mv.getY() * sy + offY) * 1000f) / 1000f);
                                }
                                ob.append(']');
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    failed++;
                    ob.setLength(1); // Discard partial JSON. The input points still allow a fallback.
                }
                ob.append(']');
                final String js = "window.__nativeInkCommit&&window.__nativeInkCommit(" + sb.toString() + ",false," + dur + "," + seq + "," + ob.toString() + ")";
                webView.post(() -> {
                    try { webView.evaluateJavascript(js, null); } catch (Throwable ignored) { clearSeq(seq); }
                });
                postDelayed(() -> {
                    if (seqToId.containsKey(seq)) { timedOut++; clearSeq(seq); }
                }, 1500L);
            }
        }
    }
}
