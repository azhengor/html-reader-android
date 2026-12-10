package com.kebiao.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewClientCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用 HTML 阅读器。
 *
 * 核心设计：把用户选中的 HTML 文件 / 文件夹复制到 App 私有目录，
 * 再用 WebView 通过虚拟域名加载。
 *
 * 为什么不用 file://
 *   file:// 下每个页面是独立 opaque origin：
 *     · localStorage 按文件隔离 → 页面的「本地进度」无法跨页累计
 *     · KaTeX 字体等资源易被拦 / 跨目录相对路径失效
 *   统一映射到同一个虚拟域名后：
 *     · 所有页面同源，localStorage 全局共享，行为与电脑上完全一致
 *     · 相对路径（../assets/…）按原样工作，HTML 无需任何改动
 *     · 依然是纯本地拦截，零网络流量
 *
 * 为什么用 WebViewAssetLoader 而不是自写 shouldInterceptRequest
 *   1) 域名用 appassets.androidplatform.net —— Google 保留域名，
 *      不会有真实 DNS 查询（之前用的 local.docs 其实是 Google 的真实顶级域名）
 *   2) 官方保证主文档也被拦截。自写版本在部分 ROM / 重定向场景下
 *      主文档请求不走 shouldInterceptRequest → 请求真的发出去 → 黑屏
 */
public class MainActivity extends Activity {

    private static final int REQ_TREE = 1001;
    private static final int REQ_FILE = 1002;
    private static final int REQ_OPEN_JSON = 1003;
    private static final int REQ_CREATE_JSON = 1004;

    /** 虚拟域名（Google 保留域名，不会走公网 DNS） */
    static final String HOST = "appassets.androidplatform.net";
    static final String ORIGIN = "https://" + HOST;
    /** 虚拟路径前缀 */
    static final String BASE = "/docs/";
    /** 源代码仓库地址（显示在「关于」里，说明本 APK 的来源） */
    static final String REPO_URL = "https://github.com/" + BuildConfig.GITHUB_OWNER
            + "/" + BuildConfig.GITHUB_REPO;

    private WebView web;
    private DocSource current;          // 当前打开的文档源
    /** 本地内容映射器 */
    private DocsPathHandler pathHandler;
    private WebViewAssetLoader assetLoader;
    /** 当前待打开的入口文件（用于失败降级） */
    private File pendingEntry;
    private String pendingRel;
    /** 是否已尝试过降级 */
    private boolean fallbackTried;
    private final Map<String, String> mimeCache = new HashMap<>();

    /** 已导入文档的持久化信息（用于「最近打开」） */
    private RecentStore recent;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);

        recent = new RecentStore(this);

        // 本地内容映射：虚拟路径 → App 私有目录
        pathHandler = new DocsPathHandler(this);
        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler(BASE, pathHandler)
                .build();

        web = new WebView(this);
        web.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout rootView = new FrameLayout(this);
        rootView.addView(web);
        setContentView(rootView);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage：页面自己的存储（阅读进度等）
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        // ---- 像浏览器一样自适应视口 ----
        // useWideViewPort : 页面宽度按设备实际宽度（CSS px）计算，而非物理像素
        // loadWithOverviewMode : 内容比视口窄时自动缩放到合适比例（浏览器的“适应屏幕”）
        // 两者配合 = 手机竖屏不放大、平板横屏铺满、桌面宽屏不过度拉伸
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        // 双指缩放像浏览器一样可用（只是放大，不重排布局）
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            s.setSafeBrowsingEnabled(false);
        }
        CookieManager.getInstance().setAcceptCookie(true);

        web.addJavascriptInterface(new JsBridge(), "NativeHost");
        web.setWebViewClient(new LocalClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                android.util.Log.d("HtmlReader", cm.message() + " @" + cm.lineNumber());
                return true;
            }
        });
        WebView.setWebContentsDebuggingEnabled(true);

        // 启动：若有最近记录直接恢复，否则显示选择页
        String last = recent.lastDir();
        if (last != null && new File(last).isDirectory()) {
            File root = new File(last);
            File entry = null;
            String ent = recent.lastEntry();
            if (ent != null) {
                File f = new File(root, ent);
                if (f.isFile()) entry = f;
            }
            if (entry == null) entry = DocSource.findEntryIn(root, recent.lastTitle());
            openRoot(root, recent.lastTitle(), entry);
        } else {
            showStartScreen();
        }
    }

    // ------------------------------------------------------------------
    // 启动页 / 菜单
    // ------------------------------------------------------------------

    private void showStartScreen() {
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><html><head><meta charset='utf-8'>");
        sb.append("<meta name='viewport' content='width=device-width,initial-scale=1'>");
        sb.append("<style>");
        sb.append("*{box-sizing:border-box}");
        sb.append("body{margin:0;font-family:-apple-system,system-ui,'PingFang SC','Microsoft YaHei',sans-serif;");
        sb.append("background:#f8fafc;color:#0f172a}");
        sb.append(".box{padding:32px 20px;max-width:720px;margin:0 auto}");
        sb.append("h1{color:#1e293b;font-size:24px;margin:0 0 12px}");
        sb.append("p{color:#475569;line-height:1.75;margin:0 0 8px}");
        sb.append(".acts{margin-top:20px;display:flex;flex-direction:column;gap:12px}");
        sb.append(".acts.row{flex-direction:row;flex-wrap:wrap}");
        sb.append("button{flex:1 1 220px;min-height:50px;padding:14px 20px;font-size:16px;font-family:inherit;");
        sb.append("border-radius:12px;border:1px solid #cbd5e1;background:#fff;color:#0f172a;cursor:pointer}");
        sb.append("button:active{background:#e2e8f0}");
        sb.append("h2{color:#334155;margin-top:28px;font-size:16px}");
        sb.append(".rec{display:flex;flex-wrap:wrap;gap:8px;margin-top:10px}");
        sb.append(".rec a{display:inline-block;padding:10px 14px;min-height:44px;line-height:24px;");
        sb.append("background:#fff;border:1px solid #e2e8f0;border-radius:10px;color:#2563eb;text-decoration:none}");
        // 横屏：两栏排布，充分利用横向空间
        sb.append("@media (orientation:landscape) and (min-width:760px){");
        sb.append(".box{max-width:1100px;padding:40px 32px}");
        sb.append(".cols{display:grid;grid-template-columns:1fr 1fr;gap:32px;align-items:start}");
        sb.append("h1{font-size:28px}");
        sb.append("}");
        sb.append("</style></head><body><div class='box'><div class='cols'>");
        sb.append("<div><h1>📄 HTML 阅读器</h1>");
        sb.append("<p>本应用可以打开手机 / 平板存储中的<b>任何</b> HTML 文件或文件夹，");
        sb.append("并在应用内正常显示与交互（脚本、样式、公式、进度记录等全部可用）。</p>");
        sb.append("<p style='color:#64748b;font-size:14px'>内容完全离线运行，不会上传任何文件。</p>");
        sb.append("<div class='acts row'>");
        sb.append(button("📂 打开文件夹", "NativeHost.pickFolder()"));
        sb.append(button("📄 打开单个 HTML 文件", "NativeHost.pickFile()"));
        sb.append("</div></div>");
        sb.append("<div>");
        if (!recent.list().isEmpty()) {
            sb.append("<h2>最近打开</h2><div class='rec'>");
            for (RecentStore.Item it : recent.list()) {
                sb.append("<a href='#' onclick=\"NativeHost.openRecent('")
                        .append(it.id).append("');return false;\">📁 ")
                        .append(esc(it.title)).append("</a>");
            }
            sb.append("</div>");
        } else {
            sb.append("<h2>使用提示</h2>");
            sb.append("<p style='color:#64748b;font-size:14px'>把网页或网页文件夹拷到设备上，");
            sb.append("然后点上方按钮选择它即可。选「文件夹」可保留原有的相对路径与资源引用。</p>");
        }
        sb.append("</div></div></div></body></html>");
        web.loadDataWithBaseURL(ORIGIN + BASE, sb.toString(), "text/html", "utf-8", null);
    }

    private static String button(String label, String onclick) {
        return "<button onclick=\"" + onclick + "\">" + label + "</button>";
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void showMenu() {
        String[] items = {
                "📂 打开文件夹",
                "📄 打开单个 HTML 文件",
                "📑 本文档内的页面列表",
                "⬅️ 返回起始页",
                "💾 导出进度（备份到文件）",
                "📥 导入进度（从文件恢复）",
                "ℹ️  关于"
        };
        new AlertDialog.Builder(this)
                .setTitle("菜单")
                .setItems(items, (d, w) -> {
                    switch (w) {
                        case 0: pickFolder(); break;
                        case 1: pickFile(); break;
                        case 2: showPageList(); break;
                        case 3: showStartScreen(); break;
                        case 4: exportProgress(); break;
                        case 5: importProgress(); break;
                        case 6: showAbout(); break;
                    }
                })
                .show();
    }

    private void showAbout() {
        new AlertDialog.Builder(this)
                .setTitle("关于")
                .setMessage("HTML 阅读器 · 通用版\n" +
                        "版本 " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")\n\n" +
                        "· 打开手机存储中任意 HTML 文件或文件夹\n" +
                        "· 虚拟域名 " + ORIGIN + "，保证同源与 localStorage 共享\n" +
                        "· 纯本地运行，无网络请求\n" +
                        "· 支持进度记录导出/导入（与电脑同步）\n\n" +
                        "开源项目 · MIT 许可证\n" +
                        "源代码仓库：\n" + REPO_URL + "\n\n" +
                        "本应用不含任何预置内容，也不收集任何信息。")
                .setPositiveButton("好", null)
                .setNeutralButton("复制仓库地址", (d, w) -> copyRepoUrl())
                .show();
    }

    /** 复制仓库地址，方便用户查看源码 / 提 Issue */
    private void copyRepoUrl() {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("repo", REPO_URL));
                toast("仓库地址已复制");
            }
        } catch (Exception e) {
            toast("复制失败：" + e.getMessage());
        }
    }

    private void showPageList() {
        if (current == null) { toast("尚未打开文档"); return; }
        final List<File> pages = current.listPages();
        if (pages.isEmpty()) { toast("该目录中没有 HTML 页面"); return; }
        final String[] names = new String[pages.size()];
        for (int i = 0; i < pages.size(); i++) {
            names[i] = current.root.toPath().relativize(pages.get(i).toPath()).toString().replace('\\', '/');
        }
        new AlertDialog.Builder(this)
                .setTitle("文档内页面（" + pages.size() + "）")
                .setItems(names, (d, w) -> openFile(pages.get(w)))
                .show();
    }

    // ------------------------------------------------------------------
    // 文件选择
    // ------------------------------------------------------------------

    void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e) {
            toast("无法打开文件夹选择器");
        }
    }

    void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"text/html", "application/xhtml+xml", "text/plain", "text/*", "*/*"});
        try {
            startActivityForResult(i, REQ_FILE);
        } catch (Exception e) {
            toast("无法打开文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (req == REQ_TREE) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            final String name = DocSource.queryName(this, uri);
            toast("正在导入…");
            android.util.Log.i("HtmlReader", "导入文件夹 uri=" + uri + " name=" + name);
            new Thread(() -> {
                String err = null;
                DocSource src = null;
                File dest = new File(getFilesDir(), "docs/" + System.currentTimeMillis());
                try {
                    dest.mkdirs();
                    src = DocSource.fromTree(this, uri, dest, name);
                } catch (Exception e) {
                    err = e.getMessage();
                    android.util.Log.e("HtmlReader", "导入文件夹失败: " + e, e);
                    // 失败时清掉半成品目录，避免堆积垃圾
                    DocSource.deleteQuietly(dest);
                }
                final DocSource f = src;
                final String e2 = err;
                runOnUiThread(() -> {
                    if (e2 != null) { toast("导入失败：" + e2); return; }
                    if (f == null) { toast("导入失败：未读取到内容"); return; }
                    recent.add(f.root.getAbsolutePath(), f.title, f.entryRel);
                    openRoot(f.root, f.title, f.findEntry());
                });
            }).start();

        } else if (req == REQ_FILE) {
            final String name = DocSource.queryName(this, uri);
            toast("正在导入…");
            android.util.Log.i("HtmlReader", "导入单文件 uri=" + uri + " name=" + name);
            new Thread(() -> {
                String err = null;
                DocSource src = null;
                File dest = new File(getFilesDir(), "docs/" + System.currentTimeMillis());
                try {
                    dest.mkdirs();
                    src = DocSource.fromSingleFile(this, uri, dest, name);
                } catch (Exception e) {
                    err = e.getMessage();
                    android.util.Log.e("HtmlReader", "导入单文件失败: " + e, e);
                    DocSource.deleteQuietly(dest);
                }
                final DocSource f = src;
                final String e2 = err;
                runOnUiThread(() -> {
                    if (e2 != null) { toast("导入失败：" + e2); return; }
                    if (f == null) { toast("导入失败：未读取到内容"); return; }
                    recent.add(f.root.getAbsolutePath(), f.title, f.entryRel);
                    openRoot(f.root, f.title, f.findEntry());
                });
            }).start();

        } else if (req == REQ_OPEN_JSON) {
            importProgressFrom(uri);

        } else if (req == REQ_CREATE_JSON) {
            exportProgressTo(uri);
        }
    }

    // ------------------------------------------------------------------
    // 打开
    // ------------------------------------------------------------------

    private void openRoot(File root, String title, File entry) {
        current = new DocSource(root, title, true);
        // 告诉映射器当前文档根目录，后续所有虚拟路径都从这里解析
        if (pathHandler != null) pathHandler.setBaseDir(root);
        if (entry == null) {
            toast("该目录中没有可显示的 HTML");
            showStartScreen();
            return;
        }
        openFile(entry);
    }

    private void openFile(File f) {
        if (current == null) {
            current = new DocSource(f.getParentFile(), f.getName(), true);
            if (pathHandler != null) pathHandler.setBaseDir(current.root);
        }
        String rel = current.root.toPath().relativize(f.toPath()).toString().replace('\\', '/');
        if (rel.isEmpty()) rel = "index.html";
        pendingEntry = f;
        pendingRel = rel;
        fallbackTried = false;
        // 从 file:// 降级状态切回来：重新关掉文件访问，走虚拟域名
        restoreVirtualDomainMode();
        web.loadUrl(ORIGIN + BASE + rel);
        injectMenuButton();
    }

    /**
     * 恢复成「纯虚拟域名」模式。
     * 降级到 file:// 时会打开文件访问权限，这里关掉，
     * 避免 file:// 的跨目录访问能力一直开着。
     */
    private void restoreVirtualDomainMode() {
        try {
            WebSettings s = web.getSettings();
            s.setAllowFileAccess(false);
            s.setAllowFileAccessFromFileURLs(false);
            s.setAllowUniversalAccessFromFileURLs(false);
        } catch (Exception ignored) { }
    }

    /**
     * 保底方案：如果虚拟域名加载失败（少数 ROM 上主文档请求没被拦截，
     * 或 WebView 版本异常），改用 file:// 直接加载本地文件。
     * 此时 localStorage 不跨页共享，但至少能看到内容。
     */
    private void openViaFileScheme(File f) {
        try {
            web.getSettings().setAllowFileAccess(true);
            web.getSettings().setAllowFileAccessFromFileURLs(true);
            web.getSettings().setAllowUniversalAccessFromFileURLs(true);
            android.net.Uri u = android.net.Uri.fromFile(f);
            android.util.Log.w("HtmlReader", "降级到 file:// 加载 " + u);
            web.loadUrl(u.toString());
            injectMenuButton();
            // 给用户明确反馈，避免「以为又是坏了」
            toast("已用兼容模式打开（部分功能受限）");
        } catch (Exception e) {
            toast("无法打开该文件：" + e.getMessage());
        }
    }

    /** 打开最近记录 */
    void openRecent(String id) {
        for (RecentStore.Item it : recent.list()) {
            if (it.id.equals(id)) {
                File root = new File(it.path);
                if (!root.isDirectory()) { toast("文件已不存在"); return; }
                File entry = null;
                if (it.entry != null) {
                    File f = new File(root, it.entry);
                    if (f.isFile()) entry = f;
                }
                if (entry == null) entry = DocSource.findEntryIn(root, it.title);
                openRoot(root, it.title, entry);
                return;
            }
        }
    }

    /** 注入原生菜单按钮 */
    private void injectMenuButton() {
        String js =
                "(function(){if(document.getElementById('htmlreader-btn'))return;" +
                "var b=document.createElement('div');" +
                "b.id='htmlreader-btn';" +
                "b.textContent='☰';" +
                "b.style.cssText='position:fixed;right:10px;bottom:calc(10px + env(safe-area-inset-bottom));z-index:2147483647;width:46px;height:46px;border-radius:23px;background:linear-gradient(135deg,#2563eb,#06b6d4);color:#fff;font-size:22px;line-height:46px;text-align:center;box-shadow:0 4px 14px rgba(0,0,0,.35);';" +
                "b.onclick=function(){try{NativeHost.openMenu();}catch(e){}};" +
                "document.body.appendChild(b);})();";
        web.evaluateJavascript(js, null);
    }

    // ------------------------------------------------------------------
    // 资源映射（由 WebViewAssetLoader + DocsPathHandler 完成）
    // ------------------------------------------------------------------

    private class LocalClient extends WebViewClientCompat {

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (request == null) return null;
            Uri u = request.getUrl();
            if (u == null || !HOST.equals(u.getHost())) return null;
            // 交给 WebViewAssetLoader：官方保证主文档与子资源都会被拦截
            return serveLocal(u);
        }

        /** 旧版重载（部分 ROM / 老 WebView 只走这条路径） */
        @SuppressWarnings("deprecation")
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
            if (url == null) return null;
            Uri u = Uri.parse(url);
            if (!HOST.equals(u.getHost())) return null;
            return serveLocal(u);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (request == null) return false;
            return handleUrl(request.getUrl());
        }

        /** 旧版重载 */
        @SuppressWarnings("deprecation")
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url == null) return false;
            return handleUrl(Uri.parse(url));
        }

        private boolean handleUrl(Uri u) {
            if (u == null) return false;
            String sch = u.getScheme();

            // ---- file:// 降级模式：必须放行内部跳转 ----
            // 降级到 file:// 后，页面里的 <a href="sub/page.html"> 是 file:// 相对链接。
            // 早期版本在这里既不匹配 HOST、scheme 也不是 http/https，
            // 直接 return true 把导航拦下来却什么都不做 → 页面纹丝不动 →
            // 用户看到「点了没反应」。这里显式放行。
            if ("file".equals(sch)) {
                return false;
            }

            if (HOST.equals(u.getHost())) {
                // 同 host 的虚拟域名导航：放行给 WebView 自己处理。
                // 但要顺手更新 pendingEntry —— 否则一旦后面触发降级，
                // 打开的会是最初那个入口页，而不是用户点的这一页。
                trackNavigation(u);
                return false;
            }
            // 外部链接交给系统浏览器
            if ("http".equals(sch) || "https".equals(sch)) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
            }
            return true;
        }

        /**
         * 跟踪用户点击后的导航目标，把 pendingEntry 更新成即将打开的那个文件。
         *
         * 背景：pendingEntry 只在 openFile()（App 主动打开）里赋值。
         * 用户点击页面内部的 <a> 走的是 WebView 内部导航，openFile() 不会被调用，
         * pendingEntry 会一直停留在最初打开的首页。
         * 一旦发生降级，openViaFileScheme(pendingEntry) 打开的就是首页 ——
         * 表现为「点了小节，页面又弹回首页」。
         */
        private void trackNavigation(Uri u) {
            if (current == null || pathHandler == null) return;
            try {
                String p = u.getPath();
                if (p == null) return;
                String prefix = BASE;
                if (!p.startsWith(prefix)) return;
                String rel = p.substring(prefix.length());
                if (rel.isEmpty()) rel = "index.html";
                File f = pathHandler.resolveInBase(rel);
                if (f != null && f.isFile()) {
                    pendingEntry = f;
                    pendingRel = current.root.toPath().relativize(f.toPath())
                            .toString().replace('\\', '/');
                    fallbackTried = false;
                }
            } catch (Exception ignored) { }
        }

        /** 主文档 HTTP 错误（如 404） */
        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                        android.webkit.WebResourceResponse errorResponse) {
            super.onReceivedHttpError(view, request, errorResponse);
            if (request == null || !request.isForMainFrame()) return;
            int code = 0;
            try { code = errorResponse.getStatusCode(); } catch (Exception ignored) { }
            android.util.Log.w("HtmlReader", "主文档 HTTP 错误 code=" + code);
            if (code == 404 && current != null) {
                toast("找不到页面：" + (pendingRel == null ? "" : pendingRel));
            }
        }

        /**
         * 加载失败（网络错误 / DNS 失败 / 连接被拒）。
         *
         * 注意：WebViewClientCompat 把框架的
         * onReceivedError(WebView, WebResourceRequest, WebResourceError) 声明成了 final，
         * 覆盖不了；但 (WebView, WebResourceRequest, WebResourceErrorCompat) 这一个不是 final，
         * 这里用它来捕获「主文档加载失败」—— 这是判断是否需要降级到 file:// 的可靠信号。
         */
        @Override
        public void onReceivedError(WebView view, WebResourceRequest request,
                                    androidx.webkit.WebResourceErrorCompat error) {
            super.onReceivedError(view, request, error);
            if (request == null || !request.isForMainFrame()) return;
            int code = 0;
            String desc = "";
            try {
                code = error.getErrorCode();
                desc = String.valueOf(error.getDescription());
            } catch (Exception ignored) { }
            android.util.Log.w("HtmlReader", "主文档加载失败 code=" + code + " desc=" + desc
                    + " url=" + request.getUrl());
            onMainFrameFailed();
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            injectMenuButton();
            checkLoaded();
        }
    }

    /**
     * 检测页面是否真的加载出来了。
     *
     * 某些 ROM 上主文档请求没被拦截 → WebView 显示错误页 → 用户看到黑屏。
     * 这里通过读取文档内容判断，失败则自动降级到 file://。
     *
     * 注意：判断依据不能只看 innerText 长度 ——
     * 很多交互式页面首屏是 canvas / SVG 图形界面，正文文字极少，
     * 用「文字 < 30 字」判定会把正常页面误判成加载失败并触发无谓降级。
     * 所以这里改成看「文档是否真实存在」（title 非空 且 有元素节点）。
     *
     * 【分隔符必须用控制字符，不能用 |】
     * 真实页面标题里常出现竖线，例如
     * 「1.1 正数和负数 · 互动课件 | 人教版七年级上册数学」——
     * 在一个 128 页的课件里，127 个标题都含竖线。早期版本用 '|' 拼探测串再
     * split("\\|")，标题里的竖线会把探测串多切一段，导致 url 字段取到的其实是
     * 「媒体元素个数」，于是 hijacked 判定恒为 true → 每个子页面都被误判成加载失败 →
     * 降级到 file:// → 又因为 file:// 下的相对路径与拦截逻辑都不同，
     * 用户最终看到的就是「首页能开、子页面点不动」。
     * 现在改用 U+0001 分隔（页面内容里不可能出现），并校验段数必须是 4。
     */
    private void checkLoaded() {
        if (current == null || pendingEntry == null) return;
        web.evaluateJavascript(
                "(function(){try{"
                        + "var t=(document.title||'').trim();"
                        + "var n=document.getElementsByTagName('*').length;"
                        + "var url=String(location.href||'');"
                        + "var m=(document.querySelectorAll('script,canvas,svg,img,video,iframe').length);"
                        + "return t+'\\u0001'+n+'\\u0001'+m+'\\u0001'+url;"
                        + "}catch(e){return '\\u0001\\u00010\\u0001\\u00010\\u0001';}})()",
                value -> {
                    String v = String.valueOf(value);
                    if (v == null || v.length() < 4) return;
                    String[] p = v.split("\u0001", -1);
                    // 段数必须正好 4：多段说明标题里混进了分隔符（防御性判断）
                    if (p.length != 4) {
                        android.util.Log.w("HtmlReader", "探测串段数异常 p.length=" + p.length
                                + " raw=" + v);
                        return;
                    }
                    String title = p[0].trim();
                    int nodes = 0, media = 0;
                    try { nodes = Integer.parseInt(p[1].trim()); } catch (Exception ignored) { }
                    try { media = Integer.parseInt(p[2].trim()); } catch (Exception ignored) { }
                    String url = p[3].trim();

                    // 已经在 file:// 下（说明已经降级过了），不再重复判断
                    if (url.startsWith("file://")) return;

                    // WebView 内置错误页：地址被换成 chrome-error:// 或 android-error://，
                    // 文档里没有标题、没有内容节点。这种页面在真机上表现为纯黑屏。
                    boolean errorPage = url.startsWith("chrome-error://")
                            || url.startsWith("android-error://")
                            || url.startsWith("about:neterror");
                    // 内容真的空了：既没标题也没有元素
                    boolean looksEmpty = (nodes == 0 && title.isEmpty());
                    // 或被劫持到别处（真实网络返回的错误页）
                    boolean hijacked = !url.startsWith(ORIGIN) && !url.isEmpty()
                            && !url.startsWith("file://");

                    if (looksEmpty || hijacked) {
                        android.util.Log.w("HtmlReader",
                                "页面疑似加载失败 nodes=" + nodes + " media=" + media
                                        + " title=" + title + " url=" + url);
                        onMainFrameFailed();
                    }
                });
    }

    /**
     * 主文档加载失败时的统一处理：先降级到 file://，再不行就明确报错。
     * （降级后 localStorage 不跨页共享，但至少能看到内容，不是一片黑。）
     */
    private void onMainFrameFailed() {
        runOnUiThread(() -> {
            if (fallbackTried) return;
            if (pendingEntry == null || !pendingEntry.isFile()) {
                toast("页面加载失败");
                return;
            }
            fallbackTried = true;
            openViaFileScheme(pendingEntry);
        });
    }

    /**
     * 取出 /docs/ 之后的相对路径。
     * 与 DocsPathHandler.handle() 保持一致的语义：先剥前缀，再补前导斜杠。
     */
    private static String pathOf(Uri u) {
        String p = u.getPath();
        if (p == null) return "/index.html";
        String prefix = BASE;
        if (p.startsWith(prefix)) p = p.substring(prefix.length());
        if (p.isEmpty()) p = "/index.html";
        return p.startsWith("/") ? p : ("/" + p);
    }

    /**
     * 同 host 的请求统一在这里收口。
     *
     * 【为什么必须返回非 null】
     * shouldInterceptRequest 一旦返回 null，WebView 就会真的把这个请求发到网络。
     * 虚拟域名 appassets.androidplatform.net 虽然是保留域名、查不到 A 记录，
     * 但一旦漏出去就是「连接超时 / 错误页」→ 用户看到的是一片黑。
     * 所以这里对同 host 的所有请求都必须给出一个响应（哪怕是 404）。
     */
    private WebResourceResponse serveLocal(Uri u) {
        try {
            WebResourceResponse r = assetLoader.shouldInterceptRequest(u);
            if (r != null) return r;
            return pathHandler.handle(pathOf(u));
        } catch (Throwable t) {
            android.util.Log.e("HtmlReader", "本地资源处理异常: " + u, t);
            // 兜底：绝不能返回 null（null = 放行到真实网络 = 黑屏）
            return pathHandler.notFoundResponse();
        }
    }

    // ------------------------------------------------------------------
    // 进度导出 / 导入（跨设备同步 localStorage）
    // ------------------------------------------------------------------

    void exportProgress() {
        web.evaluateJavascript(
                "(function(){try{var d={};for(var i=0;i<localStorage.length;i++){" +
                        "var k=localStorage.key(i);d[k]=localStorage.getItem(k);}" +
                        "NativeHost.saveProgress(JSON.stringify(d));return 1;}catch(e){return 0;}})()",
                v -> {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/json");
                    i.putExtra(Intent.EXTRA_TITLE, "html-progress.json");
                    try { startActivityForResult(i, REQ_CREATE_JSON); }
                    catch (Exception e) { toast("无法打开保存对话框"); }
                });
    }

    void importProgress() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_OPEN_JSON); }
        catch (Exception e) { toast("无法打开文件选择器"); }
    }

    private void exportProgressTo(Uri out) {
        String json = ProgressStore.get(this);
        try (java.io.OutputStream os = getContentResolver().openOutputStream(out)) {
            os.write(json.getBytes("UTF-8"));
            toast("已导出");
        } catch (Exception e) {
            toast("导出失败：" + e.getMessage());
        }
    }

    private void importProgressFrom(Uri in) {
        try {
            StringBuilder sb = new StringBuilder();
            try (InputStream is = getContentResolver().openInputStream(in)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            }
            String json = sb.toString().trim();
            if (!json.startsWith("{")) throw new IOException("不是有效的进度文件");
            ProgressStore.set(this, json);
            web.evaluateJavascript("(function(){try{var d=" + json + ";" +
                    "for(var k in d){localStorage.setItem(k,d[k]);}return 1;}catch(e){return 0;}})();",
                    v -> { toast("已导入，正在刷新"); web.reload(); });
        } catch (Exception e) {
            toast("导入失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // JS 桥
    // ------------------------------------------------------------------

    private class JsBridge {
        @android.webkit.JavascriptInterface
        public void openMenu() { runOnUiThread(MainActivity.this::showMenu); }

        @android.webkit.JavascriptInterface
        public void pickFolder() { runOnUiThread(MainActivity.this::pickFolder); }

        @android.webkit.JavascriptInterface
        public void pickFile() { runOnUiThread(MainActivity.this::pickFile); }

        @android.webkit.JavascriptInterface
        public void openRecent(String id) { runOnUiThread(() -> MainActivity.this.openRecent(id)); }

        @android.webkit.JavascriptInterface
        public void saveProgress(String json) { ProgressStore.set(MainActivity.this, json); }

        @android.webkit.JavascriptInterface
        public void exportProgress() { runOnUiThread(MainActivity.this::exportProgress); }

        @android.webkit.JavascriptInterface
        public void importProgress() { runOnUiThread(MainActivity.this::importProgress); }

        @android.webkit.JavascriptInterface
        public void toast(String msg) { runOnUiThread(() -> toast(msg)); }

        @android.webkit.JavascriptInterface
        public String origin() { return ORIGIN; }
    }

    void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    /**
     * 屏幕旋转 / 尺寸变化。
     *
     * manifest 里声明了 configChanges="orientation|screenSize|..."，
     * 所以 Activity 不会被重建，WebView 需要手动刷新一次布局，
     * 否则横竖屏切换后视口宽度还是旧的（页面不会重新自适应）。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (web == null) return;
        web.requestLayout();
        // 延后一点，让 WebView 拿到新的测量尺寸后再刷新
        web.postDelayed(() -> {
            if (web == null) return;
            web.requestLayout();
            web.evaluateJavascript("window.dispatchEvent(new Event('resize'));"
                    + "if(window.visualViewport){window.visualViewport.dispatchEvent(new Event('resize'));}"
                    + "try{var m=document.querySelector('meta[name=viewport]');"
                    + "if(!m){m=document.createElement('meta');m.name='viewport';"
                    + "document.head.appendChild(m);}"
                    + "m.setAttribute('content','width=device-width,initial-scale=1');}catch(e){}", null);
        }, 120);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
        }
        super.onDestroy();
    }
}
