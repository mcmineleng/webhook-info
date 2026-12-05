package com.mcmineleng.webhookinfo;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

/**
 * 配置存储：
 *  - frpc 配置正文写在 getFilesDir()/frpc_configs/<id>.conf（持久化，多套）
 *  - 配置元信息（名称、类型、当前选中）与 webhook 设置写在 SharedPreferences
 */
public final class ConfigStore {

    private static final String PREF = "webhook_info";
    private static final String K_CONFIGS = "configs";       // JSON 数组 [{id,name,type}]
    private static final String K_CURRENT = "current_id";
    private static final String K_PORT = "webhook_port";
    private static final String K_PATH = "webhook_path";
    private static final String K_TOKEN = "webhook_token";

    public static final String TYPE_TOML = "toml";
    public static final String TYPE_INI = "ini";

    public static class Cfg {
        public String id;
        public String name;
        public String type;
        public String body;
    }

    private ConfigStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "frpc_configs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File fileOf(Context ctx, String id) {
        return new File(dir(ctx), id + ".conf");
    }

    /** 读取所有配置（不含正文元信息），按存储顺序 */
    public static List<Cfg> list(Context ctx) {
        List<Cfg> out = new ArrayList<>();
        String raw = sp(ctx).getString(K_CONFIGS, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Cfg c = new Cfg();
                c.id = o.getString("id");
                c.name = o.optString("name", c.id);
                c.type = o.optString("type", TYPE_TOML);
                c.body = readBody(ctx, c.id);
                out.add(c);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static String readBody(Context ctx, String id) {
        File f = fileOf(ctx, id);
        if (!f.exists()) return "";
        try (Scanner s = new Scanner(f).useDelimiter("\\A")) {
            return s.hasNext() ? s.next() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** 新增或更新一份配置，返回 id */
    public static String save(Context ctx, String id, String name, String type, String body) {
        if (id == null || id.isEmpty()) id = "cfg_" + System.currentTimeMillis();
        try (FileWriter fw = new FileWriter(fileOf(ctx, id))) {
            fw.write(body == null ? "" : body);
        } catch (Exception ignored) {}
        try {
            JSONArray arr = new JSONArray(sp(ctx).getString(K_CONFIGS, "[]"));
            JSONObject found = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (o.getString("id").equals(id)) { found = o; break; }
            }
            if (found == null) {
                found = new JSONObject();
                found.put("id", id);
                arr.put(found);
            }
            found.put("name", name == null || name.isEmpty() ? id : name);
            found.put("type", type == null ? TYPE_TOML : type);
            sp(ctx).edit().putString(K_CONFIGS, arr.toString()).apply();
        } catch (Exception ignored) {}
        if (!sp(ctx).contains(K_CURRENT)) setCurrent(ctx, id);
        return id;
    }

    public static void delete(Context ctx, String id) {
        fileOf(ctx, id).delete();
        try {
            JSONArray arr = new JSONArray(sp(ctx).getString(K_CONFIGS, "[]"));
            JSONArray n = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                if (!arr.getJSONObject(i).getString("id").equals(id)) n.put(arr.getJSONObject(i));
            }
            sp(ctx).edit().putString(K_CONFIGS, n.toString()).apply();
        } catch (Exception ignored) {}
        if (getCurrent(ctx).equals(id)) {
            List<Cfg> l = list(ctx);
            setCurrent(ctx, l.isEmpty() ? "" : l.get(0).id);
        }
    }

    public static String getCurrent(Context ctx) {
        return sp(ctx).getString(K_CURRENT, "");
    }

    public static void setCurrent(Context ctx, String id) {
        sp(ctx).edit().putString(K_CURRENT, id).apply();
    }

    /** 当前配置的正文写入 getFilesDir()/frpc.conf，返回文件（供 frpc -c 使用） */
    public static File currentConfigFile(Context ctx) {
        String id = getCurrent(ctx);
        if (id.isEmpty()) return null;
        File src = fileOf(ctx, id);
        if (!src.exists()) return null;
        File out = new File(ctx.getFilesDir(), "frpc.conf");
        try (Scanner s = new Scanner(src).useDelimiter("\\A");
             FileWriter fw = new FileWriter(out)) {
            fw.write(s.hasNext() ? s.next() : "");
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // ---- webhook 设置 ----
    public static int getPort(Context ctx) { return sp(ctx).getInt(K_PORT, 18080); }
    public static void setPort(Context ctx, int v) { sp(ctx).edit().putInt(K_PORT, v).apply(); }
    public static String getPath(Context ctx) { return sp(ctx).getString(K_PATH, "/hook"); }
    public static void setPath(Context ctx, String v) { sp(ctx).edit().putString(K_PATH, v).apply(); }
    public static String getToken(Context ctx) { return sp(ctx).getString(K_TOKEN, ""); }
    public static void setToken(Context ctx, String v) { sp(ctx).edit().putString(K_TOKEN, v).apply(); }
}
