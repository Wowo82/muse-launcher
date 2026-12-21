package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * 单插件隔离存档存储（filesDir/plugin_data/<pluginId>/kv.json）：
 * - 与账号 Cookie/Profile、主应用配置完全隔离；
 * - 限制总容量（默认 512 KB），防止插件无限膨胀占满手机空间；
 * - 卸载插件时可由用户选择一并清除或保留存档。
 */
public final class PluginStorage {

    public static final int MAX_STORE_BYTES = 512 * 1024;
    public static final int MAX_KEY_LENGTH = 128;

    private final File storeFile;
    private JSONObject data;

    public PluginStorage(File pluginDataDir) {
        this.storeFile = new File(pluginDataDir, "kv.json");
        this.data = loadFromDisk();
    }

    private JSONObject loadFromDisk() {
        if (!storeFile.isFile()) return new JSONObject();
        try (FileInputStream in = new FileInputStream(storeFile)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_STORE_BYTES + 4096) {
                    return new JSONObject();
                }
                out.write(buf, 0, n);
            }
            String raw = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return new JSONObject();
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public synchronized String get(String key) {
        if (key == null || key.isEmpty() || !data.has(key) || data.isNull(key)) {
            return null;
        }
        return data.optString(key, null);
    }

    public synchronized boolean set(String key, String value) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return false;
        }
        if (value == null) {
            return remove(key);
        }
        JSONObject next;
        try {
            next = new JSONObject(data.toString());
            next.put(key, value);
        } catch (Exception e) {
            return false;
        }
        byte[] encoded = next.toString().getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_STORE_BYTES) {
            return false;
        }
        if (!writeAtomically(encoded)) {
            return false;
        }
        data = next;
        return true;
    }

    public synchronized boolean remove(String key) {
        if (key == null || key.isEmpty()) return false;
        if (!data.has(key)) return true;
        JSONObject next;
        try {
            next = new JSONObject(data.toString());
            next.remove(key);
        } catch (Exception e) {
            return false;
        }
        byte[] encoded = next.toString().getBytes(StandardCharsets.UTF_8);
        if (!writeAtomically(encoded)) {
            return false;
        }
        data = next;
        return true;
    }

    public synchronized boolean clear() {
        data = new JSONObject();
        if (!storeFile.exists()) return true;
        //noinspection ResultOfMethodCallIgnored
        storeFile.delete();
        return !storeFile.exists();
    }

    public synchronized String keysJson() {
        JSONArray arr = new JSONArray();
        Iterator<String> it = data.keys();
        while (it.hasNext()) {
            arr.put(it.next());
        }
        return arr.toString();
    }

    public synchronized long sizeBytes() {
        return storeFile.isFile() ? storeFile.length() : 0L;
    }

    private boolean writeAtomically(byte[] bytes) {
        File parent = storeFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return false;
        }
        File tmp = new File(parent, storeFile.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (storeFile.exists() && !storeFile.delete()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(storeFile)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return true;
    }
}
