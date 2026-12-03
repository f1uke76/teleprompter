package com.f1uke76.teleprompter;

import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 翻页器 5 键绑定：上一页 / 下一页 / 音量+ / 音量- / Tab。
 *
 * 每键可单独开关、可改动作，随配置一起导出导入。
 * id 稳定（k1..k4,k6），所以增删键或调整顺序都不会串动作。
 */
public final class PadConfig {

    public static final String[] ACTION_KEYS = {
            "seekFwd", "seekBack", "speedUp", "speedDown",
            "togglePlay", "modeToggle", "auto", "follow", "none"
    };

    public static final String[] ACTION_LABELS = {
            "快进", "快退", "加速", "减速",
            "开始/暂停", "切换跟读↔自动", "切到自动滚动", "切到语音跟读", "不响应"
    };

    public static class Bind {
        public String id;
        public String keyName;
        public int keyCode;
        public String action;
        public boolean enabled = true;

        public Bind(String id, String keyName, int keyCode, String action) {
            this.id = id;
            this.keyName = keyName;
            this.keyCode = keyCode;
            this.action = action;
        }
    }

    private PadConfig() { }

    public static List<Bind> defaults() {
        List<Bind> l = new ArrayList<>();
        l.add(new Bind("k1", "上一页", KeyEvent.KEYCODE_PAGE_UP, "seekFwd"));
        l.add(new Bind("k2", "下一页", KeyEvent.KEYCODE_PAGE_DOWN, "seekBack"));
        l.add(new Bind("k3", "音量+", KeyEvent.KEYCODE_VOLUME_UP, "speedUp"));
        l.add(new Bind("k4", "音量-", KeyEvent.KEYCODE_VOLUME_DOWN, "speedDown"));
        l.add(new Bind("k6", "Tab", KeyEvent.KEYCODE_TAB, "togglePlay"));
        return l;
    }

    public static String labelOf(String action) {
        for (int i = 0; i < ACTION_KEYS.length; i++) {
            if (ACTION_KEYS[i].equals(action)) return ACTION_LABELS[i];
        }
        return action == null ? "不响应" : action;
    }

    public static int indexOf(String action) {
        for (int i = 0; i < ACTION_KEYS.length; i++) {
            if (ACTION_KEYS[i].equals(action)) return i;
        }
        return ACTION_KEYS.length - 1;
    }

    public static String toJson(List<Bind> list) {
        JSONArray arr = new JSONArray();
        for (Bind b : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", b.id);
                o.put("keyName", b.keyName);
                o.put("keyCode", b.keyCode);
                o.put("action", b.action);
                o.put("enabled", b.enabled);
            } catch (Exception ignored) { }
            arr.put(o);
        }
        return arr.toString();
    }

    /** 按 id 对齐恢复：新配置里没有的 id 用默认值补，缺字段保留默认，老配置也能安全迁移 */
    public static List<Bind> fromJson(String json) {
        List<Bind> out = defaults();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                Bind target = null;
                for (Bind b : out) if (b.id.equals(id)) { target = b; break; }
                if (target == null) continue;
                if (o.has("action")) target.action = o.optString("action", target.action);
                if (o.has("enabled")) target.enabled = o.optBoolean("enabled", true);
                if (o.has("keyCode")) target.keyCode = o.optInt("keyCode", target.keyCode);
                if (o.has("keyName")) target.keyName = o.optString("keyName", target.keyName);
            }
        } catch (Exception e) {
            Logger.w("pad", "绑定 JSON 解析失败，用默认：" + e.getMessage());
        }
        return out;
    }
}
