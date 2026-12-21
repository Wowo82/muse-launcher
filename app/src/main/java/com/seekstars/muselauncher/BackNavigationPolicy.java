package com.seekstars.muselauncher;

/**
 * 安卓返回键优先级决策器（纯 Java，便于单元测试）。
 *
 * 解决 Issue #7：
 * 1. 当 Muse 网页内部可后退（canGoBack）时，优先在 Muse 内部后退，不再因为处于全屏模式而被直接踢出到侧边栏；
 * 2. 回到 Muse 顶层（无法继续后退）且处于全屏模式时，再先退出全屏（显示侧栏），而不是直接把 App 退到后台。
 */
public final class BackNavigationPolicy {

    public enum Action {
        EXIT_CUSTOM_VIDEO,
        PLUGIN_GO_BACK,
        CLOSE_PLUGIN,
        EXIT_PLUGIN_PEEK,
        FINISH,
        CLOSE_DRAWER,
        WEB_GO_BACK,
        EXIT_FULLSCREEN,
        MOVE_TO_BACK
    }

    private BackNavigationPolicy() {
    }

    public static Action resolve(
            boolean customVideoFullscreen,
            boolean pluginVisible,
            boolean pluginCanGoBack,
            boolean pluginPeeking,
            boolean hasDrawerLayout,
            boolean drawerOpen,
            boolean webCanGoBack,
            boolean fullscreen) {
        if (customVideoFullscreen) return Action.EXIT_CUSTOM_VIDEO;
        if (pluginVisible) {
            return pluginCanGoBack ? Action.PLUGIN_GO_BACK : Action.CLOSE_PLUGIN;
        }
        if (pluginPeeking) return Action.EXIT_PLUGIN_PEEK;
        if (!hasDrawerLayout) return Action.FINISH;
        if (drawerOpen) return Action.CLOSE_DRAWER;
        if (webCanGoBack) return Action.WEB_GO_BACK;
        if (fullscreen) return Action.EXIT_FULLSCREEN;
        return Action.MOVE_TO_BACK;
    }
}
