package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 订阅节点缓存的序列化（纯 Java，便于测试）。
 * 全局设置里更新订阅后写入；账号配置页直接读它来选节点，不必让内核先跑起来。
 */
public final class MihomoNodeCache {

    public final long updatedAt;
    public final List<MihomoController.Node> nodes;

    public MihomoNodeCache(long updatedAt, List<MihomoController.Node> nodes) {
        this.updatedAt = updatedAt;
        this.nodes = nodes == null ? new ArrayList<MihomoController.Node>() : nodes;
    }

    public static MihomoNodeCache empty() {
        return new MihomoNodeCache(0L, null);
    }

    public String toJson() {
        try {
            JSONArray arr = new JSONArray();
            for (MihomoController.Node n : nodes) {
                arr.put(new JSONObject().put("s", n.sub).put("n", n.name).put("d", n.delayMs));
            }
            return new JSONObject().put("t", updatedAt).put("nodes", arr).toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 解析失败 / 空串都返回空缓存，不抛异常。 */
    public static MihomoNodeCache fromJson(String json) {
        if (json == null || json.isEmpty()) return empty();
        try {
            JSONObject o = new JSONObject(json);
            JSONArray arr = o.optJSONArray("nodes");
            List<MihomoController.Node> list = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject n = arr.optJSONObject(i);
                    if (n == null) continue;
                    String name = n.optString("n", "");
                    if (!name.isEmpty()) list.add(new MihomoController.Node(n.optString("s", ""), name, Math.max(n.optInt("d", 0), 0)));
                }
            }
            return new MihomoNodeCache(o.optLong("t", 0L), list);
        } catch (Exception e) {
            return empty();
        }
    }
}
