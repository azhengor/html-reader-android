package com.kebiao.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 页面 localStorage 的本地备份。
 *
 * WebView 的 localStorage 本来就持久化在 App 沙箱里（正常情况下无需额外备份），
 * 这里额外存一份，是为了让「导出进度 / 导入进度」这条链路可用：
 *   · 导出：读取当前页面 localStorage 全量键值 → JSON → 存这里 → 写入用户选择的位置
 *   · 导入：读取用户选择的 JSON → 存这里 → 注入页面 localStorage
 *
 * 之所以要中转一份，是因为「写入用户选的位置」需要用户在系统文件选择器里确认，
 * 而此时页面可能已经被替换，中转一份可以保证内容一致。
 */
final class ProgressStore {

    private static final String PREF = "html_reader_progress";
    private static final String K_JSON = "json";

    private ProgressStore() { }

    static String get(Context ctx) {
        try {
            return ctx.getApplicationContext()
                    .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getString(K_JSON, "{}");
        } catch (Exception e) {
            return "{}";
        }
    }

    static void set(Context ctx, String json) {
        if (json == null) json = "{}";
        try {
            ctx.getApplicationContext()
                    .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putString(K_JSON, json).apply();
        } catch (Exception ignored) { }
    }

    static void clear(Context ctx) {
        try {
            ctx.getApplicationContext()
                    .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().remove(K_JSON).apply();
        } catch (Exception ignored) { }
    }
}
