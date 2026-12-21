package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PluginVoiceHelperTest {

    @Test
    public void inferGender_detectsStandardVoiceHints() {
        assertEquals("M", PluginVoiceHelper.inferGender("zh-CN-YunxiNeural"));
        assertEquals("M", PluginVoiceHelper.inferGender("cmn-cn-male-1"));
        assertEquals("F", PluginVoiceHelper.inferGender("zh-CN-XiaoxiaoNeural"));
        assertEquals("F", PluginVoiceHelper.inferGender("cmn-cn-female-2"));
        assertEquals("neutral", PluginVoiceHelper.inferGender("zh-default"));
        assertEquals("neutral", PluginVoiceHelper.inferGender(null));
    }
}
