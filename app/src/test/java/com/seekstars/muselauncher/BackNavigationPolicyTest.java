package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 验证返回键优先级（Issue #7）以及启动自动加载/鸿蒙兼容提示持久化配置（Issue #6 / #8）。 */
public class BackNavigationPolicyTest {

    @Test
    public void fullscreenWithWebHistory_goesBackInsideMuseFirst() {
        assertEquals(
                BackNavigationPolicy.Action.WEB_GO_BACK,
                BackNavigationPolicy.resolve(
                        false, false, false, false,
                        true, false, true, true));
    }

    @Test
    public void fullscreenAtRootPage_exitsFullscreenBeforeMovingToBack() {
        assertEquals(
                BackNavigationPolicy.Action.EXIT_FULLSCREEN,
                BackNavigationPolicy.resolve(
                        false, false, false, false,
                        true, false, false, true));
    }

    @Test
    public void drawerOpen_closesDrawerFirst() {
        assertEquals(
                BackNavigationPolicy.Action.CLOSE_DRAWER,
                BackNavigationPolicy.resolve(
                        false, false, false, false,
                        true, true, true, false));
    }

    @Test
    public void customVideoAndPlugins_takeHighestPriority() {
        assertEquals(
                BackNavigationPolicy.Action.EXIT_CUSTOM_VIDEO,
                BackNavigationPolicy.resolve(
                        true, true, true, true,
                        true, true, true, true));
        assertEquals(
                BackNavigationPolicy.Action.PLUGIN_GO_BACK,
                BackNavigationPolicy.resolve(
                        false, true, true, false,
                        true, false, true, true));
        assertEquals(
                BackNavigationPolicy.Action.CLOSE_PLUGIN,
                BackNavigationPolicy.resolve(
                        false, true, false, false,
                        true, false, true, true));
        assertEquals(
                BackNavigationPolicy.Action.EXIT_PLUGIN_PEEK,
                BackNavigationPolicy.resolve(
                        false, false, false, true,
                        true, false, true, true));
    }

    @Test
    public void rootNonFullscreen_movesTaskToBack() {
        assertEquals(
                BackNavigationPolicy.Action.MOVE_TO_BACK,
                BackNavigationPolicy.resolve(
                        false, false, false, false,
                        true, false, false, false));
    }

    @Test
    public void accountsStore_autoLoadAndCompatNoticePreferencesPersist() {
        AccountsStoreTest.FakeKv kv = new AccountsStoreTest.FakeKv();
        AccountsStore store = new AccountsStore(kv);

        assertTrue("auto-load defaults to true for backward compatibility",
                store.isAutoLoadOnStartup());
        assertFalse("compat notice defaults to not dismissed",
                store.isWebViewCompatNoticeDismissed());

        store.setAutoLoadOnStartup(false);
        store.setWebViewCompatNoticeDismissed(true);

        AccountsStore reloaded = new AccountsStore(kv);
        assertFalse(reloaded.isAutoLoadOnStartup());
        assertTrue(reloaded.isWebViewCompatNoticeDismissed());
    }
}
