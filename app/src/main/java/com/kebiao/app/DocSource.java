package com.kebiao.app;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档源抽象：App 可打开的内容有两类
 *   1) 单个 HTML 文件（通过 ACTION_OPEN_DOCUMENT 选中的 content:// URI）
 *   2) 文件夹（通过 ACTION_OPEN_DOCUMENT_TREE 选中的目录树）
 *
 * 统一落到 App 私有目录 files/docs/<id>/ 下，用普通文件路径提供 WebView 读取，
 * 这样 relative path（../assets/…）能按原样工作，无需修改任何 HTML。
 */
final class DocSource {

    /** 私有目录下的实际根 */
    final File root;
    /** 展示名 */
    final String title;
    /** 是文件夹（可浏览目录结构）还是单文件 */
    final boolean isFolder;
    /** 入口文件相对 root 的路径（null 表示按规则自动查找） */
    String entryRel;

    DocSource(File root, String title, boolean isFolder) {
        this.root = root;
        this.title = title;
        this.isFolder = isFolder;
    }

    // ------------------------------------------------------------------
    // 导入
    // ------------------------------------------------------------------

    /** 文档树（文件夹）转普通文件：整棵子树递归复制 */
    static DocSource fromTree(Context ctx, Uri treeUri, File destDir, String title) {
        try {
            copyTree(ctx, treeUri, destDir);
        } catch (Exception e) {
            throw new RuntimeException("复制失败: " + e.getMessage(), e);
        }
        return new DocSource(destDir, title, true);
    }

    /**
     * 单文件转普通文件。
     *
     * 关键点：HTML 往往引用同级 / 上下级资源（例如 ../../assets/kj.js），
     * 所以不能只复制这一个文件。这里会尽力把「文件的父目录（必要时祖父目录）」
     * 一并复制进来，保证相对路径原样可用。
     */
    static DocSource fromSingleFile(Context ctx, Uri fileUri, File destDir, String title) {
        // 注意：queryName 已去掉 .html 扩展名，这里必须补回，
        // 否则落地文件没有 .html 后缀 → MIME 变成 application/octet-stream
        // → WebView 不渲染 → 黑屏
        String fileName = queryName(ctx, fileUri);
        if (!fileName.toLowerCase().matches(".*\\.html?")) {
            fileName = fileName + ".html";
        }

        try {
            // API 26+ 可以查到文件在存储中的完整路径，从而定位父目录 / 祖父目录
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                DocSource r = tryImportWithFamily(ctx, fileUri, destDir, title, fileName);
                if (r != null) return r;
            }
        } catch (Exception ignored) { }

        // 兜底：只复制这一个文件
        File out = new File(destDir, sanitize(fileName));
        out.getParentFile().mkdirs();
        try (InputStream in = ctx.getContentResolver().openInputStream(fileUri);
             OutputStream os = new FileOutputStream(out)) {
            copy(in, os);
        } catch (IOException e) {
            throw new RuntimeException("复制失败: " + e.getMessage(), e);
        }
        DocSource ds = new DocSource(destDir, title, false);
        ds.entryRel = out.getName();
        return ds;
    }

    /**
     * 尝试「连同父目录一起导入」。
     * 返回 null 表示 provider 不支持路径查询，退回单文件模式。
     */
    private static DocSource tryImportWithFamily(Context ctx, Uri fileUri, File destDir,
                                                 String title, String fileName) {
        DocumentsContract.Path path = null;
        try {
            path = DocumentsContract.findDocumentPath(ctx.getContentResolver(), fileUri);
        } catch (Exception e) {
            return null;
        }
        if (path == null) return null;
        List<String> ids = path.getPath();
        if (ids == null || ids.isEmpty()) return null;

        String authority = fileUri.getAuthority();
        String rootId = path.getRootId();
        if (authority == null || rootId == null) return null;
        // 用官方 API 构造 tree URI（内部会正确处理 docId 的编码）
        Uri tree = DocumentsContract.buildTreeDocumentUri(authority, rootId);

        String fileId = ids.get(ids.size() - 1);
        String parentId = ids.size() >= 2 ? ids.get(ids.size() - 2) : null;
        String grandId = ids.size() >= 3 ? ids.get(ids.size() - 3) : null;

        // 决定导入根：优先祖父目录（可覆盖 ../assets 引用），但目录太庞大时退回父目录
        String importId = null;
        if (grandId != null && countTree(ctx, tree, decodeDocId(grandId), 600) <= 600) {
            importId = decodeDocId(grandId);
        } else if (parentId != null && countTree(ctx, tree, decodeDocId(parentId), 400) <= 400) {
            importId = decodeDocId(parentId);
        }

        Map<String, String> idToRel = new HashMap<>();
        File importRoot = destDir;

        if (importId != null) {
            try {
                copyTreeById(ctx, tree, importId, importRoot, idToRel, new int[]{0}, 0);
            } catch (Exception e) {
                idToRel.clear();
                importId = null;
            }
        }

        String rel = idToRel.get(fileId);
        if (rel == null) rel = idToRel.get(decodeDocId(fileId));
        if (rel == null) {
            // 兜底：按文件名在已复制内容里找（docId 编码形式可能与 cursor 返回的不一致）
            String want = sanitize(fileName);
            for (Map.Entry<String, String> en : idToRel.entrySet()) {
                if (en.getValue() != null && en.getValue().endsWith("/" + want)) {
                    rel = en.getValue(); break;
                }
                if (want.equals(en.getValue())) { rel = en.getValue(); break; }
            }
        }
        if (rel == null) {
            // 没能定位到该文件 → 单独复制一份（必须保留 .html 后缀，否则 WebView 不渲染）
            File out = new File(destDir, sanitize(fileName));
            out.getParentFile().mkdirs();
            try (InputStream in = ctx.getContentResolver().openInputStream(fileUri);
                 OutputStream os = new FileOutputStream(out)) {
                copy(in, os);
            } catch (IOException e) {
                throw new RuntimeException("复制失败: " + e.getMessage(), e);
            }
            DocSource ds = new DocSource(destDir, title, false);
            ds.entryRel = out.getName();
            return ds;
        }

        DocSource ds = new DocSource(destDir, title, true);
        ds.entryRel = rel;
        return ds;
    }

    /** 统计子树文件数（超过 limit 立即停止） */
    private static int countTree(Context ctx, Uri tree, String docId, int limit) {
        final int[] n = {0};
        try {
            countTree(ctx, tree, docId, n, limit);
        } catch (Exception ignored) { }
        return n[0];
    }

    private static void countTree(Context ctx, Uri tree, String docId, int[] n, int limit) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try (Cursor c = ctx.getContentResolver().query(children, null, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                if (++n[0] > limit) return;
                String mime = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE));
                String cid = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
                if (mime != null && mime.equals(DocumentsContract.Document.MIME_TYPE_DIR) && cid != null) {
                    countTree(ctx, tree, cid, n, limit);
                    if (n[0] > limit) return;
                }
            }
        }
    }

    /**
     * 按 docId 复制子树，并记录 docId → 相对路径的映射。
     * 递归深度受限，避免极端目录结构。
     */
    private static void copyTreeById(Context ctx, Uri tree, String docId, File dest,
                                     Map<String, String> idToRel, int[] counter, int depth) throws IOException {
        if (depth > 6 || counter[0] > 5000) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try (Cursor c = ctx.getContentResolver().query(children, null, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String name = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME));
                String mime = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE));
                String cid = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
                if (name == null || cid == null) continue;
                if (name.startsWith(".")) continue;

                File target = new File(dest, name);
                if (mime != null && mime.equals(DocumentsContract.Document.MIME_TYPE_DIR)) {
                    target.mkdirs();
                    idToRel.put(cid, relOf(dest, target));
                    copyTreeById(ctx, tree, decodeDocId(cid), target, idToRel, counter, depth + 1);
                } else {
                    target.getParentFile().mkdirs();
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, cid);
                    try (InputStream in = ctx.getContentResolver().openInputStream(docUri);
                         OutputStream os = new FileOutputStream(target)) {
                        copy(in, os);
                    }
                    counter[0]++;
                    idToRel.put(cid, relOf(dest, target));
                }
            }
        }
    }

    private static String relOf(File base, File f) {
        try {
            return base.toPath().relativize(f.toPath()).toString().replace('\\', '/');
        } catch (Exception e) {
            return f.getName();
        }
    }

    // ------------------------------------------------------------------
    // SAF 基础操作
    // ------------------------------------------------------------------

    /** 取文件名（去掉 html 扩展名） */
    static String queryName(Context ctx, Uri uri) {
        String name = null;
        try (Cursor c = ctx.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) name = c.getString(i);
            }
        } catch (Exception ignored) { }
        if (name == null) {
            String p = uri.getLastPathSegment();
            name = p != null ? p : "document";
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0 && name.substring(dot + 1).toLowerCase().matches("html?|htm")) {
            name = name.substring(0, dot);
        }
        return name;
    }

    /**
     * 递归复制 SAF 目录树。
     *
     * 【关键】tree URI 全程保持不变，递归时只换 docId。
     *
     * 之前写成这样是错的：
     *     Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
     *     copyTree(ctx, docUri, target);      ← 把 document URI 当 tree URI 传下去
     *
     * buildDocumentUriUsingTree 生成的是 content://<authority>/document/<id>，
     * 而 buildChildDocumentsUriUsingTree 要求 URI 里有 /tree/ 段，
     * 传 document URI 进去会抛 IllegalArgumentException: Invalid URI。
     * 症状是：根目录能列出内容，但一遇到子目录就整体失败 → 「导入失败」。
     *
     * 正确做法（见 SO 上验证过的标准写法）：
     *     children = buildChildDocumentsUriUsingTree(treeUri, docIdOfThatDir)
     */
    static void copyTree(Context ctx, Uri tree, File dest) throws IOException {
        copyTree(ctx, tree, decodeDocId(DocumentsContract.getTreeDocumentId(tree)), dest, 0);
    }

    /**
     * 解码 docId。
     *
     * Android 11+ 上访问 SD 卡 / USB 设备时，系统返回的 treeUri 里 docId 是 URL 编码过的
     * （例如 DAD8-DC8D%3Akugou，其中 %3A 是冒号）。getTreeDocumentId() 会原样返回编码串，
     * 而 buildChildDocumentsUriUsingTree() 要求传入**未编码**的原始 docId，
     * 否则抛 IllegalArgumentException: Invalid URI。
     */
    static String decodeDocId(String id) {
        if (id == null) return null;
        try {
            String d = Uri.decode(id);
            return (d == null || d.isEmpty()) ? id : d;
        } catch (Exception e) {
            return id;
        }
    }

    private static void copyTree(Context ctx, Uri tree, String docId, File dest, int depth)
            throws IOException {
        if (depth > 8) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        try (Cursor c = ctx.getContentResolver().query(children, null, null, null, null)) {
            if (c == null) throw new IOException("无法读取目录");
            while (c.moveToNext()) {
                String name = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME));
                String mime = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE));
                String cid = c.getString(c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
                if (name == null || cid == null) continue;
                if (name.startsWith(".")) continue;

                File target = new File(dest, name);
                if (mime != null && mime.equals(DocumentsContract.Document.MIME_TYPE_DIR)) {
                    target.mkdirs();
                    // 递归：tree 不变，只换 docId（子目录 docId 也要解码）
                    try {
                        copyTree(ctx, tree, decodeDocId(cid), target, depth + 1);
                    } catch (Exception e) {
                        // 单个子目录读不到不该让整个导入失败
                        android.util.Log.w("HtmlReader",
                                "跳过子目录 " + name + ": " + e.getMessage());
                    }
                } else {
                    target.getParentFile().mkdirs();
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, cid);
                    try (InputStream in = ctx.getContentResolver().openInputStream(docUri);
                         OutputStream os = new FileOutputStream(target)) {
                        copy(in, os);
                    } catch (IOException e) {
                        // 单个文件读不到也不该让整个导入失败
                        android.util.Log.w("HtmlReader",
                                "跳过文件 " + name + ": " + e.getMessage());
                        try { target.delete(); } catch (Exception ignored) { }
                    }
                }
            }
        }
    }

    static void copy(InputStream in, OutputStream os) throws IOException {
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
    }

    static String sanitize(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    /** 安静地删除目录（导入失败时清理半成品），失败不影响主流程 */
    static void deleteQuietly(File dir) {
        try {
            deleteTree(dir);
        } catch (Exception ignored) { }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        try { f.delete(); } catch (Exception ignored) { }
    }

    private static String stripExt(String n) {
        int dot = n.lastIndexOf('.');
        return (dot > 0) ? n.substring(0, dot) : n;
    }

    // ------------------------------------------------------------------
    // 入口与页面列表
    // ------------------------------------------------------------------

    /**
     * 找出该目录下可作为入口的 HTML：
     *   优先 index.html / 目录同名.html；否则取第一个 .html
     */
    File findEntry() {
        if (entryRel != null) {
            File f = new File(root, entryRel);
            if (f.isFile()) return f;
        }
        File idx = new File(root, "index.html");
        if (idx.isFile()) return idx;
        File self = new File(root, sanitize(title) + ".html");
        if (self.isFile()) return self;
        List<File> all = new ArrayList<>();
        collectHtml(root, all, 0);
        if (all.isEmpty()) return null;
        for (File f : all) {
            if (f.getName().equalsIgnoreCase("index.html")) return f;
        }
        return all.get(0);
    }

    /** 在一个目录里找入口（用于「最近打开」恢复） */
    static File findEntryIn(File root, String title) {
        File idx = new File(root, "index.html");
        if (idx.isFile()) return idx;
        File self = new File(root, sanitize(title) + ".html");
        if (self.isFile()) return self;
        List<File> all = new ArrayList<>();
        collectHtml(root, all, 0);
        if (all.isEmpty()) return null;
        for (File f : all) {
            if (f.getName().equalsIgnoreCase("index.html")) return f;
        }
        return all.get(0);
    }

    private static void collectHtml(File dir, List<File> out, int depth) {
        if (depth > 4) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) collectHtml(f, out, depth + 1);
            else if (f.getName().toLowerCase().endsWith(".html")) out.add(f);
        }
    }

    /** 列出可浏览的子页面（用于 App 内目录面板） */
    List<File> listPages() {
        List<File> out = new ArrayList<>();
        collectHtml(root, out, 0);
        return out;
    }
}
