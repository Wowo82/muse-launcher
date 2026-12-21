package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MuseFuelHelperTest {

    @Test
    public void generatedScriptsContainExpectedContracts() {
        String fuel = MuseFuelHelper.buildFuelBridgeScript();
        assertTrue(fuel.contains("window.__museFuelBridge"));
        assertTrue(fuel.contains("sendPrompt"));
        assertTrue(fuel.contains("startNewChat"));
        assertTrue(fuel.contains("diagnose"));
        assertTrue(fuel.contains("MuseFuelNative"));

        String shim = MuseFuelHelper.buildPluginHostShimScript("{\"pluginId\":\"night-watch\"}");
        assertTrue(shim.contains("window.MusePluginHost"));
        assertTrue(shim.contains("window.__MuseHostReceive"));
        assertTrue(shim.contains("sendTurn"));
        assertTrue(shim.contains("ttsSpeak"));
        assertTrue(shim.contains("sttStart"));

        String sendCall = MuseFuelHelper.buildFuelSendCall("req_1", "你好\"门外\"是谁？\n请回答", ">>>");
        assertTrue(sendCall.contains("req_1"));
        assertTrue(sendCall.contains("sendPrompt"));
        assertTrue(sendCall.contains(">>>"));
        assertTrue(fuel.contains("stopMarker"));
        assertTrue(fuel.contains("museActionsReady"));
    }

    @Test
    public void stripStateMarker_removesTrailingMachineTag() {
        String raw = "外面暴雨太大了，求你快开下门！\n<<<NW{\"stress\":12,\"emotion\":\"pleading\",\"hit\":false,\"clue\":\"\"}>>>";
        assertEquals("外面暴雨太大了，求你快开下门！", MuseFuelHelper.stripStateMarker(raw));
        assertEquals("普通回复无标签", MuseFuelHelper.stripStateMarker("普通回复无标签"));
        assertEquals("", MuseFuelHelper.stripStateMarker(null));
    }
}
