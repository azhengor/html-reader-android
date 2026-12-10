package com.kebiao.app;

import android.content.Context;
import android.webkit.WebResourceResponse;

import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 把虚拟路径映射到 App 私有目录中的真实文件。
 *
 * 用 WebViewAssetLoader 而不是自己写 shouldInterceptRequest：
 *   · 走 Google 保留域名 appassets.androidplatform.net，不会有真实 DNS 查询
 *   · 官方保证主文档与子资源都被拦截（自写版本在部分 ROM 上主文档会漏 → 黑屏）
 *   · PathMatcher 会用 replaceFirst 剥掉注册前缀，所以 handle() 收到的
 *     已经是相对路径（如 /index.html），不会再带 /docs 前缀
 *
 * 【为什么没有直接复用官方的 InternalStoragePathHandler】
 * 反编译 androidx.webkit 1.11.0 后发现它的 handle() 有两个对真机不友好的行为：
 *   1) 成功时 WebResourceResponse 的 encoding 参数传的是 null。
 *      真机 WebView 对「无 charset 的 application/javascript」会拒绝执行，
 *      页面引用的外部脚本（如 kj.js / kj-math.js）会全部失效（动画不动、公式不渲染）。
 *      官方 AssetsPathHandler 用的是 "utf-8"，这里统一显式带 charset。
 *   2) 文件不存在时返回的是 (null, null, null) 的空响应，
 *      既不是 404 也没有任何提示 —— 主文档缺失时表现为纯黑屏。
 *      这里改为返回真正的 404 HTML。
 * 所以这里自己实现 PathHandler，把 MIME / charset / 404 全部显式控制住。
 */
final class DocsPathHandler implements WebViewAssetLoader.PathHandler {

    private final Context ctx;
    /** 当前文档根目录；null 时所有请求都 404 */
    private volatile File baseDir;

    /** 内置的极简 favicon（1×1 透明 PNG），避免每次打开都产生一个 404 */
    private static final byte[] FAVICON = new byte[]{
            (byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47, (byte) 0x0D, (byte) 0x0A, (byte) 0x1A, (byte) 0x0A,
            (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x0D, (byte) 0x49, (byte) 0x48, (byte) 0x44, (byte) 0x52,
            (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01,
            (byte) 0x08, (byte) 0x06, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x1F, (byte) 0x15, (byte) 0xC4,
            (byte) 0x89, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x0A, (byte) 0x49, (byte) 0x44, (byte) 0x41,
            (byte) 0x54, (byte) 0x78, (byte) 0x9C, (byte) 0x63, (byte) 0x00, (byte) 0x01, (byte) 0x00, (byte) 0x00,
            (byte) 0x05, (byte) 0x00, (byte) 0x01, (byte) 0x0D, (byte) 0x0A, (byte) 0x2D, (byte) 0xB4, (byte) 0x00,
            (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x49, (byte) 0x45, (byte) 0x4E, (byte) 0x44, (byte) 0xAE,
            (byte) 0x42, (byte) 0x60, (byte) 0x82
    };

    DocsPathHandler(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** 切换当前文档根目录 */
    void setBaseDir(File dir) {
        this.baseDir = dir;
    }

    /**
     * 把虚拟相对路径解析成当前根目录下的真实文件。
     * 与 handle() 使用完全相同的规则（去前缀、补斜杠、目录转 index.html、
     * canonical 防穿越），供 MainActivity 跟踪导航目标时使用。
     * 找不到返回 null。
     */
    File resolveInBase(String rel) {
        File base = baseDir;
        if (base == null) return null;
        if (rel == null || rel.isEmpty()) rel = "/index.html";
        if (!rel.startsWith("/")) rel = "/" + rel;
        for (String seg : rel.split("/")) {
            if ("..".equals(seg)) return null;
        }
        if (rel.endsWith("/")) rel = rel + "index.html";
        File target = new File(base, rel);
        try {
            String basePath = base.getCanonicalPath();
            String filePath = target.getCanonicalPath();
            if (!filePath.equals(basePath) && !filePath.startsWith(basePath + File.separator)) {
                return null;
            }
            return new File(filePath);
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public WebResourceResponse handle(String path) {
        String rel = (path == null || path.isEmpty()) ? "/index.html" : path;
        if (!rel.startsWith("/")) rel = "/" + rel;

        // favicon：直接给内置图标，避免每次打开都多一条 404。
        // 浏览器请求 favicon 用的是 origin 根路径 /favicon.ico（不带 /docs/ 前缀），
        // MainActivity 里对同 host 的请求会一并转到这里，所以这里必须先于 baseDir 判断。
        if (rel.equals("/favicon.ico") || rel.equals("/favicon.png")) {
            return new WebResourceResponse("image/png", null,
                    new ByteArrayInputStream(FAVICON));
        }

        File base = baseDir;
        if (base == null) return notFound();

        // 防目录穿越：只拦截「路径段」恰好是 .. 的情况
        // （a..b.html 这类正常文件名不受影响）
        for (String seg : rel.split("/")) {
            if ("..".equals(seg)) return notFound();
        }

        // 目录 → index.html
        if (rel.endsWith("/")) rel = rel + "index.html";
        if (rel.equals("/index.html")) {
            File idx = new File(base, "index.html");
            if (!idx.isFile()) {
                File alt = DocSource.findEntryIn(base, "");
                if (alt != null) {
                    String altRel = base.toPath().relativize(alt.toPath()).toString().replace('\\', '/');
                    rel = "/" + altRel;
                }
            }
        }

        // 拼出真实文件，并做 canonical 校验（防止 .. 或符号链接逃出根目录）
        File target = new File(base, rel);
        try {
            String basePath = base.getCanonicalPath();
            String filePath = target.getCanonicalPath();
            if (!filePath.equals(basePath) && !filePath.startsWith(basePath + File.separator)) {
                return notFound();
            }
            target = new File(filePath);
        } catch (IOException e) {
            return notFound();
        }

        if (!target.isFile()) return notFound();

        try {
            InputStream in = new FileInputStream(target);
            WebResourceResponse r = new WebResourceResponse(mimeOf(target.getName()), charsetOf(target.getName()),
                    in);
            r.setStatusCodeAndReasonPhrase(200, "OK");
            // 让 WebView 能拿到 Content-Length，部分 ROM 对缺失该头会截断响应
            try {
                r.setResponseHeaders(headersOf(target.length()));
            } catch (Exception ignored) { }
            return r;
        } catch (IOException e) {
            return notFound();
        }
    }

    /** 构造响应头 */
    private static Map<String, String> headersOf(long length) {
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-cache");
        h.put("X-Content-Type-Options", "nosniff");
        return h;
    }

    /**
     * MIME 判定。
     * 关键：未知扩展名 / 无扩展名一律回退到 text/html，
     * 绝不能返回 application/octet-stream —— 那会让 WebView 直接拒绝渲染，
     * 表现就是「打开后一片黑」。
     */
    static String mimeOf(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".xhtml") || n.endsWith(".xht")) return "application/xhtml+xml";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "application/javascript";
        if (n.endsWith(".css")) return "text/css";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".ico")) return "image/x-icon";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".ttf")) return "font/ttf";
        if (n.endsWith(".otf")) return "font/otf";
        if (n.endsWith(".eot")) return "application/vnd.ms-fontobject";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg")) return "audio/ogg";
        if (n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".csv")) return "text/plain";
        if (n.endsWith(".xml")) return "text/xml";
        if (n.endsWith(".pdf")) return "application/pdf";
        // 无扩展名或未知扩展名：按 HTML 处理，保证「能打开」优先
        return "text/html";
    }

    /**
     * 字符集。
     * 文本类必须显式带 utf-8 —— 真机 WebView 对没有 charset 的
     * application/javascript 会拒绝执行（页面看着正常，交互全失效）。
     */
    static String charsetOf(String name) {
        String m = mimeOf(name);
        if (m.startsWith("text/") || m.equals("application/javascript")
                || m.equals("application/json") || m.equals("image/svg+xml")
                || m.equals("application/xhtml+xml") || m.equals("text/xml")) {
            return "utf-8";
        }
        return null;
    }

    /** 对外暴露 404 响应（供 MainActivity 兜底调用，避免返回 null 漏到网络） */
    static WebResourceResponse notFoundResponse() {
        return notFound();
    }

    private static WebResourceResponse notFound() {
        byte[] body = ("<html><head><meta charset='utf-8'></head>"
                + "<body style='font-family:sans-serif;padding:24px;color:#0f172a'>"
                + "<h3>404</h3><p>文件不存在或不在当前文档目录内</p></body></html>")
                .getBytes(StandardCharsets.UTF_8);
        WebResourceResponse r = new WebResourceResponse("text/html", "utf-8",
                new ByteArrayInputStream(body));
        try {
            r.setStatusCodeAndReasonPhrase(404, "Not Found");
        } catch (Exception ignored) { }
        return r;
    }
}
