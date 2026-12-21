package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/** 在（假的）/proc 里找 mihomo 进程。 */
public class MihomoProcsTest {

    private static void proc(File root, String pid, String... args) throws Exception {
        File d = new File(root, pid);
        assertTrue(d.mkdirs());
        StringBuilder sb = new StringBuilder();
        for (String a : args) sb.append(a).append('\0');
        try (FileOutputStream out = new FileOutputStream(new File(d, "cmdline"))) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void findsOnlyCoreProcesses() throws Exception {
        File root = Files.createTempDirectory("fakeproc").toFile();
        proc(root, "101", "/data/app/x/lib/arm64/libmihomo.so", "-d", "/data/files/mihomo", "-f", "c.yaml");
        proc(root, "102", "libmihomo.so");
        proc(root, "103", "/system/bin/sh", "-c", "echo libmihomo.so"); // 参数里带名字不算
        proc(root, "104", "/data/app/x/lib/arm64/libmihomo.so.bak");   // 文件名必须精确
        proc(root, "105");                                              // 僵尸进程：cmdline 为空
        proc(root, "106", "/data/app/y/lib/arm64/libmihomo.so");        // 本进程自己：被排除
        assertTrue(new File(root, "self").mkdirs());                    // 非数字目录忽略

        List<Integer> pids = MihomoProcs.findPids(root, "libmihomo.so", 106);
        java.util.Collections.sort(pids);
        assertEquals(Arrays.asList(101, 102), pids);
    }

    @Test
    public void missingProcRootIsEmpty() {
        assertEquals(0, MihomoProcs.findPids(new File("/definitely/not/here"), "libmihomo.so", 1).size());
    }

    @Test
    public void firstArgStopsAtNul() {
        assertEquals("/a/b", MihomoProcs.firstArg("/a/b\0-d\0x\0".getBytes(StandardCharsets.UTF_8)));
        assertEquals("", MihomoProcs.firstArg(new byte[0]));
        assertEquals("solo", MihomoProcs.firstArg("solo".getBytes(StandardCharsets.UTF_8)));
    }
}
