package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 轻量级按需扩展插件管理器：
 * - 零预置游戏资源，未使用插件时零磁盘初始化、零后台请求；
 * - 支持本地 .zip 导入与在线插件库下载安装（代理优先、失败自动回退直连）；
 * - 严格防 Zip Slip 路径穿越、文件数/解压总量上限、可选 SHA-256 校验、原子替换；
 * - 支持彻底卸载并可选保留或清除独立存档目录（filesDir/plugin_data/<id>）。
 */
public final class PluginManager {

    public static final String DEFAULT_CATALOG_URL =
            "https://raw.githubusercontent.com/seekstars306/muse-launcher-plugins/main/index.json";

    public static final int MAX_ZIP_FILES = 200;
    public static final long MAX_UNCOMPRESSED_BYTES = 25L * 1024L * 1024L;
    public static final long MAX_DOWNLOAD_ZIP_BYTES = 20L * 1024L * 1024L;
    public static final int MAX_MANIFEST_BYTES = 64 * 1024;
    public static final String VIRTUAL_HOST_PREFIX = "plugin-";
    public static final String VIRTUAL_HOST_SUFFIX = ".muse.local";

    public static final class InstalledPlugin {
        public final PluginManifest manifest;
        public final File installDir;
        public final long installedBytes;
        public final long saveDataBytes;
        public final long installedAtMs;

        public InstalledPlugin(PluginManifest manifest, File installDir,
                               long installedBytes, long saveDataBytes, long installedAtMs) {
            this.manifest = manifest;
            this.installDir = installDir;
            this.installedBytes = installedBytes;
            this.saveDataBytes = saveDataBytes;
            this.installedAtMs = installedAtMs;
        }
    }

    public static final class CatalogEntry {
        public final String id;
        public final String name;
        public final String nameEn;
        public final String version;
        public final int bridgeVersion;
        public final String platform;
        public final String author;
        public final String description;
        public final String descriptionEn;
        public final String downloadUrl;
        public final String thumbnailUrl;
        public final String sha256;
        public final long sizeBytes;

        public CatalogEntry(String id, String name, String nameEn, String version, int bridgeVersion,
                            String description, String descriptionEn, String downloadUrl,
                            String sha256, long sizeBytes) {
            this(id, name, nameEn, version, bridgeVersion, "multi", "",
                    description, descriptionEn, downloadUrl, "", sha256, sizeBytes);
        }

        public CatalogEntry(String id, String name, String nameEn, String version, int bridgeVersion,
                            String platform, String author, String description, String descriptionEn,
                            String downloadUrl, String thumbnailUrl, String sha256, long sizeBytes) {
            this.id = id;
            this.name = name;
            this.nameEn = nameEn;
            this.version = version;
            this.bridgeVersion = bridgeVersion;
            this.platform = PluginManifest.normalizePlatform(platform);
            this.author = author == null ? "" : author;
            this.description = description;
            this.descriptionEn = descriptionEn;
            this.downloadUrl = downloadUrl;
            this.thumbnailUrl = thumbnailUrl == null ? "" : thumbnailUrl;
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
        }

        public String displayName(boolean zh) {
            return zh ? name : (nameEn.isEmpty() ? name : nameEn);
        }

        public String displayDescription(boolean zh) {
            return zh ? description : (descriptionEn.isEmpty() ? description : descriptionEn);
        }

        public String displayPlatformLabel(boolean zh) {
            return PluginManifest.formatPlatformLabel(platform, zh);
        }

        public boolean isMobileCompatible() {
            return !"desktop".equals(platform);
        }
    }

    private final File pluginsRoot;
    private final File pluginDataRoot;

    public PluginManager(File appFilesDir) {
        this.pluginsRoot = new File(appFilesDir, "plugins");
        this.pluginDataRoot = new File(appFilesDir, "plugin_data");
    }

    public File getPluginsRoot() {
        return pluginsRoot;
    }

    public File getPluginDir(String pluginId) {
        if (!PluginManifest.isValidId(pluginId)) {
            throw new IllegalArgumentException("Invalid plugin id: " + pluginId);
        }
        return new File(pluginsRoot, pluginId);
    }

    public File getPluginDataDir(String pluginId) {
        if (!PluginManifest.isValidId(pluginId)) {
            throw new IllegalArgumentException("Invalid plugin id: " + pluginId);
        }
        return new File(pluginDataRoot, pluginId);
    }

    public PluginStorage openStorage(String pluginId) {
        return new PluginStorage(getPluginDataDir(pluginId));
    }

    public static String virtualHost(String pluginId) {
        if (!PluginManifest.isValidId(pluginId)) {
            throw new IllegalArgumentException("Invalid plugin id: " + pluginId);
        }
        return VIRTUAL_HOST_PREFIX + pluginId + VIRTUAL_HOST_SUFFIX;
    }

    public static String virtualOrigin(String pluginId) {
        return "https://" + virtualHost(pluginId);
    }

    public static String virtualEntryUrl(PluginManifest manifest) {
        return virtualOrigin(manifest.id) + "/" + manifest.entry;
    }

    /** 快速判断是否已安装至少一个有效插件（不创建目录，零开销）。 */
    public boolean hasInstalledPlugins() {
        if (!pluginsRoot.isDirectory()) return false;
        File[] children = pluginsRoot.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (!child.isDirectory() || child.getName().startsWith(".")) continue;
            if (PluginManifest.isValidId(child.getName())
                    && new File(child, "manifest.json").isFile()) {
                return true;
            }
        }
        return false;
    }

    public List<InstalledPlugin> listInstalled() {
        if (!pluginsRoot.isDirectory()) return Collections.emptyList();
        File[] children = pluginsRoot.listFiles();
        if (children == null || children.length == 0) return Collections.emptyList();
        List<InstalledPlugin> list = new ArrayList<>();
        for (File dir : children) {
            if (!dir.isDirectory() || dir.getName().startsWith(".")) continue;
            InstalledPlugin p = readInstalledDir(dir);
            if (p != null) list.add(p);
        }
        Collections.sort(list, Comparator.comparing(a -> a.manifest.id));
        return list;
    }

    public InstalledPlugin getInstalled(String pluginId) {
        if (!PluginManifest.isValidId(pluginId)) return null;
        File dir = new File(pluginsRoot, pluginId);
        if (!dir.isDirectory()) return null;
        return readInstalledDir(dir);
    }

    public long totalInstalledBytes() {
        long sum = 0L;
        for (InstalledPlugin p : listInstalled()) {
            sum += p.installedBytes + p.saveDataBytes;
        }
        return sum;
    }

    private InstalledPlugin readInstalledDir(File dir) {
        try {
            File manifestFile = new File(dir, "manifest.json");
            if (!manifestFile.isFile() || manifestFile.length() > MAX_MANIFEST_BYTES) {
                return null;
            }
            PluginManifest manifest = PluginManifest.parse(readTextFile(manifestFile, MAX_MANIFEST_BYTES));
            if (!dir.getName().equals(manifest.id)) {
                return null;
            }
            File entryFile = resolveInside(dir, manifest.entry);
            if (entryFile == null || !entryFile.isFile()) {
                return null;
            }
            File dataDir = new File(pluginDataRoot, manifest.id);
            long dataSize = dataDir.isDirectory() ? computeDirSize(dataDir) : 0L;
            return new InstalledPlugin(
                    manifest,
                    dir,
                    computeDirSize(dir),
                    dataSize,
                    manifestFile.lastModified());
        } catch (Exception e) {
            return null;
        }
    }

    public InstalledPlugin installFromZipFile(File zipFile, String expectedSha256) throws IOException {
        if (zipFile == null || !zipFile.isFile()) {
            throw new IOException("Plugin zip file not found");
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(zipFile))) {
            return installFromZip(in, expectedSha256);
        }
    }

    /**
     * 安全安装/更新插件 ZIP 包：
     * 1. 先流式落盘到临时文件并同时计算 SHA-256 + 校验 ZIP 魔数；
     * 2. 安全解压至暂存目录（严格防 Zip Slip、文件数与解压总量上限）；
     * 3. 兼容“根目录含 manifest.json”和“单层外壳目录/manifest.json”两种打包结构；
     * 4. 校验 manifest.json 与入口文件，然后原子替换至 plugins/<id>/。
     */
    public InstalledPlugin installFromZip(InputStream zipStream, String expectedSha256) throws IOException {
        if (zipStream == null) throw new IOException("Null zip stream");
        File stagingBase = new File(pluginsRoot, ".staging");
        if (!stagingBase.exists() && !stagingBase.mkdirs()) {
            throw new IOException("Cannot create plugin staging directory");
        }
        String token = UUID.randomUUID().toString();
        File tmpZip = new File(stagingBase, token + ".zip");
        File extractDir = new File(stagingBase, "extract-" + token);
        File backupDir = null;
        try {
            String actualSha256 = copyAndHashZip(zipStream, tmpZip);
            if (expectedSha256 != null && !expectedSha256.trim().isEmpty()) {
                if (!expectedSha256.trim().equalsIgnoreCase(actualSha256)) {
                    throw new IOException("Plugin SHA-256 mismatch");
                }
            }
            if (!extractDir.mkdirs()) {
                throw new IOException("Cannot create extract directory");
            }
            extractZipSafely(tmpZip, extractDir);

            File payloadRoot = locatePayloadRoot(extractDir);
            File manifestFile = new File(payloadRoot, "manifest.json");
            if (!manifestFile.isFile()) {
                throw new IOException("Plugin archive is missing manifest.json");
            }
            if (manifestFile.length() > MAX_MANIFEST_BYTES) {
                throw new IOException("manifest.json is too large");
            }
            final PluginManifest manifest;
            try {
                manifest = PluginManifest.parse(readTextFile(manifestFile, MAX_MANIFEST_BYTES));
            } catch (IllegalArgumentException e) {
                throw new IOException(e.getMessage(), e);
            }

            File entryFile = resolveInside(payloadRoot, manifest.entry);
            if (entryFile == null || !entryFile.isFile()) {
                throw new IOException("Declared entry file not found: " + manifest.entry);
            }

            // 原子替换目标目录
            File targetDir = new File(pluginsRoot, manifest.id);
            if (targetDir.exists()) {
                backupDir = new File(stagingBase, "backup-" + manifest.id + "-" + token);
                if (!targetDir.renameTo(backupDir)) {
                    throw new IOException("Failed to prepare plugin update");
                }
            }
            if (!payloadRoot.renameTo(targetDir)) {
                if (backupDir != null && backupDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    backupDir.renameTo(targetDir);
                }
                throw new IOException("Failed to install plugin files");
            }
            if (backupDir != null && backupDir.exists()) {
                deleteRecursively(backupDir);
                backupDir = null;
            }
            InstalledPlugin installed = readInstalledDir(targetDir);
            if (installed == null) {
                throw new IOException("Installed plugin verification failed");
            }
            return installed;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmpZip.delete();
            deleteRecursively(extractDir);
            if (backupDir != null && backupDir.exists()) {
                deleteRecursively(backupDir);
            }
            cleanupEmptyStaging(stagingBase);
        }
    }

    public boolean uninstall(String pluginId, boolean deleteSaveData) {
        if (!PluginManifest.isValidId(pluginId)) return false;
        boolean ok = true;
        File dir = new File(pluginsRoot, pluginId);
        if (dir.exists()) {
            ok = deleteRecursively(dir);
        }
        if (deleteSaveData) {
            File dataDir = new File(pluginDataRoot, pluginId);
            if (dataDir.exists()) {
                ok = deleteRecursively(dataDir) && ok;
            }
        }
        return ok;
    }

    public boolean clearSaveData(String pluginId) {
        if (!PluginManifest.isValidId(pluginId)) return false;
        File dataDir = new File(pluginDataRoot, pluginId);
        return !dataDir.exists() || deleteRecursively(dataDir);
    }

    /** 解析在线插件清单 JSON（{ "plugins": [ ... ] }）。纯 Java，便于单元测试。 */
    public static List<CatalogEntry> parseCatalogJson(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.optJSONArray("plugins");
            if (arr == null) return Collections.emptyList();
            List<CatalogEntry> result = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                String name = o.optString("name", "").trim();
                String version = o.optString("version", "").trim();
                String url = o.optString("downloadUrl", "").trim();
                int bridgeVersion = o.optInt("bridgeVersion", 1);
                if (!PluginManifest.isValidId(id) || name.isEmpty() || version.isEmpty()) continue;
                if (!url.startsWith("https://")) continue;
                if (bridgeVersion < 1 || bridgeVersion > PluginManifest.SUPPORTED_BRIDGE_VERSION) continue;
                String nameEn = o.optString("nameEn", "").trim();
                if (nameEn.isEmpty()) nameEn = name;
                String platform = PluginManifest.normalizePlatform(o.optString("platform", "multi"));
                String author = o.optString("author", "").trim();
                String desc = o.optString("description", "").trim();
                String descEn = o.optString("descriptionEn", "").trim();
                if (descEn.isEmpty()) descEn = desc;
                String thumbUrl = o.optString("thumbnailUrl", "").trim();
                if (!thumbUrl.startsWith("https://")) thumbUrl = "";
                String sha256 = o.optString("sha256", "").trim();
                long sizeBytes = Math.max(0L, o.optLong("sizeBytes", 0L));
                result.add(new CatalogEntry(
                        id, name, nameEn, version, bridgeVersion, platform, author,
                        desc, descEn, url, thumbUrl, sha256, sizeBytes));
            }
            return result;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /** 仅在用户主动点击「在线插件库」时调用，优先账号代理、失败自动回退直连。 */
    public static List<CatalogEntry> fetchCatalog(String catalogUrl, String proxyUrl) throws IOException {
        String url = (catalogUrl == null || catalogUrl.trim().isEmpty())
                ? DEFAULT_CATALOG_URL : catalogUrl.trim();
        if (!url.startsWith("https://")) {
            throw new IOException("Catalog URL must use HTTPS");
        }
        IOException firstErr = null;
        if (proxyUrl != null && !proxyUrl.trim().isEmpty()) {
            try {
                return fetchCatalogOnce(url, proxyUrl.trim());
            } catch (IOException e) {
                firstErr = e;
            }
        }
        try {
            return fetchCatalogOnce(url, null);
        } catch (IOException directErr) {
            throw firstErr != null ? firstErr : directErr;
        }
    }

    private static List<CatalogEntry> fetchCatalogOnce(String url, String proxyUrl) throws IOException {
        HttpURLConnection conn = AppUpdateHelper.openConnectionWithRedirects(
                url, proxyUrl, "application/json", 10000, 12000);
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 512 * 1024) {
                    throw new IOException("Catalog response too large");
                }
            }
            String json = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return parseCatalogJson(json);
        } finally {
            conn.disconnect();
        }
    }

    /** 返回已安装插件的本地缩略图文件（若 manifest 声明且真实存在）。 */
    public static File getInstalledThumbnailFile(InstalledPlugin plugin) {
        if (plugin == null || plugin.manifest == null || plugin.installDir == null) return null;
        String rel = plugin.manifest.thumbnail;
        if (rel == null || rel.isEmpty() || !PluginManifest.isSafeThumbnailPath(rel)) return null;
        File f = new File(plugin.installDir, rel);
        return (f.isFile() && f.length() > 0 && f.length() <= 512 * 1024) ? f : null;
    }

    /** 下载远程缩略图字节（限制 512 KB，优先账号代理、失败回退直连）。 */
    public static byte[] fetchThumbnailBytes(String thumbUrl, String proxyUrl) throws IOException {
        if (thumbUrl == null || !thumbUrl.startsWith("https://")) {
            throw new IOException("Thumbnail URL must use HTTPS");
        }
        IOException firstErr = null;
        if (proxyUrl != null && !proxyUrl.trim().isEmpty()) {
            try {
                return fetchThumbnailOnce(thumbUrl, proxyUrl.trim());
            } catch (IOException e) {
                firstErr = e;
            }
        }
        try {
            return fetchThumbnailOnce(thumbUrl, null);
        } catch (IOException directErr) {
            throw firstErr != null ? firstErr : directErr;
        }
    }

    private static byte[] fetchThumbnailOnce(String url, String proxyUrl) throws IOException {
        HttpURLConnection conn = AppUpdateHelper.openConnectionWithRedirects(
                url, proxyUrl, "image/png, image/jpeg, image/webp, image/*", 8000, 12000);
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 512 * 1024) {
                    throw new IOException("Thumbnail exceeds 512 KB limit");
                }
            }
            return out.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    /** 下载远程插件 ZIP 到临时文件（复用账号代理，失败自动回退直连）。 */
    public static File downloadPluginZip(
            String zipUrl,
            File destFile,
            String proxyUrl,
            MediaDownloadHelper.DownloadProgressListener listener) throws IOException {
        if (zipUrl == null || !zipUrl.startsWith("https://")) {
            throw new IOException("Plugin download URL must use HTTPS");
        }
        if (proxyUrl != null && !proxyUrl.trim().isEmpty()) {
            try {
                return downloadPluginZipOnce(zipUrl, destFile, proxyUrl.trim(), listener);
            } catch (MediaDownloadHelper.DownloadCancelledException e) {
                throw e;
            } catch (IOException proxyErr) {
                if (listener != null && listener.isCancelled()) {
                    throw new MediaDownloadHelper.DownloadCancelledException();
                }
                try {
                    return downloadPluginZipOnce(zipUrl, destFile, null, listener);
                } catch (IOException directErr) {
                    throw proxyErr;
                }
            }
        }
        return downloadPluginZipOnce(zipUrl, destFile, null, listener);
    }

    private static File downloadPluginZipOnce(
            String zipUrl,
            File destFile,
            String proxyUrl,
            MediaDownloadHelper.DownloadProgressListener listener) throws IOException {
        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create download dir");
        }
        HttpURLConnection conn = AppUpdateHelper.openConnectionWithRedirects(
                zipUrl, proxyUrl, "application/zip, application/octet-stream", 15000, 30000);
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(destFile)) {
            long total = conn.getContentLengthLong();
            byte[] buf = new byte[32768];
            long written = 0L;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (listener != null && listener.isCancelled()) {
                    throw new MediaDownloadHelper.DownloadCancelledException();
                }
                written += n;
                if (written > MAX_DOWNLOAD_ZIP_BYTES) {
                    throw new IOException("Plugin zip exceeds size limit");
                }
                out.write(buf, 0, n);
                if (listener != null) listener.onProgress(written, total);
            }
            out.flush();
            return destFile;
        } catch (IOException | RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            destFile.delete();
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    public static String sha256Hex(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            try (InputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static String copyAndHashZip(InputStream in, File destZip) throws IOException {
        final MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        byte[] header = new byte[4];
        int headerRead = 0;
        long total = 0L;
        byte[] buf = new byte[32768];
        try (DigestInputStream din = new DigestInputStream(in, md);
             FileOutputStream out = new FileOutputStream(destZip)) {
            int n;
            while ((n = din.read(buf)) != -1) {
                if (headerRead < 4) {
                    int take = Math.min(4 - headerRead, n);
                    System.arraycopy(buf, 0, header, headerRead, take);
                    headerRead += take;
                }
                total += n;
                if (total > MAX_DOWNLOAD_ZIP_BYTES) {
                    throw new IOException("Plugin archive exceeds maximum size");
                }
                out.write(buf, 0, n);
            }
            out.flush();
        }
        if (total < 22 || !AppUpdateHelper.isZipMagic(header, headerRead)) {
            throw new IOException("Not a valid ZIP archive");
        }
        return toHex(md.digest());
    }

    private static void extractZipSafely(File zipFile, File destDir) throws IOException {
        String canonicalDest = destDir.getCanonicalPath();
        if (!canonicalDest.endsWith(File.separator)) {
            canonicalDest = canonicalDest + File.separator;
        }
        int fileCount = 0;
        long totalWritten = 0L;
        byte[] buf = new byte[16384];

        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String rawName = entry.getName();
                if (rawName == null || rawName.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                // 忽略 macOS 打包附加元数据
                if (rawName.startsWith("__MACOSX/") || rawName.endsWith("/.DS_Store") || ".DS_Store".equals(rawName)) {
                    zis.closeEntry();
                    continue;
                }
                if (rawName.contains("\\") || rawName.startsWith("/") || rawName.contains(":")) {
                    throw new IOException("Unsafe zip entry path: " + rawName);
                }
                String normalized = rawName.endsWith("/")
                        ? rawName.substring(0, rawName.length() - 1)
                        : rawName;
                if (!normalized.isEmpty() && !PluginManifest.isSafeRelativePath(normalized)) {
                    throw new IOException("Unsafe zip entry path: " + rawName);
                }
                File outFile = new File(destDir, rawName);
                String canonicalOut = outFile.getCanonicalPath();
                if (!canonicalOut.startsWith(canonicalDest)) {
                    throw new IOException("Zip Slip blocked: " + rawName);
                }

                if (entry.isDirectory()) {
                    if (!outFile.exists() && !outFile.mkdirs()) {
                        throw new IOException("Failed to create directory: " + rawName);
                    }
                    zis.closeEntry();
                    continue;
                }

                fileCount++;
                if (fileCount > MAX_ZIP_FILES) {
                    throw new IOException("Plugin archive contains too many files");
                }
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Failed to create parent directory");
                }
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    int n;
                    while ((n = zis.read(buf)) != -1) {
                        totalWritten += n;
                        if (totalWritten > MAX_UNCOMPRESSED_BYTES) {
                            throw new IOException("Plugin archive exceeds uncompressed size limit");
                        }
                        fos.write(buf, 0, n);
                    }
                    fos.flush();
                }
                zis.closeEntry();
            }
        }
    }

    /** 若 ZIP 根目录已有 manifest.json 则直接用；否则若仅含单个子目录且其中有 manifest.json 则自动解包一层。 */
    private static File locatePayloadRoot(File extractDir) {
        if (new File(extractDir, "manifest.json").isFile()) {
            return extractDir;
        }
        File[] children = extractDir.listFiles();
        if (children != null && children.length == 1 && children[0].isDirectory()) {
            if (new File(children[0], "manifest.json").isFile()) {
                return children[0];
            }
        }
        return extractDir;
    }

    private static File resolveInside(File rootDir, String relativePath) throws IOException {
        if (!PluginManifest.isSafeRelativePath(relativePath)) return null;
        String rootCanon = rootDir.getCanonicalPath();
        if (!rootCanon.endsWith(File.separator)) rootCanon += File.separator;
        File candidate = new File(rootDir, relativePath);
        if (!candidate.getCanonicalPath().startsWith(rootCanon)) return null;
        return candidate;
    }

    private static String readTextFile(File file, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > maxBytes) {
                    throw new IOException("File too large: " + file.getName());
                }
                out.write(buf, 0, n);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static long computeDirSize(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long total = 0L;
        for (File f : children) {
            total += computeDirSize(f);
        }
        return total;
    }

    private static boolean deleteRecursively(File target) {
        if (target == null || !target.exists()) return true;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        return target.delete();
    }

    private static void cleanupEmptyStaging(File stagingBase) {
        if (stagingBase == null || !stagingBase.isDirectory()) return;
        File[] rem = stagingBase.listFiles();
        if (rem == null || rem.length == 0) {
            //noinspection ResultOfMethodCallIgnored
            stagingBase.delete();
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
