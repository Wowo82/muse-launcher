package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个订阅（纯 Java）。id 是稳定的 ASCII 标识（s1、s2…），同时用作 mihomo 里 proxy-provider 的名字，
 * 账号里保存的节点引用也带着它；name 只是给人看的备注。
 */
public final class MihomoSub {

    public final String id;
    public final String name;
    public final String url;

    public MihomoSub(String id, String name, String url) {
        this.id = id == null ? "" : id;
        this.name = name == null ? "" : name;
        this.url = url == null ? "" : url;
    }

    /** 名称为空时的展示名。 */
    public String displayName() {
        return name.isEmpty() ? id : name;
    }

    public static String toJson(List<MihomoSub> subs) {
        JSONArray arr = new JSONArray();
        try {
            for (MihomoSub s : subs) {
                arr.put(new JSONObject().put("id", s.id).put("name", s.name).put("url", s.url));
            }
        } catch (Exception ignored) {
        }
        return arr.toString();
    }

    /** 解析失败返回空列表；id 不合法或为空的条目会被丢弃。 */
    public static List<MihomoSub> fromJson(String json) {
        List<MihomoSub> out = new ArrayList<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                String url = o.optString("url", "");
                if (!validId(id) || url.trim().isEmpty()) continue;
                out.add(new MihomoSub(id, o.optString("name", ""), url.trim()));
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        return out;
    }

    /** provider 名 / 配置里要用，只允许字母数字下划线连字符。 */
    public static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,32}");
    }
}
