package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;

public class AppUpdateHelperTest {

    @Test
    public void isNewerVersion_handlesSemanticAndMultiDigitVersions() {
        assertTrue(AppUpdateHelper.isNewerVersion("v1.4", "1.3"));
        assertTrue(AppUpdateHelper.isNewerVersion("1.10", "1.9"));
        assertTrue(AppUpdateHelper.isNewerVersion("1.3.1", "1.3"));
        assertTrue(AppUpdateHelper.isNewerVersion("2.0", "1.9.9"));

        assertFalse(AppUpdateHelper.isNewerVersion("v1.3", "1.3"));
        assertFalse(AppUpdateHelper.isNewerVersion("1.3.0", "1.3"));
        assertFalse(AppUpdateHelper.isNewerVersion("1.2", "1.3"));
        assertFalse(AppUpdateHelper.isNewerVersion("", "1.3"));
        assertFalse(AppUpdateHelper.isNewerVersion("invalid", "1.3"));
    }

    @Test
    public void parseReleaseJson_prefersReleaseApkOverDebugAndIgnoresAndroidTest() {
        String json = "{"
                + "\"tag_name\":\"v1.4\","
                + "\"name\":\"Muse Launcher v1.4\","
                + "\"html_url\":\"https://github.com/seekstars306/muse-launcher/releases/tag/v1.4\","
                + "\"body\":\"### 新增\\n- **在线升级**：支持应用内一键下载安装\\n- 修复 `blob:` 下载路径\","
                + "\"assets\":["
                + "{\"name\":\"app-debug-androidTest.apk\",\"size\":100,\"browser_download_url\":\"https://example.com/test.apk\"},"
                + "{\"name\":\"app-debug.apk\",\"size\":7800000,\"browser_download_url\":\"https://example.com/debug.apk\"},"
                + "{\"name\":\"muse-launcher-v1.4.apk\",\"size\":1420000,\"browser_download_url\":\"https://example.com/release.apk\"}"
                + "]}";
        AppUpdateHelper.ReleaseInfo info = AppUpdateHelper.parseReleaseJson(json);
        assertNotNull(info);
        assertEquals("v1.4", info.tagName);
        assertEquals("1.4", info.versionName);
        assertEquals("muse-launcher-v1.4.apk", info.apkName);
        assertEquals("https://example.com/release.apk", info.apkUrl);
        assertEquals(1420000L, info.apkSizeBytes);
        assertTrue(info.notes.contains("• 在线升级：支持应用内一键下载安装"));
        assertTrue(info.notes.contains("• 修复 blob: 下载路径"));
    }

    @Test
    public void parseReleaseJson_rejectsDraftAndInvalidJson() {
        assertNull(AppUpdateHelper.parseReleaseJson("{\"draft\":true,\"tag_name\":\"v1.5\"}"));
        assertNull(AppUpdateHelper.parseReleaseJson("not-json"));
        assertNull(AppUpdateHelper.parseReleaseJson(""));
    }

    @Test
    public void shouldAutoCheck_respects24HourCooldown() {
        long now = 100_000_000L;
        assertTrue(AppUpdateHelper.shouldAutoCheck(0L, now));
        assertFalse(AppUpdateHelper.shouldAutoCheck(now - 3600_000L, now));
        assertTrue(AppUpdateHelper.shouldAutoCheck(now - AppUpdateHelper.AUTO_CHECK_INTERVAL_MS, now));
    }

    @Test
    public void zipMagic_detectsValidApkHeader() {
        assertTrue(AppUpdateHelper.isZipMagic(new byte[]{0x50, 0x4B, 0x03, 0x04}, 4));
        assertFalse(AppUpdateHelper.isZipMagic(new byte[]{'<', 'h', 't', 'm'}, 4));
        assertFalse(AppUpdateHelper.isZipMagic(new byte[]{0x50, 0x4B}, 2));
    }

    @Test
    public void updaterPointsAtUpstreamRepo() {
        assertTrue(AppUpdateHelper.RELEASES_API_URL
                .contains("seekstars306/muse-launcher"));
        assertTrue(AppUpdateHelper.RELEASES_WEB_URL
                .contains("seekstars306/muse-launcher"));
    }

    @Test
    public void parseReleaseJson_picksSha256AssetMatchingApk() {
        String json = "{"
                + "\"tag_name\":\"v1.6.0\","
                + "\"name\":\"Muse Launcher v1.6.0\","
                + "\"html_url\":\"https://github.com/seekstars306/muse-launcher/releases/tag/v1.6.0\","
                + "\"body\":\"\","
                + "\"assets\":["
                + "{\"name\":\"MuseLauncher-v1.6.0.apk.sha256\",\"size\":80,\"browser_download_url\":\"https://example.com/MuseLauncher-v1.6.0.apk.sha256\"},"
                + "{\"name\":\"MuseLauncher-v1.6.0.apk\",\"size\":1900000,\"browser_download_url\":\"https://example.com/MuseLauncher-v1.6.0.apk\"}"
                + "]}";
        AppUpdateHelper.ReleaseInfo info = AppUpdateHelper.parseReleaseJson(json);
        assertNotNull(info);
        assertEquals("MuseLauncher-v1.6.0.apk", info.apkName);
        assertEquals("https://example.com/MuseLauncher-v1.6.0.apk.sha256", info.sha256Url);
        assertEquals("MuseLauncher-v1.6.0.apk.sha256", info.sha256Name);
    }

    @Test
    public void parseReleaseJson_noSha256AssetLeavesUrlEmpty() {
        String json = "{"
                + "\"tag_name\":\"v1.6.0\","
                + "\"name\":\"Muse Launcher v1.6.0\","
                + "\"html_url\":\"\","
                + "\"body\":\"\","
                + "\"assets\":["
                + "{\"name\":\"MuseLauncher-v1.6.0.apk\",\"size\":1900000,\"browser_download_url\":\"https://example.com/MuseLauncher-v1.6.0.apk\"}"
                + "]}";
        AppUpdateHelper.ReleaseInfo info = AppUpdateHelper.parseReleaseJson(json);
        assertNotNull(info);
        assertEquals("", info.sha256Url);
    }

    @Test
    public void parseSha256File_handlesSha256sumFormat() {
        String hex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assertEquals(hex, AppUpdateHelper.parseSha256File(
                hex + "  MuseLauncher-v1.6.0.apk\n", "MuseLauncher-v1.6.0.apk"));
        assertEquals(hex, AppUpdateHelper.parseSha256File(hex, "MuseLauncher-v1.6.0.apk"));
        String other = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        assertEquals(hex, AppUpdateHelper.parseSha256File(
                other + "  other.apk\n" + hex + "  MuseLauncher-v1.6.0.apk\n", "MuseLauncher-v1.6.0.apk"));
        assertNull(AppUpdateHelper.parseSha256File("garbage", "MuseLauncher-v1.6.0.apk"));
        assertNull(AppUpdateHelper.parseSha256File("", "MuseLauncher-v1.6.0.apk"));
    }

    @Test
    public void verifyApkSha256_roundTripAndMismatch() throws Exception {
        File tmp = File.createTempFile("apk-test", ".apk");
        tmp.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write("PK\u0003\u0004fake-apk-content".getBytes("UTF-8"));
        }
        String hex = AppUpdateHelper.sha256Hex(tmp);
        assertNotNull(hex);
        assertEquals(64, hex.length());
        assertTrue(AppUpdateHelper.verifyApkSha256(tmp, hex));
        assertTrue(AppUpdateHelper.verifyApkSha256(tmp, hex.toUpperCase()));
        assertFalse(AppUpdateHelper.verifyApkSha256(tmp,
                "0000000000000000000000000000000000000000000000000000000000000000"));
        assertFalse(AppUpdateHelper.verifyApkSha256(tmp, null));
        assertFalse(AppUpdateHelper.verifyApkSha256(null, hex));
        assertFalse(AppUpdateHelper.verifyApkSha256(new File("/nonexistent.apk"), hex));
    }

    @Test
    public void parseReleaseFromRedirectUrl_extractsTagAndVersionWithoutApiRateLimit() {
        AppUpdateHelper.ReleaseInfo info = AppUpdateHelper.parseReleaseFromRedirectUrl(
                "https://github.com/seekstars306/muse-launcher/releases/tag/v1.7.0?utm=test");
        assertNotNull(info);
        assertEquals("v1.7.0", info.tagName);
        assertEquals("1.7.0", info.versionName);
        assertEquals("https://github.com/seekstars306/muse-launcher/releases/tag/v1.7.0", info.htmlUrl);
        assertFalse(AppUpdateHelper.isNewerVersion(info.versionName, "1.7.0"));
        assertTrue(AppUpdateHelper.isNewerVersion(info.versionName, "1.6.0"));

        assertNull(AppUpdateHelper.parseReleaseFromRedirectUrl(
                "https://github.com/seekstars306/muse-launcher/releases"));
        assertNull(AppUpdateHelper.parseReleaseFromRedirectUrl(
                "https://github.com/seekstars306/muse-launcher/releases/tag/not-a-version"));
        assertNull(AppUpdateHelper.parseReleaseFromRedirectUrl(""));
        assertNull(AppUpdateHelper.parseReleaseFromRedirectUrl(null));
    }
}
