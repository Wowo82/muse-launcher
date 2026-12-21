package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 跨平台扩展插件清单（manifest.json），Android / Windows 共用同一份插件包结构。
 * 纯 Java 实现，便于在 JVM 单元测试中直接校验所有安全边界。
 */
public final class PluginManifest {

    public static final int SUPPORTED_BRIDGE_VERSION = 1;
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{1,31}$");
    private static final Set<String> KNOWN_PERMISSIONS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("muse.fuel", "storage", "tts", "stt")));

    public final String id;
    public final String name;
    public final String nameEn;
    public final String version;
    public final int bridgeVersion;
    public final String platform;
    public final String entry;
    public final String thumbnail;
    public final String description;
    public final String descriptionEn;
    public final String author;
    public final List<String> permissions;

    public PluginManifest(
            String id,
            String name,
            String nameEn,
            String version,
            int bridgeVersion,
            String entry,
            String description,
            String descriptionEn,
            String author,
            List<String> permissions) {
        this(id, name, nameEn, version, bridgeVersion, "multi", entry, "",
                description, descriptionEn, author, permissions);
    }

    public PluginManifest(
            String id,
            String name,
            String nameEn,
            String version,
            int bridgeVersion,
            String platform,
            String entry,
            String thumbnail,
            String description,
            String descriptionEn,
            String author,
            List<String> permissions) {
        this.id = id;
        this.name = name;
        this.nameEn = nameEn;
        this.version = version;
        this.bridgeVersion = bridgeVersion;
        this.platform = normalizePlatform(platform);
        this.entry = entry;
        this.thumbnail = thumbnail == null ? "" : thumbnail;
        this.description = description;
        this.descriptionEn = descriptionEn;
        this.author = author;
        this.permissions = permissions == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(permissions));
    }

    public static String normalizePlatform(String raw) {
        if (raw == null) return "multi";
        String p = raw.trim().toLowerCase(Locale.ROOT);
        if ("mobile".equals(p) || "desktop".equals(p) || "multi".equals(p)) {
            return p;
        }
        return "multi";
    }

    public static boolean isSafeThumbnailPath(String path) {
        if (!isSafeRelativePath(path)) return false;
        String lower = path.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg")
                || lower.endsWith(".jpeg") || lower.endsWith(".webp");
    }

    public static String formatPlatformLabel(String platform, boolean zh) {
        String p = normalizePlatform(platform);
        if ("mobile".equals(p)) return zh ? "仅手机" : "Mobile Only";
        if ("desktop".equals(p)) return zh ? "仅 PC" : "PC Only";
        return zh ? "PC / 手机" : "PC · Mobile";
    }

    public boolean isMobileCompatible() {
        return !"desktop".equals(platform);
    }

    public String displayPlatformLabel(boolean zh) {
        return formatPlatformLabel(platform, zh);
    }

    public static boolean isValidId(String id) {
        return id != null && ID_PATTERN.matcher(id).matches();
    }

    /** 校验插件包内相对路径安全：禁止绝对路径、反斜杠、父目录穿越、空字节与非法控制字符。 */
    public static boolean isSafeRelativePath(String path) {
        if (path == null) return false;
        String p = path.trim();
        if (p.isEmpty() || p.length() > 240) return false;
        if (p.startsWith("/") || p.startsWith("\\") || p.contains("\\") || p.contains(":")) {
            return false;
        }
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
        }
        String[] segments = p.split("/");
        if (segments.length == 0) return false;
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return false;
            }
        }
        return true;
    }

    public static PluginManifest parse(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            throw new IllegalArgumentException("manifest.json is empty");
        }
        final JSONObject obj;
        try {
            obj = new JSONObject(rawJson);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid manifest.json syntax: " + e.getMessage(), e);
        }

        String id = obj.optString("id", "").trim();
        if (!isValidId(id)) {
            throw new IllegalArgumentException("Invalid plugin id: " + id);
        }

        String name = obj.optString("name", "").trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Missing plugin name");
        }
        String nameEn = obj.optString("nameEn", "").trim();
        if (nameEn.isEmpty()) nameEn = name;

        String version = obj.optString("version", "").trim();
        if (version.isEmpty() || version.length() > 32) {
            throw new IllegalArgumentException("Invalid plugin version");
        }

        int bridgeVersion = obj.optInt("bridgeVersion", 1);
        if (bridgeVersion < 1 || bridgeVersion > SUPPORTED_BRIDGE_VERSION) {
            throw new IllegalArgumentException("Unsupported bridgeVersion: " + bridgeVersion);
        }

        String entry = obj.optString("entry", "index.html").trim();
        if (!isSafeRelativePath(entry) || !entry.toLowerCase(Locale.ROOT).endsWith(".html")) {
            throw new IllegalArgumentException("Invalid plugin entry: " + entry);
        }

        String platform = normalizePlatform(obj.optString("platform", "multi"));
        String rawThumb = obj.optString("thumbnail", "").trim();
        String thumbnail = isSafeThumbnailPath(rawThumb) ? rawThumb : "";

        String description = obj.optString("description", "").trim();
        String descriptionEn = obj.optString("descriptionEn", "").trim();
        if (descriptionEn.isEmpty()) descriptionEn = description;
        String author = obj.optString("author", "").trim();

        List<String> perms = new ArrayList<>();
        JSONArray permArr = obj.optJSONArray("permissions");
        if (permArr != null) {
            for (int i = 0; i < permArr.length(); i++) {
                String p = permArr.optString(i, "").trim().toLowerCase(Locale.ROOT);
                if (!p.isEmpty() && KNOWN_PERMISSIONS.contains(p) && !perms.contains(p)) {
                    perms.add(p);
                }
            }
        }

        return new PluginManifest(
                id, name, nameEn, version, bridgeVersion, platform, entry, thumbnail,
                description, descriptionEn, author, perms);
    }

    public boolean hasPermission(String perm) {
        return perm != null && permissions.contains(perm.toLowerCase(Locale.ROOT));
    }

    public String displayName(boolean zh) {
        return zh ? name : (nameEn.isEmpty() ? name : nameEn);
    }

    public String displayDescription(boolean zh) {
        return zh ? description : (descriptionEn.isEmpty() ? description : descriptionEn);
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", name);
            o.put("nameEn", nameEn);
            o.put("version", version);
            o.put("bridgeVersion", bridgeVersion);
            o.put("platform", platform);
            o.put("entry", entry);
            if (!thumbnail.isEmpty()) o.put("thumbnail", thumbnail);
            o.put("description", description);
            o.put("descriptionEn", descriptionEn);
            o.put("author", author);
            JSONArray arr = new JSONArray();
            for (String p : permissions) arr.put(p);
            o.put("permissions", arr);
        } catch (JSONException ignored) {
        }
        return o;
    }
}
