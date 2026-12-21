package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class PluginManagerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String VALID_MANIFEST = "{"
            + "\"id\":\"night-watch\","
            + "\"name\":\"深夜门禁\","
            + "\"nameEn\":\"Night Watch\","
            + "\"version\":\"0.1.0\","
            + "\"bridgeVersion\":1,"
            + "\"entry\":\"index.html\","
            + "\"description\":\"测试插件\","
            + "\"permissions\":[\"muse.fuel\",\"storage\",\"tts\",\"stt\",\"unknown.perm\"]"
            + "}";

    private static byte[] buildZip(String... nameAndContentPairs) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (int i = 0; i < nameAndContentPairs.length; i += 2) {
                zos.putNextEntry(new ZipEntry(nameAndContentPairs[i]));
                zos.write(nameAndContentPairs[i + 1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }

    @Test
    public void manifest_validAndPermissionFiltering() {
        PluginManifest m = PluginManifest.parse(VALID_MANIFEST);
        assertEquals("night-watch", m.id);
        assertEquals("深夜门禁", m.displayName(true));
        assertEquals("Night Watch", m.displayName(false));
        assertEquals("0.1.0", m.version);
        assertEquals(1, m.bridgeVersion);
        assertEquals("index.html", m.entry);
        assertTrue(m.hasPermission("muse.fuel"));
        assertTrue(m.hasPermission("tts"));
        assertFalse(m.hasPermission("unknown.perm"));
    }

    @Test
    public void manifest_rejectsInvalidIdAndUnsafeEntry() {
        assertFalse(PluginManifest.isValidId("../evil"));
        assertFalse(PluginManifest.isValidId("UpperCase"));
        assertFalse(PluginManifest.isValidId("a"));
        assertFalse(PluginManifest.isSafeRelativePath("../index.html"));
        assertFalse(PluginManifest.isSafeRelativePath("/etc/passwd"));
        assertFalse(PluginManifest.isSafeRelativePath("a\\b.html"));

        String[] badManifests = {
                "{\"id\":\"../hack\",\"name\":\"x\",\"version\":\"1.0\",\"entry\":\"index.html\"}",
                "{\"id\":\"ok-id\",\"name\":\"x\",\"version\":\"1.0\",\"bridgeVersion\":99,\"entry\":\"index.html\"}",
                "{\"id\":\"ok-id\",\"name\":\"x\",\"version\":\"1.0\",\"entry\":\"../index.html\"}",
                "{\"id\":\"ok-id\",\"name\":\"x\",\"version\":\"1.0\",\"entry\":\"run.js\"}"
        };
        for (String bad : badManifests) {
            try {
                PluginManifest.parse(bad);
                fail("Should reject: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    @Test
    public void installListUpdateAndUninstall_preserveOrDeleteSaveData() throws Exception {
        File filesDir = tmp.newFolder("files");
        PluginManager pm = new PluginManager(filesDir);
        assertFalse(pm.hasInstalledPlugins());
        assertTrue(pm.listInstalled().isEmpty());

        byte[] zip = buildZip("manifest.json", VALID_MANIFEST, "index.html", "<html><body>v1</body></html>");
        PluginManager.InstalledPlugin installed = pm.installFromZip(new ByteArrayInputStream(zip), sha256(zip));
        assertEquals("night-watch", installed.manifest.id);
        assertTrue(pm.hasInstalledPlugins());
        assertEquals(1, pm.listInstalled().size());
        assertEquals("https://plugin-night-watch.muse.local/index.html",
                PluginManager.virtualEntryUrl(installed.manifest));

        // 写入插件独立存档
        PluginStorage st = pm.openStorage("night-watch");
        assertTrue(st.set("best_grade", "S"));
        assertTrue(pm.getInstalled("night-watch").saveDataBytes > 0);

        // 更新安装新版（带单层包裹目录）
        String v2Manifest = VALID_MANIFEST.replace("0.1.0", "0.2.0");
        byte[] zipV2 = buildZip(
                "night-watch-0.2.0/manifest.json", v2Manifest,
                "night-watch-0.2.0/index.html", "<html><body>v2</body></html>");
        PluginManager.InstalledPlugin updated = pm.installFromZip(new ByteArrayInputStream(zipV2), null);
        assertEquals("0.2.0", updated.manifest.version);
        assertEquals("S", pm.openStorage("night-watch").get("best_grade"));

        // 卸载但保留存档
        assertTrue(pm.uninstall("night-watch", false));
        assertNull(pm.getInstalled("night-watch"));
        assertFalse(pm.hasInstalledPlugins());
        assertEquals("S", pm.openStorage("night-watch").get("best_grade"));

        // 重装后再彻底卸载（同时删存档）
        pm.installFromZip(new ByteArrayInputStream(zip), null);
        assertTrue(pm.uninstall("night-watch", true));
        assertNull(pm.openStorage("night-watch").get("best_grade"));
    }

    @Test
    public void install_blocksZipSlipAndShaMismatchAndInvalidArchive() throws Exception {
        PluginManager pm = new PluginManager(tmp.newFolder("sec"));

        // Zip Slip
        byte[] slipZip = buildZip(
                "manifest.json", VALID_MANIFEST,
                "index.html", "<html></html>",
                "../../escaped.txt", "pwn");
        try {
            pm.installFromZip(new ByteArrayInputStream(slipZip), null);
            fail("Expected Zip Slip rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().toLowerCase(Locale.ROOT).contains("unsafe")
                    || expected.getMessage().toLowerCase(Locale.ROOT).contains("slip"));
        }

        // SHA-256 mismatch
        byte[] validZip = buildZip("manifest.json", VALID_MANIFEST, "index.html", "<html></html>");
        try {
            pm.installFromZip(new ByteArrayInputStream(validZip), "0000deadbeef");
            fail("Expected SHA-256 mismatch");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("SHA-256"));
        }

        // Non-ZIP bytes
        try {
            pm.installFromZip(new ByteArrayInputStream("not a zip archive at all".getBytes(StandardCharsets.UTF_8)), null);
            fail("Expected invalid ZIP error");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("ZIP"));
        }

        // Missing entry file
        byte[] missingEntryZip = buildZip("manifest.json", VALID_MANIFEST);
        try {
            pm.installFromZip(new ByteArrayInputStream(missingEntryZip), null);
            fail("Expected missing entry error");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("entry"));
        }

        assertFalse(pm.hasInstalledPlugins());
    }

    @Test
    public void parseCatalogJson_filtersUnsafeOrUnsupportedEntries() {
        String json = "{\"plugins\":["
                + "{\"id\":\"night-watch\",\"name\":\"深夜门禁\",\"nameEn\":\"Night Watch\",\"version\":\"0.1.0\",\"bridgeVersion\":1,\"downloadUrl\":\"https://example.com/nw.zip\",\"sha256\":\"abc\",\"sizeBytes\":43000},"
                + "{\"id\":\"bad-http\",\"name\":\"Insecure\",\"version\":\"1.0\",\"bridgeVersion\":1,\"downloadUrl\":\"http://example.com/a.zip\"},"
                + "{\"id\":\"future\",\"name\":\"Future\",\"version\":\"1.0\",\"bridgeVersion\":99,\"downloadUrl\":\"https://example.com/f.zip\"},"
                + "{\"id\":\"../bad\",\"name\":\"BadId\",\"version\":\"1.0\",\"bridgeVersion\":1,\"downloadUrl\":\"https://example.com/b.zip\"}"
                + "]}";
        List<PluginManager.CatalogEntry> list = PluginManager.parseCatalogJson(json);
        assertEquals(1, list.size());
        assertEquals("night-watch", list.get(0).id);
        assertEquals("Night Watch", list.get(0).displayName(false));
        assertEquals(43000L, list.get(0).sizeBytes);
        assertEquals("multi", list.get(0).platform);
        assertEquals("", list.get(0).thumbnailUrl);
    }

    @Test
    public void parseCatalogAndManifest_parsesPlatformThumbnailAndAuthor() {
        String mfJson = "{\"id\":\"hadal-rescue\",\"name\":\"海沟3800\",\"version\":\"0.3.5\",\"platform\":\"mobile\",\"entry\":\"index.html\",\"thumbnail\":\"thumbnail.png\",\"author\":\"seekstars306\"}";
        PluginManifest mf = PluginManifest.parse(mfJson);
        assertEquals("mobile", mf.platform);
        assertEquals("thumbnail.png", mf.thumbnail);
        assertTrue(mf.isMobileCompatible());
        assertEquals("仅手机", mf.displayPlatformLabel(true));

        String catJson = "{\"plugins\":["
                + "{\"id\":\"hadal-rescue\",\"name\":\"海沟\",\"version\":\"0.3.5\",\"bridgeVersion\":1,\"platform\":\"mobile\",\"author\":\"seekstars306\",\"downloadUrl\":\"https://example.com/h.zip\",\"thumbnailUrl\":\"https://example.com/h.png\",\"sizeBytes\":92710},"
                + "{\"id\":\"pc-tool\",\"name\":\"PC工具\",\"version\":\"1.0.0\",\"bridgeVersion\":1,\"platform\":\"desktop\",\"downloadUrl\":\"https://example.com/p.zip\",\"thumbnailUrl\":\"http://insecure.example/x.png\"}"
                + "]}";
        List<PluginManager.CatalogEntry> list = PluginManager.parseCatalogJson(catJson);
        assertEquals(2, list.size());
        assertEquals("mobile", list.get(0).platform);
        assertEquals("https://example.com/h.png", list.get(0).thumbnailUrl);
        assertEquals("seekstars306", list.get(0).author);
        assertTrue(list.get(0).isMobileCompatible());
        assertEquals("desktop", list.get(1).platform);
        assertEquals("", list.get(1).thumbnailUrl); // non-HTTPS thumbnail rejected
        assertFalse(list.get(1).isMobileCompatible());
        assertEquals("仅 PC", list.get(1).displayPlatformLabel(true));
    }
}
