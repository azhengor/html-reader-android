package com.kebiao.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 最近打开的文档列表。
 * 只记录已复制到 App 私有目录的路径（files/docs/<id>），
 * 因此即使原始文件被移动，已导入副本仍可打开。
 */
final class RecentStore {

    static final class Item {
        final String id;
        final String path;
        final String title;
        final String entry;   // 入口文件相对 root 的路径（可为 null）
        final long time;

        Item(String id, String path, String title, String entry, long time) {
            this.id = id; this.path = path; this.title = title; this.entry = entry; this.time = time;
        }
    }

    private static final String PREF = "html_reader_recent";
    private static final String K_ITEMS = "items";
    private static final int MAX = 12;

    private final SharedPreferences sp;

    RecentStore(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    void add(String path, String title, String entry) {
        List<Item> list = new ArrayList<>(list());
        String id = path;
        list.removeIf(x -> x.path.equals(path));
        list.add(0, new Item(id, path, title, entry, System.currentTimeMillis()));
        while (list.size() > MAX) list.remove(list.size() - 1);
        save(list);
    }

    List<Item> list() {
        List<Item> out = new ArrayList<>();
        try {
            String raw = sp.getString(K_ITEMS, "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new Item(o.getString("id"), o.getString("path"),
                        o.optString("title", "文档"),
                        o.has("entry") && !o.isNull("entry") ? o.optString("entry", null) : null,
                        o.optLong("time", 0)));
            }
        } catch (Exception ignored) { }
        return out;
    }

    String lastDir() {
        List<Item> l = list();
        return l.isEmpty() ? null : l.get(0).path;
    }

    String lastTitle() {
        List<Item> l = list();
        return l.isEmpty() ? "文档" : l.get(0).title;
    }

    String lastEntry() {
        List<Item> l = list();
        return l.isEmpty() ? null : l.get(0).entry;
    }

    private void save(List<Item> list) {
        JSONArray arr = new JSONArray();
        for (Item it : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", it.id);
                o.put("path", it.path);
                o.put("title", it.title);
                o.put("entry", it.entry == null ? JSONObject.NULL : it.entry);
                o.put("time", it.time);
            } catch (Exception ignored) { }
            arr.put(o);
        }
        sp.edit().putString(K_ITEMS, arr.toString()).apply();
    }
}
