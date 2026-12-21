package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Arrays;

public class PluginStorageTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void crudAndReloadPersistence() throws Exception {
        File dir = tmp.newFolder("plugin_data_nw");
        PluginStorage s1 = new PluginStorage(dir);
        assertNull(s1.get("duty_stats"));
        assertTrue(s1.set("duty_stats", "{\"nights\":3}"));
        assertEquals("{\"nights\":3}", s1.get("duty_stats"));
        assertTrue(s1.sizeBytes() > 0);

        PluginStorage s2 = new PluginStorage(dir);
        assertEquals("{\"nights\":3}", s2.get("duty_stats"));

        assertTrue(s2.remove("duty_stats"));
        assertNull(s2.get("duty_stats"));

        assertTrue(s2.set("k1", "v1"));
        assertTrue(s2.clear());
        assertNull(s2.get("k1"));
        assertEquals(0L, s2.sizeBytes());
    }

    @Test
    public void enforcesMaxSizeAndKeyValidation() throws Exception {
        PluginStorage s = new PluginStorage(tmp.newFolder("plugin_cap"));
        assertFalse(s.set("", "abc"));
        assertFalse(s.set(null, "abc"));

        char[] huge = new char[PluginStorage.MAX_STORE_BYTES + 1024];
        Arrays.fill(huge, 'a');
        assertFalse(s.set("huge", new String(huge)));
        assertNull(s.get("huge"));
    }
}
